package de.lichtlokal.tuya

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Testvektoren, erzeugt mit der Referenzimplementierung tinytuya 1.22.0
 * (pack_message, AESCipher, decrypt_udp, BulbDevice.hsv_to_hexvalue).
 */
class ProtocolVectorsTest {
    private val key = "0123456789abcdef".toByteArray()

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test fun crcFrame() = assertEquals(
        "000055aa000000010000000a0000000f7b2261223a317d309654e80000aa55",
        hex(TuyaFrame.pack55AA(1, 10, """{"a":1}""".toByteArray())),
    )

    @Test fun hmacFrame() = assertEquals(
        "000055aa000000050000000d0000002968656c6c6f162000e1672bfc26de990928a4e4fd7887ce7858de9d87cc241721c85985476f0000aa55",
        hex(TuyaFrame.pack55AA(5, 13, "hello".toByteArray(), hmacKey = key)),
    )

    private val gcmVector =
        "0000669900000000000700000008000000336162636465666768696a6b6ce5d27cb528873dd52a128e41d40cef2b30619e925d864e3a8120ed4472a914c6e9a49b902b643c00009966"

    @Test fun gcmFrame() = assertEquals(
        gcmVector,
        hex(TuyaFrame.pack6699(7, 8, """{"dps":{"20":true}}""".toByteArray(), key, "abcdefghijkl".toByteArray(), retcode = 0)),
    )

    @Test fun gcmUnpack() {
        val m = TuyaFrame.unpack(unhex(gcmVector), key)
        assertEquals(7, m.seqno); assertEquals(8, m.cmd); assertEquals(0, m.retcode)
        assertEquals("""{"dps":{"20":true}}""", m.payload.decodeToString())
        assertEquals(unhex(gcmVector).size, TuyaFrame.totalLength(unhex(gcmVector)))
    }

    @Test fun ecb() {
        val enc = TuyaCrypto.ecbEncrypt(key, """{"dps":{"1":true}}""".toByteArray())
        assertEquals("c27ee03f8be481e63320de7dc6eb429664215f365b0dad6b2ac8fab15b1d40bd", hex(enc))
        assertEquals("""{"dps":{"1":true}}""", TuyaCrypto.ecbDecrypt(key, enc).decodeToString())
    }

    /** 3.1-Befehl, erzeugt mit tinytuya 1.22.0 (Device(version=3.1)._encode_message, CONTROL, seqno 1). */
    @Test fun protocol31ControlFrameMatchesTinytuya() {
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val received = java.util.concurrent.CompletableFuture<ByteArray>()
        kotlin.concurrent.thread(isDaemon = true) {
            server.accept().use { s -> val buf = ByteArray(4096); val n = s.getInputStream().read(buf); received.complete(buf.copyOf(n)) }
        }
        server.use {
            TuyaClient("bf31", "0123456789abcdef", "127.0.0.1", ProtocolVersion.V31, it.localPort, 300).use { c ->
                runCatching { c.set(mapOf("1" to JsonPrimitive(true))) }
            }
        }
        val frame = received.get(3, java.util.concurrent.TimeUnit.SECONDS)
        // Nutzdaten enthalten einen Zeitstempel – daher Aufbau prüfen und mit tinytuya-Verfahren gegenrechnen
        val payload = TuyaFrame.unpack(frame, null, hasRetcode = false).payload.decodeToString()
        assertTrue(payload.startsWith("3.1") && payload.length > 19)
        val b64 = payload.substring(19)
        val md5 = java.security.MessageDigest.getInstance("MD5")
            .digest("data=$b64||lpv=3.1||0123456789abcdef".toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals(md5.substring(8, 24), payload.substring(3, 19))
        val json = TuyaCrypto.ecbDecrypt("0123456789abcdef".toByteArray(), java.util.Base64.getDecoder().decode(b64)).decodeToString()
        assertTrue(json.contains("\"dps\":{\"1\":true}"))
        // Bekannter tinytuya-Rahmen für festen Inhalt: Prüfsumme/Aufbau identisch auswertbar
        val tt = unhex("000055aa00000001000000070000005b332e313561313161313832353362336435663669524c3062375871683747314e70707939525039414548376a76634b634b4a376b36666e542f3531516d4d4441417272542f55644b5269506775536859714832ac0272e00000aa55")
        val ttPayload = TuyaFrame.unpack(tt, null, hasRetcode = false)
        assertTrue(ttPayload.checksumOk)
        val ttB64 = ttPayload.payload.decodeToString().substring(19)
        assertEquals("""{"devId":"bf31","dps":{"1":true}}""",
            TuyaCrypto.ecbDecrypt("0123456789abcdef".toByteArray(), java.util.Base64.getDecoder().decode(ttB64)).decodeToString())
    }

    @Test fun udpKey() = assertEquals("6c1ec8e2bb9bb59ab50b0daf649b410a", hex(TuyaCrypto.UDP_KEY))

    @Test fun udpBroadcast33() {
        val d = Discovery.parse(unhex(
            "000055aa0000000000000013000000ac000000002a9f8305368a6a303dfe78a9cb5fc15258d69e7cc9972f94a58f4f5b5f1781f56d8105b14a4a946e2d8e77d65d7efb829a718c4835260a49668cc554c3ac4a8140a8a77e36f5d0a70b990c960058c5ab90699607412627943fb4b2d6c4c7e33820f75b577c3e8adc920904485c4079305395115198ae4cc5ac3f2575bd37b95014253813b665de6cb94f1e93dbb13a8601378ecd7f81a8553c8a5f24f1cbb1c532fc08220000aa55"
        ))
        assertEquals(DiscoveredDevice("bf1234567890abcdef", "192.168.1.50", "3.3", "keyabc"), d)
    }

    @Test fun udpBroadcast35() {
        val d = Discovery.parse(unhex(
            "000066990000000000000000001300000074303132333435363738396162042ce52c1986e9abb3beca506192eb2c2e31cc3ab3a68818265fa1b233b3648b1b00c2b57c332c3546d4605943c8e1aaf88641e9814d62a7c638b9f563295ac07745d523f23d42b382ce2f38d2d734e3e13ad6ce3e3b81066f2ce4e5bfa0a72723ab9ae7dffce0cf00009966"
        ))
        assertEquals(DiscoveredDevice("bf35abcdef", "192.168.1.51", "3.5", "pk35"), d)
    }

    @Test fun colourEncoding() {
        assertEquals("007801f403e8", BulbCodec.encodeColour(BulbScheme.B, 120f, 0.5f, 1f))
        assertEquals("ff00000000ffff", BulbCodec.encodeColour(BulbScheme.A, 0f, 1f, 1f))
        val (h, s, v) = BulbCodec.parseColour(BulbScheme.B, "007801f403e8")!!
        assertEquals(120f, h); assertEquals(0.5f, s); assertEquals(1f, v)
    }

    @Test fun bulbDetectionAndParsing() {
        // Beispielstatus aus der tinytuya-Dokumentation (Sylvania BR30, v3.3, RGB+CCT)
        val dps = Json.parseToJsonElement(
            """{"20":true,"21":"colour","22":750,"23":278,"24":"00f003e803e8","25":"000e0d0000000000000000c803e8","26":0}"""
        ).jsonObject
        val scheme = BulbScheme.detect(dps)
        assertEquals(BulbScheme.B, scheme)
        val st = BulbCodec.parse(scheme!!, dps)
        assertTrue(st.on); assertEquals(LightMode.COLOUR, st.mode)
        assertEquals(240f, st.hue); assertEquals(1f, st.saturation)
        assertEquals(0.278f, st.warmth, 0.001f)
        assertEquals(BulbScheme.C, BulbScheme.detect(Json.parseToJsonElement("""{"1":true,"2":25,"3":0}""").jsonObject))
        assertEquals(BulbScheme.A, BulbScheme.detect(Json.parseToJsonElement("""{"1":true,"2":"white","3":255}""").jsonObject))
        val white = BulbCodec.white(BulbScheme.B, 1f, 0f)
        assertEquals(JsonPrimitive(1000), white["22"]); assertEquals(JsonPrimitive(0), white["23"])
        assertEquals(JsonPrimitive("white"), white["21"])
    }

    @Test fun backupRoundTrip() {
        val d = ImportedDevice("bf01", "Flur", "abcdefghijklmnop", "192.168.0.9", "3.5", "dj", 2200, 6000)
        assertEquals(listOf(d), DeviceImport.parse(DeviceImport.export(listOf(d))))
    }

    @Test fun importDevicesJson() {
        val list = DeviceImport.parse(
            """[{"name":"Flur","id":"bf01","key":"abcdefghijklmnop","mac":"x","category":"dj","ip":"192.168.0.9","version":"3.4"},
               {"name":"Sensor","id":"a2","key":"abcdefghijklmnop","sub":true},
               {"name":"ohne Key","id":"c3"}]"""
        )
        assertEquals(1, list.size)
        assertEquals(ImportedDevice("bf01", "Flur", "abcdefghijklmnop", "192.168.0.9", "3.4", "dj"), list[0])
    }
}
