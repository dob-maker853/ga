package de.lichtlokal

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * Prozessweite Verwaltung der Internetfreigaben – unabhängig davon, ob das ViewModel neu entsteht
 * (z. B. App geschlossen und wieder geöffnet, während eine Freigabe im Hintergrund läuft).
 *
 *  * Es läuft immer nur **eine** Freigabe gleichzeitig ([exclusive], fair: wer zuerst kommt, ist zuerst dran).
 *  * [active] enthält die Adressen mit laufender Freigabe; die werden beim Zurücksperren offener Freigaben
 *    nicht angetastet, und der [AccessService] beendet sich, sobald die Menge leer ist.
 */
object AccessRegistry {
    private val lock = ReentrantLock(true)
    val active: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Läuft gerade eine Freigabe (für eine beliebige Lampe)? */
    val busy: Boolean get() = lock.isLocked

    fun <T> exclusive(ip: String, block: () -> T): T {
        lock.lock()
        active.add(ip)
        try {
            return block()
        } finally {
            active.remove(ip)
            lock.unlock()
        }
    }
}
