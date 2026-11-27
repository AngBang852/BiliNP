package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleTranslatePolicyTest {

    @Test
    fun anchorsAreVerbatim() {
        assertEquals(116, SubtitleTranslatePolicy.SITE)
        assertEquals("roam.subtitle.translate", SubtitleTranslatePolicy.KEY)
        assertEquals("https://translate.googleapis.com/translate_a/single", SubtitleTranslatePolicy.GOOGLE_URL)
        assertEquals("zh_converter", SubtitleTranslatePolicy.QUERY_CONVERTER)
        assertEquals("en2cn", SubtitleTranslatePolicy.CONVERTER_EN2CN)
        assertEquals(".ass", SubtitleTranslatePolicy.PATH_ASS)
        assertTrue(SubtitleTranslatePolicy.SIG.contains("subtitle_translate"))
        assertTrue(SubtitleTranslatePolicy.SIG.contains("en2cn"))
    }

    @Test
    fun versionNoteAdmitsGaps() {
        val note = SubtitleTranslatePolicy.versionNote()
        assertTrue(note, note.contains("谷歌"))
        assertTrue(note, note.contains("微软"))
        assertTrue(note, note.contains("ass"))
        assertTrue(note, note.contains("bcc"))
    }

    @Test
    fun choicesAndLabelsAreAligned() {
        assertEquals(SubtitleTranslatePolicy.CHOICES.size, SubtitleTranslatePolicy.CHOICE_LABELS.size)
        assertEquals(SubtitleTranslatePolicy.OFF, SubtitleTranslatePolicy.CHOICES[0])
        // 2026-10-31 用户：「和漫游x一样内置微软和谷歌」⇒ 微软在前（上游默认值就是 microsoft）
        assertEquals(SubtitleTranslatePolicy.MICROSOFT, SubtitleTranslatePolicy.CHOICES[1])
        assertEquals(SubtitleTranslatePolicy.GOOGLE, SubtitleTranslatePolicy.CHOICES[2])
        assertEquals("microsoft", SubtitleTranslatePolicy.MICROSOFT)
        assertEquals("google", SubtitleTranslatePolicy.GOOGLE)
        // 默认「关闭」已由 keysAreWhitelistedWithDefaults 用反射钉住（DEFAULTS 是 private）。
    }

    @Test
    fun microsoftRequestAndParse() {        val body = SubtitleTranslatePolicy.microsoftBody(listOf("hello", "world"))
        assertTrue(body, body.contains("\"Text\""))
        assertTrue(body, body.contains("hello"))
        // 解析：按顺序取 translations[0].text
        val parsed = SubtitleTranslatePolicy.parseMicrosoft(
            """[{"translations":[{"text":"你好","to":"zh-CHS"}]},{"translations":[{"text":"世界","to":"zh-CHS"}]}]""",
        )
        assertEquals("你好\n世界", parsed)
        // 空/垃圾一律 null（调用方保留原文）
        assertNull(SubtitleTranslatePolicy.parseMicrosoft(null))
        assertNull(SubtitleTranslatePolicy.parseMicrosoft(""))
        assertNull(SubtitleTranslatePolicy.parseMicrosoft("not json"))
        // 端点必须是免密钥的两个（不引入 API key）
        assertTrue(SubtitleTranslatePolicy.MICROSOFT_AUTH_URL.startsWith("https://edge.microsoft.com/"))
        assertTrue(SubtitleTranslatePolicy.MICROSOFT_URL.startsWith("https://api.cognitive.microsofttranslator.com/"))
        assertTrue(SubtitleTranslatePolicy.MICROSOFT_URL.contains("to=zh-CHS"))
    }

    @Test
    fun subtitleUrlIsMatchedByPathOrConverter() {
        // 上游判据：url.contains("zh_converter") || url 去掉 query 后以 .ass 结尾
        assertTrue(SubtitleTranslatePolicy.isSubtitleUrl("/x/v2/subtitle/ai.ass", null))
        assertTrue(SubtitleTranslatePolicy.isSubtitleUrl("/x/v2/subtitle", "zh_converter=en2cn&aid=1"))
        // 反例必须真的不含这两条
        assertFalse(SubtitleTranslatePolicy.isSubtitleUrl("/x/v2/view", null))
        assertFalse(SubtitleTranslatePolicy.isSubtitleUrl("/x/v2/view", "aid=1"))
    }

    @Test
    fun onlyEn2CnNeedsTranslation() {
        assertTrue(SubtitleTranslatePolicy.needsTranslate("zh_converter=en2cn"))
        assertTrue(SubtitleTranslatePolicy.needsTranslate("aid=1&zh_converter=en2cn&x=2"))
        assertFalse(SubtitleTranslatePolicy.needsTranslate("zh_converter=t2cn"))
        assertFalse(SubtitleTranslatePolicy.needsTranslate("zh_converter=s2cn"))
        assertFalse(SubtitleTranslatePolicy.needsTranslate("zh_converter=import"))
        assertFalse(SubtitleTranslatePolicy.needsTranslate(null))
    }

    @Test
    fun translateUrlEncodesTheText() {
        val url = SubtitleTranslatePolicy.translateUrl("hello world & more")
        assertTrue(url.startsWith(SubtitleTranslatePolicy.GOOGLE_URL + "?client=gtx&sl=en&tl=zh-CN&dt=t&q="))
        assertTrue(url, url.contains("hello+world"))
        assertFalse(url, url.contains(" "))
    }

    @Test
    fun parseGoogleJoinsSegments() {
        val body = """[[["你好","hello",null,null,10],["世界","world",null,null,10]],null,"en"]"""
        assertEquals("你好世界", SubtitleTranslatePolicy.parseGoogle(body))
        assertNull(SubtitleTranslatePolicy.parseGoogle(""))
        assertNull(SubtitleTranslatePolicy.parseGoogle(null))
        assertNull(SubtitleTranslatePolicy.parseGoogle("not json"))
        assertNull(SubtitleTranslatePolicy.parseGoogle("[]"))
    }

    @Test
    fun textsComeFromBody() {
        val json = """{"body":[{"from":0.0,"to":1.5,"content":"hello"},{"from":1.5,"to":3.0,"content":"world"}]}"""
        assertEquals(listOf("hello", "world"), SubtitleTranslatePolicy.texts(json))
        assertTrue(SubtitleTranslatePolicy.texts("{}").isEmpty())
        assertTrue(SubtitleTranslatePolicy.texts(null).isEmpty())
    }

    @Test
    fun applyTranslationNeedsEqualLineCount() {
        val json = """{"font_size":0.4,"body":[{"content":"hello"},{"content":"world"}]}"""
        val out = SubtitleTranslatePolicy.applyTranslation(json, listOf("你好", "世界"))
        assertTrue(out, out!!.contains("你好"))
        assertTrue(out, out.contains("世界"))
        assertTrue(out, out.contains("font_size"))
        // 行数不等 → 整条放弃
        assertNull(SubtitleTranslatePolicy.applyTranslation(json, listOf("只有一行")))
        assertNull(SubtitleTranslatePolicy.applyTranslation("not json", listOf("x")))
        assertNull(SubtitleTranslatePolicy.applyTranslation(null, listOf("x")))
    }

    @Test
    fun splitBatchRequiresExactCount() {
        assertEquals(listOf("a", "b"), SubtitleTranslatePolicy.splitBatch("a\nb", 2))
        assertNull(SubtitleTranslatePolicy.splitBatch("a\nb", 3))
        assertNull(SubtitleTranslatePolicy.splitBatch("a\n\nb", 3))
        assertNull(SubtitleTranslatePolicy.splitBatch(null, 2))
        assertNull(SubtitleTranslatePolicy.splitBatch("a", 0))
        assertEquals("a\nb", SubtitleTranslatePolicy.batchText(listOf("a", "b")))
    }

    @Test
    fun keysAreWhitelistedWithDefaults() {
        for (key in SubtitleTranslatePolicy.KEYS) {
            assertTrue(key, Prefs.KEY_WHITELIST.contains(key))
        }
        assertEquals("roam.subtitle.translate", SubtitleTranslatePolicy.KEYS.single())
        assertTrue(SubtitleTranslatePolicy.KEY.startsWith("roam."))
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertEquals("off", defaults[SubtitleTranslatePolicy.KEY])
    }

    @Test
    fun describeTellsServer() {
        assertEquals("off", SubtitleTranslatePolicy.describe(false))
        assertTrue(SubtitleTranslatePolicy.describe(true).contains("en2cn"))
    }
}
