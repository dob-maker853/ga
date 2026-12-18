package de.lichtlokal

import android.content.Context
import de.lichtlokal.tuya.ConnectionEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Art eines Eintrags – bestimmt, wie er im Protokoll eingeordnet wird. */
enum class LogKind(val title: String) {
    IP_CHANGED("IP-Adresse geändert"),
    VERSION_CHANGED("Protokollversion geändert"),
    KEY_MISMATCH("Local Key passt nicht mehr"),
    UNREACHABLE("Nicht erreichbar"),
    RECOVERED("Wieder erreichbar"),
    STALE("Verbindung von der Lampe geschlossen"),
    RESET("Verbindung von der Lampe zurückgesetzt"),
    INTERNET_ACCESS("Kurz Internet freigegeben"),
    ACCESS_FAILED("Freigabe fehlgeschlagen"),
    ACCESS_REBLOCKED("Offene Freigabe nachträglich gesperrt"),
}

data class LogEntry(val time: Long, val lamp: String, val kind: LogKind, val detail: String)

/**
 * Verbindungsprotokoll: hält dauerhaft (nur lokal auf dem Gerät) fest, *warum* Verbindungen
 * abbrechen. Damit lässt sich überprüfen, ob Abbrüche technische Ursachen haben (IP-Wechsel,
 * Neustart der Lampe) oder ob sich Schlüssel ändern – was nur über die Tuya-Cloud geschehen kann.
 */
class ConnectionLog(context: Context) {
    private val prefs = context.getSharedPreferences("verbindungsprotokoll", Context.MODE_PRIVATE)
    private val _entries = MutableStateFlow(load())
    val entries: StateFlow<List<LogEntry>> = _entries

    /** Letzter Fehlerzustand je Lampe – damit ein dauerhaft ausgeschalteter Lampe nicht alle 15 s einen Eintrag erzeugt. */
    private val lastProblem = mutableMapOf<String, LogKind>()

    @Synchronized
    fun record(lampId: String, lampName: String, e: ConnectionEvent) {
        val (kind, detail) = when (e) {
            is ConnectionEvent.IpChanged -> LogKind.IP_CHANGED to "${e.from} → ${e.to}"
            is ConnectionEvent.VersionChanged -> LogKind.VERSION_CHANGED to "${e.from.text} → ${e.to.text}"
            is ConnectionEvent.KeyMismatch -> LogKind.KEY_MISMATCH to
                if (e.identityConfirmed) "Lampe meldet sich mit ihrer ID, lehnt den Schlüssel aber ab"
                else "Gerät unter der Adresse lehnt den Schlüssel ab (Identität nicht bestätigt)"
            is ConnectionEvent.Unreachable -> LogKind.UNREACHABLE to e.reason
            is ConnectionEvent.Recovered -> LogKind.RECOVERED to "nach ${formatDuration(e.afterMs)}"
            ConnectionEvent.StaleConnectionReplaced -> LogKind.STALE to "automatisch neu verbunden"
            ConnectionEvent.ResetRetried -> LogKind.RESET to "zweiter Versuch erfolgreich"
        }
        when (kind) {
            LogKind.UNREACHABLE, LogKind.KEY_MISMATCH -> {
                if (lastProblem[lampId] == kind) return
                lastProblem[lampId] = kind
            }
            LogKind.RECOVERED -> lastProblem.remove(lampId)
            else -> {}
        }
        val list = (listOf(LogEntry(System.currentTimeMillis(), lampName, kind, detail)) + _entries.value).take(MAX)
        _entries.value = list
        save(list)
    }

    /** Eintrag ohne Zusammenfassung gleichartiger Meldungen – für Vorgänge wie Internetfreigaben. */
    @Synchronized
    fun note(lampName: String, kind: LogKind, detail: String) {
        val list = (listOf(LogEntry(System.currentTimeMillis(), lampName, kind, detail)) + _entries.value).take(MAX)
        _entries.value = list
        save(list)
    }

    @Synchronized
    fun clear() {
        _entries.value = emptyList(); lastProblem.clear(); save(emptyList())
    }

    private fun load(): List<LogEntry> = runCatching {
        Json.parseToJsonElement(prefs.getString("eintraege", "[]")!!).jsonArray.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            LogEntry(
                (o["t"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null,
                (o["l"] as? JsonPrimitive)?.content ?: "",
                runCatching { LogKind.valueOf((o["k"] as JsonPrimitive).content) }.getOrNull() ?: return@mapNotNull null,
                (o["d"] as? JsonPrimitive)?.content ?: "",
            )
        }
    }.getOrDefault(emptyList())

    private fun save(list: List<LogEntry>) {
        val arr = JsonArray(list.map {
            buildJsonObject { put("t", it.time); put("l", it.lamp); put("k", it.kind.name); put("d", it.detail) }
        })
        prefs.edit().putString("eintraege", arr.toString()).apply()
    }

    companion object {
        const val MAX = 500

        fun formatDuration(ms: Long): String {
            val s = ms / 1000
            return when {
                s < 60 -> "$s s"
                s < 3600 -> "${s / 60} min"
                else -> "%d h %02d min".format(s / 3600, s / 60 % 60)
            }
        }
    }
}
