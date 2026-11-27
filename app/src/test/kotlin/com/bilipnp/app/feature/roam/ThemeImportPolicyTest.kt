package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「导入自制主题配置」的单测（2026-11-05 按上游 `MiscFragment#onSkinClick` 语义重写）。
 *
 * 上游只做一条校验：`text.runCatchingOrNull { toJSONObject() } == null` → 不合法；
 * 否则原样保存。名字/id 的取值规则照 `Themes.customThemeId()`：优先 `user_equip`。
 */
class ThemeImportPolicyTest {

    @Test
    fun `plain skin json is accepted and keeps top level id`() {
        val r = ThemeImportPolicy.parse("""{"id":123,"name":"我的主题"}""")
        assertTrue(r.ok)
        assertEquals(123L, r.id)
        assertEquals("我的主题", r.name)
        assertEquals(ThemeImportPolicy.MSG_OK, r.message)
    }

    @Test
    fun `user_equip wrapper wins over top level`() {
        val r = ThemeImportPolicy.parse(
            """{"id":1,"user_equip":{"id":999,"name":"自选颜色"},"load_equip":{}}""",
        )
        assertTrue(r.ok)
        assertEquals(999L, r.id)
        assertEquals("自选颜色", r.name)
    }

    @Test
    fun `colorName used when name missing`() {
        val r = ThemeImportPolicy.parse("""{"id":7,"colorName":"black"}""")
        assertTrue(r.ok)
        assertEquals("black", r.name)
    }

    @Test
    fun `empty input rejected`() {
        val r = ThemeImportPolicy.parse("   ")
        assertFalse(r.ok)
        assertEquals(ThemeImportPolicy.MSG_EMPTY, r.message)
    }

    @Test
    fun `broken json rejected with upstream wording`() {
        val r = ThemeImportPolicy.parse("{user_equip:}")
        assertFalse(r.ok)
        assertEquals("请填入有效的 json 格式主题", r.message)
    }

    @Test
    fun `json array is rejected`() {
        // JSONObject 只认对象；数组/裸值都不是「主题 json」
        assertFalse(ThemeImportPolicy.parse("""[{"id":1}]""").ok)
    }

    @Test
    fun `json without id is still accepted`() {
        val r = ThemeImportPolicy.parse("""{"primary":{"color":1}}""")
        assertTrue(r.ok)
        assertEquals(-1L, r.id)
    }

    @Test
    fun `button captions match upstream strings`() {
        // 上游 host_strings.xml: biliroaming_skin_json_pref_title / _get / _import_from_file
        assertEquals("导入自制主题配置", ThemeImportPolicy.DIALOG_TITLE)
        assertEquals("获取", ThemeImportPolicy.BUTTON_GET)
        assertEquals("从 json 文件导入", ThemeImportPolicy.BUTTON_FILE)
    }
}
