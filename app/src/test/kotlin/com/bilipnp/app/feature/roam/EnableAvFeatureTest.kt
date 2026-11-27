package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.regex.Pattern

/** EnableAvFeature（批次5 site23 显示 AV 号）纯逻辑与锚点契约。 */
class EnableAvFeatureTest {

    // ---- forcedConfigValue：仅命中 bv.enable_bv 且开关开时才改写 ----

    @Test
    fun forcesAvModeForEnableBvKey() {
        assertEquals("0", EnableAvFeature.forcedConfigValue("bv.enable_bv", true))
    }

    @Test
    fun leavesEverythingElseUntouched() {
        assertNull(EnableAvFeature.forcedConfigValue("bv.enable_bv", false))
        assertNull(EnableAvFeature.forcedConfigValue("bv.pattern_rule_any", true))
        assertNull(EnableAvFeature.forcedConfigValue(null, true))
        assertNull(EnableAvFeature.forcedConfigValue("", true))
    }

    // ---- shouldWidenPattern：AV-only 正则放宽为 ANY ----

    @Test
    fun widensAvOnlyPatternWhenEnabled() {
        assertTrue(EnableAvFeature.shouldWidenPattern(EnableAvFeature.AV_ONLY_PATTERN, true))
    }

    @Test
    fun keepsPatternWhenDisabledOrAlreadyWide() {
        assertFalse(EnableAvFeature.shouldWidenPattern(EnableAvFeature.AV_ONLY_PATTERN, false))
        assertFalse(EnableAvFeature.shouldWidenPattern(EnableAvFeature.ANY_PATTERN, true))
        assertFalse(EnableAvFeature.shouldWidenPattern("BV1[1-9A-NP-Za-km-z]{9}", true))
        assertFalse(EnableAvFeature.shouldWidenPattern(null, true))
    }

    // ---- 正则语义：放宽后 AV/BV 都能匹配，Span 类型由宿主 d() 判定 ----

    @Test
    fun anyPatternMatchesBothForms() {
        val any = Pattern.compile(EnableAvFeature.ANY_PATTERN)
        assertTrue(any.matcher("av170001").find())
        assertTrue(any.matcher("BV1xx411c7mD").find())
        assertTrue(any.matcher("前av2后BV1xx411c7mD尾").find())
        assertFalse(any.matcher("AV170001").find())
        assertFalse(any.matcher("bv170001").find())
    }

    @Test
    fun avOnlyPatternMatchesAvOnly() {
        val avOnly = Pattern.compile(EnableAvFeature.AV_ONLY_PATTERN)
        assertTrue(avOnly.matcher("av170001").find())
        assertFalse(avOnly.matcher("BV1xx411c7mD").find())
        // av0 非法（上游 [1-9] 起头）
        assertFalse(avOnly.matcher("av0").find())
    }

    // ---- 锚点契约（7.4.0 classes2.dex 实测值） ----

    @Test
    fun anchorConstants() {
        assertEquals(23, EnableAvFeature.SITE)
        assertEquals("com.bilibili.lib.blconfig.ConfigManager", EnableAvFeature.CONFIG_MANAGER)
        assertEquals("com.bilibili.lib.blconfig.Contract", EnableAvFeature.CONTRACT)
        assertEquals("com.bilibili.droid.BVCompat", EnableAvFeature.BV_COMPAT)
        assertEquals("config", EnableAvFeature.CONFIG_METHOD)
        assertEquals("getConfig", EnableAvFeature.GET_CONFIG_METHOD)
        assertEquals("b", EnableAvFeature.MATCH_PATTERN_METHOD)
        assertEquals("bv.enable_bv", EnableAvFeature.ENABLE_BV_KEY)
        // BVCompat.a = "1".equals(config.get("bv.enable_bv", …)) → "0" 即 AV 模式
        assertEquals("0", EnableAvFeature.AV_MODE_VALUE)
        assertEquals("av[1-9]\\d*", EnableAvFeature.AV_ONLY_PATTERN)
        assertEquals("(av[1-9]\\d*)|(BV1[1-9A-NP-Za-km-z]{9})", EnableAvFeature.ANY_PATTERN)
    }
}
