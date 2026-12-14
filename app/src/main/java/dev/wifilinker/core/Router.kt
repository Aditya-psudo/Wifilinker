package dev.wifilinker.core

data class Peer(
    val nodeId: Int,
    val virtualIpLastOctet: Int,
    val address: String
)

data class OutgoingRoute(
    val dstNodeId: Int,
    val addresses: List<String>,
    val deliverLocally: Boolean
)

data class IncomingRoute(
    val addresses: List<String>,
    val deliverLocally: Boolean,
    val forwardPacket: Packet? = null
)

class Router(
    val selfId: Int,
    val isHost: Boolean
) {
    private val peersById = LinkedHashMap<Int, Peer>()
    private val peersByOctet = LinkedHashMap<Int, Peer>()
    private val seenOrder = ArrayDeque<Long>(MAX_SEEN_PACKETS)
    private val seenSet = HashSet<Long>(MAX_SEEN_PACKETS * 2)

    fun setPeers(peers: Collection<Peer>) {
        peersById.clear()
        peersByOctet.clear()
        for (peer in peers) {
            peersById[peer.nodeId] = peer
            peersByOctet[peer.virtualIpLastOctet] = peer
        }
    }

    fun addPeer(peer: Peer) {
        peersById[peer.nodeId] = peer
        peersByOctet[peer.virtualIpLastOctet] = peer
    }

    fun removePeer(nodeId: Int) {
        val removed = peersById.remove(nodeId) ?: return
        peersByOctet.remove(removed.virtualIpLastOctet)
    }

    fun getPeers(): List<Peer> = peersById.values.toList()

    fun routeOutgoingIp(ipPacket: ByteArray): OutgoingRoute {
        if (ipPacket.size < MIN_IPV4_HEADER_SIZE) {
            return OutgoingRoute(Packet.BROADCAST_DST, emptyList(), deliverLocally = false)
        }
        val version = (ipPacket[0].toInt() ushr 4) and 0x0F
        if (version != 4) {
            return OutgoingRoute(Packet.BROADCAST_DST, emptyList(), deliverLocally = false)
        }
        val d0 = ipPacket[16].toInt() and 0xFF
        val d1 = ipPacket[17].toInt() and 0xFF
        val d2 = ipPacket[18].toInt() and 0xFF
        val d3 = ipPacket[19].toInt() and 0xFF

        if (isBroadcastOrMulticast(d0, d1, d2, d3)) {
            val addresses = peersById.values
                .filter { it.nodeId != selfId }
                .map { it.address }
            return OutgoingRoute(
                dstNodeId = Packet.BROADCAST_DST,
                addresses = addresses,
                deliverLocally = false
            )
        }

        if (d0 == SUBNET_A && d1 == SUBNET_B && d2 == SUBNET_C) {
            val peer = peersByOctet[d3]
            if (peer != null && peer.nodeId != selfId) {
                return OutgoingRoute(
                    dstNodeId = peer.nodeId,
                    addresses = listOf(peer.address),
                    deliverLocally = false
                )
            }
        }

        return OutgoingRoute(Packet.BROADCAST_DST, emptyList(), deliverLocally = false)
    }

    fun routeIncomingPacket(packet: Packet): IncomingRoute {
        if (packet.ttl <= 0 || packet.src == selfId) {
            return IncomingRoute(emptyList(), deliverLocally = false, forwardPacket = null)
        }

        if (!markSeen(packet.src, packet.packetId)) {
            return IncomingRoute(emptyList(), deliverLocally = false, forwardPacket = null)
        }

        val deliverLocally = packet.dst == selfId || packet.dst == Packet.BROADCAST_DST

        if (!isHost || packet.ttl <= 1) {
            return IncomingRoute(emptyList(), deliverLocally = deliverLocally, forwardPacket = null)
        }

        val forwardAddresses = when (packet.dst) {
            Packet.BROADCAST_DST -> peersById.values
                .filter { it.nodeId != selfId && it.nodeId != packet.src }
                .map { it.address }
            selfId -> emptyList()
            else -> {
                val target = peersById[packet.dst]
                if (target != null && target.nodeId != selfId && target.nodeId != packet.src) {
                    listOf(target.address)
                } else {
                    emptyList()
                }
            }
        }

        val forwardPacket = if (forwardAddresses.isNotEmpty()) {
            packet.withTtl(packet.ttl - 1)
        } else {
            null
        }

        return IncomingRoute(
            addresses = forwardAddresses,
            deliverLocally = deliverLocally,
            forwardPacket = forwardPacket
        )
    }

    private fun markSeen(src: Int, packetId: Int): Boolean {
        val key = (src.toLong() shl 32) or (packetId.toLong() and 0xFFFFFFFFL)
        if (!seenSet.add(key)) {
            return false
        }
        seenOrder.addLast(key)
        if (seenOrder.size > MAX_SEEN_PACKETS) {
            val oldest = seenOrder.removeFirst()
            seenSet.remove(oldest)
        }
        return true
    }

    private fun isBroadcastOrMulticast(d0: Int, d1: Int, d2: Int, d3: Int): Boolean {
        if (d0 == 255 && d1 == 255 && d2 == 255 && d3 == 255) return true
        if (d0 == SUBNET_A && d1 == SUBNET_B && d2 == SUBNET_C && d3 == 255) return true
        return (d0 and 0xF0) == 224
    }

    companion object {
        private const val MIN_IPV4_HEADER_SIZE = 20
        private const val SUBNET_A = 10
        private const val SUBNET_B = 77
        private const val SUBNET_C = 0
        const val MAX_SEEN_PACKETS = 1024
    }
}
