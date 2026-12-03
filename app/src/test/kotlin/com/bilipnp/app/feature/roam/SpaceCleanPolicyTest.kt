package com.bilipnp.app.feature.roam

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 用户空间页 5 个入口移除的纯逻辑测试。 */
class SpaceCleanPolicyTest {

    private fun data(): JSONObject = JSONObject(
        """
        {
          "ad_container_path":"bilibili://mall/smallshop?upmid=2",
          "ad_source_content_v2":{"ad_content":{}},
          "tab2":[
            {"title":"主页","param":"home"},
            {"title":"小店","param":"shop"},
            {"title":"投稿","param":"contribute"}
          ],
          "space_button_list":[
            {"title":"充电","module_type":"charge","url":"https://www.bilibili.com/h5/upower/index"},
            {"title":"充电问答","module_type":"qa","url":"https://www.bilibili.com/h5/qa"},
            {"title":"大航海","module_type":"guard","url":"https://www.bilibili.com/h5/guard"},
            {"title":"小店","module_type":"shop","url":"bilibili://mall/smallshop"},
            {"title":"发消息","module_type":"message","url":"bilibili://im"}
          ]
        }
        """.trimIndent(),
    )

    @Test
    fun `shop entry removes container path and content`() {
        val d = data()
        assertTrue(SpaceCleanPolicy.apply(d, hideShopEntry = true))
        assertFalse(d.has("ad_container_path"))
        assertFalse(d.has("ad_source_content_v2"))
        assertFalse(d.getJSONArray("space_button_list").toString().contains("小店"))
    }

    @Test
    fun `shop tab is removed from tab2 only`() {
        val d = data()
        assertTrue(SpaceCleanPolicy.apply(d, hideShopTab = true))
        val tabs = d.getJSONArray("tab2")
        assertEquals(2, tabs.length())
        assertEquals("主页", tabs.getJSONObject(0).optString("title"))
        assertEquals("投稿", tabs.getJSONObject(1).optString("title"))
    }

    @Test
    fun `charge qa guard and charge button are independent`() {
        val qa = data()
        assertTrue(SpaceCleanPolicy.apply(qa, hideQa = true))
        assertEquals(4, qa.getJSONArray("space_button_list").length())
        assertFalse(qa.toString().contains("充电问答"))

        val guard = data()
        assertTrue(SpaceCleanPolicy.apply(guard, hideGuard = true))
        assertEquals(4, guard.getJSONArray("space_button_list").length())
        assertFalse(guard.toString().contains("大航海"))

        val charge = data()
        assertTrue(SpaceCleanPolicy.apply(charge, hideCharge = true))
        val buttons = charge.getJSONArray("space_button_list")
        assertEquals(4, buttons.length())
        assertNull(
            (0 until buttons.length())
                .map { buttons.getJSONObject(it) }
                .firstOrNull { it.optString("title") == "充电" },
        )
        // 充电问答不能被「移除充电按钮」误删
        assertTrue(charge.toString().contains("充电问答"))
    }

    @Test
    fun `reservation removes only its own payload`() {
        val d = data().put("reservation_card_list", org.json.JSONArray().put(JSONObject().put("sid", 1)))
        assertFalse(SpaceCleanPolicy.apply(d, hideReservation = false))
        assertTrue(SpaceCleanPolicy.apply(d, hideReservation = true))
        assertFalse(d.has("reservation_card_list"))
        assertEquals(5, d.getJSONArray("space_button_list").length())
    }

    @Test
    fun `nothing changes when all switches are off`() {
        val d = data()
        assertFalse(SpaceCleanPolicy.apply(d))
        assertTrue(d.has("ad_container_path"))
        assertEquals(3, d.getJSONArray("tab2").length())
        assertEquals(5, d.getJSONArray("space_button_list").length())
    }
}
