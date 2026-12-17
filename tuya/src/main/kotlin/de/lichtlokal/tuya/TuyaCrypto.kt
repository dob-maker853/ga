package de.lichtlokal.tuya

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Kryptografische Grundbausteine des lokalen Tuya-Protokolls (nur JDK-Bordmittel). */
object TuyaCrypto {
    private val random = SecureRandom()

    /** Schlüssel der UDP-Broadcasts: MD5 der in allen Tuya-Geräten fest hinterlegten Zeichenkette. */
    val UDP_KEY: ByteArray = MessageDigest.getInstance("MD5").digest("yGAdlopoPVldABfn".toByteArray())

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also(random::nextBytes)

    fun ecbEncrypt(key: ByteArray, data: ByteArray, pad: Boolean = true): ByteArray {
        val input = if (pad) pkcs7Pad(data) else data
        val c = Cipher.getInstance("AES/ECB/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return c.doFinal(input)
    }

    /** Entschlüsselt AES-ECB. Wie die Geräte-Firmware wird das Padding nur grob geprüft. */
    fun ecbDecrypt(key: ByteArray, data: ByteArray, unpad: Boolean = true): ByteArray {
        require(data.size % 16 == 0) { "Länge ${data.size} ist kein Vielfaches von 16" }
        val c = Cipher.getInstance("AES/ECB/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        val raw = c.doFinal(data)
        if (!unpad || raw.isEmpty()) return raw
        val n = raw.last().toInt() and 0xFF
        require(n in 1..16) { "Ungültiges Padding – falscher Local Key?" }
        return raw.copyOf(raw.size - n)
    }

    /** AES-GCM; Rückgabe: Chiffretext gefolgt vom 16-Byte-Tag. */
    fun gcmEncrypt(key: ByteArray, iv: ByteArray, aad: ByteArray?, plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        if (aad != null) c.updateAAD(aad)
        return c.doFinal(plain)
    }

    /** Erwartet Chiffretext gefolgt vom 16-Byte-Tag; wirft bei falschem Tag eine Exception. */
    fun gcmDecrypt(key: ByteArray, iv: ByteArray, aad: ByteArray?, cipherAndTag: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        if (aad != null) c.updateAAD(aad)
        return c.doFinal(cipherAndTag)
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        return m.doFinal(data)
    }

    fun crc32(data: ByteArray, len: Int = data.size): Long = CRC32().apply { update(data, 0, len) }.value

    private fun pkcs7Pad(data: ByteArray): ByteArray {
        val n = 16 - data.size % 16
        return data + ByteArray(n) { n.toByte() }
    }
}
