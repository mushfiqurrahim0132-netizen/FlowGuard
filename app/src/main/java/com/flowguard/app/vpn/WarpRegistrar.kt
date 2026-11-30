package com.flowguard.app.vpn

import com.flowguard.app.data.WarpCredentials
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.format.DateTimeFormatter

/**
 * Registers a free 1.1.1.1 Cloudflare WARP WireGuard device automatically
 * without requiring manual keys or external apps.
 */
object WarpRegistrar {

    private val API_ENDPOINTS = listOf(
        "https://api.cloudflareclient.com/v0a2158/reg",
        "https://api.cloudflareclient.com/v0a2405/reg",
        "https://api.cloudflareclient.com/v0a4005/reg"
    )

    fun registerNewDevice(): Result<WarpCredentials> {
        return try {
            val privKey = WireGuardCrypto.generatePrivateKey()
            val pubKey = WireGuardCrypto.publicKeyFromPrivate(privKey)
            val privB64 = WireGuardCrypto.encodeKeyBase64(privKey)
            val pubB64 = WireGuardCrypto.encodeKeyBase64(pubKey)

            val payload = JSONObject().apply {
                put("key", pubB64)
                put("install_id", "")
                put("fcm_token", "")
                put("tos", DateTimeFormatter.ISO_INSTANT.format(Instant.now()))
                put("type", "Android")
                put("model", "FlowGuard")
                put("locale", "en_US")
            }.toString()

            var lastError: Throwable = Exception("Unable to reach Cloudflare WARP API")

            for (endpointUrl in API_ENDPOINTS) {
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL(endpointUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 9_000
                        readTimeout = 9_000
                        doOutput = true
                        setRequestProperty("Accept", "application/json")
                        setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                        setRequestProperty("User-Agent", "okhttp/3.12.1")
                        setRequestProperty("CF-Client-Version", "a-6.11-2405")
                    }

                    OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                        writer.write(payload)
                        writer.flush()
                    }

                    val code = conn.responseCode
                    if (code !in 200..299) {
                        lastError = Exception("WARP registration HTTP $code")
                        continue
                    }

                    val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use {
                        it.readText()
                    }

                    val root = JSONObject(body)
                    val accountId = root.optString("id", "")
                    val config = root.getJSONObject("config")
                    val clientId = config.optString("client_id", "")
                    val iface = config.getJSONObject("interface")
                    val addresses = iface.getJSONObject("addresses")
                    val localIpv4 = addresses.optString("v4", "172.16.0.2").substringBefore("/").ifBlank { "172.16.0.2" }

                    val peers = config.getJSONArray("peers")
                    val peer = peers.getJSONObject(0)
                    val peerPublicKey = peer.getString("public_key")
                    val epObj = peer.getJSONObject("endpoint")
                    val rawV4 = epObj.optString("v4", "")
                    val rawHost = epObj.optString("host", "")
                    val chosen = rawV4.ifBlank { rawHost }.ifBlank { "162.159.192.1:2408" }
                    val epHost = chosen.substringBefore(":").ifBlank { "162.159.192.1" }
                    val parsedPort = chosen.substringAfter(":", "2408").toIntOrNull() ?: 2408
                    val epPort = if (parsedPort in 1..65535) parsedPort else 2408

                    return Result.success(
                        WarpCredentials(
                            privateKeyBase64 = privB64,
                            publicKeyBase64 = pubB64,
                            peerPublicKeyBase64 = peerPublicKey,
                            endpointHost = epHost,
                            endpointPort = epPort,
                            localIpv4 = localIpv4,
                            clientIdBase64 = clientId,
                            accountId = accountId
                        )
                    )
                } catch (t: Throwable) {
                    lastError = t
                } finally {
                    try { conn?.disconnect() } catch (_: Throwable) {}
                }
            }

            Result.failure(lastError)
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }
}
