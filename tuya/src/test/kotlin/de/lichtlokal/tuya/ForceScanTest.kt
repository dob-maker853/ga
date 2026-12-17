package de.lichtlokal.tuya

import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ForceScanTest {
    private val keyA = "aaaaaaaaaaaaaaaa"
    private val keyB = "bbbbbbbbbbbbbbbb"

    @Test fun findsOpenPortsAndIdentifiesLampByKey() {
        FakeDeviceTest.FakeBulb(ProtocolVersion.V35, keyA).use { a ->
            FakeDeviceTest.FakeBulb(ProtocolVersion.V33, keyB).use { b ->
                val dead = ServerSocket(0).use { it.localPort }
                val targets = listOf(dead, a.server.localPort, b.server.localPort).map { ForceScan.Target("127.0.0.1", it) }
                val open = ForceScan.openHosts(targets)
                assertEquals(listOf(a.server.localPort, b.server.localPort), open.map { it.port })

                // Lampe B (3.3) wird an ihrem Schlüssel erkannt, obwohl zuerst Lampe A probiert wird
                val (t, v) = ForceScan.identify("bf00", keyB, open, timeoutMs = 1000)!!
                assertEquals(b.server.localPort, t.port); assertEquals(ProtocolVersion.V33, v)
                val (t2, v2) = ForceScan.identify("bf00", keyA, open, timeoutMs = 1000)!!
                assertEquals(a.server.localPort, t2.port); assertEquals(ProtocolVersion.V35, v2)
                assertNull(ForceScan.identify("bf00", "cccccccccccccccc", open, timeoutMs = 800))
            }
        }
    }

    /** Zwei alte 3.1-Lampen antworten ohne Schlüssel – die richtige wird an ihrer Geräte-ID erkannt. */
    @Test fun twoProtocol31LampsAreNotConfused() {
        FakeDeviceTest.FakeBulb(ProtocolVersion.V31, keyA, deviceId = "arbeitszimmer").use { a ->
            FakeDeviceTest.FakeBulb(ProtocolVersion.V31, keyB, deviceId = "schlafzimmer").use { b ->
                val targets = listOf(a, b).map { ForceScan.Target("127.0.0.1", it.server.localPort) }
                val (t, v) = ForceScan.identify("schlafzimmer", keyB, targets, timeoutMs = 800)!!
                assertEquals(b.server.localPort, t.port); assertEquals(ProtocolVersion.V31, v)
            }
        }
    }

    @Test fun subnetHosts() {
        val h = ForceScan.subnetHosts("192.168.178.48", 24)
        assertEquals(253, h.size)
        assertEquals("192.168.178.1", h.first()); assertEquals("192.168.178.254", h.last())
        assert("192.168.178.48" !in h)
        assertEquals(253, ForceScan.subnetHosts("10.1.2.3", 16).size) // große Netze: nur eigenes /24
    }
}
