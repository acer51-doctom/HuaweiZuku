package moe.shizuku.manager.adb

/**
 * Decides when the recovery loop may try wireless debugging again.
 *
 * An attempt can cost a 3 s mDNS lookup and a scan of every local port, so it must not
 * run every 30 s for hours. That is what would happen after a reboot, when Android has
 * forgotten the trusted network and only a start over USB helps.
 */
internal class WirelessRetryGate(private val now: () -> Long) {

    private var failures = 0
    private var notBefore = 0L

    /** Whether the last failure was Android refusing to keep wireless debugging on. */
    @get:Synchronized
    var refused = false
        private set

    @Synchronized
    fun canTry(): Boolean = failures == 0 || now() >= notBefore

    /** Something changed (new Wi-Fi, server came up) or an attempt worked. */
    @Synchronized
    fun reset() {
        failures = 0
        notBefore = 0L
        refused = false
    }

    @Synchronized
    fun onFailure(refused: Boolean) {
        this.refused = refused
        failures++
        // adbd may just be restarting after an unplug, so other failures get a few quick retries.
        val step = if (refused) failures - 1 else failures - 1 - QUICK_RETRIES
        val delay = if (step < 0) 0L
        else (FIRST_DELAY_MS shl step.coerceAtMost(10)).coerceAtMost(MAX_DELAY_MS)
        notBefore = now() + delay
    }

    companion object {
        const val QUICK_RETRIES = 3
        const val FIRST_DELAY_MS = 30_000L
        const val MAX_DELAY_MS = 10 * 60_000L
    }
}
