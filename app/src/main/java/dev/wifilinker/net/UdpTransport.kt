package dev.wifilinker.net

import android.util.Log
import dev.wifilinker.core.Transport
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.Executors

class UdpTransport(
    val port: Int = PORT
) : Transport {

    val socket: DatagramSocket = DatagramSocket(null).apply {
        reuseAddress = true
        bind(InetSocketAddress(this@UdpTransport.port))
    }

    @Volatile
    override var onReceive: ((bytes: ByteArray, address: String) -> Unit)? = null

    @Volatile
    private var running = true

    private val sendExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "UdpTransport-Tx").apply { isDaemon = true }
    }

    private val rxThread = Thread({
        val buf = ByteArray(MAX_PACKET_SIZE)
        val packet = DatagramPacket(buf, buf.size)
        while (running && !socket.isClosed) {
            try {
                packet.length = buf.size
                socket.receive(packet)
                val data = buf.copyOf(packet.length)
                val host = packet.address.hostAddress ?: continue
                val from = "$host:${packet.port}"
                onReceive?.invoke(data, from)
            } catch (_: SocketException) {
                if (!running) break
            } catch (_: Throwable) {
                if (!running) break
            }
        }
    }, "UdpTransport-Rx").apply {
        isDaemon = true
        start()
    }

    override fun send(bytes: ByteArray, address: String) {
        if (!running || socket.isClosed) return
        val copy = bytes.copyOf()
        sendExecutor.execute {
            if (!running || socket.isClosed) return@execute
            try {
                val (host, targetPort) = parseAddress(address)
                val inetAddress = InetAddress.getByName(host)
                val datagram = DatagramPacket(copy, copy.size, inetAddress, targetPort)
                socket.send(datagram)
            } catch (t: Throwable) {
                Log.e(TAG, "UDP send failed to $address: ${t.message}")
            }
        }
    }

    override fun close() {
        running = false
        try {
            socket.close()
        } catch (_: Throwable) {
        }
        sendExecutor.shutdownNow()
        rxThread.interrupt()
    }

    private fun parseAddress(address: String): Pair<String, Int> {
        val idx = address.lastIndexOf(':')
        if (idx <= 0 || idx == address.length - 1) {
            return address to port
        }
        val host = address.substring(0, idx)
        val parsedPort = address.substring(idx + 1).toIntOrNull() ?: port
        return host to parsedPort
    }

    companion object {
        private const val TAG = "UdpTransport"
        const val PORT = 47800
        private const val MAX_PACKET_SIZE = 4096
    }
}
