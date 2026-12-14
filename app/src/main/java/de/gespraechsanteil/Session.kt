package de.gespraechsanteil

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class SpeakerShare(val id: Int, val name: String, val seconds: Double, val percent: Double)

data class SessionState(
    val running: Boolean = false,
    val loadingModels: Boolean = false,
    val speechNow: Boolean = false,
    val elapsedSeconds: Double = 0.0,
    val speakers: List<SpeakerShare> = emptyList(),
    val lastSpeakerId: Int? = null,
    val error: String? = null,
)

/** Gemeinsamer Zustand zwischen Hintergrund-Dienst und Oberfläche. */
object Session {
    val tracker = SpeakerTracker()
    private val names = mutableMapOf<Int, String>()

    private val _state = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = _state.asStateFlow()

    fun update(transform: (SessionState) -> SessionState) = _state.update(transform)

    fun nameOf(id: Int): String = synchronized(names) { names[id] } ?: "Person $id"

    fun rename(id: Int, name: String) {
        synchronized(names) {
            if (name.isBlank()) names.remove(id) else names[id] = name.trim()
        }
        publishShares()
    }

    /** Überträgt die aktuellen Anteile aus dem Tracker in den UI-Zustand. */
    fun publishShares(lastSpeakerId: Int? = _state.value.lastSpeakerId) {
        val list = synchronized(tracker) {
            tracker.shares().map { (id, sec, pct) -> SpeakerShare(id, nameOf(id), sec, pct) }
        }
        _state.update { it.copy(speakers = list, lastSpeakerId = lastSpeakerId) }
    }

    fun reset() {
        synchronized(tracker) { tracker.reset() }
        synchronized(names) { names.clear() }
        _state.update { SessionState(running = it.running) }
    }
}
