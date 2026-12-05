package eu.kanade.tachiyomi.extension.ar.dilar

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DilarCryptoTest {
    @Test
    fun `base64url round trips without padding`() {
        val bytes = byteArrayOf(0xfb.toByte(), 0xff.toByte(), 0x00, 0x01)
        assertEquals("-_8AAQ", DilarCrypto.b64UrlEncode(bytes))
        assertContentEquals(bytes, DilarCrypto.b64UrlDecode("-_8AAQ"))
        assertContentEquals(ByteArray(0), DilarCrypto.b64UrlDecode(""))
    }

    @Test
    fun `hkdf matches RFC 5869 test case 1`() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = hex("000102030405060708090a0b0c")
        val info = hex("f0f1f2f3f4f5f6f7f8f9")
        val okm = DilarCrypto.hkdfSha256(ikm, salt, info, 42)
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            okm.toHex(),
        )
    }

    @Test
    fun `hkdf treats an empty salt as zeros`() {
        val okm = DilarCrypto.hkdfSha256(
            ByteArray(22) { 0x0b },
            ByteArray(0),
            ByteArray(0),
            42,
        )
        assertEquals(
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
            okm.toHex(),
        )
    }

    @Test
    fun `opens aes-gcm known answer`() {
        val key = ByteArray(32) { it.toByte() }
        val iv = ByteArray(12) { it.toByte() }
        val sealed = DilarCrypto.b64UrlDecode("I2u6erfFo37-bPDo3MkTA-yh6RSRFSwLXRUIU6hxjEkI1qbdi5FCu3hY")
        assertEquals("dilar aes-gcm known answer", DilarCrypto.openAesGcm(key, iv, sealed).decodeToString())
    }

    @Test
    fun `opens secretbox known answer`() {
        val key = DilarCrypto.b64UrlDecode("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")
        val nonce = DilarCrypto.b64UrlDecode("ZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXp7")
        val sealed = DilarCrypto.b64UrlDecode("Ks_6td4LparSCgbzEj8fX2bQ9ahIlr2M049G4FXr2zhVxFfQioYqddV7J-Y")
        assertEquals("dilar secretbox known answer", DilarCrypto.openSecretBox(sealed, nonce, key).decodeToString())
    }

    @Test
    fun `secretbox rejects a modified tag`() {
        val key = DilarCrypto.b64UrlDecode("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")
        val nonce = DilarCrypto.b64UrlDecode("ZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXp7")
        val sealed = DilarCrypto.b64UrlDecode("Ks_6td4LparSCgbzEj8fX2bQ9ahIlr2M049G4FXr2zhVxFfQioYqddV7J-Y")
        sealed[0] = (sealed[0].toInt() xor 1).toByte()
        assertFailsWith<DilarCryptoException> {
            DilarCrypto.openSecretBox(sealed, nonce, key)
        }
    }

    private fun hex(value: String): ByteArray =
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
