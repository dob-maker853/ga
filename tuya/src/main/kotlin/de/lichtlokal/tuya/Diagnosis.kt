package de.lichtlokal.tuya

import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException

/**
 * Verbindungsprüfung für eine Lampe an einer bestimmten Adresse: Was passiert bei jeder
 * Protokollversion, und – falls keine passt – gehört die Adresse vielleicht einer anderen Lampe?
 * Blockiert (je nach Lage bis etwa eine Minute) – nicht im UI-Thread aufrufen.
 */
object Diagnosis {
    data class Lamp(val name: String, val id: String, val localKey: String)

    data class Result(
        val host: String,
        val portOpen: Boolean,
        /** Ergebnis je Protokollversion, in verständlichen Worten */
        val perVersion: Map<ProtocolVersion, String>,
        /** Version, mit der die Lampe geantwortet hat – null, wenn keine */
        val workingVersion: ProtocolVersion?,
        /** Name einer anderen Lampe, deren Schlüssel an dieser Adresse passt */
        val belongsTo: String?,
    ) {
        /** Zusammenfassung mit Empfehlung */
        val summary: String
            get() = when {
                !portOpen -> "Unter $host antwortet kein Tuya-Gerät. Die IP-Adresse stimmt nicht, die Lampe ist " +
                    "ausgeschaltet oder sie ist in einem anderen Netz (z. B. Gastnetz). $CLOUD_TIP"
                workingVersion == ProtocolVersion.V31 -> "Die Lampe antwortet unter $host mit dem älteren Protokoll 3.1. " +
                    "Bei 3.1 prüft die Lampe den Local Key erst beim Schalten – reagiert sie danach nicht, " +
                    "„Lampen abrufen“ wiederholen."
                workingVersion != null -> "Die Lampe antwortet unter $host mit Protokoll ${workingVersion.text}."
                belongsTo != null -> "Unter $host antwortet die Lampe „$belongsTo“, nicht diese. " +
                    "Die IP-Adresse ist vertauscht – bitte die richtige IP eintragen."
                else -> "Unter $host ist ein Tuya-Gerät, das aber keinen der bekannten Schlüssel annimmt. " +
                    "Entweder gehört die Adresse einem Gerät, das nicht in der App ist, oder der Local Key dieser " +
                    "Lampe hat sich geändert (neu gekoppelt) – dann in der App „Lampen abrufen“ wiederholen. $CLOUD_TIP"
            }
    }

    /** Erfahrung aus der Praxis: frisch gekoppelte Lampen reagierten erst nach einmaligem Cloud-Kontakt lokal. */
    const val CLOUD_TIP = "Tipp: Frisch gekoppelte Lampen brauchen manchmal einmal kurz Internetzugang, bevor sie " +
        "lokal reagieren – im Router die Sperre für diese Lampe ein paar Minuten aufheben, Lampe aus- und " +
        "einschalten, danach wieder sperren."

    fun run(
        lamp: Lamp, host: String, others: List<Lamp>, port: Int = 6668, timeoutMs: Int = 3000,
    ): Result {
        val open = ForceScan.openHosts(listOf(ForceScan.Target(host, port)), connectTimeoutMs = 1500).isNotEmpty()
        if (!open) return Result(host, false, emptyMap(), null, null)

        val per = linkedMapOf<ProtocolVersion, String>()
        var working: ProtocolVersion? = null
        for (v in ProtocolVersion.entries) {
            per[v] = try {
                TuyaClient(lamp.id, lamp.localKey, host, v, port, timeoutMs).use { c ->
                    val dps = c.status()
                    working = working ?: v
                    "antwortet (${dps.size} Datenpunkte)"
                }
            } catch (e: KeyMismatchException) {
                "Schlüssel abgelehnt"
            } catch (e: SocketTimeoutException) {
                "keine Antwort"
            } catch (e: DeviceUnreachableException) {
                "nicht erreichbar"
            } catch (e: TuyaProtocolException) {
                // z. B. keine Antwort auf die Schlüsselaushandlung (3.4/3.5)
                if (e.cause is SocketTimeoutException || e.cause is EOFException || e.cause is SocketException) "keine Antwort"
                else e.message ?: "Protokollfehler"
            } catch (e: SocketException) {
                "Verbindung abgebrochen"
            } catch (e: EOFException) {
                "Verbindung abgebrochen"
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            Thread.sleep(300) // der Lampe Zeit geben, die vorige Verbindung abzubauen
        }

        val belongsTo = if (working != null) null else others.firstOrNull { o ->
            o.localKey.toByteArray().size == 16 &&
                ForceScan.identify(o.id, o.localKey, listOf(ForceScan.Target(host, port)), timeoutMs = 2000) != null
        }?.name
        return Result(host, true, per, working, belongsTo)
    }
}
