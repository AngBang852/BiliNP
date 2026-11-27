package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [VideoExportPolicy] + [VideoExportCatalog] 的 JVM 单测（批次7 E 区「导出视频」的判定与解析层）。
 *
 * 四块：
 * 1. **请求码归属**（[VideoExportPolicy.ownsRequest]）—— 钩的是框架
 *    `Activity#onActivityResult`，判错就会在别人的回调里干活；
 * 2. **路径/文件名净化与 MIME 映射** —— SAF 建文件必须给 MIME，名字非法会让 `createDocument` 抛异常；
 * 3. **两条路由真值表**（开始 / 结果）；
 * 4. **`entry.json` 解析**（[VideoExportCatalog]）—— 宿主自己的下载元数据格式。
 */
class VideoExportPolicyTest {

    // ------------------------------------------------------------------ 请求码

    @Test
    fun `owns request only for our pick code`() {
        assertTrue(VideoExportPolicy.ownsRequest(VideoExportPolicy.PICK_REQUEST))
        assertFalse(VideoExportPolicy.ownsRequest(0))
        assertFalse(VideoExportPolicy.ownsRequest(-1))
    }

    @Test
    fun `pick code deviates from the upstream short code`() {
        // 偏离 2：上游用 4，短码会与宿主自己的请求码撞车
        assertFalse(VideoExportPolicy.ownsRequest(4))
        assertTrue(VideoExportPolicy.PICK_REQUEST != 4)
        assertTrue(VideoExportPolicy.PICK_REQUEST in 0..0xFFFF)
    }

    // ------------------------------------------------------------------ 目录名

    @Test
    fun `parent folder name takes the segment above the page dir`() {
        assertEquals("123456", VideoExportPolicy.parentFolderName("/storage/emulated/0/Android/data/x/download/123456/1"))
        assertEquals("123456", VideoExportPolicy.parentFolderName("download\\123456\\1\\"))
        assertEquals("一级", VideoExportPolicy.parentFolderName("root/一级/二级"))
    }

    @Test
    fun `parent folder name null when too shallow or blank`() {
        assertNull(VideoExportPolicy.parentFolderName("onlyone"))
        assertNull(VideoExportPolicy.parentFolderName(null))
        assertNull(VideoExportPolicy.parentFolderName("   "))
    }

    @Test
    fun `folder name sanitized for saf`() {
        assertEquals("a_b_c", VideoExportPolicy.sanitizeFolderName("a/b:c"))
        assertEquals("name", VideoExportPolicy.sanitizeFolderName("  ..name..  "))
        assertEquals(VideoExportPolicy.FALLBACK_FOLDER, VideoExportPolicy.sanitizeFolderName("///"))
        assertEquals(VideoExportPolicy.FALLBACK_FOLDER, VideoExportPolicy.sanitizeFolderName(null))
    }

    @Test
    fun `folder name truncated to the cap`() {
        val long = "x".repeat(VideoExportPolicy.MAX_FOLDER_NAME + 20)
        val out = VideoExportPolicy.sanitizeFolderName(long)
        assertEquals(VideoExportPolicy.MAX_FOLDER_NAME, out.length)
    }

    @Test
    fun `mime mapping covers the download formats`() {
        assertEquals("video/mp4", VideoExportPolicy.mimeOf("video.mp4"))
        assertEquals("video/mp4", VideoExportPolicy.mimeOf("seg.m4s"))
        assertEquals("video/x-flv", VideoExportPolicy.mimeOf("a.FLV"))
        assertEquals("video/x-matroska", VideoExportPolicy.mimeOf("a.mkv"))
        assertEquals("video/mp2t", VideoExportPolicy.mimeOf("a.ts"))
        assertEquals("image/jpeg", VideoExportPolicy.mimeOf("cover.jpg"))
        assertEquals("application/json", VideoExportPolicy.mimeOf("entry.json"))
        assertEquals("application/octet-stream", VideoExportPolicy.mimeOf("danmaku.bin"))
        assertEquals("application/octet-stream", VideoExportPolicy.mimeOf("noext"))
        assertEquals("application/octet-stream", VideoExportPolicy.mimeOf(null))
    }

    @Test
    fun `copyable rejects pseudo entries and separators`() {
        assertTrue(VideoExportPolicy.isCopyable("video.m4s"))
        assertFalse(VideoExportPolicy.isCopyable("."))
        assertFalse(VideoExportPolicy.isCopyable(".."))
        assertFalse(VideoExportPolicy.isCopyable(""))
        assertFalse(VideoExportPolicy.isCopyable("  "))
        assertFalse(VideoExportPolicy.isCopyable("a/b"))
        assertFalse(VideoExportPolicy.isCopyable("a\\b"))
    }

    // ------------------------------------------------------------------ 路由真值表

    @Test
    fun `start route truth table`() {
        assertEquals(ExportStart.NO_SOURCE, VideoExportPolicy.startRoute(false, 0))
        assertEquals(ExportStart.NO_SOURCE, VideoExportPolicy.startRoute(false, 7))
        assertEquals(ExportStart.NO_ITEM, VideoExportPolicy.startRoute(true, 0))
        assertEquals(ExportStart.PICK_TREE, VideoExportPolicy.startRoute(true, 1))
    }

    @Test
    fun `result route truth table`() {
        // 勾选为空 = 取消（双保险；正常流程里空勾选根本不会启动选择器）
        assertEquals(ExportResult.CANCEL, VideoExportPolicy.resultRoute(true, true, 0))
        assertEquals(ExportResult.CANCEL, VideoExportPolicy.resultRoute(false, true, 2))
        assertEquals(ExportResult.CANCEL, VideoExportPolicy.resultRoute(true, false, 2))
        assertEquals(ExportResult.COPY, VideoExportPolicy.resultRoute(true, true, 2))
    }

    @Test
    fun `describe records route and count but never the path`() {
        val line = VideoExportPolicy.describe(ExportResult.COPY, 3)
        assertTrue(line.contains("COPY"))
        assertTrue(line.contains("3"))
        assertFalse(line.contains("/"))
    }

    @Test
    fun `summary explains the action and needs downloads`() {
        val s = VideoExportPolicy.summary()
        assertTrue(s.contains("下载"))
        assertTrue(s.contains("导出"))
    }

    // ------------------------------------------------------------------ entry.json 解析

    @Test
    fun `entry parsed from page data`() {
        val e = VideoExportCatalog.parseEntry(
            """{"title":"标题A","page_data":{"part":"P1 开场"},"ep":{}}""",
            "123456",
        )
        assertNotNull(e)
        assertEquals("标题A", e!!.title)
        assertEquals("P1 开场", e.part)
        assertEquals("123456", e.folderName)
    }

    @Test
    fun `entry falls back to ep index title then index`() {
        val byTitle = VideoExportCatalog.parseEntry(
            """{"title":"番剧","ep":{"index_title":"第 3 话"}}""",
            "99",
        )
        assertEquals("第 3 话", byTitle!!.part)

        val byIndex = VideoExportCatalog.parseEntry("""{"title":"番剧","ep":{"index":"3"}}""", "99")
        assertEquals("3", byIndex!!.part)
    }

    @Test
    fun `entry title falls back to part then folder name`() {
        val onlyPart = VideoExportCatalog.parseEntry("""{"page_data":{"part":"只有分P"}}""", "888")
        assertEquals("只有分P", onlyPart!!.title)
        // 分P与标题相同时不再重复显示
        assertNull(onlyPart.part)

        val nothing = VideoExportCatalog.parseEntry("""{"aid":1}""", "888")
        assertEquals("888", nothing!!.title)
        assertNull(nothing.part)
    }

    @Test
    fun `entry rejects blank and broken json`() {
        assertNull(VideoExportCatalog.parseEntry(null, "1"))
        assertNull(VideoExportCatalog.parseEntry("", "1"))
        assertNull(VideoExportCatalog.parseEntry("   ", "1"))
        assertNull(VideoExportCatalog.parseEntry("not json", "1"))
        assertNull(VideoExportCatalog.parseEntry("[1,2,3]", "1"))
    }

    @Test
    fun `entry folder name is sanitized`() {
        val e = VideoExportCatalog.parseEntry("""{"title":"t"}""", "a/b:c")
        assertEquals("a_b_c", e!!.folderName)
    }

    @Test
    fun `label numbers items and appends part`() {
        val e = ExportEntry("f", "标题", "P2")
        assertEquals("1. 标题 · P2", VideoExportCatalog.label(1, e))
        assertEquals("2. 标题", VideoExportCatalog.label(2, ExportEntry("f", "标题", null)))
    }

    @Test
    fun `label truncated to the cap`() {
        val e = ExportEntry("f", "标".repeat(VideoExportPolicy.MAX_LABEL + 30), "P")
        val label = VideoExportCatalog.label(7, e)
        assertEquals(VideoExportPolicy.MAX_LABEL, label.length)
        assertTrue(label.endsWith("…"))
    }

    @Test
    fun `catalog describe logs no title text`() {
        val line = VideoExportCatalog.describe(ExportEntry("folder", "很长的标题正文", "P1"))
        assertTrue(line.contains("folder=folder"))
        assertTrue(line.contains("hasPart=true"))
        assertTrue(line.contains("titleLen="))
        assertFalse(line.contains("很长的标题正文"))
    }

    // --------------------------------------------------------------- 对抗审查修复（F5/F7/F18）

    @Test
    fun `pending selection has a five minute shelf life`() {
        // F5：pendingDirs 是进程级静态状态；没有保鲜期就会在「进程被杀 / 用户长时间不回来」之后
        // 用一份旧勾选去拷贝。锁住常量本身，避免以后被顺手改小/去掉。
        assertEquals(5 * 60_000L, VideoExportPolicy.PENDING_TTL_MS)
    }

    @Test
    fun `export summary never claims success when nothing was written`() {
        // F7：只要流程走到底就报「导出成功」，copied == 0 时是谎话。
        val none = VideoExportPolicy.exportSummary(copied = 0, failed = 3)
        assertFalse(none.startsWith(VideoExportPolicy.MSG_SUCCESS))
        assertTrue(none.startsWith(VideoExportPolicy.MSG_FAILED))

        val some = VideoExportPolicy.exportSummary(copied = 2, failed = 0)
        assertTrue(some.startsWith(VideoExportPolicy.MSG_SUCCESS))
        assertTrue(some.contains("2"))

        val partial = VideoExportPolicy.exportSummary(copied = 2, failed = 1)
        assertTrue(partial.startsWith(VideoExportPolicy.MSG_SUCCESS))
        assertTrue(partial.contains("2"))
        assertTrue(partial.contains("1"))
    }

    @Test
    fun `source root candidates stay deduplicated`() {
        // F18：此前有两个同值常量（../download 写了两遍）。现在只有一个相对路径常量，
        // 它必须真的是「上一级目录」，否则四条候选会指向错地方。
        assertEquals("../download", VideoExportPolicy.SOURCE_RELATIVE_UP)
        assertEquals("download", VideoExportPolicy.SOURCE_DIR)
    }
}
