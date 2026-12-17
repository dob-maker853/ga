package de.lichtlokal.tuya

import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * „Gründliche Suche“ für Lampen, die sich nicht per UDP-Broadcast melden (z. B. weil sie keinen
 * Internetzugang mehr haben). Vorbild: der Force-Scan von tinytuya („tinytuya scan -force“).
 *
 *  1. [openHosts]: alle Adressen des Heimnetzes auf offenen Tuya-Port 6668 prüfen.
 *  2. [identify]: herausfinden, welches dieser Geräte die gesuchte Lampe ist – nur die richtige Lampe
 *     akzeptiert ihren Local Key; dabei ergibt sich auch die Protokollversion.
 *
 * Alles bleibt im lokalen Netz. Blockiert – nicht im UI-Thread aufrufen.
 */
object ForceScan {
    /** Ein Ziel im Netz (Port nur für Tests abweichend von 6668). */
    data class Target(val host: String, val port: Int = 6668)

    fun openHosts(targets: List<Target>, connectTimeoutMs: Int = 400, parallelism: Int = 48): List<Target> {
        if (targets.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(parallelism.coerceAtMost(targets.size))
        try {
            val futures = targets.map { t ->
                pool.submit(Callable {
                    runCatching {
                        Socket().use { it.connect(InetSocketAddress(t.host, t.port), connectTimeoutMs) }
                        t
                    }.getOrNull()
                })
            }
            return futures.mapNotNull { runCatching { it.get(connectTimeoutMs + 2000L, TimeUnit.MILLISECONDS) }.getOrNull() }
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * Probiert die Lampe ([deviceId], [localKey]) an den Zielen durch. Reihenfolge der Versionen:
     * 3.4 und 3.5 zuerst – bei falschem Schlüssel scheitern sie schnell; 3.3 schweigt dagegen bis zum Timeout,
     * und 3.1 (ältere Lampen) zuletzt.
     */
    fun identify(
        deviceId: String, localKey: String, targets: List<Target>, timeoutMs: Int = 2000,
    ): Pair<Target, ProtocolVersion>? {
        for (t in targets) {
            for (v in listOf(ProtocolVersion.V34, ProtocolVersion.V35, ProtocolVersion.V33, ProtocolVersion.V31)) {
                val ok = runCatching {
                    TuyaClient(deviceId, localKey, t.host, v, t.port, timeoutMs).use { it.status() }
                }.isSuccess
                if (ok) return t to v
            }
        }
        return null
    }

    /** Alle Adressen eines IPv4-Netzes (höchstens /24 um die eigene Adresse), ohne Netz-, Broadcast- und eigene Adresse. */
    fun subnetHosts(ownIp: String, prefixLength: Int): List<String> {
        val parts = ownIp.split('.').map { it.toInt() }
        require(parts.size == 4)
        val ip = parts.fold(0L) { acc, p -> (acc shl 8) or p.toLong() }
        val prefix = prefixLength.coerceIn(24, 30) // größere Netze nur im eigenen /24 absuchen
        val mask = (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        val net = ip and mask
        val size = 1L shl (32 - prefix)
        return (1 until size - 1).map { net + it }.filter { it != ip }.map { a ->
            "${(a shr 24) and 255}.${(a shr 16) and 255}.${(a shr 8) and 255}.${a and 255}"
        }
    }
}
