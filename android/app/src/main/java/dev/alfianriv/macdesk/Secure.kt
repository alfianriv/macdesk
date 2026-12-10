package dev.alfianriv.macdesk

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Client side of the agent's SecureChannel (agent/Sources/Agent/Secure.swift):
 * HKDF-SHA256 per-connection keys from the shared secret + both nonces, AES-256-GCM frames,
 * implicit sequential counters as nonces. Must stay byte-for-byte compatible with the Swift side.
 */
class SecureChannel(secret: ByteArray, clientNonce: ByteArray, serverNonce: ByteArray) {
    private val sendKey = SecretKeySpec(hkdf(secret, clientNonce + serverNonce, "macdesk v1 c2s".toByteArray()), "AES")
    private val recvKey = SecretKeySpec(hkdf(secret, clientNonce + serverNonce, "macdesk v1 s2c".toByteArray()), "AES")
    private val sendCipher = Cipher.getInstance("AES/GCM/NoPadding")
    private val recvCipher = Cipher.getInstance("AES/GCM/NoPadding")
    private var sendCounter = 0L
    private var recvCounter = 0L

    /** Not thread-safe: the caller's single writer thread keeps counters in wire order. */
    fun seal(plain: ByteArray): ByteArray {
        sendCipher.init(Cipher.ENCRYPT_MODE, sendKey, GCMParameterSpec(128, nonce(sendCounter++)))
        return sendCipher.doFinal(plain)  // ciphertext || 16-byte tag, same layout as CryptoKit
    }

    /** @throws AEADBadTagException on a wrong key, tampering, replay or reordering. */
    fun open(frame: ByteArray): ByteArray {
        recvCipher.init(Cipher.DECRYPT_MODE, recvKey, GCMParameterSpec(128, nonce(recvCounter)))
        return recvCipher.doFinal(frame).also { recvCounter++ }
    }

    companion object {
        private val random = SecureRandom()

        fun randomBytes(n: Int) = ByteArray(n).also { random.nextBytes(it) }

        private fun nonce(counter: Long) = ByteBuffer.allocate(12).putInt(0).putLong(counter).array()

        /** RFC 5869 with a 32-byte output (one expand block). */
        fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
            val prk = hmac(salt, ikm)
            return hmac(prk, info + byteArrayOf(1))
        }

        private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

        /** Same as the agent's hostId(): first 8 bytes of SHA-256(secret), hex. */
        fun hostId(secret: ByteArray) =
            MessageDigest.getInstance("SHA-256").digest(secret).take(8).joinToString("") { "%02x".format(it) }

        fun decodeToken(token: String): ByteArray? =
            runCatching { Base64.getUrlDecoder().decode(token.trim()) }.getOrNull()?.takeIf { it.size >= 32 }
    }
}
