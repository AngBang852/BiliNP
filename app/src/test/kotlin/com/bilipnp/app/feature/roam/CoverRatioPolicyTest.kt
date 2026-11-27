package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「推荐封面比例」的纯逻辑单测。
 *
 * 上游 = `biliroaming\Pd.java:200-201`（读设置转 float）+ `Pd.java:275-281`
 * （`setFloatField(config, "smallCoverWhRatio", f)`，0 表示不写）。
 * 选项数组 = `jadx-biliroaming\resources\res\values\arrays.xml:183-192`。
 */
class CoverRatioPolicyTest {

    @Test
    fun `upstream options are mirrored verbatim`() {
        // 上游 entries/entryValues 逐条对齐（顺序也一致），末尾多一档宿主兜底值 1.6
        assertEquals(
            listOf("0", "1.777778", "1.333333", "1.6"),
            CoverRatioPolicy.OPTIONS.map { it.value },
        )
        assertEquals("follow default 0", CoverRatioPolicy.OFF_VALUE, CoverRatioPolicy.OPTIONS.first().value)
        assertEquals("1.6f", CoverRatioPolicy.HOST_FALLBACK_RATIO, 1.6f, 0.0f)
    }

    @Test
    fun `ratio parsing accepts the upstream values`() {
        assertEquals(1.777778f, CoverRatioPolicy.ratioOf("1.777778"), 0.000001f)
        assertEquals(1.333333f, CoverRatioPolicy.ratioOf("1.333333"), 0.000001f)
        assertEquals(1.6f, CoverRatioPolicy.ratioOf("1.6"), 0.000001f)
        assertEquals(1.6f, CoverRatioPolicy.ratioOf(" 1.6 "), 0.000001f)
    }

    @Test
    fun `zero empty and junk all mean keep the cloud value`() {
        for (raw in listOf(null, "", "   ", "0", "abc", "NaN", "-1", "0.1", "9", "1,6")) {
            assertEquals("raw=$raw", 0f, CoverRatioPolicy.ratioOf(raw), 0.0f)
            assertTrue("raw=$raw", CoverRatioPolicy.isOff(CoverRatioPolicy.ratioOf(raw)))
        }
    }

    @Test
    fun `range guard keeps only sane ratios`() {
        assertEquals(0.5f, CoverRatioPolicy.ratioOf("0.5"), 0.0f)
        assertEquals(4.0f, CoverRatioPolicy.ratioOf("4.0"), 0.0f)
        assertEquals(0f, CoverRatioPolicy.ratioOf("0.49"), 0.0f)
        assertEquals(0f, CoverRatioPolicy.ratioOf("4.01"), 0.0f)
    }

    @Test
    fun `label falls back to the cloud option for unknown storage`() {
        assertEquals("跟随云控（默认）", CoverRatioPolicy.label(null))
        assertEquals("跟随云控（默认）", CoverRatioPolicy.label("0"))
        assertEquals("跟随云控（默认）", CoverRatioPolicy.label("nonsense"))
        assertEquals("16:9", CoverRatioPolicy.label("1.777778"))
        assertEquals("4:3", CoverRatioPolicy.label("1.333333"))
    }

    @Test
    fun `summary says what is stored and what happens next`() {
        assertTrue(CoverRatioPolicy.summary("0").contains("跟随云控"))
        assertTrue(CoverRatioPolicy.summary(null).contains("跟随云控"))
        val sixteenNine = CoverRatioPolicy.summary("1.777778")
        assertTrue(sixteenNine.contains("16:9"))
        assertTrue(sixteenNine.contains("1.777778"))
        assertTrue(sixteenNine.contains("刷新"))
        assertTrue(CoverRatioPolicy.summary("9").contains("非法"))
    }

    @Test
    fun `entry arrays stay in sync with the option table`() {
        assertEquals(CoverRatioPolicy.OPTIONS.size, CoverRatioPolicy.ENTRY_LABELS.size)
        assertEquals(CoverRatioPolicy.OPTIONS.size, CoverRatioPolicy.ENTRY_VALUES.size)
        assertEquals("16:9", CoverRatioPolicy.ENTRY_LABELS[1].toString())
        assertEquals("1.777778", CoverRatioPolicy.ENTRY_VALUES[1])
    }

    @Test
    fun `describe never logs urls or content`() {
        val off = CoverRatioPolicy.describe(enabled = false, want = 0f, hostRatio = 1.6f)
        assertEquals("enabled=false want=keep host=1.6", off)
        val on = CoverRatioPolicy.describe(enabled = true, want = 1.777778f, hostRatio = 1.6f)
        assertEquals("enabled=true want=1.777778 host=1.6", on)
    }

    @Test
    fun `anchors are pinned to the 740 evidence`() {
        // 证据：D:\bilinp_tmp\smali4audit\com\bilibili\pegasus\api\modelv2\Config.smali:250
        //       + ...\promo\index\IndexFeedFragmentV2.smali:2275/2283
        //       + ...\promo\index\config\PegasusConfigHandleKt.smali:122-150
        assertEquals("com.bilibili.pegasus.api.modelv2.Config", CoverRatioPolicy.HOST_CONFIG_CLASS)
        assertEquals("smallCoverWhRatio", CoverRatioPolicy.HOST_CONFIG_FIELD)
        assertEquals("com.bilibili.pegasus.promo.index.config.PegasusConfigHandleKt", CoverRatioPolicy.HOST_APPLY_CLASS)
        assertEquals("d", CoverRatioPolicy.HOST_APPLY_METHOD)
        assertEquals(42, CoverRatioFeature.SITE)
        assertEquals("roam.cover_ratio(PegasusConfigHandleKt.d)", CoverRatioFeature.SIG)
    }

    @Test
    fun `storage key is whitelisted and defaults to follow cloud`() {
        assertEquals("roam.cover_ratio", Prefs.K_ROAM_COVER_RATIO)
        assertTrue(Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_COVER_RATIO))
        assertEquals("0", Prefs.string(Prefs.K_ROAM_COVER_RATIO, "0"))
    }
}
