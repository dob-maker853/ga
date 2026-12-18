package de.lichtlokal.tuya

import java.nio.ByteBuffer

/** Befehlsnummern des lokalen Protokolls (Auszug). */
object Cmd {
    const val SESS_KEY_NEG_START = 3
    const val SESS_KEY_NEG_RESP = 4
    const val SESS_KEY_NEG_FINISH = 5
    const val CONTROL = 7
    const val STATUS = 8
    const val HEART_BEAT = 9
    const val DP_QUERY = 10
    const val CONTROL_NEW = 13
    const val DP_QUERY_NEW = 16
    const val REQ_DEVINFO = 0x25
}

class TuyaMessage(
    val seqno: Int,
    val cmd: Int,
    /** Rückgabecode des Geräts (nur in Antworten vorhanden), sonst null. */
    val retcode: Int?,
    val payload: ByteArray,
    /** CRC, HMAC bzw. GCM-Tag stimmen. */
    val checksumOk: Boolean,
)

open class TuyaProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Die Lampe antwortet, aber Prüfsumme/Entschlüsselung passen nicht: Local Key (oder Protokollversion) falsch. */
class KeyMismatchException(message: String, cause: Throwable? = null) : TuyaProtocolException(message, cause)

/** Unter der Adresse ist kein TCP-Verbindungsaufbau möglich (aus, andere IP, anderes Gerät, Port belegt). */
class DeviceUnreachableException(
    val host: String,
    cause: Throwable,
    /** true: Die Lampe meldet sich im WLAN (hat also Strom), nimmt aber keine Verbindung an. */
    val lampSeen: Boolean = false,
    /**
     * true: Unter [host] hat sich nachweislich *diese* Lampe gemeldet (Broadcast mit ihrer Geräte-ID).
     * Nur dann darf z. B. dieser Adresse Internetzugang gegeben werden.
     */
    val identityConfirmed: Boolean = false,
) :
    java.io.IOException("$host nicht erreichbar: ${cause.message ?: cause.javaClass.simpleName}", cause) {
    /**
     * Verbindung wurde *abgelehnt* (ECONNREFUSED): Unter der Adresse läuft ein Gerät – eine stromlose Lampe
     * würde gar nicht antworten (Zeitüberschreitung bzw. „no route to host“).
     */
    val hostAlive: Boolean
        get() = generateSequence(cause) { it.cause }.any { c ->
            val m = c.message.orEmpty()
            "ECONNREFUSED" in m || "Connection refused" in m || "connection refused" in m
        }
}

/**
 * Rahmenformate:
 *  * 0x000055AA (Protokoll 3.1–3.4): Präfix, Seq, Cmd, Länge, [Retcode], Nutzdaten, CRC32 bzw. HMAC-SHA256, 0x0000AA55
 *  * 0x00006699 (Protokoll 3.5): Präfix, 2 Byte 0, Seq, Cmd, Länge, IV(12), AES-GCM-Chiffre, Tag(16), 0x00009966
 */
object TuyaFrame {
    const val PREFIX_55AA = 0x000055AA
    const val SUFFIX_55AA = 0x0000AA55
    const val PREFIX_6699 = 0x00006699
    const val SUFFIX_6699 = 0x00009966
    const val HEADER_55AA = 16
    const val HEADER_6699 = 18
    /** Kleinste mögliche Rahmenlänge – so viel wird mindestens gelesen, bevor der Kopf ausgewertet wird. */
    const val MIN_FRAME = HEADER_55AA + 4 + 4 + 4
    private const val MAX_PAYLOAD = 64 * 1024

    fun pack55AA(seqno: Int, cmd: Int, payload: ByteArray, hmacKey: ByteArray? = null, retcode: Int? = null): ByteArray {
        val body = if (retcode != null) int32(retcode) + payload else payload
        val endLen = if (hmacKey != null) 36 else 8
        val head = ByteBuffer.allocate(HEADER_55AA)
            .putInt(PREFIX_55AA).putInt(seqno).putInt(cmd).putInt(body.size + endLen).array()
        val data = head + body
        val check = if (hmacKey != null) TuyaCrypto.hmacSha256(hmacKey, data)
        else int32(TuyaCrypto.crc32(data).toInt())
        return data + check + int32(SUFFIX_55AA)
    }

    fun pack6699(
        seqno: Int, cmd: Int, payload: ByteArray, key: ByteArray,
        iv: ByteArray = TuyaCrypto.randomBytes(12), retcode: Int? = null,
    ): ByteArray {
        val plain = if (retcode != null) int32(retcode) + payload else payload
        val len = 12 + plain.size + 16
        val head = ByteBuffer.allocate(HEADER_6699)
            .putInt(PREFIX_6699).putShort(0).putInt(seqno).putInt(cmd).putInt(len).array()
        val enc = TuyaCrypto.gcmEncrypt(key, iv, head.copyOfRange(4, HEADER_6699), plain)
        return head + iv + enc + int32(SUFFIX_6699)
    }

    /** Liefert die Gesamtlänge des Rahmens, der am Anfang von [data] beginnt (mindestens [HEADER_6699] Bytes nötig). */
    fun totalLength(data: ByteArray): Int {
        val bb = ByteBuffer.wrap(data)
        return when (bb.getInt(0)) {
            PREFIX_55AA -> bb.getInt(12).also { checkLen(it) } + HEADER_55AA
            PREFIX_6699 -> bb.getInt(14).also { checkLen(it) } + HEADER_6699 + 4
            else -> throw TuyaProtocolException("Unbekanntes Rahmen-Präfix")
        }
    }

    private fun checkLen(n: Int) {
        if (n < 0 || n > MAX_PAYLOAD) throw TuyaProtocolException("Unplausible Rahmenlänge $n")
    }

    /** Position des ersten Präfixes (55AA oder 6699) in [data], sonst -1. */
    fun findPrefix(data: ByteArray, len: Int = data.size): Int {
        for (i in 0..len - 4) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                ((data[i + 2] == 0x55.toByte() && data[i + 3] == 0xAA.toByte()) ||
                    (data[i + 2] == 0x66.toByte() && data[i + 3] == 0x99.toByte()))
            ) return i
        }
        return -1
    }

    /**
     * Zerlegt einen vollständigen Rahmen.
     * @param key HMAC-Schlüssel (3.4) bzw. GCM-Schlüssel (3.5); null = CRC32 (3.3)
     * @param hasRetcode Antworten von Geräten tragen einen 4-Byte-Rückgabecode; bei UDP-Broadcasts
     *        des Formats 6699 wird er heuristisch erkannt (null).
     */
    fun unpack(data: ByteArray, key: ByteArray? = null, hasRetcode: Boolean? = true): TuyaMessage {
        val bb = ByteBuffer.wrap(data)
        return when (bb.getInt(0)) {
            PREFIX_55AA -> {
                val seq = bb.getInt(4); val cmd = bb.getInt(8); val len = bb.getInt(12)
                val total = HEADER_55AA + len
                if (data.size < total) throw TuyaProtocolException("Rahmen unvollständig")
                val endLen = if (key != null) 36 else 8
                val rcLen = if (hasRetcode == true) 4 else 0
                if (len < rcLen + endLen) throw TuyaProtocolException("Rahmen zu kurz")
                val checkStart = total - endLen
                val ok = if (key != null) {
                    TuyaCrypto.hmacSha256(key, data.copyOfRange(0, checkStart))
                        .contentEquals(data.copyOfRange(checkStart, checkStart + 32))
                } else {
                    TuyaCrypto.crc32(data, checkStart).toInt() == bb.getInt(checkStart)
                }
                val rc = if (rcLen == 4) bb.getInt(HEADER_55AA) else null
                TuyaMessage(seq, cmd, rc, data.copyOfRange(HEADER_55AA + rcLen, checkStart), ok)
            }
            PREFIX_6699 -> {
                requireNotNull(key) { "Für 6699-Rahmen wird ein Schlüssel benötigt" }
                val seq = bb.getInt(6); val cmd = bb.getInt(10); val len = bb.getInt(14)
                val total = HEADER_6699 + len + 4
                if (data.size < total || len < 28) throw TuyaProtocolException("Rahmen unvollständig")
                val iv = data.copyOfRange(HEADER_6699, HEADER_6699 + 12)
                val enc = data.copyOfRange(HEADER_6699 + 12, HEADER_6699 + len)
                val plain = try {
                    TuyaCrypto.gcmDecrypt(key, iv, data.copyOfRange(4, HEADER_6699), enc)
                } catch (e: Exception) {
                    throw KeyMismatchException("GCM-Prüfung fehlgeschlagen – falscher Local Key?", e)
                }
                val stripRc = when (hasRetcode) {
                    true -> plain.size >= 4
                    false -> false
                    null -> plain.size > 4 && plain[0] != '{'.code.toByte() && plain[4] == '{'.code.toByte()
                }
                val rc = if (stripRc) ByteBuffer.wrap(plain).getInt(0) else null
                TuyaMessage(seq, cmd, rc, if (stripRc) plain.copyOfRange(4, plain.size) else plain, true)
            }
            else -> throw TuyaProtocolException("Unbekanntes Rahmen-Präfix")
        }
    }

    fun int32(v: Int): ByteArray = ByteBuffer.allocate(4).putInt(v).array()
}
