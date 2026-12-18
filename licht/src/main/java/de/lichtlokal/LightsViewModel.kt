package de.lichtlokal

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.lichtlokal.tuya.DeviceImport
import de.lichtlokal.tuya.Diagnosis
import de.lichtlokal.tuya.DiscoveredDevice
import de.lichtlokal.tuya.ForceScan
import de.lichtlokal.tuya.FritzBoxHostFilter
import de.lichtlokal.tuya.InternetGate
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
    private val fritz = FritzStore(app)
    private val _fritzConfigured = MutableStateFlow(fritz.load() != null)
    /** FRITZ!Box-Freigabe eingerichtet? */
    val fritzConfigured: StateFlow<Boolean> = _fritzConfigured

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
        // Absturzsicherung: Lampen, die beim letzten Mal freigegeben blieben, sofort wieder sperren
        reblockPending()
        _lamps.value.forEach { controller(it).refresh() }
        // IP-Adressen können sich (DHCP) ändern – beim Start einmal im WLAN nachsehen.
        if (_lamps.value.isNotEmpty()) scan(quiet = true)
    }

    fun controller(lamp: Lamp): LampController =
        controllers.getOrPut(lamp.id) {
            LampController(
                lamp, viewModelScope, locate = ::locateBlocking, onLampChanged = ::persistQuiet, log = log,
                internetAccess = ::internetAccess,
            )
        }

    // ------------------------------------------------------------ Lampen im WLAN wiederfinden

    /** Es darf immer nur eine Suche laufen (sie belegt die UDP-Ports). */
    private val scanMutex = Mutex()
    @Volatile private var lastScanTime = 0L
    /** Wann sich welches Gerät zuletzt *tatsächlich* gemeldet hat – nur das zählt als „gerade gesehen“. */
    private val lastSeen = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, DiscoveredDevice>>()

    private suspend fun runScan(untilId: String?): List<DiscoveredDevice> = scanMutex.withLock {
        val found = scanner.scan(if (untilId != null) 6000 else 7000, untilId)
        val now = System.currentTimeMillis()
        found.forEach { lastSeen[it.id] = now to it }
        lastScanTime = now
        found
    }

    /**
     * Findet eine Lampe im WLAN: zuerst über ihre UDP-Meldungen (höchstens 20 s alte Suche wird
     * wiederverwendet), sonst über die gründliche Suche.
     */
    private fun locateBlocking(id: String): DiscoveredDevice? = runBlocking {
        val now = System.currentTimeMillis()
        val viaBroadcast = if (now - lastScanTime < 20_000) {
            // nur Meldungen, die in den letzten 20 s wirklich eingegangen sind
            lastSeen[id]?.takeIf { now - it.first < 20_000 }?.second
        } else {
            runScan(untilId = id).firstOrNull { it.id == id }
        }
        viaBroadcast ?: forceLocate(id)
    }

    // ------------------------------------------------------------ gründliche Suche

    @Volatile private var openHostsCache: Pair<Long, List<ForceScan.Target>> = 0L to emptyList()
    private val lastForceAttempt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Für Lampen, die sich nicht per Broadcast melden (z. B. ohne Internetzugang): alle Adressen im
     * Heimnetz auf den Tuya-Port prüfen und die Lampe an ihrem Local Key erkennen. Je Lampe höchstens
     * einmal pro Minute.
     */
    private suspend fun forceLocate(id: String): DiscoveredDevice? = withContext(Dispatchers.IO) {
        val lamp = _lamps.value.firstOrNull { it.id == id } ?: return@withContext null
        if (lamp.localKey.toByteArray().size != 16) return@withContext null
        val now = System.currentTimeMillis()
        // Lampen mit bekannter Adresse sind meist nur ausgeschaltet – dann nur alle 10 min gründlich suchen.
        val interval = if (lamp.ip.isBlank()) 60_000L else 600_000L
        if (now - (lastForceAttempt[id] ?: 0L) < interval) return@withContext null
        lastForceAttempt[id] = now
        scanMutex.withLock {
            val (t, cachedHosts) = openHostsCache
            val open = if (now - t < 120_000 && cachedHosts.isNotEmpty()) cachedHosts
            else ForceScan.openHosts(scanner.subnetHosts().map { ForceScan.Target(it) })
                .also { openHostsCache = System.currentTimeMillis() to it }
            // Adressen anderer Lampen nicht anfassen: Die Versuche mit fremdem Schlüssel würden deren
            // einzige lokale Verbindung belegen und sie kurz stören.
            val taken = _lamps.value.filter { it.id != id && it.ip.isNotBlank() }.map { it.ip }.toSet()
            val candidates = open.filter { it.host !in taken }
            ForceScan.identify(lamp.id, lamp.localKey, candidates)?.let { (target, version) ->
                DiscoveredDevice(lamp.id, target.host, version.text, null)
            }
        }
    }

    /** Von der Selbstheilung gefundene neue IP/Version speichern, ohne die Verbindung anzufassen. */
    private fun persistQuiet(lamp: Lamp) {
        mutateLamps { list -> list.map { if (it.id == lamp.id) it.copy(ip = lamp.ip, version = lamp.version) else it } }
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
                        // stromlose Lampen öfter prüfen (höchstens 30 s), damit sie nach dem Einschalten am
                        // Lichtschalter schnell wieder bedienbar sind
                        val cap = if (ui.offline) 30_000L else 120_000L
                        val backoff = (15_000L shl (ui.failures - 1).coerceIn(0, 3)).coerceAtMost(cap)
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

    fun stopWatching() {
        watchJob?.cancel(); watchJob = null
        reblockPending() // App verlässt den Vordergrund: nichts darf freigegeben bleiben (außer laufendem Aufbau)
    }

    // ------------------------------------------------------------ FRITZ!Box: kurze Freigabe einzelner Lampen

    private fun filter(): FritzBoxHostFilter? = fritz.load()?.let { FritzBoxHostFilter(it.url, it.user, it.password) }

    /** Für [LampController]: Freigabe-Funktion, oder null, wenn keine FRITZ!Box eingerichtet ist. */
    private fun internetAccess(): ((String, () -> kotlinx.serialization.json.JsonObject?) -> kotlinx.serialization.json.JsonObject?)? {
        val f = filter() ?: return null
        val gate = InternetGate(
            f,
            onUnblocked = { fritz.addPending(it) },
            onBlocked = { fritz.removePending(it) },
            onReblockFailed = { ip, e ->
                val name = _lamps.value.firstOrNull { it.ip == ip }?.name ?: ip
                log.note(name, LogKind.ACCESS_FAILED,
                    "Zurücksperren fehlgeschlagen (${e.message}) – wird beim Verlassen der App bzw. nächsten Start erneut versucht")
            },
        )
        return { ip, probe ->
            val ctx = getApplication<Application>()
            val name = _lamps.value.firstOrNull { it.ip == ip }?.name ?: ip
            // immer nur eine Freigabe gleichzeitig, prozessweit
            AccessRegistry.exclusive(ip) {
                // Vordergrunddienst: läuft weiter, wenn die App in den Hintergrund geht; beendet sich selbst,
                // sobald AccessRegistry.active leer ist
                AccessService.start(ctx, "$name wird verbunden – erhält kurz Internetzugang …")
                gate.withTemporaryAccess(ip, probe = probe)
            }
        }
    }

    /** Sperrt alle Lampen wieder, deren Freigabe (z. B. wegen eines Absturzes) offen geblieben ist. */
    private fun reblockPending() {
        // laufende Verbindungsaufbauten nicht abbrechen – sie sperren selbst, sobald die Lampe antwortet
        val open = fritz.pending() - AccessRegistry.active
        if (open.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val f = filter() ?: return@launch
            open.forEach { ip ->
                val name = _lamps.value.firstOrNull { it.ip == ip }?.name ?: ip
                runCatching { f.setBlocked(ip, true); fritz.removePending(ip) }
                    .onSuccess { log.note(name, LogKind.ACCESS_REBLOCKED, "Freigabe war offen geblieben (z. B. nach Absturz) – jetzt gesperrt") }
                    .onFailure { log.note(name, LogKind.ACCESS_FAILED, "Zurücksperren fehlgeschlagen: ${it.message} – wird beim nächsten Start erneut versucht") }
            }
        }
    }

    fun fritzConfig(): FritzStore.Config? = fritz.load()

    fun saveFritz(url: String, user: String, password: String) {
        fritz.save(FritzStore.Config(url.ifBlank { FritzBoxHostFilter.DEFAULT_URL }, user, password))
        _fritzConfigured.value = true
    }

    fun clearFritz() { fritz.clear(); _fritzConfigured.value = false }

    /** Prüft die Zugangsdaten und meldet den Internetzustand jeder Lampe. */
    fun testFritz(onResult: (String) -> Unit) {
        viewModelScope.launch {
            val text = withContext(Dispatchers.IO) {
                val f = filter() ?: return@withContext "Keine Zugangsdaten gespeichert."
                runCatching {
                    _lamps.value.filter { it.ip.isNotBlank() }.joinToString("\n") { l ->
                        val a = f.wanAccess(l.ip)
                        "${l.name}: " + when {
                            a.granted -> "Internet frei"
                            a.disallowed -> "gesperrt (durch die App steuerbar)"
                            else -> "gesperrt durch Zugangsprofil – bitte in der FRITZ!Box auf „Standard“ stellen"
                        }
                    }.ifBlank { "Verbindung zur FRITZ!Box klappt. Noch keine Lampe mit IP-Adresse." }
                }.getOrElse { it.message ?: it.javaClass.simpleName }
            }
            onResult(text)
        }
    }

    /** Sperrt alle Lampen gerätebezogen (Ausgangszustand für die Einzelfreigabe). */
    fun blockAllLamps(onResult: (String) -> Unit) {
        viewModelScope.launch {
            val text = withContext(Dispatchers.IO) {
                val f = filter() ?: return@withContext "Keine Zugangsdaten gespeichert."
                val lamps = _lamps.value.filter { it.ip.isNotBlank() }
                val failed = lamps.mapNotNull { l -> runCatching { f.setBlocked(l.ip, true) }.exceptionOrNull()?.let { l.name to it } }
                if (failed.isEmpty()) "${lamps.size} Lampe(n) gesperrt."
                else "Gesperrt: ${lamps.size - failed.size}, Fehler: " + failed.joinToString { "${it.first} (${it.second.message})" }
            }
            onResult(text)
        }
    }

    fun refreshAll() = _lamps.value.forEach { controller(it).refresh() }

    fun allSwitch(on: Boolean) = _lamps.value.forEach { controller(it).switch(on) }

    fun save(lamp: Lamp, previousId: String?) {
        if (previousId != null && previousId != lamp.id) remove(previousId)
        mutateLamps { cur ->
            val list = cur.toMutableList()
            val i = list.indexOfFirst { it.id == lamp.id }
            if (i >= 0) list[i] = lamp else list += lamp
            list
        }
        _unknown.update { u -> u.filterNot { it.id == lamp.id } }
        val c = controllers[lamp.id]
        if (c == null) controller(lamp).refresh() else c.update(lamp)
    }

    fun remove(id: String) {
        controllers.remove(id)?.dispose()
        mutateLamps { cur -> cur.filterNot { it.id == id } }
    }

    fun scan(quiet: Boolean = false) {
        if (_scanning.value) return
        viewModelScope.launch {
            _scanning.value = true
            try {
                val found = runScan(untilId = null)
                val known = _lamps.value.associateBy { it.id }
                var updated = 0
                val changed = mutableListOf<Lamp>()
                mutateLamps { cur ->
                    cur.map { lamp ->
                        val d = found.firstOrNull { it.id == lamp.id } ?: return@map lamp
                        if (d.ip != lamp.ip || d.version != lamp.version) {
                            lamp.copy(ip = d.ip, version = d.version).also { changed += it }
                        } else lamp
                    }
                }
                updated = changed.size
                changed.forEach { controllers[it.id]?.update(it) }
                _unknown.value = found.filter { it.id !in known }
                // Lampen ohne Adresse, die sich nicht gemeldet haben: gründlich suchen
                val missing = _lamps.value.filter { l -> l.ip.isBlank() && found.none { it.id == l.id } }
                if (missing.isNotEmpty()) {
                    if (!quiet) _message.value = "Gründliche Suche nach ${missing.size} Lampe(n) …"
                    missing.forEach { lastForceAttempt.remove(it.id) }
                    var foundForced = 0
                    missing.forEach { l ->
                        forceLocate(l.id)?.let { d ->
                            foundForced++
                            val upd = l.copy(ip = d.ip, version = d.version)
                            persistQuiet(upd)
                            controllers[l.id]?.update(upd)
                        }
                    }
                    if (!quiet) _message.value = "Gründliche Suche: $foundForced von ${missing.size} Lampe(n) gefunden"
                    if (!quiet) return@launch
                }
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

    /** Verbindungsprüfung für eine Lampe an ihrer eingetragenen IP-Adresse. */
    fun diagnose(lamp: Lamp, onResult: (Diagnosis.Result?) -> Unit) {
        // Auf dem Hauptthread: diese Lampe für die Dauer der Prüfung pausieren (Wächter, Befehle), da
        // die Lampe meist nur eine Verbindung erlaubt. Andere Lampen sind nicht betroffen.
        val c = controller(lamp)
        // läuft gerade eine Internetfreigabe für diese Lampe, würden sich Prüfung und Freigabe stören
        if (c.accessActive) { onResult(null); return }
        val others = _lamps.value.filter { it.id != lamp.id }.map { Diagnosis.Lamp(it.name, it.id, it.localKey) }
        c.paused = true
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    if (lamp.ip.isBlank()) return@withContext null
                    runCatching { c.closeConnection() }
                    runCatching { Diagnosis.run(Diagnosis.Lamp(lamp.name, lamp.id, lamp.localKey), lamp.ip, others) }.getOrNull()
                }
                onResult(result)
            } finally {
                c.paused = false
            }
        }
    }

    fun clearMessage() { _message.value = null }

    /**
     * Ändert die Lampenliste atomar und speichert sie. Alle Änderungen laufen hierüber – auch die aus der
     * Selbstheilung auf Hintergrund-Threads –, damit keine gleichzeitige Änderung verloren geht.
     */
    private fun mutateLamps(change: (List<Lamp>) -> List<Lamp>): List<Lamp> = synchronized(lampsLock) {
        val new = change(_lamps.value)
        _lamps.value = new
        store.save(new)
        new
    }

    private val lampsLock = Any()

    override fun onCleared() {
        controllers.values.forEach { it.dispose() }
    }

    companion object {
        /** Tuya-Kategorien für Leuchten: dj = Lampe, dd = LED-Streifen, xdd = Deckenleuchte, fwd = Stimmungslicht, dc = Lichterkette */
        val LIGHT_CATEGORIES = setOf("dj", "dd", "xdd", "fwd", "dc", "fsd", "gyd", "sxd")
    }
}
