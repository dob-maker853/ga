package de.gespraechsanteil

import kotlin.math.sqrt

/**
 * Online-Clustering von Sprecher-Embeddings.
 *
 * Jeder Sprachabschnitt (von der VAD geliefert) wird in einen Embedding-Vektor
 * umgerechnet. Der Abschnitt wird der Person mit der höchsten Kosinus-Ähnlichkeit
 * zugeordnet; liegt diese unter [threshold], wird eine neue Person angelegt.
 * Die Zentroide werden als (normierte) Summe aller zugeordneten Embeddings geführt.
 *
 * Reine Kotlin-Klasse ohne Android-Abhängigkeit → per Unit-Test prüfbar.
 */
class SpeakerTracker(
    /** Kosinus-Ähnlichkeit, ab der ein Abschnitt als "gleiche Person" gilt. */
    var threshold: Float = 0.5f,
    /** Maximale Personenzahl; 0 = automatisch. */
    var maxSpeakers: Int = 0,
) {
    class Speaker(val id: Int, dim: Int) {
        val sum = FloatArray(dim)
        var segments = 0
        var seconds = 0.0
        fun centroid(): FloatArray = normalized(sum)
    }

    private val speakers = mutableListOf<Speaker>()
    private var nextId = 1

    /** Sprechzeit, die (noch) niemandem zugeordnet werden konnte. */
    var unassignedSeconds = 0.0
        private set

    val all: List<Speaker> get() = speakers

    val totalSeconds: Double get() = speakers.sumOf { it.seconds }

    fun reset() {
        speakers.clear()
        nextId = 1
        unassignedSeconds = 0.0
    }

    /**
     * Ordnet einen Abschnitt zu.
     * @param embedding Sprecher-Embedding (oder null, falls zu kurz zum Berechnen)
     * @param seconds Dauer des Abschnitts
     * @param reliable true, wenn der Abschnitt lang genug ist, um eine neue Person
     *                 anzulegen bzw. den Zentroid zu aktualisieren
     * @return ID der zugeordneten Person oder null
     */
    fun assign(embedding: FloatArray?, seconds: Double, reliable: Boolean): Int? {
        if (embedding == null) {
            unassignedSeconds += seconds
            return null
        }
        val e = normalized(embedding)
        var best: Speaker? = null
        var bestSim = -2f
        for (s in speakers) {
            val sim = dot(e, s.centroid())
            if (sim > bestSim) { bestSim = sim; best = s }
        }

        val limitReached = maxSpeakers in 1..speakers.size
        val target: Speaker = when {
            best != null && (bestSim >= threshold || limitReached || !reliable) -> best
            reliable -> Speaker(nextId++, e.size).also { speakers.add(it) }
            else -> { unassignedSeconds += seconds; return null }
        }

        target.seconds += seconds
        if (reliable || target.segments == 0) {
            for (i in e.indices) target.sum[i] += e[i]
            target.segments++
        }
        mergeSimilar()
        return target.id
    }

    /**
     * Führt Personen zusammen, deren Zentroide sich nachträglich sehr ähnlich
     * geworden sind (korrigiert anfängliche Fehlaufteilungen).
     */
    private fun mergeSimilar() {
        val mergeThreshold = threshold + 0.1f
        var merged = true
        while (merged) {
            merged = false
            loop@ for (i in speakers.indices) for (j in i + 1 until speakers.size) {
                val a = speakers[i]; val b = speakers[j]
                if (dot(a.centroid(), b.centroid()) >= mergeThreshold) {
                    for (k in a.sum.indices) a.sum[k] += b.sum[k]
                    a.segments += b.segments
                    a.seconds += b.seconds
                    speakers.removeAt(j)
                    merged = true
                    break@loop
                }
            }
        }
    }

    /** Ergebnis als Liste (ID, Sekunden, Anteil in %), absteigend nach Anteil. */
    fun shares(): List<Triple<Int, Double, Double>> {
        val total = totalSeconds
        return speakers
            .map { Triple(it.id, it.seconds, if (total > 0) 100.0 * it.seconds / total else 0.0) }
            .sortedByDescending { it.second }
    }

    companion object {
        fun dot(a: FloatArray, b: FloatArray): Float {
            var s = 0f
            for (i in a.indices) s += a[i] * b[i]
            return s
        }

        fun normalized(v: FloatArray): FloatArray {
            val n = sqrt(dot(v, v))
            return if (n == 0f) v.copyOf() else FloatArray(v.size) { v[it] / n }
        }
    }
}
