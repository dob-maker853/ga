package de.lichtlokal

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put

/** Eine eingerichtete Lampe. Der Local Key ist das Geheimnis, mit dem die Lampe ihre Befehle verschlüsselt. */
data class Lamp(
    val id: String,
    val name: String,
    val localKey: String,
    val ip: String = "",
    val version: String = "3.3",
    val kelvinMin: Int = 2700,
    val kelvinMax: Int = 6500,
)

/** Speichert die Lampen im app-privaten Speicher (kein Backup, keine Cloud). */
class LampStore(context: Context) {
    private val prefs = context.getSharedPreferences("lampen", Context.MODE_PRIVATE)

    fun load(): List<Lamp> = runCatching {
        Json.parseToJsonElement(prefs.getString("liste", "[]")!!).jsonArray.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            fun s(k: String) = (o[k] as? JsonPrimitive)?.content
            fun i(k: String) = (o[k] as? JsonPrimitive)?.intOrNull
            Lamp(
                id = s("id") ?: return@mapNotNull null,
                name = s("name") ?: "Lampe",
                localKey = s("key") ?: "",
                ip = s("ip") ?: "",
                version = s("version") ?: "3.3",
                kelvinMin = i("kmin") ?: 2700,
                kelvinMax = i("kmax") ?: 6500,
            )
        }
    }.getOrDefault(emptyList())

    fun save(lamps: List<Lamp>) {
        val arr = JsonArray(lamps.map {
            buildJsonObject {
                put("id", it.id); put("name", it.name); put("key", it.localKey); put("ip", it.ip)
                put("version", it.version); put("kmin", it.kelvinMin); put("kmax", it.kelvinMax)
            }
        })
        prefs.edit().putString("liste", arr.toString()).apply()
    }
}
