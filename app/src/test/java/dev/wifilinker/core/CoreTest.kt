package dev.wifilinker.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTest {

    @Test
    fun roundTrip() {
        val roomId = 42
        val key = Crypto.deriveKey("secret-code", roomId)
        val payload = "hello virtual lan".toByteArray()

        val sealed = Crypto.seal(
            key = key,
            type = PacketType.DATA,
            ttl = 4,
            flags = 1,
            roomId = roomId,
            src = 1,
            dst = 2,
            packetId = 99,
            plaintext = payload
        )

        val wire = sealed.encode()
        val decoded = Packet.decode(wire)
        assertNotNull(decoded)
        assertEquals(sealed, decoded)

        val opened = Crypto.open(key, decoded!!)
        assertArrayEquals(payload, opened)

        assertNull(Packet.decode(byteArrayOf(1, 2, 3)))
        val badVersion = wire.copyOf().apply { this[0] = 99 }
        assertNull(Packet.decode(badVersion))
        val badType = wire.copyOf().apply { this[1] = 127 }
        assertNull(Packet.decode(badType))
    }

    @Test
    fun wrongCode() {
        val roomId = 7
        val rightKey = Crypto.deriveKey("1234", roomId)
        val wrongKey = Crypto.deriveKey("9999", roomId)

        val packet = Crypto.seal(
            key = rightKey,
            type = PacketType.PING,
            ttl = 2,
            roomId = roomId,
            src = 1,
            dst = 2,
            packetId = 1,
            plaintext = "ping".toByteArray()
        )

        assertNull(Crypto.open(wrongKey, packet))
    }

    @Test
    fun unicast() {
        val hostRouter = Router(selfId = 1, isHost = true).apply {
            setPeers(
                listOf(
                    Peer(1, 1, "192.168.49.1:5000"),
                    Peer(2, 2, "192.168.49.2:5000"),
                    Peer(3, 3, "192.168.49.3:5000")
                )
            )
        }

        val out = hostRouter.routeOutgoingIp(ipv4Packet(10, 77, 0, 2))
        assertEquals(2, out.dstNodeId)
        assertEquals(listOf("192.168.49.2:5000"), out.addresses)
        assertFalse(out.deliverLocally)

        val transitPacket = dummyPacket(src = 2, dst = 3, ttl = 3, packetId = 10)
        val hostIn = hostRouter.routeIncomingPacket(transitPacket)
        assertFalse(hostIn.deliverLocally)
        assertEquals(listOf("192.168.49.3:5000"), hostIn.addresses)
        assertEquals(2, hostIn.forwardPacket?.ttl)

        val clientRouter = Router(selfId = 3, isHost = false)
        val clientIn = clientRouter.routeIncomingPacket(hostIn.forwardPacket!!)
        assertTrue(clientIn.deliverLocally)
        assertTrue(clientIn.addresses.isEmpty())
        assertNull(clientIn.forwardPacket)
    }

    @Test
    fun broadcast() {
        val hostRouter = Router(selfId = 1, isHost = true).apply {
            setPeers(
                listOf(
                    Peer(1, 1, "192.168.49.1:5000"),
                    Peer(2, 2, "192.168.49.2:5000"),
                    Peer(3, 3, "192.168.49.3:5000")
                )
            )
        }

        for (ip in listOf(
            intArrayOf(255, 255, 255, 255),
            intArrayOf(10, 77, 0, 255),
            intArrayOf(224, 0, 0, 251)
        )) {
            val out = hostRouter.routeOutgoingIp(ipv4Packet(ip[0], ip[1], ip[2], ip[3]))
            assertEquals(Packet.BROADCAST_DST, out.dstNodeId)
            assertEquals(listOf("192.168.49.2:5000", "192.168.49.3:5000"), out.addresses)
            assertFalse(out.deliverLocally)
        }

        val incomingBcast = dummyPacket(src = 2, dst = Packet.BROADCAST_DST, ttl = 3, packetId = 20)
        val route = hostRouter.routeIncomingPacket(incomingBcast)
        assertTrue(route.deliverLocally)
        assertEquals(listOf("192.168.49.3:5000"), route.addresses)
        assertEquals(2, route.forwardPacket?.ttl)
    }

    @Test
    fun duplicate() {
        val router = Router(selfId = 1, isHost = false)
        val first = dummyPacket(src = 2, dst = 1, ttl = 2, packetId = 1)
        assertTrue(router.routeIncomingPacket(first).deliverLocally)
        assertFalse(router.routeIncomingPacket(first).deliverLocally)

        for (id in 2..(Router.MAX_SEEN_PACKETS + 1)) {
            assertTrue(router.routeIncomingPacket(dummyPacket(src = 2, dst = 1, ttl = 2, packetId = id)).deliverLocally)
        }

        assertTrue(router.routeIncomingPacket(first).deliverLocally)
    }

    @Test
    fun ttl() {
        val key = Crypto.deriveKey("ttl-code", 10)
        val hostRouter = Router(selfId = 1, isHost = true).apply {
            setPeers(
                listOf(
                    Peer(1, 1, "192.168.49.1:5000"),
                    Peer(2, 2, "192.168.49.2:5000"),
                    Peer(3, 3, "192.168.49.3:5000")
                )
            )
        }

        val zeroTtl = dummyPacket(src = 2, dst = Packet.BROADCAST_DST, ttl = 0, packetId = 1)
        val zeroRoute = hostRouter.routeIncomingPacket(zeroTtl)
        assertFalse(zeroRoute.deliverLocally)
        assertTrue(zeroRoute.addresses.isEmpty())
        assertNull(zeroRoute.forwardPacket)

        val oneTtl = dummyPacket(src = 2, dst = 3, ttl = 1, packetId = 2)
        val oneRoute = hostRouter.routeIncomingPacket(oneTtl)
        assertFalse(oneRoute.deliverLocally)
        assertTrue(oneRoute.addresses.isEmpty())
        assertNull(oneRoute.forwardPacket)

        val payload = "forwarded".toByteArray()
        val sealed = Crypto.seal(
            key = key,
            type = PacketType.DATA,
            ttl = 2,
            roomId = 10,
            src = 2,
            dst = 3,
            packetId = 3,
            plaintext = payload
        )
        val forwardedRoute = hostRouter.routeIncomingPacket(sealed)
        assertEquals(listOf("192.168.49.3:5000"), forwardedRoute.addresses)
        val forwardedPacket = forwardedRoute.forwardPacket!!
        assertEquals(1, forwardedPacket.ttl)
        assertArrayEquals(payload, Crypto.open(key, forwardedPacket))
    }

    private fun ipv4Packet(d0: Int, d1: Int, d2: Int, d3: Int): ByteArray {
        val bytes = ByteArray(20)
        bytes[0] = 0x45
        bytes[16] = d0.toByte()
        bytes[17] = d1.toByte()
        bytes[18] = d2.toByte()
        bytes[19] = d3.toByte()
        return bytes
    }

    private fun dummyPacket(src: Int, dst: Int, ttl: Int, packetId: Int): Packet = Packet(
        type = PacketType.DATA,
        ttl = ttl,
        roomId = 1,
        src = src,
        dst = dst,
        packetId = packetId,
        nonce = ByteArray(Packet.NONCE_SIZE),
        ciphertext = ByteArray(Packet.TAG_SIZE)
    )
}
