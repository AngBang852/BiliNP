package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 清单行 142「强制开启泰区评论弹幕」纯逻辑层的单测（site 56）。
 *
 * 全部断言打在**生产路径**上（`ForceCommentPolicy.forcedArgs` / `describe`），
 * 不复制常量、不自己实现一遍判定 —— 唯一的例外是锚点常量稳定性与 Prefs 键接线。
 */
class ForceCommentPolicyTest {

    // ---- forcedArgs：唯一的改写入口 ----

    @Test
    fun `forced args turn the first boolean on`() {
        val args = listOf<Any?>(false, false, true)
        val forced = ForceCommentPolicy.forcedArgs(args)
        assertEquals(listOf<Any?>(true, false, true), forced?.toList())
    }

    @Test
    fun `already allowed danmaku is left alone`() {
        assertNull(ForceCommentPolicy.forcedArgs(listOf<Any?>(true, true, false)))
    }

    @Test
    fun `wrong arity is left alone`() {
        assertNull(ForceCommentPolicy.forcedArgs(null))
        assertNull(ForceCommentPolicy.forcedArgs(emptyList()))
        assertNull(ForceCommentPolicy.forcedArgs(listOf<Any?>(false, false)))
        assertNull(ForceCommentPolicy.forcedArgs(listOf<Any?>(false, false, false, false)))
    }

    @Test
    fun `a non boolean first argument is left alone`() {
        assertNull(ForceCommentPolicy.forcedArgs(listOf<Any?>("false", false, false)))
        assertNull(ForceCommentPolicy.forcedArgs(listOf<Any?>(0, false, false)))
        assertNull(ForceCommentPolicy.forcedArgs(listOf<Any?>(null, false, false)))
    }

    @Test
    fun `the other two booleans are passed through untouched`() {
        val forced = ForceCommentPolicy.forcedArgs(listOf<Any?>(false, true, true))
        assertEquals(true, forced?.get(0))
        assertEquals(true, forced?.get(1))
        assertEquals(true, forced?.get(2))

        val other = ForceCommentPolicy.forcedArgs(listOf<Any?>(false, false, false))
        assertEquals(false, other?.get(1))
        assertEquals(false, other?.get(2))
    }

    @Test
    fun `the original argument list is never mutated`() {
        val args = listOf<Any?>(false, false, false)
        ForceCommentPolicy.forcedArgs(args)
        assertEquals(listOf<Any?>(false, false, false), args)
    }

    // ---- describe ----

    @Test
    fun `describe spells out every state`() {
        // 关闭时一律「未启用」，与宿主当前值无关（第二个参数被刻意忽略）
        assertEquals("未启用", ForceCommentPolicy.describe(false, false))
        assertEquals("未启用", ForceCommentPolicy.describe(false, true))

        // 启用后的三种状态必须互不相同
        val enabledTexts = listOf(
            ForceCommentPolicy.describe(true, false),
            ForceCommentPolicy.describe(true, true),
            ForceCommentPolicy.describe(true, null),
        )
        assertTrue("启用态文案必须互不相同", enabledTexts.toSet().size == enabledTexts.size)
        enabledTexts.forEach { assertTrue("文案不能为空", it.isNotBlank()) }
        assertNotEquals(
            ForceCommentPolicy.describe(true, false),
            ForceCommentPolicy.describe(true, true),
        )
    }

    @Test
    fun `summary is wired to the live gate`() {
        val summary = ForceCommentFeature.summary()
        assertTrue(summary.isNotBlank())
        assertEquals(ForceCommentPolicy.describe(ForceCommentFeature.enabled(), null), summary)
        assertFalse("默认必须是关的", ForceCommentFeature.enabled())
    }

    // ---- 锚点与配置接线 ----

    @Test
    fun `anchor constants stay stable`() {
        assertEquals(56, ForceCommentPolicy.SITE)
        assertEquals("com.bilibili.bangumi.data.page.detail.entity.e", ForceCommentPolicy.HOST_CLASS)
        assertEquals("com.bilibili.bangumi.data.page.detail.entity.f", ForceCommentPolicy.PROPS_CLASS)
        assertEquals("<init>", ForceCommentPolicy.METHOD_INIT)
        assertEquals("allow_dm", ForceCommentPolicy.JSON_KEY_ALLOW_DM)
        assertEquals(0, ForceCommentPolicy.ARG_INDEX_ALLOW_DM)
        assertEquals(3, ForceCommentPolicy.ARG_COUNT)
        assertTrue(ForceCommentPolicy.SIG.contains("<init>"))
        assertTrue(ForceCommentPolicy.SIG.startsWith("roam.force_th_comment"))
    }

    @Test
    fun `the pref key is whitelisted and defaults to off`() {
        assertEquals("roam.force_th_comment", Prefs.K_ROAM_FORCE_TH_COMMENT)
        assertTrue(Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_FORCE_TH_COMMENT))
        assertTrue(Prefs.isAllowedKey(Prefs.K_ROAM_FORCE_TH_COMMENT))
        assertFalse(Prefs.bool(Prefs.K_ROAM_FORCE_TH_COMMENT))
    }
}
