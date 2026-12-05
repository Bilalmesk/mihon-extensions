package eu.kanade.tachiyomi.extension.ar.dilar

import java.math.BigInteger
import java.security.GeneralSecurityException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Thrown when a crypto primitive cannot decode/authenticate its input.
 */
internal class DilarCryptoException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Pure-JVM crypto primitives for the native Dilar client: base64url, HKDF-SHA256,
 * AES-256-GCM and XSalsa20-Poly1305 (NaCl secretbox).
 *
 * Everything here is implemented with `java.security` / `javax.crypto` (plus
 * [BigInteger] for Poly1305) so the extension needs no runtime crypto dependency
 * and works on JVM unit tests and minSdk 23.
 */
internal object DilarCrypto {
    private const val B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private const val B64_PAD = '='

    private val b64Lookup = IntArray(128) { -1 }.also { table ->
        B64_ALPHABET.forEachIndexed { index, char -> table[char.code] = index }
    }

    private const val SIGMA0 = 0x61707865 // "expa"
    private const val SIGMA1 = 0x3320646e // "nd 3"
    private const val SIGMA2 = 0x79622d32 // "2-by"
    private const val SIGMA3 = 0x6b206574 // "te k"

    private val POLY1305_MODULUS = BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5))
    private val TWO_128 = BigInteger.ONE.shiftLeft(128)

    // ---------------------------------------------------------------------
    // base64url (unpadded), manual so it works on minSdk 23 without android.util.Base64
    // ---------------------------------------------------------------------

    fun b64UrlEncode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size * 4 + 2) / 3)
        var index = 0
        while (index + 2 < bytes.size) {
            val chunk = ((bytes[index].toInt() and 0xff) shl 16) or
                ((bytes[index + 1].toInt() and 0xff) shl 8) or
                (bytes[index + 2].toInt() and 0xff)
            out.append(B64_ALPHABET[(chunk ushr 18) and 0x3f])
            out.append(B64_ALPHABET[(chunk ushr 12) and 0x3f])
            out.append(B64_ALPHABET[(chunk ushr 6) and 0x3f])
            out.append(B64_ALPHABET[chunk and 0x3f])
            index += 3
        }
        when (bytes.size - index) {
            1 -> {
                val chunk = (bytes[index].toInt() and 0xff) shl 16
                out.append(B64_ALPHABET[(chunk ushr 18) and 0x3f])
                out.append(B64_ALPHABET[(chunk ushr 12) and 0x3f])
            }
            2 -> {
                val chunk = ((bytes[index].toInt() and 0xff) shl 16) or
                    ((bytes[index + 1].toInt() and 0xff) shl 8)
                out.append(B64_ALPHABET[(chunk ushr 18) and 0x3f])
                out.append(B64_ALPHABET[(chunk ushr 12) and 0x3f])
                out.append(B64_ALPHABET[(chunk ushr 6) and 0x3f])
            }
        }
        return out.toString()
    }

    fun b64UrlDecode(text: String): ByteArray {
        var end = text.length
        while (end > 0 && text[end - 1] == B64_PAD) end--

        val out = ByteArray((end * 6) / 8)
        var buffer = 0
        var bits = 0
        var written = 0
        for (position in 0 until end) {
            val char = text[position]
            val value = if (char.code < b64Lookup.size) b64Lookup[char.code] else -1
            if (value < 0) {
                throw DilarCryptoException("invalid base64url character at index $position")
            }
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[written++] = (buffer ushr bits).toByte()
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        return out
    }

    // ---------------------------------------------------------------------
    // HKDF-SHA256 (RFC 5869)
    // ---------------------------------------------------------------------

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        if (length < 0 || length > 255 * 32) {
            throw DilarCryptoException("invalid HKDF output length: $length")
        }
        if (ikm.isEmpty()) {
            throw DilarCryptoException("HKDF input keying material must not be empty")
        }
        if (length == 0) return ByteArray(0)

        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(effectiveSalt, ikm)

        val okm = ByteArray(length)
        var previous = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val take = minOf(previous.size, length - offset)
            previous.copyInto(okm, offset, 0, take)
            offset += take
            counter++
        }
        return okm
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        return try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            mac.doFinal(data)
        } catch (exception: GeneralSecurityException) {
            throw DilarCryptoException("HmacSHA256 failed", exception)
        }
    }

    // ---------------------------------------------------------------------
    // AES-256-GCM: sealed is ciphertext || tag
    // ---------------------------------------------------------------------

    fun openAesGcm(key: ByteArray, iv: ByteArray, sealed: ByteArray): ByteArray {
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            cipher.doFinal(sealed)
        } catch (exception: AEADBadTagException) {
            throw DilarCryptoException("AES-GCM authentication failed", exception)
        } catch (exception: GeneralSecurityException) {
            throw DilarCryptoException("AES-GCM decryption failed", exception)
        }
    }

    // ---------------------------------------------------------------------
    // XSalsa20-Poly1305 (NaCl secretbox): sealed is tag || ciphertext
    // ---------------------------------------------------------------------

    fun openSecretBox(sealed: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray {
        if (key.size != 32) {
            throw DilarCryptoException("secretbox key must be 32 bytes, was ${key.size}")
        }
        if (nonce.size != 24) {
            throw DilarCryptoException("secretbox nonce must be 24 bytes, was ${nonce.size}")
        }
        if (sealed.size < 16) {
            throw DilarCryptoException("secretbox payload must contain a 16-byte tag")
        }

        val ciphertextLength = sealed.size - 16
        val tag = sealed.copyOfRange(0, 16)
        val ciphertext = sealed.copyOfRange(16, sealed.size)

        val subkey = hsalsa20(key, nonce.copyOfRange(0, 16))
        val keystream = salsa20Stream(subkey, nonce.copyOfRange(16, 24), ciphertextLength + 32)
        val poly1305Key = keystream.copyOfRange(0, 32)

        val expectedTag = poly1305(poly1305Key, ciphertext)
        if (!constantTimeEquals(tag, expectedTag)) {
            throw DilarCryptoException("secretbox authentication failed")
        }

        val plaintext = ByteArray(ciphertextLength)
        for (index in 0 until ciphertextLength) {
            plaintext[index] = (ciphertext[index].toInt() xor keystream[32 + index].toInt()).toByte()
        }
        return plaintext
    }

    private fun hsalsa20(key: ByteArray, input: ByteArray): ByteArray {
        val state = IntArray(16)
        state[0] = SIGMA0
        state[1] = le32(key, 0)
        state[2] = le32(key, 4)
        state[3] = le32(key, 8)
        state[4] = le32(key, 12)
        state[5] = SIGMA1
        state[6] = le32(input, 0)
        state[7] = le32(input, 4)
        state[8] = le32(input, 8)
        state[9] = le32(input, 12)
        state[10] = SIGMA2
        state[11] = le32(key, 16)
        state[12] = le32(key, 20)
        state[13] = le32(key, 24)
        state[14] = le32(key, 28)
        state[15] = SIGMA3

        val x = state.copyOf()
        repeat(10) { salsa20DoubleRound(x) }

        val out = ByteArray(32)
        writeLe32(out, 0, x[0])
        writeLe32(out, 4, x[5])
        writeLe32(out, 8, x[10])
        writeLe32(out, 12, x[15])
        writeLe32(out, 16, x[6])
        writeLe32(out, 20, x[7])
        writeLe32(out, 24, x[8])
        writeLe32(out, 28, x[9])
        return out
    }

    private fun salsa20Stream(key: ByteArray, nonce: ByteArray, length: Int): ByteArray {
        val out = ByteArray(length)
        var offset = 0
        var counter = 0L
        while (offset < length) {
            val block = salsa20Block(key, nonce, counter)
            val take = minOf(block.size, length - offset)
            block.copyInto(out, offset, 0, take)
            offset += take
            counter++
        }
        return out
    }

    private fun salsa20Block(key: ByteArray, nonce: ByteArray, counter: Long): ByteArray {
        val state = IntArray(16)
        state[0] = SIGMA0
        state[1] = le32(key, 0)
        state[2] = le32(key, 4)
        state[3] = le32(key, 8)
        state[4] = le32(key, 12)
        state[5] = SIGMA1
        state[6] = le32(nonce, 0)
        state[7] = le32(nonce, 4)
        state[8] = (counter and 0xffffffffL).toInt()
        state[9] = (counter ushr 32).toInt()
        state[10] = SIGMA2
        state[11] = le32(key, 16)
        state[12] = le32(key, 20)
        state[13] = le32(key, 24)
        state[14] = le32(key, 28)
        state[15] = SIGMA3

        val x = state.copyOf()
        repeat(10) { salsa20DoubleRound(x) }

        val out = ByteArray(64)
        for (index in 0 until 16) {
            writeLe32(out, index * 4, x[index] + state[index])
        }
        return out
    }

    private fun salsa20DoubleRound(x: IntArray) {
        // Column round.
        x[4] = x[4] xor rotl(x[0] + x[12], 7)
        x[8] = x[8] xor rotl(x[4] + x[0], 9)
        x[12] = x[12] xor rotl(x[8] + x[4], 13)
        x[0] = x[0] xor rotl(x[12] + x[8], 18)
        x[9] = x[9] xor rotl(x[5] + x[1], 7)
        x[13] = x[13] xor rotl(x[9] + x[5], 9)
        x[1] = x[1] xor rotl(x[13] + x[9], 13)
        x[5] = x[5] xor rotl(x[1] + x[13], 18)
        x[14] = x[14] xor rotl(x[10] + x[6], 7)
        x[2] = x[2] xor rotl(x[14] + x[10], 9)
        x[6] = x[6] xor rotl(x[2] + x[14], 13)
        x[10] = x[10] xor rotl(x[6] + x[2], 18)
        x[3] = x[3] xor rotl(x[15] + x[11], 7)
        x[7] = x[7] xor rotl(x[3] + x[15], 9)
        x[11] = x[11] xor rotl(x[7] + x[3], 13)
        x[15] = x[15] xor rotl(x[11] + x[7], 18)
        // Row round.
        x[1] = x[1] xor rotl(x[0] + x[3], 7)
        x[2] = x[2] xor rotl(x[1] + x[0], 9)
        x[3] = x[3] xor rotl(x[2] + x[1], 13)
        x[0] = x[0] xor rotl(x[3] + x[2], 18)
        x[6] = x[6] xor rotl(x[5] + x[4], 7)
        x[7] = x[7] xor rotl(x[6] + x[5], 9)
        x[4] = x[4] xor rotl(x[7] + x[6], 13)
        x[5] = x[5] xor rotl(x[4] + x[7], 18)
        x[11] = x[11] xor rotl(x[10] + x[9], 7)
        x[8] = x[8] xor rotl(x[11] + x[10], 9)
        x[9] = x[9] xor rotl(x[8] + x[11], 13)
        x[10] = x[10] xor rotl(x[9] + x[8], 18)
        x[12] = x[12] xor rotl(x[15] + x[14], 7)
        x[13] = x[13] xor rotl(x[12] + x[15], 9)
        x[14] = x[14] xor rotl(x[13] + x[12], 13)
        x[15] = x[15] xor rotl(x[14] + x[13], 18)
    }

    private fun poly1305(key: ByteArray, message: ByteArray): ByteArray {
        val rBytes = key.copyOfRange(0, 16)
        rBytes[3] = (rBytes[3].toInt() and 15).toByte()
        rBytes[7] = (rBytes[7].toInt() and 15).toByte()
        rBytes[11] = (rBytes[11].toInt() and 15).toByte()
        rBytes[15] = (rBytes[15].toInt() and 15).toByte()
        rBytes[4] = (rBytes[4].toInt() and 252).toByte()
        rBytes[8] = (rBytes[8].toInt() and 252).toByte()
        rBytes[12] = (rBytes[12].toInt() and 252).toByte()

        val r = BigInteger(1, rBytes.reversedArray())
        val s = BigInteger(1, key.copyOfRange(16, 32).reversedArray())

        var accumulator = BigInteger.ZERO
        var offset = 0
        while (offset < message.size) {
            val blockLength = minOf(16, message.size - offset)
            val block = ByteArray(blockLength + 1)
            message.copyInto(block, 0, offset, offset + blockLength)
            block[blockLength] = 1
            val value = BigInteger(1, block.reversedArray())
            accumulator = accumulator.add(value).multiply(r).mod(POLY1305_MODULUS)
            offset += 16
        }

        val tagValue = accumulator.add(s).mod(TWO_128)
        val tag = ByteArray(16)
        var remaining = tagValue
        val mask = BigInteger.valueOf(0xff)
        for (index in 0 until 16) {
            tag[index] = remaining.and(mask).toInt().toByte()
            remaining = remaining.shiftRight(8)
        }
        return tag
    }

    private fun constantTimeEquals(left: ByteArray, right: ByteArray): Boolean {
        if (left.size != right.size) return false
        var difference = 0
        for (index in left.indices) {
            difference = difference or (left[index].toInt() xor right[index].toInt())
        }
        return difference == 0
    }

    private fun rotl(value: Int, bits: Int): Int = (value shl bits) or (value ushr (32 - bits))

    private fun le32(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xff) or
            ((bytes[offset + 1].toInt() and 0xff) shl 8) or
            ((bytes[offset + 2].toInt() and 0xff) shl 16) or
            ((bytes[offset + 3].toInt() and 0xff) shl 24)
    }

    private fun writeLe32(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = value.toByte()
        bytes[offset + 1] = (value ushr 8).toByte()
        bytes[offset + 2] = (value ushr 16).toByte()
        bytes[offset + 3] = (value ushr 24).toByte()
    }
}
