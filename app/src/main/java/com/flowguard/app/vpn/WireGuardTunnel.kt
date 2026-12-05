package com.flowguard.app.vpn

import android.net.Network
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
 * - Computes WireGuard MAC1/MAC2 strictly with [0, 0, 0] reserved bytes BEFORE stamping Cloudflare
 *   WARP's 3-byte client_id into bytes [1..3], matching BoringTun / sing-box / wireguard-go spec.
 * - Explicitly binds local ephemeral UDP port, calls VpnService.protect(), AND binds to the active
 *   physical Wi-Fi/Mobile Network so packets always bypass the TUN interface cleanly.
 * - Parallel Fast Race Probing & Dead-Endpoint Failover: races multiple Cloudflare WARP endpoints
 *   & ports simultaneously and automatically fails over if the active UDP route stalls mid-session.
 * - Rewrites both outer IPv4 headers and inner ICMP quoted IPv4 headers for reliable Path MTU Discovery.
 */
class WireGuardTunnel(
    private val params: WireGuardParams,
    private val tunLocalIpBytes: ByteArray,
    private val protectDatagram: (DatagramSocket) -> Boolean,
    private val getActiveNetwork: () -> Network? = { null },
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
        private const val REKEY_FAILOVER_TIMEOUT_MS = 4_500L
        private const val DEAD_PEER_SILENCE_MS = 25_000L
        private const val WAVE_RETRY_MS = 1_500L
        private const val SELECT_TIMEOUT_MS = 250L
        private const val SOCKET_BUF_SIZE = 2 * 1024 * 1024
        private const val WAVE_SIZE = 6
        private val ZERO_RESERVED = byteArrayOf(0, 0, 0)
    }

    private class PendingHandshake(
        val senderIdx: Int,
        val endpoint: InetSocketAddress,
        val endpointLabel: String,
        val reservedBytes: ByteArray,
        val ephPriv: ByteArray,
        val ck: ByteArray,
        val h: ByteArray,
        val mac1: ByteArray,
        val sentAtMs: Long
    )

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
    @Volatile
    private var activeReservedBytes: ByteArray = params.reservedBytes.copyOf(3)

    private val localPublicKey = WireGuardCrypto.publicKeyFromPrivate(params.privateKey)
    private val mac1Key = WireGuardCrypto.blake2s(WireGuardCrypto.LABEL_MAC1 + params.peerPublicKey)
    private val cookieKey = WireGuardCrypto.blake2s(WireGuardCrypto.LABEL_COOKIE + params.peerPublicKey)

    private val pendingHandshakes = HashMap<Int, PendingHandshake>()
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
    private var lastWaveSentMs: Long = 0L
    @Volatile
    private var rekeySentAtMs: Long = 0L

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
    private val resolvedCache = HashMap<String, InetAddress>()
    private var waveIndex = 0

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
        clampTcpSynMss(ipCopy, length, (params.mtu - 40).coerceIn(1160, 1240))

        val paddedLen = (length + 15) and 15.inv()
        val plaintext = if (paddedLen == length) ipCopy else ipCopy.copyOf(paddedLen)

        val counter = txCounter.getAndIncrement()
        val nonce = WireGuardCrypto.wireGuardNonce(counter)
        val encrypted = WireGuardCrypto.aeadEncrypt(key, nonce, plaintext, 0, plaintext.size)

        val res = activeReservedBytes
        val wirePacket = ByteArray(16 + encrypted.size)
        wirePacket[0] = MSG_TRANSPORT.toByte()
        wirePacket[1] = res[0]
        wirePacket[2] = res[1]
        wirePacket[3] = res[2]
        WireGuardCrypto.writeLeInt(wirePacket, 4, peerIndex)
        WireGuardCrypto.writeLeLong(wirePacket, 8, counter)
        System.arraycopy(encrypted, 0, wirePacket, 16, encrypted.size)

        return try {
            val sent = synchronized(txLock) {
                if (ch.isOpen) ch.send(ByteBuffer.wrap(wirePacket), ep) else 0
            }
            if (sent > 0) {
                lastOutboundMs = SystemClock.elapsedRealtime()
                true
            } else {
                false
            }
        } catch (_: Throwable) {
            requestSocketRebind()
            false
        }
    }

    private fun openBoundChannel(sel: Selector): Boolean {
        synchronized(txLock) {
            try { channel?.close() } catch (_: Throwable) {}
            channel = null
        }

        return try {
            val ch = DatagramChannel.open().apply {
                configureBlocking(false)
                socket().bind(InetSocketAddress(0))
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
            val underlyingNet = getActiveNetwork()
            if (underlyingNet != null) {
                try {
                    underlyingNet.bindSocket(ch.socket())
                } catch (_: Throwable) {
                }
            }

            synchronized(txLock) {
                channel = ch
            }
            ch.register(sel, SelectionKey.OP_READ)
            true
        } catch (t: Throwable) {
            onStateChanged(false, activeEndpointLabel, "Socket setup error: ${t.message ?: "retrying..."}")
            false
        }
    }

    private fun resolveIpv4(host: String): InetAddress? {
        resolvedCache[host]?.let { return it }
        return try {
            val all = InetAddress.getAllByName(host)
            val chosen = all.firstOrNull { it is Inet4Address } ?: all.firstOrNull()
            if (chosen != null) resolvedCache[host] = chosen
            chosen
        } catch (_: Throwable) {
            null
        }
    }

    private fun hasNonZeroReserved(res: ByteArray): Boolean {
        return res.size >= 3 && (res[0] != 0.toByte() || res[1] != 0.toByte() || res[2] != 0.toByte())
    }

    private fun fireHandshakeWave() {
        val ch = channel ?: return
        if (!ch.isOpen) return

        val total = endpointCandidates.size
        val startIdx = (waveIndex * WAVE_SIZE) % total
        val count = min(WAVE_SIZE, total)
        waveIndex++

        synchronized(handshakeLock) {
            if (pendingHandshakes.size > 48) pendingHandshakes.clear()
        }

        var firstLabel = activeEndpointLabel
        var sentAny = false

        for (i in 0 until count) {
            val (host, port) = endpointCandidates[(startIdx + i) % total]
            val addr = resolveIpv4(host) ?: continue
            val ep = InetSocketAddress(addr, port)
            val label = "$host:$port"
            if (!sentAny) firstLabel = label

            sendSingleHandshakeInitiation(ch, ep, label, params.reservedBytes)
            sentAny = true

            if (i < 2 && hasNonZeroReserved(params.reservedBytes)) {
                sendSingleHandshakeInitiation(ch, ep, label, ZERO_RESERVED)
            }
        }

        lastWaveSentMs = SystemClock.elapsedRealtime()
        if (!isHandshakeEstablished) {
            val msg = if (total > 1) {
                "Fast-racing $count routes ($firstLabel)..."
            } else {
                "Handshaking with $firstLabel..."
            }
            onStateChanged(false, firstLabel, msg)
        }
    }

    private fun runEventLoop() {
        val sel = Selector.open()
        selector = sel
        val recvBuf = ByteBuffer.allocate(4096)

        try {
            var opened = openBoundChannel(sel)
            while (running.get() && !opened) {
                try { Thread.sleep(800L) } catch (_: InterruptedException) { break }
                opened = openBoundChannel(sel)
            }
            if (!running.get()) return

            fireHandshakeWave()

            while (running.get()) {
                if (rebindRequested.compareAndSet(true, false)) {
                    resolvedCache.clear()
                    rekeySentAtMs = 0L
                    if (openBoundChannel(sel)) {
                        val curEp = activeEndpoint
                        if (isHandshakeEstablished && curEp != null) {
                            channel?.let { ch ->
                                sendSingleHandshakeInitiation(ch, curEp, activeEndpointLabel, activeReservedBytes)
                                rekeySentAtMs = SystemClock.elapsedRealtime()
                            }
                        } else {
                            waveIndex = 0
                            fireHandshakeWave()
                        }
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
                            MSG_RESPONSE -> handleHandshakeResponse(data, sender as? InetSocketAddress)
                            MSG_COOKIE -> handleCookieReply(data)
                            MSG_TRANSPORT -> handleTransportData(data)
                        }
                    }
                }

                val now = SystemClock.elapsedRealtime()
                if (!isHandshakeEstablished) {
                    if (now - lastWaveSentMs >= WAVE_RETRY_MS) {
                        fireHandshakeWave()
                    }
                } else {
                    val rekeyTimedOut = rekeySentAtMs > 0L &&
                        lastHandshakeMs < rekeySentAtMs &&
                        (now - rekeySentAtMs >= REKEY_FAILOVER_TIMEOUT_MS)

                    val needRekey = (now - lastHandshakeMs >= REKEY_AFTER_MS) ||
                        (lastInboundMs > 0L && now - lastInboundMs >= DEAD_PEER_SILENCE_MS && now - lastOutboundMs < 20_000L)

                    if (rekeyTimedOut) {
                        // Active route stopped responding — race all fallback endpoints automatically!
                        fireHandshakeWave()
                        rekeySentAtMs = now
                    } else if (needRekey && (rekeySentAtMs == 0L || now - rekeySentAtMs >= REKEY_FAILOVER_TIMEOUT_MS)) {
                        val ep = activeEndpoint
                        val ch = channel
                        if (ep != null && ch != null && ch.isOpen) {
                            sendSingleHandshakeInitiation(ch, ep, activeEndpointLabel, activeReservedBytes)
                            rekeySentAtMs = now
                        } else {
                            fireHandshakeWave()
                            rekeySentAtMs = now
                        }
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

    private fun sendSingleHandshakeInitiation(
        ch: DatagramChannel,
        ep: InetSocketAddress,
        epLabel: String,
        reservedToStamp: ByteArray
    ) {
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
            packet[1] = 0
            packet[2] = 0
            packet[3] = 0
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

            val resCopy = if (reservedToStamp.size >= 3) reservedToStamp.copyOf(3) else ZERO_RESERVED
            packet[1] = resCopy[0]
            packet[2] = resCopy[1]
            packet[3] = resCopy[2]

            val nowMs = SystemClock.elapsedRealtime()
            pendingHandshakes[senderIdx] = PendingHandshake(
                senderIdx = senderIdx,
                endpoint = ep,
                endpointLabel = epLabel,
                reservedBytes = resCopy,
                ephPriv = ephPriv,
                ck = ck,
                h = h,
                mac1 = mac1,
                sentAtMs = nowMs
            )

            try {
                synchronized(txLock) {
                    if (ch.isOpen) ch.send(ByteBuffer.wrap(packet), ep)
                }
                lastOutboundMs = nowMs
            } catch (_: Throwable) {
            }
        }
    }

    private fun handleHandshakeResponse(data: ByteArray, responder: InetSocketAddress?) {
        if (data.size < 92) return
        synchronized(handshakeLock) {
            val respSenderIdx = WireGuardCrypto.readLeInt(data, 4)
            val respReceiverIdx = WireGuardCrypto.readLeInt(data, 8)
            val pending = pendingHandshakes[respReceiverIdx] ?: return

            var ck = pending.ck
            var h = pending.h

            val peerEphPub = data.copyOfRange(12, 44)
            val encNothing = data.copyOfRange(44, 60)

            ck = WireGuardCrypto.kdf1(ck, peerEphPub)
            h = WireGuardCrypto.blake2s(h + peerEphPub)

            val dhEe = WireGuardCrypto.x25519(pending.ephPriv, peerEphPub)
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
            val now = SystemClock.elapsedRealtime()
            val rttMs = (now - pending.sentAtMs).coerceIn(1L, 9_999L)

            prevRecvKey = recvKey
            prevLocalIndex = activeLocalIndex
            sendKey = txKey
            recvKey = rxKey
            peerIndex = respSenderIdx
            activeLocalIndex = respReceiverIdx
            activeEndpoint = responder ?: pending.endpoint
            activeEndpointLabel = pending.endpointLabel
            activeReservedBytes = pending.reservedBytes
            txCounter.set(0L)
            lastHandshakeMs = now
            lastInboundMs = now
            rekeySentAtMs = 0L
            pendingHandshakes.clear()

            sendKeepalive()
            onStateChanged(true, activeEndpointLabel, "${params.label} • ${rttMs} ms")
        }
    }

    private fun handleCookieReply(data: ByteArray) {
        if (data.size < 64) return
        synchronized(handshakeLock) {
            val receiverIdx = WireGuardCrypto.readLeInt(data, 4)
            val pending = pendingHandshakes[receiverIdx] ?: return
            val nonce24 = data.copyOfRange(8, 32)
            val encCookie = data.copyOfRange(32, 64)
            val cookie = WireGuardCrypto.xChaCha20Poly1305Decrypt(cookieKey, nonce24, encCookie, pending.mac1)
                ?: return
            if (cookie.size == 16) {
                lastCookie = cookie
                lastCookieTimeMs = SystemClock.elapsedRealtime()
                val ch = channel ?: return
                if (ch.isOpen) {
                    sendSingleHandshakeInitiation(ch, pending.endpoint, pending.endpointLabel, pending.reservedBytes)
                }
            }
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
        rewriteIcmpEmbeddedSrcIpIfNeeded(plaintext, totalLen, tunLocalIpBytes)
        clampTcpSynMss(plaintext, totalLen, (params.mtu - 40).coerceIn(1160, 1240))
        onDecryptedPacket(plaintext, totalLen)
    }

    /**
     * For ICMPv4 errors (Dest Unreachable / Fragmentation Needed / Time Exceeded),
     * rewrite the embedded quoted IPv4 source address back to TUN local IP so Android PMTUD works.
     */
    private fun rewriteIcmpEmbeddedSrcIpIfNeeded(pkt: ByteArray, totalLen: Int, newSrcIp: ByteArray) {
        if ((pkt[9].toInt() and 0xFF) != 1) return
        val ihl = (pkt[0].toInt() and 0x0F) * 4
        if (ihl < 20 || totalLen < ihl + 8 + 20) return

        val icmpType = pkt[ihl].toInt() and 0xFF
        if (icmpType != 3 && icmpType != 11 && icmpType != 12) return

        val embOff = ihl + 8
        if (((pkt[embOff].toInt() ushr 4) and 0x0F) != 4) return

        val srcOff = embOff + 12
        val oldHi = ((pkt[srcOff].toInt() and 0xFF) shl 8) or (pkt[srcOff + 1].toInt() and 0xFF)
        val oldLo = ((pkt[srcOff + 2].toInt() and 0xFF) shl 8) or (pkt[srcOff + 3].toInt() and 0xFF)
        val newHi = ((newSrcIp[0].toInt() and 0xFF) shl 8) or (newSrcIp[1].toInt() and 0xFF)
        val newLo = ((newSrcIp[2].toInt() and 0xFF) shl 8) or (newSrcIp[3].toInt() and 0xFF)

        System.arraycopy(newSrcIp, 0, pkt, srcOff, 4)

        val embCsumOff = embOff + 10
        val oldEmbCsum = ((pkt[embCsumOff].toInt() and 0xFF) shl 8) or (pkt[embCsumOff + 1].toInt() and 0xFF)
        val newEmbCsum = incrementalChecksumUpdate(oldEmbCsum, oldHi, oldLo, newHi, newLo)
        pkt[embCsumOff] = ((newEmbCsum ushr 8) and 0xFF).toByte()
        pkt[embCsumOff + 1] = (newEmbCsum and 0xFF).toByte()

        // Recompute outer ICMP checksum
        pkt[ihl + 2] = 0
        pkt[ihl + 3] = 0
        val icmpCsum = computeChecksum(pkt, ihl, totalLen - ihl)
        pkt[ihl + 2] = ((icmpCsum ushr 8) and 0xFF).toByte()
        pkt[ihl + 3] = (icmpCsum and 0xFF).toByte()
    }

    private fun sendKeepalive() {
        val key = sendKey ?: return
        val ch = channel ?: return
        val ep = activeEndpoint ?: return
        if (!ch.isOpen) return

        val counter = txCounter.getAndIncrement()
        val nonce = WireGuardCrypto.wireGuardNonce(counter)
        val encrypted = WireGuardCrypto.aeadEncrypt(key, nonce, ByteArray(0), 0, 0)

        val res = activeReservedBytes
        val wirePacket = ByteArray(16 + encrypted.size)
        wirePacket[0] = MSG_TRANSPORT.toByte()
        wirePacket[1] = res[0]
        wirePacket[2] = res[1]
        wirePacket[3] = res[2]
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
