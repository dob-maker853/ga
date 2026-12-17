package de.lichtlokal

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.lichtlokal.tuya.DeviceImport
import de.lichtlokal.tuya.DiscoveredDevice
import de.lichtlokal.tuya.ImportedDevice
import de.lichtlokal.tuya.TuyaCloudImport
import de.lichtlokal.tuya.TuyaRegion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LightsViewModel(app: Application) : AndroidViewModel(app) {
    private val store = LampStore(app)
    private val scanner = LanScanner(app)
    private val controllers = linkedMapOf<String, LampController>()
    val log = ConnectionLog(app)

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
        controllers.getOrPut(lamp.id) {
            LampController(lamp, viewModelScope, locate = ::locateBlocking, onLampChanged = ::persistQuiet, log = log)
        }

    // ------------------------------------------------------------ Lampen im WLAN wiederfinden

    /** Es darf immer nur eine Suche laufen (sie belegt die UDP-Ports). */
    private val scanMutex = Mutex()
    @Volatile private var lastScan: Pair<Long, List<DiscoveredDevice>> = 0L to emptyList()

    private suspend fun runScan(untilId: String?): List<DiscoveredDevice> = scanMutex.withLock {
        val found = scanner.scan(if (untilId != null) 6000 else 7000, untilId)
        lastScan = System.currentTimeMillis() to (found + lastScan.second.filter { o -> found.none { it.id == o.id } })
        found
    }

    /** Findet eine Lampe im WLAN; nutzt eine höchstens 20 s alte Suche, statt erneut zu suchen. */
    private fun locateBlocking(id: String): DiscoveredDevice? = runBlocking {
        val (time, cached) = lastScan
        if (System.currentTimeMillis() - time < 20_000) {
            cached.firstOrNull { it.id == id }?.let { return@runBlocking it }
            return@runBlocking null
        }
        runScan(untilId = id).firstOrNull { it.id == id }
    }

    /** Von der Selbstheilung gefundene neue IP/Version speichern, ohne die Verbindung anzufassen. */
    @Synchronized
    private fun persistQuiet(lamp: Lamp) {
        persist(_lamps.value.map { if (it.id == lamp.id) it.copy(ip = lamp.ip, version = lamp.version) else it })
    }

    // ------------------------------------------------------------ Wächter

    private var watchJob: Job? = null
    private val lastAttempt = mutableMapOf<String, Long>()

    /**
     * Solange die App sichtbar ist: alle 15 s prüfen. Gestörte Lampen werden mit wachsendem
     * Abstand (15 s … 2 min) automatisch neu verbunden, intakte etwa einmal pro Minute abgeglichen.
     * Man muss also nie selbst „neu verbinden“.
     */
    fun startWatching() {
        if (watchJob?.isActive == true) return
        watchJob = viewModelScope.launch {
            while (true) {
                delay(15_000)
                val now = System.currentTimeMillis()
                _lamps.value.forEach { lamp ->
                    val c = controller(lamp)
                    val ui = c.ui.value
                    if (ui.loading) return@forEach
                    val due = if (ui.error != null || ui.state == null) {
                        val backoff = (15_000L shl (ui.failures - 1).coerceIn(0, 3)).coerceAtMost(120_000L)
                        now - (lastAttempt[lamp.id] ?: 0L) >= backoff
                    } else {
                        now - ui.lastOk >= 60_000L
                    }
                    if (due) {
                        lastAttempt[lamp.id] = now
                        c.refresh(silent = true)
                    }
                }
            }
        }
    }

    fun stopWatching() { watchJob?.cancel(); watchJob = null }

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
                val found = runScan(untilId = null)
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
                _message.value = adopt(imported)
            } catch (e: Exception) {
                _message.value = "Import fehlgeschlagen: ${e.message}"
            }
        }
    }

    private val _cloudBusy = MutableStateFlow(false)
    val cloudBusy: StateFlow<Boolean> = _cloudBusy

    /**
     * Holt die Local Keys einmalig über die Tuya-Entwickler-Schnittstelle. Das ist die einzige Stelle
     * der App, die einen Server im Internet anspricht – und nur, wenn der Nutzer es ausdrücklich startet.
     * Zugangsdaten werden nicht gespeichert.
     */
    fun importFromCloud(accessId: String, accessSecret: String, region: TuyaRegion, onSuccess: () -> Unit) {
        if (_cloudBusy.value) return
        viewModelScope.launch {
            _cloudBusy.value = true
            _message.value = null
            try {
                val devices = withContext(Dispatchers.IO) { TuyaCloudImport(accessId, accessSecret, region).fetchDevices() }
                if (devices.isEmpty()) {
                    _message.value = "Die Tuya-Cloud meldet keine Geräte – ist das App-Konto mit dem Cloud-Projekt verknüpft?"
                } else {
                    _message.value = adopt(devices)
                    onSuccess()
                }
            } catch (e: Exception) {
                _message.value = e.message ?: "Abruf fehlgeschlagen"
            } finally {
                _cloudBusy.value = false
            }
        }
    }

    /** Übernimmt Lampen; bei bereits eingerichteten werden nur Schlüssel (und ggf. Adresse) erneuert, der Name bleibt. */
    private fun adopt(imported: List<ImportedDevice>): String {
        // andere Kategorien (Steckdosen usw.) werden übersprungen, wenn eine Kategorie angegeben ist
        val lights = imported.filter { it.category == null || it.category in LIGHT_CATEGORIES }
        var added = 0; var renewed = 0
        lights.forEach { d ->
            val existing = _lamps.value.firstOrNull { it.id == d.id }
            if (existing == null) added++ else if (existing.localKey != d.localKey) renewed++
            save(
                (existing ?: Lamp(d.id, d.name, d.localKey)).copy(
                    localKey = d.localKey,
                    ip = d.ip ?: existing?.ip ?: "",
                    version = d.version ?: existing?.version ?: "3.3",
                    kelvinMin = d.kelvinMin ?: existing?.kelvinMin ?: 2700,
                    kelvinMax = d.kelvinMax ?: existing?.kelvinMax ?: 6500,
                ).let { if (existing == null) it.copy(name = d.name) else it },
                previousId = null,
            )
        }
        scan(quiet = true)
        val skipped = imported.size - lights.size
        return buildString {
            append("$added Lampe(n) neu")
            if (renewed > 0) append(", $renewed Schlüssel erneuert")
            if (skipped > 0) append(", $skipped andere Geräte übersprungen")
        }
    }

    /** Sichert alle Lampen samt Local Keys in eine Datei (z. B. vor einer Neuinstallation). */
    fun exportBackup(uri: Uri) {
        viewModelScope.launch {
            try {
                val text = DeviceImport.export(_lamps.value.map {
                    ImportedDevice(it.id, it.name, it.localKey, it.ip.ifBlank { null }, it.version, "dj", it.kelvinMin, it.kelvinMax)
                })
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) }
                }
                _message.value = "${_lamps.value.size} Lampe(n) gesichert. Die Datei enthält die Local Keys – sicher aufbewahren."
            } catch (e: Exception) {
                _message.value = "Sicherung fehlgeschlagen: ${e.message}"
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
