package eu.kanade.tachiyomi.extension.ar.dilar

import java.security.KeyFactory
import java.security.KeyPair
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.json.JSONObject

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
    fun `wraps an invalid aes-gcm key in a crypto error`() {
        assertFailsWith<DilarCryptoException> {
            DilarCrypto.openAesGcm(ByteArray(0), ByteArray(12), ByteArray(16))
        }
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

    private val fixedKeyPair: KeyPair by lazy {
        val factory = KeyFactory.getInstance("EC")
        val private = factory.generatePrivate(
            PKCS8EncodedKeySpec(java.util.Base64.getDecoder().decode(CLIENT_PRIVATE_PKCS8)),
        )
        val public = factory.generatePublic(
            X509EncodedKeySpec(java.util.Base64.getDecoder().decode(CLIENT_PUBLIC_X509)),
        )
        KeyPair(public, private)
    }

    @Test
    fun `opens scheme 17 envelope`() {
        val plain = DilarCrypto.openEnvelope(JSONObject(V17_ENVELOPE), fixedKeyPair)
        assertEquals("scheme17", plain.getString("kind"))
        assertEquals(2, plain.getJSONArray("pages").length())
    }

    @Test
    fun `opens scheme 1 envelope`() {
        val plain = DilarCrypto.openEnvelope(JSONObject(V1_ENVELOPE), fixedKeyPair)
        assertEquals(42, plain.getInt("value"))
    }

    @Test
    fun `opens assets_enc`() {
        val plain = DilarCrypto.openAssets(JSONObject(ASSETS_ENC), "test-pass-token", "test-media-token")
        assertEquals("233/168-test", plain.getString("storage_key"))
        assertEquals(2, plain.getJSONArray("pages").length())
    }

    @Test
    fun `derives the same public key as the vector`() {
        assertEquals(CLIENT_PUBLIC_RAW, DilarCrypto.b64UrlEncode(DilarCrypto.publicKeyRaw(fixedKeyPair)))
    }

    @Test
    fun `rejects an unsupported envelope version`() {
        val envelope = JSONObject(V17_ENVELOPE).put("v", 99)
        assertFailsWith<DilarCryptoException> {
            DilarCrypto.openEnvelope(envelope, fixedKeyPair)
        }
    }

    private fun hex(value: String): ByteArray =
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private companion object {
        const val CLIENT_PRIVATE_PKCS8 =
            "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgAQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyChRANCAARRXD1uueOWuQTT/sp/VP3NDMHpl783XcpRWtCmw7QDX0U2vjpQ8xj7+aVHWQKiIVAr7w1X4IxTsswKVvF9n5NU"
        const val CLIENT_PUBLIC_X509 =
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEUVw9brnjlrkE0/7Kf1T9zQzB6Ze/N13KUVrQpsO0A19FNr46UPMY+/mlR1kCoiFQK+8NV+CMU7LMClbxfZ+TVA=="
        const val CLIENT_PUBLIC_RAW =
            "BFFcPW6545a5BNP-yn9U_c0MwemXvzddylFa0KbDtANfRTa-OlDzGPv5pUdZAqIhUCvvDVfgjFOyzApW8X2fk1Q"
        const val V17_ENVELOPE =
            """{"v":17,"e":1,"epk":"BB8UAUa_sbJR-E9N2-DUzc_Xev2YSpUg41eUAh-DErue7JlaCLH6dwTfPcwLUKlmUmP7dxH5X5-KRJxQluR8iSs","iv":"CgsMDQ4PEBESExQV","ct":"FGe9s3-6f9os08A3_f94DmqbG5_mi2JJqav_9M4YKwfiieWT8aKyve7u97FBRKBTaGioEvzX_rFH","tag":"KJYJ3W3BnBiAk9CSfbRzPg"}"""
        const val V1_ENVELOPE =
            """{"v":1,"e":1,"epk":"BB8UAUa_sbJR-E9N2-DUzc_Xev2YSpUg41eUAh-DErue7JlaCLH6dwTfPcwLUKlmUmP7dxH5X5-KRJxQluR8iSs","iv":"FBUWFxgZGhscHR4f","ct":"emWw77MyKGZjRqjdgAxG5vbP5LIDrnr22891i-Aa0jJdhEw3KnlI","tag":"M35EtwIc8DWFZoV9fM2-TA"}"""
        const val ASSETS_ENC =
            """{"v":1,"k":"f1","e":1,"s":"KCkqKywtLi8wMTIzNDU2Nw","iv":"PD0-P0BBQkNERUZH","ct":"p1lpWhJhWdKi1LIPRIHtJ_aSZsFixJky-DYK5SSHfwEX7Qn8iHcnfK0yAqUapkYKUVRvSvUGqRuk7D50gMyopifQhesP4pReeI5WFpA750uSPbXuHc3zRgPfyrma-l1contiipM5LfBSrSKb_gJIZEP-alFZyENUt6Op7Ckf6zjRB_j-HEjEfkAZrRxxhPgKUdIz56D8452biPG_aWmaGKsXnA","tag":"vCB9z4T-JFQKGyPoYxzLhg"}"""
    }
}
