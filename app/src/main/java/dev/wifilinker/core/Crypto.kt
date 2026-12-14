package dev.wifilinker.core

import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object Crypto {
    private const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val PBKDF2_ITERATIONS = 100_000
    private const val KEY_LENGTH_BITS = 256
    private const val CIPHER_ALGORITHM = "AES/GCM/NoPadding"
    private const val TAG_LENGTH_BITS = 128
    private val secureRandom = SecureRandom()

    fun deriveKey(code: String, roomId: Int): SecretKeySpec {
        val salt = "wifilinker$roomId".toByteArray(StandardCharsets.UTF_8)
        val spec = PBEKeySpec(code.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_LENGTH_BITS)
        val factory = SecretKeyFactory.getInstance(PBKDF2_ALGORITHM)
        val keyBytes = factory.generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(keyBytes, "AES")
    }

    fun seal(
        key: SecretKeySpec,
        type: PacketType,
        ttl: Int,
        flags: Int = 0,
        roomId: Int,
        src: Int,
        dst: Int,
        packetId: Int,
        plaintext: ByteArray,
        offset: Int = 0,
        length: Int = plaintext.size
    ): Packet {
        val nonce = ByteArray(Packet.NONCE_SIZE).also { secureRandom.nextBytes(it) }
        val aad = Packet.buildHeader(
            version = Packet.PROTOCOL_VERSION,
            type = type,
            ttl = 0,
            flags = flags,
            roomId = roomId,
            src = src,
            dst = dst,
            packetId = packetId
        )
        val cipher = Cipher.getInstance(CIPHER_ALGORITHM)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH_BITS, nonce))
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plaintext, offset, length)
        return Packet(
            version = Packet.PROTOCOL_VERSION,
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
    }

    fun open(key: SecretKeySpec, packet: Packet): ByteArray? {
        return try {
            if (packet.nonce.size != Packet.NONCE_SIZE || packet.ciphertext.size < Packet.TAG_SIZE) {
                return null
            }
            val cipher = Cipher.getInstance(CIPHER_ALGORITHM)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH_BITS, packet.nonce))
            cipher.updateAAD(packet.aadBytes())
            cipher.doFinal(packet.ciphertext)
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
