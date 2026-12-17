package de.lichtlokal.tuya

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.DataInputStream
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Simuliert eine Tuya-Lampe (Serverseite des Protokolls) und prüft den Client dagegen. */
class FakeDeviceTest {
    private val localKey = "0123456789abcdef"

    internal class FakeBulb(val version: ProtocolVersion, keyStr: String, port: Int = 0, val deviceId: String = "bf00") : AutoCloseable {
        val server = ServerSocket(port, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val realKey = keyStr.toByteArray()
        val dps = linkedMapOf<String, JsonElement>(
            "20" to JsonPrimitive(false), "21" to JsonPrimitive("white"),
            "22" to JsonPrimitive(500), "23" to JsonPrimitive(0), "24" to JsonPrimitive("000003e803e8"),
        )

        init { thread(isDaemon = true) { runCatching { serve() } } }

        @Volatile private var current: java.net.Socket? = null
        /** So viele der nächsten Verbindungen werden sofort hart zurückgesetzt (TCP RST), wie es echte Lampen tun. */
        @Volatile var resetNext = 0
        /** Unverständliche Anfragen mit einer leeren Bestätigung beantworten (statt die Verbindung zu schließen). */
        @Volatile var ackGarbage = false
        /** Vor der Antwort auf eine Statusabfrage eine unaufgeforderte, unvollständige Statusmeldung senden. */
        @Volatile var partialPushBeforeReply = false

        private fun serve() {
            while (!server.isClosed) runCatching {
                server.accept().use {
                    if (resetNext > 0) {
                        resetNext--
                        it.setSoLinger(true, 0) // close() sendet RST statt FIN
                        it.getInputStream().read(ByteArray(64)) // erst die Anfrage abwarten, dann zurücksetzen
                        return@runCatching
                    }
                    current = it; handle(it)
                }
            }
        }

        /** Simuliert, dass die Lampe offene Verbindungen schließt (Neustart, Leerlauf). */
        fun dropConnections() { runCatching { current?.close() } }

        private fun handle(s: java.net.Socket) {
            val inp = DataInputStream(s.getInputStream()); val out = s.getOutputStream()
            var key = realKey
            var seq = 100
            var localNonce = ByteArray(0)
            val remoteNonce = TuyaCrypto.randomBytes(16)
            fun reply(cmd: Int, payload: ByteArray, withHeader: Boolean = false) {
                val frame = when (version) {
                    // 3.1: Antworten auf Abfragen im Klartext, Statusmeldungen wie Befehle verschlüsselt
                    ProtocolVersion.V31 -> TuyaFrame.pack55AA(seq++, cmd, if (withHeader) encode31(payload) else payload, retcode = 0)
                    // 3.3: Versionskopf steht unverschlüsselt vor dem Chiffretext
                    ProtocolVersion.V33 -> TuyaFrame.pack55AA(seq++, cmd, if (payload.isEmpty()) payload else
                        (if (withHeader) version.header else ByteArray(0)) + TuyaCrypto.ecbEncrypt(key, payload), retcode = 0)
                    // 3.4/3.5: Versionskopf wird mitverschlüsselt
                    ProtocolVersion.V34 -> TuyaFrame.pack55AA(seq++, cmd,
                        TuyaCrypto.ecbEncrypt(key, (if (withHeader) version.header else ByteArray(0)) + payload), hmacKey = key, retcode = 0)
                    ProtocolVersion.V35 -> TuyaFrame.pack6699(seq++, cmd, (if (withHeader) version.header else ByteArray(0)) + payload, key, retcode = 0)
                }
                out.write(frame); out.flush()
            }
            while (true) {
                val head = ByteArray(TuyaFrame.HEADER_6699); inp.readFully(head)
                val total = TuyaFrame.totalLength(head)
                val rest = ByteArray(total - head.size); inp.readFully(rest)
                val msg = TuyaFrame.unpack(head + rest, if (version == ProtocolVersion.V31 || version == ProtocolVersion.V33) null else key, hasRetcode = false)
                check(msg.checksumOk)
                try {
                    var p = msg.payload
                    // Versionskopf tragen nur Steuerbefehle, nie die (zufälligen) Daten der Schlüsselaushandlung
                    val hasHeader = msg.cmd == Cmd.CONTROL || msg.cmd == Cmd.CONTROL_NEW
                    when (version) {
                        ProtocolVersion.V31 -> if (hasHeader) {
                            p = TuyaCrypto.ecbDecrypt(key, java.util.Base64.getDecoder().decode(p.copyOfRange(19, p.size)))
                        } else {
                            // wie eine echte 3.1-Lampe: verschlüsselte (3.3-)Abfragen versteht sie nicht
                            check(p.firstOrNull() == '{'.code.toByte())
                        }
                        ProtocolVersion.V33 -> { if (hasHeader) p = p.copyOfRange(15, p.size); p = TuyaCrypto.ecbDecrypt(key, p) }
                        ProtocolVersion.V34 -> { p = TuyaCrypto.ecbDecrypt(key, p); if (hasHeader) p = p.copyOfRange(15, p.size) }
                        ProtocolVersion.V35 -> if (hasHeader) p = p.copyOfRange(15, p.size)
                    }
                    when (msg.cmd) {
                        Cmd.SESS_KEY_NEG_START -> { localNonce = p; reply(Cmd.SESS_KEY_NEG_RESP, remoteNonce + TuyaCrypto.hmacSha256(realKey, p)) }
                        Cmd.SESS_KEY_NEG_FINISH -> {
                            check(p.contentEquals(TuyaCrypto.hmacSha256(realKey, remoteNonce)))
                            val x = ByteArray(16) { (localNonce[it].toInt() xor remoteNonce[it].toInt()).toByte() }
                            key = if (version == ProtocolVersion.V34) TuyaCrypto.ecbEncrypt(realKey, x, pad = false)
                            else TuyaCrypto.gcmEncrypt(realKey, localNonce.copyOfRange(0, 12), null, x).copyOfRange(0, 16)
                        }
                        Cmd.DP_QUERY, Cmd.DP_QUERY_NEW -> {
                            if (partialPushBeforeReply) {
                                val partial = buildJsonObject { put("dps", buildJsonObject { put("20", JsonPrimitive(true)) }) }
                                reply(Cmd.STATUS, partial.toString().toByteArray(), withHeader = true)
                            }
                            reply(msg.cmd, buildJsonObject { put("devId", deviceId); put("dps", JsonObject(dps)) }.toString().toByteArray())
                        }
                        Cmd.CONTROL, Cmd.CONTROL_NEW -> {
                            val o = Json.parseToJsonElement(p.decodeToString()).jsonObject
                            val set = TuyaClient.extractDps(o)!!
                            dps.putAll(set)
                            val old = version == ProtocolVersion.V31 || version == ProtocolVersion.V33
                            reply(msg.cmd, ByteArray(0).let { if (old) it else "{}".toByteArray() })
                            val upd = if (old) buildJsonObject { put("dps", set) }
                            else buildJsonObject { put("protocol", 4); put("data", buildJsonObject { put("dps", set) }) }
                            reply(Cmd.STATUS, upd.toString().toByteArray(), withHeader = true)
                        }
                    }
                } catch (e: Exception) {
                    if (!ackGarbage) throw e
                    reply(msg.cmd, ByteArray(0)) // „Fehler-Bestätigung“ ohne Inhalt
                }
            }
        }

        private fun encode31(payload: ByteArray): ByteArray {
            val b64 = java.util.Base64.getEncoder().encode(TuyaCrypto.ecbEncrypt(realKey, payload))
            val md5 = java.security.MessageDigest.getInstance("MD5")
                .digest("data=".toByteArray() + b64 + "||lpv=3.1||".toByteArray() + realKey)
                .joinToString("") { "%02x".format(it) }.substring(8, 24)
            return "3.1".toByteArray() + md5.toByteArray() + b64
        }

        override fun close() = server.close()
    }

    private fun roundTrip(v: ProtocolVersion) = FakeBulb(v, localKey).use { bulb ->
        TuyaClient("bf00", localKey, "127.0.0.1", v, bulb.server.localPort, 3000).use { c ->
            val st = c.status()
            assertEquals(JsonPrimitive(500), st["22"])
            val scheme = BulbScheme.detect(st)!!
            c.set(BulbCodec.colour(scheme, 200f, 0.8f, 0.6f))
            val after = c.status()
            val parsed = BulbCodec.parse(scheme, after)
            assertEquals(LightMode.COLOUR, parsed.mode)
            assertEquals(200f, parsed.hue); assertEquals(0.8f, parsed.saturation)
            assertEquals(true, parsed.on)
        }
    }

    /**
     * Schnelles Hin- und Herschalten auf derselben Verbindung: Die Statusmeldung, die die Lampe nach der
     * Bestätigung des vorigen Befehls schickt, darf nicht als Antwort auf den nächsten gelesen werden.
     */
    private fun quickToggle(v: ProtocolVersion) = FakeBulb(v, localKey).use { bulb ->
        TuyaClient("bf00", localKey, "127.0.0.1", v, bulb.server.localPort, 3000).use { c ->
            c.status()
            for (on in listOf(true, false, true, false)) {
                val reported = c.set(BulbCodec.switch(BulbScheme.B, on))
                reported["20"]?.let { assertEquals(JsonPrimitive(on), it, "Rückmeldung nach Schalten auf $on") }
                Thread.sleep(50) // Statusmeldung der Lampe trifft ein, bevor der nächste Befehl kommt
            }
            assertEquals(JsonPrimitive(false), c.status()["20"])
        }
    }

    /** Eine unvollständige Statusmeldung vor der eigentlichen Antwort darf nicht als vollständiger Status gelten. */
    @Test fun partialPushIsNotMistakenForFullStatus() {
        FakeBulb(ProtocolVersion.V33, localKey).use { bulb ->
            bulb.partialPushBeforeReply = true
            TuyaClient("bf00", localKey, "127.0.0.1", ProtocolVersion.V33, bulb.server.localPort, 2000).use { c ->
                val st = c.status()
                assertEquals(setOf("20", "21", "22", "23", "24"), st.keys)
            }
        }
    }

    @Test fun quickToggle31() = quickToggle(ProtocolVersion.V31)
    @Test fun quickToggle33() = quickToggle(ProtocolVersion.V33)
    @Test fun quickToggle34() = quickToggle(ProtocolVersion.V34)
    @Test fun quickToggle35() = quickToggle(ProtocolVersion.V35)

    @Test fun protocol31() = roundTrip(ProtocolVersion.V31)
    @Test fun protocol33() = roundTrip(ProtocolVersion.V33)
    @Test fun protocol34() = roundTrip(ProtocolVersion.V34)
    @Test fun protocol35() = roundTrip(ProtocolVersion.V35)

    @Test fun wrongKeyIsReported() {
        FakeBulb(ProtocolVersion.V34, localKey).use { bulb ->
            TuyaClient("bf00", "ffffffffffffffff", "127.0.0.1", ProtocolVersion.V34, bulb.server.localPort, 2000).use { c ->
                assertFailsWith<TuyaProtocolException> { c.status() }
            }
        }
    }
}
