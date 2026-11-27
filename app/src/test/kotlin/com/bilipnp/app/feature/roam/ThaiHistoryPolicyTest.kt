package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThaiHistoryPolicyTest {

    @Test
    fun anchorsAreVerbatim() {
        assertEquals(117, ThaiHistoryPolicy.SITE)
        assertEquals("roam.thai_history", ThaiHistoryPolicy.KEY)
        assertEquals("/x/v2/history/report", ThaiHistoryPolicy.PATH_REPORT)
        assertEquals("roam.th.history.", ThaiHistoryPolicy.KEY_PREFIX)
        assertEquals(64, ThaiHistoryPolicy.MAX_ITEMS)
        assertTrue(ThaiHistoryPolicy.SIG.contains("thai_history"))
    }

    @Test
    fun versionNoteAdmitsHalfImplementation() {
        val note = ThaiHistoryPolicy.versionNote()
        assertTrue(note, note.contains("saveVideoHistory"))
        assertTrue(note, note.contains("PlayViewUnite"))
        assertTrue(note, note.contains("viewunite"))
        assertTrue(note, note.contains("只记录不回填"))
        assertTrue(note, note.contains("roam.th.history."))
    }

    @Test
    fun reportPathIsMatchedBySubstring() {
        assertTrue(ThaiHistoryPolicy.isReport("/x/v2/history/report"))
        assertTrue(ThaiHistoryPolicy.isReport("/x/v2/history/report?aid=1"))
        // 反例必须真的不含子串
        assertFalse(ThaiHistoryPolicy.isReport("/x/v2/history/list"))
        assertFalse(ThaiHistoryPolicy.isReport(null))
    }

    @Test
    fun okRequiresCodeZero() {
        assertTrue(ThaiHistoryPolicy.isOk("""{"code":0,"data":{}}"""))
        assertTrue(ThaiHistoryPolicy.isOk("""{"code": 0}"""))
        assertFalse(ThaiHistoryPolicy.isOk("""{"code":-101}"""))
        assertFalse(ThaiHistoryPolicy.isOk("{}"))
        assertFalse(ThaiHistoryPolicy.isOk(""))
        assertFalse(ThaiHistoryPolicy.isOk(null))
    }

    @Test
    fun formFieldsAreUrlDecoded() {
        val body = "sid=12345&epid=67890&progress=987" + "&message=%E4%BD%A0%E5%A5%BD"
        assertEquals("12345", ThaiHistoryPolicy.formField(body, "sid"))
        assertEquals("987", ThaiHistoryPolicy.formField(body, "progress"))
        assertEquals("你好", ThaiHistoryPolicy.formField(body, "message"))
        assertNull(ThaiHistoryPolicy.formField(body, "aid"))
        assertNull(ThaiHistoryPolicy.formField("", "sid"))
        assertEquals(12345L, ThaiHistoryPolicy.longField(body, "sid"))
        assertNull(ThaiHistoryPolicy.longField(body, "aid"))
    }

    @Test
    fun onlyPositiveProgressIsSaved() {
        assertTrue(ThaiHistoryPolicy.shouldSave(1))
        assertFalse(ThaiHistoryPolicy.shouldSave(0))
        assertFalse(ThaiHistoryPolicy.shouldSave(-5))
    }

    @Test
    fun mergeRecordKeepsOrderAndLastWrite() {
        assertEquals("1|100,2|200", ThaiHistoryPolicy.mergeRecord(null, 1, 100).let {
            ThaiHistoryPolicy.mergeRecord(it, 2, 200)
        })
        // 同一集覆盖旧进度
        assertEquals("2|200,3|333", ThaiHistoryPolicy.mergeRecord("2|200,3|111", 3, 333))
        // 倒序输入也按 epId 升序输出
        assertEquals("1|10,9|90", ThaiHistoryPolicy.mergeRecord("9|90", 1, 10))
        // 脏数据被忽略
        assertEquals("5|500", ThaiHistoryPolicy.mergeRecord("bad,x|1,5|1", 5, 500))
    }

    @Test
    fun recordParsingIsTolerant() {
        val raw = "1|100,2|200"
        assertEquals(mapOf(1L to 100L, 2L to 200L), ThaiHistoryPolicy.parseRecord(raw))
        assertEquals(2, ThaiHistoryPolicy.count(raw))
        assertEquals(100L, ThaiHistoryPolicy.progressOf(raw, 1))
        assertNull(ThaiHistoryPolicy.progressOf(raw, 3))
        assertTrue(ThaiHistoryPolicy.parseRecord(null).isEmpty())
        assertTrue(ThaiHistoryPolicy.parseRecord("").isEmpty())
        assertEquals(0, ThaiHistoryPolicy.count("garbage"))
    }

    @Test
    fun recordIsCapped() {
        var raw: String? = null
        for (ep in 1..(ThaiHistoryPolicy.MAX_ITEMS + 10)) {
            raw = ThaiHistoryPolicy.mergeRecord(raw, ep.toLong(), ep.toLong() * 10)
        }
        // 上限裁剪保留的是 epId 较大的（take(MAX_ITEMS) 作用在升序表上 ⇒ 前 64 条）
        assertEquals(ThaiHistoryPolicy.MAX_ITEMS, ThaiHistoryPolicy.count(raw))
        assertTrue(ThaiHistoryPolicy.parseRecord(raw).keys.max() < ThaiHistoryPolicy.MAX_ITEMS + 10)
    }

    @Test
    fun keysAreWhitelistedWithDefaults() {
        for (key in ThaiHistoryPolicy.KEYS) {
            assertTrue(key, Prefs.KEY_WHITELIST.contains(key))
        }
        assertTrue(ThaiHistoryPolicy.KEY.startsWith("roam."))
        // 动态记录键必须落在 roam. 命名空间里，才能通过 isAllowedKey 并进 snapshot()
        assertTrue(ThaiHistoryPolicy.localKey(42L).startsWith("roam."))
        assertTrue(Prefs.isAllowedKey(ThaiHistoryPolicy.localKey(42L)))
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertEquals(false, defaults[ThaiHistoryPolicy.KEY])
    }

    @Test
    fun describeTellsRecordOnly() {
        assertEquals("off", ThaiHistoryPolicy.describe(false))
        assertTrue(ThaiHistoryPolicy.describe(true).contains("record only"))
    }
}
