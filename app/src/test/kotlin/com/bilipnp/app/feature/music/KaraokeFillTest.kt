package com.bilipnp.app.feature.music

import org.junit.Assert.assertEquals
import org.junit.Test

class KaraokeFillTest {

    @Test
    fun fillsLinearlyBetweenStartAndEnd() {
        assertEquals(0f, karaokeFill(9_999L, 10_000L, 11_000L), 0.0001f)
        assertEquals(0.25f, karaokeFill(10_250L, 10_000L, 11_000L), 0.0001f)
        assertEquals(0.5f, karaokeFill(10_500L, 10_000L, 11_000L), 0.0001f)
        assertEquals(1f, karaokeFill(11_000L, 10_000L, 11_000L), 0.0001f)
        assertEquals(1f, karaokeFill(12_000L, 10_000L, 11_000L), 0.0001f)
    }

    @Test
    fun missingDurationFallsBackToStep() {
        assertEquals(0f, karaokeFill(9_999L, 10_000L, 10_000L), 0.0001f)
        assertEquals(1f, karaokeFill(10_000L, 10_000L, 10_000L), 0.0001f)
        assertEquals(1f, karaokeFill(10_000L, 10_000L, 9_000L), 0.0001f)
    }
}
