package de.lichtlokal.tuya

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest

/** Rechenzentren der Tuya-Entwicklerplattform (muss zu dem des Cloud-Projekts passen). */
enum class TuyaRegion(val label: String, val host: String) {
    EU("Mitteleuropa", "openapi.tuyaeu.com"),
    EU_WEST("Westeuropa", "openapi-weaz.tuyaeu.com"),
    US("USA West", "openapi.tuyaus.com"),
    US_EAST("USA Ost", "openapi-ueaz.tuyaus.com"),
    CN("China", "openapi.tuyacn.com"),
    IN("Indien", "openapi.tuyain.com"),
    SG("Singapur", "openapi-sg.iotbing.com"),
}

class TuyaCloudException(message: String) : IOException(message)

/**
 * Einmaliger Abruf der Local Keys aus der Tuya-Cloud über die offizielle Entwickler-Schnittstelle
 * (OpenAPI), wie ihn auch „python -m tinytuya wizard“ durchführt – nur ohne PC.
 *
 * Es werden genau zwei Arten von Anfragen gestellt: Zugangstoken holen und die Geräteliste aller
 * mit dem Cloud-Projekt verknüpften App-Konten lesen. Es wird nichts verändert. Das Access Secret
 * wird nur zum Signieren benutzt und nie übertragen.
 *
 * Signaturverfahren: https://developer.tuya.com/en/docs/iot/singnature?id=Ka43a5mtx1gsc
 */
class TuyaCloudImport(
    private val accessId: String,
    private val accessSecret: String,
    private val baseUrl: String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(accessId: String, accessSecret: String, region: TuyaRegion) :
        this(accessId.trim(), accessSecret.trim(), "https://${region.host}")

    private var token: String? = null

    /** Liefert alle Geräte (mit Local Key) der verknüpften App-Konten. Blockiert – nicht im UI-Thread aufrufen. */
    fun fetchDevices(): List<ImportedDevice> {
        token = null
        val tok = request("/v1.0/token", sortedMapOf("grant_type" to "1"))
        token = ((tok["result"] as? JsonObject)?.get("access_token") as? JsonPrimitive)?.content
            ?: throw TuyaCloudException("Kein Zugangstoken erhalten")

        val devices = mutableListOf<ImportedDevice>()
        var lastRowKey: String? = null
        repeat(MAX_PAGES) {
            val q = sortedMapOf("size" to "50")
            lastRowKey?.let { q["last_row_key"] = it }
            val res = request("/v1.0/iot-01/associated-users/devices", q)["result"] as? JsonObject
                ?: throw TuyaCloudException("Unerwartete Antwort der Tuya-Cloud")
            (res["devices"] as? JsonArray)?.forEach { el -> (el as? JsonObject)?.let(::toDevice)?.let(devices::add) }
            val more = (res["has_more"] as? JsonPrimitive)?.booleanOrNull == true
            lastRowKey = (res["last_row_key"] as? JsonPrimitive)?.content
            if (!more || lastRowKey.isNullOrEmpty()) return devices
        }
        return devices
    }

    private fun toDevice(o: JsonObject): ImportedDevice? {
        fun s(k: String) = (o[k] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
        val id = s("id") ?: return null
        val key = s("local_key") ?: return null
        // "ip" ist hier die öffentliche Internetadresse des Anschlusses – im WLAN nutzlos, daher bewusst ignoriert.
        // Die lokale IP und die Protokollversion findet die App per Suche im WLAN.
        return ImportedDevice(id = id, name = s("name") ?: id, localKey = key, ip = null, version = null, category = s("category"))
    }

    private fun request(path: String, query: Map<String, String>): JsonObject {
        val t = clock().toString()
        val qs = query.entries.joinToString("&") { "${it.key}=${it.value}" }
        val signPath = if (qs.isEmpty()) path else "$path?$qs"
        val sign = sign(t, signPath)
        val encoded = query.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        val url = URI("$baseUrl$path" + if (encoded.isEmpty()) "" else "?$encoded").toURL()
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000; conn.readTimeout = 15_000
            conn.setRequestProperty("client_id", accessId)
            conn.setRequestProperty("sign", sign)
            conn.setRequestProperty("t", t)
            conn.setRequestProperty("sign_method", "HMAC-SHA256")
            token?.let { conn.setRequestProperty("access_token", it) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.use { it.readBytes().decodeToString() } ?: ""
            val json = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
                ?: throw TuyaCloudException("Tuya-Cloud antwortet nicht verständlich (HTTP $code)")
            if ((json["success"] as? JsonPrimitive)?.booleanOrNull != true) {
                val c = (json["code"] as? JsonPrimitive)?.content
                val msg = (json["msg"] as? JsonPrimitive)?.content ?: "unbekannter Fehler"
                throw TuyaCloudException(explain(c, msg))
            }
            return json
        } finally {
            conn.disconnect()
        }
    }

    /** HMAC-SHA256 über client_id [+ access_token] + t + Methode, Inhalts-Hash, Kopfzeilen und Pfad. */
    internal fun sign(t: String, signPath: String): String {
        val emptyBodySha = MessageDigest.getInstance("SHA-256").digest(ByteArray(0)).joinToString("") { "%02x".format(it) }
        val stringToSign = "GET\n$emptyBodySha\n\n$signPath"
        val payload = accessId + (token ?: "") + t + stringToSign
        return TuyaCrypto.hmacSha256(accessSecret.toByteArray(), payload.toByteArray())
            .joinToString("") { "%02X".format(it) }
    }

    internal fun setTokenForTest(t: String?) { token = t }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun explain(code: String?, msg: String): String = when (code) {
        "1004" -> "Signatur ungültig – Access ID oder Access Secret falsch kopiert? ($msg)"
        "1010", "1011" -> "Zugangstoken ungültig – bitte erneut versuchen ($msg)"
        "1106" -> "Keine Berechtigung – ist das Tuya-App-Konto mit dem Cloud-Projekt verknüpft, " +
            "und stimmt das Rechenzentrum? ($msg)"
        "28841001" -> "Im Cloud-Projekt ist der Dienst „IoT Core“ nicht abonniert. Auf platform.tuya.com im Projekt " +
            "unter „Service API“ → „Go to Authorize“ „IoT Core“ und „Authorization“ abonnieren (kostenlose Trial Edition, " +
            "Pop-up-Blocker ausschalten) und es danach erneut versuchen. ($msg)"
        else -> "Tuya-Cloud: $msg" + (code?.let { " (Code $it)" } ?: "") +
            " – häufige Ursachen: falsches Rechenzentrum oder abgelaufener kostenloser Testzeitraum des Cloud-Projekts"
    }

    companion object {
        private const val MAX_PAGES = 40
    }
}
