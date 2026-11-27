package com.bilipnp.app.ui.nativeui

import org.junit.Assert.*
import org.junit.Test

class LogClockTest {
    @Test fun preciseMinutesAndBoundaries(){
        assertEquals(0,AnchoredLogMenu.minute("00:00"));assertEquals(1439,AnchoredLogMenu.minute("23:59"))
        assertEquals(65,AnchoredLogMenu.minute("01:05"));assertEquals("01:05",AnchoredLogMenu.clock(65))
    }
    @Test fun malformedTimesCannotBecomeSilentMatches(){
        for(s in listOf("24:00","19:60","7:00","10-30","aa:00","-1:00")) assertNull(s,AnchoredLogMenu.minute(s))
    }
}
