package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 清单行 200「过滤渐变色弹幕」的纯逻辑测试（site 52）。
 *
 * 这一项在 7.4.0 走的是**宿主自带开关**（`DanmuPlayerConfig#getPlayerDanmakuBlockcolorful`），
 * 不是上游那套已删除的彩色弹幕来源列表通路，所以测试只能覆盖「恒置的值」与「锚点常量」，
 * 「宿主是否真按这个布尔过滤」属真机验证范围。
 */
class BlockColorfulPolicyTest {

    @Test
    fun `the desired value filters colorful danmaku`() {
        assertTrue(BlockColorfulPolicy.DESIRED)
    }

    @Test
    fun `describe distinguishes the two states`() {
        val on = BlockColorfulPolicy.describe(true)
        val off = BlockColorfulPolicy.describe(false)
        assertTrue(on.contains(BlockColorfulPolicy.METHOD_GET_BLOCK_COLORFUL))
        assertTrue(on.contains("true"))
        assertTrue(off.contains("跟随宿主"))
        assertNotEquals(on, off)
    }

    @Test
    fun `anchor constants match the audited 7_4_0 evidence`() {
        assertEquals(52, BlockColorfulPolicy.SITE)
        assertEquals(
            "com.bapis.bilibili.community.service.dm.v1.DanmuPlayerConfig",
            BlockColorfulPolicy.HOST_CLASS,
        )
        assertEquals(
            "com.bapis.bilibili.community.service.dm.v1.DanmuDefaultPlayerConfig",
            BlockColorfulPolicy.HOST_CLASS_FALLBACK,
        )
        assertEquals("getPlayerDanmakuBlockcolorful", BlockColorfulPolicy.METHOD_GET_BLOCK_COLORFUL)
    }

    @Test
    fun `the two sigs are distinct and carry the feature name`() {
        val main = BlockColorfulPolicy.SIG
        val fallback = BlockColorfulPolicy.SIG_FALLBACK
        assertNotEquals(main, fallback)
        assertTrue(main.startsWith("roam.block_colorful_dm("))
        assertTrue(fallback.startsWith("roam.block_colorful_dm("))
        assertTrue(main.contains("DanmuPlayerConfig."))
        assertTrue(fallback.contains("DanmuDefaultPlayerConfig."))
    }

    @Test
    fun `summary states the mechanism and the upstream difference`() {
        val summary = BlockColorfulPolicy.SUMMARY
        assertTrue(summary.contains("playerDanmakuBlockcolorful"))
        assertTrue(summary.contains("来源列表"))
    }

    @Test
    fun `title is user facing`() {
        assertEquals("过滤渐变色弹幕", BlockColorfulPolicy.TITLE)
    }
}
