package moe.shizuku.manager.adb

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.utils.HuaweiUtils
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import rikka.shizuku.SystemServiceHelper
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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

    const val SETTING_ADB_WIFI_ENABLED = "adb_wifi_enabled"

    // All of these describe this phone only, so they live in the preferences that are not backed up.
    const val KEY_LAST_STATUS = "huawei_wireless_adb_last_status"
    const val KEY_PENDING_BSSID = "huawei_wireless_adb_pending_bssid"
    private const val KEY_PENDING_SSID = "huawei_wireless_adb_pending_ssid"
    private const val KEY_PAIRED = "huawei_wireless_adb_paired"
    private const val KEY_TRUSTED_NETWORKS = "huawei_wireless_adb_trusted_networks"
    private const val KEY_PROVEN_NETWORKS = "huawei_wireless_adb_proven_networks"
    private const val KEY_PAIRING_OPEN = "huawei_wireless_adb_pairing_open"
    private const val KEY_LAST_PAIRING = "huawei_wireless_adb_last_pairing"

    private const val PAIRING_SERVICE_NAME = "studio-huzuku"
    private const val PAIRING_MIN_INTERVAL_MS = 60_000L
    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val READ_TIMEOUT_MS = 5_000
    private const val PAIRING_READ_TIMEOUT_MS = 10_000

    private val pairingLock = Any()

    private val preferences get() = ShizukuSettings.getLocalPreferences()

    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.R)
    fun isApplicable(): Boolean =
        HuaweiUtils.isHuawei() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /** Thrown by [setUp] when the network is not one the user has approved. */
    class NetworkNotApprovedException :
        IllegalStateException("this Wi-Fi is not on Huzuku's trusted list")

    /** Thrown by [runShell] when Android switches wireless debugging straight back off. */
    class NetworkRefusedException : IllegalStateException(
        "wireless debugging would not stay on: this network is not trusted (after a reboot, start Huzuku over USB)"
    )

    /** Thrown by [setUp] when pairing has to wait; see [pair]. */
    class PairingTooSoonException(val waitMs: Long) :
        IllegalStateException("pairing was tried less than a minute ago")

    /** Result of [runShell]: the command's output and, when asked to wait for it,
     * whether the server's binder arrived before the timeout. */
    class ShellResult(val output: String, val binderUp: Boolean)

    /** BSSIDs of the networks the user has approved for wireless debugging. */
    fun trustedNetworks(): Set<String> =
        preferences.getStringSet(KEY_TRUSTED_NETWORKS, null).orEmpty()

    fun isApproved(network: WifiNetwork): Boolean = network.bssid in trustedNetworks()

    /** Adds a network to the approved list. Only call this for an explicit user action. */
    fun approve(bssid: String) {
        preferences.edit().putStringSet(KEY_TRUSTED_NETWORKS, trustedNetworks() + bssid).apply()
    }

    private fun disapprove(bssid: String) {
        preferences.edit().putStringSet(KEY_TRUSTED_NETWORKS, trustedNetworks() - bssid).apply()
    }

    private fun provenNetworks(): Set<String> =
        preferences.getStringSet(KEY_PROVEN_NETWORKS, null).orEmpty()

    /**
     * Clears the approved list and switches wireless debugging off. Huawei removed the
     * switch from the settings, so the user could not do that part.
     */
    fun forgetTrustedNetworks(context: Context) {
        preferences.edit().remove(KEY_TRUSTED_NETWORKS).remove(KEY_PROVEN_NETWORKS).apply()
        try {
            Settings.Global.putInt(context.contentResolver, SETTING_ADB_WIFI_ENABLED, 0)
        } catch (e: SecurityException) {
            // Only granted once the server has run; before that Huzuku cannot have switched it on.
            Log.w(TAG, "switch wireless debugging off", e)
        }
    }

    /** The connected network that is waiting for the user to approve it, if any. */
    var pendingNetwork: WifiNetwork?
        get() = preferences.getString(KEY_PENDING_BSSID, null)
            ?.let { WifiNetwork(preferences.getString(KEY_PENDING_SSID, null), it) }
        set(value) {
            preferences.edit()
                .putString(KEY_PENDING_BSSID, value?.bssid)
                .putString(KEY_PENDING_SSID, value?.ssid)
                .apply()
        }

    fun isPaired(): Boolean = preferences.getBoolean(KEY_PAIRED, false)

    private fun setPaired() {
        preferences.edit().putBoolean(KEY_PAIRED, true).apply()
    }

    /** Outcome of the last set-up or restart attempt, for the UI (and for debugging on
     * builds that drop app logs). */
    fun lastStatus(): String? = preferences.getString(KEY_LAST_STATUS, null)

    fun recordStatus(status: String) {
        val line = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date()) + " " + status
        Log.i(TAG, line)
        preferences.edit().putString(KEY_LAST_STATUS, line).apply()
    }

    fun isWirelessDebuggingOn(context: Context): Boolean =
        Settings.Global.getInt(context.contentResolver, SETTING_ADB_WIFI_ENABLED, 0) == 1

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

    /** The Wi-Fi network the phone is on. Needs the server running; throws with a readable message. */
    fun currentNetwork(context: Context): WifiNetwork {
        check(Shizuku.pingBinder()) { "Huzuku is not running" }
        check(isOnWifi(context)) { "not connected to Wi-Fi" }
        return checkNotNull(WifiDump.currentNetwork(shell("dumpsys wifi"))) {
            "could not tell which Wi-Fi access point this is"
        }
    }

    /**
     * Trusts [network] (the current one, see [currentNetwork]), switches wireless
     * debugging on and pairs this app's key if needed. Needs the server running.
     * Blocks for several seconds; call off the main thread. Returns a short status,
     * throws with a readable message.
     *
     * A network the user has not approved throws [NetworkNotApprovedException]
     * without touching anything.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    fun setUp(context: Context, network: WifiNetwork): String {
        if (!isApproved(network)) throw NetworkNotApprovedException()

        // A guessed BSSID is only proven by Android switching wireless debugging on for it,
        // so it has to be off first. One that was proven before is not checked again.
        val prove = network.guessed && network.bssid !in provenNetworks()
        if (prove) {
            shell("settings put global $SETTING_ADB_WIFI_ENABLED 0")
            Thread.sleep(1_000)
        }
        allowWirelessDebugging(network.bssid)
        shell("settings put global $SETTING_ADB_WIFI_ENABLED 1")
        if (!staysOn(context)) {
            if (prove) disapprove(network.bssid)
            error("wireless debugging would not stay on for this network")
        }
        if (prove) {
            preferences.edit().putStringSet(KEY_PROVEN_NETWORKS, provenNetworks() + network.bssid).apply()
        }

        var port = 0
        waitFor(5_000L) { wirelessPort().also { port = it } > 0 }
        if (port <= 0) port = WirelessAdbPort.find(context) ?: 0
        check(port > 0) { "wireless debugging is on but its port was not found" }
        WirelessAdbPort.remember(port)

        if (canConnect(port)) {
            setPaired()
            return "trusted this network, already paired"
        }

        pair(context, knownPort = port)
        check(canConnect(port)) { "paired, but the TLS connection was still refused" }
        setPaired()
        return "trusted this network and paired"
    }

    /**
     * Runs one shell command over wireless debugging. Works while the server is
     * down, as long as this network was trusted in the current boot.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    fun runShell(context: Context, command: String, holdUntilBinder: Boolean = false): ShellResult {
        check(isPaired()) { "not paired yet: start Huzuku over USB once" }
        // Android may still trust a network the user has made Huzuku forget.
        check(trustedNetworks().isNotEmpty()) { "no Wi-Fi network is trusted" }
        check(isOnWifi(context)) { "not connected to Wi-Fi" }

        if (!isWirelessDebuggingOn(context)) {
            // Losing Wi-Fi switches it off; the trust survives within a boot.
            Settings.Global.putInt(context.contentResolver, SETTING_ADB_WIFI_ENABLED, 1)
            if (!staysOn(context)) throw NetworkRefusedException()
        }

        val key = key()
        var last: Exception? = null
        for (port in WirelessAdbPort.candidates(context)) {
            try {
                val output = StringBuilder()
                var binderUp = false
                client(port, key).use { client ->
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

    private fun client(port: Int, key: AdbKey) =
        AdbClient("127.0.0.1", port, key, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS, requireTls = true)

    private fun canConnect(port: Int): Boolean = try {
        client(port, key()).use { client ->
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
     * spaced at least a minute apart. Both facts are written to disk first, because
     * EMUI may kill this process while a session is open, and the session outlives it.
     */
    @SuppressLint("ApplySharedPref")
    @RequiresApi(Build.VERSION_CODES.R)
    private fun pair(context: Context, knownPort: Int) {
        synchronized(pairingLock) {
            val now = System.currentTimeMillis()
            val sinceLast = now - preferences.getLong(KEY_LAST_PAIRING, 0L)
            if (sinceLast in 0 until PAIRING_MIN_INTERVAL_MS) {
                throw PairingTooSoonException(PAIRING_MIN_INTERVAL_MS - sinceLast)
            }

            // Left open by a process that was killed. Harmless if it is already gone.
            if (preferences.getBoolean(KEY_PAIRING_OPEN, false)) closePairing()

            val before = WirelessAdbPort.scanLoopback().toSet()
            // Locale.ROOT: some languages would format this with non-ASCII digits.
            val code = String.format(Locale.ROOT, "%06d", SecureRandom().nextInt(1_000_000))
            preferences.edit().putLong(KEY_LAST_PAIRING, now).putBoolean(KEY_PAIRING_OPEN, true).commit()
            try {
                serviceCall("enablePairingByQrCode", TX_ENABLE_PAIRING_BY_QR_CODE, "s16", PAIRING_SERVICE_NAME, "s16", code)
                val port = WirelessAdbPort.discover(context, AdbMdns.TLS_PAIRING, 3_000L)
                    ?: (WirelessAdbPort.scanLoopback() - before - knownPort).firstOrNull()
                    ?: error("the pairing port was not found")
                val ok = AdbPairingClient("127.0.0.1", port, code, key(), CONNECT_TIMEOUT_MS, PAIRING_READ_TIMEOUT_MS)
                    .use { it.start() }
                check(ok) { "pairing was rejected" }
                // A successful pairing ends the session by itself.
                preferences.edit().putBoolean(KEY_PAIRING_OPEN, false).apply()
                Log.i(TAG, "paired on port $port")
            } catch (e: Exception) {
                // Close our session so a later attempt never opens a second one.
                try {
                    closePairing()
                } catch (e2: Exception) {
                    Log.w(TAG, "disablePairing", e2)
                }
                throw e
            }
        }
    }

    private fun closePairing() {
        serviceCall("disablePairing", TX_DISABLE_PAIRING)
        preferences.edit().putBoolean(KEY_PAIRING_OPEN, false).apply()
    }

    private fun allowWirelessDebugging(bssid: String) {
        // allowWirelessDebugging(boolean alwaysAllow, String bssid)
        serviceCall("allowWirelessDebugging", TX_ALLOW_WIRELESS_DEBUGGING, "i32", "1", "s16", bssid)
    }

    private fun wirelessPort(): Int = try {
        ServiceCallReply.int(serviceCall("getAdbWirelessPort", TX_GET_ADB_WIRELESS_PORT))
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
    private fun serviceCall(method: String, fallback: Int, vararg args: String): List<String> {
        require(args.all { it.matches(Regex("[A-Za-z0-9:._-]+")) }) { "unsafe service call argument" }
        @Suppress("DEPRECATION")
        val code = SystemServiceHelper.getTransactionCode(ADB_MANAGER_STUB, method) ?: fallback
        return ServiceCallReply.words(method, shell("service call adb $code ${args.joinToString(" ")}"))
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

    /**
     * Whether wireless debugging is on and stays on. On a network it doesn't trust,
     * Android accepts the setting and switches it back off a moment later, so seeing
     * it on once proves nothing.
     */
    private fun staysOn(context: Context): Boolean {
        val end = SystemClock.elapsedRealtime() + 4_000L
        var onSince = -1L
        while (true) {
            val now = SystemClock.elapsedRealtime()
            if (!isWirelessDebuggingOn(context)) onSince = -1L
            else if (onSince < 0) onSince = now
            else if (now - onSince >= 1_500L) return true
            if (now >= end) return false
            Thread.sleep(100)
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
