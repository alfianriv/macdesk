package dev.alfianriv.macdesk

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import javax.crypto.AEADBadTagException

/**
 * Wire compatibility with the agent's CryptoKit channel. Reference frames come from Python's
 * `cryptography` (HKDF-SHA256 + AES-GCM, same construction as agent/Sources/Agent/Secure.swift).
 */
class SecureChannelTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val secret = ByteArray(32) { it.toByte() }
    private fun channel() = SecureChannel(secret, ByteArray(32) { 0x11 }, ByteArray(32) { 0x22 })

    @Test fun hkdfMatchesRfc5869Case1() {
        val okm = SecureChannel.hkdf(ByteArray(22) { 0x0b }, hex("000102030405060708090a0b0c"), hex("f0f1f2f3f4f5f6f7f8f9"))
        assertArrayEquals(hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf"), okm)
    }

    @Test fun sealMatchesReference() {
        assertArrayEquals(hex("4a096fbcb49755cc70cc867e524edb2514d7251077ceb0a49246a7bdec"), channel().seal("""{"t":"hello"}""".toByteArray()))
    }

    @Test fun opensReferenceFramesInOrderAndRejectsReplay() {
        val ch = channel()
        val f0 = hex("43f31961ddf8376e3f62f4914811a0fbeee3bb9ff6b93c0c1f")
        assertArrayEquals(byteArrayOf(8) + """{"ok":1}""".toByteArray(), ch.open(f0))
        assertArrayEquals(byteArrayOf(4, 0, 0, 0, 0, 0, 0, 0, 42), ch.open(hex("37bda68509f57e3919c797122e58089f693999a89e422e943a")))
        assertThrows(AEADBadTagException::class.java) { ch.open(f0) }  // replayed frame
    }

    @Test fun wrongSecretFails() {
        val ch = SecureChannel(ByteArray(32), ByteArray(32) { 0x11 }, ByteArray(32) { 0x22 })
        assertThrows(AEADBadTagException::class.java) { ch.open(hex("43f31961ddf8376e3f62f4914811a0fbeee3bb9ff6b93c0c1f")) }
    }
}
