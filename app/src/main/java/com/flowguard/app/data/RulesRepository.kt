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

data class GlobalLimits(
    val wifiDownloadKbps: Int = 0,
    val wifiUploadKbps: Int = 0,
    val mobileDownloadKbps: Int = 0,
    val mobileUploadKbps: Int = 0
)

data class AppRule(
    val packageName: String,
    val isBlocked: Boolean = false,
    val downloadLimitKbps: Int = 0,
    val uploadLimitKbps: Int = 0,
    val isExempt: Boolean = false
)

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
    val vpnEnabled: Boolean = false,
    val autoStartOnBoot: Boolean = false
)

class RulesRepository private constructor(private val context: Context) {

    private object Keys {
        val WIFI_DL_KBPS = intPreferencesKey("wifi_dl_kbps")
        val WIFI_UL_KBPS = intPreferencesKey("wifi_ul_kbps")
        val MOBILE_DL_KBPS = intPreferencesKey("mobile_dl_kbps")
        val MOBILE_UL_KBPS = intPreferencesKey("mobile_ul_kbps")
        val APP_RULES_JSON = stringPreferencesKey("app_rules_json")
        val VPN_ENABLED = booleanPreferencesKey("vpn_enabled")
        val AUTO_START_ON_BOOT = booleanPreferencesKey("auto_start_on_boot")
        val USAGE_EPOCH_DAY = longPreferencesKey("usage_epoch_day")
        val USAGE_WIFI_RX = longPreferencesKey("usage_wifi_rx")
        val USAGE_WIFI_TX = longPreferencesKey("usage_wifi_tx")
        val USAGE_MOBILE_RX = longPreferencesKey("usage_mobile_rx")
        val USAGE_MOBILE_TX = longPreferencesKey("usage_mobile_tx")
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
        FlowGuardConfig(
            globalLimits = GlobalLimits(
                wifiDownloadKbps = (prefs[Keys.WIFI_DL_KBPS] ?: 0).coerceAtLeast(0),
                wifiUploadKbps = (prefs[Keys.WIFI_UL_KBPS] ?: 0).coerceAtLeast(0),
                mobileDownloadKbps = (prefs[Keys.MOBILE_DL_KBPS] ?: 0).coerceAtLeast(0),
                mobileUploadKbps = (prefs[Keys.MOBILE_UL_KBPS] ?: 0).coerceAtLeast(0)
            ),
            appRules = parseAppRules(prefs[Keys.APP_RULES_JSON]),
            vpnEnabled = prefs[Keys.VPN_ENABLED] ?: false,
            autoStartOnBoot = prefs[Keys.AUTO_START_ON_BOOT] ?: false
        )
    }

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
    }

    suspend fun updateGlobalLimits(limits: GlobalLimits) {
        context.dataStore.edit { prefs ->
            prefs[Keys.WIFI_DL_KBPS] = limits.wifiDownloadKbps.coerceAtLeast(0)
            prefs[Keys.WIFI_UL_KBPS] = limits.wifiUploadKbps.coerceAtLeast(0)
            prefs[Keys.MOBILE_DL_KBPS] = limits.mobileDownloadKbps.coerceAtLeast(0)
            prefs[Keys.MOBILE_UL_KBPS] = limits.mobileUploadKbps.coerceAtLeast(0)
        }
    }

    suspend fun setAppRule(rule: AppRule) {
        context.dataStore.edit { prefs ->
            val current = parseAppRules(prefs[Keys.APP_RULES_JSON]).toMutableMap()
            val sanitized = rule.copy(
                downloadLimitKbps = rule.downloadLimitKbps.coerceAtLeast(0),
                uploadLimitKbps = rule.uploadLimitKbps.coerceAtLeast(0)
            )
            if (!sanitized.isBlocked &&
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

    suspend fun setVpnEnabled(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.VPN_ENABLED] = enabled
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
            if (storedDay != today) {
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
        }
    }

    suspend fun resetDailyUsage() {
        context.dataStore.edit { prefs ->
            prefs[Keys.USAGE_EPOCH_DAY] = LocalDate.now().toEpochDay()
            prefs[Keys.USAGE_WIFI_RX] = 0L
            prefs[Keys.USAGE_WIFI_TX] = 0L
            prefs[Keys.USAGE_MOBILE_RX] = 0L
            prefs[Keys.USAGE_MOBILE_TX] = 0L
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
                put("dl", rule.downloadLimitKbps)
                put("ul", rule.uploadLimitKbps)
                put("ex", rule.isExempt)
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
    }
}
