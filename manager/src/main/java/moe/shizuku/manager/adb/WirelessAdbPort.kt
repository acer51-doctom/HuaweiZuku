package moe.shizuku.manager.adb

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.lifecycle.Observer
import moe.shizuku.manager.ShizukuSettings
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Finds the port of the wireless debugging (ADB over TLS) service on this device.
 *
 * The last port that worked is tried first because checking it is instant, then mDNS.
 * Some builds (seen on HarmonyOS 4.2) never see their own advertisement even while a
 * computer on the same network does, so a scan of the loopback ephemeral range is the
 * last resort. Callers still have to check each candidate with a real ADB handshake.
 */
object WirelessAdbPort {

    private const val TAG = "WirelessAdbPort"
    private const val KEY_LAST_PORT = "wireless_adb_last_port"

    // adbd binds its TLS port in the kernel's default ephemeral range.
    private const val SCAN_FROM = 32768
    private const val SCAN_TO = 60999
    private const val SCAN_THREADS = 32
    private const val SCAN_CONNECT_TIMEOUT_MS = 200

    fun last(): Int = ShizukuSettings.getLocalPreferences().getInt(KEY_LAST_PORT, 0)

    fun remember(port: Int) {
        if (port > 0 && port != last()) {
            ShizukuSettings.getLocalPreferences().edit().putInt(KEY_LAST_PORT, port).apply()
        }
    }

    /**
     * Ports that answer like wireless debugging, most likely first. Lazy: the slower
     * steps only run if the caller rejects the earlier ports. Iterating blocks; do it
     * off the main thread.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    fun candidates(context: Context, mdnsTimeoutMs: Long = 3_000L): Sequence<Int> = sequence {
        last().takeIf { it > 0 }?.let { yield(it) }
        discover(context, AdbMdns.TLS_CONNECT, mdnsTimeoutMs)?.let { yield(it) }
        yieldAll(scanLoopback())
    }.distinct().filter { isAdbTls(it) }.onEach { Log.d(TAG, "candidate: $it") }

    /** One mDNS lookup of [serviceType] on this device, or null on timeout. */
    @RequiresApi(Build.VERSION_CODES.R)
    fun discover(context: Context, serviceType: String, timeoutMs: Long): Int? {
        if (timeoutMs <= 0) return null
        val found = AtomicReference<Int?>()
        val latch = CountDownLatch(1)
        val mdns = AdbMdns(context, serviceType, Observer { port ->
            if (port > 0 && found.compareAndSet(null, port)) latch.countDown()
        })
        try {
            mdns.start()
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } finally {
            mdns.stop()
        }
        return found.get()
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

    /** The most likely wireless debugging port, or null. Blocks; call off the main thread. */
    @RequiresApi(Build.VERSION_CODES.R)
    fun find(context: Context, mdnsTimeoutMs: Long = 3_000L): Int? =
        candidates(context, mdnsTimeoutMs).firstOrNull()

    /**
     * Quick check that [port] is adbd's TLS port: it answers our CNXN with STLS.
     * Does not authenticate, so it works before pairing too.
     */
    fun isAdbTls(port: Int): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 1_000)
            socket.soTimeout = 1_500
            socket.getOutputStream().apply {
                write(AdbMessage(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.A_MAXDATA, "host::").toByteArray())
                flush()
            }
            val header = ByteArray(AdbMessage.HEADER_LENGTH)
            DataInputStream(socket.getInputStream()).readFully(header)
            ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).int == AdbProtocol.A_STLS
        }
    } catch (e: Exception) {
        false
    }

    fun isOpen(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), SCAN_CONNECT_TIMEOUT_MS) }
        true
    } catch (e: Exception) {
        false
    }
}
