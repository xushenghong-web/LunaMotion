// Kotlin guideline compliant (android-kotlin-standard)
package com.xsh.lunamotion.core.wifi
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import com.xsh.lunamotion.core.log.L
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress

/** Select the camera route, keeping cellular and other apps' default routes untouched. */
class WifiLink(context: Context) {
    private val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val selected = MutableStateFlow<Network?>(null)
    val network = selected.asStateFlow()
    private val camera = InetAddress.getByName("192.168.42.1")
    private var active: Listener? = null

    fun radioStats(): String {
        val wifi = selected.value?.let { info(it) }
        return "mhz=${wifi?.frequency} rssi=${wifi?.rssi} linkMbps=${wifi?.linkSpeed}"
    }

    /** Keep a single callback per association. Do not treat onAvailable alone as a DHCP lease. */
    suspend fun connectToCameraAp(
        ssid: String,
        password: String,
        timeoutMs: Long = JOIN_TIMEOUT_MS,
        allowExisting: Boolean = true,
    ): Network {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw WifiJoinException("camera AP join requires Android 10+")
        }
        val currentExisting = if (allowExisting) existingCamera(ssid) else null
        if (currentExisting != null && selected.value == currentExisting) {
            return currentExisting
        }
        release()
        val existing = if (allowExisting) existingCamera(ssid) else null
        val builder = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val listener = Listener(existing)
        var joined = false
        try {
            synchronized(this) {
                active = listener
                if (existing == null) {
                    val specifier = WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(password).build()
                    manager.requestNetwork(builder.setNetworkSpecifier(specifier).build(), listener)
                } else {
                    manager.registerNetworkCallback(builder.build(), listener)
                    manager.getLinkProperties(existing)?.let { listener.onLinkPropertiesChanged(existing, it) }
                }
            }
            val result = withTimeoutOrNull(timeoutMs) { listener.ready.await() }
                ?.takeIf { it == selected.value } ?: throw WifiJoinException("camera route unavailable")
            joined = true
            return result
        } finally {
            if (!joined) detach(listener)
        }
    }

    private inner class Listener(private val expected: Network?) : ConnectivityManager.NetworkCallback() {
        val ready = CompletableDeferred<Network>()
        private var address: InetAddress? = null

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            synchronized(this@WifiLink) {
                if (active !== this || (expected != null && expected != network)) return
                val local = cameraAddress(linkProperties)
                if (!ready.isCompleted && local != null) {
                    address = local
                    selected.value = network
                    ready.complete(network)
                } else if (selected.value == network && local != address) {
                    selected.value = null
                }
            }
        }

        override fun onLost(network: Network) {
            synchronized(this@WifiLink) {
                if (active === this && network == selected.value) selected.value = null
            }
        }

        override fun onUnavailable() {
            ready.completeExceptionally(WifiJoinException("camera Wi-Fi unavailable"))
        }
    }

    private fun cameraAddress(link: LinkProperties): InetAddress? {
        val route = link.routes.any { it.destination.prefixLength > 0 && it.matches(camera) }
        return if (route) {
            link.linkAddresses.firstOrNull { it.address.hostAddress?.startsWith("192.168.42.") == true }?.address
        } else {
            null
        }
    }

    private fun info(network: Network): WifiInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            manager.getNetworkCapabilities(network)?.transportInfo as? WifiInfo
        } else {
            null
        }

    @Suppress("DEPRECATION") // API 29-30 fallback. Never adopt an arbitrary Wi-Fi on a dual-STA phone.
    private fun existingCamera(ssid: String): Network? {
        val candidates = manager.allNetworks.filter { candidate ->
            manager.getNetworkCapabilities(candidate)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                manager.getLinkProperties(candidate)?.let(::cameraAddress) != null
        }
        val exact = candidates.firstOrNull { info(it)?.ssid?.removeSurrounding("\"") == ssid }
        return exact ?: candidates.singleOrNull()?.takeIf {
            wifiManager.connectionInfo?.ssid?.removeSurrounding("\"") == ssid
        }
    }

    @Synchronized
    fun release() {
        active?.let { detach(it) }
    }

    @Synchronized
    private fun detach(listener: Listener) {
        if (active !== listener) return
        active = null
        selected.value = null
        listener.ready.completeExceptionally(WifiJoinException("camera network released"))
        try {
            manager.unregisterNetworkCallback(listener)
        } catch (error: IllegalArgumentException) {
            L.d(TAG, "camera callback already released: ${error.message}")
        }
    }

    class WifiJoinException(message: String) : Exception(message)

    private companion object {
        const val TAG = "WifiLink"
        const val JOIN_TIMEOUT_MS = 90_000L
    }
}
