package com.flowguard.app.network

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.TrafficStats
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.flowguard.app.MainActivity
import com.flowguard.app.data.NetworkType
import com.flowguard.app.data.RulesRepository
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Lightweight standalone live internet speed indicator service.
 * - Uses Android TrafficStats API (NO VpnService, NO VPN key icon in status bar).
 * - Runs alongside any third-party VPN app with zero conflicts.
 * - Automatically yields to SpeedControlVpnService when Shaper or WARP VPN is turned ON.
 * - Supports "Hide when offline": hides status bar speed icon cleanly when internet disconnects
 *   and restores it automatically on reconnect without Android 12-15 FGS crashes.
 */
class LiveSpeedService : Service() {

    companion object {
        const val ACTION_START = "com.flowguard.app.action.LIVE_SPEED_START"
        const val ACTION_STOP = "com.flowguard.app.action.LIVE_SPEED_STOP"
        const val ACTION_STOP_FOR_VPN = "com.flowguard.app.action.LIVE_SPEED_STOP_FOR_VPN"
        const val ACTION_UPDATE_SETTINGS = "com.flowguard.app.action.LIVE_SPEED_UPDATE"
        const val EXTRA_DISABLE_PREF = "extra_disable_pref"

        private const val CHANNEL_ACTIVE_ID = "flowguard_live_speed_active"
        private const val CHANNEL_HIDDEN_ID = "flowguard_live_speed_hidden"
        private const val NOTIFICATION_ID = 1002
        private const val SAMPLE_INTERVAL_MS = 1_000L
        private const val USAGE_FLUSH_INTERVAL_MS = 5_000L
        private const val MAX_SANE_BYTES_PER_SEC = 2L * 1024L * 1024L * 1024L
    }

    @Volatile
    private var rulesRepository: RulesRepository? = null
    @Volatile
    private var networkMonitor: NetworkMonitor? = null
    @Volatile
    private var notificationManager: NotificationManager? = null
    @Volatile
    private var powerManager: PowerManager? = null

    private val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + exceptionHandler)

    private var samplingJob: Job? = null
    private var configObserverJob: Job? = null
    private var networkObserverJob: Job? = null

    private val isRunning = AtomicBoolean(false)
    private val isForegroundShown = AtomicBoolean(false)

    @Volatile
    private var hideWhenOffline: Boolean = true
    @Volatile
    private var lastNotificationWasHidden: Boolean = false

    private val sessionRxTotal = AtomicLong(0L)
    private val sessionTxTotal = AtomicLong(0L)
    private val pendingUsageRx = AtomicLong(0L)
    private val pendingUsageTx = AtomicLong(0L)
    private val lastUsageFlushMs = AtomicLong(0L)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        rulesRepository = RulesRepository.getInstance(applicationContext)
        networkMonitor = NetworkMonitor.getInstance(applicationContext)
        notificationManager = getSystemService(NotificationManager::class.java)
        powerManager = getSystemService(PowerManager::class.java)
        createNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START

        when (action) {
            ACTION_STOP -> {
                val disablePref = intent?.getBooleanExtra(EXTRA_DISABLE_PREF, false) ?: false
                if (disablePref) {
                    serviceScope.launch {
                        rulesRepository?.setStandaloneSpeedMeterEnabled(false)
                    }
                }
                stopMeterAndSelf()
                return START_NOT_STICKY
            }

            ACTION_STOP_FOR_VPN -> {
                stopMeterAndSelf()
                return START_NOT_STICKY
            }

            ACTION_UPDATE_SETTINGS -> {
                if (!isRunning.get()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                refreshNotificationForCurrentNetwork()
                return START_STICKY
            }

            else -> {
                // Satisfy Android 12-15 startForegroundService 5-second contract immediately
                val netType = networkMonitor?.networkType?.value ?: NetworkType.NONE
                if (isForegroundShown.compareAndSet(false, true)) {
                    val startHidden = (netType == NetworkType.NONE && hideWhenOffline)
                    val initialNotification = if (startHidden) {
                        lastNotificationWasHidden = true
                        buildOfflineHiddenNotification()
                    } else {
                        lastNotificationWasHidden = false
                        buildActiveNotification(netType, 0L, 0L)
                    }
                    startForegroundCompat(initialNotification)
                }

                // If VPN service is already active, yield immediately to avoid duplicate notifications
                if (networkMonitor?.speedStats?.value?.isServiceRunning == true) {
                    stopMeterAndSelf()
                    return START_NOT_STICKY
                }

                startMonitoringLoops()
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        stopMonitoringLoops()
        flushPendingUsageNow()
        networkMonitor?.setSpeedMeterStopped()
        safeStopForeground()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startMonitoringLoops() {
        if (!isRunning.compareAndSet(false, true)) return

        val monitor = networkMonitor ?: return
        val repo = rulesRepository ?: return

        monitor.startMonitoring()
        sessionRxTotal.set(0L)
        sessionTxTotal.set(0L)
        lastUsageFlushMs.set(System.currentTimeMillis())

        monitor.updateStandaloneSpeedStats(
            downloadBytesPerSec = 0L,
            uploadBytesPerSec = 0L,
            totalSessionRxBytes = 0L,
            totalSessionTxBytes = 0L,
            isSpeedMeterRunning = true
        )

        configObserverJob?.cancel()
        configObserverJob = serviceScope.launch {
            repo.configFlow.collect { cfg ->
                hideWhenOffline = cfg.hideSpeedMeterWhenOffline
                if (!cfg.standaloneSpeedMeterEnabled && isRunning.get()) {
                    stopMeterAndSelf()
                } else {
                    refreshNotificationForCurrentNetwork()
                }
            }
        }

        networkObserverJob?.cancel()
        networkObserverJob = serviceScope.launch {
            monitor.networkType.collect {
                if (isRunning.get()) {
                    refreshNotificationForCurrentNetwork()
                }
            }
        }

        samplingJob?.cancel()
        samplingJob = serviceScope.launch {
            var prevRx = safeTrafficStat { TrafficStats.getTotalRxBytes() }
            var prevTx = safeTrafficStat { TrafficStats.getTotalTxBytes() }
            var prevTimeNs = SystemClock.elapsedRealtimeNanos()

            var smoothDl = 0.0
            var smoothUl = 0.0
            var silentDlTicks = 0
            var silentUlTicks = 0

            while (isActive && isRunning.get()) {
                delay(SAMPLE_INTERVAL_MS)
                if (!isRunning.get()) break

                // Yield automatically if FlowGuard VPN/Shaper started
                if (monitor.speedStats.value.isServiceRunning) {
                    stopMeterAndSelf()
                    break
                }

                val nowNs = SystemClock.elapsedRealtimeNanos()
                val curRx = safeTrafficStat { TrafficStats.getTotalRxBytes() }
                val curTx = safeTrafficStat { TrafficStats.getTotalTxBytes() }
                val dtSec = ((nowNs - prevTimeNs).coerceAtLeast(100_000_000L)).toDouble() / 1_000_000_000.0

                val rawDeltaRx = if (prevRx >= 0L && curRx >= prevRx) curRx - prevRx else 0L
                val rawDeltaTx = if (prevTx >= 0L && curTx >= prevTx) curTx - prevTx else 0L

                val netType = monitor.networkType.value
                val sliceRx = if (netType == NetworkType.NONE || rawDeltaRx > MAX_SANE_BYTES_PER_SEC) 0L else rawDeltaRx
                val sliceTx = if (netType == NetworkType.NONE || rawDeltaTx > MAX_SANE_BYTES_PER_SEC) 0L else rawDeltaTx

                val instDl = sliceRx.toDouble() / dtSec
                val instUl = sliceTx.toDouble() / dtSec

                if (sliceRx == 0L) {
                    silentDlTicks++
                    smoothDl = if (silentDlTicks >= 2) 0.0 else smoothDl * 0.25
                } else {
                    silentDlTicks = 0
                    smoothDl = if (smoothDl <= 1.0 || abs(instDl - smoothDl) > smoothDl * 0.45) {
                        instDl
                    } else {
                        smoothDl * 0.30 + instDl * 0.70
                    }
                }

                if (sliceTx == 0L) {
                    silentUlTicks++
                    smoothUl = if (silentUlTicks >= 2) 0.0 else smoothUl * 0.25
                } else {
                    silentUlTicks = 0
                    smoothUl = if (smoothUl <= 1.0 || abs(instUl - smoothUl) > smoothUl * 0.45) {
                        instUl
                    } else {
                        smoothUl * 0.30 + instUl * 0.70
                    }
                }

                val dlBps = smoothDl.toLong().coerceAtLeast(0L)
                val ulBps = smoothUl.toLong().coerceAtLeast(0L)
                val totRx = sessionRxTotal.addAndGet(sliceRx)
                val totTx = sessionTxTotal.addAndGet(sliceTx)

                monitor.updateStandaloneSpeedStats(
                    downloadBytesPerSec = dlBps,
                    uploadBytesPerSec = ulBps,
                    totalSessionRxBytes = totRx,
                    totalSessionTxBytes = totTx,
                    isSpeedMeterRunning = true
                )

                accumulateAndMaybeFlushUsage(netType, sliceRx, sliceTx)
                updateNotificationState(netType, dlBps, ulBps)

                prevRx = curRx
                prevTx = curTx
                prevTimeNs = nowNs
            }
        }
    }

    private fun refreshNotificationForCurrentNetwork() {
        val monitor = networkMonitor ?: return
        val netType = monitor.networkType.value
        val stats = monitor.speedStats.value
        val dl = if (netType == NetworkType.NONE) 0L else stats.downloadBytesPerSec
        val ul = if (netType == NetworkType.NONE) 0L else stats.uploadBytesPerSec
        updateNotificationState(netType, dl, ul)
    }

    private fun canSafelyDetachAndReattachForeground(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return try {
            powerManager?.isIgnoringBatteryOptimizations(packageName) == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun updateNotificationState(netType: NetworkType, dlBps: Long, ulBps: Long) {
        if (!isRunning.get()) return
        val shouldHide = (netType == NetworkType.NONE && hideWhenOffline)

        if (shouldHide) {
            if (canSafelyDetachAndReattachForeground()) {
                // Full removal from both status bar & notification shade until internet returns
                safeStopForeground()
                try {
                    notificationManager?.cancel(NOTIFICATION_ID)
                } catch (_: Throwable) {
                }
                lastNotificationWasHidden = true
            } else {
                // Android 12-15 standard battery mode: switch to IMPORTANCE_MIN hidden channel
                // so the status bar icon vanishes completely with 0% risk of background FGS crash
                if (!lastNotificationWasHidden || !isForegroundShown.get()) {
                    val hiddenNotif = buildOfflineHiddenNotification()
                    lastNotificationWasHidden = true
                    if (!isForegroundShown.get()) {
                        isForegroundShown.set(true)
                        startForegroundCompat(hiddenNotif)
                    } else {
                        try {
                            notificationManager?.notify(NOTIFICATION_ID, hiddenNotif)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
            return
        }

        // Internet is connected (or Hide-When-Offline is disabled): show active live speed icon
        val activeNotif = buildActiveNotification(netType, dlBps, ulBps)
        lastNotificationWasHidden = false
        if (!isForegroundShown.get()) {
            isForegroundShown.set(true)
            startForegroundCompat(activeNotif)
        } else {
            try {
                notificationManager?.notify(NOTIFICATION_ID, activeNotif)
            } catch (_: Throwable) {
            }
        }
    }

    private fun stopMonitoringLoops() {
        isRunning.set(false)
        samplingJob?.cancel()
        samplingJob = null
        configObserverJob?.cancel()
        configObserverJob = null
        networkObserverJob?.cancel()
        networkObserverJob = null
    }

    private fun stopMeterAndSelf() {
        stopMonitoringLoops()
        flushPendingUsageNow()
        networkMonitor?.setSpeedMeterStopped()
        safeStopForeground()
        try {
            notificationManager?.cancel(NOTIFICATION_ID)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    private fun safeTrafficStat(reader: () -> Long): Long {
        return try {
            val v = reader()
            if (v == TrafficStats.UNSUPPORTED.toLong() || v < 0L) -1L else v
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun accumulateAndMaybeFlushUsage(netType: NetworkType, deltaRx: Long, deltaTx: Long) {
        if (netType == NetworkType.NONE) return
        if (deltaRx > 0L) pendingUsageRx.addAndGet(deltaRx)
        if (deltaTx > 0L) pendingUsageTx.addAndGet(deltaTx)

        val now = System.currentTimeMillis()
        val prev = lastUsageFlushMs.get()
        if (now - prev >= USAGE_FLUSH_INTERVAL_MS && lastUsageFlushMs.compareAndSet(prev, now)) {
            flushPendingUsageNow()
        }
    }

    private fun flushPendingUsageNow() {
        val rx = pendingUsageRx.getAndSet(0L)
        val tx = pendingUsageTx.getAndSet(0L)
        if (rx <= 0L && tx <= 0L) return
        val netType = networkMonitor?.networkType?.value ?: NetworkType.NONE
        if (netType == NetworkType.NONE) return
        serviceScope.launch {
            rulesRepository?.addUsageBytes(netType, rx, tx)
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Throwable) {
            // Fallback: post standard notification if OS restricts background FGS promotion
            isForegroundShown.set(false)
            try {
                notificationManager?.notify(NOTIFICATION_ID, notification)
            } catch (_: Throwable) {
            }
        }
    }

    private fun safeStopForeground() {
        if (isForegroundShown.compareAndSet(true, false)) {
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Throwable) {
            }
        }
    }

    private fun createNotificationChannels() {
        val activeChannel = NotificationChannel(
            CHANNEL_ACTIVE_ID,
            "FlowGuard Live Speed Meter",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Displays real-time internet speed in the status bar without using VPN"
            setShowBadge(false)
        }

        val hiddenChannel = NotificationChannel(
            CHANNEL_HIDDEN_ID,
            "FlowGuard Offline Standby",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "Hides the status bar speed icon automatically when internet is disconnected"
            setShowBadge(false)
        }

        notificationManager?.createNotificationChannel(activeChannel)
        notificationManager?.createNotificationChannel(hiddenChannel)
    }

    private fun buildOpenAppIntent(): PendingIntent {
        return PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildTurnOffIntent(): PendingIntent {
        return PendingIntent.getService(
            this,
            11,
            Intent(this, LiveSpeedService::class.java).apply {
                action = ACTION_STOP
                putExtra(EXTRA_DISABLE_PREF, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildActiveNotification(
        networkType: NetworkType,
        dlBps: Long,
        ulBps: Long
    ): Notification {
        val networkLabel = when (networkType) {
            NetworkType.WIFI -> "Wi-Fi"
            NetworkType.MOBILE -> "Mobile"
            NetworkType.NONE -> "Offline"
        }

        val totalSpeed = dlBps + ulBps
        val speedLine = "$networkLabel • ↓ ${SpeedNotificationHelper.formatRate(dlBps)}  ↑ ${SpeedNotificationHelper.formatRate(ulBps)}"

        return NotificationCompat.Builder(this, CHANNEL_ACTIVE_ID)
            .setSmallIcon(SpeedNotificationHelper.createSpeedStatusBarIcon(totalSpeed))
            .setContentTitle("Speed • ${SpeedNotificationHelper.formatRate(totalSpeed)}")
            .setContentText(speedLine)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(buildOpenAppIntent())
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Turn Off", buildTurnOffIntent())
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun buildOfflineHiddenNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_HIDDEN_ID)
            .setSmallIcon(SpeedNotificationHelper.createTransparentIcon())
            .setContentTitle("FlowGuard Speed Meter")
            .setContentText("Paused while offline • Auto-shows when connected")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setContentIntent(buildOpenAppIntent())
            .build()
    }
}
