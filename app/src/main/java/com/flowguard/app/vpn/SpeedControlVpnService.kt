package com.flowguard.app.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.flowguard.app.MainActivity
import com.flowguard.app.data.EncryptionMode
import com.flowguard.app.data.FlowGuardConfig
import com.flowguard.app.data.NetworkType
import com.flowguard.app.data.RulesRepository
import com.flowguard.app.network.EncryptionState
import com.flowguard.app.network.EncryptionStatus
import com.flowguard.app.network.LiveSpeedService
import com.flowguard.app.network.NetworkMonitor
import com.flowguard.app.network.SpeedNotificationHelper
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class SpeedControlVpnService : VpnService() {

    companion object {
        const val ACTION_SET_SHAPER = "com.flowguard.app.action.SET_SHAPER"
        const val ACTION_SET_ENCRYPTION = "com.flowguard.app.action.SET_ENCRYPTION"
        const val ACTION_RECONNECT_ENCRYPTION = "com.flowguard.app.action.RECONNECT_ENCRYPTION"
        const val ACTION_STOP_ALL = "com.flowguard.app.action.STOP_ALL"
        const val EXTRA_ENABLED = "extra_enabled"

        private const val CHANNEL_ID = "flowguard_vpn_status"
        private const val NOTIFICATION_ID = 1001
        private const val USAGE_FLUSH_INTERVAL_MS = 5_000L
        // Unified 1280 MTU prevents QUIC/HTTP3 & post-quantum TLS fragmentation drops inside WARP
        private const val TUN_MTU = 1280
        private const val WG_MTU = 1280
    }

    @Volatile
    private var rulesRepository: RulesRepository? = null
    @Volatile
    private var networkMonitor: NetworkMonitor? = null
    @Volatile
    private var notificationManager: NotificationManager? = null

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        networkMonitor?.updateEncryptionStatus(
            EncryptionStatus(
                state = EncryptionState.ERROR,
                detailMessage = throwable.message ?: "VPN service error — tap to retry"
            )
        )
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + exceptionHandler)

    private var tunInterface: ParcelFileDescriptor? = null
    private var packetRouter: PacketRouter? = null
    private var rulesObserverJob: Job? = null
    private var notificationObserverJob: Job? = null
    private var networkHandoffJob: Job? = null
    private var encryptionConnectJob: Job? = null

    private val isServiceActive = AtomicBoolean(false)
    private val isForegroundShown = AtomicBoolean(false)
    private val shaperDesired = AtomicBoolean(false)
    private val encryptionDesired = AtomicBoolean(false)

    private val pendingUsageRx = AtomicLong(0L)
    private val pendingUsageTx = AtomicLong(0L)
    private val lastUsageFlushMs = AtomicLong(0L)

    override fun onCreate() {
        super.onCreate()
        rulesRepository = RulesRepository.getInstance(applicationContext)
        networkMonitor = NetworkMonitor.getInstance(applicationContext)
        notificationManager = getSystemService(NotificationManager::class.java)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val action = intent?.action
            val enableExtra = intent?.getBooleanExtra(EXTRA_ENABLED, false) ?: false

            // Satisfy Android 12/13/14/15 startForegroundService 5-second contract immediately
            if ((enableExtra && (action == ACTION_SET_SHAPER || action == ACTION_SET_ENCRYPTION)) ||
                action == ACTION_RECONNECT_ENCRYPTION
            ) {
                ensureForegroundNotification()
            }

            when (action) {
                ACTION_STOP_ALL -> {
                    shaperDesired.set(false)
                    encryptionDesired.set(false)
                    serviceScope.launch {
                        rulesRepository?.setStandaloneSpeedMeterEnabled(false)
                    }
                    stopAllServices(preserveEncryptionStatus = false, handoffToStandaloneMeter = false)
                    stopSelf()
                    return START_NOT_STICKY
                }
                ACTION_SET_SHAPER -> {
                    shaperDesired.set(enableExtra)
                    serviceScope.launch { rulesRepository?.setShaperEnabled(enableExtra) }
                    applyDesiredFeatureStates()
                }
                ACTION_SET_ENCRYPTION -> {
                    encryptionDesired.set(enableExtra)
                    serviceScope.launch { rulesRepository?.setEncryptionEnabled(enableExtra) }
                    applyDesiredFeatureStates()
                }
                ACTION_RECONNECT_ENCRYPTION -> {
                    if (encryptionDesired.get() && isServiceActive.get()) {
                        startOrReloadEncryption()
                    } else if (!shaperDesired.get() && !encryptionDesired.get()) {
                        stopAllServices(preserveEncryptionStatus = false, handoffToStandaloneMeter = true)
                        stopSelf()
                        return START_NOT_STICKY
                    }
                }
                else -> {
                    serviceScope.launch {
                        val repo = rulesRepository ?: return@launch
                        val cfg = repo.configFlow.first()
                        shaperDesired.set(cfg.shaperEnabled)
                        encryptionDesired.set(cfg.encryptionEnabled)
                        applyDesiredFeatureStates()
                    }
                }
            }
        } catch (t: Throwable) {
            networkMonitor?.updateEncryptionStatus(
                EncryptionStatus(
                    state = EncryptionState.ERROR,
                    detailMessage = t.message ?: "Service error — please retry"
                )
            )
            if (!isServiceActive.get()) {
                safeStopForeground()
                stopSelf()
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        shaperDesired.set(false)
        encryptionDesired.set(false)
        stopAllServices(preserveEncryptionStatus = false, handoffToStandaloneMeter = true)
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopAllServices(preserveEncryptionStatus = true, handoffToStandaloneMeter = false)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun ensureForegroundNotification() {
        if (isForegroundShown.compareAndSet(false, true)) {
            val monitor = networkMonitor
            val initialNotification = buildNotification(
                networkType = monitor?.networkType?.value ?: NetworkType.NONE,
                dlBps = 0L,
                ulBps = 0L,
                shaperOn = shaperDesired.get(),
                encStatus = monitor?.encryptionStatus?.value ?: EncryptionStatus()
            )
            startForegroundCompat(initialNotification)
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

    private fun stopStandaloneSpeedMeterIfRunning() {
        if (networkMonitor?.speedStats?.value?.isSpeedMeterRunning == true) {
            try {
                val stopIntent = Intent(this, LiveSpeedService::class.java).apply {
                    action = LiveSpeedService.ACTION_STOP_FOR_VPN
                }
                startService(stopIntent)
            } catch (_: Throwable) {
            }
        }
    }

    private fun maybeHandOffToStandaloneSpeedMeter() {
        val repo = rulesRepository ?: return
        serviceScope.launch {
            val cfg = try {
                repo.configFlow.first()
            } catch (_: Throwable) {
                return@launch
            }
            if (cfg.standaloneSpeedMeterEnabled && !isServiceActive.get()) {
                try {
                    val startIntent = Intent(applicationContext, LiveSpeedService::class.java).apply {
                        action = LiveSpeedService.ACTION_START
                    }
                    ContextCompat.startForegroundService(applicationContext, startIntent)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun applyDesiredFeatureStates() {
        val wantShaper = shaperDesired.get()
        val wantEncryption = encryptionDesired.get()

        if (!wantShaper && !wantEncryption) {
            stopAllServices(preserveEncryptionStatus = false, handoffToStandaloneMeter = true)
            stopSelf()
            return
        }

        if (!ensureTunnelStarted()) {
            shaperDesired.set(false)
            encryptionDesired.set(false)
            serviceScope.launch {
                rulesRepository?.setShaperEnabled(false)
                rulesRepository?.setEncryptionEnabled(false)
            }
            networkMonitor?.updateEncryptionStatus(
                EncryptionStatus(
                    state = EncryptionState.ERROR,
                    detailMessage = "VPN permission denied or occupied by another app"
                )
            )
            safeStopForeground()
            stopSelf()
            return
        }

        packetRouter?.setShaperActive(wantShaper)
        networkMonitor?.setRuntimeFlags(isServiceRunning = true, isShaperActive = wantShaper)

        if (wantEncryption) {
            val curState = networkMonitor?.encryptionStatus?.value?.state ?: EncryptionState.OFF
            if (curState == EncryptionState.OFF || curState == EncryptionState.ERROR) {
                startOrReloadEncryption()
            }
        } else {
            encryptionConnectJob?.cancel()
            encryptionConnectJob = null
            packetRouter?.disableWireGuard()
            networkMonitor?.updateEncryptionStatus(EncryptionStatus(state = EncryptionState.OFF))
        }
    }

    private fun ensureTunnelStarted(): Boolean {
        if (!isServiceActive.compareAndSet(false, true)) return true

        val monitor = networkMonitor ?: return false
        val repo = rulesRepository ?: return false

        monitor.startMonitoring()
        stopStandaloneSpeedMeterIfRunning()
        ensureForegroundNotification()

        val pfd = establishVpnInterface()
        if (pfd == null) {
            isServiceActive.set(false)
            monitor.setServiceStopped(preserveEncryptionStatus = false)
            safeStopForeground()
            return false
        }
        tunInterface = pfd
        lastUsageFlushMs.set(System.currentTimeMillis())

        val router = PacketRouter(
            context = applicationContext,
            tunFd = pfd,
            protectSocket = { socket -> protect(socket) },
            protectDatagram = { datagram -> protect(datagram) },
            getActiveNetwork = { monitor.getActiveUnderlyingNetwork() },
            onStatsSample = { dlBps, ulBps, totalRx, totalTx, deltaRx, deltaTx, droppedIpv6 ->
                monitor.updateSpeedStats(
                    downloadBytesPerSec = dlBps,
                    uploadBytesPerSec = ulBps,
                    totalSessionRxBytes = totalRx,
                    totalSessionTxBytes = totalTx,
                    droppedIpv6Packets = droppedIpv6,
                    isServiceRunning = true,
                    isShaperActive = shaperDesired.get()
                )
                accumulateAndMaybeFlushUsage(deltaRx, deltaTx)
            }
        )
        router.setShaperActive(shaperDesired.get())
        packetRouter = router
        router.start()

        rulesObserverJob?.cancel()
        rulesObserverJob = serviceScope.launch {
            combine(
                repo.configFlow,
                monitor.networkType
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

        // Automatically handle Wi-Fi <-> Mobile Data handoff for BOTH WARP and Direct Mode
        networkHandoffJob?.cancel()
        networkHandoffJob = serviceScope.launch {
            var lastNet = monitor.networkType.value
            monitor.networkType.collect { netType ->
                if (netType != NetworkType.NONE && netType != lastNet) {
                    packetRouter?.onNetworkChanged()
                }
                lastNet = netType
            }
        }

        notificationObserverJob?.cancel()
        notificationObserverJob = serviceScope.launch {
            var lastNotifMs = 0L
            var lastEncState = EncryptionState.OFF
            combine(
                monitor.speedStats,
                monitor.networkType,
                monitor.encryptionStatus
            ) { stats, netType, encStatus ->
                Triple(stats, netType, encStatus)
            }.collect { (stats, netType, encStatus) ->
                if (isServiceActive.get() && stats.isServiceRunning) {
                    val now = System.currentTimeMillis()
                    if (encStatus.state != lastEncState || now - lastNotifMs >= 500L) {
                        lastNotifMs = now
                        lastEncState = encStatus.state
                        val updated = buildNotification(
                            networkType = netType,
                            dlBps = stats.downloadBytesPerSec,
                            ulBps = stats.uploadBytesPerSec,
                            shaperOn = shaperDesired.get(),
                            encStatus = encStatus
                        )
                        try {
                            notificationManager?.notify(NOTIFICATION_ID, updated)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }

        return true
    }

    private fun startOrReloadEncryption() {
        encryptionConnectJob?.cancel()
        encryptionConnectJob = serviceScope.launch {
            val repo = rulesRepository ?: return@launch
            val monitor = networkMonitor ?: return@launch
            try {
                val cfg = repo.configFlow.first()
                val mode = cfg.encryptionMode

                val params: WireGuardParams = when (mode) {
                    EncryptionMode.WARP_AUTO -> {
                        var creds = cfg.warpCredentials
                        if (!creds.isValid) {
                            monitor.updateEncryptionStatus(
                                EncryptionStatus(
                                    state = EncryptionState.REGISTERING,
                                    mode = mode,
                                    detailMessage = "Registering 1.1.1.1 WARP keys..."
                                )
                            )
                            val regResult = withContext(Dispatchers.IO) {
                                WarpRegistrar.registerNewDevice(monitor.getActiveUnderlyingNetwork())
                            }
                            if (regResult.isFailure) {
                                val errMsg = regResult.exceptionOrNull()?.message ?: "WARP registration failed"
                                failEncryption(mode, errMsg)
                                return@launch
                            }
                            creds = regResult.getOrThrow()
                            repo.saveWarpCredentials(creds)
                        }

                        val priv = WireGuardCrypto.decodeKeyBase64(creds.privateKeyBase64)
                        val peer = WireGuardCrypto.decodeKeyBase64(creds.peerPublicKeyBase64)
                        if (priv == null || peer == null) {
                            repo.clearWarpCredentials()
                            failEncryption(mode, "Invalid WARP keys — tap again to regenerate")
                            return@launch
                        }

                        val localIp = parseIpv4Bytes(creds.localIpv4) ?: byteArrayOf(172.toByte(), 16, 0, 2)
                        val reserved = decodeWarpClientIdReserved(creds.clientIdBase64)
                        val primaryHost = creds.endpointHost.ifBlank { "162.159.192.1" }
                        val primaryPort = if (creds.endpointPort in 1..65535) creds.endpointPort else 2408

                        val fallbacks = listOf(
                            primaryHost to 2408,
                            primaryHost to 500,
                            primaryHost to 4500,
                            primaryHost to 1701,
                            "162.159.192.1" to 2408,
                            "162.159.193.1" to 2408,
                            "162.159.195.1" to 500,
                            "188.114.96.1" to 2408,
                            "188.114.97.1" to 4500,
                            "188.114.98.1" to 854,
                            "188.114.99.1" to 894,
                            "162.159.192.1" to 908,
                            "162.159.193.1" to 1074,
                            "162.159.195.1" to 2371,
                            "188.114.96.1" to 7156,
                            primaryHost to 859,
                            primaryHost to 894,
                            primaryHost to 946
                        )

                        WireGuardParams(
                            privateKey = priv,
                            peerPublicKey = peer,
                            presharedKey = ByteArray(32),
                            endpointHost = primaryHost,
                            endpointPort = primaryPort,
                            fallbackEndpoints = fallbacks,
                            localIpv4Bytes = localIp,
                            reservedBytes = reserved,
                            mtu = WG_MTU,
                            label = "1.1.1.1 WARP"
                        )
                    }

                    EncryptionMode.CUSTOM_WIREGUARD -> {
                        val custom = cfg.customWireGuard
                        if (!custom.isValid) {
                            failEncryption(mode, "Configure your WireGuard keys & endpoint first")
                            return@launch
                        }
                        val priv = WireGuardCrypto.decodeKeyBase64(custom.privateKeyBase64)
                        val peer = WireGuardCrypto.decodeKeyBase64(custom.peerPublicKeyBase64)
                        if (priv == null || peer == null) {
                            failEncryption(mode, "Invalid Base64 PrivateKey or Peer PublicKey")
                            return@launch
                        }
                        val psk = if (custom.presharedKeyBase64.isNotBlank()) {
                            WireGuardCrypto.decodeKeyBase64(custom.presharedKeyBase64) ?: ByteArray(32)
                        } else {
                            ByteArray(32)
                        }
                        val epHost = custom.endpoint.substringBeforeLast(":").trim()
                        val epPort = custom.endpoint.substringAfterLast(":").trim().toIntOrNull()
                        if (epHost.isBlank() || epPort == null || epPort !in 1..65535) {
                            failEncryption(mode, "Invalid Endpoint format (expected host:port)")
                            return@launch
                        }
                        val localIp = parseIpv4Bytes(custom.localIpv4) ?: byteArrayOf(10, 0, 0, 2)

                        WireGuardParams(
                            privateKey = priv,
                            peerPublicKey = peer,
                            presharedKey = psk,
                            endpointHost = epHost,
                            endpointPort = epPort,
                            fallbackEndpoints = emptyList(),
                            localIpv4Bytes = localIp,
                            reservedBytes = byteArrayOf(0, 0, 0),
                            mtu = custom.mtu.coerceIn(1200, 1280),
                            label = "WireGuard"
                        )
                    }
                }

                if (!encryptionDesired.get()) return@launch

                monitor.updateEncryptionStatus(
                    EncryptionStatus(
                        state = EncryptionState.HANDSHAKING,
                        mode = mode,
                        endpointLabel = "${params.endpointHost}:${params.endpointPort}",
                        detailMessage = "Connecting to ${params.label}..."
                    )
                )

                packetRouter?.enableWireGuard(params) { connected, endpointLabel, detail ->
                    if (!encryptionDesired.get()) return@enableWireGuard
                    monitor.updateEncryptionStatus(
                        EncryptionStatus(
                            state = if (connected) EncryptionState.CONNECTED else EncryptionState.HANDSHAKING,
                            mode = mode,
                            endpointLabel = endpointLabel,
                            detailMessage = detail
                        )
                    )
                }
            } catch (t: Throwable) {
                failEncryption(EncryptionMode.WARP_AUTO, t.message ?: "Encryption error — tap to retry")
            }
        }
    }

    private suspend fun failEncryption(mode: EncryptionMode, message: String) {
        encryptionDesired.set(false)
        rulesRepository?.setEncryptionEnabled(false)
        packetRouter?.disableWireGuard()
        networkMonitor?.updateEncryptionStatus(
            EncryptionStatus(
                state = EncryptionState.ERROR,
                mode = mode,
                detailMessage = message
            )
        )
        if (!shaperDesired.get()) {
            stopAllServices(preserveEncryptionStatus = true, handoffToStandaloneMeter = true)
            stopSelf()
        }
    }

    private fun stopAllServices(
        preserveEncryptionStatus: Boolean,
        handoffToStandaloneMeter: Boolean
    ) {
        val wasActive = isServiceActive.compareAndSet(true, false)
        encryptionConnectJob?.cancel()
        encryptionConnectJob = null
        rulesObserverJob?.cancel()
        rulesObserverJob = null
        networkHandoffJob?.cancel()
        networkHandoffJob = null
        notificationObserverJob?.cancel()
        notificationObserverJob = null

        packetRouter?.stop()
        packetRouter = null

        try { tunInterface?.close() } catch (_: Throwable) {}
        tunInterface = null

        flushPendingUsageNow()
        if (wasActive) {
            networkMonitor?.setServiceStopped(preserveEncryptionStatus = preserveEncryptionStatus)
            serviceScope.launch {
                rulesRepository?.setShaperEnabled(false)
                rulesRepository?.setEncryptionEnabled(false)
            }
        }
        safeStopForeground()

        if (handoffToStandaloneMeter) {
            maybeHandOffToStandaloneSpeedMeter()
        }
    }

    private fun establishVpnInterface(): ParcelFileDescriptor? {
        return try {
            val builder = Builder()
                .setSession("FlowGuard")
                .setMtu(TUN_MTU)
                .addAddress("10.0.0.2", 32)
                .addRoute("0.0.0.0", 0)
                .addAddress("fd00:1:fd00:1::2", 128)
                .addRoute("::", 0)
                .addDnsServer("1.1.1.1")
                .addDnsServer("1.0.0.1")
                .addDisallowedApplication(packageName)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }

            builder.establish()
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseIpv4Bytes(ipStr: String): ByteArray? {
        return try {
            val clean = ipStr.substringBefore("/").trim()
            val addr = InetAddress.getByName(clean).address
            if (addr.size == 4) addr else null
        } catch (_: Throwable) {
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
        notificationManager?.createNotificationChannel(channel)
    }

    private fun buildNotification(
        networkType: NetworkType,
        dlBps: Long,
        ulBps: Long,
        shaperOn: Boolean,
        encStatus: EncryptionStatus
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
                action = ACTION_STOP_ALL
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val networkLabel = when (networkType) {
            NetworkType.WIFI -> "Wi-Fi"
            NetworkType.MOBILE -> "Mobile"
            NetworkType.NONE -> "Offline"
        }

        val modeTag = buildList {
            if (shaperOn) add("Shaper")
            if (encStatus.state == EncryptionState.CONNECTED) {
                add(if (encStatus.mode == EncryptionMode.WARP_AUTO) "WARP 1.1.1.1" else "WireGuard")
            } else if (encStatus.state == EncryptionState.HANDSHAKING || encStatus.state == EncryptionState.REGISTERING) {
                add("Connecting VPN")
            }
        }.joinToString(" + ").ifBlank { "FlowGuard" }

        val totalSpeed = dlBps + ulBps
        val speedLine = "$networkLabel • ↓ ${SpeedNotificationHelper.formatRate(dlBps)}  ↑ ${SpeedNotificationHelper.formatRate(ulBps)}"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(SpeedNotificationHelper.createSpeedStatusBarIcon(totalSpeed))
            .setContentTitle("$modeTag • ${SpeedNotificationHelper.formatRate(totalSpeed)}")
            .setContentText(speedLine)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop All", stopIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }
}
