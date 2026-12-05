package com.flowguard.app.vpn

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.OsConstants
import com.flowguard.app.data.AppRule
import com.flowguard.app.data.GlobalLimits
import com.flowguard.app.data.NetworkType
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

class PacketRouter(
    context: Context,
    private val tunFd: ParcelFileDescriptor,
    private val protectSocket: (Socket) -> Boolean,
    private val protectDatagram: (DatagramSocket) -> Boolean,
    private val getActiveNetwork: () -> Network? = { null },
    private val onStatsSample: (
        dlBps: Long,
        ulBps: Long,
        totalRx: Long,
        totalTx: Long,
        deltaRx: Long,
        deltaTx: Long,
        droppedIpv6: Long
    ) -> Unit
) {

    companion object {
        private const val MTU = 1280
        private const val READ_BUFFER_SIZE = 32768
        private const val MAX_TCP_PAYLOAD = 1240
        private const val MAX_TCP_READ_BURST = 16
        private const val MAX_GATHER_BUFFERS = 32
        private const val OUR_WSCALE_SHIFT = 5          // 2^5 = 32x window scale
        private const val SCALED_WINDOW_BYTES = 1024 * 1024 // 1 MB receive buffer per TCP upload flow
        private const val UNSCALED_WINDOW_BYTES = 65535
        private const val MAX_OOO_SEGMENTS = 64
        private const val SOCKET_BUF_SIZE = 1024 * 1024
        private const val STATS_TICK_MS = 250L
        private const val CLEANUP_INTERVAL_MS = 2_000L
        private const val SESSION_IDLE_TIMEOUT_MS = 60_000L
        private const val CLOSING_TIMEOUT_MS = 4_000L
        private const val PROTOCOL_TCP = 6
        private const val PROTOCOL_UDP = 17
        private const val PROTOCOL_ICMPV6 = 58
        private const val PORT_DNS = 53
        private const val TCP_FIN = 0x01
        private const val TCP_SYN = 0x02
        private const val TCP_RST = 0x04
        private const val TCP_PSH = 0x08
        private const val TCP_ACK = 0x10

        val TUN_LOCAL_IPV4_BYTES = byteArrayOf(10, 0, 0, 2)

        // Local virtual IPv6 gateway (fd00:1:fd00:1::1) used as source for instant ICMPv6 Unreachable replies
        private val TUN_LOCAL_IPV6_ROUTER = byteArrayOf(
            0xFD.toByte(), 0x00, 0x00, 0x01,
            0xFD.toByte(), 0x00, 0x00, 0x01,
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x01
        )
    }

    /**
     * High-speed TokenBucket with lock-free fast path when unlimited (bytesPerSec == 0L).
     */
    private class TokenBucket {
        @Volatile
        private var bytesPerSec: Long = 0L
        private var tokens: Double = 0.0
        private var maxBurst: Double = 0.0
        private var lastRefillNs: Long = SystemClock.elapsedRealtimeNanos()

        fun isUnlimited(): Boolean = bytesPerSec <= 0L

        @Synchronized
        fun updateLimitKbps(kbps: Int) {
            val newBps = if (kbps <= 0) 0L else (kbps.toLong() * 1024L) / 8L
            if (newBps == bytesPerSec) return
            bytesPerSec = newBps
            if (newBps == 0L) {
                tokens = 0.0
                maxBurst = 0.0
            } else {
                maxBurst = max(MTU.toDouble() * 4.0, newBps * 0.15)
                tokens = min(tokens, maxBurst)
                if (tokens <= 0.0) {
                    tokens = maxBurst
                }
            }
            lastRefillNs = SystemClock.elapsedRealtimeNanos()
        }

        private fun refillLocked(nowNs: Long) {
            val bps = bytesPerSec
            if (bps <= 0L) {
                lastRefillNs = nowNs
                return
            }
            val elapsedNs = (nowNs - lastRefillNs).coerceAtLeast(0L)
            if (elapsedNs > 0L) {
                val added = (elapsedNs.toDouble() / 1_000_000_000.0) * bps.toDouble()
                tokens = min(maxBurst, tokens + added)
                lastRefillNs = nowNs
            }
        }

        fun availableBytesForRead(nowNs: Long, maxChunk: Int): Int {
            if (bytesPerSec <= 0L) return maxChunk
            synchronized(this) {
                val bps = bytesPerSec
                if (bps <= 0L) return maxChunk
                refillLocked(nowNs)
                return if (tokens >= 1.0) {
                    min(maxChunk, tokens.toInt()).coerceAtLeast(1)
                } else {
                    0
                }
            }
        }

        fun nanosUntilAvailable(nowNs: Long, neededBytes: Int): Long {
            if (bytesPerSec <= 0L) return 0L
            synchronized(this) {
                val bps = bytesPerSec
                if (bps <= 0L) return 0L
                refillLocked(nowNs)
                val target = min(neededBytes.toDouble(), maxBurst)
                if (tokens >= target) return 0L
                val deficit = target - tokens
                return ((deficit / bps.toDouble()) * 1_000_000_000.0).toLong().coerceAtLeast(1_000_000L)
            }
        }

        fun consume(bytes: Int, nowNs: Long) {
            if (bytesPerSec <= 0L || bytes <= 0) return
            synchronized(this) {
                val bps = bytesPerSec
                if (bps <= 0L) return
                refillLocked(nowNs)
                tokens -= bytes.toDouble()
                if (tokens < -maxBurst) tokens = -maxBurst
            }
        }

        fun computeWaitNanosAndConsume(bytes: Int): Long {
            if (bytesPerSec <= 0L || bytes <= 0) return 0L
            synchronized(this) {
                val bps = bytesPerSec
                if (bps <= 0L) return 0L
                val nowNs = SystemClock.elapsedRealtimeNanos()
                refillLocked(nowNs)
                return if (tokens >= bytes.toDouble()) {
                    tokens -= bytes.toDouble()
                    0L
                } else {
                    val deficit = bytes.toDouble() - tokens
                    tokens -= bytes.toDouble()
                    if (tokens < -maxBurst) tokens = -maxBurst
                    ((deficit / bps.toDouble()) * 1_000_000_000.0).toLong().coerceAtLeast(1_000_000L)
                }
            }
        }
    }

    private data class SessionKey(
        val protocol: Int,
        val srcIpInt: Int,
        val srcPort: Int,
        val dstIpInt: Int,
        val dstPort: Int
    )

    private data class FlowTagKey(
        val protocol: Int,
        val remoteIpInt: Int,
        val remotePort: Int,
        val localPort: Int
    )

    private enum class TcpState {
        CONNECTING,
        SYN_RECEIVED,
        ESTABLISHED,
        CLOSING,
        CLOSED
    }

    private sealed class PendingCommand {
        class OpenTcp(
            val key: SessionKey,
            val srcIp: ByteArray,
            val dstIp: ByteArray,
            val clientSeq: Long,
            val clientSupportsWscale: Boolean,
            val uid: Int,
            val packageName: String?
        ) : PendingCommand()

        class TcpUpstreamWrite(
            val key: SessionKey,
            val srcIp: ByteArray,
            val dstIp: ByteArray,
            val payload: ByteArray,
            val clientSeq: Long,
            val clientAck: Long,
            val hasFin: Boolean,
            val hasRst: Boolean,
            val hasAck: Boolean
        ) : PendingCommand()

        class SendUdp(
            val key: SessionKey,
            val srcIp: ByteArray,
            val dstIp: ByteArray,
            val payload: ByteArray,
            val uid: Int,
            val packageName: String?
        ) : PendingCommand()

        object CloseDirectSessionsWithRst : PendingCommand()
        object ResumePausedSessions : PendingCommand()
    }

    private class TcpSession(
        val key: SessionKey,
        val srcIp: ByteArray,
        val dstIp: ByteArray,
        val channel: SocketChannel,
        var state: TcpState,
        var ourSeq: Long,
        var theirNextSeq: Long,
        val ourWscaleShift: Int,
        val maxWindowBytes: Int,
        val uid: Int,
        val packageName: String?,
        var lastActiveMs: Long,
        var selKey: SelectionKey? = null,
        val pendingWrites: ArrayDeque<ByteBuffer> = ArrayDeque(),
        var pendingWriteBytes: Int = 0,
        var lastAdvertisedWindowBytes: Int = maxWindowBytes,
        var needsAck: Boolean = false,
        val oooBuffer: HashMap<Long, ByteArray> = HashMap(),
        var remoteFinSent: Boolean = false,
        var localFinReceived: Boolean = false,
        var pausedUntilNs: Long = 0L,
        var uploadPausedUntilNs: Long = 0L
    )

    private class UdpSession(
        val key: SessionKey,
        val srcIp: ByteArray,
        val dstIp: ByteArray,
        val channel: DatagramChannel,
        val uid: Int,
        val packageName: String?,
        var lastActiveMs: Long,
        var selKey: SelectionKey? = null,
        var pausedUntilNs: Long = 0L
    )

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val packageManager: PackageManager = context.applicationContext.packageManager

    private val running = AtomicBoolean(false)
    private val wakeupPending = AtomicBoolean(false)
    private val tunInput = FileInputStream(tunFd.fileDescriptor)
    private val tunOutput = FileOutputStream(tunFd.fileDescriptor)
    private val tunWriteLock = Any()

    private val globalDlBucket = TokenBucket()
    private val globalUlBucket = TokenBucket()
    private val appDlBuckets = ConcurrentHashMap<String, TokenBucket>()
    private val appUlBuckets = ConcurrentHashMap<String, TokenBucket>()

    @Volatile
    private var shaperActive: Boolean = true
    @Volatile
    private var activeNetworkType: NetworkType = NetworkType.NONE
    @Volatile
    private var globalLimits: GlobalLimits = GlobalLimits()
    @Volatile
    private var appRules: Map<String, AppRule> = emptyMap()

    @Volatile
    private var wireGuardTunnel: WireGuardTunnel? = null
    @Volatile
    private var encryptionDesired: Boolean = false
    private val wgLock = Any()
    private val wgFlowPackageMap = ConcurrentHashMap<FlowTagKey, String>()

    private val uidPackageCache = ConcurrentHashMap<Int, String>()
    private val tupleUidCache = ConcurrentHashMap<SessionKey, Int>()

    private val commandQueue = ConcurrentLinkedQueue<PendingCommand>()
    private val tcpSessions = HashMap<SessionKey, TcpSession>()
    private val udpSessions = HashMap<SessionKey, UdpSession>()
    private val touchedTcpSessions = ArrayList<TcpSession>(16)
    private val gatherBufferArray = arrayOfNulls<ByteBuffer>(MAX_GATHER_BUFFERS)

    private val totalRxBytes = AtomicLong(0L)
    private val totalTxBytes = AtomicLong(0L)
    private val droppedIpv6Count = AtomicLong(0L)
    private val ipIdentification = AtomicInteger(1)

    private val tunReadArray = ByteArray(READ_BUFFER_SIZE)
    private val selectorReadBuffer = ByteBuffer.allocate(MTU + 256)
    private val txPacketArray = ByteArray(MTU + 256)

    @Volatile
    private var selector: Selector? = null
    private var readerThread: Thread? = null
    private var selectorThread: Thread? = null
    private var statsThread: Thread? = null

    private fun wakeSelectorOnce() {
        if (wakeupPending.compareAndSet(false, true)) {
            selector?.wakeup()
        }
    }

    fun setShaperActive(active: Boolean) {
        shaperActive = active
        commandQueue.add(PendingCommand.ResumePausedSessions)
        wakeSelectorOnce()
    }

    fun enableWireGuard(
        params: WireGuardParams,
        onStateChanged: (connected: Boolean, endpointLabel: String, detail: String) -> Unit
    ) {
        synchronized(wgLock) {
            wireGuardTunnel?.stop()
            wireGuardTunnel = null
            encryptionDesired = true
            // Send immediate TCP RST to existing direct sessions so apps reopen cleanly over WARP
            commandQueue.add(PendingCommand.CloseDirectSessionsWithRst)
            wakeSelectorOnce()

            val tunnel = WireGuardTunnel(
                params = params,
                tunLocalIpBytes = TUN_LOCAL_IPV4_BYTES,
                protectDatagram = protectDatagram,
                getActiveNetwork = getActiveNetwork,
                onStateChanged = onStateChanged,
                onDecryptedPacket = { pkt, len -> handleDecryptedWireGuardPacket(pkt, len) },
                onLocalIcmpFeedback = { icmpPkt, len ->
                    synchronized(tunWriteLock) {
                        writePacketToTun(icmpPkt, len)
                    }
                }
            )
            wireGuardTunnel = tunnel
            tunnel.start()
        }
    }

    /**
     * Handles physical Wi-Fi <-> Mobile Data handoff cleanly for BOTH WARP and Direct Mode.
     */
    fun onNetworkChanged() {
        if (encryptionDesired) {
            wireGuardTunnel?.requestSocketRebind()
        } else {
            commandQueue.add(PendingCommand.CloseDirectSessionsWithRst)
            wakeSelectorOnce()
        }
    }

    fun rebindWireGuardSocket() {
        wireGuardTunnel?.requestSocketRebind()
    }

    fun disableWireGuard() {
        synchronized(wgLock) {
            encryptionDesired = false
            wireGuardTunnel?.stop()
            wireGuardTunnel = null
            wgFlowPackageMap.clear()
        }
        // Any stale WARP TCP sockets still sending packets will immediately hit processTcpUpstreamWrite()
        // with session == null and receive an instant RFC 793 TCP RST so apps reconnect with 0ms hang!
        commandQueue.add(PendingCommand.ResumePausedSessions)
        wakeSelectorOnce()
    }

    fun updateRules(
        networkType: NetworkType,
        limits: GlobalLimits,
        rules: Map<String, AppRule>
    ) {
        activeNetworkType = networkType
        globalLimits = limits
        appRules = rules

        val (dlKbps, ulKbps) = when (networkType) {
            NetworkType.WIFI -> limits.wifiDownloadKbps to limits.wifiUploadKbps
            NetworkType.MOBILE -> limits.mobileDownloadKbps to limits.mobileUploadKbps
            NetworkType.NONE -> limits.mobileDownloadKbps to limits.mobileUploadKbps
        }
        globalDlBucket.updateLimitKbps(dlKbps)
        globalUlBucket.updateLimitKbps(ulKbps)

        for ((pkg, rule) in rules) {
            if (rule.isExempt) {
                appDlBuckets[pkg]?.updateLimitKbps(0)
                appUlBuckets[pkg]?.updateLimitKbps(0)
            } else {
                appDlBuckets.computeIfAbsent(pkg) { TokenBucket() }
                    .updateLimitKbps(rule.downloadLimitKbps)
                appUlBuckets.computeIfAbsent(pkg) { TokenBucket() }
                    .updateLimitKbps(rule.uploadLimitKbps)
            }
        }
        for ((pkg, bucket) in appDlBuckets) {
            if (!rules.containsKey(pkg)) bucket.updateLimitKbps(0)
        }
        for ((pkg, bucket) in appUlBuckets) {
            if (!rules.containsKey(pkg)) bucket.updateLimitKbps(0)
        }
        commandQueue.add(PendingCommand.ResumePausedSessions)
        wakeSelectorOnce()
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val openedSelector = Selector.open()
        selector = openedSelector

        selectorThread = Thread({
            runSelectorLoop(openedSelector)
        }, "FlowGuard-Selector").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }

        readerThread = Thread({
            runTunReaderLoop()
        }, "FlowGuard-TunReader").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }

        statsThread = Thread({
            runStatsLoop()
        }, "FlowGuard-Stats").apply {
            priority = Thread.NORM_PRIORITY
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        disableWireGuard()
        selector?.wakeup()
        try { tunInput.close() } catch (_: Exception) {}
        try { tunOutput.close() } catch (_: Exception) {}
        readerThread?.interrupt()
        selectorThread?.interrupt()
        statsThread?.interrupt()
        try { readerThread?.join(500) } catch (_: Exception) {}
        try { selectorThread?.join(500) } catch (_: Exception) {}
        try { statsThread?.join(300) } catch (_: Exception) {}
        readerThread = null
        selectorThread = null
        statsThread = null
    }

    private fun runStatsLoop() {
        var prevTimeNs = SystemClock.elapsedRealtimeNanos()
        var prevRx = totalRxBytes.get()
        var prevTx = totalTxBytes.get()

        var smoothDl = 0.0
        var smoothUl = 0.0
        var silentDlTicks = 0
        var silentUlTicks = 0

        while (running.get()) {
            try {
                Thread.sleep(STATS_TICK_MS)
            } catch (_: InterruptedException) {
                if (!running.get()) break
            }
            if (!running.get()) break

            val nowNs = SystemClock.elapsedRealtimeNanos()
            val dtSec = ((nowNs - prevTimeNs).coerceAtLeast(1_000_000L)).toDouble() / 1_000_000_000.0
            val curRx = totalRxBytes.get()
            val curTx = totalTxBytes.get()

            val sliceRx = (curRx - prevRx).coerceAtLeast(0L)
            val sliceTx = (curTx - prevTx).coerceAtLeast(0L)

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

            try {
                onStatsSample(
                    smoothDl.toLong().coerceAtLeast(0L),
                    smoothUl.toLong().coerceAtLeast(0L),
                    curRx,
                    curTx,
                    sliceRx,
                    sliceTx,
                    droppedIpv6Count.get()
                )
            } catch (_: Throwable) {
            }

            prevTimeNs = nowNs
            prevRx = curRx
            prevTx = curTx
        }
    }

    private fun runTunReaderLoop() {
        while (running.get()) {
            val bytesRead = try {
                tunInput.read(tunReadArray)
            } catch (_: Exception) {
                if (!running.get()) break
                continue
            }
            if (bytesRead < 0) break
            if (bytesRead < 20) continue

            val version = (tunReadArray[0].toInt() ushr 4) and 0x0F
            if (version == 6) {
                droppedIpv6Count.incrementAndGet()
                // Reply immediately with ICMPv6 Administratively Prohibited so apps fail over to IPv4 in <1ms
                // instead of blackholing and timing out on dual-stack sites!
                sendIcmpv6AdminProhibited(tunReadArray, bytesRead)
                continue
            }
            if (version != 4) continue

            try {
                handleIpv4Packet(tunReadArray, bytesRead)
            } catch (_: Throwable) {
            }
        }
    }

    private fun isRuleBlockedOnCurrentNetwork(rule: AppRule?): Boolean {
        if (!shaperActive || rule == null) return false
        if (rule.isBlocked) return true
        return when (activeNetworkType) {
            NetworkType.WIFI -> rule.blockWifi
            NetworkType.MOBILE -> rule.blockMobile
            NetworkType.NONE -> false
        }
    }

    private fun hasTcpWindowScaleOption(pkt: ByteArray, ihl: Int, tcpHeaderLen: Int, totalLen: Int): Boolean {
        val optEnd = min(totalLen, ihl + tcpHeaderLen)
        var pos = ihl + 20
        while (pos < optEnd) {
            val kind = pkt[pos].toInt() and 0xFF
            if (kind == 0) break
            if (kind == 1) { pos++; continue }
            if (pos + 1 >= optEnd) break
            val optLen = pkt[pos + 1].toInt() and 0xFF
            if (optLen < 2 || pos + optLen > optEnd) break
            if (kind == 3 && optLen == 3) return true
            pos += optLen
        }
        return false
    }

    private fun handleIpv4Packet(pkt: ByteArray, length: Int) {
        val ihl = (pkt[0].toInt() and 0x0F) * 4
        if (ihl < 20 || length < ihl) return

        val totalLen = ((pkt[2].toInt() and 0xFF) shl 8) or (pkt[3].toInt() and 0xFF)
        if (totalLen < ihl || totalLen > length) return

        val protocol = pkt[9].toInt() and 0xFF
        val srcIpInt = readInt32(pkt, 12)
        val dstIpInt = readInt32(pkt, 16)
        val srcIp = byteArrayOf(pkt[12], pkt[13], pkt[14], pkt[15])
        val dstIp = byteArrayOf(pkt[16], pkt[17], pkt[18], pkt[19])

        var srcPort = 0
        var dstPort = 0
        var uid = -1
        var pkgName: String? = null
        var rule: AppRule? = null

        if ((protocol == PROTOCOL_TCP || protocol == PROTOCOL_UDP) && totalLen >= ihl + 8) {
            srcPort = ((pkt[ihl].toInt() and 0xFF) shl 8) or (pkt[ihl + 1].toInt() and 0xFF)
            dstPort = ((pkt[ihl + 2].toInt() and 0xFF) shl 8) or (pkt[ihl + 3].toInt() and 0xFF)
            val key = SessionKey(protocol, srcIpInt, srcPort, dstIpInt, dstPort)
            uid = resolveUid(protocol, srcIp, srcPort, dstIp, dstPort, key)
            pkgName = if (uid >= 0) resolvePackageName(uid) else null
            rule = if (pkgName != null) appRules[pkgName] else null
        }

        if (isRuleBlockedOnCurrentNetwork(rule)) {
            if (protocol == PROTOCOL_TCP && totalLen >= ihl + 20) {
                val tcpHeaderLen = ((pkt[ihl + 12].toInt() ushr 4) and 0x0F) * 4
                val flags = pkt[ihl + 13].toInt() and 0x3F
                if ((flags and TCP_RST) == 0) {
                    val seq = readUInt32(pkt, ihl + 4)
                    val ack = readUInt32(pkt, ihl + 8)
                    val payloadLen = (totalLen - ihl - tcpHeaderLen).coerceAtLeast(0)
                    val rstAck = (seq + payloadLen + if ((flags and TCP_SYN) != 0) 1L else 0L) and 0xFFFFFFFFL
                    sendTcpControlPacket(
                        srcIp = dstIp,
                        dstIp = srcIp,
                        srcPort = dstPort,
                        dstPort = srcPort,
                        seq = ack,
                        ack = rstAck,
                        flags = TCP_RST or TCP_ACK
                    )
                }
            }
            return
        }

        // Branch A: Independent 1.1.1.1 WARP / WireGuard Encrypted L3 Tunnel
        if (encryptionDesired) {
            val wg = wireGuardTunnel
            if (wg != null && wg.isHandshakeEstablished) {
                if (pkgName != null && (protocol == PROTOCOL_TCP || protocol == PROTOCOL_UDP)) {
                    if (wgFlowPackageMap.size > 8192) wgFlowPackageMap.clear()
                    wgFlowPackageMap[FlowTagKey(protocol, dstIpInt, dstPort, srcPort)] = pkgName
                }
                val isDns = (dstPort == PORT_DNS || srcPort == PORT_DNS)
                val payloadLen = computeTransportPayloadLength(pkt, ihl, totalLen, protocol)
                if (payloadLen > 0 && !isDns) {
                    if (!paceUploadForWireGuard(payloadLen, rule)) {
                        return
                    }
                }
                if (wg.sendIpv4Packet(pkt, totalLen) && payloadLen > 0) {
                    totalTxBytes.addAndGet(payloadLen.toLong())
                }
            }
            return
        }

        // Branch B: Direct ISP NIO Path (non-blocking reader thread — zero cross-app stalls!)
        if (protocol != PROTOCOL_TCP && protocol != PROTOCOL_UDP) return
        if (totalLen < ihl + 8) return
        val key = SessionKey(protocol, srcIpInt, srcPort, dstIpInt, dstPort)

        if (protocol == PROTOCOL_TCP) {
            if (totalLen < ihl + 20) return
            val tcpHeaderLen = ((pkt[ihl + 12].toInt() ushr 4) and 0x0F) * 4
            if (tcpHeaderLen < 20 || totalLen < ihl + tcpHeaderLen) return

            val seq = readUInt32(pkt, ihl + 4)
            val ack = readUInt32(pkt, ihl + 8)
            val flags = pkt[ihl + 13].toInt() and 0x3F
            val payloadOffset = ihl + tcpHeaderLen
            val payloadLen = totalLen - payloadOffset

            if ((flags and TCP_SYN) != 0 && (flags and TCP_ACK) == 0) {
                val clientWscale = hasTcpWindowScaleOption(pkt, ihl, tcpHeaderLen, totalLen)
                commandQueue.add(
                    PendingCommand.OpenTcp(
                        key = key,
                        srcIp = srcIp,
                        dstIp = dstIp,
                        clientSeq = seq,
                        clientSupportsWscale = clientWscale,
                        uid = uid,
                        packageName = pkgName
                    )
                )
                wakeSelectorOnce()
                return
            }

            val payload = if (payloadLen > 0) {
                pkt.copyOfRange(payloadOffset, payloadOffset + payloadLen)
            } else {
                ByteArray(0)
            }

            commandQueue.add(
                PendingCommand.TcpUpstreamWrite(
                    key = key,
                    srcIp = srcIp,
                    dstIp = dstIp,
                    payload = payload,
                    clientSeq = seq,
                    clientAck = ack,
                    hasFin = (flags and TCP_FIN) != 0,
                    hasRst = (flags and TCP_RST) != 0,
                    hasAck = (flags and TCP_ACK) != 0
                )
            )
            wakeSelectorOnce()
        } else {
            val payloadOffset = ihl + 8
            val payloadLen = totalLen - payloadOffset
            if (payloadLen <= 0) return

            val payload = pkt.copyOfRange(payloadOffset, payloadOffset + payloadLen)
            commandQueue.add(
                PendingCommand.SendUdp(
                    key = key,
                    srcIp = srcIp,
                    dstIp = dstIp,
                    payload = payload,
                    uid = uid,
                    packageName = pkgName
                )
            )
            wakeSelectorOnce()
        }
    }

    private fun handleDecryptedWireGuardPacket(pkt: ByteArray, length: Int) {
        val ihl = (pkt[0].toInt() and 0x0F) * 4
        if (ihl < 20 || length < ihl) return
        val protocol = pkt[9].toInt() and 0xFF

        var rule: AppRule? = null
        var isDns = false
        if ((protocol == PROTOCOL_TCP || protocol == PROTOCOL_UDP) && length >= ihl + 8) {
            val remoteIpInt = readInt32(pkt, 12)
            val remotePort = ((pkt[ihl].toInt() and 0xFF) shl 8) or (pkt[ihl + 1].toInt() and 0xFF)
            val localPort = ((pkt[ihl + 2].toInt() and 0xFF) shl 8) or (pkt[ihl + 3].toInt() and 0xFF)
            isDns = (remotePort == PORT_DNS || localPort == PORT_DNS)
            val pkg = wgFlowPackageMap[FlowTagKey(protocol, remoteIpInt, remotePort, localPort)]
            if (pkg != null) {
                rule = appRules[pkg]
            }
        }

        if (isRuleBlockedOnCurrentNetwork(rule)) return

        val payloadLen = computeTransportPayloadLength(pkt, ihl, length, protocol)
        if (payloadLen > 0) {
            if (!isDns && !paceDownloadForWireGuard(payloadLen, rule)) {
                return
            }
            totalRxBytes.addAndGet(payloadLen.toLong())
        }

        synchronized(tunWriteLock) {
            writePacketToTun(pkt, length)
        }
    }

    private fun computeTransportPayloadLength(pkt: ByteArray, ihl: Int, totalLen: Int, protocol: Int): Int {
        return when (protocol) {
            PROTOCOL_TCP -> {
                if (totalLen < ihl + 20) 0
                else {
                    val tcpHeaderLen = ((pkt[ihl + 12].toInt() ushr 4) and 0x0F) * 4
                    (totalLen - ihl - tcpHeaderLen).coerceAtLeast(0)
                }
            }
            PROTOCOL_UDP -> (totalLen - ihl - 8).coerceAtLeast(0)
            else -> (totalLen - ihl).coerceAtLeast(0)
        }
    }

    /**
     * L3 WireGuard upload pacer: avoids blocking other apps when a single app exceeds a low cap
     * by dropping excess packets (tail-drop triggers per-flow TCP congestion control cleanly).
     */
    private fun paceUploadForWireGuard(bytes: Int, rule: AppRule?): Boolean {
        if (!shaperActive || bytes <= 0 || rule?.isExempt == true) return true

        val isPerApp = rule != null && rule.uploadLimitKbps > 0
        val waitNs = if (isPerApp) {
            val appBucket = appUlBuckets.computeIfAbsent(rule!!.packageName) {
                TokenBucket().apply { updateLimitKbps(rule.uploadLimitKbps) }
            }
            appBucket.computeWaitNanosAndConsume(bytes)
        } else {
            globalUlBucket.computeWaitNanosAndConsume(bytes)
        }

        if (waitNs > 0L) {
            if (isPerApp && waitNs > 12_000_000L) {
                return false
            }
            sleepNanos(min(waitNs, 8_000_000L))
        }
        return true
    }

    private fun paceDownloadForWireGuard(bytes: Int, rule: AppRule?): Boolean {
        if (!shaperActive || bytes <= 0 || rule?.isExempt == true) return true

        val isPerApp = rule != null && rule.downloadLimitKbps > 0
        val waitNs = if (isPerApp) {
            val appBucket = appDlBuckets.computeIfAbsent(rule!!.packageName) {
                TokenBucket().apply { updateLimitKbps(rule.downloadLimitKbps) }
            }
            appBucket.computeWaitNanosAndConsume(bytes)
        } else {
            globalDlBucket.computeWaitNanosAndConsume(bytes)
        }

        if (waitNs > 0L) {
            if (isPerApp && waitNs > 12_000_000L) {
                return false
            }
            sleepNanos(min(waitNs, 8_000_000L))
        }
        return true
    }

    private fun sleepNanos(waitNs: Long) {
        val ms = waitNs / 1_000_000L
        val nanos = (waitNs % 1_000_000L).toInt()
        try {
            Thread.sleep(ms, nanos)
        } catch (_: InterruptedException) {
        }
    }

    private fun runSelectorLoop(sel: Selector) {
        var lastCleanupMs = SystemClock.elapsedRealtime()

        while (running.get()) {
            wakeupPending.set(false)
            drainCommands(sel)

            val nowNs = SystemClock.elapsedRealtimeNanos()
            var nextWakeMs = 200L

            for (session in tcpSessions.values) {
                if (session.pausedUntilNs > 0L) {
                    if (nowNs >= session.pausedUntilNs) {
                        session.pausedUntilNs = 0L
                        val sk = session.selKey
                        if (sk != null && sk.isValid && session.state == TcpState.ESTABLISHED) {
                            sk.interestOps(sk.interestOps() or SelectionKey.OP_READ)
                        }
                    } else {
                        val remainMs = ((session.pausedUntilNs - nowNs) / 1_000_000L).coerceAtLeast(1L)
                        nextWakeMs = min(nextWakeMs, remainMs)
                    }
                }
                if (session.uploadPausedUntilNs > 0L) {
                    if (nowNs >= session.uploadPausedUntilNs) {
                        session.uploadPausedUntilNs = 0L
                        val sk = session.selKey
                        if (sk != null && sk.isValid && session.pendingWrites.isNotEmpty() && session.state != TcpState.CLOSED) {
                            sk.interestOps(sk.interestOps() or SelectionKey.OP_WRITE)
                        }
                    } else {
                        val remainMs = ((session.uploadPausedUntilNs - nowNs) / 1_000_000L).coerceAtLeast(1L)
                        nextWakeMs = min(nextWakeMs, remainMs)
                    }
                }
            }
            for (session in udpSessions.values) {
                if (session.pausedUntilNs > 0L) {
                    if (nowNs >= session.pausedUntilNs) {
                        session.pausedUntilNs = 0L
                        val sk = session.selKey
                        if (sk != null && sk.isValid) {
                            sk.interestOps(sk.interestOps() or SelectionKey.OP_READ)
                        }
                    } else {
                        val remainMs = ((session.pausedUntilNs - nowNs) / 1_000_000L).coerceAtLeast(1L)
                        nextWakeMs = min(nextWakeMs, remainMs)
                    }
                }
            }

            if (commandQueue.isNotEmpty()) continue

            try {
                sel.select(nextWakeMs)
            } catch (_: Exception) {
                if (!running.get()) break
                continue
            }

            if (!running.get()) break

            val selectedKeys = sel.selectedKeys().iterator()
            while (selectedKeys.hasNext()) {
                val key = selectedKeys.next()
                selectedKeys.remove()
                if (!key.isValid) continue

                when (val attachment = key.attachment()) {
                    is TcpSession -> handleTcpSelection(key, attachment)
                    is UdpSession -> handleUdpSelection(key, attachment)
                }
            }

            val tickMs = SystemClock.elapsedRealtime()
            if (tickMs - lastCleanupMs >= CLEANUP_INTERVAL_MS) {
                cleanupIdleSessions(tickMs)
                lastCleanupMs = tickMs
            }
        }

        closeAllSessions(sendRstToLocal = false)
        try { sel.close() } catch (_: Exception) {}
    }

    private fun drainCommands(sel: Selector) {
        touchedTcpSessions.clear()
        var processed = 0
        while (processed < 128) {
            val cmd = commandQueue.poll() ?: break
            processed++
            when (cmd) {
                is PendingCommand.OpenTcp -> processOpenTcp(sel, cmd)
                is PendingCommand.TcpUpstreamWrite -> processTcpUpstreamWrite(cmd)
                is PendingCommand.SendUdp -> processSendUdp(sel, cmd)
                PendingCommand.CloseDirectSessionsWithRst -> closeAllSessions(sendRstToLocal = true)
                PendingCommand.ResumePausedSessions -> resumeAllPausedSessions()
            }
        }

        for (i in 0 until touchedTcpSessions.size) {
            val session = touchedTcpSessions[i]
            if (session.state == TcpState.CLOSED) continue
            if (session.pendingWrites.isNotEmpty() && session.uploadPausedUntilNs == 0L) {
                flushTcpPendingWrites(session, sendWindowUpdateIfOpened = false)
            }
            if (session.needsAck) {
                session.needsAck = false
                val winBytes = availableWindowBytes(session)
                session.lastAdvertisedWindowBytes = winBytes
                sendTcpControlPacket(
                    srcIp = session.dstIp,
                    dstIp = session.srcIp,
                    srcPort = session.key.dstPort,
                    dstPort = session.key.srcPort,
                    seq = session.ourSeq,
                    ack = session.theirNextSeq,
                    flags = TCP_ACK,
                    windowField = encodeWindowField(session, winBytes)
                )
            }
        }
        touchedTcpSessions.clear()
    }

    private fun availableWindowBytes(session: TcpSession): Int {
        return (session.maxWindowBytes - session.pendingWriteBytes).coerceIn(0, session.maxWindowBytes)
    }

    private fun encodeWindowField(session: TcpSession, windowBytes: Int): Int {
        return (windowBytes ushr session.ourWscaleShift).coerceIn(0, UNSCALED_WINDOW_BYTES)
    }

    private fun seqDiff(a: Long, b: Long): Int {
        return (a - b).toInt()
    }

    private fun processOpenTcp(sel: Selector, cmd: PendingCommand.OpenTcp) {
        tcpSessions.remove(cmd.key)?.let { closeTcpSession(it) }

        val channel = try {
            SocketChannel.open().apply {
                configureBlocking(false)
                socket().tcpNoDelay = true
                try {
                    socket().receiveBufferSize = SOCKET_BUF_SIZE
                    socket().sendBufferSize = SOCKET_BUF_SIZE
                } catch (_: Throwable) {
                }
            }
        } catch (_: Exception) {
            return
        }

        if (!protectSocket(channel.socket())) {
            try { channel.close() } catch (_: Exception) {}
            return
        }

        // Bind directly to the active physical Wi-Fi / Mobile network for reliable direct routing
        try {
            getActiveNetwork()?.bindSocket(channel.socket())
        } catch (_: Throwable) {
        }

        val wscaleShift = if (cmd.clientSupportsWscale) OUR_WSCALE_SHIFT else 0
        val maxWin = if (wscaleShift > 0) SCALED_WINDOW_BYTES else UNSCALED_WINDOW_BYTES

        val session = TcpSession(
            key = cmd.key,
            srcIp = cmd.srcIp,
            dstIp = cmd.dstIp,
            channel = channel,
            state = TcpState.CONNECTING,
            ourSeq = Random.nextLong(1000L, 0x7FFFFFFFL),
            theirNextSeq = (cmd.clientSeq + 1L) and 0xFFFFFFFFL,
            ourWscaleShift = wscaleShift,
            maxWindowBytes = maxWin,
            uid = cmd.uid,
            packageName = cmd.packageName,
            lastActiveMs = SystemClock.elapsedRealtime()
        )

        try {
            val targetAddr = InetSocketAddress(InetAddress.getByAddress(cmd.dstIp), cmd.key.dstPort)
            val connectedImmediately = channel.connect(targetAddr)
            if (connectedImmediately) {
                session.state = TcpState.SYN_RECEIVED
                session.selKey = channel.register(sel, SelectionKey.OP_READ, session)
                sendTcpSynAck(session)
            } else {
                session.selKey = channel.register(sel, SelectionKey.OP_CONNECT, session)
            }
            tcpSessions[cmd.key] = session
        } catch (_: Exception) {
            closeTcpSession(session)
            sendTcpControlPacket(
                srcIp = cmd.dstIp,
                dstIp = cmd.srcIp,
                srcPort = cmd.key.dstPort,
                dstPort = cmd.key.srcPort,
                seq = 0L,
                ack = (cmd.clientSeq + 1L) and 0xFFFFFFFFL,
                flags = TCP_RST or TCP_ACK
            )
        }
    }

    private fun sendTcpSynAck(session: TcpSession) {
        sendTcpControlPacket(
            srcIp = session.dstIp,
            dstIp = session.srcIp,
            srcPort = session.key.dstPort,
            dstPort = session.key.srcPort,
            seq = session.ourSeq,
            ack = session.theirNextSeq,
            flags = TCP_SYN or TCP_ACK,
            windowField = UNSCALED_WINDOW_BYTES,
            includeMss = true,
            wscaleShiftOption = if (session.ourWscaleShift > 0) session.ourWscaleShift else -1
        )
        session.ourSeq = (session.ourSeq + 1L) and 0xFFFFFFFFL
        session.lastAdvertisedWindowBytes = session.maxWindowBytes
    }

    private fun markSessionTouched(session: TcpSession) {
        if (!session.needsAck) {
            session.needsAck = true
            touchedTcpSessions.add(session)
        }
    }

    private fun processTcpUpstreamWrite(cmd: PendingCommand.TcpUpstreamWrite) {
        val session = tcpSessions[cmd.key]
        if (session == null) {
            // CRITICAL FIX: Immediately send RFC 793 TCP RST for unknown/stale non-SYN packets
            // (e.g. old WARP flows when user disables VPN while keeping Speed Control ON).
            // Apps detect the RST in <1ms and reconnect cleanly instead of hanging for 30-60s!
            if (!cmd.hasRst) {
                if (cmd.hasAck) {
                    sendTcpControlPacket(
                        srcIp = cmd.dstIp,
                        dstIp = cmd.srcIp,
                        srcPort = cmd.key.dstPort,
                        dstPort = cmd.key.srcPort,
                        seq = cmd.clientAck,
                        ack = 0L,
                        flags = TCP_RST,
                        windowField = 0
                    )
                } else {
                    val rstAck = (cmd.clientSeq + cmd.payload.size.toLong() + if (cmd.hasFin) 1L else 0L) and 0xFFFFFFFFL
                    sendTcpControlPacket(
                        srcIp = cmd.dstIp,
                        dstIp = cmd.srcIp,
                        srcPort = cmd.key.dstPort,
                        dstPort = cmd.key.srcPort,
                        seq = 0L,
                        ack = rstAck,
                        flags = TCP_RST or TCP_ACK,
                        windowField = 0
                    )
                }
            }
            return
        }

        session.lastActiveMs = SystemClock.elapsedRealtime()

        if (cmd.hasRst) {
            tcpSessions.remove(cmd.key)
            closeTcpSession(session)
            return
        }

        if (cmd.hasAck && session.state == TcpState.SYN_RECEIVED) {
            session.state = TcpState.ESTABLISHED
            val sk = session.selKey
            if (sk != null && sk.isValid) {
                sk.interestOps(sk.interestOps() or SelectionKey.OP_READ)
            }
        }

        if (cmd.payload.isNotEmpty()) {
            acceptTcpUploadPayload(session, cmd.clientSeq, cmd.payload)
            markSessionTouched(session)
        }

        if (cmd.hasFin && !session.localFinReceived) {
            session.localFinReceived = true
            session.theirNextSeq = (session.theirNextSeq + 1L) and 0xFFFFFFFFL
            if (session.pendingWrites.isNotEmpty() && session.uploadPausedUntilNs == 0L) {
                flushTcpPendingWrites(session, sendWindowUpdateIfOpened = false)
            }
            val winBytes = availableWindowBytes(session)
            session.lastAdvertisedWindowBytes = winBytes
            session.needsAck = false
            sendTcpControlPacket(
                srcIp = session.dstIp,
                dstIp = session.srcIp,
                srcPort = session.key.dstPort,
                dstPort = session.key.srcPort,
                seq = session.ourSeq,
                ack = session.theirNextSeq,
                flags = TCP_ACK,
                windowField = encodeWindowField(session, winBytes)
            )
            if (session.pendingWrites.isEmpty()) {
                try { session.channel.shutdownOutput() } catch (_: Exception) {}
            }
            if (!session.remoteFinSent) {
                session.remoteFinSent = true
                sendTcpControlPacket(
                    srcIp = session.dstIp,
                    dstIp = session.srcIp,
                    srcPort = session.key.dstPort,
                    dstPort = session.key.srcPort,
                    seq = session.ourSeq,
                    ack = session.theirNextSeq,
                    flags = TCP_FIN or TCP_ACK,
                    windowField = encodeWindowField(session, winBytes)
                )
                session.ourSeq = (session.ourSeq + 1L) and 0xFFFFFFFFL
            }
            session.state = TcpState.CLOSING
        }
    }

    private fun acceptTcpUploadPayload(session: TcpSession, segSeq: Long, payload: ByteArray) {
        val diff = seqDiff(segSeq, session.theirNextSeq)
        if (diff == 0) {
            enqueueTcpBytes(session, payload)
        } else if (diff < 0) {
            val overlap = -diff
            if (overlap < payload.size) {
                enqueueTcpBytes(session, payload.copyOfRange(overlap, payload.size))
            } else {
                return
            }
        } else {
            if (session.oooBuffer.size < MAX_OOO_SEGMENTS && diff < SCALED_WINDOW_BYTES) {
                val existing = session.oooBuffer[segSeq]
                if (existing == null || payload.size > existing.size) {
                    session.oooBuffer[segSeq] = payload
                }
            }
            return
        }

        while (session.oooBuffer.isNotEmpty()) {
            var bestSeq = -1L
            var bestDiff = Int.MAX_VALUE
            for (k in session.oooBuffer.keys) {
                val d = seqDiff(k, session.theirNextSeq)
                if (d < bestDiff) {
                    bestDiff = d
                    bestSeq = k
                }
            }
            if (bestDiff > 0) break
            val seg = session.oooBuffer.remove(bestSeq) ?: break
            if (bestDiff == 0) {
                enqueueTcpBytes(session, seg)
            } else {
                val ov = -bestDiff
                if (ov < seg.size) {
                    enqueueTcpBytes(session, seg.copyOfRange(ov, seg.size))
                }
            }
        }
    }

    private fun enqueueTcpBytes(session: TcpSession, bytes: ByteArray) {
        session.theirNextSeq = (session.theirNextSeq + bytes.size.toLong()) and 0xFFFFFFFFL
        session.pendingWrites.addLast(ByteBuffer.wrap(bytes))
        session.pendingWriteBytes += bytes.size
    }

    private fun processSendUdp(sel: Selector, cmd: PendingCommand.SendUdp) {
        val nowMs = SystemClock.elapsedRealtime()
        val isDns = (cmd.key.dstPort == PORT_DNS || cmd.key.srcPort == PORT_DNS)
        val rule = cmd.packageName?.let { appRules[it] }

        // Non-blocking UDP upload rate check (never throttles DNS or stalls tunReaderThread)
        if (!isDns && shaperActive && rule?.isExempt != true) {
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val allowed = computeAllowedUploadBytes(nowNs, rule)
            if (allowed == 0) {
                return
            }
            if (allowed < Int.MAX_VALUE) {
                consumeUploadTokens(cmd.payload.size, nowNs, rule)
            }
        }

        var session = udpSessions[cmd.key]
        if (session == null) {
            val channel = try {
                DatagramChannel.open().apply { configureBlocking(false) }
            } catch (_: Exception) {
                return
            }
            if (!protectDatagram(channel.socket())) {
                try { channel.close() } catch (_: Exception) {}
                return
            }
            try {
                getActiveNetwork()?.bindSocket(channel.socket())
            } catch (_: Throwable) {
            }
            try {
                val targetAddr = InetSocketAddress(InetAddress.getByAddress(cmd.dstIp), cmd.key.dstPort)
                channel.connect(targetAddr)
                val newSession = UdpSession(
                    key = cmd.key,
                    srcIp = cmd.srcIp,
                    dstIp = cmd.dstIp,
                    channel = channel,
                    uid = cmd.uid,
                    packageName = cmd.packageName,
                    lastActiveMs = nowMs
                )
                newSession.selKey = channel.register(sel, SelectionKey.OP_READ, newSession)
                udpSessions[cmd.key] = newSession
                session = newSession
            } catch (_: Exception) {
                try { channel.close() } catch (_: Exception) {}
                return
            }
        }

        session.lastActiveMs = nowMs
        try {
            val written = session.channel.write(ByteBuffer.wrap(cmd.payload))
            if (written > 0) {
                totalTxBytes.addAndGet(written.toLong())
            }
        } catch (_: Exception) {
            udpSessions.remove(cmd.key)
            closeUdpSession(session)
        }
    }

    private fun handleTcpSelection(key: SelectionKey, session: TcpSession) {
        if (key.isConnectable) {
            try {
                if (session.channel.finishConnect()) {
                    session.state = TcpState.SYN_RECEIVED
                    key.interestOps(SelectionKey.OP_READ)
                    sendTcpSynAck(session)
                    session.lastActiveMs = SystemClock.elapsedRealtime()
                }
            } catch (_: Exception) {
                tcpSessions.remove(session.key)
                closeTcpSession(session)
                sendTcpControlPacket(
                    srcIp = session.dstIp,
                    dstIp = session.srcIp,
                    srcPort = session.key.dstPort,
                    dstPort = session.key.srcPort,
                    seq = session.ourSeq,
                    ack = session.theirNextSeq,
                    flags = TCP_RST or TCP_ACK
                )
            }
            return
        }

        if (key.isWritable) {
            flushTcpPendingWrites(session, sendWindowUpdateIfOpened = true)
        }
        if (key.isReadable) {
            readFromTcpUpstream(key, session)
        }
    }

    /**
     * Flushes queued upload data using NIO gathering write (writev) when unlimited,
     * and non-blocking per-session token-bucket pacing when upload limits are active.
     * Naturally applies RFC TCP Receive Window backpressure per app with ZERO reader-thread stalls.
     */
    private fun flushTcpPendingWrites(session: TcpSession, sendWindowUpdateIfOpened: Boolean) {
        val sk = session.selKey
        val rule = session.packageName?.let { appRules[it] }
        val isDns = (session.key.dstPort == PORT_DNS || session.key.srcPort == PORT_DNS)
        var totalWritten = 0L

        try {
            while (session.pendingWrites.isNotEmpty()) {
                val nowNs = SystemClock.elapsedRealtimeNanos()
                val allowedUpload = if (isDns) Int.MAX_VALUE else computeAllowedUploadBytes(nowNs, rule)

                if (allowedUpload == 0) {
                    val waitNs = computeUploadWaitNanos(nowNs, rule, 512)
                    session.uploadPausedUntilNs = nowNs + waitNs
                    if (sk != null && sk.isValid) {
                        sk.interestOps(sk.interestOps() and SelectionKey.OP_WRITE.inv())
                    }
                    break
                }

                if (allowedUpload == Int.MAX_VALUE) {
                    // Unlimited fast path: full-speed gathering writev
                    var count = 0
                    val iter = session.pendingWrites.iterator()
                    while (iter.hasNext() && count < MAX_GATHER_BUFFERS) {
                        gatherBufferArray[count++] = iter.next()
                    }

                    val written = session.channel.write(gatherBufferArray, 0, count)
                    for (i in 0 until count) gatherBufferArray[i] = null

                    if (written > 0L) {
                        totalWritten += written
                        session.pendingWriteBytes = (session.pendingWriteBytes - written.toInt()).coerceAtLeast(0)
                        totalTxBytes.addAndGet(written)
                        session.lastActiveMs = SystemClock.elapsedRealtime()
                    }

                    while (session.pendingWrites.isNotEmpty() && !session.pendingWrites.first().hasRemaining()) {
                        session.pendingWrites.removeFirst()
                    }

                    if (written == 0L || (session.pendingWrites.isNotEmpty() && session.pendingWrites.first().hasRemaining())) {
                        if (sk != null && sk.isValid) {
                            sk.interestOps(sk.interestOps() or SelectionKey.OP_WRITE)
                        }
                        break
                    }
                } else {
                    // Throttled path: write up to allowedUpload bytes non-blockingly
                    val firstBuf = session.pendingWrites.first()
                    val origLimit = firstBuf.limit()
                    val toWrite = min(firstBuf.remaining(), allowedUpload)
                    firstBuf.limit(firstBuf.position() + toWrite)

                    val written = session.channel.write(firstBuf)
                    firstBuf.limit(origLimit)

                    if (written > 0) {
                        consumeUploadTokens(written, nowNs, rule)
                        totalWritten += written.toLong()
                        session.pendingWriteBytes = (session.pendingWriteBytes - written).coerceAtLeast(0)
                        totalTxBytes.addAndGet(written.toLong())
                        session.lastActiveMs = SystemClock.elapsedRealtime()
                    }

                    if (!firstBuf.hasRemaining()) {
                        session.pendingWrites.removeFirst()
                    }

                    if (written == 0) {
                        if (sk != null && sk.isValid) {
                            sk.interestOps(sk.interestOps() or SelectionKey.OP_WRITE)
                        }
                        break
                    }
                }
            }

            if (session.pendingWrites.isEmpty()) {
                session.pendingWriteBytes = 0
                session.uploadPausedUntilNs = 0L
                if (sk != null && sk.isValid) {
                    sk.interestOps(sk.interestOps() and SelectionKey.OP_WRITE.inv())
                }
                if (session.localFinReceived) {
                    session.channel.shutdownOutput()
                }
            }

            if (sendWindowUpdateIfOpened && totalWritten > 0L) {
                val newWin = availableWindowBytes(session)
                val lastWin = session.lastAdvertisedWindowBytes
                val reopenedFromZero = lastWin < MAX_TCP_PAYLOAD * 4 && newWin >= MAX_TCP_PAYLOAD * 4
                val grewSignificantly = (newWin - lastWin) >= 65536
                if (reopenedFromZero || grewSignificantly || (session.pendingWrites.isEmpty() && lastWin < session.maxWindowBytes / 2)) {
                    session.lastAdvertisedWindowBytes = newWin
                    sendTcpControlPacket(
                        srcIp = session.dstIp,
                        dstIp = session.srcIp,
                        srcPort = session.key.dstPort,
                        dstPort = session.key.srcPort,
                        seq = session.ourSeq,
                        ack = session.theirNextSeq,
                        flags = TCP_ACK,
                        windowField = encodeWindowField(session, newWin)
                    )
                }
            }
        } catch (_: Exception) {
            for (i in 0 until MAX_GATHER_BUFFERS) gatherBufferArray[i] = null
            tcpSessions.remove(session.key)
            closeTcpSession(session)
        }
    }

    private fun readFromTcpUpstream(key: SelectionKey, session: TcpSession) {
        val rule = session.packageName?.let { appRules[it] }
        if (isRuleBlockedOnCurrentNetwork(rule)) {
            tcpSessions.remove(session.key)
            closeTcpSession(session)
            sendTcpControlPacket(
                srcIp = session.dstIp,
                dstIp = session.srcIp,
                srcPort = session.key.dstPort,
                dstPort = session.key.srcPort,
                seq = session.ourSeq,
                ack = session.theirNextSeq,
                flags = TCP_RST or TCP_ACK
            )
            return
        }

        val isDns = (session.key.dstPort == PORT_DNS || session.key.srcPort == PORT_DNS)

        for (burst in 0 until MAX_TCP_READ_BURST) {
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val allowedBytes = if (isDns) MAX_TCP_PAYLOAD else computeAllowedDownloadBytes(nowNs, rule)
            if (allowedBytes <= 0) {
                val waitNs = computeDownloadWaitNanos(nowNs, rule, 512)
                session.pausedUntilNs = nowNs + waitNs
                key.interestOps(key.interestOps() and SelectionKey.OP_READ.inv())
                return
            }

            selectorReadBuffer.clear()
            selectorReadBuffer.limit(allowedBytes)

            val bytesRead = try {
                session.channel.read(selectorReadBuffer)
            } catch (_: Exception) {
                tcpSessions.remove(session.key)
                closeTcpSession(session)
                sendTcpControlPacket(
                    srcIp = session.dstIp,
                    dstIp = session.srcIp,
                    srcPort = session.key.dstPort,
                    dstPort = session.key.srcPort,
                    seq = session.ourSeq,
                    ack = session.theirNextSeq,
                    flags = TCP_RST or TCP_ACK
                )
                return
            }

            if (bytesRead == -1) {
                if (!session.remoteFinSent) {
                    session.remoteFinSent = true
                    val winBytes = availableWindowBytes(session)
                    session.lastAdvertisedWindowBytes = winBytes
                    sendTcpControlPacket(
                        srcIp = session.dstIp,
                        dstIp = session.srcIp,
                        srcPort = session.key.dstPort,
                        dstPort = session.key.srcPort,
                        seq = session.ourSeq,
                        ack = session.theirNextSeq,
                        flags = TCP_FIN or TCP_ACK,
                        windowField = encodeWindowField(session, winBytes)
                    )
                    session.ourSeq = (session.ourSeq + 1L) and 0xFFFFFFFFL
                }
                session.state = TcpState.CLOSING
                key.interestOps(key.interestOps() and SelectionKey.OP_READ.inv())
                return
            }

            if (bytesRead == 0) break

            if (!isDns) {
                consumeDownloadTokens(bytesRead, nowNs, rule)
            }
            totalRxBytes.addAndGet(bytesRead.toLong())
            session.lastActiveMs = SystemClock.elapsedRealtime()

            val winBytes = availableWindowBytes(session)
            session.lastAdvertisedWindowBytes = winBytes
            selectorReadBuffer.flip()
            sendTcpDataPacket(
                srcIp = session.dstIp,
                dstIp = session.srcIp,
                srcPort = session.key.dstPort,
                dstPort = session.key.srcPort,
                seq = session.ourSeq,
                ack = session.theirNextSeq,
                windowField = encodeWindowField(session, winBytes),
                payloadBuffer = selectorReadBuffer,
                payloadLen = bytesRead
            )
            session.ourSeq = (session.ourSeq + bytesRead.toLong()) and 0xFFFFFFFFL

            if (bytesRead < allowedBytes) break
        }
    }

    private fun handleUdpSelection(key: SelectionKey, session: UdpSession) {
        if (!key.isReadable) return

        val rule = session.packageName?.let { appRules[it] }
        if (isRuleBlockedOnCurrentNetwork(rule)) {
            udpSessions.remove(session.key)
            closeUdpSession(session)
            return
        }

        val isDns = (session.key.dstPort == PORT_DNS || session.key.srcPort == PORT_DNS)
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val allowedBytes = if (isDns) MAX_TCP_PAYLOAD else computeAllowedDownloadBytes(nowNs, rule)
        if (allowedBytes <= 0) {
            val waitNs = computeDownloadWaitNanos(nowNs, rule, 512)
            session.pausedUntilNs = nowNs + waitNs
            key.interestOps(key.interestOps() and SelectionKey.OP_READ.inv())
            return
        }

        selectorReadBuffer.clear()
        selectorReadBuffer.limit(MAX_TCP_PAYLOAD)

        val bytesRead = try {
            session.channel.read(selectorReadBuffer)
        } catch (_: Exception) {
            udpSessions.remove(session.key)
            closeUdpSession(session)
            return
        }

        if (bytesRead > 0) {
            if (!isDns) {
                consumeDownloadTokens(bytesRead, nowNs, rule)
            }
            totalRxBytes.addAndGet(bytesRead.toLong())
            session.lastActiveMs = SystemClock.elapsedRealtime()

            selectorReadBuffer.flip()
            sendUdpPacket(
                srcIp = session.dstIp,
                dstIp = session.srcIp,
                srcPort = session.key.dstPort,
                dstPort = session.key.srcPort,
                payloadBuffer = selectorReadBuffer,
                payloadLen = bytesRead
            )
        }
    }

    private fun computeAllowedDownloadBytes(nowNs: Long, rule: AppRule?): Int {
        if (!shaperActive || rule?.isExempt == true) return MAX_TCP_PAYLOAD
        return if (rule != null && rule.downloadLimitKbps > 0) {
            val appBucket = appDlBuckets.computeIfAbsent(rule.packageName) {
                TokenBucket().apply { updateLimitKbps(rule.downloadLimitKbps) }
            }
            appBucket.availableBytesForRead(nowNs, MAX_TCP_PAYLOAD)
        } else {
            globalDlBucket.availableBytesForRead(nowNs, MAX_TCP_PAYLOAD)
        }
    }

    private fun computeDownloadWaitNanos(nowNs: Long, rule: AppRule?, neededBytes: Int): Long {
        if (!shaperActive || rule?.isExempt == true) return 0L
        return if (rule != null && rule.downloadLimitKbps > 0) {
            val appBucket = appDlBuckets.computeIfAbsent(rule.packageName) {
                TokenBucket().apply { updateLimitKbps(rule.downloadLimitKbps) }
            }
            appBucket.nanosUntilAvailable(nowNs, neededBytes)
        } else {
            globalDlBucket.nanosUntilAvailable(nowNs, neededBytes)
        }
    }

    private fun consumeDownloadTokens(bytes: Int, nowNs: Long, rule: AppRule?) {
        if (!shaperActive || rule?.isExempt == true) return
        if (rule != null && rule.downloadLimitKbps > 0) {
            appDlBuckets[rule.packageName]?.consume(bytes, nowNs)
        } else {
            globalDlBucket.consume(bytes, nowNs)
        }
    }

    private fun computeAllowedUploadBytes(nowNs: Long, rule: AppRule?): Int {
        if (!shaperActive || rule?.isExempt == true) return Int.MAX_VALUE
        return if (rule != null && rule.uploadLimitKbps > 0) {
            val appBucket = appUlBuckets.computeIfAbsent(rule.packageName) {
                TokenBucket().apply { updateLimitKbps(rule.uploadLimitKbps) }
            }
            if (appBucket.isUnlimited()) Int.MAX_VALUE else appBucket.availableBytesForRead(nowNs, MAX_TCP_PAYLOAD * 4)
        } else {
            if (globalUlBucket.isUnlimited()) Int.MAX_VALUE else globalUlBucket.availableBytesForRead(nowNs, MAX_TCP_PAYLOAD * 4)
        }
    }

    private fun computeUploadWaitNanos(nowNs: Long, rule: AppRule?, neededBytes: Int): Long {
        if (!shaperActive || rule?.isExempt == true) return 0L
        return if (rule != null && rule.uploadLimitKbps > 0) {
            val appBucket = appUlBuckets.computeIfAbsent(rule.packageName) {
                TokenBucket().apply { updateLimitKbps(rule.uploadLimitKbps) }
            }
            appBucket.nanosUntilAvailable(nowNs, neededBytes)
        } else {
            globalUlBucket.nanosUntilAvailable(nowNs, neededBytes)
        }
    }

    private fun consumeUploadTokens(bytes: Int, nowNs: Long, rule: AppRule?) {
        if (!shaperActive || rule?.isExempt == true) return
        if (rule != null && rule.uploadLimitKbps > 0) {
            appUlBuckets[rule.packageName]?.consume(bytes, nowNs)
        } else {
            globalUlBucket.consume(bytes, nowNs)
        }
    }

    private fun cleanupIdleSessions(nowMs: Long) {
        val tcpIter = tcpSessions.entries.iterator()
        while (tcpIter.hasNext()) {
            val entry = tcpIter.next()
            val session = entry.value
            val timeout = if (session.state == TcpState.CLOSING) CLOSING_TIMEOUT_MS else SESSION_IDLE_TIMEOUT_MS
            if (nowMs - session.lastActiveMs > timeout) {
                tcpIter.remove()
                closeTcpSession(session)
            }
        }

        val udpIter = udpSessions.entries.iterator()
        while (udpIter.hasNext()) {
            val entry = udpIter.next()
            if (nowMs - entry.value.lastActiveMs > SESSION_IDLE_TIMEOUT_MS) {
                udpIter.remove()
                closeUdpSession(entry.value)
            }
        }
    }

    private fun closeTcpSession(session: TcpSession) {
        session.state = TcpState.CLOSED
        session.oooBuffer.clear()
        session.pendingWrites.clear()
        session.pendingWriteBytes = 0
        try { session.selKey?.cancel() } catch (_: Exception) {}
        try { session.channel.close() } catch (_: Exception) {}
    }

    private fun closeUdpSession(session: UdpSession) {
        try { session.selKey?.cancel() } catch (_: Exception) {}
        try { session.channel.close() } catch (_: Exception) {}
    }

    private fun resumeAllPausedSessions() {
        for (session in tcpSessions.values) {
            val sk = session.selKey
            if (session.pausedUntilNs > 0L) {
                session.pausedUntilNs = 0L
                if (sk != null && sk.isValid && session.state == TcpState.ESTABLISHED) {
                    sk.interestOps(sk.interestOps() or SelectionKey.OP_READ)
                }
            }
            if (session.uploadPausedUntilNs > 0L) {
                session.uploadPausedUntilNs = 0L
                if (sk != null && sk.isValid && session.pendingWrites.isNotEmpty() && session.state != TcpState.CLOSED) {
                    sk.interestOps(sk.interestOps() or SelectionKey.OP_WRITE)
                }
            }
        }
        for (session in udpSessions.values) {
            if (session.pausedUntilNs > 0L) {
                session.pausedUntilNs = 0L
                val sk = session.selKey
                if (sk != null && sk.isValid) {
                    sk.interestOps(sk.interestOps() or SelectionKey.OP_READ)
                }
            }
        }
    }

    private fun closeAllSessions(sendRstToLocal: Boolean) {
        for (session in tcpSessions.values) {
            if (sendRstToLocal && running.get() && session.state != TcpState.CLOSED) {
                sendTcpControlPacket(
                    srcIp = session.dstIp,
                    dstIp = session.srcIp,
                    srcPort = session.key.dstPort,
                    dstPort = session.key.srcPort,
                    seq = session.ourSeq,
                    ack = session.theirNextSeq,
                    flags = TCP_RST or TCP_ACK,
                    windowField = 0
                )
            }
            closeTcpSession(session)
        }
        tcpSessions.clear()
        for (session in udpSessions.values) closeUdpSession(session)
        udpSessions.clear()
    }

    /**
     * Sends an RFC 4443 ICMPv6 Destination Unreachable (Code 1: Administratively Prohibited)
     * in response to IPv6 packets so Android fails over to IPv4 immediately instead of hanging.
     */
    private fun sendIcmpv6AdminProhibited(origPkt: ByteArray, origLen: Int) {
        if (origLen < 40 || !running.get()) return
        // Never reply to IPv6 multicast packets (dst byte 0 == 0xFF)
        if ((origPkt[24].toInt() and 0xFF) == 0xFF) return
        // Never reply to ICMPv6 error messages (nextHeader == 58 and type < 128)
        val nextHeader = origPkt[6].toInt() and 0xFF
        if (nextHeader == PROTOCOL_ICMPV6 && origLen >= 41 && (origPkt[40].toInt() and 0xFF) < 128) {
            return
        }

        val quoteLen = min(origLen, 1184) // 40 IPv6 + 8 ICMPv6 + 1184 = 1232 <= 1280 min IPv6 MTU
        val icmpLen = 8 + quoteLen
        val totalLen = 40 + icmpLen

        synchronized(tunWriteLock) {
            txPacketArray[0] = 0x60
            txPacketArray[1] = 0
            txPacketArray[2] = 0
            txPacketArray[3] = 0
            writeUInt16(txPacketArray, 4, icmpLen)
            txPacketArray[6] = PROTOCOL_ICMPV6.toByte()
            txPacketArray[7] = 64
            System.arraycopy(TUN_LOCAL_IPV6_ROUTER, 0, txPacketArray, 8, 16)
            System.arraycopy(origPkt, 8, txPacketArray, 24, 16)

            // ICMPv6 header
            txPacketArray[40] = 1 // Type 1: Destination Unreachable
            txPacketArray[41] = 1 // Code 1: Communication administratively prohibited
            txPacketArray[42] = 0
            txPacketArray[43] = 0
            txPacketArray[44] = 0
            txPacketArray[45] = 0
            txPacketArray[46] = 0
            txPacketArray[47] = 0
            System.arraycopy(origPkt, 0, txPacketArray, 48, quoteLen)

            // Compute ICMPv6 checksum including IPv6 pseudo-header
            var sum = 0L
            for (i in 8 until 40 step 2) {
                sum += ((txPacketArray[i].toInt() and 0xFF) shl 8) or (txPacketArray[i + 1].toInt() and 0xFF)
            }
            sum += icmpLen.toLong()
            sum += PROTOCOL_ICMPV6.toLong()

            var idx = 40
            val end = 40 + icmpLen
            while (idx + 1 < end) {
                sum += ((txPacketArray[idx].toInt() and 0xFF) shl 8) or (txPacketArray[idx + 1].toInt() and 0xFF)
                idx += 2
            }
            if (idx < end) sum += (txPacketArray[idx].toInt() and 0xFF) shl 8
            while ((sum ushr 16) != 0L) sum = (sum and 0xFFFFL) + (sum ushr 16)

            val csum = sum.inv().toInt() and 0xFFFF
            writeUInt16(txPacketArray, 42, csum)
            writePacketToTun(txPacketArray, totalLen)
        }
    }

    private fun sendTcpControlPacket(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        seq: Long,
        ack: Long,
        flags: Int,
        windowField: Int = UNSCALED_WINDOW_BYTES,
        includeMss: Boolean = false,
        wscaleShiftOption: Int = -1
    ) {
        synchronized(tunWriteLock) {
            val optBytes = (if (includeMss) 4 else 0) + (if (wscaleShiftOption >= 0) 4 else 0)
            val tcpHeaderLen = 20 + optBytes
            val totalLen = 20 + tcpHeaderLen
            buildIpv4Header(txPacketArray, totalLen, PROTOCOL_TCP, srcIp, dstIp)

            val off = 20
            writeUInt16(txPacketArray, off, srcPort)
            writeUInt16(txPacketArray, off + 2, dstPort)
            writeUInt32(txPacketArray, off + 4, seq)
            writeUInt32(txPacketArray, off + 8, ack)
            txPacketArray[off + 12] = ((tcpHeaderLen / 4) shl 4).toByte()
            txPacketArray[off + 13] = flags.toByte()
            writeUInt16(txPacketArray, off + 14, windowField.coerceIn(0, UNSCALED_WINDOW_BYTES))
            writeUInt16(txPacketArray, off + 16, 0)
            writeUInt16(txPacketArray, off + 18, 0)

            var optPos = off + 20
            if (includeMss) {
                txPacketArray[optPos] = 0x02
                txPacketArray[optPos + 1] = 0x04
                writeUInt16(txPacketArray, optPos + 2, MAX_TCP_PAYLOAD)
                optPos += 4
            }
            if (wscaleShiftOption >= 0) {
                txPacketArray[optPos] = 0x01
                txPacketArray[optPos + 1] = 0x03
                txPacketArray[optPos + 2] = 0x03
                txPacketArray[optPos + 3] = wscaleShiftOption.coerceIn(0, 14).toByte()
            }

            val tcpChecksum = computeTransportChecksum(
                srcIp = srcIp,
                dstIp = dstIp,
                protocol = PROTOCOL_TCP,
                pkt = txPacketArray,
                transportOffset = off,
                transportLength = tcpHeaderLen
            )
            writeUInt16(txPacketArray, off + 16, tcpChecksum)
            writePacketToTun(txPacketArray, totalLen)
        }
    }

    private fun sendTcpDataPacket(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        seq: Long,
        ack: Long,
        windowField: Int,
        payloadBuffer: ByteBuffer,
        payloadLen: Int
    ) {
        synchronized(tunWriteLock) {
            val tcpHeaderLen = 20
            val totalLen = 20 + tcpHeaderLen + payloadLen
            buildIpv4Header(txPacketArray, totalLen, PROTOCOL_TCP, srcIp, dstIp)

            val off = 20
            writeUInt16(txPacketArray, off, srcPort)
            writeUInt16(txPacketArray, off + 2, dstPort)
            writeUInt32(txPacketArray, off + 4, seq)
            writeUInt32(txPacketArray, off + 8, ack)
            txPacketArray[off + 12] = ((tcpHeaderLen / 4) shl 4).toByte()
            txPacketArray[off + 13] = (TCP_PSH or TCP_ACK).toByte()
            writeUInt16(txPacketArray, off + 14, windowField.coerceIn(0, UNSCALED_WINDOW_BYTES))
            writeUInt16(txPacketArray, off + 16, 0)
            writeUInt16(txPacketArray, off + 18, 0)

            payloadBuffer.get(txPacketArray, off + tcpHeaderLen, payloadLen)

            val tcpChecksum = computeTransportChecksum(
                srcIp = srcIp,
                dstIp = dstIp,
                protocol = PROTOCOL_TCP,
                pkt = txPacketArray,
                transportOffset = off,
                transportLength = tcpHeaderLen + payloadLen
            )
            writeUInt16(txPacketArray, off + 16, tcpChecksum)
            writePacketToTun(txPacketArray, totalLen)
        }
    }

    private fun sendUdpPacket(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        payloadBuffer: ByteBuffer,
        payloadLen: Int
    ) {
        synchronized(tunWriteLock) {
            val udpLen = 8 + payloadLen
            val totalLen = 20 + udpLen
            buildIpv4Header(txPacketArray, totalLen, PROTOCOL_UDP, srcIp, dstIp)

            val off = 20
            writeUInt16(txPacketArray, off, srcPort)
            writeUInt16(txPacketArray, off + 2, dstPort)
            writeUInt16(txPacketArray, off + 4, udpLen)
            writeUInt16(txPacketArray, off + 6, 0)

            payloadBuffer.get(txPacketArray, off + 8, payloadLen)

            var udpChecksum = computeTransportChecksum(
                srcIp = srcIp,
                dstIp = dstIp,
                protocol = PROTOCOL_UDP,
                pkt = txPacketArray,
                transportOffset = off,
                transportLength = udpLen
            )
            if (udpChecksum == 0) udpChecksum = 0xFFFF
            writeUInt16(txPacketArray, off + 6, udpChecksum)
            writePacketToTun(txPacketArray, totalLen)
        }
    }

    private fun writePacketToTun(pkt: ByteArray, length: Int) {
        if (!running.get()) return
        try {
            tunOutput.write(pkt, 0, length)
        } catch (_: Exception) {
        }
    }

    private fun buildIpv4Header(
        pkt: ByteArray,
        totalLen: Int,
        protocol: Int,
        srcIp: ByteArray,
        dstIp: ByteArray
    ) {
        pkt[0] = 0x45
        pkt[1] = 0x00
        writeUInt16(pkt, 2, totalLen)
        writeUInt16(pkt, 4, ipIdentification.getAndIncrement() and 0xFFFF)
        writeUInt16(pkt, 6, 0x4000)
        pkt[8] = 64
        pkt[9] = protocol.toByte()
        pkt[10] = 0
        pkt[11] = 0
        System.arraycopy(srcIp, 0, pkt, 12, 4)
        System.arraycopy(dstIp, 0, pkt, 16, 4)
        writeUInt16(pkt, 10, computeChecksum(pkt, 0, 20))
    }

    private fun computeChecksum(data: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) sum += (data[i].toInt() and 0xFF) shl 8
        while ((sum ushr 16) != 0L) sum = (sum and 0xFFFFL) + (sum ushr 16)
        return sum.inv().toInt() and 0xFFFF
    }

    private fun computeTransportChecksum(
        srcIp: ByteArray,
        dstIp: ByteArray,
        protocol: Int,
        pkt: ByteArray,
        transportOffset: Int,
        transportLength: Int
    ): Int {
        var sum = 0L
        sum += ((srcIp[0].toInt() and 0xFF) shl 8) or (srcIp[1].toInt() and 0xFF)
        sum += ((srcIp[2].toInt() and 0xFF) shl 8) or (srcIp[3].toInt() and 0xFF)
        sum += ((dstIp[0].toInt() and 0xFF) shl 8) or (dstIp[1].toInt() and 0xFF)
        sum += ((dstIp[2].toInt() and 0xFF) shl 8) or (dstIp[3].toInt() and 0xFF)
        sum += protocol.toLong()
        sum += transportLength.toLong()

        var i = transportOffset
        val end = transportOffset + transportLength
        while (i + 1 < end) {
            sum += ((pkt[i].toInt() and 0xFF) shl 8) or (pkt[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) sum += (pkt[i].toInt() and 0xFF) shl 8
        while ((sum ushr 16) != 0L) sum = (sum and 0xFFFFL) + (sum ushr 16)
        return sum.inv().toInt() and 0xFFFF
    }

    private fun resolveUid(
        protocol: Int,
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        key: SessionKey
    ): Int {
        tupleUidCache[key]?.let { return it }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1

        val osProto = when (protocol) {
            PROTOCOL_TCP -> OsConstants.IPPROTO_TCP
            PROTOCOL_UDP -> OsConstants.IPPROTO_UDP
            else -> return -1
        }
        val uid = try {
            val local = InetSocketAddress(InetAddress.getByAddress(srcIp), srcPort)
            val remote = InetSocketAddress(InetAddress.getByAddress(dstIp), dstPort)
            connectivityManager.getConnectionOwnerUid(osProto, local, remote)
        } catch (_: Exception) {
            -1
        }
        if (uid >= 0) {
            if (tupleUidCache.size > 4096) tupleUidCache.clear()
            tupleUidCache[key] = uid
        }
        return uid
    }

    private fun resolvePackageName(uid: Int): String? {
        uidPackageCache[uid]?.let { return it }
        val pkg = try {
            packageManager.getPackagesForUid(uid)?.firstOrNull()
        } catch (_: Exception) {
            null
        }
        if (pkg != null) {
            if (uidPackageCache.size > 1024) uidPackageCache.clear()
            uidPackageCache[uid] = pkg
        }
        return pkg
    }

    private fun readInt32(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
    }

    private fun readUInt32(data: ByteArray, offset: Int): Long {
        return ((data[offset].toLong() and 0xFFL) shl 24) or
            ((data[offset + 1].toLong() and 0xFFL) shl 16) or
            ((data[offset + 2].toLong() and 0xFFL) shl 8) or
            (data[offset + 3].toLong() and 0xFFL)
    }

    private fun writeUInt16(data: ByteArray, offset: Int, value: Int) {
        data[offset] = ((value ushr 8) and 0xFF).toByte()
        data[offset + 1] = (value and 0xFF).toByte()
    }

    private fun writeUInt32(data: ByteArray, offset: Int, value: Long) {
        data[offset] = ((value ushr 24) and 0xFF).toByte()
        data[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        data[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        data[offset + 3] = (value and 0xFF).toByte()
    }
}
