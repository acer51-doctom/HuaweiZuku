package moe.shizuku.manager.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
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
        private const val EXTRA_BSSID = "bssid"
        private const val CHANNEL_ID = "local_adb_recovery"
        private const val TRUST_CHANNEL_ID = "trust_wifi"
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

        /** The user approved the network with this BSSID. */
        fun trust(context: Context, bssid: String) {
            ContextCompat.startForegroundService(context.applicationContext, trustIntent(context, bssid))
        }

        private fun trustIntent(context: Context, bssid: String) =
            Intent(context, LocalAdbRecoveryService::class.java)
                .setAction(ACTION_TRUST_WIFI)
                .putExtra(EXTRA_BSSID, bssid)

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
        wirelessGate.reset()
        requestSetup("server up")
    }

    // A new Wi-Fi network has to be trusted before wireless debugging works on it,
    // and that needs the server, so do it while the server is up.
    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            wirelessGate.reset()
            if (Shizuku.pingBinder()) requestSetup("wifi connected")
            else wakeups.trySend(Unit)
        }

        override fun onLost(network: Network) {
            // Nothing left to approve. Android has switched wireless debugging off by now.
            if (!HuaweiWirelessAdb.isOnWifi(this@LocalAdbRecoveryService)) clearTrustPrompt()
        }
    }

    // Moving between access points of one network (mesh) is not a new connection, so the
    // callback above stays silent, but Android switches wireless debugging off.
    private val wirelessDebuggingObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            if (!HuaweiWirelessAdb.isWirelessDebuggingOn(this@LocalAdbRecoveryService) && Shizuku.pingBinder()) {
                requestSetup("access point changed", onlyIfMoved = true)
            }
        }
    }

    private class SetupRequest(val reason: String, val force: Boolean, val onlyIfMoved: Boolean)

    private val setupRequests = Channel<SetupRequest>(Channel.UNLIMITED)
    private var setupJob: Job? = null

    // Only touched by the coroutine that works through setupRequests.
    private var lastSetupBssid: String? = null
    private var lastSetupOk = 0L

    private val wirelessGate = WirelessRetryGate { SystemClock.elapsedRealtime() }
    private var lastWirelessFailure: String? = null

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.w(TAG, "binder dead — Huzuku server exited, scheduling recovery")
        wakeups.trySend(Unit)
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "onCreate")
        createNotificationChannels()
        // Left over from a killed instance; asked again below if it still applies.
        clearTrustPrompt()
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        if (HuaweiWirelessAdb.isApplicable()) {
            contentResolver.registerContentObserver(
                Settings.Global.getUriFor(HuaweiWirelessAdb.SETTING_ADB_WIFI_ENABLED), false, wirelessDebuggingObserver
            )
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

    /** Queues a set-up run. Nothing is dropped, so a tap on Trust always gets its turn. */
    private fun requestSetup(reason: String, force: Boolean = false, onlyIfMoved: Boolean = false) {
        setupRequests.trySend(SetupRequest(reason, force, onlyIfMoved))
    }

    /**
     * Trusts the current Wi-Fi and pairs if needed, so the server can later be
     * restarted over wireless debugging instead of port 5555. Runs while the
     * server is up; skipped if it just succeeded for the same access point.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun runSetup(request: SetupRequest) {
        // Give Android a moment to settle on the new access point.
        if (request.onlyIfMoved) delay(1_000L)
        if (!isEnabled() || !Shizuku.pingBinder()) return
        if (request.onlyIfMoved && !HuaweiWirelessAdb.isOnWifi(this)) return

        val reason = request.reason
        try {
            val network = HuaweiWirelessAdb.currentNetwork(this)
            // Same access point: the user switched wireless debugging off, so leave it off.
            if (request.onlyIfMoved && network.bssid == lastSetupBssid) return
            if (!request.force && network.bssid == lastSetupBssid && lastSetupOk != 0L
                && SystemClock.elapsedRealtime() - lastSetupOk < 60_000L
                && HuaweiWirelessAdb.isWirelessDebuggingOn(this)
            ) return
            lastSetupBssid = network.bssid
            lastSetupOk = 0L

            if (!HuaweiWirelessAdb.isApproved(network)) {
                showTrustPrompt(network)
                HuaweiWirelessAdb.recordStatus("set-up ($reason): this Wi-Fi is not trusted; tap Trust to use it")
                return
            }
            clearTrustPrompt()
            updateNotification(R.string.notification_tcp_recovery_wireless_setup)
            val result = HuaweiWirelessAdb.setUp(this, network)
            lastSetupOk = SystemClock.elapsedRealtime()
            wirelessGate.reset()
            HuaweiWirelessAdb.recordStatus("set-up ($reason): $result")
        } catch (e: HuaweiWirelessAdb.PairingTooSoonException) {
            HuaweiWirelessAdb.recordStatus("set-up ($reason): ${e.message}, trying again shortly")
            scope.launch {
                delay(e.waitMs)
                requestSetup(reason, force = true)
            }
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
            clearTrustPrompt()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val approvedBssid = intent?.takeIf { it.action == ACTION_TRUST_WIFI }?.getStringExtra(EXTRA_BSSID)
        if (approvedBssid != null) {
            // Approve the network the prompt was about, even if the phone has moved on since.
            HuaweiWirelessAdb.approve(approvedBssid)
            clearTrustPrompt()
            if (Shizuku.pingBinder()) {
                requestSetup("approved", force = true)
            } else {
                HuaweiWirelessAdb.recordStatus("Wi-Fi approved; it will be set up once Huzuku is started over USB")
            }
        }

        synchronized(notificationLock) {
            notificationsAllowed = true
            startForegroundCompat(
                notification(
                    if (Shizuku.pingBinder()) R.string.notification_tcp_recovery_running
                    else R.string.notification_tcp_recovery_waiting_adb
                )
            )
        }
        // Not earlier: a prompt is only shown once notifications are allowed.
        if (HuaweiWirelessAdb.isApplicable() && setupJob == null) {
            setupJob = scope.launch {
                for (request in setupRequests) runSetup(request)
            }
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
                    if (cause == "refused" && HuaweiWirelessAdb.isApplicable()) R.string.notification_tcp_recovery_port_closed
                    else if (cause == "refused") R.string.notification_tcp_recovery_port_closed_legacy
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
            && HuaweiWirelessAdb.isOnWifi(this) && mayTryWireless()
        ) {
            try {
                val result = HuaweiWirelessAdb.runShell(this, command, holdUntilBinder)
                wirelessGate.reset()
                lastWirelessFailure = null
                if (holdUntilBinder) recordRestart("wireless debugging", result.binderUp)
                return result.output
            } catch (e: Exception) {
                wirelessGate.onFailure(refused = e is HuaweiWirelessAdb.NetworkRefusedException)
                // This loop can fail for hours; only report what is new.
                val failure = e.message ?: e.toString()
                if (failure != lastWirelessFailure) {
                    lastWirelessFailure = failure
                    HuaweiWirelessAdb.recordStatus("wireless debugging unavailable ($failure), trying port $PORT")
                }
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

    /** False while backing off, unless wireless debugging has been switched on since it was refused. */
    private fun mayTryWireless(): Boolean =
        wirelessGate.canTry() || (wirelessGate.refused && HuaweiWirelessAdb.isWirelessDebuggingOn(this))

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

    private fun createNotificationChannels() {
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
        // Separate, so that the question is not as easy to miss as the ongoing notification.
        if (HuaweiWirelessAdb.isApplicable()) {
            manager.createNotificationChannel(
                NotificationChannel(
                    TRUST_CHANNEL_ID,
                    getString(R.string.notification_channel_trust_wifi),
                    NotificationManager.IMPORTANCE_DEFAULT
                )
            )
        }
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

    private fun showTrustPrompt(network: WifiNetwork) {
        synchronized(notificationLock) {
            if (!notificationsAllowed) return
            // Also offered on the home screen card, in case notifications are off or swiped away.
            HuaweiWirelessAdb.pendingNetwork = network
            val trust = PendingIntent.getService(
                this,
                1,
                trustIntent(this, network.bssid),
                PendingIntent.FLAG_UPDATE_CURRENT or
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            )
            val text = if (network.ssid != null) getString(R.string.notification_trust_wifi_message_named, network.ssid)
            else getString(R.string.notification_trust_wifi_message)
            getSystemService(NotificationManager::class.java).notify(
                TRUST_PROMPT_NOTIFICATION_ID,
                NotificationCompat.Builder(this, TRUST_CHANNEL_ID)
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

    private fun clearTrustPrompt() {
        HuaweiWirelessAdb.pendingNetwork = null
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
            clearTrustPrompt()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        Log.i(TAG, "onDestroy")
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        if (HuaweiWirelessAdb.isApplicable()) {
            contentResolver.unregisterContentObserver(wirelessDebuggingObserver)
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
