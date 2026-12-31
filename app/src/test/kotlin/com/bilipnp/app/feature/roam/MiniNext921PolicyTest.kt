package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.framework.HostVersion
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniNext921PolicyTest {
    @Test
    fun `921 924 925 and 926 opt into the new adapter`() {
        for (version in HostVersion.entries) {
            val supported = MiniNext921Policy.supports(version)
            if (version == HostVersion.BILI_9_21_0 || version == HostVersion.BILI_9_24_0 ||
                version == HostVersion.BILI_9_25_0 || version == HostVersion.BILI_9_26_0
            ) {
                assertTrue(supported)
            } else {
                assertFalse(supported)
            }
        }
    }

    @Test
    fun `only explicit true is automatic and a defaulted argument is absent`() {
        assertTrue(MiniNext921Policy.theseus2Automatic(true, 4))
        assertTrue(MiniNext921Policy.theseus2Automatic(true, 20))
        assertFalse(MiniNext921Policy.theseus2Automatic(false, 20))
        assertFalse(MiniNext921Policy.theseus2Automatic(null, 24))
        assertFalse(MiniNext921Policy.theseus2Automatic(true, 8))
    }

    @Test
    fun `replay or unknown current item is not a next item`() {
        assertTrue(MiniNext921Policy.changesItem(1, 2))
        assertFalse(MiniNext921Policy.changesItem(1, 1))
        assertFalse(MiniNext921Policy.changesItem(null, 2))
        assertFalse(MiniNext921Policy.changesItem(-1, 0))
    }

    @Test
    fun `legacy next needs the completion callback and host auto marker`() {
        assertTrue(MiniNext921Policy.legacyAutomatic(true, 99))
        assertFalse(MiniNext921Policy.legacyAutomatic(false, 99))
        assertFalse(MiniNext921Policy.legacyAutomatic(true, 0))
        assertFalse(MiniNext921Policy.legacyAutomatic(true, null))
    }

    @Test
    fun `disabled manual and ordinary next all pass`() {
        for (enabled in listOf(false, true)) for (automatic in listOf(false, true)) {
            for (related in listOf(false, true)) {
                val suppress = MiniNext921Policy.shouldSuppress(enabled, automatic, related)
                if (enabled && automatic && related) assertTrue(suppress) else assertFalse(suppress)
            }
        }
    }

    @Test
    fun `only the mapped recommendation instance is recognized even for the same aid`() {
        data class Video(val aid: Long)
        val mapped = Video(32)
        val ordinary = Video(32)
        val items = MiniNextRelatedItems()
        assertFalse(mapped in items)
        items.record(mapped)
        items.record(mapped)
        assertTrue(mapped in items)
        assertFalse(ordinary in items)
        assertFalse(null in items)
        assertFalse(MiniNext921Policy.shouldSuppress(true, true, ordinary in items))
        assertFalse(MiniNext921Policy.shouldSuppress(true, false, mapped in items))
    }
}
