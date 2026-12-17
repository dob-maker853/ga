package de.lichtlokal

import de.lichtlokal.tuya.BulbCodec
import de.lichtlokal.tuya.BulbScheme
import de.lichtlokal.tuya.BulbState
import de.lichtlokal.tuya.LightMode
import de.lichtlokal.tuya.ProtocolVersion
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import java.io.IOException
import java.net.SocketTimeoutException

data class LampUi(
    val state: BulbState? = null,
    val loading: Boolean = false,
    val error: String? = null,
)

/**
 * Steuert eine Lampe. Befehle werden in einem „konfliierenden“ Kanal gesammelt: Beim Ziehen eines
 * Schiebereglers geht immer nur der jeweils neueste Wert an die Lampe, sobald sie den vorigen
 * bestätigt hat. So wird die Lampe nicht überflutet und reagiert trotzdem flüssig.
 */
class LampController(lamp: Lamp, private val scope: CoroutineScope) {
    @Volatile var lamp: Lamp = lamp
        private set

    private val _ui = MutableStateFlow(LampUi())
    val ui: StateFlow<LampUi> = _ui

    private val mutex = Mutex()
    private var client: TuyaClient? = null
    private var scheme: BulbScheme? = null
    private var idleJob: Job? = null
    private val commands = Channel<Map<String, JsonElement>>(Channel.CONFLATED)
    private val worker = scope.launch(Dispatchers.IO) { for (dps in commands) runCommand(dps) }

    fun update(newLamp: Lamp) {
        val connectionChanged = newLamp.ip != lamp.ip || newLamp.localKey != lamp.localKey ||
            newLamp.version != lamp.version || newLamp.id != lamp.id
        lamp = newLamp
        if (connectionChanged) scope.launch(Dispatchers.IO) {
            mutex.withLock { client?.close(); client = null }
            refresh()
        }
    }

    fun refresh() {
        scope.launch(Dispatchers.IO) {
            _ui.update { it.copy(loading = true) }
            try {
                val dps = withClient { it.status() }
                val sch = BulbScheme.detect(dps) ?: throw TuyaProtocolException("Gerät ist offenbar keine Lampe (DPs: ${dps.keys})")
                scheme = sch
                _ui.update { LampUi(BulbCodec.parse(sch, dps, it.state ?: BulbState(), full = true)) }
            } catch (e: Exception) {
                _ui.update { it.copy(loading = false, error = describe(e)) }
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

    private suspend fun runCommand(dps: Map<String, JsonElement>) {
        try {
            val reported = withClient { it.set(dps) }
            val sch = scheme
            if (sch != null && reported.isNotEmpty()) {
                _ui.update { ui -> ui.copy(state = ui.state?.let { BulbCodec.parse(sch, reported, it, full = false) }) }
            }
        } catch (e: Exception) {
            _ui.update { it.copy(error = describe(e)) }
        }
    }

    /** Führt [block] mit offener Verbindung aus; bei Verbindungsabbruch genau ein neuer Versuch. */
    private suspend fun <T> withClient(block: (TuyaClient) -> T): T = mutex.withLock {
        idleJob?.cancel()
        try {
            val c = client ?: newClient().also { client = it }
            try {
                block(c)
            } catch (e: IOException) {
                // z. B. von der Lampe geschlossene, alte Verbindung: einmal neu verbinden
                if (e is SocketTimeoutException) throw e
                c.close()
                block(c)
            }
        } catch (e: Exception) {
            client?.close(); client = null
            throw e
        } finally {
            scheduleIdleClose()
        }
    }

    private fun newClient(): TuyaClient {
        val l = lamp
        if (l.ip.isBlank()) throw IllegalStateException("IP-Adresse unbekannt – bitte „Im WLAN suchen“ ausführen")
        val v = ProtocolVersion.parse(l.version)
            ?: throw IllegalStateException("Protokollversion ${l.version} wird nicht unterstützt (3.3, 3.4, 3.5)")
        return TuyaClient(l.id, l.localKey, l.ip, v)
    }

    /** Viele Tuya-Lampen erlauben nur eine lokale Verbindung – daher nach 10 s Ruhe schließen. */
    private fun scheduleIdleClose() {
        idleJob = scope.launch(Dispatchers.IO) {
            delay(10_000)
            mutex.withLock { client?.close(); client = null }
        }
    }

    fun dispose() {
        worker.cancel(); idleJob?.cancel(); commands.close()
        runCatching { client?.close() }
    }

    private fun describe(e: Exception): String = when (e) {
        is SocketTimeoutException -> "Keine Antwort – Lampe aus, IP geändert oder Local Key/Protokollversion falsch?"
        is java.net.ConnectException -> "Verbindung abgelehnt – ist die Tuya-App gerade mit der Lampe verbunden?"
        is java.net.NoRouteToHostException -> "Lampe nicht erreichbar – gleiches WLAN?"
        is IllegalArgumentException, is IllegalStateException, is TuyaProtocolException -> e.message ?: e.toString()
        else -> e.message ?: e.javaClass.simpleName
    }
}
