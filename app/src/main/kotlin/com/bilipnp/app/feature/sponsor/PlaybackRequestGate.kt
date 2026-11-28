package com.bilipnp.app.feature.sponsor

/** Latest active video wins; one network request in flight and at most one queued identity. */
internal class PlaybackRequestGate {
    data class Video(val bvid: String, val cid: Long)
    data class Ticket(val video: Video, val durationMs: Long, val generation: Long)

    private var video: Video? = null
    private var generation = 0L
    private var startedGeneration = -1L
    private var running: Ticket? = null
    private var queued: Ticket? = null

    fun select(next: Video?): Boolean {
        if (video == next) return false
        video = next
        generation++
        queued = null
        return true
    }

    fun submit(durationMs: Long): Ticket? {
        val current = video ?: return null
        if (startedGeneration == generation) return null
        val ticket = Ticket(current, durationMs, generation)
        if (running != null) {
            queued = ticket
            return null
        }
        startedGeneration = generation
        running = ticket
        return ticket
    }

    fun finish(ticket: Ticket): Boolean {
        if (running != ticket) return false
        running = null
        return ticket.generation == generation
    }

    fun next(): Ticket? {
        val pending = queued ?: return null
        queued = null
        return submit(pending.durationMs)
    }
}
