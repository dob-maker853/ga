package de.lichtlokal.tuya

import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class DiagnosisTest {
    private val kueche = Diagnosis.Lamp("Küche", "bf01", "aaaaaaaaaaaaaaaa")
    private val schlafzimmer = Diagnosis.Lamp("Schlafzimmer", "bf02", "bbbbbbbbbbbbbbbb")

    @Test fun findsWorkingVersion() {
        FakeDeviceTest.FakeBulb(ProtocolVersion.V35, schlafzimmer.localKey, deviceId = schlafzimmer.id).use { b ->
            val r = Diagnosis.run(schlafzimmer, "127.0.0.1", listOf(kueche), b.server.localPort, 1000)
            assertEquals(ProtocolVersion.V35, r.workingVersion)
            assertNull(r.belongsTo)
        }
    }

    @Test fun detectsSwappedIp() {
        // Unter der eingetragenen Adresse sitzt in Wahrheit die Küche
        FakeDeviceTest.FakeBulb(ProtocolVersion.V34, kueche.localKey, deviceId = kueche.id).use { k ->
            val r = Diagnosis.run(schlafzimmer, "127.0.0.1", listOf(kueche), k.server.localPort, 1000)
            assertNull(r.workingVersion)
            assertEquals("Küche", r.belongsTo)
            assert(r.summary.contains("vertauscht"))
        }
    }

    /** Alte 3.1-Lampe: wird erkannt, die Prüfung empfiehlt dann 3.1. */
    @Test fun findsProtocol31() {
        FakeDeviceTest.FakeBulb(ProtocolVersion.V31, schlafzimmer.localKey, deviceId = schlafzimmer.id).use { b ->
            val r = Diagnosis.run(schlafzimmer, "127.0.0.1", listOf(kueche), b.server.localPort, 1000)
            assertEquals(ProtocolVersion.V31, r.workingVersion)
        }
    }

    @Test fun reportsClosedPort() {
        val dead = ServerSocket(0).use { it.localPort }
        val r = Diagnosis.run(schlafzimmer, "127.0.0.1", listOf(kueche), dead, 1000)
        assertFalse(r.portOpen)
    }
}
