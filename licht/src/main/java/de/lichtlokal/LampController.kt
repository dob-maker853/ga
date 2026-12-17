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
)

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
) {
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

    /** @param silent ohne Ladeanzeige (Hintergrundabgleich) */
    fun refresh(silent: Boolean = false) {
        scope.launch(Dispatchers.IO) {
            if (!silent) _ui.update { it.copy(loading = true) }
            try {
                val dps = withClient { it.status() }
                val sch = BulbScheme.detect(dps) ?: throw TuyaProtocolException("Gerät ist offenbar keine Lampe (DPs: ${dps.keys})")
                scheme = sch
                _ui.update {
                    LampUi(BulbCodec.parse(sch, dps, it.state ?: BulbState(), full = true), lastOk = System.currentTimeMillis())
                }
            } catch (e: Exception) {
                _ui.update { it.copy(loading = false, error = describe(e), failures = it.failures + 1) }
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
        val sch = scheme ?: run { refresh(); return }
        _ui.update { ui -> ui.copy(state = ui.state?.let(optimistic), error = null) }
        commands.trySend(build(sch))
    }

    private fun runCommand(dps: Map<String, JsonElement>) {
        try {
            // Werte, die wir gerade selbst gesetzt haben, nicht durch Rückmeldungen überschreiben – die Lampe hat
            // den Befehl bestätigt; verspätete Statusmeldungen könnten noch den alten Wert enthalten.
            val reported = JsonObject(withClient { it.set(dps) }.filterKeys { it !in dps.keys })
            val sch = scheme
            _ui.update { ui ->
                ui.copy(
                    state = if (sch != null && reported.isNotEmpty()) ui.state?.let { BulbCodec.parse(sch, reported, it, full = false) } else ui.state,
                    lastOk = System.currentTimeMillis(), failures = 0, error = null,
                )
            }
        } catch (e: Exception) {
            _ui.update { it.copy(error = describe(e), failures = it.failures + 1) }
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
