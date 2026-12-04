package com.bilipnp.app.feature.roam

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [FestivalThemePolicy] 的 JVM 单测。
 *
 * 语义来自漫游X 整合包的逆向取证：`disable_comm_skin` 打开时删掉
 * `data.common_equip`（公共装扮 = 节日主题）。所以这里钉的是
 * 「删对字段、别动别的字段、别把整个 data 弄坏」。
 */
class FestivalThemePolicyTest {

    @Test
    fun `strips common_equip and keeps other fields`() {
        val data = JSONObject(
            """{"mid":2,"name":"某人","common_equip":{"cardbg":"x","pendant":"y"},"level":6}""",
        )
        assertTrue(FestivalThemePolicy.stripCommonEquip(data))
        assertFalse("common_equip 必须被删掉", data.has("common_equip"))
        assertEquals(2, data.optInt("mid"))
        assertEquals("某人", data.optString("name"))
        assertEquals(6, data.optInt("level"))
    }

    @Test
    fun `no common_equip means no change`() {
        val data = JSONObject("""{"mid":2,"name":"某人"}""")
        assertFalse(FestivalThemePolicy.stripCommonEquip(data))
        assertEquals(2, data.optInt("mid"))
    }

    @Test
    fun `null data is safe`() {
        assertFalse(FestivalThemePolicy.stripCommonEquip(null))
    }

    @Test
    fun `null valued common_equip is still removed`() {
        // 服务端可能下发 `"common_equip": null`；has() 为 true 就说明字段在，删掉
        val data = JSONObject("""{"mid":2,"common_equip":null}""")
        assertTrue(FestivalThemePolicy.stripCommonEquip(data))
        assertFalse(data.has("common_equip"))
    }

    @Test
    fun `field name and key match roaming x`() {
        assertEquals("common_equip", FestivalThemePolicy.FIELD_COMMON_EQUIP)
        assertEquals("roam.disable_festival_theme", FestivalThemePolicy.KEY)
        assertEquals(218, FestivalThemePolicy.SITE)
    }
}
