package com.flowguard.app.vpn

import android.os.SystemClock
import android.util.Base64
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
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
    val fallbackPorts: List<Int> = emptyList(),
    val localIpv4Bytes: ByteArray,
    val reservedBytes: ByteArray = byteArrayOf(0, 0, 0),
    val mtu: Int = 1280,
    val label: String = "1.1.1.1 WARP"
)

/**
 * High-speed Layer-3 WireGuard / Cloudflare WARP tunnel engine.
 * - Encrypts raw IPv4 packets using Noise_IKpsk2 + ChaCha20-Poly1305 (BoringSSL hardware-accelerated on API 28+).
 * - Performs zero-restart 1-to-1 IPv4 NAT between FlowGuard TUN IP (10.0.0.2) and WireGuard assigned IP (e.g. 172.16.0.2).
 * - Clamps outgoing TCP SYN MSS to (mtu - 40) to eliminate fragmentation and maximize speed.
 * - Supports Cloudflare WARP 3-byte client_id routing header & automatic port fallback (2408 -> 4500 -> 500 -> 1701).
 */
class WireGuardTunnel(
    private val params: WireGuardParams,
    private val tunLocalIpBytes: ByteArray,
    private val protectDatagram: (DatagramSocket) -> Boolean,
    private val onStateChanged: (connected: Boolean, endpointLabel: String, detail: String) -> Unit,
    private val onDecryptedPacket: (ipv4Packet: ByteArray, length: Int) -> Unit
) {
    companion object {
        private const val MSG_INITIATION = 1
        private const val MSG_RESPONSE = 2
        private const val MSG_COOKIE = 3
        private const val MSG_TRANSPORT = 4

        private const val KEEPALIVE_MS = 22_000L
        private const val REKEY_AFTER_MS = 120_000L
        private const val HANDSHAKE_RETRY_MS = 3_000L
        private const val SOCKET_BUF_SIZE = 2 * 1024 * 1024
    }

    private val random = SecureRandom()
    private val running = AtomicBoolean(false)
    private val handshakeLock = Any()

    @Volatile
    private var channel: DatagramChannel? = null

    @Volatile
    private var activeEndpoint: InetSocketAddress? = null
    @Volatile
    private var activeEndpointLabel: String = "${params.endpointHost}:${params.endpointPort}"

    private val localPublicKey = WireGuardCrypto.publicKeyFromPrivate(params.privateKey)
    private val mac1Key = WireGuardCrypto.blake2s(WireGuardCrypto.LABEL_MAC1 + params.peerPublicKey)
    private val cookieKey = WireGuardCrypto.blake2s(WireGuardCrypto.LABEL_COOKIE + params.peerPublicKey)

    // Handshake ephemeral state
    private var pendingLocalIndex: Int = 0
    private var pendingEphPriv: ByteArray? = null
    private var pendingChainingKey: ByteArray? = null
    private var pendingHash: ByteArray? = null
    private var lastInitiationMac1: ByteArray? = null
    private var lastCookie: ByteArray? = null
    private var lastCookieTimeMs: Long = 0L

    // Active transport keys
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

    // Previous session keys kept briefly during rekey rotation
    @Volatile
    private var prevRecvKey: ByteArray? = null
    @Volatile
    private var prevLocalIndex: Int = 0

    private val txCounter = AtomicLong(0L)
    private var rxThread: Thread? = null
    private var timerThread: Thread? = null
    private val txLock = Any()

    private val portCandidates: List<Int> = buildList {
        add(params.endpointPort)
        for (p in params.fallbackPorts) {
            if (!contains(p)) add(p)
        }
    }
    private var currentPortIndex = 0
    private var handshakeAttemptsOnPort = 0

    val isHandshakeEstablished: Boolean
        get() = sendKey != null && recvKey != null && lastHandshakeMs > 0L

    fun start() {
        if (!running.compareAndSet(false, true)) return

        rxThread = Thread({ runReceiverLoop() }, "FlowGuard-WG-RX").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        timerThread = Thread({ runMaintenanceLoop() }, "FlowGuard-WG-Timer").apply {
            priority = Thread.NORM_PRIORITY
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            channel?.close()
        } catch (_: Exception) {
        }
        channel = null
        sendKey = null
        recvKey = null
        rxThread?.interrupt()
        timerThread?.interrupt()
        try { rxThread?.join(400) } catch (_: Exception) {}
        try { timerThread?.join(400) } catch (_: Exception) {}
        rxThread = null
        timerThread = null
    }

    fun sendIpv4Packet(packet: ByteArray, length: Int): Boolean {
        val key = sendKey ?: return false
        val ch = channel ?: return false
        val ep = activeEndpoint ?: return false
        if (!running.get() || length < 20) return false

        // Copy packet so we can safely NAT src IP & clamp TCP MSS without mutating caller buffer
        val ipCopy = packet.copyOf(length)
        rewriteIpv4Address(ipCopy, length, isSource = true, newIp = params.localIpv4Bytes)
        clampTcpSynMss(ipCopy, length, (params.mtu - 40).coerceIn(1160, 1380))

        // Pad plaintext to multiple of 16 bytes per WireGuard spec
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
                ch.send(ByteBuffer.wrap(wirePacket), ep)
            }
            lastOutboundMs = SystemClock.elapsedRealtime()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun openChannelForCurrentPort(): Boolean {
        try {
            channel?.close()
        } catch (_: Exception) {
        }
        return try {
            val hostAddr = InetAddress.getByName(params.endpointHost)
            val port = portCandidates[currentPortIndex % portCandidates.size]
            val ep = InetSocketAddress(hostAddr, port)
            val ch = DatagramChannel.open().apply {
                configureBlocking(true)
                socket().receiveBufferSize = SOCKET_BUF_SIZE
                socket().sendBufferSize = SOCKET_BUF_SIZE
                socket().soTimeout = 2_000
            }
            if (!protectDatagram(ch.socket())) {
                ch.close()
                return false
            }
            channel = ch
            activeEndpoint = ep
            activeEndpointLabel = "${params.endpointHost}:$port"
            true
        } catch (e: Exception) {
            onStateChanged(false, activeEndpointLabel, "Endpoint resolve error: ${e.message ?: "offline"}")
            false
        }
    }

    private fun runReceiverLoop() {
        if (!openChannelForCurrentPort()) {
            return
        }
        onStateChanged(false, activeEndpointLabel, "Handshaking with ${params.label}...")
        sendHandshakeInitiation()

        val recvBuf = ByteBuffer.allocate(4096)
        while (running.get()) {
            val ch = channel ?: break
            recvBuf.clear()
            val sender = try {
                ch.receive(recvBuf)
            } catch (_: Exception) {
                if (!running.get()) break
                continue
            }
            if (sender == null) continue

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

    private fun runMaintenanceLoop() {
        while (running.get()) {
            try {
                Thread.sleep(1_000L)
            } catch (_: InterruptedException) {
                if (!running.get()) break
            }
            if (!running.get()) break

            val now = SystemClock.elapsedRealtime()
            val established = isHandshakeEstablished

            if (!established) {
                if (now - lastOutboundMs >= HANDSHAKE_RETRY_MS) {
                    handshakeAttemptsOnPort++
                    if (handshakeAttemptsOnPort >= 2 && portCandidates.size > 1) {
                        currentPortIndex = (currentPortIndex + 1) % portCandidates.size
                        handshakeAttemptsOnPort = 0
                        openChannelForCurrentPort()
                        onStateChanged(false, activeEndpointLabel, "Switching port -> $activeEndpointLabel")
                    }
                    sendHandshakeInitiation()
                }
            } else {
                // Rekey every 120s or if peer went silent for 45s
                val needRekey = (now - lastHandshakeMs >= REKEY_AFTER_MS) ||
                    (lastInboundMs > 0L && now - lastInboundMs >= 45_000L && now - lastOutboundMs < 25_000L)
                if (needRekey) {
                    sendHandshakeInitiation()
                } else if (now - lastOutboundMs >= KEEPALIVE_MS) {
                    sendKeepalive()
                }
            }
        }
    }

    private fun sendHandshakeInitiation() {
        val ch = channel ?: return
        val ep = activeEndpoint ?: return
        synchronized(handshakeLock) {
            val ephPriv = WireGuardCrypto.generatePrivateKey()
            val ephPub = WireGuardCrypto.publicKeyFromPrivate(ephPriv)
            val senderIdx = random.nextInt()

            var ck = WireGuardCrypto.INITIAL_CHAINING_KEY
            var h = WireGuardCrypto.blake2s(WireGuardCrypto.INITIAL_HASH + params.peerPublicKey)

            // e
            ck = WireGuardCrypto.kdf1(ck, ephPub)
            h = WireGuardCrypto.blake2s(h + ephPub)

            // es = DH(ephPriv, peerPub)
            val dhEs = WireGuardCrypto.x25519(ephPriv, params.peerPublicKey)
            val (ck1, key1) = WireGuardCrypto.kdf2(ck, dhEs)
            ck = ck1

            val zeroNonce = ByteArray(12)
            val encStatic = WireGuardCrypto.aeadEncrypt(key1, zeroNonce, localPublicKey, aad = h)
            h = WireGuardCrypto.blake2s(h + encStatic)

            // ss = DH(localPriv, peerPub)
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
                    ch.send(ByteBuffer.wrap(packet), ep)
                }
                lastOutboundMs = SystemClock.elapsedRealtime()
            } catch (_: Exception) {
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

            // Rotate keys gracefully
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
            handshakeAttemptsOnPort = 0

            // Immediately send an empty keepalive packet per WireGuard spec to confirm handshake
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
        if (plaintext.size < 20) return // keepalive packet

        val version = (plaintext[0].toInt() ushr 4) and 0x0F
        if (version != 4) return

        val totalLen = ((plaintext[2].toInt() and 0xFF) shl 8) or (plaintext[3].toInt() and 0xFF)
        if (totalLen < 20 || totalLen > plaintext.size) return

        // Rewrite destination IP back to Android TUN IP (10.0.0.2)
        rewriteIpv4Address(plaintext, totalLen, isSource = false, newIp = tunLocalIpBytes)
        onDecryptedPacket(plaintext, totalLen)
    }

    private fun sendKeepalive() {
        val key = sendKey ?: return
        val ch = channel ?: return
        val ep = activeEndpoint ?: return

        val counter = txCounter.getAndIncrement()
        val nonce = WireGuardCrypto.wireGuardNonce(counter)
        val encrypted = WireGuardCrypto.aeadEncrypt(key, nonce, ByteArray(0))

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
                ch.send(ByteBuffer.wrap(wirePacket), ep)
            }
            lastOutboundMs = SystemClock.elapsedRealtime()
        } catch (_: Exception) {
        }
    }

    /**
     * Fast RFC 1624 incremental IPv4 & TCP/UDP checksum update when NAT-rewriting src or dst IP.
     */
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

    /**
     * Clamps TCP SYN MSS option so encrypted inner packets never exceed WireGuard MTU (1280).
     */
    private fun clampTcpSynMss(pkt: ByteArray, totalLen: Int, maxMss: Int) {
        if ((pkt[9].toInt() and 0xFF) != 6) return
        val ihl = (pkt[0].toInt() and 0x0F) * 4
        if (totalLen < ihl + 24) return
        val flags = pkt[ihl + 13].toInt() and 0x3F
        if ((flags and 0x02) == 0) return // Not SYN
        val tcpHeaderLen = ((pkt[ihl + 12].toInt() ushr 4) and 0x0F) * 4
        val optEnd = min(totalLen, ihl + tcpHeaderLen)
        var pos = ihl + 20
        while (pos < optEnd) {
            val kind = pkt[pos].toInt() and 0xFF
            if (kind == 0) break
            if (kind == 1) {
                pos++
                continue
            }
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
        while ((sum ushr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return sum.inv() and 0xFFFF
    }

    private fun incrementalChecksumUpdateWord(oldCsum: Int, oldW: Int, newW: Int): Int {
        var sum = (oldCsum.inv() and 0xFFFF)
        sum += (oldW.inv() and 0xFFFF) + newW
        while ((sum ushr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return sum.inv() and 0xFFFF
    }
}

fun decodeWarpClientIdReserved(clientIdBase64: String): ByteArray {
    if (clientIdBase64.isBlank()) return byteArrayOf(0, 0, 0)
    return try {
        val raw = Base64.decode(clientIdBase64.trim(), Base64.DEFAULT)
        if (raw.size >= 3) byteArrayOf(raw[0], raw[1], raw[2]) else byteArrayOf(0, 0, 0)
    } catch (_: Exception) {
        byteArrayOf(0, 0, 0)
    }
}
