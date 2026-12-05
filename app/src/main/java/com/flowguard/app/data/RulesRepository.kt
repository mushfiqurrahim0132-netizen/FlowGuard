package com.flowguard.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.LocalDate

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "flowguard_rules")

enum class NetworkType {
    WIFI,
    MOBILE,
    NONE
}

enum class EncryptionMode {
    WARP_AUTO,
    CUSTOM_WIREGUARD
}

data class GlobalLimits(
    val wifiDownloadKbps: Int = 0,
    val wifiUploadKbps: Int = 0,
    val mobileDownloadKbps: Int = 0,
    val mobileUploadKbps: Int = 0
)

data class AppRule(
    val packageName: String,
    val isBlocked: Boolean = false,
    val blockWifi: Boolean = false,
    val blockMobile: Boolean = false,
    val downloadLimitKbps: Int = 0,
    val uploadLimitKbps: Int = 0,
    val isExempt: Boolean = false
)

data class WarpCredentials(
    val privateKeyBase64: String = "",
    val publicKeyBase64: String = "",
    val peerPublicKeyBase64: String = "",
    val endpointHost: String = "162.159.192.1",
    val endpointPort: Int = 2408,
    val localIpv4: String = "172.16.0.2",
    val clientIdBase64: String = "",
    val accountId: String = ""
) {
    val isValid: Boolean
        get() = privateKeyBase64.isNotBlank() &&
            peerPublicKeyBase64.isNotBlank() &&
            localIpv4.isNotBlank()
}

data class CustomWireGuardConfig(
    val privateKeyBase64: String = "",
    val peerPublicKeyBase64: String = "",
    val presharedKeyBase64: String = "",
    val endpoint: String = "",
    val localIpv4: String = "10.0.0.2",
    val dnsServer: String = "1.1.1.1",
    val mtu: Int = 1280
) {
    val isValid: Boolean
        get() = privateKeyBase64.isNotBlank() &&
            peerPublicKeyBase64.isNotBlank() &&
            endpoint.contains(":") &&
            localIpv4.isNotBlank()
}

data class DailyUsageStats(
    val dateEpochDay: Long = LocalDate.now().toEpochDay(),
    val wifiRxBytes: Long = 0L,
    val wifiTxBytes: Long = 0L,
    val mobileRxBytes: Long = 0L,
    val mobileTxBytes: Long = 0L
) {
    val totalWifiBytes: Long get() = wifiRxBytes + wifiTxBytes
    val totalMobileBytes: Long get() = mobileRxBytes + mobileTxBytes
    val totalBytes: Long get() = totalWifiBytes + totalMobileBytes
}

data class FlowGuardConfig(
    val globalLimits: GlobalLimits = GlobalLimits(),
    val appRules: Map<String, AppRule> = emptyMap(),
    val shaperEnabled: Boolean = false,
    val encryptionEnabled: Boolean = false,
    val encryptionMode: EncryptionMode = EncryptionMode.WARP_AUTO,
    val warpCredentials: WarpCredentials = WarpCredentials(),
    val customWireGuard: CustomWireGuardConfig = CustomWireGuardConfig(),
    val autoStartOnBoot: Boolean = false,
    val standaloneSpeedMeterEnabled: Boolean = false,
    val hideSpeedMeterWhenOffline: Boolean = true
)

class RulesRepository private constructor(private val context: Context) {

    private object Keys {
        val WIFI_DL_KBPS = intPreferencesKey("wifi_dl_kbps")
        val WIFI_UL_KBPS = intPreferencesKey("wifi_ul_kbps")
        val MOBILE_DL_KBPS = intPreferencesKey("mobile_dl_kbps")
        val MOBILE_UL_KBPS = intPreferencesKey("mobile_ul_kbps")
        val APP_RULES_JSON = stringPreferencesKey("app_rules_json")
        val SHAPER_ENABLED = booleanPreferencesKey("shaper_enabled")
        val ENCRYPTION_ENABLED = booleanPreferencesKey("encryption_enabled")
        val ENCRYPTION_MODE = stringPreferencesKey("encryption_mode")
        val WARP_CREDS_JSON = stringPreferencesKey("warp_creds_json")
        val CUSTOM_WG_JSON = stringPreferencesKey("custom_wg_json")
        val AUTO_START_ON_BOOT = booleanPreferencesKey("auto_start_on_boot")
        val STANDALONE_SPEED_METER_ENABLED = booleanPreferencesKey("standalone_speed_meter_enabled")
        val HIDE_SPEED_METER_WHEN_OFFLINE = booleanPreferencesKey("hide_speed_meter_when_offline")
        val USAGE_EPOCH_DAY = longPreferencesKey("usage_epoch_day")
        val USAGE_WIFI_RX = longPreferencesKey("usage_wifi_rx")
        val USAGE_WIFI_TX = longPreferencesKey("usage_wifi_tx")
        val USAGE_MOBILE_RX = longPreferencesKey("usage_mobile_rx")
        val USAGE_MOBILE_TX = longPreferencesKey("usage_mobile_tx")
        val USAGE_HISTORY_JSON = stringPreferencesKey("usage_history_json")
    }

    private val safePreferences: Flow<Preferences> = context.dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }

    val configFlow: Flow<FlowGuardConfig> = safePreferences.map { prefs ->
        val mode = runCatching {
            EncryptionMode.valueOf(prefs[Keys.ENCRYPTION_MODE] ?: EncryptionMode.WARP_AUTO.name)
        }.getOrDefault(EncryptionMode.WARP_AUTO)

        FlowGuardConfig(
            globalLimits = GlobalLimits(
                wifiDownloadKbps = (prefs[Keys.WIFI_DL_KBPS] ?: 0).coerceAtLeast(0),
                wifiUploadKbps = (prefs[Keys.WIFI_UL_KBPS] ?: 0).coerceAtLeast(0),
                mobileDownloadKbps = (prefs[Keys.MOBILE_DL_KBPS] ?: 0).coerceAtLeast(0),
                mobileUploadKbps = (prefs[Keys.MOBILE_UL_KBPS] ?: 0).coerceAtLeast(0)
            ),
            appRules = parseAppRules(prefs[Keys.APP_RULES_JSON]),
            shaperEnabled = prefs[Keys.SHAPER_ENABLED] ?: false,
            encryptionEnabled = prefs[Keys.ENCRYPTION_ENABLED] ?: false,
            encryptionMode = mode,
            warpCredentials = parseWarpCredentials(prefs[Keys.WARP_CREDS_JSON]),
            customWireGuard = parseCustomWireGuard(prefs[Keys.CUSTOM_WG_JSON]),
            autoStartOnBoot = prefs[Keys.AUTO_START_ON_BOOT] ?: false,
            standaloneSpeedMeterEnabled = prefs[Keys.STANDALONE_SPEED_METER_ENABLED] ?: false,
            hideSpeedMeterWhenOffline = prefs[Keys.HIDE_SPEED_METER_WHEN_OFFLINE] ?: true
        )
    }.distinctUntilChanged()

    val dailyUsageFlow: Flow<DailyUsageStats> = safePreferences.map { prefs ->
        val today = LocalDate.now().toEpochDay()
        val storedDay = prefs[Keys.USAGE_EPOCH_DAY] ?: today
        if (storedDay != today) {
            DailyUsageStats(dateEpochDay = today)
        } else {
            DailyUsageStats(
                dateEpochDay = today,
                wifiRxBytes = prefs[Keys.USAGE_WIFI_RX] ?: 0L,
                wifiTxBytes = prefs[Keys.USAGE_WIFI_TX] ?: 0L,
                mobileRxBytes = prefs[Keys.USAGE_MOBILE_RX] ?: 0L,
                mobileTxBytes = prefs[Keys.USAGE_MOBILE_TX] ?: 0L
            )
        }
    }.distinctUntilChanged()

    val monthlyUsageHistoryFlow: Flow<List<DailyUsageStats>> = safePreferences.map { prefs ->
        val today = LocalDate.now().toEpochDay()
        val cutoffDay = today - 30L
        val map = parseUsageHistory(prefs[Keys.USAGE_HISTORY_JSON]).toMutableMap()

        val storedDay = prefs[Keys.USAGE_EPOCH_DAY] ?: today
        if (storedDay == today) {
            val todayStats = DailyUsageStats(
                dateEpochDay = today,
                wifiRxBytes = prefs[Keys.USAGE_WIFI_RX] ?: 0L,
                wifiTxBytes = prefs[Keys.USAGE_WIFI_TX] ?: 0L,
                mobileRxBytes = prefs[Keys.USAGE_MOBILE_RX] ?: 0L,
                mobileTxBytes = prefs[Keys.USAGE_MOBILE_TX] ?: 0L
            )
            if (todayStats.totalBytes > 0L) {
                map[today] = todayStats
            }
        }

        map.values
            .filter { it.dateEpochDay >= cutoffDay && it.totalBytes > 0L }
            .sortedByDescending { it.dateEpochDay }
    }.distinctUntilChanged()

    // Updating speed limits NEVER auto-enables VPN/Encryption
    suspend fun updateGlobalLimits(limits: GlobalLimits) {
        context.dataStore.edit { prefs ->
            prefs[Keys.WIFI_DL_KBPS] = limits.wifiDownloadKbps.coerceAtLeast(0)
            prefs[Keys.WIFI_UL_KBPS] = limits.wifiUploadKbps.coerceAtLeast(0)
            prefs[Keys.MOBILE_DL_KBPS] = limits.mobileDownloadKbps.coerceAtLeast(0)
            prefs[Keys.MOBILE_UL_KBPS] = limits.mobileUploadKbps.coerceAtLeast(0)
        }
    }

    // Updating per-app rules NEVER auto-enables VPN/Encryption
    suspend fun setAppRule(rule: AppRule) {
        context.dataStore.edit { prefs ->
            val current = parseAppRules(prefs[Keys.APP_RULES_JSON]).toMutableMap()
            val sanitized = rule.copy(
                downloadLimitKbps = rule.downloadLimitKbps.coerceAtLeast(0),
                uploadLimitKbps = rule.uploadLimitKbps.coerceAtLeast(0)
            )
            if (!sanitized.isBlocked &&
                !sanitized.blockWifi &&
                !sanitized.blockMobile &&
                !sanitized.isExempt &&
                sanitized.downloadLimitKbps == 0 &&
                sanitized.uploadLimitKbps == 0
            ) {
                current.remove(sanitized.packageName)
            } else {
                current[sanitized.packageName] = sanitized
            }
            prefs[Keys.APP_RULES_JSON] = serializeAppRules(current.values)
        }
    }

    suspend fun removeAppRule(packageName: String) {
        context.dataStore.edit { prefs ->
            val current = parseAppRules(prefs[Keys.APP_RULES_JSON]).toMutableMap()
            current.remove(packageName)
            prefs[Keys.APP_RULES_JSON] = serializeAppRules(current.values)
        }
    }

    suspend fun setShaperEnabled(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.SHAPER_ENABLED] = enabled
        }
    }

    suspend fun setEncryptionEnabled(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.ENCRYPTION_ENABLED] = enabled
        }
    }

    suspend fun setEncryptionMode(mode: EncryptionMode) {
        context.dataStore.edit { prefs ->
            prefs[Keys.ENCRYPTION_MODE] = mode.name
        }
    }

    suspend fun setStandaloneSpeedMeterEnabled(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.STANDALONE_SPEED_METER_ENABLED] = enabled
        }
    }

    suspend fun setHideSpeedMeterWhenOffline(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.HIDE_SPEED_METER_WHEN_OFFLINE] = enabled
        }
    }

    suspend fun saveWarpCredentials(creds: WarpCredentials) {
        context.dataStore.edit { prefs ->
            prefs[Keys.WARP_CREDS_JSON] = JSONObject().apply {
                put("priv", creds.privateKeyBase64)
                put("pub", creds.publicKeyBase64)
                put("peer", creds.peerPublicKeyBase64)
                put("host", creds.endpointHost)
                put("port", creds.endpointPort)
                put("ip", creds.localIpv4)
                put("cid", creds.clientIdBase64)
                put("aid", creds.accountId)
            }.toString()
        }
    }

    suspend fun clearWarpCredentials() {
        context.dataStore.edit { prefs ->
            prefs.remove(Keys.WARP_CREDS_JSON)
        }
    }

    suspend fun saveCustomWireGuardConfig(cfg: CustomWireGuardConfig) {
        context.dataStore.edit { prefs ->
            prefs[Keys.CUSTOM_WG_JSON] = JSONObject().apply {
                put("priv", cfg.privateKeyBase64.trim())
                put("peer", cfg.peerPublicKeyBase64.trim())
                put("psk", cfg.presharedKeyBase64.trim())
                put("ep", cfg.endpoint.trim())
                put("ip", cfg.localIpv4.trim())
                put("dns", cfg.dnsServer.trim())
                put("mtu", cfg.mtu.coerceIn(1200, 1420))
            }.toString()
        }
    }

    suspend fun setAutoStartOnBoot(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.AUTO_START_ON_BOOT] = enabled
        }
    }

    suspend fun addUsageBytes(networkType: NetworkType, rxBytes: Long, txBytes: Long) {
        if (rxBytes <= 0L && txBytes <= 0L) return
        context.dataStore.edit { prefs ->
            val today = LocalDate.now().toEpochDay()
            val storedDay = prefs[Keys.USAGE_EPOCH_DAY] ?: today
            val history = parseUsageHistory(prefs[Keys.USAGE_HISTORY_JSON]).toMutableMap()

            if (storedDay != today) {
                val prevStats = DailyUsageStats(
                    dateEpochDay = storedDay,
                    wifiRxBytes = prefs[Keys.USAGE_WIFI_RX] ?: 0L,
                    wifiTxBytes = prefs[Keys.USAGE_WIFI_TX] ?: 0L,
                    mobileRxBytes = prefs[Keys.USAGE_MOBILE_RX] ?: 0L,
                    mobileTxBytes = prefs[Keys.USAGE_MOBILE_TX] ?: 0L
                )
                if (prevStats.totalBytes > 0L) {
                    history[storedDay] = prevStats
                }
                prefs[Keys.USAGE_EPOCH_DAY] = today
                prefs[Keys.USAGE_WIFI_RX] = 0L
                prefs[Keys.USAGE_WIFI_TX] = 0L
                prefs[Keys.USAGE_MOBILE_RX] = 0L
                prefs[Keys.USAGE_MOBILE_TX] = 0L
            } else {
                prefs[Keys.USAGE_EPOCH_DAY] = today
            }

            when (networkType) {
                NetworkType.WIFI -> {
                    prefs[Keys.USAGE_WIFI_RX] = (prefs[Keys.USAGE_WIFI_RX] ?: 0L) + rxBytes.coerceAtLeast(0L)
                    prefs[Keys.USAGE_WIFI_TX] = (prefs[Keys.USAGE_WIFI_TX] ?: 0L) + txBytes.coerceAtLeast(0L)
                }
                NetworkType.MOBILE -> {
                    prefs[Keys.USAGE_MOBILE_RX] = (prefs[Keys.USAGE_MOBILE_RX] ?: 0L) + rxBytes.coerceAtLeast(0L)
                    prefs[Keys.USAGE_MOBILE_TX] = (prefs[Keys.USAGE_MOBILE_TX] ?: 0L) + txBytes.coerceAtLeast(0L)
                }
                NetworkType.NONE -> Unit
            }

            val updatedToday = DailyUsageStats(
                dateEpochDay = today,
                wifiRxBytes = prefs[Keys.USAGE_WIFI_RX] ?: 0L,
                wifiTxBytes = prefs[Keys.USAGE_WIFI_TX] ?: 0L,
                mobileRxBytes = prefs[Keys.USAGE_MOBILE_RX] ?: 0L,
                mobileTxBytes = prefs[Keys.USAGE_MOBILE_TX] ?: 0L
            )
            history[today] = updatedToday
            val cutoff = today - 31L
            val pruned = history.filterKeys { it >= cutoff }
            prefs[Keys.USAGE_HISTORY_JSON] = serializeUsageHistory(pruned.values)
        }
    }

    suspend fun resetDailyUsage() {
        context.dataStore.edit { prefs ->
            val today = LocalDate.now().toEpochDay()
            prefs[Keys.USAGE_EPOCH_DAY] = today
            prefs[Keys.USAGE_WIFI_RX] = 0L
            prefs[Keys.USAGE_WIFI_TX] = 0L
            prefs[Keys.USAGE_MOBILE_RX] = 0L
            prefs[Keys.USAGE_MOBILE_TX] = 0L
            val history = parseUsageHistory(prefs[Keys.USAGE_HISTORY_JSON]).toMutableMap()
            history.remove(today)
            prefs[Keys.USAGE_HISTORY_JSON] = serializeUsageHistory(history.values)
        }
    }

    private fun parseAppRules(rawJson: String?): Map<String, AppRule> {
        if (rawJson.isNullOrBlank()) return emptyMap()
        return try {
            val array = JSONArray(rawJson)
            val result = LinkedHashMap<String, AppRule>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val pkg = obj.optString("pkg", "")
                if (pkg.isBlank()) continue
                result[pkg] = AppRule(
                    packageName = pkg,
                    isBlocked = obj.optBoolean("blk", false),
                    blockWifi = obj.optBoolean("bw", false),
                    blockMobile = obj.optBoolean("bm", false),
                    downloadLimitKbps = obj.optInt("dl", 0).coerceAtLeast(0),
                    uploadLimitKbps = obj.optInt("ul", 0).coerceAtLeast(0),
                    isExempt = obj.optBoolean("ex", false)
                )
            }
            result
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun serializeAppRules(rules: Collection<AppRule>): String {
        val array = JSONArray()
        for (rule in rules) {
            val obj = JSONObject().apply {
                put("pkg", rule.packageName)
                put("blk", rule.isBlocked)
                put("bw", rule.blockWifi)
                put("bm", rule.blockMobile)
                put("dl", rule.downloadLimitKbps)
                put("ul", rule.uploadLimitKbps)
                put("ex", rule.isExempt)
            }
            array.put(obj)
        }
        return array.toString()
    }

    private fun parseWarpCredentials(rawJson: String?): WarpCredentials {
        if (rawJson.isNullOrBlank()) return WarpCredentials()
        return try {
            val obj = JSONObject(rawJson)
            WarpCredentials(
                privateKeyBase64 = obj.optString("priv", ""),
                publicKeyBase64 = obj.optString("pub", ""),
                peerPublicKeyBase64 = obj.optString("peer", ""),
                endpointHost = obj.optString("host", "162.159.192.1"),
                endpointPort = obj.optInt("port", 2408),
                localIpv4 = obj.optString("ip", "172.16.0.2"),
                clientIdBase64 = obj.optString("cid", ""),
                accountId = obj.optString("aid", "")
            )
        } catch (_: Exception) {
            WarpCredentials()
        }
    }

    private fun parseCustomWireGuard(rawJson: String?): CustomWireGuardConfig {
        if (rawJson.isNullOrBlank()) return CustomWireGuardConfig()
        return try {
            val obj = JSONObject(rawJson)
            CustomWireGuardConfig(
                privateKeyBase64 = obj.optString("priv", ""),
                peerPublicKeyBase64 = obj.optString("peer", ""),
                presharedKeyBase64 = obj.optString("psk", ""),
                endpoint = obj.optString("ep", ""),
                localIpv4 = obj.optString("ip", "10.0.0.2"),
                dnsServer = obj.optString("dns", "1.1.1.1"),
                mtu = obj.optInt("mtu", 1280)
            )
        } catch (_: Exception) {
            CustomWireGuardConfig()
        }
    }

    private fun parseUsageHistory(rawJson: String?): Map<Long, DailyUsageStats> {
        if (rawJson.isNullOrBlank()) return emptyMap()
        return try {
            val array = JSONArray(rawJson)
            val result = LinkedHashMap<Long, DailyUsageStats>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val day = obj.optLong("day", -1L)
                if (day < 0L) continue
                result[day] = DailyUsageStats(
                    dateEpochDay = day,
                    wifiRxBytes = obj.optLong("wrx", 0L).coerceAtLeast(0L),
                    wifiTxBytes = obj.optLong("wtx", 0L).coerceAtLeast(0L),
                    mobileRxBytes = obj.optLong("mrx", 0L).coerceAtLeast(0L),
                    mobileTxBytes = obj.optLong("mtx", 0L).coerceAtLeast(0L)
                )
            }
            result
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun serializeUsageHistory(entries: Collection<DailyUsageStats>): String {
        val array = JSONArray()
        for (entry in entries) {
            val obj = JSONObject().apply {
                put("day", entry.dateEpochDay)
                put("wrx", entry.wifiRxBytes)
                put("wtx", entry.wifiTxBytes)
                put("mrx", entry.mobileRxBytes)
                put("mtx", entry.mobileTxBytes)
            }
            array.put(obj)
        }
        return array.toString()
    }

    companion object {
        @Volatile
        private var instance: RulesRepository? = null

        fun getInstance(context: Context): RulesRepository {
            return instance ?: synchronized(this) {
                instance ?: RulesRepository(context.applicationContext).also { instance = it }
            }
        }

        fun parseWireGuardConfText(confText: String): CustomWireGuardConfig {
            var priv = ""
            var peer = ""
            var psk = ""
            var ep = ""
            var ip = "10.0.0.2"
            var dns = "1.1.1.1"
            var mtu = 1280
            for (rawLine in confText.lines()) {
                val line = rawLine.substringBefore("#").trim()
                val idx = line.indexOf('=')
                if (idx <= 0) continue
                val key = line.substring(0, idx).trim().lowercase()
                val value = line.substring(idx + 1).trim()
                when (key) {
                    "privatekey" -> priv = value
                    "publickey" -> peer = value
                    "presharedkey" -> psk = value
                    "endpoint" -> ep = value
                    "address" -> {
                        val firstV4 = value.split(",")
                            .map { it.trim() }
                            .firstOrNull { !it.contains(":") }
                        if (!firstV4.isNullOrBlank()) ip = firstV4.substringBefore("/")
                    }
                    "dns" -> {
                        val firstDns = value.split(",")
                            .map { it.trim() }
                            .firstOrNull { !it.contains(":") }
                        if (!firstDns.isNullOrBlank()) dns = firstDns
                    }
                    "mtu" -> mtu = value.toIntOrNull()?.coerceIn(1200, 1420) ?: 1280
                }
            }
            return CustomWireGuardConfig(
                privateKeyBase64 = priv,
                peerPublicKeyBase64 = peer,
                presharedKeyBase64 = psk,
                endpoint = ep,
                localIpv4 = ip,
                dnsServer = dns,
                mtu = mtu
            )
        }
    }
}
