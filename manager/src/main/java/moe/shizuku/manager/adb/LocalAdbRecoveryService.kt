package moe.shizuku.manager.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.utils.HuaweiUtils
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import kotlin.coroutines.coroutineContext

class LocalAdbRecoveryService : Service() {

    companion object {
        const val PORT = 5555

        private const val TAG = "LocalAdbRecovery"
        private const val ACTION_START = "com.acer51_doctom.huzuku.action.START_LOCAL_ADB_RECOVERY"
        private const val ACTION_STOP = "com.acer51_doctom.huzuku.action.STOP_LOCAL_ADB_RECOVERY"
        private const val ACTION_TRUST_WIFI = "com.acer51_doctom.huzuku.action.TRUST_WIFI"
        private const val CHANNEL_ID = "local_adb_recovery"
        private const val NOTIFICATION_ID = 1002
        private const val TRUST_PROMPT_NOTIFICATION_ID = 1003
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val READ_TIMEOUT_MS = 5_000
        private const val STARTUP_GRACE_MS = 15_000L
        private const val MAX_BACKOFF_MS = 30_000L
        private const val SERVER_PROBE_COMMAND =
            "if [ -x /system/bin/pidof ] || [ -x /system/bin/ps ]; then " +
                    "if /system/bin/pidof shizuku_server >/dev/null 2>&1 || " +
                    "/system/bin/ps -A 2>/dev/null | grep -q '[s]hizuku_server'; " +
                    "then echo RUNNING; else echo ABSENT; fi; else echo UNKNOWN; fi"
        private val START_IF_ABSENT_COMMAND =
            "if /system/bin/pidof shizuku_server >/dev/null 2>&1 || " +
                    "/system/bin/ps -A 2>/dev/null | grep -q '[s]hizuku_server'; " +
                    "then echo ALREADY_RUNNING; else ${Starter.internalCommand}; fi"

        const val KEY_ENABLED = "local_adb_recovery_enabled"

        fun isEnabled(): Boolean =
            ShizukuSettings.getPreferences().getBoolean(KEY_ENABLED, false)

        fun isApplicable(): Boolean = HuaweiUtils.isHuawei()

        fun setEnabled(enabled: Boolean) {
            ShizukuSettings.getPreferences().edit().putBoolean(KEY_ENABLED, enabled).apply()
        }

        fun start(context: Context) {
            Log.i(TAG, "start() requested")
            setEnabled(true)
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, LocalAdbRecoveryService::class.java).setAction(ACTION_START)
            )
        }

        fun ensureStarted(context: Context) {
            if (isApplicable() && isEnabled()) {
                Log.i(TAG, "ensureStarted(): applicable + enabled, starting service")
                ContextCompat.startForegroundService(
                    context.applicationContext,
                    Intent(context, LocalAdbRecoveryService::class.java).setAction(ACTION_START)
                )
            } else {
                Log.d(TAG, "ensureStarted(): skip (applicable=${isApplicable()}, enabled=${isEnabled()})")
            }
        }

        fun stop(context: Context) {
            Log.i(TAG, "stop() requested")
            setEnabled(false)
            context.stopService(Intent(context, LocalAdbRecoveryService::class.java))
        }
    }

    private enum class ServerProcessState {
        RUNNING,
        ABSENT,
        UNKNOWN
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    private var recoveryJob: Job? = null

    // Guards against the supervise loop re-posting the notification after it was removed.
    private val notificationLock = Any()
    private var notificationsAllowed = false

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "binder received — Huzuku is up")
        wakeups.trySend(Unit)
        setUpWirelessDebugging("server up")
    }

    // A new Wi-Fi network has to be trusted before wireless debugging works on it,
    // and that needs the server, so do it while the server is up.
    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (Shizuku.pingBinder()) setUpWirelessDebugging("wifi connected")
        }
    }

    private var wirelessSetupJob: Job? = null
    @Volatile
    private var lastWirelessSetupOk = 0L

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.w(TAG, "binder dead — Huzuku server exited, scheduling recovery")
        wakeups.trySend(Unit)
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "onCreate")
        createNotificationChannel()
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        if (HuaweiWirelessAdb.isApplicable()) {
            try {
                getSystemService(ConnectivityManager::class.java).registerNetworkCallback(
                    NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                    wifiCallback
                )
            } catch (e: Exception) {
                // Only means new networks are not trusted automatically; never fail the service.
                Log.w(TAG, "could not watch Wi-Fi", e)
            }
        }
    }

    /**
     * Trusts the current Wi-Fi and pairs if needed, so the server can later be
     * restarted over wireless debugging instead of port 5555. Runs while the
     * server is up; skipped if it succeeded in the last minute.
     */
    private fun setUpWirelessDebugging(reason: String, approveNew: Boolean = false) {
        if (!HuaweiWirelessAdb.isApplicable()) return
        if (!approveNew && SystemClock.elapsedRealtime() - lastWirelessSetupOk < 60_000L && lastWirelessSetupOk != 0L) return
        if (wirelessSetupJob?.isActive == true) return
        wirelessSetupJob = scope.launch {
            try {
                updateNotification(R.string.notification_tcp_recovery_wireless_setup)
                val result = HuaweiWirelessAdb.setUp(this@LocalAdbRecoveryService, approveNew)
                lastWirelessSetupOk = SystemClock.elapsedRealtime()
                cancelTrustPrompt()
                HuaweiWirelessAdb.recordStatus("set-up ($reason): $result")
            } catch (e: HuaweiWirelessAdb.NetworkNotApprovedException) {
                showTrustPrompt(e.ssid)
                HuaweiWirelessAdb.recordStatus("set-up ($reason): this Wi-Fi is not trusted; tap Trust in the notification to use it")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // Expected conditions (no Wi-Fi, untrusted network...) are IllegalStateException;
                // anything else gets its location, since some builds drop this app's logs.
                val where = if (e is IllegalStateException) "" else " at " + e.stackTrace.take(4)
                    .joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                HuaweiWirelessAdb.recordStatus("set-up failed ($reason): ${e.message ?: e}$where")
            } finally {
                wakeups.trySend(Unit)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Log.i(TAG, "onStartCommand: stopped from notification")
            setEnabled(false)
            recoveryJob?.cancel()
            removeNotification()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (!isApplicable()) {
            Log.i(TAG, "onStartCommand: not Huawei, nothing to do")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_START) {
            setEnabled(true)
        } else if (!isEnabled()) {
            Log.i(TAG, "onStartCommand: disabled by preference, stopping")
            cancelTrustPrompt()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_TRUST_WIFI) {
            // The user approved the current network from the prompt.
            cancelTrustPrompt()
            if (Shizuku.pingBinder()) {
                setUpWirelessDebugging("approved", approveNew = true)
            } else {
                HuaweiWirelessAdb.recordStatus("could not trust this Wi-Fi: Huzuku is not running, start it over USB")
            }
        }

        synchronized(notificationLock) {
            notificationsAllowed = true
            startForegroundCompat(notification(R.string.notification_tcp_recovery_waiting_adb))
        }
        if (recoveryJob?.isActive != true) {
            Log.i(TAG, "starting supervise loop")
            recoveryJob = scope.launch { supervise() }
        }
        return START_STICKY
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private suspend fun supervise() {
        var retryDelayMs = 1_000L
        var launchAttemptAt: Long? = null

        while (coroutineContext.isActive && isEnabled() && isApplicable()) {
            if (Shizuku.pingBinder()) {
                if (launchAttemptAt != null) {
                    Log.i(TAG, "binder is alive again after launch, resetting backoff")
                }
                launchAttemptAt = null
                retryDelayMs = 1_000L
                updateNotification(R.string.notification_tcp_recovery_running)
                awaitWakeup(5_000L)
                continue
            }

            try {
                when (probeServerProcess()) {
                    ServerProcessState.RUNNING -> {
                        Log.i(TAG, "probe: shizuku_server process exists but binder absent — waiting")
                        updateNotification(R.string.notification_tcp_recovery_waiting_server)
                        awaitWakeup(2_000L)
                    }
                    ServerProcessState.UNKNOWN -> {
                        Log.w(TAG, "probe: process state UNKNOWN, retrying in ${retryDelayMs} ms")
                        updateNotification(R.string.notification_tcp_recovery_waiting_adb)
                        awaitWakeup(retryDelayMs)
                        retryDelayMs = (retryDelayMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                    }
                    ServerProcessState.ABSENT -> {
                        val now = SystemClock.elapsedRealtime()
                        val startedAt = launchAttemptAt
                        if (startedAt != null) {
                            if (now - startedAt < STARTUP_GRACE_MS) {
                                Log.i(TAG, "within startup grace, waiting 1 s")
                                awaitWakeup(1_000L)
                                continue
                            }
                            Log.w(TAG, "startup grace expired without binder, backing off")
                            launchAttemptAt = null
                            retryDelayMs = (retryDelayMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                            awaitWakeup(retryDelayMs)
                            continue
                        }

                        Log.i(TAG, "probe: shizuku_server ABSENT, launching via local ADB")
                        updateNotification(R.string.notification_tcp_recovery_starting)
                        launchAttemptAt = now
                        startServerIfAbsent()
                        awaitWakeup(1_000L)
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val cause = describeAdbFailure(e)
                Log.w(TAG, "ADB operation failed ($cause), retry in ${retryDelayMs} ms", e)
                updateNotification(
                    if (cause == "refused") R.string.notification_tcp_recovery_port_closed
                    else R.string.notification_tcp_recovery_waiting_adb
                )
                awaitWakeup(retryDelayMs)
                retryDelayMs = (retryDelayMs * 2).coerceAtMost(MAX_BACKOFF_MS)
            }
        }
        Log.i(TAG, "supervise loop ended (active=${coroutineContext.isActive}, enabled=${isEnabled()})")
    }

    private fun describeAdbFailure(e: Throwable): String = when (e) {
        is ConnectException -> "refused"
        is SocketTimeoutException -> "timeout"
        else -> e::class.simpleName ?: "unknown"
    }

    private suspend fun probeServerProcess(): ServerProcessState {
        val result = runAdbShell(SERVER_PROBE_COMMAND).trim()
        return when {
            "RUNNING" in result -> ServerProcessState.RUNNING
            "ABSENT" in result -> ServerProcessState.ABSENT
            else -> ServerProcessState.UNKNOWN
        }
    }

    private suspend fun startServerIfAbsent() {
        runAdbShell(START_IF_ABSENT_COMMAND, holdUntilBinder = true)
    }

    /**
     * Runs a command through local ADB: wireless debugging first (encrypted, needs
     * the Wi-Fi to have been trusted this boot), then port 5555 if it is open.
     */
    private suspend fun runAdbShell(command: String, holdUntilBinder: Boolean = false): String {
        if (HuaweiWirelessAdb.isApplicable() && HuaweiWirelessAdb.isPaired()
            && HuaweiWirelessAdb.isOnWifi(this)
        ) {
            try {
                val result = HuaweiWirelessAdb.runShell(this, command, holdUntilBinder)
                if (holdUntilBinder) recordRestart("wireless debugging", result.binderUp)
                return result.output
            } catch (e: Exception) {
                HuaweiWirelessAdb.recordStatus("wireless debugging unavailable (${e.message ?: e}), trying port $PORT")
            }
        }
        val output = ByteArrayOutputStream()
        var binderUp = false
        val key = AdbKey(PreferenceAdbKeyStore(ShizukuSettings.getPreferences()), "Huzuku")
        AdbClient(
            "127.0.0.1",
            PORT,
            key,
            CONNECT_TIMEOUT_MS,
            READ_TIMEOUT_MS
        ).use { client ->
            client.connect()
            client.shellCommand(command) { data ->
                if (output.size() < 16_384) {
                    output.write(data, 0, minOf(data.size, 16_384 - output.size()))
                }
            }
            if (holdUntilBinder) binderUp = Starter.awaitBinder()
        }
        if (holdUntilBinder && HuaweiWirelessAdb.isApplicable()) recordRestart("port $PORT", binderUp)
        return String(output.toByteArray(), StandardCharsets.UTF_8)
    }

    /** The supervise loop re-checks the binder itself; this only keeps the status honest. */
    private fun recordRestart(via: String, binderUp: Boolean) {
        HuaweiWirelessAdb.recordStatus(
            if (binderUp) "restarted the server over $via"
            else "sent the start command over $via, but the server did not come up within 10 s"
        )
    }

    private suspend fun awaitWakeup(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) {
            wakeups.receive()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_tcp_recovery),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
        )
    }

    private fun notification(message: Int): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_wadb_24)
            .setContentTitle(getString(R.string.notification_tcp_recovery_title))
            .setContentText(getString(message))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                R.drawable.ic_close_24,
                getString(R.string.home_huawei_recovery_stop),
                stopPendingIntent()
            )
            .build()

    private fun stopPendingIntent(): PendingIntent =
        PendingIntent.getService(
            this,
            0,
            Intent(this, LocalAdbRecoveryService::class.java).setAction(ACTION_STOP),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        )

    private fun showTrustPrompt(ssid: String?) {
        synchronized(notificationLock) {
            if (!notificationsAllowed) return
            val trust = PendingIntent.getService(
                this,
                1,
                Intent(this, LocalAdbRecoveryService::class.java).setAction(ACTION_TRUST_WIFI),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            )
            val text = if (ssid != null) getString(R.string.notification_trust_wifi_message_named, ssid)
            else getString(R.string.notification_trust_wifi_message)
            getSystemService(NotificationManager::class.java).notify(
                TRUST_PROMPT_NOTIFICATION_ID,
                NotificationCompat.Builder(this, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_wadb_24)
                    .setContentTitle(getString(R.string.notification_trust_wifi_title))
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setOnlyAlertOnce(true)
                    .setAutoCancel(true)
                    .addAction(R.drawable.ic_wadb_24, getString(R.string.notification_trust_wifi_action), trust)
                    .build()
            )
        }
    }

    private fun cancelTrustPrompt() {
        getSystemService(NotificationManager::class.java).cancel(TRUST_PROMPT_NOTIFICATION_ID)
    }

    private fun updateNotification(message: Int) {
        synchronized(notificationLock) {
            if (!notificationsAllowed) return
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification(message))
        }
    }

    private fun removeNotification() {
        synchronized(notificationLock) {
            notificationsAllowed = false
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            // Also clears a notification left behind by a previous, killed instance.
            getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
            cancelTrustPrompt()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        Log.i(TAG, "onDestroy")
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        if (HuaweiWirelessAdb.isApplicable()) {
            try {
                getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(wifiCallback)
            } catch (_: Exception) {
            }
        }
        scope.cancel()
        removeNotification()
        wakeups.close()
        super.onDestroy()
    }
}
