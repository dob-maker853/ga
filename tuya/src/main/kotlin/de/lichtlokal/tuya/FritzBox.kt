package de.lichtlokal.tuya

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

/** Sperren/Freigeben des Internetzugangs einzelner Geräte im Router. */
interface HostFilter {
    fun setBlocked(ip: String, blocked: Boolean)
    /** Tatsächlicher Zugang des Geräts, so wie der Router ihn meldet. */
    fun wanAccess(ip: String): WanAccess
}

/**
 * @param disallowed gerätebezogene Sperre („NewDisallow“)
 * @param access tatsächlicher Zustand: "granted", "denied" oder "error" („NewWANAccess“) – berücksichtigt
 *               auch Zugangsprofile der Kindersicherung
 */
data class WanAccess(val disallowed: Boolean, val access: String?) {
    val granted: Boolean get() = access?.equals("granted", ignoreCase = true) ?: !disallowed
}

class FritzBoxException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * FRITZ!Box-Schnittstelle TR-064, Dienst X_AVM-DE_HostFilter (gerätebezogene Internetsperre der
 * Kindersicherung). Spezifikation: https://fritz.com/fileadmin/user_upload/Global/Service/Schnittstellen/x_hostfilterSCPD.pdf
 *
 * Voraussetzungen in der FRITZ!Box: „Zugriff für Anwendungen zulassen“ und ein Benutzer mit dem Recht
 * „FRITZ!Box Einstellungen“. Anmeldung per HTTP-Digest; alles bleibt im Heimnetz.
 * Blockiert – nicht im UI-Thread aufrufen.
 */
class FritzBoxHostFilter(
    private val baseUrl: String,
    private val user: String,
    private val password: String,
    private val timeoutMs: Int = 6000,
) : HostFilter {
    private var controlPath: String? = null
    private var serviceType = SERVICE_TYPE

    override fun setBlocked(ip: String, blocked: Boolean) {
        soap("DisallowWANAccessByIP", "<NewIPv4Address>${xml(ip)}</NewIPv4Address><NewDisallow>${if (blocked) 1 else 0}</NewDisallow>")
    }

    override fun wanAccess(ip: String): WanAccess {
        val r = soap("GetWANAccessByIP", "<NewIPv4Address>${xml(ip)}</NewIPv4Address>")
        val disallow = tag(r, "NewDisallow")
        return WanAccess(disallow == "1" || disallow.equals("true", true), tag(r, "NewWANAccess"))
    }

    /** Steuer-URL des Dienstes aus der Gerätebeschreibung (tr64desc.xml); Standardpfad als Rückfall. */
    private fun controlPath(): String {
        controlPath?.let { return it }
        val found = runCatching {
            val desc = http("GET", "$baseUrl/tr64desc.xml", null, emptyMap()).second
            Regex("<service>(.*?)</service>", RegexOption.DOT_MATCHES_ALL).findAll(desc)
                .map { it.groupValues[1] }
                .firstOrNull { "X_AVM-DE_HostFilter" in it }
                ?.let { svc ->
                    tag(svc, "serviceType")?.let { serviceType = it }
                    tag(svc, "controlURL")
                }
        }.getOrNull()
        return (found ?: "/upnp/control/x_hostfilter").also { controlPath = it }
    }

    private fun soap(action: String, args: String): String {
        val body = """<?xml version="1.0" encoding="utf-8"?>""" +
            """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">""" +
            """<s:Body><u:$action xmlns:u="$serviceType">$args</u:$action></s:Body></s:Envelope>"""
        val headers = mapOf(
            "Content-Type" to "text/xml; charset=\"utf-8\"",
            "SOAPAction" to "\"$serviceType#$action\"",
        )
        val url = baseUrl + controlPath()
        var (code, text, challenge) = http("POST", url, body, headers)
        if (code == 401 && challenge != null) {
            val auth = HttpDigest.authorization(challenge, user, password, "POST", URI(url).rawPath)
            val r = http("POST", url, body, headers + ("Authorization" to auth))
            code = r.first; text = r.second
        }
        when {
            code == 401 -> throw FritzBoxException("FRITZ!Box: Benutzername oder Kennwort falsch")
            code in 200..299 -> return text
            "<errorCode>606</errorCode>" in text || "Action Not Authorized" in text ->
                throw FritzBoxException("FRITZ!Box: Dem Benutzer fehlt das Recht „FRITZ!Box Einstellungen“")
            else -> throw FritzBoxException("FRITZ!Box antwortet mit Fehler $code" +
                (tag(text, "errorDescription")?.let { ": $it" } ?: ""))
        }
    }

    /** @return Statuscode, Antworttext, WWW-Authenticate-Kopfzeile */
    private fun http(method: String, url: String, body: String?, headers: Map<String, String>): Triple<Int, String, String?> {
        val c = try {
            URI(url).toURL().openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw FritzBoxException("Ungültige FRITZ!Box-Adresse", e)
        }
        try {
            c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
            c.requestMethod = method
            c.instanceFollowRedirects = false
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (body != null) {
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() } ?: ""
            return Triple(code, text, c.getHeaderField("WWW-Authenticate"))
        } catch (e: IOException) {
            throw FritzBoxException("FRITZ!Box nicht erreichbar (${e.message}) – ist „Zugriff für Anwendungen zulassen“ eingeschaltet?", e)
        } finally {
            c.disconnect()
        }
    }

    companion object {
        const val SERVICE_TYPE = "urn:dslforum-org:service:X_AVM-DE_HostFilter:1"
        const val DEFAULT_URL = "http://fritz.box:49000"

        private fun tag(xml: String, name: String): String? =
            Regex("<(?:\\w+:)?$name>(.*?)</(?:\\w+:)?$name>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)?.trim()

        private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}

/** HTTP-Digest-Anmeldung (RFC 7616, MD5, qop=auth) – so meldet sich auch die FRITZ!Box-TR-064-Schnittstelle an. */
object HttpDigest {
    fun authorization(
        challenge: String, user: String, password: String, method: String, uri: String,
        cnonce: String = TuyaCrypto.randomBytes(8).joinToString("") { "%02x".format(it) }, nc: String = "00000001",
    ): String {
        val p = parse(challenge)
        val realm = p["realm"] ?: ""
        val nonce = p["nonce"] ?: ""
        val qop = p["qop"]?.split(',')?.map { it.trim() }?.firstOrNull { it == "auth" }
        val ha1 = md5("$user:$realm:$password")
        val ha2 = md5("$method:$uri")
        val response = if (qop != null) md5("$ha1:$nonce:$nc:$cnonce:$qop:$ha2") else md5("$ha1:$nonce:$ha2")
        return buildString {
            append("Digest username=\"$user\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$uri\", response=\"$response\"")
            p["opaque"]?.let { append(", opaque=\"$it\"") }
            append(", algorithm=MD5")
            if (qop != null) append(", qop=$qop, nc=$nc, cnonce=\"$cnonce\"")
        }
    }

    fun parse(challenge: String): Map<String, String> =
        Regex("(\\w+)=(?:\"([^\"]*)\"|([^,\\s]+))").findAll(challenge.removePrefix("Digest").trim())
            .associate { m -> m.groupValues[1].lowercase() to (m.groupValues[2].ifEmpty { m.groupValues[3] }) }

    fun md5(s: String): String = MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}

/**
 * Gibt einer einzelnen Lampe kurz Internetzugang, bis sie lokal antwortet – und sperrt sie im selben
 * Moment wieder, in dem [probe] Erfolg meldet (noch bevor das Ergebnis weiterverarbeitet wird).
 *
 * @param onUnblocked / [onBlocked] Rückmeldungen, z. B. um offene Freigaben zu merken (Absturzsicherung)
 */
class InternetGate(
    private val filter: HostFilter,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val onUnblocked: (String) -> Unit = {},
    private val onBlocked: (String) -> Unit = {},
    /** Zurücksperren ist auch nach Wiederholungen gescheitert – die Freigabe bleibt als „offen“ gemerkt. */
    private val onReblockFailed: (String, Exception) -> Unit = { _, _ -> },
) {
    private fun reblock(ip: String) {
        var last: Exception? = null
        repeat(3) { attempt ->
            try {
                filter.setBlocked(ip, true)
                onBlocked(ip)
                return
            } catch (e: Exception) {
                last = e
                if (attempt < 2) sleep(1000)
            }
        }
        onReblockFailed(ip, last!!)
    }

    fun <T : Any> withTemporaryAccess(ip: String, maxWaitMs: Long = 300_000, intervalMs: Long = 3000, probe: () -> T?): T? {
        onUnblocked(ip)
        try {
            filter.setBlocked(ip, false)
            // Maßgeblich ist, ob die *Lampe* antwortet – nicht, wann die FRITZ!Box die Freigabe meldet
            // (das kann dauern). Daher sofort die Lampe abfragen.
            val deadline = clock() + maxWaitMs
            while (true) {
                val r = runCatching(probe).getOrNull()
                if (r != null) return r
                if (clock() >= deadline) break
                sleep(intervalMs)
            }
            // Keine Antwort: Lag es an einer Sperre, die die App nicht aufheben kann?
            val state = runCatching { filter.wanAccess(ip) }.getOrNull()
            if (state != null && !state.granted) {
                throw FritzBoxException(
                    "Die FRITZ!Box gibt den Internetzugang nicht frei (Zustand: ${state.access ?: "gesperrt"}, " +
                        "Gerätesperre ${if (state.disallowed) "an" else "aus"}). " +
                        "Vermutlich ist für die Lampe ein Zugangsprofil „gesperrt“ eingestellt – bitte in der " +
                        "Kindersicherung auf „Standard“ stellen; die App sperrt die Lampe selbst.",
                )
            }
            return null
        } finally {
            // sofort wieder sperren – bei Erfolg, Zeitüberschreitung oder Fehler. Ein Fehler beim Zurücksperren
            // darf das Ergebnis (z. B. „Lampe antwortet“) nicht verdecken: mehrfach versuchen, sonst melden.
            reblock(ip)
        }
    }
}
