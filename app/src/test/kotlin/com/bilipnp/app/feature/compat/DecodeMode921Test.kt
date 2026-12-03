package com.bilipnp.app.feature.compat

import com.bilipnp.app.feature.compat.DecodePolicy.CodecMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DecodeMode921Test {
    @Test
    fun `resolves only the verified private zero-arg void anchor and primitive flags`() {
        val method = bindings.setItemOptions
        assertEquals("setItemOptions", method.name)
        assertEquals(0, method.parameterCount)
        assertEquals(Void.TYPE, method.returnType)
        assertTrue(java.lang.reflect.Modifier.isPrivate(method.modifiers))
        assertThrows(NoSuchMethodException::class.java) {
            DecodeMode921.Bindings.resolve(ArgumentAnchor::class.java, Params::class.java, Asset::class.java)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DecodeMode921.Bindings.resolve(Item::class.java, Any::class.java, Asset::class.java)
        }
    }

    @Test
    fun `hard and soft selections control option construction and restore every host flag combination`() {
        for (mode in listOf(CodecMode.V3_HW, CodecMode.SOFTWARE)) {
            for (hw in listOf(false, true)) for (race in listOf(false, true)) {
                val params = Params(hw, race)
                val item = Item(params, Asset())
                var calls = 0
                assertEquals("host result", bindings.withOptions(item, mode) {
                    calls++
                    assertEquals(mode == CodecMode.V3_HW, params.mEnableHwCodec)
                    assertFalse(params.mEnableDecodeSwitch)
                    "host result"
                })
                assertEquals(1, calls)
                assertEquals(hw, params.mEnableHwCodec)
                assertEquals(race, params.mEnableDecodeSwitch)
            }
        }
    }

    @Test
    fun `Auto performs no metadata reads and leaves both options alone`() {
        val params = Params(hw = false, race = true)
        val asset = Asset(failReads = true)
        bindings.withOptions(Item(params, asset), CodecMode.AUTO) {
            assertFalse(params.mEnableHwCodec)
            assertTrue(params.mEnableDecodeSwitch)
        }
        assertEquals(0, asset.reads)
    }

    @Test
    fun `protected or unclassified assets stay with host`() {
        for (mode in listOf(CodecMode.SOFTWARE, CodecMode.V3_HW)) {
            for (asset in listOf(
                null, Asset(drm = 1), Asset(drm = 2), Asset(drm = 3), Asset(drm = -1),
                Asset(streams = null), Asset(streams = emptyList()), Asset(streams = listOf(null)),
                Asset(failReads = true),
            )) assertNoOverride(mode, asset = asset)
        }
    }

    @Test
    fun `HDR alpha live capture and audio preload stay with host`() {
        for (mode in listOf(CodecMode.SOFTWARE, CodecMode.V3_HW)) {
            assertNoOverride(mode, live = true)
            assertNoOverride(mode) { mHdrVideoType = 1 }
            assertNoOverride(mode) { mEnableAlphaLayer = true }
            assertNoOverride(mode) { mGetFrameMode = true }
            assertNoOverride(mode) { mEnableRawData = true }
            assertNoOverride(mode) { mAudioOnlyPreload = true }
        }
    }

    @Test
    fun `options are restored and the original host exception propagates without replay`() {
        val params = Params(hw = true, race = true)
        val hostFailure = IllegalStateException("host playback")
        var calls = 0
        assertSame(hostFailure, assertThrows(IllegalStateException::class.java) {
            bindings.withOptions(Item(params, Asset()), CodecMode.SOFTWARE) {
                calls++
                assertFalse(params.mEnableHwCodec)
                assertFalse(params.mEnableDecodeSwitch)
                throw hostFailure
            }
        })
        assertEquals(1, calls)
        assertTrue(params.mEnableHwCodec)
        assertTrue(params.mEnableDecodeSwitch)
    }

    @Test
    fun `missing config or receiver still calls the original`() {
        assertEquals("ok", bindings.withOptions(null, CodecMode.SOFTWARE) { "ok" })
        assertEquals("ok", bindings.withOptions(Item(null, Asset()), CodecMode.V3_HW) { "ok" })
    }

    private fun assertNoOverride(
        mode: CodecMode, asset: Asset? = Asset(), live: Boolean = false,
        configure: Params.() -> Unit = {},
    ) {
        val hw = mode == CodecMode.SOFTWARE
        val params = Params(hw, race = true).apply(configure)
        var calls = 0
        bindings.withOptions(Item(params, asset, live), mode) {
            calls++
            assertEquals(hw, params.mEnableHwCodec)
            assertTrue(params.mEnableDecodeSwitch)
        }
        assertEquals(1, calls)
        assertEquals(hw, params.mEnableHwCodec)
        assertTrue(params.mEnableDecodeSwitch)
    }

    private class Params(hw: Boolean, race: Boolean) {
        var mEnableHwCodec = hw
        var mEnableDecodeSwitch = race
        var mHdrVideoType = 0
        var mEnableAlphaLayer = false
        var mGetFrameMode = false
        var mEnableRawData = false
        var mAudioOnlyPreload = false
    }

    private class Asset(
        private val drm: Int = 0,
        private val streams: List<Any?>? = listOf(Any()),
        private val failReads: Boolean = false,
    ) {
        var reads = 0
        fun getStreamList(): List<Any?>? {
            reads++
            check(!failReads)
            return streams
        }
        fun getDrmType(): Int = drm
    }

    @Suppress("unused")
    private class Item(
        private val mIjkMediaConfigParams: Params?,
        private val mMediaAsset: Asset?,
        private val live: Boolean = false,
    ) {
        fun isLive(): Boolean = live
        private fun setItemOptions() = Unit
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    private class ArgumentAnchor {
        private fun setItemOptions(params: Params) = Unit
    }

    private val bindings = DecodeMode921.Bindings.resolve(Item::class.java, Params::class.java, Asset::class.java)
}
