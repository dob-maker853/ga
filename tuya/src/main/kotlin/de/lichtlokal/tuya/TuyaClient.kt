package de.lichtlokal.tuya

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

enum class ProtocolVersion(val text: String) {
    /** Ältestes noch verbreitetes Protokoll (ältere Lampen): Abfragen unverschlüsselt, Befehle verschlüsselt + MD5 */
    V31("3.1"),
    V33("3.3"), V34("3.4"), V35("3.5");

    /** "3.x" + 12 Nullbytes – steht vor Steuerbefehlen bzw. Statusmeldungen. */
    val header: ByteArray get() = text.toByteArray() + ByteArray(12)

    companion object {
        fun parse(s: String?): ProtocolVersion? = entries.firstOrNull { it.text == s?.trim() }
    }
}

/**
 * Verbindung zu genau einem Tuya-WLAN-Gerät über TCP-Port 6668 – ausschließlich im lokalen Netz,
 * ohne Tuya-Cloud. Alle Methoden blockieren und sind synchronisiert; aus Android heraus also nur
 * auf einem Hintergrund-Thread aufrufen.
 *
 * Viele Tuya-Geräte erlauben nur eine einzige gleichzeitige lokale Verbindung. Die Verbindung sollte
 * deshalb nach kurzer Untätigkeit wieder geschlossen werden ([close]).
 */
class TuyaClient(
    val deviceId: String,
    localKey: String,
    val host: String,
    val version: ProtocolVersion,
    val port: Int = 6668,
    private val timeoutMs: Int = 5000,
) : Closeable {
    private val realKey = localKey.toByteArray(Charsets.UTF_8)
    private var key = realKey
    private var seq = 1
    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private var pending = ByteArray(0)
    /** Manche 3.3-Geräte (22-stellige IDs) beantworten DP_QUERY nur in abgewandelter Form. */
    private var device22 = false

    init {
        require(realKey.size == 16) { "Der Local Key muss genau 16 Zeichen lang sein (ist ${realKey.size})" }
    }

    val isConnected: Boolean @Synchronized get() = socket?.isConnected == true && socket?.isClosed == false

    @Synchronized
    fun connect() {
        if (isConnected) return
        close()
        val s = Socket()
        try {
            s.tcpNoDelay = true
            try {
                s.connect(InetSocketAddress(host, port), timeoutMs)
            } catch (e: IOException) {
                throw DeviceUnreachableException(host, e)
            }
            s.soTimeout = timeoutMs
            socket = s; input = s.getInputStream(); output = s.getOutputStream()
            seq = 1; key = realKey; pending = ByteArray(0)
            if (version == ProtocolVersion.V34 || version == ProtocolVersion.V35) negotiateSessionKey()
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    @Synchronized
    override fun close() {
        runCatching { socket?.close() }
        socket = null; input = null; output = null
    }

    /** Fragt alle Datenpunkte (DPs) ab, z. B. {"20":true,"21":"white","22":800,…}. */
    @Synchronized
    fun status(): JsonObject {
        connect()
        drainStale()
        val result = linkedMapOf<String, JsonElement>()
        var (cmd, payload) = queryPayload()
        send(cmd, payload)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val msg = try {
                readFrame(deadline)
            } catch (e: SocketTimeoutException) {
                break
            }
            val json = try {
                decode(msg)
            } catch (e: DataUnvalid) {
                if (device22) throw TuyaProtocolException("Gerät meldet 'data unvalid'")
                device22 = true
                val (c2, p2) = queryPayload()
                cmd = c2
                send(c2, p2)
                continue
            }
            // Identität über die Geräte-ID in der Antwort sichern – wichtig vor allem bei 3.1, wo Abfragen
            // ohne Schlüssel beantwortet werden und mehrere alte Lampen sonst verwechselt werden könnten.
            val respondingId = (json?.get("devId") as? JsonPrimitive)?.content
            if (respondingId != null && respondingId != deviceId) {
                throw TuyaProtocolException("Unter $host antwortet ein anderes Gerät (ID $respondingId)")
            }
            val dps = json?.let(::extractDps)
            if (dps != null) {
                result.putAll(dps)
                // Nur die Antwort auf *diese* Abfrage ist vollständig. Unaufgeforderte Statusmeldungen (cmd 8)
                // enthalten oft nur einzelne Werte – sie werden übernommen, aber es wird weiter gewartet.
                if (msg.cmd == cmd) return JsonObject(result)
            }
        }
        // Notfall: Gerät hat nur mit Statusmeldungen geantwortet
        if (result.isNotEmpty()) return JsonObject(result)
        throw SocketTimeoutException("Keine Statusantwort von $host")
    }

    /** Setzt Datenpunkte, z. B. mapOf("20" to JsonPrimitive(true)). Liefert ggf. gemeldete neue Werte. */
    @Synchronized
    fun set(dps: Map<String, JsonElement>): JsonObject {
        connect()
        drainStale()
        val t = System.currentTimeMillis() / 1000
        val dpsObj = JsonObject(dps)
        val (cmd, json) = when (version) {
            ProtocolVersion.V31, ProtocolVersion.V33 -> Cmd.CONTROL to buildJsonObject {
                put("devId", deviceId); put("uid", deviceId); put("t", t.toString()); put("dps", dpsObj)
            }
            else -> Cmd.CONTROL_NEW to buildJsonObject {
                put("protocol", 5); put("t", t); put("data", buildJsonObject { put("dps", dpsObj) })
            }
        }
        send(cmd, json.toString().toByteArray())
        val reported = linkedMapOf<String, JsonElement>()
        val deadline = System.currentTimeMillis() + timeoutMs
        var gotAnything = false
        while (System.currentTimeMillis() < deadline) {
            val msg = try {
                readFrame(deadline)
            } catch (e: SocketTimeoutException) {
                if (gotAnything) break else throw e
            }
            gotAnything = true
            val json = try {
                decode(msg)
            } catch (e: KeyMismatchException) {
                throw e // Antwort nicht entschlüsselbar: Schlüssel/Version passt nicht – kein Erfolg
            } catch (e: Exception) {
                null
            }
            json?.let(::extractDps)?.let(reported::putAll)
            if (msg.cmd == cmd) break
        }
        return JsonObject(reported)
    }

    /**
     * Verwirft, was die Lampe seit der letzten Anfrage unaufgefordert geschickt hat – vor allem die
     * Statusmeldung, die sie kurz *nach* der Bestätigung eines Schaltbefehls sendet. Bliebe sie liegen,
     * würde sie beim nächsten Befehl fälschlich als dessen Antwort gelesen (Schalter springt zurück).
     */
    private fun drainStale() {
        pending = ByteArray(0)
        val inp = input ?: return
        try {
            val buf = ByteArray(4096)
            while (inp.available() > 0) inp.read(buf, 0, minOf(buf.size, inp.available()))
        } catch (e: IOException) {
            close()
            connect()
        }
    }

    private fun queryPayload(): Pair<Int, ByteArray> {
        val t = (System.currentTimeMillis() / 1000).toString()
        return when {
            version == ProtocolVersion.V34 || version == ProtocolVersion.V35 -> Cmd.DP_QUERY_NEW to "{}".toByteArray()
            device22 -> Cmd.CONTROL_NEW to buildJsonObject {
                put("devId", deviceId); put("uid", deviceId); put("t", t)
                put("dps", JsonObject(DEVICE22_DPS.associateWith { JsonNull }))
            }.toString().toByteArray()
            else -> Cmd.DP_QUERY to buildJsonObject {
                put("gwId", deviceId); put("devId", deviceId); put("uid", deviceId); put("t", t)
            }.toString().toByteArray()
        }
    }

    // ---------------------------------------------------------------- Sitzungsschlüssel (3.4/3.5)

    private fun negotiateSessionKey() {
        val localNonce = TuyaCrypto.randomBytes(16)
        key = realKey
        send(Cmd.SESS_KEY_NEG_START, localNonce)
        val deadline = System.currentTimeMillis() + timeoutMs
        var resp: TuyaMessage
        try {
            do {
                resp = readFrame(deadline)
            } while (resp.cmd != Cmd.SESS_KEY_NEG_RESP)
        } catch (e: IOException) {
            // Geräte verwerfen Anfragen mit falscher Prüfsumme stillschweigend
            throw TuyaProtocolException("Keine Antwort auf die Schlüsselaushandlung – Local Key oder Protokollversion falsch?", e)
        }
        var p = resp.payload
        if (version == ProtocolVersion.V34) {
            p = try {
                TuyaCrypto.ecbDecrypt(realKey, p)
            } catch (e: Exception) {
                throw KeyMismatchException("Schlüsselaushandlung fehlgeschlagen – Local Key falsch?", e)
            }
        }
        if (p.size < 48) throw TuyaProtocolException("Schlüsselaushandlung: Antwort zu kurz")
        val remoteNonce = p.copyOfRange(0, 16)
        if (!TuyaCrypto.hmacSha256(realKey, localNonce).contentEquals(p.copyOfRange(16, 48))) {
            throw KeyMismatchException("Schlüsselaushandlung fehlgeschlagen – Local Key falsch?")
        }
        send(Cmd.SESS_KEY_NEG_FINISH, TuyaCrypto.hmacSha256(realKey, remoteNonce))
        val xored = ByteArray(16) { (localNonce[it].toInt() xor remoteNonce[it].toInt()).toByte() }
        key = if (version == ProtocolVersion.V34) {
            TuyaCrypto.ecbEncrypt(realKey, xored, pad = false)
        } else {
            TuyaCrypto.gcmEncrypt(realKey, localNonce.copyOfRange(0, 12), null, xored).copyOfRange(0, 16)
        }
    }

    // ---------------------------------------------------------------- Senden / Empfangen

    private fun send(cmd: Int, payload: ByteArray) {
        val withHeader = cmd !in NO_HEADER_CMDS
        val frame = when (version) {
            // 3.1: nur Befehle werden verschlüsselt (Base64 + MD5-Kennung), Abfragen gehen im Klartext
            ProtocolVersion.V31 -> TuyaFrame.pack55AA(seq, cmd, if (cmd == Cmd.CONTROL) encode31(payload) else payload)
            ProtocolVersion.V33 -> {
                val enc = TuyaCrypto.ecbEncrypt(key, payload)
                TuyaFrame.pack55AA(seq, cmd, if (withHeader) version.header + enc else enc)
            }
            ProtocolVersion.V34 -> {
                val plain = if (withHeader) version.header + payload else payload
                TuyaFrame.pack55AA(seq, cmd, TuyaCrypto.ecbEncrypt(key, plain), hmacKey = key)
            }
            ProtocolVersion.V35 ->
                TuyaFrame.pack6699(seq, cmd, if (withHeader) version.header + payload else payload, key)
        }
        seq++
        val out = output ?: throw IOException("Nicht verbunden")
        try {
            out.write(frame); out.flush()
        } catch (e: IOException) {
            close(); throw e
        }
    }

    private fun readFrame(deadline: Long): TuyaMessage {
        var data = readAtLeast(TuyaFrame.MIN_FRAME, deadline)
        while (true) {
            val p = TuyaFrame.findPrefix(data)
            if (p == 0) break
            data = if (p < 0) data.copyOfRange(data.size - 3, data.size) else data.copyOfRange(p, data.size)
            pending = data
            data = readAtLeast(TuyaFrame.MIN_FRAME, deadline)
        }
        pending = data
        if (data.size < TuyaFrame.HEADER_6699) data = readAtLeast(TuyaFrame.HEADER_6699, deadline)
        val total = TuyaFrame.totalLength(data)
        data = readAtLeast(total, deadline)
        pending = data.copyOfRange(total, data.size)
        val msg = TuyaFrame.unpack(data.copyOfRange(0, total), if (version == ProtocolVersion.V31 || version == ProtocolVersion.V33) null else key)
        if (!msg.checksumOk) throw KeyMismatchException("Prüfsumme der Antwort falsch – Local Key falsch?")
        return msg
    }

    /** Liefert [pending] ergänzt um weitere Bytes, bis mindestens [n] Bytes vorliegen. */
    private fun readAtLeast(n: Int, deadline: Long): ByteArray {
        val s = socket ?: throw IOException("Nicht verbunden")
        val inp = input ?: throw IOException("Nicht verbunden")
        var data = pending
        val buf = ByteArray(4096)
        while (data.size < n) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) throw SocketTimeoutException("Zeitüberschreitung bei $host")
            s.soTimeout = left.toInt().coerceAtLeast(1)
            val r = try {
                inp.read(buf)
            } catch (e: IOException) {
                if (e !is SocketTimeoutException) close()
                throw e
            }
            if (r < 0) {
                close(); throw EOFException("Gerät hat die Verbindung geschlossen")
            }
            data += buf.copyOf(r)
            pending = data
        }
        return data
    }

    private class DataUnvalid : Exception()

    private fun decode(msg: TuyaMessage): JsonObject? {
        var p = msg.payload
        if (p.isEmpty()) return null
        when (version) {
            ProtocolVersion.V31 -> if (p.size > 19 && p[0] == '3'.code.toByte() && p[1] == '.'.code.toByte()) {
                // "3.1" + 16 Zeichen MD5-Kennung + Base64(AES-ECB)
                p = try {
                    TuyaCrypto.ecbDecrypt(key, java.util.Base64.getDecoder().decode(p.copyOfRange(19, p.size)))
                } catch (e: IllegalArgumentException) {
                    throw KeyMismatchException("Antwort lässt sich nicht entschlüsseln – Local Key falsch?", e)
                }
            }
            ProtocolVersion.V33 -> {
                if (startsWithVersion(p)) p = p.copyOfRange(15, p.size)
                if (p.isNotEmpty() && p[0] != '{'.code.toByte()) p = decryptOrMismatch(p)
                if (startsWithVersion(p)) p = p.copyOfRange(15, p.size)
            }
            ProtocolVersion.V34 -> {
                p = decryptOrMismatch(p)
                if (startsWithVersion(p)) p = p.copyOfRange(15, p.size)
            }
            ProtocolVersion.V35 -> if (startsWithVersion(p)) p = p.copyOfRange(15, p.size)
        }
        val text = p.decodeToString()
        if ("data unvalid" in text) throw DataUnvalid()
        if (text.isBlank()) return null
        return runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
    }

    /** Befehl im Format 3.1: "3.1" + MD5(data=…||lpv=3.1||key)[8:24] + Base64(AES-ECB(payload)) */
    private fun encode31(payload: ByteArray): ByteArray {
        val b64 = java.util.Base64.getEncoder().encode(TuyaCrypto.ecbEncrypt(key, payload))
        val md5 = java.security.MessageDigest.getInstance("MD5")
            .digest("data=".toByteArray() + b64 + "||lpv=3.1||".toByteArray() + key)
            .joinToString("") { "%02x".format(it) }.substring(8, 24)
        return "3.1".toByteArray() + md5.toByteArray() + b64
    }

    private fun decryptOrMismatch(p: ByteArray): ByteArray = try {
        TuyaCrypto.ecbDecrypt(key, p)
    } catch (e: IllegalArgumentException) {
        throw KeyMismatchException("Antwort lässt sich nicht entschlüsseln – Local Key falsch?", e)
    }

    private fun startsWithVersion(p: ByteArray) =
        p.size >= 15 && p[0] == '3'.code.toByte() && p[1] == '.'.code.toByte()

    companion object {
        private val NO_HEADER_CMDS = setOf(
            Cmd.DP_QUERY, Cmd.DP_QUERY_NEW, Cmd.HEART_BEAT, 18,
            Cmd.SESS_KEY_NEG_START, Cmd.SESS_KEY_NEG_RESP, Cmd.SESS_KEY_NEG_FINISH,
        )
        private val DEVICE22_DPS = listOf("1", "2", "3", "4", "5", "20", "21", "22", "23", "24", "25", "26")

        /** Holt die DPs aus {"dps":{…}} bzw. (3.4/3.5) {"data":{"dps":{…}}}. */
        fun extractDps(json: JsonObject): JsonObject? {
            (json["dps"] as? JsonObject)?.let { return it }
            return ((json["data"] as? JsonObject)?.get("dps")) as? JsonObject
        }
    }
}

internal fun JsonObject.primitive(k: String): JsonPrimitive? = this[k] as? JsonPrimitive
