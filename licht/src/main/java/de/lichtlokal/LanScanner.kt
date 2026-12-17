package de.lichtlokal

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import de.lichtlokal.tuya.DiscoveredDevice
import de.lichtlokal.tuya.Discovery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sucht Tuya-Geräte im WLAN: lauscht auf die UDP-Broadcasts der Geräte (Ports 6666/6667/7000)
 * und fragt Geräte mit Protokoll 3.5 zusätzlich aktiv an. Es verlässt kein Paket das lokale Netz.
 */
class LanScanner(private val context: Context) {

    /**
     * @param untilId falls gesetzt, endet die Suche, sobald sich dieses Gerät gemeldet hat
     */
    suspend fun scan(durationMs: Long = 7000, untilId: String? = null): List<DiscoveredDevice> = withContext(Dispatchers.IO) {
        val done = AtomicBoolean(false)
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        // Ohne MulticastLock verwerfen viele Android-Geräte eingehende Broadcasts, um Strom zu sparen.
        val lock = wifi.createMulticastLock("licht-lokal-suche").apply { setReferenceCounted(false); acquire() }
        try {
            val found = linkedMapOf<String, DiscoveredDevice>()
            val (ownIp, broadcast) = localAddresses()
            coroutineScope {
                Discovery.PORTS.map { port ->
                    async {
                        runCatching { listen(port, durationMs, if (port == 7000) ownIp to broadcast else null, untilId, done) }
                            .getOrDefault(emptyList())
                    }
                }.awaitAll().flatten().forEach { found[it.id] = it }
            }
            found.values.toList()
        } finally {
            lock.release()
        }
    }

    private fun listen(
        port: Int, durationMs: Long, request: Pair<String?, InetAddress?>?,
        untilId: String?, done: AtomicBoolean,
    ): List<DiscoveredDevice> {
        val result = mutableListOf<DiscoveredDevice>()
        DatagramSocket(null).use { sock ->
            sock.reuseAddress = true
            sock.broadcast = true
            sock.bind(InetSocketAddress(port))
            val end = System.currentTimeMillis() + durationMs
            var nextRequest = 0L
            val buf = ByteArray(2048)
            while (true) {
                val now = System.currentTimeMillis()
                if (now >= end || done.get()) break
                if (request != null && now >= nextRequest) {
                    sendRequest(sock, request.first, request.second)
                    nextRequest = now + 2000
                }
                // kurze Wartezeit, damit ein Ende der Suche (done) schnell bemerkt wird
                sock.soTimeout = minOf(300L, minOf(end, if (request != null) nextRequest else end) - now).toInt().coerceAtLeast(1)
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(pkt)
                } catch (e: SocketTimeoutException) {
                    continue
                }
                Discovery.parse(buf.copyOf(pkt.length))?.let { d ->
                    // Absenderadresse ist verlässlicher als die IP im Paket (z. B. nach DHCP-Wechsel)
                    result += d.copy(ip = pkt.address?.hostAddress ?: d.ip)
                    if (d.id == untilId) done.set(true)
                }
            }
        }
        return result
    }

    private fun sendRequest(sock: DatagramSocket, ownIp: String?, broadcast: InetAddress?) {
        val data = Discovery.requestPacket(ownIp ?: "0.0.0.0")
        for (target in listOfNotNull(broadcast, InetAddress.getByName("255.255.255.255")).distinct()) {
            runCatching { sock.send(DatagramPacket(data, data.size, target, 7000)) }
        }
    }

    /** Alle Adressen des Heimnetzes (für die gründliche Suche), ohne die eigene. */
    fun subnetHosts(): List<String> {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val lp = cm.getLinkProperties(cm.activeNetwork) ?: return emptyList()
        val la = lp.linkAddresses.firstOrNull { it.address is Inet4Address } ?: return emptyList()
        return de.lichtlokal.tuya.ForceScan.subnetHosts(la.address.hostAddress ?: return emptyList(), la.prefixLength)
    }

    /** Eigene IPv4-Adresse und Broadcast-Adresse des aktiven Netzes. */
    private fun localAddresses(): Pair<String?, InetAddress?> {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val lp = cm.getLinkProperties(cm.activeNetwork) ?: return null to null
        val la = lp.linkAddresses.firstOrNull { it.address is Inet4Address } ?: return null to null
        val ip = la.address.address
        val prefix = la.prefixLength
        val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
        val ipInt = ip.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }
        val bc = ipInt or mask.inv()
        val bcAddr = InetAddress.getByAddress(ByteArray(4) { (bc ushr (24 - it * 8)).toByte() })
        return la.address.hostAddress to bcAddr
    }
}
