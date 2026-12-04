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
            "SELF origin must pass even with switch on",
            CopyGuardPolicy.decide(true, CopyOrigin.SELF, "正文").isPass,
        )
        assertFalse(
            "SELF origin must not swallow",
            CopyGuardPolicy.decide(true, CopyOrigin.SELF, "正文").swallow,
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
            CopyGuardPolicy.decide(true, CopyOrigin.UNKNOWN, "正文").isPass,
        )
    }

    // ------------------------------------------------------------------ 链接类

    @Test
    fun `link-like text is never touched`() {
        for (t in listOf("https://b23.tv/abc", "http://example.com", "bilibili://video/1", "www.bilibili.com")) {
            assertTrue("$t should be link-like", CopyGuardPolicy.isLinkLike(t))
            assertTrue(
                "link $t must pass",
                CopyGuardPolicy.decide(true, CopyOrigin.LONG_PRESS_TEXT, t).isPass,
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

    // ------------------------------------------------------------------ 处置（单开关）

    @Test
    fun `switch off means pass`() {
        assertTrue(CopyGuardPolicy.decide(false, CopyOrigin.LONG_PRESS_TEXT, "正文").isPass)
    }

    @Test
    fun `switch on swallows and shows free-copy dialog`() {
        val d = CopyGuardPolicy.decide(true, CopyOrigin.LONG_PRESS_TEXT, "正文")
        assertTrue("应吞掉原写入", d.swallow)
        assertTrue("应弹自由复制框", d.showDialog)
    }

    @Test
    fun `empty text and non-long-press origins always pass`() {
        assertTrue(CopyGuardPolicy.decide(true, CopyOrigin.LONG_PRESS_TEXT, null).isPass)
        assertTrue(CopyGuardPolicy.decide(true, CopyOrigin.LONG_PRESS_TEXT, "   ").isPass)
        for (o in listOf(CopyOrigin.OTHER, CopyOrigin.SELF, CopyOrigin.UNKNOWN)) {
            assertTrue(
                "origin $o must pass",
                CopyGuardPolicy.decide(true, o, "正文").isPass,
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

    // ------------------------------------------------------- 长按意图时间窗（2026-12-04）

    @Test
    fun `nine two one compose frames classify as long press`() {
        // 9.21 DEX 实证：评论区迁到 kntr.common.comment 的 Compose 卡片；
        // 剪贴板写入最终经 android.content.ClipboardManager#setPrimaryClip。
        val frames = listOf(
            "android.content.ClipboardManager",
            "androidx.compose.ui.platform.AndroidClipboardManager",
            "kntr.common.comment.card.ui.i",
        )
        assertEquals(CopyOrigin.LONG_PRESS_TEXT, CopyGuardPolicy.classify(frames))
    }

    @Test
    fun `long press window decides unknown origin only inside window`() {
        // UNKNOWN + 刚长按过 → 认作长按派生（这是修「评论里点复制还是直接复制」的关键）
        val inside = CopyGuardPolicy.decideWithLongPress(
            enabled = true,
            origin = CopyOrigin.UNKNOWN,
            text = "评论正文",
            longPressAgeMs = 1_200L,
        )
        assertTrue("窗口内必须吞掉", inside.swallow)
        assertTrue("窗口内必须弹框", inside.showDialog)

        // UNKNOWN + 长按已过期 → 放行（不能把「长按看菜单、十秒后单独复制别处」也算进来）
        val outside = CopyGuardPolicy.decideWithLongPress(
            enabled = true,
            origin = CopyOrigin.UNKNOWN,
            text = "评论正文",
            longPressAgeMs = CopyGuardPolicy.LONG_PRESS_WINDOW_MS + 1,
        )
        assertTrue("窗口外必须放行", outside.isPass)

        // 没有长按记录（-1）→ 放行
        assertTrue(
            CopyGuardPolicy.decideWithLongPress(true, CopyOrigin.UNKNOWN, "评论正文", -1L).isPass,
        )
    }

    @Test
    fun `long press window never touches allow list or self`() {
        // 放行表优先：即使刚长按过，播放器进度 / 设置页摘要 也不能被吞
        for (origin in listOf(CopyOrigin.OTHER, CopyOrigin.SELF)) {
            assertTrue(
                "origin $origin 必须放行（即使窗口内）",
                CopyGuardPolicy.decideWithLongPress(true, origin, "正文", 100L).isPass,
            )
        }
    }

    @Test
    fun `long press window still respects link and switch and empty text`() {
        // 链接类永不拦截（复制分享链接是刚需）
        assertTrue(
            CopyGuardPolicy.decideWithLongPress(true, CopyOrigin.UNKNOWN, "https://b23.tv/abc", 100L).isPass,
        )
        // 开关关 → 零动作
        assertTrue(
            CopyGuardPolicy.decideWithLongPress(false, CopyOrigin.UNKNOWN, "正文", 100L).isPass,
        )
        // 空文本
        assertTrue(
            CopyGuardPolicy.decideWithLongPress(true, CopyOrigin.UNKNOWN, "   ", 100L).isPass,
        )
    }

    @Test
    fun `long press window agrees with plain decide on known origin`() {
        // 已知长按来源：两条判定必须一致，避免「同一次复制两套结论」
        for (age in listOf(-1L, 0L, 500L, CopyGuardPolicy.LONG_PRESS_WINDOW_MS + 5)) {
            assertEquals(
                "age=$age 时 decide 与 decideWithLongPress 必须一致",
                CopyGuardPolicy.decide(true, CopyOrigin.LONG_PRESS_TEXT, "正文"),
                CopyGuardPolicy.decideWithLongPress(true, CopyOrigin.LONG_PRESS_TEXT, "正文", age),
            )
        }
    }
}
