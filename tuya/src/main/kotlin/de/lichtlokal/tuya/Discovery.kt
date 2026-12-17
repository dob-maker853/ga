package de.lichtlokal.tuya

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** Ein Gerät, das sich per UDP-Broadcast im WLAN gemeldet hat. */
data class DiscoveredDevice(val id: String, val ip: String, val version: String, val productKey: String?)

/**
 * Tuya-Geräte melden sich alle paar Sekunden per UDP-Broadcast (Port 6666 unverschlüsselt,
 * 6667 verschlüsselt, 7000 für Protokoll 3.5). Diese Meldungen enthalten ID, IP und
 * Protokollversion – nicht aber den Local Key.
 */
object Discovery {
    val PORTS = intArrayOf(6666, 6667, 7000)

    fun parse(packet: ByteArray): DiscoveredDevice? = runCatching {
        val text = decrypt(packet) ?: return null
        val o = Json.parseToJsonElement(text.trim().trimEnd('\u0000')).jsonObject
        val id = (o["gwId"] as? JsonPrimitive)?.content ?: return null
        val ip = (o["ip"] as? JsonPrimitive)?.content ?: return null
        val ver = (o["version"] as? JsonPrimitive)?.content ?: "3.3"
        DiscoveredDevice(id, ip, ver, (o["productKey"] as? JsonPrimitive)?.content)
    }.getOrNull()

    private fun decrypt(packet: ByteArray): String? {
        val p = TuyaFrame.findPrefix(packet)
        if (p != 0) return TuyaCrypto.ecbDecrypt(TuyaCrypto.UDP_KEY, packet).decodeToString()
        val prefix = java.nio.ByteBuffer.wrap(packet).getInt(0)
        return if (prefix == TuyaFrame.PREFIX_6699) {
            TuyaFrame.unpack(packet, TuyaCrypto.UDP_KEY, hasRetcode = null).payload.decodeToString()
        } else {
            val payload = TuyaFrame.unpack(packet, null, hasRetcode = true).payload
            if (payload.firstOrNull() == '{'.code.toByte()) payload.decodeToString()
            else TuyaCrypto.ecbDecrypt(TuyaCrypto.UDP_KEY, payload).decodeToString()
        }
    }

    /** Anfrage an Port 7000, auf die sich Geräte mit Protokoll 3.5 sofort melden. */
    fun requestPacket(ownIp: String): ByteArray {
        val body = buildJsonObject { put("from", "app"); put("ip", ownIp) }.toString().toByteArray()
        return TuyaFrame.pack6699(0, Cmd.REQ_DEVINFO, body, TuyaCrypto.UDP_KEY)
    }
}

/** Eintrag aus einer devices.json, wie sie z. B. „python -m tinytuya wizard“ erzeugt. */
data class ImportedDevice(
    val id: String,
    val name: String,
    val localKey: String,
    val ip: String?,
    val version: String?,
    val category: String?,
    /** nur in Sicherungen von „Licht lokal“ enthalten */
    val kelvinMin: Int? = null,
    val kelvinMax: Int? = null,
)

object DeviceImport {
    /**
     * Schreibt eine Sicherung im Format von devices.json (lesbar auch für tinytuya) – ergänzt um den
     * Kelvin-Bereich. Enthält die Local Keys!
     */
    fun export(devices: List<ImportedDevice>): String = JsonArray(devices.map { d ->
        kotlinx.serialization.json.buildJsonObject {
            put("name", d.name); put("id", d.id); put("key", d.localKey); put("category", d.category ?: "dj")
            d.ip?.let { put("ip", it) }; d.version?.let { put("version", it) }
            d.kelvinMin?.let { put("kmin", it) }; d.kelvinMax?.let { put("kmax", it) }
        }
    }).toString()

    /** Liest eine devices.json (Array von Objekten mit mindestens "id" und "key"). */
    fun parse(json: String): List<ImportedDevice> {
        val root = Json.parseToJsonElement(json)
        val arr = when (root) {
            is JsonArray -> root
            is JsonObject -> (root["devices"] as? JsonArray) ?: (root["result"] as? JsonArray) ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            fun s(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
            val id = s("id") ?: return@mapNotNull null
            val key = s("key") ?: s("local_key") ?: return@mapNotNull null
            if (o["sub"] == JsonPrimitive(true)) return@mapNotNull null // Zigbee-Untergeräte: nicht direkt per WLAN erreichbar
            ImportedDevice(
                id = id,
                name = s("name") ?: id,
                localKey = key,
                ip = s("ip"),
                version = (o["version"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() },
                category = s("category"),
                kelvinMin = (o["kmin"] as? JsonPrimitive)?.content?.toIntOrNull(),
                kelvinMax = (o["kmax"] as? JsonPrimitive)?.content?.toIntOrNull(),
            )
        }
    }
}
