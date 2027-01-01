package moe.shizuku.manager.adb

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.utils.HuaweiUtils
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import rikka.shizuku.SystemServiceHelper
import java.security.SecureRandom

/**
 * Wireless debugging on Huawei (EMUI / HarmonyOS before NEXT, Android 11+ base).
 *
 * Huawei removed the "Allow wireless debugging on this network?" dialog and the
 * pairing code screen, but kept the framework underneath. While the Huzuku server
 * runs it has the shell's permissions, so it can do what the missing screens did:
 *
 * - trust the current Wi-Fi network (IAdbManager.allowWirelessDebugging), so that
 *   switching wireless debugging on no longer snaps back off;
 * - open a pairing session with a code we choose (IAdbManager.enablePairingByQrCode)
 *   and pair this app's own key with it.
 *
 * After that the app can restart the server over ADB-over-TLS on its own, with no
 * port 5555. Android 12 forgets trusted networks at boot (AOSP bug, fixed in
 * Android 13, AOSP bug 236299256, not backported by Huawei), so the trust step
 * has to run again after every reboot, once the server has been started over USB.
 * Paired keys survive reboots, so pairing happens once.
 */
object HuaweiWirelessAdb {

    private const val TAG = "HuaweiWirelessAdb"

    private const val ADB_MANAGER_STUB = "android.debug.IAdbManager\$Stub"

    // Used when the generated Stub constants cannot be read. AOSP 11 and 12
    // (and HarmonyOS 4.2) number IAdbManager methods the same way.
    private const val TX_ALLOW_WIRELESS_DEBUGGING = 4
    private const val TX_ENABLE_PAIRING_BY_QR_CODE = 9
    private const val TX_GET_ADB_WIRELESS_PORT = 10
    private const val TX_DISABLE_PAIRING = 11

    private const val KEY_PAIRED = "huawei_wireless_adb_paired"
    private const val PAIRING_SERVICE_NAME = "studio-huzuku"
    private const val PAIRING_MIN_INTERVAL_MS = 60_000L

    private val pairingLock = Any()
    @Volatile
    private var lastPairingAttempt = 0L

    fun isApplicable(): Boolean =
        HuaweiUtils.isHuawei() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    const val KEY_LAST_STATUS = "huawei_wireless_adb_last_status"
    private const val KEY_TRUSTED_NETWORKS = "huawei_wireless_adb_trusted_networks"

    /** Thrown by [setUp] when the current Wi-Fi is not one the user has approved. */
    class NetworkNotApprovedException(val ssid: String?) :
        IllegalStateException("this Wi-Fi is not on Huzuku's trusted list")

    /** Result of [runShell]: the command's output and, when asked to wait for it,
     * whether the server's binder arrived before the timeout. */
    class ShellResult(val output: String, val binderUp: Boolean)

    /** BSSIDs of the networks the user has approved for wireless debugging. */
    fun trustedNetworks(): Set<String> =
        ShizukuSettings.getPreferences().getStringSet(KEY_TRUSTED_NETWORKS, null).orEmpty()

    fun forgetTrustedNetworks() {
        ShizukuSettings.getPreferences().edit().remove(KEY_TRUSTED_NETWORKS).apply()
    }

    private fun addTrustedNetwork(bssid: String) {
        ShizukuSettings.getPreferences().edit()
            .putStringSet(KEY_TRUSTED_NETWORKS, trustedNetworks() + bssid).apply()
    }

    fun isPaired(): Boolean = ShizukuSettings.getPreferences().getBoolean(KEY_PAIRED, false)

    /** Outcome of the last set-up or restart attempt, for the UI (and for debugging on
     * builds that drop app logs). */
    fun lastStatus(): String? = ShizukuSettings.getPreferences().getString(KEY_LAST_STATUS, null)

    fun recordStatus(status: String) {
        val line = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT)
            .format(java.util.Date()) + " " + status
        Log.i(TAG, line)
        ShizukuSettings.getPreferences().edit().putString(KEY_LAST_STATUS, line).apply()
    }

    private fun setPaired(paired: Boolean) {
        ShizukuSettings.getPreferences().edit().putBoolean(KEY_PAIRED, paired).apply()
    }

    fun isWirelessDebuggingOn(context: Context): Boolean =
        Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1

    /**
     * Whether any connected network is Wi-Fi. Not only the default network: Huawei's
     * Wi-Fi+ can make mobile data the default while Wi-Fi stays connected, and
     * wireless debugging still works then.
     */
    fun isOnWifi(context: Context): Boolean = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    } catch (e: SecurityException) {
        false
    }

    private fun key() = AdbKey(PreferenceAdbKeyStore(ShizukuSettings.getPreferences()), "Huzuku")

    /**
     * Trusts the current Wi-Fi, switches wireless debugging on and pairs this app's
     * key if needed. Needs the server running. Blocks for several seconds; call off
     * the main thread. Returns a short status, throws with a readable message.
     *
     * Only networks the user has approved are trusted: unless [approveNew] is set
     * (the user just tapped "Trust"), a network that is not on the list throws
     * [NetworkNotApprovedException] without touching anything.
     */
    fun setUp(context: Context, approveNew: Boolean = false): String {
        check(Shizuku.pingBinder()) { "Huzuku is not running" }
        check(isOnWifi(context)) { "not connected to Wi-Fi" }

        val bssids = currentBssids()
        check(bssids.isNotEmpty()) { "could not read the Wi-Fi network's BSSID" }

        val approved = trustedNetworks()
        val known = bssids.filter { it in approved }
        if (known.isEmpty() && !approveNew) throw NetworkNotApprovedException(currentSsid())

        // dumpsys lists other access points too; the right one is the one whose
        // trust makes the setting stay on.
        var trusted: String? = null
        for (bssid in known.ifEmpty { bssids }) {
            allowWirelessDebugging(bssid)
            shell("settings put global adb_wifi_enabled 1")
            if (waitFor(3_000L) { isWirelessDebuggingOn(context) }) {
                trusted = bssid
                break
            }
        }
        checkNotNull(trusted) { "wireless debugging would not stay on for this network" }
        addTrustedNetwork(trusted)

        var port = 0
        waitFor(5_000L) { wirelessPort().also { port = it } > 0 }
        if (port <= 0) port = WirelessAdbPort.candidates(context).firstOrNull() ?: 0
        check(port > 0) { "wireless debugging is on but its port was not found" }
        WirelessAdbPort.remember(port)

        if (canConnect(port)) {
            setPaired(true)
            return "trusted this network, already paired"
        }

        pair(context, knownPort = port)
        check(canConnect(port)) { "paired, but the TLS connection was still refused" }
        setPaired(true)
        return "trusted this network and paired"
    }

    /**
     * Runs one shell command over wireless debugging. Works while the server is
     * down, as long as this network was trusted in the current boot.
     */
    fun runShell(context: Context, command: String, holdUntilBinder: Boolean = false): ShellResult {
        check(isPaired()) { "not paired yet: start Huzuku over USB once" }
        check(isOnWifi(context)) { "not connected to Wi-Fi" }

        if (!isWirelessDebuggingOn(context)) {
            // Losing Wi-Fi switches it off; the trust survives within a boot.
            Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1)
            check(waitFor(2_000L) { isWirelessDebuggingOn(context) }) {
                "wireless debugging would not stay on: this network is not trusted (after a reboot, start Huzuku over USB)"
            }
        }

        val key = key()
        var last: Exception? = null
        for (port in WirelessAdbPort.candidates(context)) {
            try {
                val output = StringBuilder()
                var binderUp = false
                AdbClient("127.0.0.1", port, key, 3_000, 5_000).use { client ->
                    client.connect()
                    client.shellCommand(command) { output.append(String(it)) }
                    if (holdUntilBinder) binderUp = Starter.awaitBinder()
                }
                WirelessAdbPort.remember(port)
                return ShellResult(output.toString(), binderUp)
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IllegalStateException("wireless debugging port not found")
    }

    private fun canConnect(port: Int): Boolean = try {
        AdbClient("127.0.0.1", port, key(), 3_000, 5_000).use { client ->
            client.connect()
            client.shellCommand("true", null)
        }
        true
    } catch (e: Exception) {
        Log.i(TAG, "TLS connection to port $port failed: $e")
        false
    }

    /**
     * Pairs this app's key. Only one pairing session may be open at a time: opening
     * a second while one is waiting crashes system_server on Android 12 (FORTIFY:
     * pthread_mutex_lock called on a destroyed mutex). Attempts are serialised and
     * spaced at least a minute apart.
     */
    private fun pair(context: Context, knownPort: Int) {
        synchronized(pairingLock) {
            val now = SystemClock.elapsedRealtime()
            check(lastPairingAttempt == 0L || now - lastPairingAttempt >= PAIRING_MIN_INTERVAL_MS) {
                "pairing was tried less than a minute ago"
            }
            lastPairingAttempt = now

            val before = WirelessAdbPort.scanLoopback().toSet()
            val code = String.format("%06d", SecureRandom().nextInt(1_000_000))
            serviceCall("enablePairingByQrCode", TX_ENABLE_PAIRING_BY_QR_CODE, "s16", PAIRING_SERVICE_NAME, "s16", code)
            try {
                val port = WirelessAdbPort.discover(context, AdbMdns.TLS_PAIRING, 3_000L)
                    ?: (WirelessAdbPort.scanLoopback() - before - knownPort).firstOrNull()
                    ?: error("the pairing port was not found")
                val ok = AdbPairingClient("127.0.0.1", port, code, key()).use { it.start() }
                check(ok) { "pairing was rejected" }
                Log.i(TAG, "paired on port $port")
            } catch (e: Exception) {
                // Close our session so a later attempt never opens a second one.
                try {
                    serviceCall("disablePairing", TX_DISABLE_PAIRING)
                } catch (e2: Exception) {
                    Log.w(TAG, "disablePairing", e2)
                }
                throw e
            }
        }
    }

    private fun allowWirelessDebugging(bssid: String) {
        // allowWirelessDebugging(boolean alwaysAllow, String bssid)
        serviceCall("allowWirelessDebugging", TX_ALLOW_WIRELESS_DEBUGGING, "i32", "1", "s16", bssid)
    }

    private fun wirelessPort(): Int = try {
        // Reply: "Result: Parcel(00000000 00009017 ...)" = no exception, then the int.
        serviceCall("getAdbWirelessPort", TX_GET_ADB_WIRELESS_PORT)
            .split(Regex("\\s+")).getOrNull(1)?.toLongOrNull(16)?.toInt() ?: 0
    } catch (e: Exception) {
        Log.w(TAG, "getAdbWirelessPort", e)
        0
    }

    /**
     * Calls IAdbManager through `service call adb` in the server's shell. Apps may
     * not look up the "adb" service themselves (SELinux), so a ShizukuBinderWrapper
     * around it cannot be built from the app. Arguments must be plain tokens.
     * Returns the reply's hex words; throws if the reply carries an exception.
     */
    private fun serviceCall(method: String, fallback: Int, vararg args: String): String {
        require(args.all { it.matches(Regex("[A-Za-z0-9:._-]+")) }) { "unsafe service call argument" }
        @Suppress("DEPRECATION")
        val code = SystemServiceHelper.getTransactionCode(ADB_MANAGER_STUB, method) ?: fallback
        val out = shell("service call adb $code ${args.joinToString(" ")}")
        val words = Regex("Parcel\\(\\s*([0-9a-fA-F ]+)").find(out)?.groupValues?.get(1)?.trim()
            ?: error("unexpected reply to $method: ${out.trim()}")
        check(words.startsWith("00000000")) { "$method failed: ${out.trim()}" }
        return words
    }

    /**
     * Candidate BSSIDs of the current network from `dumpsys wifi`, best first.
     *
     * Huawei masks BSSIDs in the "bssid" lines (bc:f8:**:**:57:5a), at least early
     * after boot, but full addresses still appear elsewhere in the dump, e.g. next to
     * the SSID in signal lists. Unmasked "bssid" lines are used first; otherwise the
     * masked BSSID of the connection is matched against every full address.
     */
    private fun currentBssids(): List<String> {
        val dump = shell("dumpsys wifi").lowercase()
        val ignored = setOf("00:00:00:00:00:00", "02:00:00:00:00:00", "ff:ff:ff:ff:ff:ff")

        val labelled = Regex("bssid[=: ]+([0-9a-f*]{2}(?::[0-9a-f*]{2}){5})")
            .findAll(dump).map { it.groupValues[1] }
            .filter { !it.startsWith("00:00:") }
            .groupingBy { it }.eachCount()
            .entries.sortedByDescending { it.value }.map { it.key }

        val result = LinkedHashSet<String>()
        labelled.filter { '*' !in it && it !in ignored }.take(3).forEach { result.add(it) }
        if (result.isEmpty()) {
            val full = Regex("(?<![0-9a-f:])([0-9a-f]{2}(?::[0-9a-f]{2}){5})(?!:?[0-9a-f])")
                .findAll(dump).map { it.groupValues[1] }.filter { it !in ignored }.toSet()
            for (mask in labelled.filter { '*' in it }.take(3)) {
                full.filter { matchesMask(it, mask) }.forEach { result.add(it) }
            }
        }
        return result.take(3)
    }

    /** Name of the current network, for the prompt; null if the dump doesn't show it. */
    private fun currentSsid(): String? = try {
        Regex("mWifiInfo[^\\n]*?SSID: \"([^\"]+)\"").find(shell("dumpsys wifi"))
            ?.groupValues?.get(1)?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
    } catch (e: Exception) {
        null
    }

    private fun matchesMask(address: String, mask: String): Boolean {
        val a = address.split(':')
        val m = mask.split(':')
        return a.size == 6 && m.size == 6 && a.indices.all { m[it] == "**" || m[it] == a[it] }
    }

    /** Runs a command in the server's shell and returns its output. */
    private fun shell(command: String): String {
        val service = IShizukuService.Stub.asInterface(Shizuku.getBinder())
            ?: error("Huzuku is not running")
        val process = service.newProcess(arrayOf("sh", "-c", command), null, null)
        try {
            val output = ParcelFileDescriptor.AutoCloseInputStream(process.inputStream).use {
                it.readBytes().toString(Charsets.UTF_8)
            }
            process.waitForTimeout(10, "SECONDS")
            return output
        } finally {
            try {
                process.destroy()
            } catch (_: Exception) {
            }
        }
    }

    private inline fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) {
            if (condition()) return true
            Thread.sleep(250)
        }
        return condition()
    }
}
