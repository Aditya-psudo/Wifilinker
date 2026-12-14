package dev.wifilinker.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import dev.wifilinker.net.PeerStatus
import dev.wifilinker.net.Session
import dev.wifilinker.net.UdpTransport
import dev.wifilinker.net.WifiLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.Executors

data class VpnUiState(
    val running: Boolean = false,
    val status: String = "Idle",
    val selfOctet: Int? = null,
    val ssid: String = "",
    val passphrase: String = "",
    val hostIp: String = "",
    val peers: List<PeerStatus> = emptyList()
)

class LinkerVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val serviceExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "LinkerVpn-Worker").apply { isDaemon = true }
    }
    private val tunWriteLock = Any()

    private var wifiLink: WifiLink? = null
    private var transport: UdpTransport? = null
    private var session: Session? = null
    private var sessionCollectJob: Job? = null

    private var tunFd: ParcelFileDescriptor? = null
    private var tunIn: FileInputStream? = null
    private var tunOut: FileOutputStream? = null
    private var tunReaderThread: Thread? = null

    @Volatile
    private var stopping = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                serviceExecutor.execute {
                    stopVpn()
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                startInForeground()
                val isHost = intent.getBooleanExtra(EXTRA_IS_HOST, true)
                val useCurrentWifi = intent.getBooleanExtra(EXTRA_USE_CURRENT_WIFI, false)
                val roomCode = intent.getStringExtra(EXTRA_ROOM_CODE).orEmpty()
                val ssid = intent.getStringExtra(EXTRA_SSID).orEmpty()
                val passphrase = intent.getStringExtra(EXTRA_PASSPHRASE).orEmpty()
                val hostIp = intent.getStringExtra(EXTRA_HOST_IP).orEmpty()
                serviceExecutor.execute {
                    beginVpn(isHost, useCurrentWifi, roomCode, ssid, passphrase, hostIp)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "WiFi Linker VPN",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("WiFi Linker")
            .setContentText("Virtual LAN active")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE // VERIFY
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun beginVpn(
        isHost: Boolean,
        useCurrentWifi: Boolean,
        roomCode: String,
        ssid: String,
        passphrase: String,
        manualHostIp: String
    ) {
        cleanupResources()
        stopping = false

        val link = WifiLink(this).also { wifiLink = it }
        val udp = try {
            UdpTransport().also { transport = it }
        } catch (t: Throwable) {
            stopVpn("UDP bind failed: ${t.message}")
            stopSelf()
            return
        }
        protect(udp.socket)

        if (isHost) {
            if (useCurrentWifi) {
                val ip = link.getCurrentWifiIp().orEmpty()
                Log.d(TAG, "Host using current Wi-Fi ip=$ip")
                _state.value = VpnUiState(
                    running = true,
                    status = if (ip.isNotEmpty()) "Current Wi-Fi IP: $ip" else "Hosting on current Wi-Fi",
                    hostIp = ip
                )
                startSessionAndTun(udp, isHost = true, roomCode = roomCode, hostIp = null)
            } else {
                _state.value = VpnUiState(running = true, status = "Starting hotspot...")
                link.startHotspot(
                    onStarted = { info ->
                        serviceExecutor.execute {
                            if (stopping) return@execute
                            _state.value = _state.value.copy(
                                ssid = info.ssid,
                                passphrase = info.passphrase
                            )
                            startSessionAndTun(udp, isHost = true, roomCode = roomCode, hostIp = null)
                        }
                    },
                    onError = { err ->
                        serviceExecutor.execute {
                            stopVpn(err)
                            stopSelf()
                        }
                    }
                )
            }
        } else {
            val needsManualIp = useCurrentWifi || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
            if (needsManualIp) {
                link.bindToCurrentWifi(udp.socket)
                protect(udp.socket)
                _state.value = VpnUiState(
                    running = true,
                    status = "Connecting to $manualHostIp",
                    hostIp = manualHostIp
                )
                startSessionAndTun(udp, isHost = false, roomCode = roomCode, hostIp = manualHostIp)
            } else {
                _state.value = VpnUiState(
                    running = true,
                    status = "Joining hotspot...",
                    ssid = ssid,
                    passphrase = passphrase
                )
                link.joinHotspot(
                    ssid = ssid,
                    passphrase = passphrase,
                    socket = udp.socket,
                    onSocketBound = { protect(udp.socket) },
                    onConnected = { gwIp ->
                        serviceExecutor.execute {
                            if (stopping || session != null) return@execute
                            _state.value = _state.value.copy(hostIp = gwIp)
                            startSessionAndTun(udp, isHost = false, roomCode = roomCode, hostIp = gwIp)
                        }
                    },
                    onError = { err ->
                        serviceExecutor.execute {
                            stopVpn(err)
                            stopSelf()
                        }
                    }
                )
            }
        }
    }

    private fun startSessionAndTun(
        udp: UdpTransport,
        isHost: Boolean,
        roomCode: String,
        hostIp: String?
    ) {
        val hostAddr = hostIp?.let { "$it:${UdpTransport.PORT}" }
        val s = Session(
            context = this,
            transport = udp,
            isHost = isHost,
            roomCode = roomCode,
            hostAddress = hostAddr
        )
        session = s

        s.onDataReceived = { ipBytes ->
            val out = tunOut
            if (out != null && !stopping) {
                synchronized(tunWriteLock) {
                    try {
                        out.write(ipBytes)
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        s.onWelcomed = { octet ->
            if (!stopping && tunFd == null) {
                establishTun(octet, s)
            }
        }

        sessionCollectJob = serviceScope.launch {
            s.state.collect { ss ->
                _state.value = _state.value.copy(
                    running = ss.running || (ss.status == "Starting" && _state.value.running),
                    status = ss.status,
                    selfOctet = ss.selfOctet,
                    peers = ss.peers
                )
            }
        }

        s.start()
        if (isHost) {
            establishTun(1, s)
        }
    }

    private fun establishTun(octet: Int, activeSession: Session) {
        val pfd = try {
            Builder()
                .setSession("WiFi Linker")
                .addAddress("10.77.0.$octet", 24)
                .addRoute("10.77.0.0", 24)
                .setMtu(TUN_MTU)
                .setBlocking(true)
                .establish()
        } catch (t: Throwable) {
            stopVpn("VPN establish failed: ${t.message}")
            stopSelf()
            return
        }
        if (pfd == null) {
            stopVpn("VPN permission missing")
            stopSelf()
            return
        }

        tunFd = pfd
        val input = FileInputStream(pfd.fileDescriptor)
        tunIn = input
        tunOut = FileOutputStream(pfd.fileDescriptor)

        tunReaderThread = Thread({
            val buf = ByteArray(TUN_READ_BUFFER_SIZE)
            while (!stopping && !Thread.currentThread().isInterrupted) {
                try {
                    val n = input.read(buf)
                    if (n > 0) {
                        activeSession.sendIpPacket(buf, n)
                    } else if (n < 0) {
                        break
                    }
                } catch (_: Throwable) {
                    if (stopping) break
                }
            }
        }, "VpnTun-Reader").apply {
            isDaemon = true
            start()
        }
    }

    private fun cleanupResources() {
        stopping = true
        sessionCollectJob?.cancel()
        sessionCollectJob = null
        tunReaderThread?.interrupt()
        tunReaderThread = null
        synchronized(tunWriteLock) {
            try {
                tunOut?.close()
            } catch (_: Throwable) {
            }
            tunOut = null
        }
        try {
            tunIn?.close()
        } catch (_: Throwable) {
        }
        tunIn = null
        try {
            tunFd?.close()
        } catch (_: Throwable) {
        }
        tunFd = null
        session?.close()
        session = null
        transport?.close()
        transport = null
        wifiLink?.stop()
        wifiLink = null
    }

    private fun stopVpn(status: String = "Idle") {
        cleanupResources()
        _state.value = VpnUiState(running = false, status = status)
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onRevoke() {
        serviceExecutor.execute {
            stopVpn()
            stopSelf()
        }
        super.onRevoke()
    }

    override fun onDestroy() {
        cleanupResources()
        _state.value = _state.value.copy(running = false)
        serviceExecutor.shutdownNow()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "LinkerVpnService"
        const val ACTION_START = "dev.wifilinker.vpn.START"
        const val ACTION_STOP = "dev.wifilinker.vpn.STOP"
        const val EXTRA_IS_HOST = "is_host"
        const val EXTRA_USE_CURRENT_WIFI = "use_current_wifi"
        const val EXTRA_ROOM_CODE = "room_code"
        const val EXTRA_SSID = "ssid"
        const val EXTRA_PASSPHRASE = "passphrase"
        const val EXTRA_HOST_IP = "host_ip"

        private const val CHANNEL_ID = "wifilinker_vpn"
        private const val NOTIFICATION_ID = 1001
        private const val TUN_MTU = 1300
        private const val TUN_READ_BUFFER_SIZE = 1500

        private val _state = MutableStateFlow(VpnUiState())
        val state: StateFlow<VpnUiState> = _state.asStateFlow()
    }
}
