package dev.wifilinker.net

import android.content.Context
import android.util.Log
import dev.wifilinker.core.Crypto
import dev.wifilinker.core.Packet
import dev.wifilinker.core.PacketType
import dev.wifilinker.core.Peer
import dev.wifilinker.core.Router
import dev.wifilinker.core.Transport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

data class PeerStatus(
    val nodeId: Int,
    val octet: Int,
    val address: String,
    val rttMs: Long?
)

data class SessionState(
    val running: Boolean = false,
    val selfNodeId: Int = 0,
    val selfOctet: Int? = null,
    val peers: List<PeerStatus> = emptyList(),
    val status: String = "Idle"
)

class Session(
    context: Context,
    private val transport: Transport,
    private val isHost: Boolean,
    private val roomCode: String,
    private val hostAddress: String? = null
) {
    private data class TrackedPeer(
        val nodeId: Int,
        val octet: Int,
        var address: String,
        var lastSeenMs: Long,
        var rttMs: Long? = null
    )

    val selfNodeId: Int = loadOrCreateNodeId(context.applicationContext)
    val router = Router(selfId = selfNodeId, isHost = isHost)

    @Volatile
    var onDataReceived: ((ByteArray) -> Unit)? = null

    @Volatile
    var onWelcomed: ((Int) -> Unit)? = null

    private val lock = Any()
    private val packetIdGen = AtomicInteger(1)
    private val peers = LinkedHashMap<Int, TrackedPeer>()

    @Volatile
    private var key: SecretKeySpec? = null

    @Volatile
    private var selfOctet: Int? = if (isHost) 1 else null

    @Volatile
    private var welcomed = isHost

    @Volatile
    private var closed = false

    private var scheduler: ScheduledExecutorService? = null

    private val _state = MutableStateFlow(
        SessionState(
            running = false,
            selfNodeId = selfNodeId,
            selfOctet = selfOctet,
            status = "Starting"
        )
    )
    val state: StateFlow<SessionState> = _state.asStateFlow()

    fun start() {
        transport.onReceive = { bytes, from -> handleRaw(bytes, from) }
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "Session-Loop").apply { isDaemon = true }
        }
        scheduler = exec
        exec.execute {
            try {
                key = Crypto.deriveKey(roomCode, ROOM_ID)
                if (closed) return@execute
                publishState(
                    running = true,
                    status = if (isHost) "Hosting on 10.77.0.1" else "Connecting to ${hostAddress.orEmpty()}"
                )
                exec.scheduleWithFixedDelay({ tickHello() }, 0L, HELLO_INTERVAL_MS, TimeUnit.MILLISECONDS)
                exec.scheduleWithFixedDelay({ tickKeepAlive() }, PING_INTERVAL_MS, PING_INTERVAL_MS, TimeUnit.MILLISECONDS)
            } catch (t: Throwable) {
                publishState(running = false, status = "Crypto error: ${t.message}")
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        val k = key
        if (k != null) {
            synchronized(lock) {
                for (peer in peers.values) {
                    sendControl(k, PacketType.BYE, peer.nodeId, peer.address, ByteArray(0))
                }
            }
        }
        transport.onReceive = null
        scheduler?.shutdownNow()
        scheduler = null
        publishState(running = false, status = "Stopped")
    }

    private fun tickHello() {
        if (closed || isHost || welcomed) return
        val k = key ?: return
        val target = hostAddress ?: return
        val payload = ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN)
            .putInt(selfNodeId)
            .put(Packet.PROTOCOL_VERSION.toByte())
            .array()
        sendControl(k, PacketType.HELLO, 0, target, payload)
        Log.d(TAG, "Sent HELLO to $target")
    }

    private fun tickKeepAlive() {
        if (closed) return
        val k = key ?: return
        val nowMs = System.currentTimeMillis()
        val nowNs = System.nanoTime()
        val pingPayload = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(nowNs).array()

        var droppedAny = false
        val toPing: List<TrackedPeer>
        synchronized(lock) {
            val expired = peers.values.filter { nowMs - it.lastSeenMs > PEER_TIMEOUT_MS }.map { it.nodeId }
            for (id in expired) {
                peers.remove(id)
                droppedAny = true
            }
            if (droppedAny) {
                syncRouterLocked()
            }
            toPing = peers.values.toList()
            // Client lost the host: go back to sending HELLO.
            if (!isHost && droppedAny && peers.isEmpty()) {
                welcomed = false
            }
        }

        if (droppedAny && isHost) {
            broadcastPeers(k)
        }
        if (droppedAny) {
            publishState(running = true, status = currentStatus())
        }

        for (peer in toPing) {
            sendControl(k, PacketType.PING, peer.nodeId, peer.address, pingPayload)
        }
    }

    private fun handleRaw(bytes: ByteArray, from: String) {
        if (closed) return
        val k = key ?: return
        val packet = Packet.decode(bytes) ?: return
        if (packet.roomId != ROOM_ID) return
        val plaintext = Crypto.open(k, packet) ?: return

        val route = router.routeIncomingPacket(packet)
        val forward = route.forwardPacket
        if (forward != null && route.addresses.isNotEmpty()) {
            val encoded = forward.encode()
            for (addr in route.addresses) {
                transport.send(encoded, addr)
            }
        }

        if (packet.src == selfNodeId) return

        val nowMs = System.currentTimeMillis()
        when (packet.type) {
            PacketType.HELLO -> if (isHost) handleHello(k, packet.src, plaintext, from, nowMs)
            PacketType.WELCOME -> if (!isHost) handleWelcome(plaintext, from, nowMs)
            PacketType.PEERS -> if (!isHost) handlePeers(plaintext, from, nowMs)
            PacketType.PING -> handlePing(k, packet.src, plaintext, from, nowMs)
            PacketType.PONG -> handlePong(packet.src, plaintext, from, nowMs)
            PacketType.BYE -> handleBye(k, packet.src)
            PacketType.DATA -> {
                touchPeer(packet.src, from, nowMs)
                if (route.deliverLocally) {
                    onDataReceived?.invoke(plaintext)
                }
            }
        }
    }

    fun sendIpPacket(buf: ByteArray, length: Int) {
        if (closed || length < 20) return
        val k = key ?: return
        val route = synchronized(lock) { router.routeOutgoingIp(buf) }
        if (route.addresses.isEmpty()) return
        val packet = Crypto.seal(
            key = k,
            type = PacketType.DATA,
            ttl = DEFAULT_TTL,
            roomId = ROOM_ID,
            src = selfNodeId,
            dst = route.dstNodeId,
            packetId = packetIdGen.getAndIncrement(),
            plaintext = buf,
            offset = 0,
            length = length
        )
        val encoded = packet.encode()
        for (addr in route.addresses) {
            transport.send(encoded, addr)
        }
    }

    private fun handleHello(
        k: SecretKeySpec,
        src: Int,
        payload: ByteArray,
        from: String,
        nowMs: Long
    ) {
        if (payload.size < 5) return
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val nodeId = buf.int
        val version = buf.get().toInt() and 0xFF
        if (nodeId != src || version != Packet.PROTOCOL_VERSION) return

        val assignedOctet: Int
        val peerEntries: List<Pair<Int, Int>>
        val otherTargets: List<TrackedPeer>
        synchronized(lock) {
            val existing = peers[nodeId]
            assignedOctet = if (existing != null) {
                existing.address = from
                existing.lastSeenMs = nowMs
                existing.octet
            } else {
                val used = peers.values.map { it.octet }.toSet()
                val free = (2..4).firstOrNull { it !in used } ?: return
                peers[nodeId] = TrackedPeer(nodeId, free, from, nowMs)
                free
            }
            syncRouterLocked()
            peerEntries = buildPeerEntriesLocked()
            otherTargets = peers.values.filter { it.nodeId != nodeId }.toList()
        }

        val welcomeBuf = ByteBuffer.allocate(6 + peerEntries.size * 5).order(ByteOrder.BIG_ENDIAN)
        welcomeBuf.put(assignedOctet.toByte())
        welcomeBuf.putInt(selfNodeId)
        welcomeBuf.put(peerEntries.size.toByte())
        for ((id, oct) in peerEntries) {
            welcomeBuf.putInt(id)
            welcomeBuf.put(oct.toByte())
        }
        sendControl(k, PacketType.WELCOME, nodeId, from, welcomeBuf.array())

        if (otherTargets.isNotEmpty()) {
            val peersPayload = encodePeerEntries(peerEntries)
            for (other in otherTargets) {
                sendControl(k, PacketType.PEERS, other.nodeId, other.address, peersPayload)
            }
        }
        publishState(running = true, status = currentStatus())
    }

    private fun handleWelcome(payload: ByteArray, from: String, nowMs: Long) {
        if (payload.size < 6) return
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val assigned = buf.get().toInt() and 0xFF
        val hostId = buf.int
        val count = buf.get().toInt() and 0xFF
        if (payload.size < 6 + count * 5) return

        val hostAddr = hostAddress ?: from
        synchronized(lock) {
            selfOctet = assigned
            welcomed = true
            val previousRtts = peers.mapValues { it.value.rttMs }
            peers.clear()
            repeat(count) {
                val id = buf.int
                val oct = buf.get().toInt() and 0xFF
                if (id != selfNodeId) {
                    peers[id] = TrackedPeer(
                        nodeId = id,
                        octet = oct,
                        address = hostAddr,
                        lastSeenMs = nowMs,
                        rttMs = previousRtts[id]
                    )
                }
            }
            if (hostId !in peers && hostId != selfNodeId) {
                peers[hostId] = TrackedPeer(hostId, 1, hostAddr, nowMs, previousRtts[hostId])
            }
            syncRouterLocked()
        }
        publishState(running = true, status = "Connected as 10.77.0.$assigned")
        Log.d(TAG, "Received WELCOME octet=$assigned host=$hostId")
        onWelcomed?.invoke(assigned)
    }

    private fun handlePeers(payload: ByteArray, from: String, nowMs: Long) {
        if (payload.isEmpty()) return
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val count = buf.get().toInt() and 0xFF
        if (payload.size < 1 + count * 5) return

        val hostAddr = hostAddress ?: from
        synchronized(lock) {
            val previous = peers.toMap()
            peers.clear()
            repeat(count) {
                val id = buf.int
                val oct = buf.get().toInt() and 0xFF
                if (id != selfNodeId) {
                    val old = previous[id]
                    peers[id] = TrackedPeer(
                        nodeId = id,
                        octet = oct,
                        address = old?.address ?: hostAddr,
                        lastSeenMs = if (old != null) old.lastSeenMs else nowMs,
                        rttMs = old?.rttMs
                    )
                }
            }
            syncRouterLocked()
        }
        publishState(running = true, status = currentStatus())
    }

    private fun handlePing(
        k: SecretKeySpec,
        src: Int,
        payload: ByteArray,
        from: String,
        nowMs: Long
    ) {
        touchPeer(src, from, nowMs)
        sendControl(k, PacketType.PONG, src, from, payload)
    }

    private fun handlePong(src: Int, payload: ByteArray, from: String, nowMs: Long) {
        val rtt = if (payload.size >= 8) {
            val sentNs = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).long
            ((System.nanoTime() - sentNs) / 1_000_000L).coerceAtLeast(0L)
        } else {
            null
        }
        synchronized(lock) {
            val peer = peers[src]
            if (peer != null) {
                peer.lastSeenMs = nowMs
                peer.address = from
                if (rtt != null) peer.rttMs = rtt
            }
        }
        publishState(running = true, status = currentStatus())
    }

    private fun handleBye(k: SecretKeySpec, src: Int) {
        val removed: Boolean
        synchronized(lock) {
            removed = peers.remove(src) != null
            if (removed) syncRouterLocked()
        }
        if (removed) {
            if (isHost) broadcastPeers(k)
            publishState(running = true, status = currentStatus())
        }
    }

    private fun touchPeer(src: Int, from: String, nowMs: Long) {
        synchronized(lock) {
            val peer = peers[src] ?: return
            peer.lastSeenMs = nowMs
            peer.address = from
        }
    }

    private fun broadcastPeers(k: SecretKeySpec) {
        val entries: List<Pair<Int, Int>>
        val targets: List<TrackedPeer>
        synchronized(lock) {
            entries = buildPeerEntriesLocked()
            targets = peers.values.toList()
        }
        val payload = encodePeerEntries(entries)
        for (peer in targets) {
            sendControl(k, PacketType.PEERS, peer.nodeId, peer.address, payload)
        }
    }

    private fun buildPeerEntriesLocked(): List<Pair<Int, Int>> {
        val list = ArrayList<Pair<Int, Int>>(peers.size + 1)
        list.add(selfNodeId to (selfOctet ?: 1))
        for (p in peers.values) {
            list.add(p.nodeId to p.octet)
        }
        return list
    }

    private fun encodePeerEntries(entries: List<Pair<Int, Int>>): ByteArray {
        val buf = ByteBuffer.allocate(1 + entries.size * 5).order(ByteOrder.BIG_ENDIAN)
        buf.put(entries.size.toByte())
        for ((id, oct) in entries) {
            buf.putInt(id)
            buf.put(oct.toByte())
        }
        return buf.array()
    }

    private fun syncRouterLocked() {
        router.setPeers(peers.values.map { Peer(it.nodeId, it.octet, it.address) })
    }

    private fun sendControl(
        k: SecretKeySpec,
        type: PacketType,
        dst: Int,
        address: String,
        payload: ByteArray
    ) {
        val packet = Crypto.seal(
            key = k,
            type = type,
            ttl = DEFAULT_TTL,
            roomId = ROOM_ID,
            src = selfNodeId,
            dst = dst,
            packetId = packetIdGen.getAndIncrement(),
            plaintext = payload
        )
        transport.send(packet.encode(), address)
    }

    private fun currentStatus(): String {
        val count = synchronized(lock) { peers.size }
        return if (isHost) {
            "Hosting 10.77.0.1 ($count peers)"
        } else if (welcomed) {
            "Connected as 10.77.0.${selfOctet ?: "?"}"
        } else {
            "Connecting to ${hostAddress.orEmpty()}"
        }
    }

    private fun publishState(running: Boolean, status: String) {
        val snapshot = synchronized(lock) {
            peers.values.map { PeerStatus(it.nodeId, it.octet, it.address, it.rttMs) }
        }
        _state.value = SessionState(
            running = running,
            selfNodeId = selfNodeId,
            selfOctet = selfOctet,
            peers = snapshot,
            status = status
        )
    }

    companion object {
        private const val TAG = "Session"
        const val ROOM_ID = 1
        private const val DEFAULT_TTL = 4
        private const val HELLO_INTERVAL_MS = 1000L
        private const val PING_INTERVAL_MS = 2000L
        private const val PEER_TIMEOUT_MS = 10_000L
        private const val PREFS_NAME = "wifilinker_prefs"
        private const val KEY_NODE_ID = "node_id"

        fun loadOrCreateNodeId(context: Context): Int {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val saved = prefs.getInt(KEY_NODE_ID, 0)
            if (saved > 0) return saved
            val generated = Random.nextInt(1, Int.MAX_VALUE)
            prefs.edit().putInt(KEY_NODE_ID, generated).apply()
            return generated
        }
    }
}
