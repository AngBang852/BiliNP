package com.bilipnp.app.feature.roam

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 装扮部件图片键选择（2026-11-10 用户：
 * 「收藏集卡面显示的缩略图不对……卡面背景也是感觉不太对。空间背景显示的第一张感觉不太对」）。
 *
 * 测试数据取自 `GET /x/garb/v2/mall/suit/detail?item_id=40834` 的**真实响应**
 * （2026-11-10 实测）。
 */
class GarbImageKeysTest {

    private fun props(vararg kv: Pair<String, String>): JSONObject {
        val o = JSONObject()
        kv.forEach { (k, v) -> o.put(k, v) }
        return o
    }

    @Test
    fun card_cover_is_the_square_preview_because_image_is_a_wide_strip() {
        // 真数据：card.image = 180×102 横带切片，card.image_preview_small = 360×360 卡面
        val p = props(
            "image" to "https://i0.hdslb.com/bfs/garb/item/wide.png",
            "image_preview_small" to "https://i0.hdslb.com/bfs/garb/item/square.png",
            "gray_rule" to "true",
            "sale_type" to "other",
        )
        // 缩略图用方图
        assertEquals("https://i0.hdslb.com/bfs/garb/item/square.png",
            GarbImageKeys.cover("card", p))
        // 保存仍按原图优先
        assertEquals(
            listOf(
                "https://i0.hdslb.com/bfs/garb/item/wide.png",
                "https://i0.hdslb.com/bfs/garb/item/square.png",
            ),
            GarbImageKeys.images("card", p),
        )
    }

    @Test
    fun card_bg_cover_is_the_square_preview() {
        val p = props(
            "image_preview_small" to "https://i0.hdslb.com/bfs/garb/item/square.png",
            "image" to "https://i0.hdslb.com/bfs/garb/item/wide.png",
        )
        assertEquals("https://i0.hdslb.com/bfs/garb/item/square.png",
            GarbImageKeys.cover("card_bg", p))
        assertEquals("https://i0.hdslb.com/bfs/garb/item/wide.png",
            GarbImageKeys.images("card_bg", p).first())
    }

    @Test
    fun comment_bg_borrows_card_bg_fields_not_card() {
        // ★ 2026-11-22：评论背景 = B 站套装里的 card_bg（972×162），不是动态卡片 card（438×132）。
        val p = props(
            "image" to "https://i0.hdslb.com/bfs/garb/item/cardbg.png",
            "image_preview_small" to "https://i0.hdslb.com/bfs/garb/item/cardbg_square.png",
        )
        assertEquals(
            "https://i0.hdslb.com/bfs/garb/item/cardbg.png",
            GarbImageKeys.images("comment_bg", p).first(),
        )
        assertEquals(
            "https://i0.hdslb.com/bfs/garb/item/cardbg_square.png",
            GarbImageKeys.cover("comment_bg", p),
        )
    }

    @Test
    fun space_bg_never_uses_fan_no_image() {
        val p = props(
            "fan_no_image" to "https://i0.hdslb.com/bfs/garb/item/fanno.png",
            "image1_landscape" to "https://i0.hdslb.com/bfs/garb/item/l1.jpg",
            "image1_portrait" to "https://i0.hdslb.com/bfs/garb/item/p1.jpg",
            "fan_no_color" to "#ff7f4b",
        )
        val all = GarbImageKeys.images("space_bg", p)
        assertTrue("粉丝牌图标不能出现", all.none { it.contains("fanno") })
        assertEquals("横图是封面", "https://i0.hdslb.com/bfs/garb/item/l1.jpg",
            GarbImageKeys.cover("space_bg", p))
    }

    @Test
    fun space_bg_pairs_are_grouped_landscape_and_portrait() {
        val p = props(
            "image1_landscape" to "https://a/l1.jpg",
            "image1_portrait" to "https://a/p1.jpg",
            "image2_landscape" to "https://a/l2.jpg",
            "image2_portrait" to "https://a/p2.jpg",
            "image3_landscape" to "https://a/l3.jpg",
            "image3_portrait" to "https://a/p3.jpg",
        )
        val pairs = GarbImageKeys.spacePairs(p)
        assertEquals(3, pairs.size)
        assertEquals("https://a/l1.jpg" to "https://a/p1.jpg", pairs[0])
        assertEquals("https://a/l3.jpg" to "https://a/p3.jpg", pairs[2])
    }

    @Test
    fun space_bg_skips_incomplete_pairs() {
        val p = props(
            "image1_landscape" to "https://a/l1.jpg",
            // image1_portrait 缺失
            "image2_landscape" to "https://a/l2.jpg",
            "image2_portrait" to "https://a/p2.jpg",
        )
        val pairs = GarbImageKeys.spacePairs(p)
        assertEquals(2, pairs.size)
        assertEquals("", pairs[0].second)
        assertEquals("https://a/p2.jpg", pairs[1].second)
    }

    @Test
    fun space_bg_pairs_ignore_non_image_values() {
        val p = props(
            "image1_landscape" to "not-a-url",
            "image2_landscape" to "https://a/l2.jpg",
            "image2_portrait" to "https://a/p2.jpg",
        )
        assertEquals(1, GarbImageKeys.spacePairs(p).size)
    }

    @Test
    fun pendant_prefers_image_material_not_the_composed_preview() {
        // 真机实测（item 2097 / 2268 / 1463 / 2059，逐张看图确认）：
        //   image        = 纯挂件素材（透明、脸部镂空）—— 唯一正确
        //   garb_avatar  = 带头像的合成预览图（盖上去等于换头像）
        //   image_avatar = 所有套装共用的默认头像（//…/bfs/face/…）
        val p = props(
            "image" to "https://i0.hdslb.com/bfs/garb/item/6b168fff.png",
            "garb_avatar" to "https://i0.hdslb.com/bfs/garb/d1f104dc.png",
            "image_avatar" to "//i0.hdslb.com/bfs/face/95aa23fa.png",
        )
        assertEquals("https://i0.hdslb.com/bfs/garb/item/6b168fff.png", GarbImageKeys.cover("pendant", p))
        assertEquals(
            "https://i0.hdslb.com/bfs/garb/item/6b168fff.png",
            GarbImageKeys.images("pendant", p).first(),
        )
        // 两套不同 hash 的素材不能被折成同一个
        val q = props(
            "image" to "https://i0.hdslb.com/bfs/garb/item/c503b48e.png",
            "garb_avatar" to "https://i0.hdslb.com/bfs/garb/5dae2c13.png",
            "image_avatar" to "//i0.hdslb.com/bfs/face/95aa23fa.png",
        )
        org.junit.Assert.assertNotEquals(
            GarbImageKeys.cover("pendant", p),
            GarbImageKeys.cover("pendant", q),
        )
    }

    @Test
    fun pendant_normalizes_protocol_relative_url() {
        val p = props("image" to "//i0.hdslb.com/bfs/garb/item/abc.png")
        assertEquals("https://i0.hdslb.com/bfs/garb/item/abc.png", GarbImageKeys.cover("pendant", p))
    }

    @Test
    fun pendant_drops_face_placeholder_even_as_fallback() {
        val p = props(
            "image_avatar" to "//i0.hdslb.com/bfs/face/95aa23fa.png",
            "image" to "",
        )
        assertEquals("", GarbImageKeys.cover("pendant", p))
    }

    @Test
    fun loading_thumb_prefers_square_preview_but_save_prefers_frame() {
        val p = props(
            "image_preview_small" to "https://a/small.png",
            "loading_url" to "https://a/loading.zip",
            "loading_frame_url" to "https://a/frame.png",
        )
        // 缩略图用方图（frames 是整帧动效，缩到 48px 里看不清）
        assertEquals("https://a/small.png", GarbImageKeys.cover("loading", p))
        // 保存要原帧
        assertEquals("https://a/frame.png", GarbImageKeys.images("loading", p).first())
    }

    @Test
    fun play_icon_uses_squared_image() {
        val p = props(
            "middle_png" to "https://a/mid.png",
            "squared_image" to "https://a/sq.png",
            "static_icon_image" to "https://a/static.png",
        )
        assertEquals("https://a/sq.png", GarbImageKeys.cover("play_icon", p))
    }

    @Test
    fun thumbup_uses_preview_image() {
        val p = props(
            "image_ani" to "https://a/ani.png",
            "image_preview" to "https://a/preview.png",
        )
        assertEquals("https://a/preview.png", GarbImageKeys.cover("thumbup", p))
    }

    @Test
    fun package_url_is_never_treated_as_image() {
        val p = props(
            "package_url" to "https://a/pkg.png",
            "image_preview" to "https://a/preview.png",
        )
        val all = GarbImageKeys.images("skin", p)
        assertTrue(all.none { it.contains("pkg") })
        assertEquals("https://a/preview.png", all.first())
    }

    @Test
    fun unknown_category_falls_back_to_any_image() {
        val p = props("whatever" to "https://a/x.jpg")
        assertEquals("https://a/x.jpg", GarbImageKeys.cover("brand_new_cat", p))
    }

    @Test
    fun no_images_gives_empty_cover() {
        val p = props("gray_rule" to "true", "sale_type" to "other")
        assertEquals("", GarbImageKeys.cover("card", p))
        assertTrue(GarbImageKeys.images("card", p).isEmpty())
    }
}
