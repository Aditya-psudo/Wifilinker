package dev.wifilinker.net

import android.annotation.SuppressLint
import android.content.Context
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.location.LocationManagerCompat
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

data class HotspotInfo(
    val ssid: String,
    val passphrase: String
)

class WifiLink(context: Context) {

    private val appContext = context.applicationContext
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @SuppressLint("MissingPermission")
    fun startHotspot(
        onStarted: (HotspotInfo) -> Unit,
        onError: (String) -> Unit
    ) {
        stop()
        val elapsedSinceStop = SystemClock.elapsedRealtime() - lastHotspotStopMs
        val delayMs = if (lastHotspotStopMs > 0L && elapsedSinceStop < HOTSPOT_RESTART_DELAY_MS) {
            HOTSPOT_RESTART_DELAY_MS - elapsedSinceStop
        } else {
            0L
        }
        mainHandler.postDelayed({
            startHotspotInternal(onStarted, onError)
        }, delayMs)
    }

    @SuppressLint("MissingPermission")
    private fun startHotspotInternal(
        onStarted: (HotspotInfo) -> Unit,
        onError: (String) -> Unit
    ) {
        if (!isLocationEnabledForWifi()) {
            onError("Turn on device Location for Wi-Fi hotspot")
            return
        }
        try {
            wifiManager.startLocalOnlyHotspot(
                object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                        hotspotReservation = reservation
                        val info = extractHotspotInfo(reservation)
                        Log.d(TAG, "Hotspot started ssid=${info.ssid}")
                        mainHandler.post { onStarted(info) }
                    }

                    override fun onStopped() {
                        Log.d(TAG, "Hotspot stopped")
                        hotspotReservation = null
                        lastHotspotStopMs = SystemClock.elapsedRealtime()
                    }

                    override fun onFailed(reason: Int) {
                        val msg = formatHotspotError(reason)
                        Log.e(TAG, msg)
                        mainHandler.post { onError(msg) }
                    }
                },
                mainHandler
            )
        } catch (t: Throwable) {
            onError(t.message ?: "Hotspot failed")
        }
    }

    private fun formatHotspotError(reason: Int): String {
        return when (reason) {
            WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL ->
                "Hotspot failed (reason 1): no channel available"
            WifiManager.LocalOnlyHotspotCallback.ERROR_GENERIC ->
                "Hotspot failed (reason 2): enable Wi-Fi and Location"
            WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE -> {
                if (!wifiManager.isWifiEnabled) {
                    "Hotspot failed (reason 3): turn Wi-Fi ON, or use 'Use current Wi-Fi'"
                } else {
                    "Hotspot failed (reason 3): turn Mobile Hotspot OFF, or use 'Use current Wi-Fi'"
                }
            }
            WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED ->
                "Hotspot failed (reason 4): hotspot disallowed"
            else -> "Hotspot failed (reason=$reason)"
        }
    }

    @Suppress("DEPRECATION")
    private fun extractHotspotInfo(
        reservation: WifiManager.LocalOnlyHotspotReservation
    ): HotspotInfo {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val cfg = reservation.softApConfiguration
            val ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cfg.wifiSsid?.bytes?.takeIf { it.isNotEmpty() }?.decodeToString()
                    ?: cfg.ssid.orEmpty() // VERIFY
            } else {
                cfg.ssid.orEmpty()
            }
            HotspotInfo(
                ssid = ssid.removeSurrounding("\""),
                passphrase = cfg.passphrase.orEmpty()
            )
        } else {
            val cfg = reservation.wifiConfiguration
            HotspotInfo(
                ssid = cfg?.SSID?.removeSurrounding("\"").orEmpty(),
                passphrase = cfg?.preSharedKey?.removeSurrounding("\"").orEmpty()
            )
        }
    }

    fun joinHotspot(
        ssid: String,
        passphrase: String,
        socket: DatagramSocket,
        onSocketBound: (() -> Unit)? = null,
        onConnected: (hostIp: String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            onError("Hotspot join requires API 29+ or manual host IP")
            return
        }
        if (!isLocationEnabledForWifi()) {
            onError("Turn on device Location to join hotspot")
            return
        }
        stop()

        val request = try {
            val builder = WifiNetworkSpecifier.Builder().setSsid(ssid)
            if (passphrase.isNotEmpty()) {
                builder.setWpa2Passphrase(passphrase)
            }
            val specifier = builder.build()
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) // VERIFY
                .setNetworkSpecifier(specifier)
                .build()
        } catch (t: Throwable) {
            Log.e(TAG, "Invalid hotspot specifier", t)
            onError(t.message ?: "Invalid SSID or passphrase")
            return
        }

        var bound = false
        var reportedIp: String? = null

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.d(TAG, "joinHotspot onAvailable network=$network")
                try {
                    network.bindSocket(socket)
                    onSocketBound?.invoke()
                    bound = true
                } catch (t: Throwable) {
                    Log.e(TAG, "Socket bind failed", t)
                    mainHandler.post { onError("Socket bind failed: ${t.message}") }
                    return
                }
                val lp = connectivityManager.getLinkProperties(network)
                val gw = lp?.let { findGatewayIpv4(it) }
                Log.d(TAG, "joinHotspot onAvailable gw=$gw lp=$lp")
                if (gw != null && reportedIp == null) {
                    reportedIp = gw
                    mainHandler.post { onConnected(gw) }
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                if (!bound) {
                    try {
                        network.bindSocket(socket)
                        onSocketBound?.invoke()
                        bound = true
                    } catch (t: Throwable) {
                        Log.e(TAG, "Socket bind failed onLinkPropertiesChanged", t)
                        return
                    }
                }
                val gw = findGatewayIpv4(linkProperties)
                Log.d(TAG, "joinHotspot onLinkPropertiesChanged gw=$gw")
                if (gw != null && gw != reportedIp) {
                    reportedIp = gw
                    mainHandler.post { onConnected(gw) }
                }
            }

            override fun onUnavailable() {
                Log.e(TAG, "joinHotspot onUnavailable")
                mainHandler.post { onError("Hotspot connection unavailable") }
            }

            override fun onLost(network: Network) {
                Log.e(TAG, "joinHotspot onLost")
                mainHandler.post { onError("Hotspot connection lost") }
            }
        }

        networkCallback = callback
        try {
            connectivityManager.requestNetwork(request, callback, JOIN_TIMEOUT_MS) // VERIFY
        } catch (t: Throwable) {
            networkCallback = null
            Log.e(TAG, "requestNetwork failed", t)
            onError(t.message ?: "requestNetwork failed")
        }
    }

    fun getCurrentWifiIp(): String? {
        val network = connectivityManager.activeNetwork
        if (network != null) {
            val caps = connectivityManager.getNetworkCapabilities(network)
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                val lp = connectivityManager.getLinkProperties(network)
                val ip = lp?.linkAddresses
                    ?.map { it.address }
                    ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                    ?.hostAddress
                if (ip != null) return ip
            }
        }
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { iface ->
                    iface.isUp &&
                        !iface.isLoopback &&
                        !iface.name.startsWith("tun") &&
                        !iface.name.startsWith("rmnet") &&
                        !iface.name.startsWith("ccmni") &&
                        !iface.name.startsWith("dummy")
                }
            val preferred = ifaces.sortedBy { iface ->
                when {
                    iface.name.startsWith("swlan") || iface.name.startsWith("ap") -> 0
                    iface.name.startsWith("wlan") -> 1
                    else -> 2
                }
            }
            preferred
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull {
                    it is Inet4Address &&
                        !it.isLoopbackAddress &&
                        it.isSiteLocalAddress &&
                        it.hostAddress?.startsWith("10.77.0.") == false
                }
                ?.hostAddress
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun findGatewayIpv4(lp: LinkProperties): String? {
        // The hotspot's DHCP server is the host phone (Android 11+).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val dhcp = lp.dhcpServerAddress
            if (dhcp is Inet4Address && !dhcp.isAnyLocalAddress && !dhcp.isLoopbackAddress) {
                return dhcp.hostAddress
            }
        }
        // Skip 0.0.0.0, which on-link routes report as their "gateway".
        val routeGw = lp.routes
            .mapNotNull { it.gateway }
            .firstOrNull { it is Inet4Address && !it.isAnyLocalAddress && !it.isLoopbackAddress }
            ?.hostAddress
        if (routeGw != null) return routeGw

        val dhcpGw = wifiManager.dhcpInfo?.gateway ?: 0
        if (dhcpGw != 0) {
            val bytes = byteArrayOf(
                (dhcpGw and 0xFF).toByte(),
                ((dhcpGw ushr 8) and 0xFF).toByte(),
                ((dhcpGw ushr 16) and 0xFF).toByte(),
                ((dhcpGw ushr 24) and 0xFF).toByte()
            )
            return runCatching { InetAddress.getByAddress(bytes).hostAddress }.getOrNull()
        }

        val localV4 = lp.linkAddresses
            .map { it.address }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.address
        if (localV4 != null && localV4.size == 4) {
            val guess = localV4.copyOf().apply { this[3] = 1 }
            return runCatching { InetAddress.getByAddress(guess).hostAddress }.getOrNull()
        }
        return null
    }

    private fun isLocationEnabledForWifi(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return true
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return true
        return LocationManagerCompat.isLocationEnabled(lm)
    }

    /** Keeps traffic on Wi-Fi even when mobile data is the default network. */
    @Suppress("DEPRECATION")
    fun bindToCurrentWifi(socket: DatagramSocket): Boolean {
        val wifi = connectivityManager.allNetworks.firstOrNull {
            val caps = connectivityManager.getNetworkCapabilities(it)
            caps != null &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } ?: return false
        return runCatching { wifi.bindSocket(socket) }.isSuccess
    }

    fun stop() {
        mainHandler.removeCallbacksAndMessages(null)
        hotspotReservation?.let {
            try {
                it.close()
                lastHotspotStopMs = SystemClock.elapsedRealtime()
            } catch (_: Throwable) {
            }
        }
        hotspotReservation = null

        networkCallback?.let {
            try {
                connectivityManager.unregisterNetworkCallback(it)
            } catch (_: Throwable) {
            }
        }
        networkCallback = null
    }

    companion object {
        private const val TAG = "WifiLink"
        private const val HOTSPOT_RESTART_DELAY_MS = 500L
        private const val JOIN_TIMEOUT_MS = 30_000

        @Volatile
        private var lastHotspotStopMs = 0L
    }
}
