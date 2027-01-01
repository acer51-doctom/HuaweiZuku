package moe.shizuku.manager.adb

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.lifecycle.Observer
import moe.shizuku.manager.ShizukuSettings
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Finds the port of the wireless debugging (ADB over TLS) service on this device.
 *
 * mDNS is tried first, but some builds (seen on HarmonyOS 4.2) never see their own
 * advertisement even while a computer on the same network does. So the last port
 * that worked and a scan of the loopback ephemeral range are used as fallbacks.
 * Callers still have to check each candidate with a real ADB handshake.
 */
object WirelessAdbPort {

    private const val TAG = "WirelessAdbPort"
    private const val KEY_LAST_PORT = "wireless_adb_last_port"

    // adbd binds its TLS port in the kernel's default ephemeral range.
    private const val SCAN_FROM = 32768
    private const val SCAN_TO = 60999
    private const val SCAN_THREADS = 32
    private const val SCAN_CONNECT_TIMEOUT_MS = 200

    fun last(): Int = ShizukuSettings.getPreferences().getInt(KEY_LAST_PORT, 0)

    fun remember(port: Int) {
        if (port > 0 && port != last()) {
            ShizukuSettings.getPreferences().edit().putInt(KEY_LAST_PORT, port).apply()
        }
    }

    /** Candidate ports, most likely first. Blocks; call off the main thread. */
    fun candidates(context: Context, mdnsTimeoutMs: Long = 3_000L): List<Int> {
        val ports = LinkedHashSet<Int>()
        discover(context, AdbMdns.TLS_CONNECT, mdnsTimeoutMs)?.let { ports.add(it) }
        last().takeIf { it > 0 && isOpen(it) }?.let { ports.add(it) }
        if (ports.isEmpty()) {
            ports.addAll(scanLoopback())
        }
        Log.d(TAG, "candidates: $ports")
        return ports.toList()
    }

    /** One mDNS lookup of [serviceType] on this device, or null on timeout. */
    fun discover(context: Context, serviceType: String, timeoutMs: Long): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        var found: Int? = null
        val latch = CountDownLatch(1)
        val mdns = AdbMdns(context, serviceType, Observer { port ->
            if (port > 0 && found == null) {
                found = port
                latch.countDown()
            }
        })
        try {
            mdns.start()
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } finally {
            mdns.stop()
        }
        return found
    }

    /**
     * Open TCP ports on 127.0.0.1 in the ephemeral range. A closed loopback port
     * refuses at once, so the whole range takes a second or two.
     */
    fun scanLoopback(): List<Int> {
        val open = Collections.synchronizedList(ArrayList<Int>())
        val threads = (0 until SCAN_THREADS).map { offset ->
            Thread {
                var port = SCAN_FROM + offset
                while (port <= SCAN_TO) {
                    if (isOpen(port)) open.add(port)
                    port += SCAN_THREADS
                }
            }.apply { start() }
        }
        threads.forEach { it.join() }
        return open.sorted()
    }

    fun isOpen(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), SCAN_CONNECT_TIMEOUT_MS) }
        true
    } catch (e: Exception) {
        false
    }
}
