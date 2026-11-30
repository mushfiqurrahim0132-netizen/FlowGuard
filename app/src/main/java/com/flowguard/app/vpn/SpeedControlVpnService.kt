package com.flowguard.app.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import com.flowguard.app.MainActivity
import com.flowguard.app.data.FlowGuardConfig
import com.flowguard.app.data.NetworkType
import com.flowguard.app.data.RulesRepository
import com.flowguard.app.network.NetworkMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class SpeedControlVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.flowguard.app.action.START_VPN"
        const val ACTION_STOP = "com.flowguard.app.action.STOP_VPN"

        private const val CHANNEL_ID = "flowguard_vpn_status"
        private const val NOTIFICATION_ID = 1001
        private const val USAGE_FLUSH_INTERVAL_MS = 5_000L
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var rulesRepository: RulesRepository
    private lateinit var networkMonitor: NetworkMonitor
    private lateinit var notificationManager: NotificationManager

    private var tunInterface: ParcelFileDescriptor? = null
    private var packetRouter: PacketRouter? = null
    private var rulesObserverJob: Job? = null
    private var notificationObserverJob: Job? = null

    private val isRunning = AtomicBoolean(false)
    private val pendingUsageRx = AtomicLong(0L)
    private val pendingUsageTx = AtomicLong(0L)
    private val lastUsageFlushMs = AtomicLong(0L)

    // Reusable paints for status bar real-time speed icon
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 34f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 20f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    override fun onCreate() {
        super.onCreate()
        rulesRepository = RulesRepository.getInstance(applicationContext)
        networkMonitor = NetworkMonitor.getInstance(applicationContext)
        notificationManager = getSystemService(NotificationManager::class.java)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return when (intent?.action) {
            ACTION_STOP -> {
                stopVpnTunnel()
                stopSelf()
                START_NOT_STICKY
            }
            else -> {
                startVpnTunnel()
                START_STICKY
            }
        }
    }

    override fun onRevoke() {
        stopVpnTunnel()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopVpnTunnel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startVpnTunnel() {
        if (!isRunning.compareAndSet(false, true)) return

        networkMonitor.startMonitoring()

        val initialNotification = buildNotification(
            networkType = networkMonitor.networkType.value,
            dlBps = 0L,
            ulBps = 0L
        )
        startForegroundCompat(initialNotification)

        val pfd = establishVpnInterface()
        if (pfd == null) {
            isRunning.set(false)
            networkMonitor.setVpnStopped()
            serviceScope.launch { rulesRepository.setVpnEnabled(false) }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        tunInterface = pfd

        lastUsageFlushMs.set(System.currentTimeMillis())

        val router = PacketRouter(
            context = applicationContext,
            tunFd = pfd,
            protectSocket = { socket -> protect(socket) },
            protectDatagram = { datagram -> protect(datagram) },
            onStatsSample = { dlBps, ulBps, totalRx, totalTx, deltaRx, deltaTx, droppedIpv6 ->
                networkMonitor.updateSpeedStats(
                    downloadBytesPerSec = dlBps,
                    uploadBytesPerSec = ulBps,
                    totalSessionRxBytes = totalRx,
                    totalSessionTxBytes = totalTx,
                    droppedIpv6Packets = droppedIpv6,
                    isVpnRunning = true
                )
                accumulateAndMaybeFlushUsage(deltaRx, deltaTx)
            }
        )
        packetRouter = router
        router.start()

        serviceScope.launch {
            rulesRepository.setVpnEnabled(true)
        }

        rulesObserverJob?.cancel()
        rulesObserverJob = serviceScope.launch {
            combine(
                rulesRepository.configFlow,
                networkMonitor.networkType
            ) { config: FlowGuardConfig, netType: NetworkType ->
                config to netType
            }.collect { (config, netType) ->
                packetRouter?.updateRules(
                    networkType = netType,
                    limits = config.globalLimits,
                    rules = config.appRules
                )
            }
        }

        notificationObserverJob?.cancel()
        notificationObserverJob = serviceScope.launch {
            combine(
                networkMonitor.speedStats,
                networkMonitor.networkType
            ) { stats, netType ->
                stats to netType
            }.collect { (stats, netType) ->
                if (isRunning.get() && stats.isVpnRunning) {
                    val updated = buildNotification(
                        networkType = netType,
                        dlBps = stats.downloadBytesPerSec,
                        ulBps = stats.uploadBytesPerSec
                    )
                    notificationManager.notify(NOTIFICATION_ID, updated)
                }
            }
        }
    }

    private fun stopVpnTunnel() {
        if (!isRunning.compareAndSet(true, false)) return

        rulesObserverJob?.cancel()
        rulesObserverJob = null
        notificationObserverJob?.cancel()
        notificationObserverJob = null

        packetRouter?.stop()
        packetRouter = null

        try {
            tunInterface?.close()
        } catch (_: Exception) {
        }
        tunInterface = null

        flushPendingUsageNow()
        networkMonitor.setVpnStopped()

        serviceScope.launch {
            rulesRepository.setVpnEnabled(false)
        }

        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun establishVpnInterface(): ParcelFileDescriptor? {
        return try {
            val builder = Builder()
                .setSession("FlowGuard")
                .setMtu(1500)
                .addAddress("10.0.0.2", 32)
                .addRoute("0.0.0.0", 0)
                .addAddress("fd00:1:fd00:1::2", 128)
                .addRoute("::", 0)
                .addDnsServer("8.8.8.8")
                .addDnsServer("1.1.1.1")
                .addDisallowedApplication(packageName)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }

            builder.establish()
        } catch (_: Exception) {
            null
        }
    }

    private fun accumulateAndMaybeFlushUsage(deltaRx: Long, deltaTx: Long) {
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
        val netType = networkMonitor.networkType.value
        if (netType == NetworkType.NONE) return
        serviceScope.launch {
            rulesRepository.addUsageBytes(netType, rx, tx)
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "FlowGuard Live Speed",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows real-time internet speed in the status bar while FlowGuard is active"
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun createSpeedStatusBarIcon(totalBytesPerSec: Long): IconCompat {
        val (topText, bottomText) = when {
            totalBytesPerSec < 1024L -> totalBytesPerSec.toString() to "B/s"
            totalBytesPerSec < 1024L * 1024L -> {
                val kb = totalBytesPerSec / 1024.0
                val str = if (kb >= 100.0) String.format(Locale.US, "%.0f", kb)
                else String.format(Locale.US, "%.1f", kb)
                str to "KB/s"
            }
            else -> {
                val mb = totalBytesPerSec / (1024.0 * 1024.0)
                val str = if (mb >= 10.0) String.format(Locale.US, "%.0f", mb)
                else String.format(Locale.US, "%.1f", mb)
                str to "MB/s"
            }
        }

        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawText(topText, 32f, 34f, valuePaint)
        canvas.drawText(bottomText, 32f, 58f, unitPaint)
        return IconCompat.createWithBitmap(bitmap)
    }

    private fun buildNotification(
        networkType: NetworkType,
        dlBps: Long,
        ulBps: Long
    ): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SpeedControlVpnService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val networkLabel = when (networkType) {
            NetworkType.WIFI -> "Wi-Fi"
            NetworkType.MOBILE -> "Mobile Data"
            NetworkType.NONE -> "Offline"
        }

        val totalSpeed = dlBps + ulBps
        val speedLine = "$networkLabel  •  ↓ ${formatRate(dlBps)}  ↑ ${formatRate(ulBps)}"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(createSpeedStatusBarIcon(totalSpeed))
            .setContentTitle("FlowGuard • ${formatRate(totalSpeed)}")
            .setContentText(speedLine)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun formatRate(bytesPerSec: Long): String {
        return when {
            bytesPerSec < 1024L -> "$bytesPerSec B/s"
            bytesPerSec < 1024L * 1024L -> String.format(Locale.US, "%.1f KB/s", bytesPerSec / 1024.0)
            else -> String.format(Locale.US, "%.2f MB/s", bytesPerSec / (1024.0 * 1024.0))
        }
    }
}
