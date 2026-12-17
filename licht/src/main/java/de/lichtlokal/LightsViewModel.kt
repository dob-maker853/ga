package de.lichtlokal

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.lichtlokal.tuya.DeviceImport
import de.lichtlokal.tuya.DiscoveredDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LightsViewModel(app: Application) : AndroidViewModel(app) {
    private val store = LampStore(app)
    private val scanner = LanScanner(app)
    private val controllers = linkedMapOf<String, LampController>()

    private val _lamps = MutableStateFlow(store.load())
    val lamps: StateFlow<List<Lamp>> = _lamps

    /** Bei der letzten Suche gefundene Geräte, die noch nicht eingerichtet sind. */
    private val _unknown = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    val unknown: StateFlow<List<DiscoveredDevice>> = _unknown

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    init {
        _lamps.value.forEach { controller(it).refresh() }
        // IP-Adressen können sich (DHCP) ändern – beim Start einmal im WLAN nachsehen.
        if (_lamps.value.isNotEmpty()) scan(quiet = true)
    }

    fun controller(lamp: Lamp): LampController =
        controllers.getOrPut(lamp.id) { LampController(lamp, viewModelScope) }

    fun refreshAll() = _lamps.value.forEach { controller(it).refresh() }

    fun allSwitch(on: Boolean) = _lamps.value.forEach { controller(it).switch(on) }

    fun save(lamp: Lamp, previousId: String?) {
        if (previousId != null && previousId != lamp.id) remove(previousId)
        val list = _lamps.value.toMutableList()
        val i = list.indexOfFirst { it.id == lamp.id }
        if (i >= 0) list[i] = lamp else list += lamp
        persist(list)
        _unknown.update { u -> u.filterNot { it.id == lamp.id } }
        val c = controllers[lamp.id]
        if (c == null) controller(lamp).refresh() else c.update(lamp)
    }

    fun remove(id: String) {
        controllers.remove(id)?.dispose()
        persist(_lamps.value.filterNot { it.id == id })
    }

    fun scan(quiet: Boolean = false) {
        if (_scanning.value) return
        viewModelScope.launch {
            _scanning.value = true
            try {
                val found = scanner.scan()
                val known = _lamps.value.associateBy { it.id }
                var updated = 0
                val list = _lamps.value.map { lamp ->
                    val d = found.firstOrNull { it.id == lamp.id } ?: return@map lamp
                    if (d.ip != lamp.ip || d.version != lamp.version) {
                        updated++
                        lamp.copy(ip = d.ip, version = d.version)
                    } else lamp
                }
                if (updated > 0) {
                    persist(list)
                    list.forEach { controllers[it.id]?.update(it) }
                }
                _unknown.value = found.filter { it.id !in known }
                if (!quiet) _message.value = when {
                    found.isEmpty() -> "Keine Tuya-Geräte gefunden. Gleiches WLAN? Manche Router blockieren Broadcasts zwischen Geräten."
                    else -> "${found.size} Gerät(e) gefunden" +
                        (if (updated > 0) ", $updated Adresse(n) aktualisiert" else "") +
                        (if (_unknown.value.isNotEmpty()) ", ${_unknown.value.size} noch nicht eingerichtet" else "")
                }
            } catch (e: Exception) {
                if (!quiet) _message.value = "Suche fehlgeschlagen: ${e.message}"
            } finally {
                _scanning.value = false
            }
        }
    }

    /** Importiert eine devices.json (z. B. aus „python -m tinytuya wizard“). */
    fun import(uri: Uri) {
        viewModelScope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }
                }
                val imported = DeviceImport.parse(text)
                if (imported.isEmpty()) {
                    _message.value = "Keine Geräte mit ID und Local Key in der Datei gefunden"
                    return@launch
                }
                // Lampen zuerst; andere Kategorien (Steckdosen usw.) werden übersprungen, wenn eine Kategorie angegeben ist
                val lights = imported.filter { it.category == null || it.category in LIGHT_CATEGORIES }
                lights.forEach { d ->
                    val existing = _lamps.value.firstOrNull { it.id == d.id }
                    save(
                        (existing ?: Lamp(d.id, d.name, d.localKey)).copy(
                            name = d.name, localKey = d.localKey,
                            ip = d.ip ?: existing?.ip ?: "",
                            version = d.version ?: existing?.version ?: "3.3",
                        ),
                        previousId = null,
                    )
                }
                val skipped = imported.size - lights.size
                _message.value = "${lights.size} Lampe(n) importiert" +
                    (if (skipped > 0) ", $skipped andere Geräte übersprungen" else "")
                scan(quiet = true)
            } catch (e: Exception) {
                _message.value = "Import fehlgeschlagen: ${e.message}"
            }
        }
    }

    fun clearMessage() { _message.value = null }

    private fun persist(list: List<Lamp>) {
        _lamps.value = list
        store.save(list)
    }

    override fun onCleared() {
        controllers.values.forEach { it.dispose() }
    }

    companion object {
        /** Tuya-Kategorien für Leuchten: dj = Lampe, dd = LED-Streifen, xdd = Deckenleuchte, fwd = Stimmungslicht, dc = Lichterkette */
        val LIGHT_CATEGORIES = setOf("dj", "dd", "xdd", "fwd", "dc", "fsd", "gyd", "sxd")
    }
}
