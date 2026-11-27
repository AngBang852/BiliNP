package com.bilipnp.app.feature.compat

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * site0「解码模式」运行期半边的纯逻辑测试。
 *
 * 判据只落在能证明的东西上：档位 → 是否改写宿主、锚点常量不漂（**含签名形状**）、
 * 摘要/提示文案接线。真机才能证明的部分（宿主是否真的按 `mEnableHwCodec` 切解码器、
 * 框架是否接受 private 成员 hook）不在这里假装覆盖。
 *
 * 批次8 第七段对抗审查 D9 的两处修正：
 * - 断言**签名形状**（零参 + `setItemOptions`），而不是只断言常量字符串 —— 早前那条
 *   `(IjkMediaConfigParams)V` 的错签名就是因为测试从不看签名，一路绿到合并；
 * - "只有显式档位动手"这条**真的把三个档位都摆出来**，而不是只断言默认门控关闭。
 */
class DecodeModePolicyTest {

    @Test
    fun `auto mode never overrides the host`() {
        assertNull(DecodeModePolicy.desiredHardware(DecodePolicy.CodecMode.AUTO))
        assertTrue(DecodeModePolicy.requiresStreamMetadata(DecodePolicy.CodecMode.AUTO))
    }

    @Test
    fun `v3 hardware mode forces hardware on`() {
        assertEquals(true, DecodeModePolicy.desiredHardware(DecodePolicy.CodecMode.V3_HW))
        assertFalse(DecodeModePolicy.requiresStreamMetadata(DecodePolicy.CodecMode.V3_HW))
    }

    @Test
    fun `software mode forces hardware off`() {
        assertEquals(false, DecodeModePolicy.desiredHardware(DecodePolicy.CodecMode.SOFTWARE))
        assertFalse(DecodeModePolicy.requiresStreamMetadata(DecodePolicy.CodecMode.SOFTWARE))
    }

    @Test
    fun `only the two explicit modes ask for a value`() {
        // 三个档位全部摆出来：AUTO 不动，另外两个各给一个明确值。
        val decided = DecodePolicy.CodecMode.entries.associateWith { DecodeModePolicy.desiredHardware(it) }
        assertEquals(setOf(DecodePolicy.CodecMode.AUTO, DecodePolicy.CodecMode.V3_HW, DecodePolicy.CodecMode.SOFTWARE), decided.keys)
        assertNull(decided[DecodePolicy.CodecMode.AUTO])
        assertEquals(true, decided[DecodePolicy.CodecMode.V3_HW])
        assertEquals(false, decided[DecodePolicy.CodecMode.SOFTWARE])
        // 只有 AUTO 需要流元数据才能变成 Smart Auto。
        assertEquals(
            listOf(DecodePolicy.CodecMode.AUTO),
            decided.keys.filter { DecodeModePolicy.requiresStreamMetadata(it) },
        )
    }

    @Test
    fun `describe target spells the no-op case out`() {
        assertEquals("on", DecodeModePolicy.describeTarget(true))
        assertEquals("off", DecodeModePolicy.describeTarget(false))
        assertEquals("不动", DecodeModePolicy.describeTarget(null))
    }

    @Test
    fun `current mode falls back to auto when prefs are unavailable`() {
        // JVM 单测里 Prefs.sp 为 null ⇒ 读取返回默认值，绝不能抛。
        assertEquals(DecodePolicy.CodecMode.AUTO, DecodeModePolicy.currentMode())
        assertEquals("auto", DecodeModePolicy.DEFAULT_MODE)
    }

    @Test
    fun `stored contract values round trip through the engine`() {
        assertEquals(DecodePolicy.CodecMode.AUTO, DecodePolicy.CodecMode.fromStoredValue("auto"))
        assertEquals(DecodePolicy.CodecMode.V3_HW, DecodePolicy.CodecMode.fromStoredValue("v3_hw"))
        assertEquals(DecodePolicy.CodecMode.SOFTWARE, DecodePolicy.CodecMode.fromStoredValue("software"))
        assertEquals(DecodePolicy.CodecMode.AUTO, DecodePolicy.CodecMode.fromStoredValue("garbage"))
        assertEquals("v3_hw", DecodePolicy.CodecMode.V3_HW.storedValue)
    }

    @Test
    fun `describe distinguishes the three outcomes`() {
        val auto = DecodeModePolicy.describe(DecodePolicy.CodecMode.AUTO)
        val hw = DecodeModePolicy.describe(DecodePolicy.CodecMode.V3_HW)
        val sw = DecodeModePolicy.describe(DecodePolicy.CodecMode.SOFTWARE)
        assertEquals(3, setOf(auto, hw, sw).size)
        assertTrue(hw.contains("硬解"))
        assertTrue(sw.contains("软解"))
        assertTrue(auto.contains("Auto"))
        assertTrue(auto.contains("不动"))
    }

    @Test
    fun `anchor constants stay stable and carry the zero-arg signature`() {
        assertEquals(0, DecodeModePolicy.SITE)
        assertEquals("tv.danmaku.ijk.media.player.IjkMediaPlayerItem", DecodeModePolicy.MEDIA_ITEM_CLASS)
        assertEquals("tv.danmaku.ijk.media.player.IjkMediaConfigParams", DecodeModePolicy.PARAMS_CLASS)
        assertEquals("setItemOptions", DecodeModePolicy.METHOD_SET_ITEM_OPTIONS)
        assertEquals("setConfigParams", DecodeModePolicy.METHOD_SET_CONFIG_PARAMS)
        assertEquals("mIjkMediaConfigParams", DecodeModePolicy.FIELD_CONFIG_PARAMS)
        assertEquals("mEnableHwCodec", DecodeModePolicy.FIELD_ENABLE_HW_CODEC)
        assertEquals("DecodeMode(IjkMediaPlayerItem.setItemOptions)", DecodeModePolicy.SIG)
        assertEquals("DecodeMode(IjkMediaPlayerItem.setConfigParams)", DecodeModePolicy.SIG_FALLBACK)
        // ★ 回归护栏（D1）：两个锚点方法在 7.4.0 都是**零参** `()V`。
        // 早前按 `(IjkMediaConfigParams)V` 找方法，钩子从未 armed —— 名字里不许再出现参数表。
        for (name in listOf(DecodeModePolicy.METHOD_SET_ITEM_OPTIONS, DecodeModePolicy.METHOD_SET_CONFIG_PARAMS)) {
            assertFalse("method name must stay bare: $name", name.contains("("))
            assertFalse("method name must stay bare: $name", name.contains(")"))
        }
    }

    @Test
    fun `the dolby field is not treated as a gate any more`() {
        // D4：`mDoblyCheckMediaCodec` 是 EAC3/Dolby 音频硬渲染检查，不是"特殊内容总闸门"。
        // 这条用反射盯着"策略里不许再有 DOLBY 常量"，防止它被悄悄加回来。
        val names = DecodeModePolicy::class.java.declaredFields.map { it.name.uppercase() }
        assertFalse("no DOLBY gate constant expected, got $names", names.any { it.contains("DOLBY") })
    }

    @Test
    fun `mode key is the local contract key and stays whitelisted`() {
        assertEquals("decoder_mode", DecodeModeFeature.MODE_KEY)
        assertEquals("decoder_mode", Prefs.K_DECODER_MODE)
        assertTrue(Prefs.KEY_WHITELIST.contains(Prefs.K_DECODER_MODE))
        assertTrue(Prefs.isAllowedKey(Prefs.K_DECODER_MODE))
    }

    @Test
    fun `will override follows the compat gate and the explicit modes`() {
        // CompatFeature.enabled() 默认关（功能类默认关）⇒ 即使档位是 v3_hw 也不动手。
        assertFalse(DecodeModeFeature.willOverride())
        assertEquals(true, DecodeModePolicy.desiredHardware(DecodePolicy.CodecMode.V3_HW))
        assertEquals(false, DecodeModePolicy.desiredHardware(DecodePolicy.CodecMode.SOFTWARE))
        assertNull(DecodeModePolicy.desiredHardware(DecodePolicy.CodecMode.AUTO))
    }

    @Test
    fun `summary and hint row are wired to the live mode`() {
        val summary = DecodeModeFeature.summary()
        assertTrue(summary.isNotBlank())
        assertTrue(summary.contains("Auto"))
        assertTrue(DecodeModeFeature.TITLE_HINT.isNotBlank())
        assertEquals(DecodeModePolicy.TITLE, "解码模式")
    }
}
