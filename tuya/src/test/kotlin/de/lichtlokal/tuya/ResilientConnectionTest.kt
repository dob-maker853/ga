package de.lichtlokal.tuya

import kotlinx.serialization.json.JsonPrimitive
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Prüft die Selbstheilung gegen simulierte Lampen. */
class ResilientConnectionTest {
    private val key = "0123456789abcdef"

    /** Ein Port, auf dem garantiert niemand lauscht (simuliert „Lampe hat jetzt eine andere IP“). */
    private fun deadPort() = ServerSocket(0).use { it.localPort }

    private fun conn(
        ep: Endpoint?, port: Int, found: DiscoveredDevice?, events: MutableList<ConnectionEvent>,
        saved: MutableList<Endpoint> = mutableListOf(),
    ) = ResilientConnection("bf00", key, ep, { found }, { saved += it }, { events += it }, 2000, 1500, port)

    @Test fun versionChangeAfterFirmwareUpdateIsDetected() {
        FakeDeviceTest.FakeBulb(ProtocolVersion.V35, key).use { bulb ->
            val events = mutableListOf<ConnectionEvent>(); val saved = mutableListOf<Endpoint>()
            // gespeichert ist noch 3.3, Broadcast nicht verfügbar → Version muss durch Probieren gefunden werden
            conn(Endpoint("127.0.0.1", ProtocolVersion.V33), bulb.server.localPort, null, events, saved).use { c ->
                val st = c.run { it.status() }
                assertEquals(JsonPrimitive(500), st["22"])
                assertEquals(ProtocolVersion.V35, c.endpoint?.version)
            }
            assertEquals(listOf(Endpoint("127.0.0.1", ProtocolVersion.V35)), saved)
            assertTrue(events.contains(ConnectionEvent.VersionChanged(ProtocolVersion.V33, ProtocolVersion.V35)))
            assertTrue(events.any { it is ConnectionEvent.Recovered })
        }
    }

    @Test fun newIpFromBroadcastIsAdopted() {
        FakeDeviceTest.FakeBulb(ProtocolVersion.V34, key).use { bulb ->
            val events = mutableListOf<ConnectionEvent>()
            // gespeicherte Adresse 127.0.0.2 ist tot (Simulation lauscht nur auf 127.0.0.1);
            // die Lampe meldet sich per Broadcast unter 127.0.0.1
            val c = ResilientConnection(
                "bf00", key, Endpoint("127.0.0.2", ProtocolVersion.V34),
                locate = { DiscoveredDevice("bf00", "127.0.0.1", "3.4", null) },
                onEvent = { events += it }, timeoutMs = 2000, port = bulb.server.localPort,
            )
            c.use { assertEquals(JsonPrimitive(500), it.run { cl -> cl.status() }["22"]) }
            assertEquals("127.0.0.1", c.endpoint?.ip)
            assertTrue(events.contains(ConnectionEvent.IpChanged("127.0.0.2", "127.0.0.1")))
        }
    }

    @Test fun deadReusedConnectionIsReplacedSilently() {
        FakeDeviceTest.FakeBulb(ProtocolVersion.V34, key).use { bulb ->
            val events = mutableListOf<ConnectionEvent>()
            conn(Endpoint("127.0.0.1", ProtocolVersion.V34), bulb.server.localPort, null, events).use { c ->
                c.run { it.status() }
                bulb.dropConnections()           // Lampe schließt die offene Verbindung
                Thread.sleep(100)
                c.run { it.set(BulbCodec.switch(BulbScheme.B, true)) }
                assertEquals(JsonPrimitive(true), c.run { it.status() }["20"])
            }
            assertTrue(events.none { it is ConnectionEvent.Unreachable || it is ConnectionEvent.KeyMismatch })
            assertTrue(events.contains(ConnectionEvent.StaleConnectionReplaced))
        }
    }

    @Test fun connectionResetByLampIsRetriedQuietly() {
        FakeDeviceTest.FakeBulb(ProtocolVersion.V33, key).use { bulb ->
            val events = mutableListOf<ConnectionEvent>()
            var located = 0
            bulb.resetNext = 1
            ResilientConnection("bf00", key, Endpoint("127.0.0.1", ProtocolVersion.V33), { located++; null },
                onEvent = { events += it }, timeoutMs = 2000, port = bulb.server.localPort).use { c ->
                assertEquals(JsonPrimitive(500), c.run { it.status() }["22"])
                assertEquals(ProtocolVersion.V33, c.endpoint?.version) // keine Versionsänderung durch Probieren
            }
            assertEquals(listOf<ConnectionEvent>(ConnectionEvent.ResetRetried), events)
            assertEquals(0, located) // keine WLAN-Suche nötig
        }
    }

    /**
     * Die Lampe bestätigt auch unverständliche Befehle. Beim Durchprobieren der Versionen darf ein solcher
     * „Erfolg“ nicht dazu führen, dass eine falsche Version gespeichert wird.
     */
    @Test fun healingDoesNotAdoptVersionFromBogusAcknowledgement() {
        FakeDeviceTest.FakeBulb(ProtocolVersion.V33, key).use { bulb ->
            bulb.ackGarbage = true
            val saved = mutableListOf<Endpoint>()
            // gespeichert ist fälschlich 3.5 – die Lampe spricht 3.3
            conn(Endpoint("127.0.0.1", ProtocolVersion.V35), bulb.server.localPort, null, mutableListOf(), saved).use { c ->
                c.run { it.set(BulbCodec.switch(BulbScheme.B, true)) }
                assertEquals(ProtocolVersion.V33, c.endpoint?.version)
            }
            assertEquals(listOf(Endpoint("127.0.0.1", ProtocolVersion.V33)), saved)
        }
    }

    /** Abgelehnte Verbindung = Gerät läuft → nicht als stromlos melden. */
    @Test fun refusedConnectionIsNotPoweredOff() {
        val e = DeviceUnreachableException("x", java.net.ConnectException("failed to connect: ECONNREFUSED (Connection refused)"))
        assertEquals(true, e.hostAlive)
        val t = DeviceUnreachableException("x", java.net.SocketTimeoutException("failed to connect after 5000ms"))
        assertEquals(false, t.hostAlive)
    }

    @Test fun changedKeyIsReportedAsSuch() {
        FakeDeviceTest.FakeBulb(ProtocolVersion.V34, "ffffffffffffffff").use { bulb ->
            val events = mutableListOf<ConnectionEvent>()
            conn(Endpoint("127.0.0.1", ProtocolVersion.V34), bulb.server.localPort,
                DiscoveredDevice("bf00", "127.0.0.1", "3.4", null), events).use { c ->
                assertFailsWith<KeyMismatchException> { c.run { it.status() } }
            }
            assertTrue(events.any { it is ConnectionEvent.KeyMismatch })
        }
    }

    /** Stromlos (meldet sich nicht) vs. im WLAN, aber Port zu – die App zeigt das erste als „Aus“. */
    @Test fun poweredOffIsDistinguishedFromBlocked() {
        val dead = deadPort()
        // Stromlose Lampe (niemand antwortet → Zeitüberschreitung) lässt sich nicht netzunabhängig nachstellen –
        // manche Umgebungen lehnen jede Verbindung ab. Die Einordnung prüft daher refusedConnectionIsNotPoweredOff.
        // Geschlossener Port auf laufendem Gerät (Verbindung abgelehnt): nicht stromlos
        val refused = assertFailsWith<DeviceUnreachableException> {
            conn(Endpoint("127.0.0.1", ProtocolVersion.V33), dead, null, mutableListOf()).use { c -> c.run { it.status() } }
        }
        assertEquals(true, refused.lampSeen)
        assertEquals(false, refused.identityConfirmed) // abgelehnt, aber nicht nachgewiesen, dass es *diese* Lampe ist
        val blocked = assertFailsWith<DeviceUnreachableException> {
            conn(Endpoint("127.0.0.1", ProtocolVersion.V33), dead, DiscoveredDevice("bf00", "127.0.0.1", "3.3", null), mutableListOf())
                .use { c -> c.run { it.status() } }
        }
        assertEquals(true, blocked.lampSeen)
        assertEquals(true, blocked.identityConfirmed) // per Broadcast mit eigener ID gemeldet
    }

    @Test fun lampGoneIsReportedAsUnreachable() {
        val events = mutableListOf<ConnectionEvent>()
        conn(Endpoint("127.0.0.1", ProtocolVersion.V33), deadPort(), null, events).use { c ->
            assertFailsWith<DeviceUnreachableException> { c.run { it.status() } }
        }
        assertTrue(events.any { it is ConnectionEvent.Unreachable })
    }
}
