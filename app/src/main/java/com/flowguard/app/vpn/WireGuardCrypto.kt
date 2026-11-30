package com.flowguard.app.vpn

import android.os.Build
import android.util.Base64
import java.math.BigInteger
import java.security.SecureRandom
import java.util.Arrays
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * RFC-compliant WireGuard cryptographic primitives:
 * - X25519 (RFC 7748)
 * - BLAKE2s & HMAC-BLAKE2s / HKDF (RFC 7693)
 * - ChaCha20-Poly1305 (RFC 8439): hardware-accelerated BoringSSL on API 28+ with
 *   zero-BigInteger 26-bit limb Poly1305 pure-Kotlin fallback.
 * - XChaCha20-Poly1305 (HChaCha20) for WireGuard Type-3 Cookie Reply.
 */
object WireGuardCrypto {

    private val secureRandom = SecureRandom()

    // ---- Primitive tables & curve constants declared FIRST ----
    private val BLAKE2S_IV = intArrayOf(
        0x6A09E667, 0xBB67AE85.toInt(), 0x3C6EF372, 0xA54FF53A.toInt(),
        0x510E527F, 0x9B05688C.toInt(), 0x1F83D9AB, 0x5BE0CD19
    )

    private val BLAKE2S_SIGMA = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
        intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
        intArrayOf(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
        intArrayOf(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
        intArrayOf(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
        intArrayOf(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
        intArrayOf(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
        intArrayOf(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
        intArrayOf(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
        intArrayOf(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0)
    )

    private val CURVE_P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val CURVE_P_MINUS_2 = CURVE_P.subtract(BigInteger.valueOf(2))
    private val A24 = BigInteger.valueOf(121665)
    private val BASEPOINT = ByteArray(32).also { it[0] = 9 }

    // ---- Protocol Labels ----
    val WG_CONSTRUCTION: ByteArray = "Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s".toByteArray(Charsets.US_ASCII)
    val WG_IDENTIFIER: ByteArray = "WireGuard v1 zx2c4 Jason@zx2c4.com".toByteArray(Charsets.US_ASCII)
    val LABEL_MAC1: ByteArray = "mac1----".toByteArray(Charsets.US_ASCII)
    val LABEL_COOKIE: ByteArray = "cookie--".toByteArray(Charsets.US_ASCII)

    val INITIAL_CHAINING_KEY: ByteArray by lazy { blake2s(WG_CONSTRUCTION) }
    val INITIAL_HASH: ByteArray by lazy { blake2s(INITIAL_CHAINING_KEY + WG_IDENTIFIER) }

    private val useNativeAead: Boolean by lazy {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            false
        } else {
            try {
                val c = Cipher.getInstance("ChaCha20-Poly1305")
                val k = SecretKeySpec(ByteArray(32), "ChaCha20")
                val iv = IvParameterSpec(ByteArray(12))
                c.init(Cipher.ENCRYPT_MODE, k, iv)
                c.updateAAD(byteArrayOf(1, 2, 3))
                val enc = c.doFinal()
                if (enc.size != 16) return@lazy false
                c.init(Cipher.DECRYPT_MODE, k, iv)
                c.updateAAD(byteArrayOf(1, 2, 3))
                val dec = c.doFinal(enc)
                dec.isEmpty()
            } catch (_: Throwable) {
                false
            }
        }
    }

    private val nativeCipherThreadLocal = ThreadLocal<Cipher?>()

    private fun getNativeCipher(): Cipher? {
        var c = nativeCipherThreadLocal.get()
        if (c == null) {
            c = try {
                Cipher.getInstance("ChaCha20-Poly1305")
            } catch (_: Throwable) {
                null
            }
            if (c != null) nativeCipherThreadLocal.set(c)
        }
        return c
    }

    fun generatePrivateKey(): ByteArray {
        val priv = ByteArray(32)
        secureRandom.nextBytes(priv)
        priv[0] = (priv[0].toInt() and 248).toByte()
        priv[31] = ((priv[31].toInt() and 127) or 64).toByte()
        return priv
    }

    fun publicKeyFromPrivate(privateKey: ByteArray): ByteArray {
        return x25519(privateKey, BASEPOINT)
    }

    fun x25519(scalarBytes: ByteArray, uBytes: ByteArray): ByteArray {
        val kClamped = scalarBytes.copyOf(32)
        kClamped[0] = (kClamped[0].toInt() and 248).toByte()
        kClamped[31] = ((kClamped[31].toInt() and 127) or 64).toByte()
        val k = leBytesToBigInt(kClamped)

        val uCopy = uBytes.copyOf(32)
        uCopy[31] = (uCopy[31].toInt() and 127).toByte()
        val u = leBytesToBigInt(uCopy).mod(CURVE_P)

        val x1 = u
        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = u
        var z3 = BigInteger.ONE
        var swap = 0

        for (t in 254 downTo 0) {
            val kt = if (k.testBit(t)) 1 else 0
            swap = swap xor kt
            if (swap != 0) {
                val tx = x2; x2 = x3; x3 = tx
                val tz = z2; z2 = z3; z3 = tz
            }
            swap = kt

            val a = x2.add(z2).mod(CURVE_P)
            val aa = a.multiply(a).mod(CURVE_P)
            val b = x2.subtract(z2).mod(CURVE_P)
            val bb = b.multiply(b).mod(CURVE_P)
            val e = aa.subtract(bb).mod(CURVE_P)
            val c = x3.add(z3).mod(CURVE_P)
            val d = x3.subtract(z3).mod(CURVE_P)
            val da = d.multiply(a).mod(CURVE_P)
            val cb = c.multiply(b).mod(CURVE_P)
            val daPlusCb = da.add(cb).mod(CURVE_P)
            val daMinusCb = da.subtract(cb).mod(CURVE_P)
            x3 = daPlusCb.multiply(daPlusCb).mod(CURVE_P)
            z3 = x1.multiply(daMinusCb.multiply(daMinusCb).mod(CURVE_P)).mod(CURVE_P)
            x2 = aa.multiply(bb).mod(CURVE_P)
            z2 = e.multiply(aa.add(A24.multiply(e)).mod(CURVE_P)).mod(CURVE_P)
        }
        if (swap != 0) {
            x2 = x3
            z2 = z3
        }
        val result = x2.multiply(z2.modPow(CURVE_P_MINUS_2, CURVE_P)).mod(CURVE_P)
        return bigIntToLe32(result)
    }

    fun decodeKeyBase64(b64: String): ByteArray? {
        return try {
            val decoded = Base64.decode(b64.trim(), Base64.DEFAULT)
            if (decoded.size == 32) decoded else null
        } catch (_: Throwable) {
            null
        }
    }

    fun encodeKeyBase64(raw: ByteArray): String = Base64.encodeToString(raw, Base64.NO_WRAP)

    // ---------------- BLAKE2s (RFC 7693) ----------------
    fun blake2s(data: ByteArray, key: ByteArray = ByteArray(0), outLen: Int = 32): ByteArray {
        val h = BLAKE2S_IV.copyOf()
        h[0] = h[0] xor (0x01010000 or (key.size shl 8) or outLen)

        val totalLen = (if (key.isNotEmpty()) 64 else 0) + data.size
        val input = ByteArray(totalLen)
        var pos = 0
        if (key.isNotEmpty()) {
            System.arraycopy(key, 0, input, 0, key.size)
            pos = 64
        }
        System.arraycopy(data, 0, input, pos, data.size)

        val block = ByteArray(64)
        val m = IntArray(16)
        val v = IntArray(16)

        if (totalLen == 0) {
            blake2sCompress(h, block, 0L, true, m, v)
        } else {
            var offset = 0
            while (offset < totalLen) {
                val chunk = minOf(64, totalLen - offset)
                val isLast = offset + 64 >= totalLen
                Arrays.fill(block, 0.toByte())
                System.arraycopy(input, offset, block, 0, chunk)
                blake2sCompress(h, block, (offset + chunk).toLong(), isLast, m, v)
                offset += 64
            }
        }

        val out = ByteArray(32)
        for (i in 0 until 8) {
            writeLeInt(out, i * 4, h[i])
        }
        return if (outLen == 32) out else out.copyOf(outLen)
    }

    private fun blake2sCompress(
        h: IntArray,
        block: ByteArray,
        t: Long,
        isLast: Boolean,
        m: IntArray,
        v: IntArray
    ) {
        for (i in 0 until 16) m[i] = readLeInt(block, i * 4)
        for (i in 0 until 8) {
            v[i] = h[i]
            v[i + 8] = BLAKE2S_IV[i]
        }
        v[12] = v[12] xor t.toInt()
        v[13] = v[13] xor (t ushr 32).toInt()
        if (isLast) v[14] = v[14] xor -1

        for (r in 0 until 10) {
            val s = BLAKE2S_SIGMA[r]
            blakeG(v, 0, 4, 8, 12, m[s[0]], m[s[1]])
            blakeG(v, 1, 5, 9, 13, m[s[2]], m[s[3]])
            blakeG(v, 2, 6, 10, 14, m[s[4]], m[s[5]])
            blakeG(v, 3, 7, 11, 15, m[s[6]], m[s[7]])
            blakeG(v, 0, 5, 10, 15, m[s[8]], m[s[9]])
            blakeG(v, 1, 6, 11, 12, m[s[10]], m[s[11]])
            blakeG(v, 2, 7, 8, 13, m[s[12]], m[s[13]])
            blakeG(v, 3, 4, 9, 14, m[s[14]], m[s[15]])
        }
        for (i in 0 until 8) {
            h[i] = h[i] xor v[i] xor v[i + 8]
        }
    }

    private fun blakeG(v: IntArray, a: Int, b: Int, c: Int, d: Int, x: Int, y: Int) {
        v[a] = v[a] + v[b] + x
        v[d] = Integer.rotateRight(v[d] xor v[a], 16)
        v[c] = v[c] + v[d]
        v[b] = Integer.rotateRight(v[b] xor v[c], 12)
        v[a] = v[a] + v[b] + y
        v[d] = Integer.rotateRight(v[d] xor v[a], 8)
        v[c] = v[c] + v[d]
        v[b] = Integer.rotateRight(v[b] xor v[c], 7)
    }

    fun hmacBlake2s(key: ByteArray, data: ByteArray): ByteArray {
        val k = if (key.size > 64) blake2s(key) else key
        val iPad = ByteArray(64 + data.size)
        val oPad = ByteArray(64 + 32)
        for (i in 0 until 64) {
            val kb = if (i < k.size) k[i].toInt() and 0xFF else 0
            iPad[i] = (kb xor 0x36).toByte()
            oPad[i] = (kb xor 0x5C).toByte()
        }
        System.arraycopy(data, 0, iPad, 64, data.size)
        val inner = blake2s(iPad)
        System.arraycopy(inner, 0, oPad, 64, 32)
        return blake2s(oPad)
    }

    fun kdf1(key: ByteArray, input: ByteArray): ByteArray {
        val t0 = hmacBlake2s(key, input)
        return hmacBlake2s(t0, byteArrayOf(0x01))
    }

    fun kdf2(key: ByteArray, input: ByteArray): Pair<ByteArray, ByteArray> {
        val t0 = hmacBlake2s(key, input)
        val t1 = hmacBlake2s(t0, byteArrayOf(0x01))
        val t2 = hmacBlake2s(t0, t1 + byteArrayOf(0x02))
        return t1 to t2
    }

    fun kdf3(key: ByteArray, input: ByteArray): Triple<ByteArray, ByteArray, ByteArray> {
        val t0 = hmacBlake2s(key, input)
        val t1 = hmacBlake2s(t0, byteArrayOf(0x01))
        val t2 = hmacBlake2s(t0, t1 + byteArrayOf(0x02))
        val t3 = hmacBlake2s(t0, t2 + byteArrayOf(0x03))
        return Triple(t1, t2, t3)
    }

    fun tai64nNow(): ByteArray {
        val nowMs = System.currentTimeMillis()
        val secs = (nowMs / 1000L) + 4611686018427387914L
        val nanos = ((nowMs % 1000L) * 1_000_000L + (System.nanoTime() % 1_000_000L).coerceAtLeast(0L)).toInt()
        val out = ByteArray(12)
        for (i in 0 until 8) {
            out[i] = ((secs ushr (56 - i * 8)) and 0xFFL).toByte()
        }
        out[8] = ((nanos ushr 24) and 0xFF).toByte()
        out[9] = ((nanos ushr 16) and 0xFF).toByte()
        out[10] = ((nanos ushr 8) and 0xFF).toByte()
        out[11] = (nanos and 0xFF).toByte()
        return out
    }

    // ---------------- ChaCha20-Poly1305 AEAD ----------------
    fun wireGuardNonce(counter: Long): ByteArray {
        val nonce = ByteArray(12)
        writeLeLong(nonce, 4, counter)
        return nonce
    }

    fun aeadEncrypt(
        key: ByteArray,
        nonce12: ByteArray,
        plaintext: ByteArray,
        plaintextOffset: Int = 0,
        plaintextLen: Int = plaintext.size,
        aad: ByteArray = ByteArray(0)
    ): ByteArray {
        if (useNativeAead) {
            val cipher = getNativeCipher()
            if (cipher != null) {
                try {
                    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce12))
                    if (aad.isNotEmpty()) cipher.updateAAD(aad)
                    return if (plaintextLen == 0) {
                        cipher.doFinal()
                    } else {
                        cipher.doFinal(plaintext, plaintextOffset, plaintextLen)
                    }
                } catch (_: Throwable) {
                }
            }
        }
        return pureAeadEncrypt(key, nonce12, plaintext, plaintextOffset, plaintextLen, aad)
    }

    fun aeadDecrypt(
        key: ByteArray,
        nonce12: ByteArray,
        ciphertextAndTag: ByteArray,
        offset: Int = 0,
        length: Int = ciphertextAndTag.size,
        aad: ByteArray = ByteArray(0)
    ): ByteArray? {
        if (length < 16) return null
        if (useNativeAead) {
            val cipher = getNativeCipher()
            if (cipher != null) {
                try {
                    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce12))
                    if (aad.isNotEmpty()) cipher.updateAAD(aad)
                    return cipher.doFinal(ciphertextAndTag, offset, length)
                } catch (_: AEADBadTagException) {
                    // Authentic tag mismatch — reject packet immediately
                    return null
                } catch (_: Throwable) {
                    // OEM provider glitch — fall through to pure-Kotlin RFC 8439 implementation
                }
            }
        }
        return pureAeadDecrypt(key, nonce12, ciphertextAndTag, offset, length, aad)
    }

    fun xChaCha20Poly1305Decrypt(
        key: ByteArray,
        nonce24: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray
    ): ByteArray? {
        val subKey = hChaCha20(key, nonce24.copyOfRange(0, 16))
        val subNonce = ByteArray(12)
        System.arraycopy(nonce24, 16, subNonce, 4, 8)
        return aeadDecrypt(subKey, subNonce, ciphertextAndTag, 0, ciphertextAndTag.size, aad)
    }

    private fun quarterRound(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
        s[a] += s[b]; s[d] = Integer.rotateLeft(s[d] xor s[a], 16)
        s[c] += s[d]; s[b] = Integer.rotateLeft(s[b] xor s[c], 12)
        s[a] += s[b]; s[d] = Integer.rotateLeft(s[d] xor s[a], 8)
        s[c] += s[d]; s[b] = Integer.rotateLeft(s[b] xor s[c], 7)
    }

    private fun chacha20Block(key: ByteArray, counter: Int, nonce12: ByteArray): ByteArray {
        val init = IntArray(16)
        init[0] = 0x61707865
        init[1] = 0x3320646E
        init[2] = 0x79622D32
        init[3] = 0x6B206574
        for (i in 0 until 8) init[4 + i] = readLeInt(key, i * 4)
        init[12] = counter
        for (i in 0 until 3) init[13 + i] = readLeInt(nonce12, i * 4)

        val w = init.copyOf()
        repeat(10) {
            quarterRound(w, 0, 4, 8, 12); quarterRound(w, 1, 5, 9, 13)
            quarterRound(w, 2, 6, 10, 14); quarterRound(w, 3, 7, 11, 15)
            quarterRound(w, 0, 5, 10, 15); quarterRound(w, 1, 6, 11, 12)
            quarterRound(w, 2, 7, 8, 13); quarterRound(w, 3, 4, 9, 14)
        }
        val out = ByteArray(64)
        for (i in 0 until 16) writeLeInt(out, i * 4, w[i] + init[i])
        return out
    }

    private fun hChaCha20(key: ByteArray, nonce16: ByteArray): ByteArray {
        val s = IntArray(16)
        s[0] = 0x61707865
        s[1] = 0x3320646E
        s[2] = 0x79622D32
        s[3] = 0x6B206574
        for (i in 0 until 8) s[4 + i] = readLeInt(key, i * 4)
        for (i in 0 until 4) s[12 + i] = readLeInt(nonce16, i * 4)

        repeat(10) {
            quarterRound(s, 0, 4, 8, 12); quarterRound(s, 1, 5, 9, 13)
            quarterRound(s, 2, 6, 10, 14); quarterRound(s, 3, 7, 11, 15)
            quarterRound(s, 0, 5, 10, 15); quarterRound(s, 1, 6, 11, 12)
            quarterRound(s, 2, 7, 8, 13); quarterRound(s, 3, 4, 9, 14)
        }
        val out = ByteArray(32)
        for (i in 0 until 4) writeLeInt(out, i * 4, s[i])
        for (i in 0 until 4) writeLeInt(out, 16 + i * 4, s[12 + i])
        return out
    }

    private fun chacha20Xor(
        key: ByteArray,
        counter: Int,
        nonce12: ByteArray,
        input: ByteArray,
        inOffset: Int,
        length: Int
    ): ByteArray {
        val out = ByteArray(length)
        var blockCtr = counter
        var i = 0
        while (i < length) {
            val ks = chacha20Block(key, blockCtr++, nonce12)
            val take = minOf(64, length - i)
            for (j in 0 until take) {
                out[i + j] = (input[inOffset + i + j].toInt() xor ks[j].toInt()).toByte()
            }
            i += take
        }
        return out
    }

    /**
     * Fast 26-bit limb Poly1305 (Donna style) using pure 64-bit Long arithmetic (zero BigInteger allocations).
     */
    private fun poly1305Tag(otk32: ByteArray, aad: ByteArray, ct: ByteArray, ctOff: Int, ctLen: Int): ByteArray {
        val padAad = if (aad.size % 16 == 0) 0 else 16 - (aad.size % 16)
        val padCt = if (ctLen % 16 == 0) 0 else 16 - (ctLen % 16)
        val macInput = ByteArray(aad.size + padAad + ctLen + padCt + 16)
        var p = 0
        if (aad.isNotEmpty()) {
            System.arraycopy(aad, 0, macInput, p, aad.size)
            p += aad.size + padAad
        }
        if (ctLen > 0) {
            System.arraycopy(ct, ctOff, macInput, p, ctLen)
            p += ctLen + padCt
        }
        writeLeLong(macInput, p, aad.size.toLong()); p += 8
        writeLeLong(macInput, p, ctLen.toLong())

        val r0 = readLeUInt32(otk32, 0) and 0x3FFFFFFL
        val r1 = (readLeUInt32(otk32, 3) ushr 2) and 0x3FFFF03L
        val r2 = (readLeUInt32(otk32, 6) ushr 4) and 0x3FFC0FFL
        val r3 = (readLeUInt32(otk32, 9) ushr 6) and 0x3F03FFFL
        val r4 = (readLeUInt32(otk32, 12) ushr 8) and 0x00FFFFFL

        val s1 = r1 * 5L
        val s2 = r2 * 5L
        val s3 = r3 * 5L
        val s4 = r4 * 5L

        var h0 = 0L
        var h1 = 0L
        var h2 = 0L
        var h3 = 0L
        var h4 = 0L

        val block = ByteArray(16)
        var idx = 0
        val n = macInput.size
        while (idx < n) {
            val rem = n - idx
            val hibit: Long
            val srcArr: ByteArray
            val srcOff: Int
            if (rem >= 16) {
                srcArr = macInput
                srcOff = idx
                hibit = 1L shl 24
            } else {
                Arrays.fill(block, 0.toByte())
                System.arraycopy(macInput, idx, block, 0, rem)
                block[rem] = 1
                srcArr = block
                srcOff = 0
                hibit = 0L
            }
            idx += 16

            val t0 = readLeUInt32(srcArr, srcOff)
            val t1 = readLeUInt32(srcArr, srcOff + 4)
            val t2 = readLeUInt32(srcArr, srcOff + 8)
            val t3 = readLeUInt32(srcArr, srcOff + 12)

            h0 += t0 and 0x3FFFFFFL
            h1 += ((t0 ushr 26) or (t1 shl 6)) and 0x3FFFFFFL
            h2 += ((t1 ushr 20) or (t2 shl 12)) and 0x3FFFFFFL
            h3 += ((t2 ushr 14) or (t3 shl 18)) and 0x3FFFFFFL
            h4 += (t3 ushr 8) or hibit

            val d0 = h0 * r0 + h1 * s4 + h2 * s3 + h3 * s2 + h4 * s1
            var d1 = h0 * r1 + h1 * r0 + h2 * s4 + h3 * s3 + h4 * s2
            var d2 = h0 * r2 + h1 * r1 + h2 * r0 + h3 * s4 + h4 * s3
            var d3 = h0 * r3 + h1 * r2 + h2 * r1 + h3 * r0 + h4 * s4
            var d4 = h0 * r4 + h1 * r3 + h2 * r2 + h3 * r1 + h4 * r0

            var c = d0 ushr 26; h0 = d0 and 0x3FFFFFFL
            d1 += c; c = d1 ushr 26; h1 = d1 and 0x3FFFFFFL
            d2 += c; c = d2 ushr 26; h2 = d2 and 0x3FFFFFFL
            d3 += c; c = d3 ushr 26; h3 = d3 and 0x3FFFFFFL
            d4 += c; c = d4 ushr 26; h4 = d4 and 0x3FFFFFFL
            h0 += c * 5L; c = h0 ushr 26; h0 = h0 and 0x3FFFFFFL
            h1 += c
        }

        var c = h1 ushr 26; h1 = h1 and 0x3FFFFFFL
        h2 += c; c = h2 ushr 26; h2 = h2 and 0x3FFFFFFL
        h3 += c; c = h3 ushr 26; h3 = h3 and 0x3FFFFFFL
        h4 += c; c = h4 ushr 26; h4 = h4 and 0x3FFFFFFL
        h0 += c * 5L; c = h0 ushr 26; h0 = h0 and 0x3FFFFFFL
        h1 += c

        var g0 = h0 + 5L; c = g0 ushr 26; g0 = g0 and 0x3FFFFFFL
        var g1 = h1 + c; c = g1 ushr 26; g1 = g1 and 0x3FFFFFFL
        var g2 = h2 + c; c = g2 ushr 26; g2 = g2 and 0x3FFFFFFL
        var g3 = h3 + c; c = g3 ushr 26; g3 = g3 and 0x3FFFFFFL
        val g4 = h4 + c - (1L shl 26)

        if (g4 >= 0L) {
            h0 = g0; h1 = g1; h2 = g2; h3 = g3; h4 = g4
        }

        var f0 = (h0 or (h1 shl 26)) and 0xFFFFFFFFL
        var f1 = ((h1 ushr 6) or (h2 shl 20)) and 0xFFFFFFFFL
        var f2 = ((h2 ushr 12) or (h3 shl 14)) and 0xFFFFFFFFL
        var f3 = ((h3 ushr 18) or (h4 shl 8)) and 0xFFFFFFFFL

        f0 += readLeUInt32(otk32, 16)
        f1 += readLeUInt32(otk32, 20) + (f0 ushr 32); f0 = f0 and 0xFFFFFFFFL
        f2 += readLeUInt32(otk32, 24) + (f1 ushr 32); f1 = f1 and 0xFFFFFFFFL
        f3 += readLeUInt32(otk32, 28) + (f2 ushr 32); f2 = f2 and 0xFFFFFFFFL
        f3 = f3 and 0xFFFFFFFFL

        val tag = ByteArray(16)
        writeLeInt(tag, 0, f0.toInt())
        writeLeInt(tag, 4, f1.toInt())
        writeLeInt(tag, 8, f2.toInt())
        writeLeInt(tag, 12, f3.toInt())
        return tag
    }

    private fun pureAeadEncrypt(
        key: ByteArray,
        nonce12: ByteArray,
        plaintext: ByteArray,
        ptOffset: Int,
        ptLen: Int,
        aad: ByteArray
    ): ByteArray {
        val otk = chacha20Block(key, 0, nonce12).copyOfRange(0, 32)
        val ct = chacha20Xor(key, 1, nonce12, plaintext, ptOffset, ptLen)
        val tag = poly1305Tag(otk, aad, ct, 0, ct.size)
        val out = ByteArray(ct.size + 16)
        System.arraycopy(ct, 0, out, 0, ct.size)
        System.arraycopy(tag, 0, out, ct.size, 16)
        return out
    }

    private fun pureAeadDecrypt(
        key: ByteArray,
        nonce12: ByteArray,
        ciphertextAndTag: ByteArray,
        offset: Int,
        length: Int,
        aad: ByteArray
    ): ByteArray? {
        val ctLen = length - 16
        val otk = chacha20Block(key, 0, nonce12).copyOfRange(0, 32)
        val expectedTag = poly1305Tag(otk, aad, ciphertextAndTag, offset, ctLen)
        var diff = 0
        for (i in 0 until 16) {
            diff = diff or (expectedTag[i].toInt() xor ciphertextAndTag[offset + ctLen + i].toInt())
        }
        if (diff != 0) return null
        return chacha20Xor(key, 1, nonce12, ciphertextAndTag, offset, ctLen)
    }

    // ---------------- Helpers ----------------
    fun readLeInt(b: ByteArray, off: Int): Int {
        return (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)
    }

    private fun readLeUInt32(b: ByteArray, off: Int): Long {
        return readLeInt(b, off).toLong() and 0xFFFFFFFFL
    }

    fun writeLeInt(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte()
        b[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    fun readLeLong(b: ByteArray, off: Int): Long {
        var r = 0L
        for (i in 0 until 8) {
            r = r or ((b[off + i].toLong() and 0xFFL) shl (i * 8))
        }
        return r
    }

    fun writeLeLong(b: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) {
            b[off + i] = ((v ushr (i * 8)) and 0xFFL).toByte()
        }
    }

    private fun leBytesToBigInt(le: ByteArray): BigInteger {
        val be = ByteArray(le.size)
        for (i in le.indices) be[le.size - 1 - i] = le[i]
        return BigInteger(1, be)
    }

    private fun bigIntToLe32(v: BigInteger): ByteArray {
        val be = v.toByteArray()
        val le = ByteArray(32)
        var dst = 0
        for (i in be.size - 1 downTo 0) {
            if (dst >= 32) break
            le[dst++] = be[i]
        }
        return le
    }
}
