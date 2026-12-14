package dev.wifilinker.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class PacketType(val code: Int) {
    HELLO(1),
    WELCOME(2),
    PEERS(3),
    PING(4),
    PONG(5),
    BYE(6),
    DATA(7);

    companion object {
        fun fromCode(code: Int): PacketType? = entries.firstOrNull { it.code == code }
    }
}

data class Packet(
    val version: Int = PROTOCOL_VERSION,
    val type: PacketType,
    val ttl: Int,
    val flags: Int = 0,
    val roomId: Int,
    val src: Int,
    val dst: Int,
    val packetId: Int,
    val nonce: ByteArray,
    val ciphertext: ByteArray
) {
    fun headerBytes(ttlOverride: Int = ttl): ByteArray =
        buildHeader(version, type, ttlOverride, flags, roomId, src, dst, packetId)

    fun aadBytes(): ByteArray = headerBytes(ttlOverride = 0)

    fun withTtl(newTtl: Int): Packet = copy(ttl = newTtl)

    fun encode(): ByteArray {
        val out = ByteArray(HEADER_SIZE + nonce.size + ciphertext.size)
        val header = headerBytes()
        System.arraycopy(header, 0, out, 0, HEADER_SIZE)
        System.arraycopy(nonce, 0, out, HEADER_SIZE, nonce.size)
        System.arraycopy(ciphertext, 0, out, HEADER_SIZE + nonce.size, ciphertext.size)
        return out
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Packet) return false
        return version == other.version &&
            type == other.type &&
            ttl == other.ttl &&
            flags == other.flags &&
            roomId == other.roomId &&
            src == other.src &&
            dst == other.dst &&
            packetId == other.packetId &&
            nonce.contentEquals(other.nonce) &&
            ciphertext.contentEquals(other.ciphertext)
    }

    override fun hashCode(): Int {
        var result = version
        result = 31 * result + type.hashCode()
        result = 31 * result + ttl
        result = 31 * result + flags
        result = 31 * result + roomId
        result = 31 * result + src
        result = 31 * result + dst
        result = 31 * result + packetId
        result = 31 * result + nonce.contentHashCode()
        result = 31 * result + ciphertext.contentHashCode()
        return result
    }

    companion object {
        const val PROTOCOL_VERSION = 1
        const val BROADCAST_DST = -1
        const val HEADER_SIZE = 20
        const val NONCE_SIZE = 12
        const val TAG_SIZE = 16
        const val MIN_PACKET_SIZE = HEADER_SIZE + NONCE_SIZE + TAG_SIZE

        fun buildHeader(
            version: Int,
            type: PacketType,
            ttl: Int,
            flags: Int,
            roomId: Int,
            src: Int,
            dst: Int,
            packetId: Int
        ): ByteArray {
            val buf = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
            buf.put((version and 0xFF).toByte())
            buf.put((type.code and 0xFF).toByte())
            buf.put((ttl and 0xFF).toByte())
            buf.put((flags and 0xFF).toByte())
            buf.putInt(roomId)
            buf.putInt(src)
            buf.putInt(dst)
            buf.putInt(packetId)
            return buf.array()
        }

        fun decode(bytes: ByteArray): Packet? {
            return try {
                if (bytes.size < MIN_PACKET_SIZE) return null
                val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
                val version = buf.get().toInt() and 0xFF
                if (version != PROTOCOL_VERSION) return null
                val type = PacketType.fromCode(buf.get().toInt() and 0xFF) ?: return null
                val ttl = buf.get().toInt() and 0xFF
                val flags = buf.get().toInt() and 0xFF
                val roomId = buf.int
                val src = buf.int
                val dst = buf.int
                val packetId = buf.int
                val nonce = ByteArray(NONCE_SIZE)
                buf.get(nonce)
                val ciphertext = ByteArray(bytes.size - HEADER_SIZE - NONCE_SIZE)
                buf.get(ciphertext)
                Packet(
                    version = version,
                    type = type,
                    ttl = ttl,
                    flags = flags,
                    roomId = roomId,
                    src = src,
                    dst = dst,
                    packetId = packetId,
                    nonce = nonce,
                    ciphertext = ciphertext
                )
            } catch (_: Throwable) {
                null
            }
        }
    }
}
