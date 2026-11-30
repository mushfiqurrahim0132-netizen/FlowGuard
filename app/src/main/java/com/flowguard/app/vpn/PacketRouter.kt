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
        private const val MAX_TCP_READ_BURST = 8
        private const val MAX_TCP_WINDOW = 65535
        private const val STATS_TICK_MS = 250L
        private const val CLEANUP_INTERVAL_MS = 2_000L
        private const val SESSION_IDLE_TIMEOUT_MS = 60_000L
        private const val CLOSING_TIMEOUT_MS = 4_000L
        private const val PROTOCOL_ICMP = 1
        private const val PROTOCOL_TCP = 6
        private const val PROTOCOL_UDP = 17
        private const val TCP_FIN = 0x01
        private const val TCP_SYN = 0x02
        private const val TCP_RST = 0x04
        private const val TCP_PSH = 0x08
        private const val TCP_ACK = 0x10

        val TUN_LOCAL_IPV4_BYTES = byteArrayOf(10, 0, 0, 2)
    }

    private class TokenBucket {
        @Volatile
        private var bytesPerSec: Long = 0L
        private var tokens: Double = 0.0
        private var maxBurst: Double = 0.0
        private var lastRefillNs: Long = SystemClock.elapsedRealtimeNanos()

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

        @Synchronized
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

        @Synchronized
        fun availableBytesForRead(nowNs: Long, maxChunk: Int): Int {
            val bps = bytesPerSec
            if (bps <= 0L) return maxChunk
            refillLocked(nowNs)
            return if (tokens >= 1.0) {
                min(maxChunk, tokens.toInt()).coerceAtLeast(1)
            } else {
                0
            }
        }

        @Synchronized
        fun nanosUntilAvailable(nowNs: Long, neededBytes: Int): Long {
            val bps = bytesPerSec
            if (bps <= 0L) return 0L
            refillLocked(nowNs)
            val target = min(neededBytes.toDouble(), maxBurst)
            if (tokens >= target) return 0L
            val deficit = target - tokens
            return ((deficit / bps.toDouble()) * 1_000_000_000.0).toLong().coerceAtLeast(1_000_000L)
        }

        @Synchronized
        fun consume(bytes: Int, nowNs: Long) {
            val bps = bytesPerSec
            if (bps <= 0L || bytes <= 0) return
            refillLocked(nowNs)
            tokens -= bytes.toDouble()
            if (tokens < -maxBurst) {
                tokens = -maxBurst
            }
        }

        @Synchronized
        fun computeWaitNanosAndConsume(bytes: Int): Long {
            val bps = bytesPerSec
            if (bps <= 0L || bytes <= 0) return 0L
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
            val uid: Int,
            val packageName: String?
        ) : PendingCommand()

        class TcpUpstreamWrite(
            val key: SessionKey,
            val payload: ByteArray,
            val clientSeq: Long,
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

        object CloseDirectSessions : PendingCommand()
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
        val uid: Int,
        val packageName: String?,
        var lastActiveMs: Long,
        var selKey: SelectionKey? = null,
        val pendingWrites: ArrayDeque<ByteBuffer> = ArrayDeque(),
        var pendingWriteBytes: Int = 0,
        var remoteFinSent: Boolean = false,
        var localFinReceived: Boolean = false,
        var pausedUntilNs: Long = 0L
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

    private val totalRxBytes = AtomicLong(0L)
    private val totalTxBytes = AtomicLong(0L)
    private val droppedIpv6Count = AtomicLong(0L)
    private val ipIdentification = AtomicInteger(1)

    private val tunReadArray = ByteArray(READ_BUFFER_SIZE)
    private val selectorReadBuffer = ByteBuffer.allocate(MTU + 64)
    private val txPacketArray = ByteArray(MTU + 128)

    @Volatile
    private var selector: Selector? = null
    private var readerThread: Thread? = null
    private var selectorThread: Thread? = null
    private var statsThread: Thread? = null

    fun setShaperActive(active: Boolean) {
        shaperActive = active
        commandQueue.add(PendingCommand.ResumePausedSessions)
        selector?.wakeup()
    }

    fun enableWireGuard(
        params: WireGuardParams,
        onStateChanged: (connected: Boolean, endpointLabel: String, detail: String) -> Unit
    ) {
        synchronized(wgLock) {
            wireGuardTunnel?.stop()
            wireGuardTunnel = null
            encryptionDesired = true
            commandQueue.add(PendingCommand.CloseDirectSessions)
            selector?.wakeup()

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
        selector?.wakeup()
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
        selector?.wakeup()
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

    /**
     * Dedicated 250ms high-precision speed sampler using exact nanosecond deltas
     * and a responsive 500ms sliding window (2 x 250ms slices).
     * Eliminates upload lag, selector-sleep jitter, and delayed drop-to-zero.
     */
    private fun runStatsLoop() {
        var prevTimeNs = SystemClock.elapsedRealtimeNanos()
        var prevRx = totalRxBytes.get()
        var prevTx = totalTxBytes.get()

        var prevSliceRx = 0L
        var prevSliceTx = 0L
        var prevSliceDtNs = STATS_TICK_MS * 1_000_000L

        while (running.get()) {
            try {
                Thread.sleep(STATS_TICK_MS)
            } catch (_: InterruptedException) {
                if (!running.get()) break
            }
            if (!running.get()) break

            val nowNs = SystemClock.elapsedRealtimeNanos()
            val dtNs = (nowNs - prevTimeNs).coerceAtLeast(1_000_000L)
            val curRx = totalRxBytes.get()
            val curTx = totalTxBytes.get()

            val sliceRx = (curRx - prevRx).coerceAtLeast(0L)
            val sliceTx = (curTx - prevTx).coerceAtLeast(0L)

            val dlBps = computeResponsiveRate(sliceRx, prevSliceRx, dtNs, prevSliceDtNs)
            val ulBps = computeResponsiveRate(sliceTx, prevSliceTx, dtNs, prevSliceDtNs)

            try {
                onStatsSample(
                    dlBps,
                    ulBps,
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
            prevSliceRx = sliceRx
            prevSliceTx = sliceTx
            prevSliceDtNs = dtNs
        }
    }

    private fun computeResponsiveRate(
        curSliceBytes: Long,
        prevSliceBytes: Long,
        curDtNs: Long,
        prevDtNs: Long
    ): Long {
        if (curSliceBytes == 0L && prevSliceBytes == 0L) return 0L
        // Instant jump to real rate on the very first active 250ms slice (zero ramp-up delay)
        if (prevSliceBytes == 0L && curSliceBytes > 0L) {
            return ((curSliceBytes.toDouble() * 1_000_000_000.0) / curDtNs.toDouble()).toLong()
        }
        // Smooth 500ms rolling average across both slices while active
        val combinedBytes = curSliceBytes + prevSliceBytes
        val combinedNs = (curDtNs + prevDtNs).coerceAtLeast(1_000_000L)
        return ((combinedBytes.toDouble() * 1_000_000_000.0) / combinedNs.toDouble()).toLong()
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
                val payloadLen = computeTransportPayloadLength(pkt, ihl, totalLen, protocol)
                if (payloadLen > 0) {
                    paceUpload(payloadLen, rule)
                }
                // Count TX bytes ONLY when actually transmitted into the WireGuard UDP socket!
                if (wg.sendIpv4Packet(pkt, totalLen) && payloadLen > 0) {
                    totalTxBytes.addAndGet(payloadLen.toLong())
                }
            }
            return
        }

        // Branch B: Direct ISP NIO Path (zero VPN encryption overhead)
        if (protocol != PROTOCOL_TCP && protocol != PROTOCOL_UDP) return
        if (totalLen < ihl + 8) return
        val key = SessionKey(protocol, srcIpInt, srcPort, dstIpInt, dstPort)

        if (protocol == PROTOCOL_TCP) {
            if (totalLen < ihl + 20) return
            val tcpHeaderLen = ((pkt[ihl + 12].toInt() ushr 4) and 0x0F) * 4
            if (tcpHeaderLen < 20 || totalLen < ihl + tcpHeaderLen) return

            val seq = readUInt32(pkt, ihl + 4)
            val flags = pkt[ihl + 13].toInt() and 0x3F
            val payloadOffset = ihl + tcpHeaderLen
            val payloadLen = totalLen - payloadOffset

            if ((flags and TCP_SYN) != 0 && (flags and TCP_ACK) == 0) {
                commandQueue.add(
                    PendingCommand.OpenTcp(
                        key = key,
                        srcIp = srcIp,
                        dstIp = dstIp,
                        clientSeq = seq,
                        uid = uid,
                        packageName = pkgName
                    )
                )
                selector?.wakeup()
                return
            }

            if (payloadLen > 0) {
                paceUpload(payloadLen, rule)
            }

            val payload = if (payloadLen > 0) {
                pkt.copyOfRange(payloadOffset, payloadOffset + payloadLen)
            } else {
                ByteArray(0)
            }

            // NOTE: totalTxBytes is incremented in flushTcpPendingWrites() when SocketChannel.write()
            // actually transmits the bytes onto the wire (eliminates retransmission & bufferbloat errors!)
            commandQueue.add(
                PendingCommand.TcpUpstreamWrite(
                    key = key,
                    payload = payload,
                    clientSeq = seq,
                    hasFin = (flags and TCP_FIN) != 0,
                    hasRst = (flags and TCP_RST) != 0,
                    hasAck = (flags and TCP_ACK) != 0
                )
            )
            selector?.wakeup()
        } else {
            val payloadOffset = ihl + 8
            val payloadLen = totalLen - payloadOffset
            if (payloadLen <= 0) return

            paceUpload(payloadLen, rule)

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
            selector?.wakeup()
        }
    }

    private fun handleDecryptedWireGuardPacket(pkt: ByteArray, length: Int) {
        val ihl = (pkt[0].toInt() and 0x0F) * 4
        if (ihl < 20 || length < ihl) return
        val protocol = pkt[9].toInt() and 0xFF

        var rule: AppRule? = null
        if ((protocol == PROTOCOL_TCP || protocol == PROTOCOL_UDP) && length >= ihl + 8) {
            val remoteIpInt = readInt32(pkt, 12)
            val remotePort = ((pkt[ihl].toInt() and 0xFF) shl 8) or (pkt[ihl + 1].toInt() and 0xFF)
            val localPort = ((pkt[ihl + 2].toInt() and 0xFF) shl 8) or (pkt[ihl + 3].toInt() and 0xFF)
            val pkg = wgFlowPackageMap[FlowTagKey(protocol, remoteIpInt, remotePort, localPort)]
            if (pkg != null) {
                rule = appRules[pkg]
            }
        }

        if (isRuleBlockedOnCurrentNetwork(rule)) return

        val payloadLen = computeTransportPayloadLength(pkt, ihl, length, protocol)
        if (payloadLen > 0) {
            paceDownloadForWireGuard(payloadLen, rule)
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
     * Per-App Limit Priority (Override Fix) for Upload:
     */
    private fun paceUpload(bytes: Int, rule: AppRule?) {
        if (!shaperActive || bytes <= 0) return
        if (rule?.isExempt == true) return

        val waitNs = if (rule != null && rule.uploadLimitKbps > 0) {
            val appBucket = appUlBuckets.computeIfAbsent(rule.packageName) {
                TokenBucket().apply { updateLimitKbps(rule.uploadLimitKbps) }
            }
            appBucket.computeWaitNanosAndConsume(bytes)
        } else {
            globalUlBucket.computeWaitNanosAndConsume(bytes)
        }

        if (waitNs > 0L) {
            sleepNanos(min(waitNs, 25_000_000L))
        }
    }

    private fun paceDownloadForWireGuard(bytes: Int, rule: AppRule?) {
        if (!shaperActive || bytes <= 0) return
        if (rule?.isExempt == true) return

        val waitNs = if (rule != null && rule.downloadLimitKbps > 0) {
            val appBucket = appDlBuckets.computeIfAbsent(rule.packageName) {
                TokenBucket().apply { updateLimitKbps(rule.downloadLimitKbps) }
            }
            appBucket.computeWaitNanosAndConsume(bytes)
        } else {
            globalDlBucket.computeWaitNanosAndConsume(bytes)
        }

        if (waitNs > 0L) {
            sleepNanos(min(waitNs, 20_000_000L))
        }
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
            drainCommands(sel)

            val nowNs = SystemClock.elapsedRealtimeNanos()
            var nextWakeMs = 250L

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

        closeAllSessions()
        try { sel.close() } catch (_: Exception) {}
    }

    private fun drainCommands(sel: Selector) {
        while (true) {
            val cmd = commandQueue.poll() ?: break
            when (cmd) {
                is PendingCommand.OpenTcp -> processOpenTcp(sel, cmd)
                is PendingCommand.TcpUpstreamWrite -> processTcpUpstreamWrite(cmd)
                is PendingCommand.SendUdp -> processSendUdp(sel, cmd)
                PendingCommand.CloseDirectSessions -> closeAllSessions()
                PendingCommand.ResumePausedSessions -> resumeAllPausedSessions()
            }
        }
    }

    private fun advertisedWindow(session: TcpSession): Int {
        return (MAX_TCP_WINDOW - session.pendingWriteBytes).coerceIn(0, MAX_TCP_WINDOW)
    }

    private fun processOpenTcp(sel: Selector, cmd: PendingCommand.OpenTcp) {
        tcpSessions.remove(cmd.key)?.let { closeTcpSession(it) }

        val channel = try {
            SocketChannel.open().apply {
                configureBlocking(false)
                socket().tcpNoDelay = true
                socket().receiveBufferSize = 256 * 1024
                socket().sendBufferSize = 256 * 1024
            }
        } catch (_: Exception) {
            return
        }

        if (!protectSocket(channel.socket())) {
            try { channel.close() } catch (_: Exception) {}
            return
        }

        val session = TcpSession(
            key = cmd.key,
            srcIp = cmd.srcIp,
            dstIp = cmd.dstIp,
            channel = channel,
            state = TcpState.CONNECTING,
            ourSeq = Random.nextLong(1000L, 0x7FFFFFFFL),
            theirNextSeq = (cmd.clientSeq + 1L) and 0xFFFFFFFFL,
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
                sendTcpControlPacket(
                    srcIp = session.dstIp,
                    dstIp = session.srcIp,
                    srcPort = session.key.dstPort,
                    dstPort = session.key.srcPort,
                    seq = session.ourSeq,
                    ack = session.theirNextSeq,
                    flags = TCP_SYN or TCP_ACK,
                    window = MAX_TCP_WINDOW,
                    includeMss = true
                )
                session.ourSeq = (session.ourSeq + 1L) and 0xFFFFFFFFL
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

    private fun processTcpUpstreamWrite(cmd: PendingCommand.TcpUpstreamWrite) {
        val session = tcpSessions[cmd.key] ?: return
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
            if (cmd.clientSeq == session.theirNextSeq) {
                session.theirNextSeq = (session.theirNextSeq + cmd.payload.size.toLong()) and 0xFFFFFFFFL
                session.pendingWrites.addLast(ByteBuffer.wrap(cmd.payload))
                session.pendingWriteBytes += cmd.payload.size
                flushTcpPendingWrites(session, sendWindowUpdateIfOpened = false)
            }
            sendTcpControlPacket(
                srcIp = session.dstIp,
                dstIp = session.srcIp,
                srcPort = session.key.dstPort,
                dstPort = session.key.srcPort,
                seq = session.ourSeq,
                ack = session.theirNextSeq,
                flags = TCP_ACK,
                window = advertisedWindow(session)
            )
        }

        if (cmd.hasFin && !session.localFinReceived) {
            session.localFinReceived = true
            session.theirNextSeq = (session.theirNextSeq + 1L) and 0xFFFFFFFFL
            sendTcpControlPacket(
                srcIp = session.dstIp,
                dstIp = session.srcIp,
                srcPort = session.key.dstPort,
                dstPort = session.key.srcPort,
                seq = session.ourSeq,
                ack = session.theirNextSeq,
                flags = TCP_ACK,
                window = advertisedWindow(session)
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
                    window = advertisedWindow(session)
                )
                session.ourSeq = (session.ourSeq + 1L) and 0xFFFFFFFFL
            }
            session.state = TcpState.CLOSING
        }
    }

    private fun processSendUdp(sel: Selector, cmd: PendingCommand.SendUdp) {
        val nowMs = SystemClock.elapsedRealtime()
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
                    sendTcpControlPacket(
                        srcIp = session.dstIp,
                        dstIp = session.srcIp,
                        srcPort = session.key.dstPort,
                        dstPort = session.key.srcPort,
                        seq = session.ourSeq,
                        ack = session.theirNextSeq,
                        flags = TCP_SYN or TCP_ACK,
                        window = MAX_TCP_WINDOW,
                        includeMss = true
                    )
                    session.ourSeq = (session.ourSeq + 1L) and 0xFFFFFFFFL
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
     * Flushes queued TCP upload data to the real upstream socket, counts exact wire-transmitted bytes,
     * and sends a TCP Window Update ACK whenever backpressure opens up.
     */
    private fun flushTcpPendingWrites(session: TcpSession, sendWindowUpdateIfOpened: Boolean) {
        val sk = session.selKey
        val prevWin = advertisedWindow(session)
        var drainedBytes = 0
        try {
            while (session.pendingWrites.isNotEmpty()) {
                val buf = session.pendingWrites.first()
                val written = session.channel.write(buf)
                if (written > 0) {
                    drainedBytes += written
                    session.pendingWriteBytes = (session.pendingWriteBytes - written).coerceAtLeast(0)
                    totalTxBytes.addAndGet(written.toLong())
                    session.lastActiveMs = SystemClock.elapsedRealtime()
                }
                if (buf.hasRemaining()) {
                    if (sk != null && sk.isValid) {
                        sk.interestOps(sk.interestOps() or SelectionKey.OP_WRITE)
                    }
                    break
                }
                session.pendingWrites.removeFirst()
            }
            if (session.pendingWrites.isEmpty()) {
                session.pendingWriteBytes = 0
                if (sk != null && sk.isValid) {
                    sk.interestOps(sk.interestOps() and SelectionKey.OP_WRITE.inv())
                }
                if (session.localFinReceived) {
                    session.channel.shutdownOutput()
                }
            }
            if (sendWindowUpdateIfOpened && drainedBytes > 0) {
                val newWin = advertisedWindow(session)
                if (prevWin < 24576 && newWin >= 32768) {
                    sendTcpControlPacket(
                        srcIp = session.dstIp,
                        dstIp = session.srcIp,
                        srcPort = session.key.dstPort,
                        dstPort = session.key.srcPort,
                        seq = session.ourSeq,
                        ack = session.theirNextSeq,
                        flags = TCP_ACK,
                        window = newWin
                    )
                }
            }
        } catch (_: Exception) {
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

        for (burst in 0 until MAX_TCP_READ_BURST) {
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val allowedBytes = computeAllowedDownloadBytes(nowNs, rule)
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
                    sendTcpControlPacket(
                        srcIp = session.dstIp,
                        dstIp = session.srcIp,
                        srcPort = session.key.dstPort,
                        dstPort = session.key.srcPort,
                        seq = session.ourSeq,
                        ack = session.theirNextSeq,
                        flags = TCP_FIN or TCP_ACK,
                        window = advertisedWindow(session)
                    )
                    session.ourSeq = (session.ourSeq + 1L) and 0xFFFFFFFFL
                }
                session.state = TcpState.CLOSING
                key.interestOps(key.interestOps() and SelectionKey.OP_READ.inv())
                return
            }

            if (bytesRead == 0) break

            consumeDownloadTokens(bytesRead, nowNs, rule)
            totalRxBytes.addAndGet(bytesRead.toLong())
            session.lastActiveMs = SystemClock.elapsedRealtime()

            selectorReadBuffer.flip()
            sendTcpDataPacket(
                srcIp = session.dstIp,
                dstIp = session.srcIp,
                srcPort = session.key.dstPort,
                dstPort = session.key.srcPort,
                seq = session.ourSeq,
                ack = session.theirNextSeq,
                window = advertisedWindow(session),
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

        val nowNs = SystemClock.elapsedRealtimeNanos()
        val allowedBytes = computeAllowedDownloadBytes(nowNs, rule)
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
            consumeDownloadTokens(bytesRead, nowNs, rule)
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

    /**
     * Per-App Limit Priority (Override Fix) for Download:
     */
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
        try { session.selKey?.cancel() } catch (_: Exception) {}
        try { session.channel.close() } catch (_: Exception) {}
    }

    private fun closeUdpSession(session: UdpSession) {
        try { session.selKey?.cancel() } catch (_: Exception) {}
        try { session.channel.close() } catch (_: Exception) {}
    }

    private fun resumeAllPausedSessions() {
        for (session in tcpSessions.values) {
            if (session.pausedUntilNs > 0L) {
                session.pausedUntilNs = 0L
                val sk = session.selKey
                if (sk != null && sk.isValid && session.state == TcpState.ESTABLISHED) {
                    sk.interestOps(sk.interestOps() or SelectionKey.OP_READ)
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

    private fun closeAllSessions() {
        for (session in tcpSessions.values) closeTcpSession(session)
        tcpSessions.clear()
        for (session in udpSessions.values) closeUdpSession(session)
        udpSessions.clear()
    }

    private fun sendTcpControlPacket(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        seq: Long,
        ack: Long,
        flags: Int,
        window: Int = MAX_TCP_WINDOW,
        includeMss: Boolean = false
    ) {
        synchronized(tunWriteLock) {
            val tcpHeaderLen = if (includeMss) 24 else 20
            val totalLen = 20 + tcpHeaderLen
            buildIpv4Header(txPacketArray, totalLen, PROTOCOL_TCP, srcIp, dstIp)

            val off = 20
            writeUInt16(txPacketArray, off, srcPort)
            writeUInt16(txPacketArray, off + 2, dstPort)
            writeUInt32(txPacketArray, off + 4, seq)
            writeUInt32(txPacketArray, off + 8, ack)
            txPacketArray[off + 12] = ((tcpHeaderLen / 4) shl 4).toByte()
            txPacketArray[off + 13] = flags.toByte()
            writeUInt16(txPacketArray, off + 14, window.coerceIn(0, MAX_TCP_WINDOW))
            writeUInt16(txPacketArray, off + 16, 0)
            writeUInt16(txPacketArray, off + 18, 0)

            if (includeMss) {
                txPacketArray[off + 20] = 0x02
                txPacketArray[off + 21] = 0x04
                writeUInt16(txPacketArray, off + 22, MAX_TCP_PAYLOAD)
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
        window: Int,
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
            writeUInt16(txPacketArray, off + 14, window.coerceIn(0, MAX_TCP_WINDOW))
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
