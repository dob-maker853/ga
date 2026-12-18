package de.lichtlokal

import de.lichtlokal.tuya.BulbCodec
import de.lichtlokal.tuya.BulbScheme
import de.lichtlokal.tuya.BulbState
import de.lichtlokal.tuya.DeviceUnreachableException
import de.lichtlokal.tuya.DiscoveredDevice
import de.lichtlokal.tuya.Endpoint
import de.lichtlokal.tuya.KeyMismatchException
import de.lichtlokal.tuya.LightMode
import de.lichtlokal.tuya.ProtocolVersion
import de.lichtlokal.tuya.ResilientConnection
import de.lichtlokal.tuya.TuyaClient
import de.lichtlokal.tuya.TuyaProtocolException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.net.SocketTimeoutException

data class LampUi(
    val state: BulbState? = null,
    val loading: Boolean = false,
    val error: String? = null,
    /** Zeitpunkt der letzten erfolgreichen Kommunikation (ms) */
    val lastOk: Long = 0,
    /** Fehlversuche in Folge – steuert, wie oft automatisch neu versucht wird */
    val failures: Int = 0,
    /**
     * Lampe ist nicht erreichbar und meldet sich auch nicht im WLAN – im Alltag fast immer: am
     * Lichtschalter ausgeschaltet. Wird als „Aus“ angezeigt, nicht als Fehler.
     */
    val offline: Boolean = false,
    /** Lampe ist im Netz, antwortet aber nicht – braucht vermutlich kurz Internetzugang */
    val needsAccess: Boolean = false,
    /** Neutraler Hinweis zum laufenden Vorgang, z. B. „erhält kurz Internetzugang …“ */
    val info: String? = null,
)

/** Kein Strom / nicht im WLAN – im Gegensatz zu echten Fehlern (Schlüssel, Protokoll, belegte Verbindung). */
internal fun isOffline(e: Exception): Boolean =
    // abgelehnte Verbindung (hostAlive) oder Lampe meldet sich (lampSeen) = Gerät läuft → echter Fehler;
    // fehlende IP-Adresse ist ebenfalls kein „Aus“, sondern muss gesucht bzw. eingetragen werden
    e is DeviceUnreachableException && !e.lampSeen && !e.hostAlive

/**
 * Steuert eine Lampe. Befehle werden in einem „konfliierenden“ Kanal gesammelt: Beim Ziehen eines
 * Schiebereglers geht immer nur der jeweils neueste Wert an die Lampe, sobald sie den vorigen
 * bestätigt hat. Verbindungsprobleme (tote Verbindung, neue IP, neue Protokollversion) behebt
 * [ResilientConnection] selbstständig.
 */
class LampController(
    lamp: Lamp,
    private val scope: CoroutineScope,
    /** Sucht die Lampe im WLAN (blockierend) */
    private val locate: (String) -> DiscoveredDevice?,
    /** Neue IP/Version gefunden – soll gespeichert werden */
    private val onLampChanged: (Lamp) -> Unit,
    private val log: ConnectionLog,
    /**
     * Gibt der Lampe über die FRITZ!Box kurz Internet, ruft [probe] wiederholt auf und sperrt sie sofort
     * wieder, sobald probe einen Status liefert. null = FRITZ!Box nicht eingerichtet.
     */
    private val internetAccess: () -> ((ip: String, probe: () -> JsonObject?) -> JsonObject?)? = { null },
) {
    private val accessRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Läuft gerade ein Verbindungsaufbau mit Internetfreigabe für diese Lampe? */
    val accessActive: Boolean get() = accessRunning.get()

    /** Ergebnis von [obtainLocalAccess]. */
    private enum class Access { NOT_RUN, OK, FAILED }

    /** Adresse, der zuletzt (bestätigt) Internetzugang gegeben werden dürfte – für den Knopf „Verbinden“. */
    @Volatile private var accessTarget: String? = null

    /**
     * Kann diese Störung durch kurzen Internetzugang behoben werden – und für *welche* Adresse?
     * Nur bei „Lampe ist da, schweigt aber“ und nur, wenn feststeht, dass unter der Adresse diese Lampe ist.
     * Alles andere (falscher Schlüssel, falsches Gerät, keine Lampe, stromlos …) behebt Internet nicht.
     */
    private fun accessTargetFor(e: Exception): String? = when {
        // Lampe hat sich per Broadcast mit ihrer ID unter e.host gemeldet, nimmt aber keine Verbindung an
        e is DeviceUnreachableException && e.identityConfirmed -> e.host
        // Verbindung zur gespeicherten Adresse steht, aber keine Antwort
        e is SocketTimeoutException -> lamp.ip.takeIf { it.isNotBlank() }
        // keine Antwort auf die Schlüsselaushandlung (3.4/3.5) – Ursache ist ein Ein-/Ausgabefehler
        e is TuyaProtocolException && e !is KeyMismatchException && e.cause is java.io.IOException -> lamp.ip.takeIf { it.isNotBlank() }
        else -> null
    }

    /**
     * Nur für *diese* Lampe und nur auf Bedienung hin: der bestätigten Adresse [ip] kurz Internet geben,
     * bis die Lampe lokal antwortet, dann sofort wieder sperren.
     */
    private fun obtainLocalAccess(ip: String): Access {
        val access = internetAccess() ?: return Access.NOT_RUN
        if (paused) return Access.NOT_RUN // Verbindungsprüfung läuft
        if (!accessRunning.compareAndSet(false, true)) return Access.NOT_RUN
        val t0 = System.currentTimeMillis()
        fun elapsed(): String {
            val s = (System.currentTimeMillis() - t0) / 1000
            return "%d:%02d".format(s / 60, s % 60)
        }
        try {
            val l = lamp
            val version = ProtocolVersion.parse(l.version) ?: ProtocolVersion.V33
            runCatching { connection.close() } // die Lampe erlaubt meist nur eine Verbindung
            fun progress(text: String = "Verbindung wird aufgebaut – Lampe erhält kurz Internetzugang") {
                _ui.update { it.copy(loading = true, error = null, info = "$text … (${elapsed()})") }
            }
            if (AccessRegistry.busy) progress("Wartet, bis eine andere Lampe fertig verbunden ist")
            else progress()
            val dps = access(ip) {
                progress()
                runCatching { TuyaClient(l.id, l.localKey, ip, version, 6668, 2500).use { it.status() } }.getOrNull()
            }
            if (dps == null) {
                log.note(l.name, LogKind.INTERNET_ACCESS, "keine Antwort nach ${elapsed()} – wieder gesperrt")
                _ui.update {
                    it.copy(loading = false, info = null, needsAccess = true,
                        error = "Die Lampe hat auch mit Internetzugang nicht geantwortet (5 min). Sie ist wieder gesperrt.")
                }
                return Access.FAILED
            }
            log.note(l.name, LogKind.INTERNET_ACCESS, "Lampe antwortete nach ${elapsed()} – sofort wieder gesperrt")
            // Lampe hat eine neue Adresse? Dann übernehmen.
            if (ip != l.ip) {
                val moved = l.copy(ip = ip)
                lamp = moved
                onLampChanged(moved)
                runCatching { connection.setEndpoint(Endpoint(ip, version)) }
            }
            val sch = BulbScheme.detect(dps)
            if (sch != null) scheme = sch
            _ui.update {
                LampUi(
                    state = sch?.let { s -> BulbCodec.parse(s, dps, it.state ?: BulbState(), full = true) } ?: it.state,
                    lastOk = System.currentTimeMillis(),
                    info = "Lampe antwortet – Internetzugang ist wieder gesperrt.",
                )
            }
            return Access.OK
        } catch (e: Exception) {
            log.note(lamp.name, LogKind.ACCESS_FAILED, "${e.message ?: e.javaClass.simpleName} (nach ${elapsed()})")
            _ui.update { it.copy(loading = false, info = null, error = e.message ?: e.javaClass.simpleName) }
            return Access.FAILED
        } finally {
            accessRunning.set(false)
        }
    }

    /** Vom Nutzer für diese Lampe ausgelöst („Verbinden“). */
    fun connectViaInternet() {
        val ip = accessTarget ?: return
        scope.launch(Dispatchers.IO) { obtainLocalAccess(ip) }
    }

    @Volatile var lamp: Lamp = lamp
        private set

    private val _ui = MutableStateFlow(LampUi())
    val ui: StateFlow<LampUi> = _ui

    @Volatile private var connection = newConnection(lamp)
    private var scheme: BulbScheme? = null
    private var idleJob: Job? = null
    private val commands = Channel<Map<String, JsonElement>>(Channel.CONFLATED)
    private val worker = scope.launch(Dispatchers.IO) { for (dps in commands) runCommand(dps) }

    private fun newConnection(l: Lamp) = ResilientConnection(
        deviceId = l.id,
        localKey = l.localKey,
        endpoint = endpointOf(l),
        locate = locate,
        onEndpointChanged = { ep ->
            val updated = this.lamp.copy(ip = ep.ip, version = ep.version.text)
            this.lamp = updated
            onLampChanged(updated)
        },
        onEvent = { log.record(this.lamp.id, this.lamp.name, it) },
    )

    private fun endpointOf(l: Lamp): Endpoint? {
        if (l.ip.isBlank()) return null
        return Endpoint(l.ip, ProtocolVersion.parse(l.version) ?: ProtocolVersion.V33)
    }

    /** Übernimmt geänderte Einstellungen (Bearbeiten-Dialog, Import, Suche). */
    fun update(newLamp: Lamp) {
        val old = lamp
        lamp = newLamp
        if (newLamp.localKey != old.localKey || newLamp.id != old.id) {
            val oldConn = connection
            connection = newConnection(newLamp)
            scope.launch(Dispatchers.IO) { oldConn.close() }
            refresh()
        } else if (newLamp.ip != old.ip || newLamp.version != old.version) {
            scope.launch(Dispatchers.IO) { connection.setEndpoint(endpointOf(newLamp)) }
            refresh()
        }
    }

    /** Während einer Verbindungsprüfung keine eigenen Verbindungen aufbauen (Lampen erlauben oft nur eine). */
    @Volatile var paused: Boolean = false

    /** @param silent ohne Ladeanzeige (Hintergrundabgleich) */
    fun refresh(silent: Boolean = false) {
        if (paused || accessRunning.get()) return
        scope.launch(Dispatchers.IO) {
            if (paused || accessRunning.get()) return@launch
            if (!silent) _ui.update { it.copy(loading = true) }
            try {
                val dps = withClient { it.status() }
                val sch = BulbScheme.detect(dps) ?: throw TuyaProtocolException("Gerät ist offenbar keine Lampe (DPs: ${dps.keys})")
                scheme = sch
                _ui.update {
                    LampUi(BulbCodec.parse(sch, dps, it.state ?: BulbState(), full = true), lastOk = System.currentTimeMillis())
                }
            } catch (e: Exception) {
                val off = isOffline(e)
                _ui.update {
                    it.copy(
                        loading = false, error = describe(e), failures = it.failures + 1, offline = off,
                        needsAccess = accessTargetFor(e).also { t -> if (t != null) accessTarget = t } != null, info = null,
                        // ohne Strom ist die Lampe aus – so anzeigen, statt den alten Zustand stehen zu lassen
                        state = if (off) it.state?.copy(on = false) else it.state,
                    )
                }
            }
        }
    }

    fun switch(on: Boolean) = command({ it.copy(on = on) }) { BulbCodec.switch(it, on) }

    fun white(brightness: Float, warmth: Float) = command({
        it.copy(on = true, mode = LightMode.WHITE, brightness = brightness, warmth = warmth)
    }) { BulbCodec.white(it, brightness, if (_ui.value.state?.hasTemperature != false) warmth else null) }

    fun colour(hue: Float, saturation: Float, value: Float) = command({
        it.copy(on = true, mode = LightMode.COLOUR, hue = hue, saturation = saturation, value = value)
    }) { BulbCodec.colour(it, hue, saturation, value) }

    /** Zeigt die Änderung sofort an (optimistisch) und reiht den Befehl ein. */
    private fun command(optimistic: (BulbState) -> BulbState, build: (BulbScheme) -> Map<String, JsonElement>) {
        if (accessRunning.get()) return // während des Verbindungsaufbaus keine Anzeige ändern, die nicht gesendet wird
        val sch = scheme ?: run { refresh(); return }
        _ui.update { ui -> ui.copy(state = ui.state?.let(optimistic), error = null) }
        commands.trySend(build(sch))
    }

    private fun runCommand(dps: Map<String, JsonElement>) {
        if (accessRunning.get()) return // Verbindungsaufbau läuft; Befehl danach erneut auslösen
        if (paused) {
            _ui.update { it.copy(error = "Verbindungsprüfung läuft – bitte kurz warten") }
            return
        }
        try {
            // Werte, die wir gerade selbst gesetzt haben, nicht durch Rückmeldungen überschreiben – die Lampe hat
            // den Befehl bestätigt; verspätete Statusmeldungen könnten noch den alten Wert enthalten.
            val reported = JsonObject(withClient { it.set(dps) }.filterKeys { it !in dps.keys })
            val sch = scheme
            _ui.update { ui ->
                ui.copy(
                    state = if (sch != null && reported.isNotEmpty()) ui.state?.let { BulbCodec.parse(sch, reported, it, full = false) } else ui.state,
                    lastOk = System.currentTimeMillis(), failures = 0, error = null, needsAccess = false,
                )
            }
        } catch (e: Exception) {
            // Lampe im Netz, aber stumm: einmal kurz Internet geben (nur diese Lampe), dann Befehl wiederholen
            val target = accessTargetFor(e)
            if (target != null) {
                accessTarget = target
                when (obtainLocalAccess(target)) {
                    Access.OK -> {
                        runCatching { withClient { it.set(dps) } }
                            .onSuccess {
                                // Befehl ist angekommen: Anzeige auf den neuen Zustand bringen
                                val sch = scheme
                                _ui.update { ui ->
                                    ui.copy(
                                        error = null, failures = 0, info = null,
                                        state = if (sch != null) ui.state?.let { BulbCodec.parse(sch, JsonObject(dps), it, full = false) } else ui.state,
                                    )
                                }
                            }
                            .onFailure { e2 -> _ui.update { it.copy(error = describe(e2 as Exception), failures = it.failures + 1) } }
                        return
                    }
                    Access.FAILED -> return // die konkrete Ursache steht schon in der Anzeige
                    Access.NOT_RUN -> {}
                }
            }
            val off = isOffline(e)
            _ui.update {
                it.copy(
                    error = describe(e), failures = it.failures + 1, offline = off,
                    needsAccess = accessTargetFor(e).also { t -> if (t != null) accessTarget = t } != null,
                    // Befehl kam nicht an: bei stromloser Lampe den Schalter auf „Aus“ zurücksetzen
                    state = if (off) it.state?.copy(on = false) else it.state,
                )
            }
        }
    }

    private fun <T> withClient(block: (TuyaClient) -> T): T {
        idleJob?.cancel()
        try {
            return connection.run(block)
        } finally {
            scheduleIdleClose()
        }
    }

    /** Viele Tuya-Lampen erlauben nur eine lokale Verbindung – daher nach 10 s Ruhe schließen. */
    private fun scheduleIdleClose() {
        val conn = connection
        idleJob = scope.launch(Dispatchers.IO) {
            delay(10_000)
            conn.close()
        }
    }

    /** Offene Verbindung schließen (z. B. vor einer Verbindungsprüfung – Lampen erlauben oft nur eine). */
    fun closeConnection() = connection.close()

    fun dispose() {
        worker.cancel(); idleJob?.cancel(); commands.close()
        scope.launch(Dispatchers.IO) { connection.close() }
    }

    private fun describe(e: Exception): String = when (e) {
        is KeyMismatchException, is DeviceUnreachableException -> e.message ?: e.toString()
        is SocketTimeoutException -> "Keine Antwort – Lampe hängt oder Netz gestört; es wird automatisch erneut versucht"
        is java.net.SocketException, is java.io.EOFException ->
            "Die Lampe hat die Verbindung wiederholt abgebrochen – meist ist gerade eine andere App (Tuya/Smart Life) " +
                "mit ihr verbunden oder sie startet neu. Es wird automatisch erneut versucht."
        is IllegalArgumentException, is IllegalStateException, is TuyaProtocolException -> e.message ?: e.toString()
        else -> e.message ?: e.javaClass.simpleName
    }
}
