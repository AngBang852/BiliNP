package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次31 · [SubtitleImportPolicy] 的纯函数与锚点守护。
 *
 * 只钉不依赖宿主的部分：上游 query 约定、导入轨道命名、SRT→bcc 转换、Prefs 登记。
 * 真正的注入（`DMMoss#dmView` → `addSubtitles`）在装钩层，本模块不做真机验证。
 */
class SubtitleImportPolicyTest {

    @Test
    fun anchorsArePinnedVerbatim() {
        assertEquals("zh_converter=import", SubtitleImportPolicy.IMPORT_FLAG)
        assertEquals("import_index", SubtitleImportPolicy.IMPORT_INDEX_PARAM)
        assertEquals("https://interface.bilibili.com/serverdate.js", SubtitleImportPolicy.IMPORT_HOST_URL)
        assertEquals("com.bapis.bilibili.community.service.dm.v1.SubtitleItem", SubtitleImportPolicy.SUB_ITEM_CLASS)
        assertEquals("com.bapis.bilibili.community.service.dm.v1.SubtitleType", SubtitleImportPolicy.SUB_TYPE_CLASS)
        assertEquals("CC", SubtitleImportPolicy.SUB_TYPE_CC)
        assertEquals(114514L, SubtitleImportPolicy.IMPORT_ID_BASE)
        assertEquals(16, SubtitleImportPolicy.MAX_IMPORTED)
    }

    @Test
    fun siteNumbersAreDistinct() {
        val sites = listOf(
            SubtitleImportPolicy.SITE_SERVE,
            SubtitleImportPolicy.SITE_INJECT,
            SubtitleImportPolicy.SITE_OBSERVE,
        )
        assertEquals(listOf(125, 126, 127), sites)
        assertEquals(sites.size, sites.toSet().size)
        val sigs = listOf(
            SubtitleImportPolicy.SIG_SERVE,
            SubtitleImportPolicy.SIG_INJECT,
            SubtitleImportPolicy.SIG_OBSERVE,
        )
        assertEquals(sigs.size, sigs.toSet().size)
        assertTrue(SubtitleImportPolicy.SIG_SERVE.startsWith("roam.subtitle_import("))
    }

    @Test
    fun importRequestDetectionIsQueryBased() {
        val url = SubtitleImportPolicy.importUrl(2)
        assertTrue(SubtitleImportPolicy.isImportRequest(url))
        assertEquals(2, SubtitleImportPolicy.importIndexOf(url))
        // 普通字幕地址不是导入请求
        assertFalse(SubtitleImportPolicy.isImportRequest("https://aisubtitle.hdslb.com/bfs/subtitle/a.json"))
        assertNull(SubtitleImportPolicy.importIndexOf("https://aisubtitle.hdslb.com/bfs/subtitle/a.json"))
        // 负数 / 非数字不认
        assertNull(SubtitleImportPolicy.importIndexOf("https://x/y?zh_converter=import&import_index=-1"))
        assertNull(SubtitleImportPolicy.importIndexOf("https://x/y?zh_converter=import&import_index=abc"))
        assertNull(SubtitleImportPolicy.importIndexOf(null))
    }

    @Test
    fun importUrlAndNamingMatchUpstreamShape() {
        assertEquals(
            "https://interface.bilibili.com/serverdate.js?zh_converter=import&import_index=0",
            SubtitleImportPolicy.importUrl(0),
        )
        assertEquals("漫游导入1", SubtitleImportPolicy.lanDocOf(0))
        assertEquals("漫游导入3", SubtitleImportPolicy.lanDocOf(2))
        assertEquals(114516L, SubtitleImportPolicy.itemIdOf(2))
        assertEquals("roam.subtitle.imported.5", SubtitleImportPolicy.itemKey(5))
        assertTrue(SubtitleImportPolicy.acceptsIndex(15))
        assertFalse(SubtitleImportPolicy.acceptsIndex(16))
        assertFalse(SubtitleImportPolicy.acceptsIndex(-1))
    }

    @Test
    fun supportedFileNamesCoverBccJsonSrt() {
        assertTrue(SubtitleImportPolicy.isSupportedFileName("a.bcc"))
        assertTrue(SubtitleImportPolicy.isSupportedFileName("B.JSON"))
        assertTrue(SubtitleImportPolicy.isSupportedFileName("x.srt"))
        assertFalse(SubtitleImportPolicy.isSupportedFileName("x.ass"))
        assertFalse(SubtitleImportPolicy.isSupportedFileName("x.txt"))
    }

    @Test
    fun bccDetectionRequiresBodyField() {
        assertTrue(SubtitleImportPolicy.looksLikeBcc("""{"body":[{"from":1,"to":2,"content":"hi"}]}"""))
        assertTrue(SubtitleImportPolicy.looksLikeBcc("  {\"font_size\":1.0,\"body\":[]}"))
        assertFalse(SubtitleImportPolicy.looksLikeBcc("1\n00:00:01,000 --> 00:00:02,000\nhi"))
        assertFalse(SubtitleImportPolicy.looksLikeBcc("{\"code\":0}"))
        assertFalse(SubtitleImportPolicy.looksLikeBcc(null))
    }

    @Test
    fun srtIsConvertedToBcc() {
        val srt = """
            1
            00:00:01,000 --> 00:00:03,500
            你好世界

            2
            00:00:04,000 --> 00:00:05,000
            第二行
            还带换行
        """.trimIndent()
        val bcc = SubtitleImportPolicy.srtToBcc(srt)
        assertNotNull(bcc)
        val body = bcc!!
        assertTrue(body.startsWith("{"))
        assertTrue(body.contains("\"body\":["))
        assertTrue(body.contains("\"from\":1,\"to\":3.5,\"location\":2,\"content\":\"你好世界\""))
        assertTrue(body.contains("第二行\\n还带换行"))
    }

    @Test
    fun srtWithDotsAndShortClockAlsoWorks() {
        val bcc = SubtitleImportPolicy.srtToBcc("1\n0:01.500 --> 0:02.250\n嗨")
        assertNotNull(bcc)
        assertTrue(bcc!!.contains("\"from\":1.5,\"to\":2.25"))
    }

    @Test
    fun brokenSrtReturnsNull() {
        assertNull(SubtitleImportPolicy.srtToBcc("没有时间轴的内容"))
        assertNull(SubtitleImportPolicy.srtToBcc("1\n00:00:01,000 --> 00:00:02,000\n"))
        assertNull(SubtitleImportPolicy.srtToBcc(null))
    }

    @Test
    fun subtitleBodyDetectionCoversHostCdn() {
        assertTrue(SubtitleImportPolicy.isSubtitleBody("https://aisubtitle.hdslb.com/bfs/subtitle/abc.json"))
        assertTrue(SubtitleImportPolicy.isSubtitleBody("https://x/y/x.bcc?auth=1"))
        assertFalse(SubtitleImportPolicy.isSubtitleBody("https://api.bilibili.com/x/v2/reply"))
        assertFalse(SubtitleImportPolicy.isSubtitleBody(null))
    }

    @Test
    fun describeAndVersionNote() {
        assertEquals("off", SubtitleImportPolicy.describe(false, false))
        assertEquals("import<=16 files", SubtitleImportPolicy.describe(true, false))
        assertEquals("save observed bodies", SubtitleImportPolicy.describe(false, true))
        val both = SubtitleImportPolicy.describe(true, true)
        assertTrue(both.contains("import"))
        assertTrue(both.contains("save"))
        val note = SubtitleImportPolicy.versionNote()
        assertTrue(note.contains("Subtitle.kt"))
        assertTrue(note.contains("DmView.kt"))
        assertTrue(note.contains("半装"))
    }

    @Test
    fun prefsRegisterBothKeysAndDynamicItemKeysAreAllowed() {
        assertTrue(Prefs.KEY_WHITELIST.contains(SubtitleImportPolicy.KEY_IMPORT))
        assertTrue(Prefs.KEY_WHITELIST.contains(SubtitleImportPolicy.KEY_EXPORT))
        assertTrue(Prefs.isAllowedKey(SubtitleImportPolicy.itemKey(3)))
        val defaults = defaults()
        assertEquals(false, defaults[SubtitleImportPolicy.KEY_IMPORT])
        assertEquals(false, defaults[SubtitleImportPolicy.KEY_EXPORT])
        // 旧键（批次13 之前的 roam.subtitle_save）不与本批冲突
        assertTrue(defaults.containsKey("roam.subtitle_save"))
    }

    private fun defaults(): Map<String, Any> {
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return field.get(Prefs) as Map<String, Any>
    }
}
