package com.bilipnp.app.feature.sponsor

import org.junit.Assert.*
import org.junit.Test

class PlaybackRequestGateTest {
    private val a = PlaybackRequestGate.Video("BV1exampleAA", 1L)
    private val b = a.copy(cid = 2L)
    private val c = a.copy(cid = 3L)

    @Test fun repeatedRepliesDoNotStartAnotherRequest() {
        val gate = PlaybackRequestGate()
        assertTrue(gate.select(a))
        val ticket = requireNotNull(gate.submit(2000))
        assertFalse(gate.select(a))
        assertNull(gate.submit(2100))
        assertTrue(gate.finish(ticket))
        assertNull(gate.submit(2100))
    }

    @Test fun onlyTheMostRecentPartIsKeptWhileAnotherRequestIsInFlight() {
        val gate = PlaybackRequestGate()
        gate.select(a)
        val previous = requireNotNull(gate.submit(2000))
        gate.select(b)
        assertNull(gate.submit(3000))
        gate.select(c)
        assertNull(gate.submit(4000))
        assertNull(gate.submit(4500))
        assertFalse(gate.finish(previous))
        val current = requireNotNull(gate.next())
        assertEquals(c, current.video)
        assertEquals(4500L, current.durationMs)
        assertTrue(gate.finish(current))
    }

    @Test fun returningToSameVideoDoesNotResurrectEarlierResponse() {
        val gate = PlaybackRequestGate()
        gate.select(a)
        val previous = requireNotNull(gate.submit(2000))
        gate.select(null)
        gate.select(a)
        assertNull(gate.submit(2000))
        assertFalse(gate.finish(previous))
        val current = requireNotNull(gate.next())
        assertNotEquals(previous.generation, current.generation)
        assertTrue(gate.finish(current))
    }
}
