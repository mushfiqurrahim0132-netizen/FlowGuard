package com.flowguard.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.flowguard.app.data.EncryptionMode
import com.flowguard.app.data.NetworkType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

enum class EncryptionState {
    OFF,
    REGISTERING,
    HANDSHAKING,
    CONNECTED,
    ERROR
}

data class EncryptionStatus(
    val state: EncryptionState = EncryptionState.OFF,
    val mode: EncryptionMode = EncryptionMode.WARP_AUTO,
    val endpointLabel: String = "",
    val detailMessage: String = "",
    val handshakeAgeSec: Long = -1L
)

data class SpeedStats(
    val downloadBytesPerSec: Long = 0L,
    val uploadBytesPerSec: Long = 0L,
    val totalSessionRxBytes: Long = 0L,
    val totalSessionTxBytes: Long = 0L,
    val droppedIpv6Packets: Long = 0L,
    val isServiceRunning: Boolean = false,
    val isShaperActive: Boolean = false,
    val isSpeedMeterRunning: Boolean = false
) {
    val isAnyMonitorActive: Boolean
        get() = isServiceRunning || isSpeedMeterRunning
}

class NetworkMonitor private constructor(context: Context) {

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val activeNetworks = ConcurrentHashMap<Network, NetworkType>()
    private val isRegistered = AtomicBoolean(false)

    private val _networkType = MutableStateFlow(NetworkType.NONE)
    val networkType: StateFlow<NetworkType> = _networkType.asStateFlow()

    private val _speedStats = MutableStateFlow(SpeedStats())
    val speedStats: StateFlow<SpeedStats> = _speedStats.asStateFlow()

    private val _encryptionStatus = MutableStateFlow(EncryptionStatus())
    val encryptionStatus: StateFlow<EncryptionStatus> = _encryptionStatus.asStateFlow()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val caps = connectivityManager.getNetworkCapabilities(network)
            updateNetworkEntry(network, caps)
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            updateNetworkEntry(network, networkCapabilities)
        }

        override fun onLost(network: Network) {
            activeNetworks.remove(network)
            recomputeNetworkType()
        }

        override fun onUnavailable() {
            recomputeNetworkType()
        }
    }

    fun startMonitoring() {
        if (!isRegistered.compareAndSet(false, true)) return

        seedInitialNetworkState()

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        try {
            connectivityManager.registerNetworkCallback(request, networkCallback)
        } catch (_: Exception) {
            isRegistered.set(false)
        }
    }

    fun stopMonitoring() {
        if (!isRegistered.compareAndSet(true, false)) return
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
        }
        activeNetworks.clear()
        _networkType.value = NetworkType.NONE
    }

    /**
     * Returns the currently preferred physical (non-VPN) Android Network (Wi-Fi preferred over Cellular)
     * so protected UDP/TCP/WireGuard sockets bind directly to the real uplink interface.
     */
    fun getActiveUnderlyingNetwork(): Network? {
        var wifiNet: Network? = null
        var mobileNet: Network? = null
        for ((net, type) in activeNetworks) {
            if (type == NetworkType.WIFI) {
                wifiNet = net
                break
            } else if (type == NetworkType.MOBILE && mobileNet == null) {
                mobileNet = net
            }
        }
        return wifiNet ?: mobileNet
    }

    fun updateSpeedStats(
        downloadBytesPerSec: Long,
        uploadBytesPerSec: Long,
        totalSessionRxBytes: Long,
        totalSessionTxBytes: Long,
        droppedIpv6Packets: Long,
        isServiceRunning: Boolean,
        isShaperActive: Boolean
    ) {
        _speedStats.value = SpeedStats(
            downloadBytesPerSec = downloadBytesPerSec.coerceAtLeast(0L),
            uploadBytesPerSec = uploadBytesPerSec.coerceAtLeast(0L),
            totalSessionRxBytes = totalSessionRxBytes.coerceAtLeast(0L),
            totalSessionTxBytes = totalSessionTxBytes.coerceAtLeast(0L),
            droppedIpv6Packets = droppedIpv6Packets.coerceAtLeast(0L),
            isServiceRunning = isServiceRunning,
            isShaperActive = isShaperActive,
            isSpeedMeterRunning = if (isServiceRunning) false else _speedStats.value.isSpeedMeterRunning
        )
    }

    fun updateStandaloneSpeedStats(
        downloadBytesPerSec: Long,
        uploadBytesPerSec: Long,
        totalSessionRxBytes: Long,
        totalSessionTxBytes: Long,
        isSpeedMeterRunning: Boolean
    ) {
        val current = _speedStats.value
        if (current.isServiceRunning) return
        _speedStats.value = current.copy(
            downloadBytesPerSec = downloadBytesPerSec.coerceAtLeast(0L),
            uploadBytesPerSec = uploadBytesPerSec.coerceAtLeast(0L),
            totalSessionRxBytes = totalSessionRxBytes.coerceAtLeast(0L),
            totalSessionTxBytes = totalSessionTxBytes.coerceAtLeast(0L),
            isSpeedMeterRunning = isSpeedMeterRunning
        )
    }

    fun setSpeedMeterStopped() {
        val current = _speedStats.value
        if (current.isServiceRunning) {
            _speedStats.value = current.copy(isSpeedMeterRunning = false)
        } else {
            _speedStats.value = SpeedStats(isServiceRunning = false, isShaperActive = false, isSpeedMeterRunning = false)
        }
    }

    fun setRuntimeFlags(isServiceRunning: Boolean, isShaperActive: Boolean) {
        _speedStats.value = _speedStats.value.copy(
            isServiceRunning = isServiceRunning,
            isShaperActive = isShaperActive,
            isSpeedMeterRunning = if (isServiceRunning) false else _speedStats.value.isSpeedMeterRunning
        )
    }

    fun updateEncryptionStatus(status: EncryptionStatus) {
        _encryptionStatus.value = status
    }

    fun setServiceStopped(preserveEncryptionStatus: Boolean = false) {
        val keepMeter = _speedStats.value.isSpeedMeterRunning
        _speedStats.value = SpeedStats(
            isServiceRunning = false,
            isShaperActive = false,
            isSpeedMeterRunning = keepMeter
        )
        if (!preserveEncryptionStatus) {
            _encryptionStatus.value = EncryptionStatus(state = EncryptionState.OFF)
        }
    }

    @Suppress("DEPRECATION")
    private fun seedInitialNetworkState() {
        try {
            val active = connectivityManager.activeNetwork
            val caps = if (active != null) connectivityManager.getNetworkCapabilities(active) else null
            if (active != null && caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                updateNetworkEntry(active, caps)
                return
            }

            val allNetworks = connectivityManager.allNetworks
            for (net in allNetworks) {
                val netCaps = connectivityManager.getNetworkCapabilities(net) ?: continue
                if (netCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    netCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                ) {
                    updateNetworkEntry(net, netCaps)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun updateNetworkEntry(network: Network, caps: NetworkCapabilities?) {
        if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
            activeNetworks.remove(network)
        } else {
            val type = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkType.WIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkType.MOBILE
                else -> NetworkType.NONE
            }
            if (type == NetworkType.NONE) {
                activeNetworks.remove(network)
            } else {
                activeNetworks[network] = type
            }
        }
        recomputeNetworkType()
    }

    private fun recomputeNetworkType() {
        val currentTypes = activeNetworks.values
        val resolved = when {
            currentTypes.contains(NetworkType.WIFI) -> NetworkType.WIFI
            currentTypes.contains(NetworkType.MOBILE) -> NetworkType.MOBILE
            else -> NetworkType.NONE
        }
        _networkType.value = resolved
    }

    companion object {
        @Volatile
        private var instance: NetworkMonitor? = null

        fun getInstance(context: Context): NetworkMonitor {
            return instance ?: synchronized(this) {
                instance ?: NetworkMonitor(context.applicationContext).also { instance = it }
            }
        }
    }
}
