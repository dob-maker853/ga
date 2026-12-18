package de.lichtlokal.tuya

import java.io.Closeable
import java.io.IOException

/** Wo und wie eine Lampe erreichbar ist. Ändert sich typischerweise durch DHCP oder Firmware-Updates. */
data class Endpoint(val ip: String, val version: ProtocolVersion)

/** Beobachtbare Ereignisse – Grundlage des Verbindungsprotokolls in der App. */
sealed class ConnectionEvent {
    /** Eine offen gehaltene Verbindung war tot und wurde ersetzt (normal, kein Fehler). */
    data object StaleConnectionReplaced : ConnectionEvent()
    /** Die Lampe hat eine neue Verbindung sofort zurückgesetzt (z. B. weil sie gerade beschäftigt war); ein zweiter Versuch half. */
    data object ResetRetried : ConnectionEvent()
    data class IpChanged(val from: String, val to: String) : ConnectionEvent()
    data class VersionChanged(val from: ProtocolVersion, val to: ProtocolVersion) : ConnectionEvent()
    /** Lampe antwortet unter ihrer Adresse, aber der Schlüssel passt nicht (in der Regel: neu gekoppelt). */
    data class KeyMismatch(val identityConfirmed: Boolean) : ConnectionEvent()
    data class Unreachable(val reason: String) : ConnectionEvent()
    data class Recovered(val afterMs: Long) : ConnectionEvent()
}

/**
 * Hält die Verbindung zu einer Lampe stabil, ohne dass der Nutzer eingreifen muss:
 *
 *  1. Ist eine wiederverwendete Verbindung tot (Lampe hat sie still geschlossen), wird sofort
 *     neu verbunden.
 *  2. Schlägt auch das fehl, wird die Lampe per UDP-Broadcast im WLAN gesucht ([locate]) – so
 *     werden neue IP-Adressen (DHCP) und neue Protokollversionen (Firmware-Update) erkannt.
 *  3. Antwortet die Lampe, passt aber nicht zusammen, werden die anderen Protokollversionen
 *     probiert. Erst wenn keine passt, gilt der Local Key als veraltet.
 *
 * Gefundene neue Adressen/Versionen werden über [onEndpointChanged] gemeldet, damit die App sie speichert.
 * Alle Methoden blockieren; nur von Hintergrund-Threads aufrufen.
 */
class ResilientConnection(
    val deviceId: String,
    private val localKey: String,
    endpoint: Endpoint?,
    private val locate: (deviceId: String) -> DiscoveredDevice?,
    private val onEndpointChanged: (Endpoint) -> Unit = {},
    private val onEvent: (ConnectionEvent) -> Unit = {},
    private val timeoutMs: Int = 5000,
    private val probeTimeoutMs: Int = 2500,
    private val port: Int = 6668,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Wartezeit vor dem zweiten Versuch nach einem Verbindungsabbruch durch die Lampe */
    private val resetRetryDelayMs: Long = 800,
) : Closeable {

    @Volatile var endpoint: Endpoint? = endpoint
        private set

    private var client: TuyaClient? = null
    private var failingSince: Long? = null

    @Synchronized
    fun <T> run(block: (TuyaClient) -> T): T {
        // 1. Offene Verbindung weiterverwenden – ist sie tot, still ersetzen
        client?.takeIf { it.isConnected }?.let { c ->
            try {
                return succeed(block(c))
            } catch (e: IOException) {
                c.close(); client = null
                onEvent(ConnectionEvent.StaleConnectionReplaced)
            } catch (e: TuyaProtocolException) {
                c.close(); client = null
            }
        }
        // 2. Frische Verbindung mit den gespeicherten Daten
        val ep = endpoint
        val first: Exception = if (ep == null) {
            IllegalStateException("IP-Adresse unbekannt – Lupe antippen oder IP-Adresse von Hand eintragen")
        } else {
            try {
                return succeed(attempt(ep, timeoutMs, block))
            } catch (e: Exception) {
                e
            }
        }
        // 3. Selbstheilung
        return heal(ep, first, block)
    }

    private fun <T> heal(old: Endpoint?, firstError: Exception, block: (TuyaClient) -> T): T {
        var first = firstError
        // 0) Kurzer Abbruch durch die Lampe (Reset, geschlossene Verbindung): gleiche Adresse nach
        //    einer kurzen Pause erneut versuchen – das ist bei Tuya-Lampen normal und kein Grund zu suchen.
        if (old != null && isTransient(first)) {
            Thread.sleep(resetRetryDelayMs)
            try {
                val r = attempt(old, timeoutMs, block)
                onEvent(ConnectionEvent.ResetRetried)
                return succeed(r)
            } catch (e: Exception) {
                first = e
            }
        }
        if (failingSince == null) failingSince = clock()
        var last = first
        var current = old
        var reachable = first !is DeviceUnreachableException && first !is IllegalStateException
        var keyMismatch = first is KeyMismatchException

        // a) Wo meldet sich die Lampe gerade im WLAN?
        val found = runCatching { locate(deviceId) }.getOrNull()
        if (found != null) {
            val announced = Endpoint(found.ip, ProtocolVersion.parse(found.version) ?: old?.version ?: ProtocolVersion.V33)
            if (announced != old) {
                try {
                    val r = attempt(announced, timeoutMs, verified(block))
                    adopt(old, announced)
                    return succeed(r)
                } catch (e: Exception) {
                    last = e
                    reachable = reachable || e !is DeviceUnreachableException
                    keyMismatch = keyMismatch || e is KeyMismatchException
                    current = announced
                }
            } else {
                current = announced
            }
        }

        // b) Lampe antwortet, aber es passt nicht: andere Protokollversionen probieren
        val cur = current
        if (cur != null && reachable) {
            for (v in ProtocolVersion.entries.filter { it != cur.version }) {
                val candidate = cur.copy(version = v)
                try {
                    val r = attempt(candidate, probeTimeoutMs, verified(block))
                    adopt(old, candidate)
                    return succeed(r)
                } catch (e: Exception) {
                    keyMismatch = keyMismatch || e is KeyMismatchException
                }
            }
        }

        // c) Nichts half: Ursache benennen
        if (keyMismatch || (reachable && found != null && last is TuyaProtocolException)) {
            onEvent(ConnectionEvent.KeyMismatch(identityConfirmed = found != null))
            throw KeyMismatchException(
                if (found != null) "Die Lampe meldet sich unter ${found.ip}, akzeptiert den Local Key aber nicht mehr – " +
                    "wurde sie in der Tuya-App neu gekoppelt? Dann devices.json neu erzeugen und importieren."
                else "Unter ${cur?.ip} antwortet ein Gerät, das den Local Key nicht akzeptiert – " +
                    "entweder wurde die Lampe neu gekoppelt oder die Adresse gehört inzwischen einem anderen Gerät.",
                last,
            )
        }
        onEvent(ConnectionEvent.Unreachable(last.message ?: last.javaClass.simpleName))
        if (found != null && last is DeviceUnreachableException) {
            throw DeviceUnreachableException(
                found.ip,
                IOException("Lampe ist im WLAN, nimmt aber keine Verbindung an – vermutlich ist gerade eine andere " +
                    "App (Tuya/Smart Life, Home Assistant) mit ihr verbunden (die meisten Lampen erlauben nur eine), " +
                    "oder sie ist frisch gekoppelt und braucht einmal kurz Internetzugang"),
                lampSeen = true,
                identityConfirmed = true, // die Lampe hat sich mit ihrer ID unter found.ip gemeldet
            )
        }
        if (found == null && last is DeviceUnreachableException && last.hostAlive) {
            // Verbindung *abgelehnt*: Unter der Adresse läuft ein Gerät – keine stromlose Lampe.
            throw DeviceUnreachableException(
                last.host,
                IOException("Unter der Adresse läuft ein Gerät, es lehnt die Verbindung aber ab – eine andere App ist " +
                    "verbunden, oder die Lampe ist frisch gekoppelt und braucht einmal kurz Internetzugang"),
                lampSeen = true,
            )
        }
        if (found == null && last is DeviceUnreachableException) {
            throw DeviceUnreachableException(
                cur?.ip ?: "?",
                IOException("Lampe meldet sich nicht im WLAN – stromlos, im anderen Netz oder Router blockiert Broadcasts"),
            )
        }
        throw last
    }

    /** Verbindung wurde aufgebaut, dann von der Lampe abgebrochen (RST, EOF) – kein Zeichen für falsche Daten. */
    private fun isTransient(e: Exception): Boolean =
        e is IOException && e !is DeviceUnreachableException && e !is java.net.SocketTimeoutException

    private fun adopt(old: Endpoint?, new: Endpoint) {
        if (old != null && old.ip != new.ip) onEvent(ConnectionEvent.IpChanged(old.ip, new.ip))
        if (old != null && old.version != new.version) onEvent(ConnectionEvent.VersionChanged(old.version, new.version))
        endpoint = new
        onEndpointChanged(new)
    }

    /**
     * Vor dem Übernehmen einer *neuen* Adresse oder Version erst per Statusabfrage nachweisen, dass sie stimmt.
     * Ein Schaltbefehl allein ist kein Beweis: Manche Lampen beantworten auch falsch formatierte Befehle
     * mit einer (Fehler-)Bestätigung – dann würde eine falsche Version gespeichert.
     */
    private fun <T> verified(block: (TuyaClient) -> T): (TuyaClient) -> T = { c -> c.status(); block(c) }

    private fun <T> attempt(ep: Endpoint, timeout: Int, block: (TuyaClient) -> T): T {
        val c = TuyaClient(deviceId, localKey, ep.ip, ep.version, port, timeout)
        try {
            val r = block(c)
            client?.close()
            // Für die Weiterverwendung die normale Zeitüberschreitung nutzen
            client = if (timeout == timeoutMs) c else { c.close(); null }
            return r
        } catch (e: Exception) {
            c.close()
            throw e
        }
    }

    private fun <T> succeed(r: T): T {
        failingSince?.let { onEvent(ConnectionEvent.Recovered(clock() - it)) }
        failingSince = null
        return r
    }

    /** Gespeicherte Adresse von außen ändern (z. B. nach Import). */
    @Synchronized
    fun setEndpoint(ep: Endpoint?) {
        if (ep != endpoint) { close(); endpoint = ep }
    }

    @Synchronized
    override fun close() {
        client?.close(); client = null
    }
}
