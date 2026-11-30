package com.flowguard.app.vpn

import android.os.SystemClock
import android.util.Base64
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

data class WireGuardParams(
    val privateKey: ByteArray,
    val peerPublicKey: ByteArray,
    val presharedKey: ByteArray = ByteArray(32),
    val endpointHost: String,
    val endpointPort: Int,
    val fallbackEndpoints: List<Pair<String, Int>> = emptyList(),
    val localIpv4Bytes: ByteArray,
    val reservedBytes: ByteArray = byteArrayOf(0, 0, 0),
    val mtu: Int = 1280,
    val label: String = "1.1.1.1 WARP"
)

/**
 * High-speed, race-free Layer-3 WireGuard / Cloudflare WARP tunnel engine.
 * Uses a single non-blocking NIO Selector loop so opening, closing, failover switching,
 * and Wi-Fi/Mobile socket rebinding NEVER race across threads.
 */
class WireGuardTunnel(
    private val params: WireGuardParams,
    private val tunLocalIpBytes: ByteArray,
    private val protectDatagram: (DatagramSocket) -> Boolean,
    private val onStateChanged: (connected: Boolean, endpointLabel: String, detail: String) -> Unit,
    private val onDecryptedPacket: (ipv4Packet: ByteArray, length: Int) -> Unit,
    private val onLocalIcmpFeedback: (icmpPacket: ByteArray, length: Int) -> Unit = { _, _ -> }
) {
    companion object {
        private const val MSG_INITIATION = 1
        private const val MSG_RESPONSE = 2
        private const val MSG_COOKIE = 3
        private const val MSG_TRANSPORT = 4

        private const val KEEPALIVE_MS = 20_000L
        private const val REKEY_AFTER_MS = 120_000L
        private const val HANDSHAKE_RETRY_MS = 1_800L
        private const val SELECT_TIMEOUT_MS = 400L
        private const val SOCKET_BUF_SIZE = 2 * 1024 * 1024
    }

    private val random = SecureRandom()
    private val running = AtomicBoolean(false)
    private val rebindRequested = AtomicBoolean(false)
    private val handshakeLock = Any()
    private val txLock = Any()

    @Volatile
    private var selector: Selector? = null
    @Volatile
    private var channel: DatagramChannel? = null
    @Volatile
    private var activeEndpoint: InetSocketAddress? = null
    @Volatile
    private var activeEndpointLabel: String = "${params.endpointHost}:${params.endpointPort}"

    private val localPublicKey = WireGuardCrypto.publicKeyFromPrivate(params.privateKey)
    private val mac1Key = WireGuardCrypto.blake2s(WireGuardCrypto.LABEL_MAC1 + params.peerPublicKey)
    private val cookieKey = WireGuardCrypto.blake2s(WireGuardCrypto.LABEL_COOKIE + params.peerPublicKey)

    private var pendingLocalIndex: Int = 0
    private var pendingEphPriv: ByteArray? = null
    private var pendingChainingKey: ByteArray? = null
    private var pendingHash: ByteArray? = null
    private var lastInitiationMac1: ByteArray? = null
    private var lastCookie: ByteArray? = null
    private var lastCookieTimeMs: Long = 0L

    @Volatile
    private var sendKey: ByteArray? = null
    @Volatile
    private var recvKey: ByteArray? = null
    @Volatile
    private var peerIndex: Int = 0
    @Volatile
    private var activeLocalIndex: Int = 0
    @Volatile
    private var lastHandshakeMs: Long = 0L
    @Volatile
    private var lastOutboundMs: Long = 0L
    @Volatile
    private var lastInboundMs: Long = 0L

    @Volatile
    private var prevRecvKey: ByteArray? = null
    @Volatile
    private var prevLocalIndex: Int = 0

    private val txCounter = AtomicLong(0L)
    private var loopThread: Thread? = null

    private val endpointCandidates: List<Pair<String, Int>> = buildList {
        add(params.endpointHost to params.endpointPort)
        for (pair in params.fallbackEndpoints) {
            if (!contains(pair)) add(pair)
        }
    }
    private var currentCandidateIndex = 0
    private var attemptsOnCurrentCandidate = 0

    val isHandshakeEstablished: Boolean
        get() = sendKey != null && recvKey != null && lastHandshakeMs > 0L

    fun start() {
        if (!running.compareAndSet(false, true)) return

        loopThread = Thread({
            try {
                runEventLoop()
            } catch (t: Throwable) {
                if (running.get()) {
                    onStateChanged(false, activeEndpointLabel, "Tunnel stopped: ${t.message ?: "error"}")
                }
            }
        }, "FlowGuard-WG-Loop").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun requestSocketRebind() {
        if (!running.get()) return
        rebindRequested.set(true)
        selector?.wakeup()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        selector?.wakeup()
        loopThread?.interrupt()
        try { loopThread?.join(500) } catch (_: Throwable) {}
        loopThread = null
        sendKey = null
        recvKey = null
        prevRecvKey = null
    }

    fun sendIpv4Packet(packet: ByteArray, length: Int): Boolean {
        val key = sendKey ?: return false
        val ch = channel ?: return false
        val ep = activeEndpoint ?: return false
        if (!running.get() || length < 20 || !ch.isOpen) return false

        if (length > params.mtu) {
            sendIcmpFragNeeded(packet, length, params.mtu)
            return false
        }

        val ipCopy = packet.copyOf(length)
        rewriteIpv4Address(ipCopy, length, isSource = true, newIp = params.localIpv4Bytes)
        clampTcpSynMss(ipCopy, length, (params.mtu - 40).coerceIn(1160, 1380))

        val paddedLen = (length + 15) and 15.inv()
        val plaintext = if (paddedLen == length) ipCopy else ipCopy.copyOf(paddedLen)

        val counter = txCounter.getAndIncrement()
        val nonce = WireGuardCrypto.wireGuardNonce(counter)
        val encrypted = WireGuardCrypto.aeadEncrypt(key, nonce, plaintext, 0, plaintext.size)

        val wirePacket = ByteArray(16 + encrypted.size)
        wirePacket[0] = MSG_TRANSPORT.toByte()
        wirePacket[1] = params.reservedBytes[0]
        wirePacket[2] = params.reservedBytes[1]
        wirePacket[3] = params.reservedBytes[2]
        WireGuardCrypto.writeLeInt(wirePacket, 4, peerIndex)
        WireGuardCrypto.writeLeLong(wirePacket, 8, counter)
        System.arraycopy(encrypted, 0, wirePacket, 16, encrypted.size)

        return try {
            synchronized(txLock) {
                if (ch.isOpen) {
                    ch.send(ByteBuffer.wrap(wirePacket), ep)
                }
            }
            lastOutboundMs = SystemClock.elapsedRealtime()
            true
        } catch (_: Throwable) {
            requestSocketRebind()
            false
        }
    }

    private fun openChannelOnLoop(sel: Selector): Boolean {
        synchronized(txLock) {
            try { channel?.close() } catch (_: Throwable) {}
            channel = null
        }

        return try {
            val (host, port) = endpointCandidates[currentCandidateIndex % endpointCandidates.size]
            val allAddrs = InetAddress.getAllByName(host)
            val resolved = allAddrs.firstOrNull { it is Inet4Address } ?: allAddrs.first()
            val ep = InetSocketAddress(resolved, port)

            val ch = DatagramChannel.open().apply {
                configureBlocking(false)
                try {
                    socket().receiveBufferSize = SOCKET_BUF_SIZE
                    socket().sendBufferSize = SOCKET_BUF_SIZE
                } catch (_: Throwable) {
                }
            }
            if (!protectDatagram(ch.socket())) {
                ch.close()
                return false
            }

            synchronized(txLock) {
                channel = ch
                activeEndpoint = ep
                activeEndpointLabel = "$host:$port"
            }
            ch.register(sel, SelectionKey.OP_READ)
            true
        } catch (t: Throwable) {
            onStateChanged(false, activeEndpointLabel, "Resolving endpoint: ${t.message ?: "retrying..."}")
            false
        }
    }

    private fun runEventLoop() {
        val sel = Selector.open()
        selector = sel
        val recvBuf = ByteBuffer.allocate(4096)

        try {
            var opened = openChannelOnLoop(sel)
            while (running.get() && !opened) {
                try { Thread.sleep(1_000L) } catch (_: InterruptedException) { break }
                if (endpointCandidates.size > 1) {
                    currentCandidateIndex = (currentCandidateIndex + 1) % endpointCandidates.size
                }
                opened = openChannelOnLoop(sel)
            }
            if (!running.get()) return

            onStateChanged(false, activeEndpointLabel, "Handshaking with ${params.label}...")
            sendHandshakeInitiation()

            while (running.get()) {
                if (rebindRequested.compareAndSet(true, false)) {
                    if (openChannelOnLoop(sel)) {
                        sendHandshakeInitiation()
                    }
                }

                try {
                    sel.select(SELECT_TIMEOUT_MS)
                } catch (_: Throwable) {
                    if (!running.get()) break
                    continue
                }

                if (!running.get()) break

                val iter = sel.selectedKeys().iterator()
                while (iter.hasNext()) {
                    val key = iter.next()
                    iter.remove()
                    if (!key.isValid || !key.isReadable) continue
                    val ch = key.channel() as? DatagramChannel ?: continue

                    // Drain all queued UDP packets in a burst for maximum throughput
                    while (running.get() && ch.isOpen) {
                        recvBuf.clear()
                        val sender = try {
                            ch.receive(recvBuf)
                        } catch (_: Throwable) {
                            break
                        }
                        if (sender == null) break

                        recvBuf.flip()
                        val len = recvBuf.remaining()
                        if (len < 16) continue
                        val data = ByteArray(len)
                        recvBuf.get(data)

                        when (data[0].toInt() and 0xFF) {
                            MSG_RESPONSE -> handleHandshakeResponse(data)
                            MSG_COOKIE -> handleCookieReply(data)
                            MSG_TRANSPORT -> handleTransportData(data)
                        }
                    }
                }

                // Periodic WireGuard maintenance (all inside the single event loop thread!)
                val now = SystemClock.elapsedRealtime()
                if (!isHandshakeEstablished) {
                    if (now - lastOutboundMs >= HANDSHAKE_RETRY_MS) {
                        attemptsOnCurrentCandidate++
                        if (attemptsOnCurrentCandidate >= 2 && endpointCandidates.size > 1) {
                            currentCandidateIndex = (currentCandidateIndex + 1) % endpointCandidates.size
                            attemptsOnCurrentCandidate = 0
                            if (openChannelOnLoop(sel)) {
                                onStateChanged(false, activeEndpointLabel, "Trying $activeEndpointLabel...")
                            }
                        }
                        sendHandshakeInitiation()
                    }
                } else {
                    val needRekey = (now - lastHandshakeMs >= REKEY_AFTER_MS) ||
                        (lastInboundMs > 0L && now - lastInboundMs >= 40_000L && now - lastOutboundMs < 25_000L)
                    if (needRekey) {
                        sendHandshakeInitiation()
                    } else if (now - lastOutboundMs >= KEEPALIVE_MS) {
                        sendKeepalive()
                    }
                }
            }
        } finally {
            synchronized(txLock) {
                try { channel?.close() } catch (_: Throwable) {}
                channel = null
            }
            try { sel.close() } catch (_: Throwable) {}
            selector = null
        }
    }

    private fun sendHandshakeInitiation() {
        val ch = channel ?: return
        val ep = activeEndpoint ?: return
        if (!ch.isOpen) return
        synchronized(handshakeLock) {
            val ephPriv = WireGuardCrypto.generatePrivateKey()
            val ephPub = WireGuardCrypto.publicKeyFromPrivate(ephPriv)
            val senderIdx = random.nextInt()

            var ck = WireGuardCrypto.INITIAL_CHAINING_KEY
            var h = WireGuardCrypto.blake2s(WireGuardCrypto.INITIAL_HASH + params.peerPublicKey)

            ck = WireGuardCrypto.kdf1(ck, ephPub)
            h = WireGuardCrypto.blake2s(h + ephPub)

            val dhEs = WireGuardCrypto.x25519(ephPriv, params.peerPublicKey)
            val (ck1, key1) = WireGuardCrypto.kdf2(ck, dhEs)
            ck = ck1

            val zeroNonce = ByteArray(12)
            val encStatic = WireGuardCrypto.aeadEncrypt(key1, zeroNonce, localPublicKey, aad = h)
            h = WireGuardCrypto.blake2s(h + encStatic)

            val dhSs = WireGuardCrypto.x25519(params.privateKey, params.peerPublicKey)
            val (ck2, key2) = WireGuardCrypto.kdf2(ck, dhSs)
            ck = ck2

            val tai64n = WireGuardCrypto.tai64nNow()
            val encTimestamp = WireGuardCrypto.aeadEncrypt(key2, zeroNonce, tai64n, aad = h)
            h = WireGuardCrypto.blake2s(h + encTimestamp)

            val packet = ByteArray(148)
            packet[0] = MSG_INITIATION.toByte()
            packet[1] = params.reservedBytes[0]
            packet[2] = params.reservedBytes[1]
            packet[3] = params.reservedBytes[2]
            WireGuardCrypto.writeLeInt(packet, 4, senderIdx)
            System.arraycopy(ephPub, 0, packet, 8, 32)
            System.arraycopy(encStatic, 0, packet, 40, 48)
            System.arraycopy(encTimestamp, 0, packet, 88, 28)

            val mac1 = WireGuardCrypto.blake2s(packet.copyOfRange(0, 116), key = mac1Key, outLen = 16)
            System.arraycopy(mac1, 0, packet, 116, 16)

            val cookie = lastCookie
            if (cookie != null && SystemClock.elapsedRealtime() - lastCookieTimeMs < 120_000L) {
                val mac2 = WireGuardCrypto.blake2s(packet.copyOfRange(0, 132), key = cookie, outLen = 16)
                System.arraycopy(mac2, 0, packet, 132, 16)
            }

            pendingLocalIndex = senderIdx
            pendingEphPriv = ephPriv
            pendingChainingKey = ck
            pendingHash = h
            lastInitiationMac1 = mac1

            try {
                synchronized(txLock) {
                    if (ch.isOpen) ch.send(ByteBuffer.wrap(packet), ep)
                }
                lastOutboundMs = SystemClock.elapsedRealtime()
            } catch (_: Throwable) {
            }
        }
    }

    private fun handleHandshakeResponse(data: ByteArray) {
        if (data.size < 92) return
        synchronized(handshakeLock) {
            val ephPriv = pendingEphPriv ?: return
            var ck = pendingChainingKey ?: return
            var h = pendingHash ?: return

            val respSenderIdx = WireGuardCrypto.readLeInt(data, 4)
            val respReceiverIdx = WireGuardCrypto.readLeInt(data, 8)
            if (respReceiverIdx != pendingLocalIndex) return

            val peerEphPub = data.copyOfRange(12, 44)
            val encNothing = data.copyOfRange(44, 60)

            ck = WireGuardCrypto.kdf1(ck, peerEphPub)
            h = WireGuardCrypto.blake2s(h + peerEphPub)

            val dhEe = WireGuardCrypto.x25519(ephPriv, peerEphPub)
            ck = WireGuardCrypto.kdf1(ck, dhEe)

            val dhSe = WireGuardCrypto.x25519(params.privateKey, peerEphPub)
            ck = WireGuardCrypto.kdf1(ck, dhSe)

            val (ckFinal, tau, key) = WireGuardCrypto.kdf3(ck, params.presharedKey)
            ck = ckFinal
            h = WireGuardCrypto.blake2s(h + tau)

            val zeroNonce = ByteArray(12)
            val decrypted = WireGuardCrypto.aeadDecrypt(key, zeroNonce, encNothing, aad = h) ?: return
            if (decrypted.isNotEmpty()) return

            val (txKey, rxKey) = WireGuardCrypto.kdf2(ck, ByteArray(0))

            prevRecvKey = recvKey
            prevLocalIndex = activeLocalIndex
            sendKey = txKey
            recvKey = rxKey
            peerIndex = respSenderIdx
            activeLocalIndex = respReceiverIdx
            txCounter.set(0L)
            val now = SystemClock.elapsedRealtime()
            lastHandshakeMs = now
            lastInboundMs = now
            attemptsOnCurrentCandidate = 0

            sendKeepalive()
            onStateChanged(true, activeEndpointLabel, "Encrypted via ${params.label}")
        }
    }

    private fun handleCookieReply(data: ByteArray) {
        if (data.size < 64) return
        val mac1 = lastInitiationMac1 ?: return
        val nonce24 = data.copyOfRange(8, 32)
        val encCookie = data.copyOfRange(32, 64)
        val cookie = WireGuardCrypto.xChaCha20Poly1305Decrypt(cookieKey, nonce24, encCookie, mac1) ?: return
        if (cookie.size == 16) {
            lastCookie = cookie
            lastCookieTimeMs = SystemClock.elapsedRealtime()
            sendHandshakeInitiation()
        }
    }

    private fun handleTransportData(data: ByteArray) {
        if (data.size < 32) return
        val receiverIdx = WireGuardCrypto.readLeInt(data, 4)
        val key = when (receiverIdx) {
            activeLocalIndex -> recvKey
            prevLocalIndex -> prevRecvKey
            else -> null
        } ?: return

        val counter = WireGuardCrypto.readLeLong(data, 8)
        val nonce = WireGuardCrypto.wireGuardNonce(counter)
        val plaintext = WireGuardCrypto.aeadDecrypt(
            key = key,
            nonce12 = nonce,
            ciphertextAndTag = data,
            offset = 16,
            length = data.size - 16
        ) ?: return

        lastInboundMs = SystemClock.elapsedRealtime()
        if (plaintext.size < 20) return

        val version = (plaintext[0].toInt() ushr 4) and 0x0F
        if (version != 4) return

        val totalLen = ((plaintext[2].toInt() and 0xFF) shl 8) or (plaintext[3].toInt() and 0xFF)
        if (totalLen < 20 || totalLen > plaintext.size) return

        rewriteIpv4Address(plaintext, totalLen, isSource = false, newIp = tunLocalIpBytes)
        clampTcpSynMss(plaintext, totalLen, (params.mtu - 40).coerceIn(1160, 1380))
        onDecryptedPacket(plaintext, totalLen)
    }

    private fun sendKeepalive() {
        val key = sendKey ?: return
        val ch = channel ?: return
        val ep = activeEndpoint ?: return
        if (!ch.isOpen) return

        val counter = txCounter.getAndIncrement()
        val nonce = WireGuardCrypto.wireGuardNonce(counter)
        val encrypted = WireGuardCrypto.aeadEncrypt(key, nonce, ByteArray(0), 0, 0)

        val wirePacket = ByteArray(16 + encrypted.size)
        wirePacket[0] = MSG_TRANSPORT.toByte()
        wirePacket[1] = params.reservedBytes[0]
        wirePacket[2] = params.reservedBytes[1]
        wirePacket[3] = params.reservedBytes[2]
        WireGuardCrypto.writeLeInt(wirePacket, 4, peerIndex)
        WireGuardCrypto.writeLeLong(wirePacket, 8, counter)
        System.arraycopy(encrypted, 0, wirePacket, 16, encrypted.size)

        try {
            synchronized(txLock) {
                if (ch.isOpen) ch.send(ByteBuffer.wrap(wirePacket), ep)
            }
            lastOutboundMs = SystemClock.elapsedRealtime()
        } catch (_: Throwable) {
        }
    }

    private fun sendIcmpFragNeeded(origPkt: ByteArray, origLen: Int, nextHopMtu: Int) {
        val ihl = (origPkt[0].toInt() and 0x0F) * 4
        if (ihl < 20 || origLen < ihl) return
        val quoteLen = min(origLen, ihl + 8)
        val icmpLen = 8 + quoteLen
        val totalLen = 20 + icmpLen
        val out = ByteArray(totalLen)

        out[0] = 0x45
        out[1] = 0x00
        out[2] = ((totalLen ushr 8) and 0xFF).toByte()
        out[3] = (totalLen and 0xFF).toByte()
        out[4] = 0
        out[5] = 0
        out[6] = 0x40
        out[7] = 0
        out[8] = 64
        out[9] = 1
        out[12] = 10; out[13] = 0; out[14] = 0; out[15] = 1
        System.arraycopy(origPkt, 12, out, 16, 4)
        val ipCsum = computeChecksum(out, 0, 20)
        out[10] = ((ipCsum ushr 8) and 0xFF).toByte()
        out[11] = (ipCsum and 0xFF).toByte()

        val off = 20
        out[off] = 3
        out[off + 1] = 4
        out[off + 6] = ((nextHopMtu ushr 8) and 0xFF).toByte()
        out[off + 7] = (nextHopMtu and 0xFF).toByte()
        System.arraycopy(origPkt, 0, out, off + 8, quoteLen)
        val icmpCsum = computeChecksum(out, off, icmpLen)
        out[off + 2] = ((icmpCsum ushr 8) and 0xFF).toByte()
        out[off + 3] = (icmpCsum and 0xFF).toByte()

        onLocalIcmpFeedback(out, totalLen)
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

    private fun rewriteIpv4Address(pkt: ByteArray, totalLen: Int, isSource: Boolean, newIp: ByteArray) {
        val ipOff = if (isSource) 12 else 16
        if (pkt[ipOff] == newIp[0] &&
            pkt[ipOff + 1] == newIp[1] &&
            pkt[ipOff + 2] == newIp[2] &&
            pkt[ipOff + 3] == newIp[3]
        ) {
            return
        }

        val oldHi = ((pkt[ipOff].toInt() and 0xFF) shl 8) or (pkt[ipOff + 1].toInt() and 0xFF)
        val oldLo = ((pkt[ipOff + 2].toInt() and 0xFF) shl 8) or (pkt[ipOff + 3].toInt() and 0xFF)
        val newHi = ((newIp[0].toInt() and 0xFF) shl 8) or (newIp[1].toInt() and 0xFF)
        val newLo = ((newIp[2].toInt() and 0xFF) shl 8) or (newIp[3].toInt() and 0xFF)

        System.arraycopy(newIp, 0, pkt, ipOff, 4)

        val oldIpCsum = ((pkt[10].toInt() and 0xFF) shl 8) or (pkt[11].toInt() and 0xFF)
        val newIpCsum = incrementalChecksumUpdate(oldIpCsum, oldHi, oldLo, newHi, newLo)
        pkt[10] = ((newIpCsum ushr 8) and 0xFF).toByte()
        pkt[11] = (newIpCsum and 0xFF).toByte()

        val ihl = (pkt[0].toInt() and 0x0F) * 4
        val proto = pkt[9].toInt() and 0xFF
        if (proto == 6 && totalLen >= ihl + 20) {
            val csumOff = ihl + 16
            val oldTcpCsum = ((pkt[csumOff].toInt() and 0xFF) shl 8) or (pkt[csumOff + 1].toInt() and 0xFF)
            val newTcpCsum = incrementalChecksumUpdate(oldTcpCsum, oldHi, oldLo, newHi, newLo)
            pkt[csumOff] = ((newTcpCsum ushr 8) and 0xFF).toByte()
            pkt[csumOff + 1] = (newTcpCsum and 0xFF).toByte()
        } else if (proto == 17 && totalLen >= ihl + 8) {
            val csumOff = ihl + 6
            val oldUdpCsum = ((pkt[csumOff].toInt() and 0xFF) shl 8) or (pkt[csumOff + 1].toInt() and 0xFF)
            if (oldUdpCsum != 0) {
                var newUdpCsum = incrementalChecksumUpdate(oldUdpCsum, oldHi, oldLo, newHi, newLo)
                if (newUdpCsum == 0) newUdpCsum = 0xFFFF
                pkt[csumOff] = ((newUdpCsum ushr 8) and 0xFF).toByte()
                pkt[csumOff + 1] = (newUdpCsum and 0xFF).toByte()
            }
        }
    }

    private fun clampTcpSynMss(pkt: ByteArray, totalLen: Int, maxMss: Int) {
        if ((pkt[9].toInt() and 0xFF) != 6) return
        val ihl = (pkt[0].toInt() and 0x0F) * 4
        if (totalLen < ihl + 24) return
        val flags = pkt[ihl + 13].toInt() and 0x3F
        if ((flags and 0x02) == 0) return
        val tcpHeaderLen = ((pkt[ihl + 12].toInt() ushr 4) and 0x0F) * 4
        val optEnd = min(totalLen, ihl + tcpHeaderLen)
        var pos = ihl + 20
        while (pos < optEnd) {
            val kind = pkt[pos].toInt() and 0xFF
            if (kind == 0) break
            if (kind == 1) { pos++; continue }
            if (pos + 1 >= optEnd) break
            val optLen = pkt[pos + 1].toInt() and 0xFF
            if (optLen < 2 || pos + optLen > optEnd) break
            if (kind == 2 && optLen == 4) {
                val curMss = ((pkt[pos + 2].toInt() and 0xFF) shl 8) or (pkt[pos + 3].toInt() and 0xFF)
                if (curMss > maxMss) {
                    pkt[pos + 2] = ((maxMss ushr 8) and 0xFF).toByte()
                    pkt[pos + 3] = (maxMss and 0xFF).toByte()
                    val csumOff = ihl + 16
                    val oldTcpCsum = ((pkt[csumOff].toInt() and 0xFF) shl 8) or (pkt[csumOff + 1].toInt() and 0xFF)
                    val newTcpCsum = incrementalChecksumUpdateWord(oldTcpCsum, curMss, maxMss)
                    pkt[csumOff] = ((newTcpCsum ushr 8) and 0xFF).toByte()
                    pkt[csumOff + 1] = (newTcpCsum and 0xFF).toByte()
                }
                return
            }
            pos += optLen
        }
    }

    private fun incrementalChecksumUpdate(oldCsum: Int, old1: Int, old2: Int, new1: Int, new2: Int): Int {
        var sum = (oldCsum.inv() and 0xFFFF)
        sum += (old1.inv() and 0xFFFF) + new1
        sum += (old2.inv() and 0xFFFF) + new2
        while ((sum ushr 16) != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
        return sum.inv() and 0xFFFF
    }

    private fun incrementalChecksumUpdateWord(oldCsum: Int, oldW: Int, newW: Int): Int {
        var sum = (oldCsum.inv() and 0xFFFF)
        sum += (oldW.inv() and 0xFFFF) + newW
        while ((sum ushr 16) != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
        return sum.inv() and 0xFFFF
    }
}

fun decodeWarpClientIdReserved(clientIdBase64: String): ByteArray {
    if (clientIdBase64.isBlank()) return byteArrayOf(0, 0, 0)
    return try {
        val raw = Base64.decode(clientIdBase64.trim(), Base64.DEFAULT)
        if (raw.size >= 3) byteArrayOf(raw[0], raw[1], raw[2]) else byteArrayOf(0, 0, 0)
    } catch (_: Throwable) {
        byteArrayOf(0, 0, 0)
    }
}
