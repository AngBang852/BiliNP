package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「自定义字幕样式」动作层的纯逻辑单测：颜色/字体路径输入的判定与规整。
 *
 * 对话框本身（`AlertDialog`）在 JVM 里跑不起来，也不值得为它造 Robolectric ——
 * 真正会写错的是**校验口径**，所以判定逻辑被抽成了纯函数（[SubtitleStyleAction.colorVerdict] /
 * [SubtitleStyleAction.fontVerdict] / [SubtitleStyleAction.normalizeColor]），在这里钉住。
 */
class SubtitleStyleActionTest {

    // ---- 颜色输入 ---------------------------------------------------------------

    @Test
    fun `blank color means clear`() {
        assertEquals(SubtitleStyleAction.Verdict.OFF, SubtitleStyleAction.colorVerdict(null))
        assertEquals(SubtitleStyleAction.Verdict.OFF, SubtitleStyleAction.colorVerdict(""))
        assertEquals(SubtitleStyleAction.Verdict.OFF, SubtitleStyleAction.colorVerdict("   "))
    }

    @Test
    fun `six and eight digit colors are accepted`() {
        assertEquals(SubtitleStyleAction.Verdict.OK, SubtitleStyleAction.colorVerdict("#FFD700"))
        assertEquals(SubtitleStyleAction.Verdict.OK, SubtitleStyleAction.colorVerdict("#80FFD700"))
        assertEquals(SubtitleStyleAction.Verdict.OK, SubtitleStyleAction.colorVerdict("FFD700"))
        assertEquals(SubtitleStyleAction.Verdict.OK, SubtitleStyleAction.colorVerdict("0xFFFFD700"))
        assertEquals(SubtitleStyleAction.Verdict.OK, SubtitleStyleAction.colorVerdict("#ffd700"))
    }

    @Test
    fun `junk colors are rejected`() {
        assertEquals(SubtitleStyleAction.Verdict.BAD, SubtitleStyleAction.colorVerdict("red"))
        assertEquals(SubtitleStyleAction.Verdict.BAD, SubtitleStyleAction.colorVerdict("#FFF"))
        assertEquals(SubtitleStyleAction.Verdict.BAD, SubtitleStyleAction.colorVerdict("#FFFFFFFFFF"))
        assertEquals(SubtitleStyleAction.Verdict.BAD, SubtitleStyleAction.colorVerdict("#GGGGGG"))
    }

    @Test
    fun `normalized color is opaque uppercase ARGB`() {
        assertEquals("#FFFFD700", SubtitleStyleAction.normalizeColor("#FFD700"))
        assertEquals("#80FFD700", SubtitleStyleAction.normalizeColor("#80ffd700"))
        assertEquals("", SubtitleStyleAction.normalizeColor("junk"))
        assertEquals("", SubtitleStyleAction.normalizeColor(null))
    }

    // ---- 字体路径 ---------------------------------------------------------------

    @Test
    fun `blank font path means clear`() {
        assertEquals(SubtitleStyleAction.Verdict.OFF, SubtitleStyleAction.fontVerdict(null))
        assertEquals(SubtitleStyleAction.Verdict.OFF, SubtitleStyleAction.fontVerdict("  "))
    }

    @Test
    fun `a real file outside user storage is rejected even though it exists`() {
        // 桌面 JVM 上造不出 /sdcard，「存在即接受」这条正向路径在这里没法测
        // （正向的收敛判定由 SubtitleStylePolicyTest 的 fontPathAllowed 钉住）。
        // 这里钉的是**反向**：文件真实存在也不行，只要不在用户空间 ——
        // 这条就是「配置键不许变成任意文件读取原语」的兜底。
        val tmp = File.createTempFile("bilipnp-font", ".ttf")
        try {
            assertTrue("临时文件必须存在", tmp.isFile)
            assertFalse(
                "临时文件不在用户空间，必须拒绝：${tmp.absolutePath}",
                SubtitleStylePolicy.fontPathAllowed(tmp.absolutePath),
            )
            assertEquals(
                SubtitleStyleAction.Verdict.BAD,
                SubtitleStyleAction.fontVerdict(tmp.absolutePath),
            )
            assertEquals(
                SubtitleStyleAction.Verdict.BAD,
                SubtitleStyleAction.fontVerdict("/data/data/tv.danmaku.bili/files/a.ttf"),
            )
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `missing font file is rejected`() {
        assertEquals(
            SubtitleStyleAction.Verdict.BAD,
            SubtitleStyleAction.fontVerdict("/definitely/not/here/bilipnp.ttf"),
        )
        assertEquals("目录不是字体文件", SubtitleStyleAction.Verdict.BAD, SubtitleStyleAction.fontVerdict("/tmp"))
    }

    @Test
    fun `overlong font path is rejected`() {
        val long = "/sdcard/" + "a".repeat(SubtitleStylePolicy.MAX_FONT_PATH_LEN) + ".ttf"
        assertEquals(SubtitleStyleAction.Verdict.BAD, SubtitleStyleAction.fontVerdict(long))
    }

    // ---- 落盘出口的人话（坏输入不该碰 Prefs）------------------------------------

    @Test
    fun `bad input reports without touching prefs`() {
        assertEquals(
            SubtitleStyleAction.MSG_BAD_COLOR,
            SubtitleStyleAction.submitColor(Prefs.K_ROAM_SUBTITLE_STYLE_FILL_COLOR, "not-a-color"),
        )
        assertEquals(
            SubtitleStyleAction.MSG_BAD_FONT,
            SubtitleStyleAction.submitFont("/definitely/not/here/bilipnp.ttf"),
        )
    }

    @Test
    fun `messages are distinct and non empty`() {
        val msgs = listOf(
            SubtitleStyleAction.MSG_NO_ACTIVITY,
            SubtitleStyleAction.MSG_SAVE_FAILED,
            SubtitleStyleAction.MSG_BAD_COLOR,
            SubtitleStyleAction.MSG_BAD_FONT,
            SubtitleStyleAction.MSG_SAVED_COLOR,
            SubtitleStyleAction.MSG_SAVED_FONT,
            SubtitleStyleAction.MSG_CLEARED,
        )
        for (m in msgs) assertTrue("文案不能为空", m.isNotEmpty())
        assertEquals("文案不许重复（否则用户分不清发生了什么）", msgs.size, msgs.toSet().size)
        assertNotEquals(SubtitleStyleAction.TITLE_FILL, SubtitleStyleAction.TITLE_STROKE)
        assertNotEquals(SubtitleStyleAction.TITLE_FILL, SubtitleStyleAction.TITLE_FONT)
    }

    // ---- 菜单行用的 key 必须在白名单里（写不进去的菜单行 = 死行）-----------------

    @Test
    fun `style keys written by the action layer are whitelisted`() {
        assertEquals("roam.subtitle_style_typeface", Prefs.K_ROAM_SUBTITLE_STYLE_TYPEFACE)
        assertFalse(
            "键名不许带 path/dir：Prefs.isAllowedKey 会把这类键整条拒掉，菜单行会变成死行",
            Prefs.K_ROAM_SUBTITLE_STYLE_TYPEFACE.contains("path") ||
                Prefs.K_ROAM_SUBTITLE_STYLE_TYPEFACE.contains("dir"),
        )
        assertEquals("roam.subtitle_style_fill_color", Prefs.K_ROAM_SUBTITLE_STYLE_FILL_COLOR)
        assertEquals("roam.subtitle_style_stroke_color", Prefs.K_ROAM_SUBTITLE_STYLE_STROKE_COLOR)
        for (k in listOf(
            Prefs.K_ROAM_SUBTITLE_STYLE_TYPEFACE,
            Prefs.K_ROAM_SUBTITLE_STYLE_FILL_COLOR,
            Prefs.K_ROAM_SUBTITLE_STYLE_STROKE_COLOR,
            Prefs.K_ROAM_SUBTITLE_STYLE_ENABLED,
            Prefs.K_ROAM_SUBTITLE_STYLE_FONT_SIZE,
            Prefs.K_ROAM_SUBTITLE_STYLE_FONT_SIZE_LAND,
            Prefs.K_ROAM_SUBTITLE_STYLE_STROKE_WIDTH,
            Prefs.K_ROAM_SUBTITLE_STYLE_BOLD,
            Prefs.K_ROAM_SUBTITLE_STYLE_REMOVE_BG,
            Prefs.K_ROAM_SUBTITLE_STYLE_OFFSET_DP,
        )) {
            assertTrue("键 $k 不在白名单里，菜单行写了也不生效", Prefs.isAllowedKey(k))
        }
        assertTrue("颜色是字符串，必须过值域", Prefs.withinDomain("#FFFFD700"))
        assertTrue("偏移是整数，必须过值域", Prefs.withinDomain(24))
    }
}
