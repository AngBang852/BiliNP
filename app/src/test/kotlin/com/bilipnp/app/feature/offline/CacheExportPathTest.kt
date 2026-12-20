package com.bilipnp.app.feature.offline

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 缓存导出纯逻辑单测：raw 导出目录不能再把文件名套进目录、稳定 id 与多 P 显示名、配置键默认值。
 */
class CacheExportPathTest {

    @Test
    fun `raw rel dir keeps parent only`() {
        val base = "BiliNP/标题"
        assertEquals("BiliNP/标题/80", CacheExport.rawRelDir(base, "80/video.m4s"))
        assertEquals("BiliNP/标题", CacheExport.rawRelDir(base, "entry.json"))
        assertEquals("BiliNP/标题/subtitles", CacheExport.rawRelDir(base, "subtitles\\a.subtitle"))
        assertEquals("BiliNP/标题/80", CacheExport.rawRelDir(base, "80/audio.m4s"))
    }

    @Test
    fun `item id is relative cache dir`() {
        val item = CacheExport.Item(
            dir = File("/storage/emulated/0/Android/data/tv.danmaku.bili/download/123/c_456"),
            title = "标题",
            avid = "123",
            cid = "456",
            qualityDir = null,
            sizeBytes = 0L,
        )
        assertEquals("123/c_456", item.id)
    }

    @Test
    fun `display name appends part only when different`() {
        fun item(part: String) = CacheExport.Item(
            dir = File("/download/123/c_456"),
            title = "标题",
            avid = "123",
            cid = "456",
            qualityDir = null,
            sizeBytes = 0L,
            part = part,
        )
        assertEquals("标题", item("").displayName)
        assertEquals("标题", item("标题").displayName)
        assertEquals("标题 - P2 分P", item("P2 分P").displayName)
    }

    @Test
    fun `new config keys are whitelisted with safe defaults`() {
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(null) as Map<String, Any>
        for (key in listOf(
            Prefs.K_OFFLINE_EXPORT_MODE,
            Prefs.K_OFFLINE_EXPORT_PICKED,
            Prefs.K_ROAM_OFFLINE_MAX_CONCURRENT,
            Prefs.K_ROAM_DYN_HIDE_FREQUENT_REDDOT,
        )) {
            assertTrue("not whitelisted: $key", Prefs.KEY_WHITELIST.contains(key))
            assertTrue("no default: $key", defaults.containsKey(key))
        }
        assertEquals("raw", defaults[Prefs.K_OFFLINE_EXPORT_MODE])
        assertEquals("", defaults[Prefs.K_OFFLINE_EXPORT_PICKED])
        assertEquals("0", defaults[Prefs.K_ROAM_OFFLINE_MAX_CONCURRENT])
        assertEquals(false, defaults[Prefs.K_ROAM_DYN_HIDE_FREQUENT_REDDOT])
        assertFalse(defaults[Prefs.K_ROAM_DYN_HIDE_FREQUENT_REDDOT] as Boolean)
    }
}
