package moe.shizuku.manager.starter

import android.os.SystemClock
import moe.shizuku.manager.application
import rikka.shizuku.Shizuku
import java.io.File

object Starter {

    private val starterFile = File(application.applicationInfo.nativeLibraryDir, "libshizuku.so")

    val userCommand: String = starterFile.absolutePath

    val adbCommand = "adb shell $userCommand"

    val internalCommand = "$userCommand --apk=${application.applicationInfo.sourceDir}"

    fun adbTcpipCommand(): String = "adb tcpip 5555"

    /**
     * Waits for the new server's binder before the caller closes its ADB session.
     *
     * The starter returns as soon as it has forked the server. If the session is
     * closed right away, adbd tears it down while the server is still starting and
     * takes the half-started server with it (seen on Huawei over wireless
     * debugging: the session closed about 2 ms after the starter returned).
     */
    fun awaitBinder(timeoutMs: Long = 10_000L): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) {
            if (Shizuku.pingBinder()) return true
            try {
                Thread.sleep(200)
            } catch (e: InterruptedException) {
                break
            }
        }
        return Shizuku.pingBinder()
    }
}
