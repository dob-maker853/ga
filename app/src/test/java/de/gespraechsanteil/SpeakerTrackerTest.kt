package de.gespraechsanteil

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SpeakerTrackerTest {
    private val dim = 192
    private val rnd = Random(42)

    private fun randomVec() = FloatArray(dim) { rnd.nextFloat() * 2 - 1 }

    /** Simuliert ein Embedding: Stimm-"Fingerabdruck" + Rauschen. */
    private fun noisy(base: FloatArray, noise: Float = 0.6f): FloatArray {
        val b = SpeakerTracker.normalized(base)
        val n = SpeakerTracker.normalized(randomVec())
        return FloatArray(dim) { b[it] + noise * n[it] }
    }

    @Test
    fun `drei Personen werden getrennt und Anteile stimmen`() {
        val voices = List(3) { randomVec() }
        val talkTime = listOf(60.0, 30.0, 10.0) // Sekunden → 60 / 30 / 10 %
        val tracker = SpeakerTracker(threshold = 0.5f)
        // abwechselnde Beiträge zu je 2 s
        val remaining = talkTime.toMutableList()
        var i = 0
        while (remaining.any { it > 0 }) {
            val v = i++ % 3
            if (remaining[v] <= 0) continue
            tracker.assign(noisy(voices[v]), 2.0, reliable = true)
            remaining[v] -= 2.0
        }
        assertEquals(3, tracker.all.size)
        val pct = tracker.shares().map { it.third }
        assertEquals(60.0, pct[0], 0.5)
        assertEquals(30.0, pct[1], 0.5)
        assertEquals(10.0, pct[2], 0.5)
    }

    @Test
    fun `Personenlimit verhindert zusätzliche Personen`() {
        val tracker = SpeakerTracker(threshold = 0.9f, maxSpeakers = 2)
        repeat(20) { tracker.assign(randomVec(), 1.5, reliable = true) }
        assertEquals(2, tracker.all.size)
        assertEquals(30.0, tracker.totalSeconds, 1e-9)
    }

    @Test
    fun `kurze Abschnitte legen keine neue Person an`() {
        val tracker = SpeakerTracker(threshold = 0.5f)
        tracker.assign(randomVec(), 0.5, reliable = false)
        assertEquals(0, tracker.all.size)
        assertEquals(0.5, tracker.unassignedSeconds, 1e-9)
        val voice = randomVec()
        tracker.assign(noisy(voice), 2.0, reliable = true)
        tracker.assign(noisy(randomVec()), 0.5, reliable = false) // wird der nächsten Person zugeschlagen
        assertEquals(1, tracker.all.size)
        assertEquals(2.5, tracker.totalSeconds, 1e-9)
    }

    @Test
    fun `Personen lassen sich von Hand zusammenlegen`() {
        val tracker = SpeakerTracker(threshold = 0.5f)
        val merges = mutableListOf<Pair<Int, Int>>()
        tracker.onMerged = { into, from -> merges += into to from }
        val a = randomVec(); val b = randomVec()
        tracker.assign(noisy(a), 3.0, reliable = true)
        tracker.assign(noisy(b), 2.0, reliable = true)
        assertEquals(2, tracker.all.size)
        assertTrue(tracker.merge(intoId = 1, fromId = 2))
        assertEquals(1, tracker.all.size)
        assertEquals(5.0, tracker.all[0].seconds, 1e-9)
        assertEquals(listOf(1 to 2), merges)
        assertFalse(tracker.merge(intoId = 1, fromId = 2))
    }

    @Test
    fun `Hörprobe wird behalten und bevorzugt längere Abschnitte`() {
        val tracker = SpeakerTracker(threshold = 0.5f)
        val voice = randomVec()
        val short = FloatArray(16) { 0.1f }
        val long = FloatArray(32) { 0.2f }
        tracker.assign(noisy(voice), 1.2, reliable = true, audio = short)
        assertArrayEquals(short, tracker.all[0].sample, 0f)
        tracker.assign(noisy(voice), 3.0, reliable = true, audio = long)
        assertArrayEquals(long, tracker.all[0].sample, 0f)
        // Kurze Abschnitte ersetzen eine vorhandene Hörprobe nicht.
        tracker.assign(noisy(voice, 0.1f), 1.2, reliable = true, audio = short)
        assertArrayEquals(long, tracker.all[0].sample, 0f)
        tracker.reset()
        assertEquals(0, tracker.all.size)
    }
}
