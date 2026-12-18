package de.lichtlokal.tuya

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FritzBoxTest {

    /** Rechenbeispiel aus RFC 2617, Abschnitt 3.5. */
    @Test fun digestMatchesRfc2617Example() {
        val challenge = """Digest realm="testrealm@host.com", qop="auth,auth-int", nonce="dcd98b7102dd2f0e8b11d0f600bfb0c093", opaque="5ccc069c403ebaf9f0171e9517f40e41""""
        val auth = HttpDigest.authorization(challenge, "Mufasa", "Circle Of Life", "GET", "/dir/index.html", cnonce = "0a4f113b")
        assertTrue("response=\"6629fae49393a05397450978507c4ef1\"" in auth, auth)
        assertTrue("opaque=\"5ccc069c403ebaf9f0171e9517f40e41\"" in auth)
    }

    /** Simulierte FRITZ!Box: Gerätebeschreibung, Digest-Anmeldung, Sperren/Abfragen je IP. */
    private class FakeFritz(val user: String, val password: String, val profileDenies: Set<String> = emptySet()) : AutoCloseable {
        val blocked = mutableMapOf<String, Boolean>()
        val calls = mutableListOf<String>()
        private val nonce = "abc123"
        val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/tr64desc.xml") { ex ->
                val b = """<root><device><serviceList>
                    <service><serviceType>urn:dslforum-org:service:Hosts:1</serviceType><controlURL>/upnp/control/hosts</controlURL></service>
                    <service><serviceType>urn:dslforum-org:service:X_AVM-DE_HostFilter:1</serviceType><controlURL>/upnp/control/x_hostfilter</controlURL></service>
                    </serviceList></device></root>""".toByteArray()
                ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
            }
            createContext("/upnp/control/x_hostfilter") { ex ->
                val body = ex.requestBody.readBytes().decodeToString()
                val auth = ex.requestHeaders.getFirst("Authorization")
                val ok = auth != null && run {
                    val p = HttpDigest.parse(auth)
                    val ha1 = HttpDigest.md5("${p["username"]}:F!Box SOAP-Auth:$password")
                    val ha2 = HttpDigest.md5("POST:${p["uri"]}")
                    p["username"] == user && p["response"] == HttpDigest.md5("$ha1:$nonce:${p["nc"]}:${p["cnonce"]}:auth:$ha2")
                }
                if (!ok) {
                    ex.responseHeaders.add("WWW-Authenticate", """Digest realm="F!Box SOAP-Auth", nonce="$nonce", algorithm=MD5, qop="auth"""")
                    ex.sendResponseHeaders(401, -1); ex.close(); return@createContext
                }
                val action = ex.requestHeaders.getFirst("SOAPAction").substringAfter('#').trim('"')
                val ip = Regex("<NewIPv4Address>(.*?)</NewIPv4Address>").find(body)!!.groupValues[1]
                calls += "$action $ip"
                val resp = when (action) {
                    "DisallowWANAccessByIP" -> {
                        blocked[ip] = Regex("<NewDisallow>(.*?)</NewDisallow>").find(body)!!.groupValues[1] == "1"
                        "<u:DisallowWANAccessByIPResponse/>"
                    }
                    "GetWANAccessByIP" -> {
                        val d = blocked[ip] == true
                        val access = if (d || ip in profileDenies) "denied" else "granted"
                        "<u:GetWANAccessByIPResponse><NewDisallow>${if (d) 1 else 0}</NewDisallow><NewWANAccess>$access</NewWANAccess></u:GetWANAccessByIPResponse>"
                    }
                    else -> error(action)
                }
                val b = "<s:Envelope><s:Body>$resp</s:Body></s:Envelope>".toByteArray()
                ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
            }
            start()
        }
        val url get() = "http://127.0.0.1:${server.address.port}"
        override fun close() = server.stop(0)
    }

    @Test fun blocksAndUnblocksViaTr064() {
        FakeFritz("licht", "geheim").use { f ->
            val box = FritzBoxHostFilter(f.url, "licht", "geheim")
            box.setBlocked("192.168.178.24", true)
            assertEquals(WanAccess(true, "denied"), box.wanAccess("192.168.178.24"))
            box.setBlocked("192.168.178.24", false)
            assertTrue(box.wanAccess("192.168.178.24").granted)
        }
    }

    @Test fun wrongPasswordIsReported() {
        FakeFritz("licht", "geheim").use { f ->
            val e = assertFailsWith<FritzBoxException> { FritzBoxHostFilter(f.url, "licht", "falsch").setBlocked("1.2.3.4", true) }
            assertTrue("Kennwort" in e.message!!)
        }
    }

    // ------------------------------------------------------------ Freigabe-Logik

    private class RecordingFilter(val denyByProfile: Boolean = false) : HostFilter {
        val log = mutableListOf<String>()
        var blocked = true
        override fun setBlocked(ip: String, blocked: Boolean) { this.blocked = blocked; log += if (blocked) "sperren" else "freigeben" }
        override fun wanAccess(ip: String) = WanAccess(blocked, if (blocked || denyByProfile) "denied" else "granted")
    }

    @Test fun gateBlocksAgainImmediatelyWhenLampAnswers() {
        val f = RecordingFilter()
        var tries = 0
        val r = InternetGate(f, sleep = {}).withTemporaryAccess("ip") {
            tries++
            f.log += "probe $tries"
            if (tries < 3) null else "status"
        }
        assertEquals("status", r)
        // nach der erfolgreichen Abfrage wird sofort gesperrt – keine weitere Abfrage dazwischen
        assertEquals(listOf("freigeben", "probe 1", "probe 2", "probe 3", "sperren"), f.log)
        assertTrue(f.blocked)
    }

    @Test fun gateBlocksAgainOnTimeout() {
        val f = RecordingFilter()
        var now = 0L
        val r = InternetGate(f, sleep = { now += it }, clock = { now }).withTemporaryAccess("ip", maxWaitMs = 10_000) { null }
        assertNull(r)
        assertTrue(f.blocked)
        assertEquals("sperren", f.log.last())
    }

    @Test fun gateReportsProfileBlockAndStaysBlocked() {
        val f = RecordingFilter(denyByProfile = true)
        var now = 0L
        // Lampe antwortet nicht, und die FRITZ!Box meldet weiter „gesperrt“ → Hinweis auf Zugangsprofil
        val e = assertFailsWith<FritzBoxException> {
            InternetGate(f, sleep = { now += it }, clock = { now }).withTemporaryAccess("ip", maxWaitMs = 10_000) { null }
        }
        assertTrue("Zugangsprofil" in e.message!!)
        assertTrue(f.blocked)
    }

    /** Die FRITZ!Box meldet die Freigabe erst verzögert – die App fragt trotzdem sofort die Lampe ab. */
    @Test fun gateWaitsForDelayedUnblock() {
        var queries = 0
        val f = object : HostFilter {
            var blocked = true
            override fun setBlocked(ip: String, blocked: Boolean) { this.blocked = blocked }
            override fun wanAccess(ip: String): WanAccess {
                queries++
                return WanAccess(blocked, if (blocked || queries < 3) "denied" else "granted")
            }
        }
        assertEquals("ok", InternetGate(f, sleep = {}).withTemporaryAccess("ip") { "ok" })
        assertTrue(f.blocked)
    }

    /** Scheitert das Zurücksperren, bleibt das Ergebnis erhalten und die Freigabe wird als offen gemeldet. */
    @Test fun failedReblockDoesNotHideSuccess() {
        var blockAttempts = 0
        val failed = mutableListOf<String>()
        val f = object : HostFilter {
            override fun setBlocked(ip: String, blocked: Boolean) {
                if (blocked) { blockAttempts++; throw FritzBoxException("FRITZ!Box beschäftigt") }
            }
            override fun wanAccess(ip: String) = WanAccess(false, "granted")
        }
        val r = InternetGate(f, sleep = {}, onReblockFailed = { ip, _ -> failed += ip }).withTemporaryAccess("ip") { "antwortet" }
        assertEquals("antwortet", r)
        assertEquals(3, blockAttempts)
        assertEquals(listOf("ip"), failed)
    }

    @Test fun gateRecordsOpenUnblocksForCrashSafety() {
        val open = mutableSetOf<String>()
        InternetGate(RecordingFilter(), sleep = {}, onUnblocked = { open += it }, onBlocked = { open -= it })
            .withTemporaryAccess("192.168.178.24") { assertEquals(setOf("192.168.178.24"), open); "ok" }
        assertTrue(open.isEmpty())
    }
}
