package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CopyGuardPolicy] 的 JVM 单测（批次7 E 区复制治理的判定层）。
 *
 * 覆盖三块：**来源分类** / **文本前置否决（链接类永不拦截）** / **三开关 → 处置真值表**。
 * 真值表是这一批的核心契约：任何一个格子反了，用户就会遇到
 * "复制没反应"（该放行却吞掉）或"弹框刷屏"（该放行却弹框）这类无法自解释的故障。
 */
class CopyGuardPolicyTest {

    private val self = "com.bilipnp.app.feature.roam.CopyGuardFeature"

    // ------------------------------------------------------------------ 来源分类

    @Test
    fun `self package frames no longer classified as SELF via stack`() {
        // F1 修正：栈中出现本模块包名是常态（拦截器 lambda 恒在栈里），不再作为自噬信号。
        // 自噬改用非栈信号（ClipData label = bilipnp-free-copy），见 CopyGuardFeature。
        // 模块帧不在放行表也不在治理表 → UNKNOWN（而非旧的 SELF）。
        assertEquals(CopyOrigin.UNKNOWN, CopyGuardPolicy.classify(listOf("android.content.ClipboardManager", self)))
        assertEquals(CopyOrigin.UNKNOWN, CopyGuardPolicy.classify(listOf(self)))
    }

    @Test
    fun `leading self frames dropped then long-press host classified correctly`() {
        // F1 修正用例①：前导本模块帧 + 其后长按宿主类的栈 → LONG_PRESS_TEXT（而非 SELF）。
        // CopyGuardFeature.frames() 会 dropWhile 本模块帧，classify 见到的是宿主类。
        val framesWithLeadingSelf = listOf(
            self,
            "com.bilipnp.app.feature.roam.CopyGuardFeature\$installClipboardHook\$1",
            "com.bilibili.ad.adview.following.widget.EllipsizingTextView",
            "android.widget.TextView",
        )
        // 模拟 frames() 去掉前导本模块帧后的结果
        val dropped = framesWithLeadingSelf.dropWhile { it.startsWith(CopyGuardPolicy.SELF_PACKAGE) }
        assertEquals(CopyOrigin.LONG_PRESS_TEXT, CopyGuardPolicy.classify(dropped))
    }

    @Test
    fun `self origin via non-stack signal always passes`() {
        // F1 修正用例②：自噬信号命中时（origin = SELF）→ decide 必须 PASS。
        // 真机自噬信号由 CopyGuardFeature.isSelfClip（label 判定）产生，此处验证 policy 层契约。
        assertTrue(
            "SELF origin must pass even with all options on",
            CopyGuardPolicy.decide(true, true, true, CopyOrigin.SELF, "正文").isPass,
        )
        assertFalse(
            "SELF origin must not swallow",
            CopyGuardPolicy.decide(true, true, true, CopyOrigin.SELF, "正文").swallow,
        )
    }

    @Test
    fun `allow list wins over long-press list`() {
        // ClipboardHelper 是谁都在用的通用工具类（分享面板也用）→ 即使栈里同时出现长按类也放行
        assertEquals(
            CopyOrigin.OTHER,
            CopyGuardPolicy.classify(
                listOf(
                    "com.bilibili.droid.ClipboardHelper",
                    "com.bilibili.ad.adview.following.widget.EllipsizingTextView",
                ),
            ),
        )
    }

    @Test
    fun `seven four zero clipboard write sites classify as expected`() {
        // 指令级实测的 7.4.0 写入点（正面样本）
        val longPress = listOf(
            "com.bilibili.ad.adview.following.widget.EllipsizingTextView",
            "com.bilibili.bplus.followingcard.widget.EllipsizingTextView",
            "com.bilibili.chatroom.ui.ChatMsgFragment",
            "com.bilibili.bangumi.ui.page.detail.im.ui.BangumiChatMsgFragment",
            "com.bilibili.column.web.b",
            "com.bilibili.app.pangu.region.e",
            "com.bilibili.music.podcast.legacy.fragment.ContributionsFragment",
            "com.bilibili.app.preferences.fragment.HelpFragment",
            "tv.danmaku.bili.ui.video.section.info.a",
            "com.bilibili.app.comm.supermenu.d",
        )
        for (f in longPress) {
            assertEquals("$f should be LONG_PRESS_TEXT", CopyOrigin.LONG_PRESS_TEXT, CopyGuardPolicy.classify(listOf(f)))
        }
        val allowed = listOf(
            "com.bilibili.playerbizcommon.widget.control.PlayerProgressTextWidget",
            "com.bilibili.lib.fasthybrid.api.b",
            "com.bilibili.netdiagnose.ui.a",
            "androidx.preference.Preference",
            "com.bilibili.droid.ClipboardHelper",
        )
        for (f in allowed) {
            assertEquals("$f should be OTHER", CopyOrigin.OTHER, CopyGuardPolicy.classify(listOf(f)))
        }
    }

    @Test
    fun `unknown and empty stacks pass`() {
        assertEquals(CopyOrigin.UNKNOWN, CopyGuardPolicy.classify(listOf("com.unknown.thing.A")))
        assertEquals(CopyOrigin.UNKNOWN, CopyGuardPolicy.classify(emptyList()))
        // UNKNOWN 必须放行（宁可少管不可误伤）
        assertTrue(
            CopyGuardPolicy.decide(true, true, true, CopyOrigin.UNKNOWN, "正文").isPass,
        )
    }

    // ------------------------------------------------------------------ 链接类

    @Test
    fun `link-like text is never touched`() {
        for (t in listOf("https://b23.tv/abc", "http://example.com", "bilibili://video/1", "www.bilibili.com")) {
            assertTrue("$t should be link-like", CopyGuardPolicy.isLinkLike(t))
            assertTrue(
                "link $t must pass",
                CopyGuardPolicy.decide(true, true, true, CopyOrigin.LONG_PRESS_TEXT, t).isPass,
            )
        }
    }

    @Test
    fun `text containing a link is still text`() {
        // 多行 / 含空白 → 不按链接处理（评论里带网址仍是正文）
        assertFalse(CopyGuardPolicy.isLinkLike("看这个 https://b23.tv/abc"))
        assertFalse(CopyGuardPolicy.isLinkLike("https://b23.tv/abc\n还有一句"))
        assertFalse(CopyGuardPolicy.isLinkLike("普通正文"))
        assertFalse(CopyGuardPolicy.isLinkLike(null))
        assertFalse(CopyGuardPolicy.isLinkLike("   "))
    }

    @Test
    fun `normalize trims blanks and truncates`() {
        assertNull(CopyGuardPolicy.normalize(null))
        assertNull(CopyGuardPolicy.normalize("   "))
        assertNull(CopyGuardPolicy.normalize("\n\t"))
        assertEquals("正文", CopyGuardPolicy.normalize("  正文  "))
        val long = "x".repeat(CopyGuardPolicy.MAX_DIALOG_TEXT + 500)
        assertEquals(CopyGuardPolicy.MAX_DIALOG_TEXT, CopyGuardPolicy.normalize(long)!!.length)
    }

    // ------------------------------------------------------------------ 处置真值表

    @Test
    fun `all three off means pass`() {
        assertTrue(CopyGuardPolicy.decide(false, false, false, CopyOrigin.LONG_PRESS_TEXT, "正文").isPass)
        // 只开子开关（enhance）而父开关关 → 不生效（对齐上游 dependency="comment_copy"）
        assertTrue(CopyGuardPolicy.decide(false, true, false, CopyOrigin.LONG_PRESS_TEXT, "正文").isPass)
    }

    @Test
    fun `copy only swallows silently`() {
        val d = CopyGuardPolicy.decide(true, false, false, CopyOrigin.LONG_PRESS_TEXT, "正文")
        assertTrue("应吞掉写入", d.swallow)
        assertFalse("不应弹框（上游 comment_copy 是静默拦截）", d.showDialog)
    }

    @Test
    fun `copy plus enhance swallows and shows dialog`() {
        val d = CopyGuardPolicy.decide(true, true, false, CopyOrigin.LONG_PRESS_TEXT, "正文")
        assertTrue(d.swallow)
        assertTrue(d.showDialog)
    }

    @Test
    fun `comment copy alone keeps the copy and shows dialog`() {
        val d = CopyGuardPolicy.decide(false, false, true, CopyOrigin.LONG_PRESS_TEXT, "正文")
        assertFalse("复制应照常发生", d.swallow)
        assertTrue(d.showDialog)
    }

    @Test
    fun `comment copy with copy-only promotes to dialog`() {
        // 两者都要时弹框优先：否则用户永久失去复制能力（最坏组合）
        val d = CopyGuardPolicy.decide(true, false, true, CopyOrigin.LONG_PRESS_TEXT, "正文")
        assertTrue(d.swallow)
        assertTrue(d.showDialog)
    }

    @Test
    fun `empty text and non-long-press origins always pass`() {
        assertTrue(CopyGuardPolicy.decide(true, true, true, CopyOrigin.LONG_PRESS_TEXT, null).isPass)
        assertTrue(CopyGuardPolicy.decide(true, true, true, CopyOrigin.LONG_PRESS_TEXT, "   ").isPass)
        for (o in listOf(CopyOrigin.OTHER, CopyOrigin.SELF, CopyOrigin.UNKNOWN)) {
            assertTrue(
                "origin $o must pass",
                CopyGuardPolicy.decide(true, true, true, o, "正文").isPass,
            )
        }
    }

    @Test
    fun `describe records verdict but not content`() {
        val s = CopyGuardPolicy.describe(CopyOrigin.LONG_PRESS_TEXT, CopyDecision(true, true))
        assertEquals("origin=LONG_PRESS_TEXT swallow=true dialog=true", s)
        assertFalse(s.contains("正文"))
        assertEquals("自由复制内容", CopyGuardPolicy.DIALOG_TITLE)
    }
}
