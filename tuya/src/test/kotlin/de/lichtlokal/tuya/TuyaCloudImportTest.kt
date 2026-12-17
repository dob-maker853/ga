package de.lichtlokal.tuya

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class TuyaCloudImportTest {
    /** Signaturen erzeugt mit tinytuya 1.22.0 (Cloud._tuyaplatform, neuer Signaturalgorithmus). */
    @Test fun signaturesMatchTinytuya() {
        val c = TuyaCloudImport("myaccessid", "mysecret", "https://example.invalid")
        assertEquals("AC7C2467258493E105970319160BD9C9422F70DF1C531537E42FE8FCBE6960AC",
            c.sign("1700000000123", "/v1.0/token?grant_type=1"))
        c.setTokenForTest("TOKEN123")
        assertEquals("C049D7A2DBF6FA26C1C249F0ACEFCC39A666B3903A4B17C3CA5B9D7912FA0EFB",
            c.sign("1700000000123", "/v1.0/iot-01/associated-users/devices?size=50"))
        assertEquals("47D8531AD41A9D52DE5C75AD5F01DDB64DFB4B349D50EE3A2BF7E2A7DC491645",
            c.sign("1700000000123", "/v1.0/iot-01/associated-users/devices?last_row_key=ABC&size=50"))
    }

    /** Vollständiger Ablauf gegen einen simulierten Tuya-Server: Token, zwei Seiten Geräteliste, Signaturprüfung. */
    @Test fun fetchesAllPagesAndChecksSignatures() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val checker = TuyaCloudImport("id1", "sec1", "http://unused")
        server.createContext("/") { ex ->
            val h = ex.requestHeaders
            val t = h.getFirst("t")
            val signPath = ex.requestURI.rawPath + (ex.requestURI.rawQuery?.let { "?$it" } ?: "")
            checker.setTokenForTest(h.getFirst("access_token"))
            val ok = h.getFirst("client_id") == "id1" && h.getFirst("sign") == checker.sign(t, signPath) &&
                h.getFirst("secret") == null
            val body = when {
                !ok -> """{"success":false,"code":1004,"msg":"sign invalid"}"""
                ex.requestURI.path == "/v1.0/token" -> """{"success":true,"result":{"access_token":"TK","expire_time":7200}}"""
                ex.requestURI.rawQuery == "size=50" ->
                    """{"success":true,"result":{"has_more":true,"last_row_key":"R1","devices":[
                       {"id":"bf1","name":"Flur","local_key":"abcdefghijklmnop","category":"dj","ip":"84.1.2.3"}]}}"""
                else ->
                    """{"success":true,"result":{"has_more":false,"devices":[
                       {"id":"bf2","name":"Bad","local_key":"ponmlkjihgfedcba","category":"dj"},
                       {"id":"zz","name":"ohne Key"}]}}"""
            }.toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val list = TuyaCloudImport("id1", "sec1", base).fetchDevices()
            assertEquals(listOf("bf1", "bf2"), list.map { it.id })
            assertEquals("abcdefghijklmnop", list[0].localKey)
            assertNull(list[0].ip) // öffentliche IP darf nicht als WLAN-Adresse übernommen werden
            val e = assertFailsWith<TuyaCloudException> { TuyaCloudImport("id1", "falsch", base).fetchDevices() }
            assert(e.message!!.contains("Signatur ungültig"))
        } finally {
            server.stop(0)
        }
    }
}
