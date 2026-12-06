package com.bilipnp.app.feature.roam

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 「我的主题」皮肤列表缩略图（2026-12-06）。
 *
 * 用户原话：「本地装扮库里应用皮肤后，我的主题里的皮肤列表里出现只有编号没有缩略图的条目」。
 *
 * 两个真根因：
 * 1. `skin` 的预览图几乎都带 CDN 后缀（`@360w_360h.webp` / `?imageView2/…`），
 *    旧的 `isImage` 用 `endsWith(".png")` 硬判定 → 全部落空 → 缩略图为空；
 * 2. 从「装扮库 → 皮肤」应用后回存的是 **Garb 形态**（`headBgPath`…），
 *    列表取图只认 `user_equip.properties` → 也是空。
 */
class ThemeThumbTest {

    private fun props(vararg kv: Pair<String, String>): JSONObject {
        val o = JSONObject()
        kv.forEach { (k, v) -> o.put(k, v) }
        return o
    }

    // ---- GarbImageKeys.cover("skin", …) -------------------------------------

    @Test
    fun skin_cover_accepts_cdn_suffix() {
        // 真数据形态：hdslb 图床在文件名后挂 `@<w>w_<h>h.webp`
        val p = props(
            "image_preview" to "https://i0.hdslb.com/bfs/garb/item/abc.png@360w_360h.webp",
        )
        assertEquals(
            "https://i0.hdslb.com/bfs/garb/item/abc.png@360w_360h.webp",
            GarbImageKeys.cover("skin", p),
        )
    }

    @Test
    fun skin_cover_accepts_query_suffix() {
        // 严格判定在这里会落空（结尾不是扩展名），宽松判定必须吃下
        val p = props(
            "image_cover" to "https://i0.hdslb.com/bfs/garb/item/abc.jpg?imageView2/2/w/360",
        )
        assertEquals(
            "https://i0.hdslb.com/bfs/garb/item/abc.jpg?imageView2/2/w/360",
            GarbImageKeys.cover("skin", p),
        )
    }

    @Test
    fun skin_cover_still_prefers_image_preview() {
        val p = props(
            "head_bg" to "https://i0.hdslb.com/bfs/garb/item/head.png",
            "image_cover" to "https://i0.hdslb.com/bfs/garb/item/cover.png",
            "image_preview" to "https://i0.hdslb.com/bfs/garb/item/preview.png",
        )
        assertEquals("https://i0.hdslb.com/bfs/garb/item/preview.png", GarbImageKeys.cover("skin", p))
    }

    @Test
    fun skin_cover_skips_user_avatar_placeholder() {
        // `/bfs/face/` 是所有套装共用的默认头像，不能当皮肤缩略图
        val p = props("image_preview" to "https://i0.hdslb.com/bfs/face/default.png")
        assertEquals("", GarbImageKeys.cover("skin", p))
    }

    @Test
    fun skin_cover_normalizes_protocol_relative_url() {
        val p = props("image_preview" to "//i0.hdslb.com/bfs/garb/item/abc.png")
        assertEquals("https://i0.hdslb.com/bfs/garb/item/abc.png", GarbImageKeys.cover("skin", p))
    }

    @Test
    fun other_categories_keep_the_strict_rule() {
        // 严格口径是给「横带 vs 方图」区分用的：`@…webp` 后缀严格判定本来就认，
        // 这里确认放宽只作用在 skin 上（card 的取键顺序没被改动）。
        val p = props(
            "image" to "https://i0.hdslb.com/bfs/garb/item/wide.png",
            "image_preview_small" to "https://i0.hdslb.com/bfs/garb/item/s.png@360w_360h.webp",
        )
        assertEquals("https://i0.hdslb.com/bfs/garb/item/s.png@360w_360h.webp",
            GarbImageKeys.cover("card", p))
        // 查询串形式在 card 上仍然落空 —— 证明放宽没有波及别的分类
        val q = props("image_preview_small" to "https://i0.hdslb.com/bfs/garb/item/s?imageView2/2/w/360")
        assertEquals("", GarbImageKeys.cover("card", q))
    }

    // ---- ThemeThumb.of(…) ---------------------------------------------------

    @Test
    fun thumb_from_user_equip_properties() {
        val json = JSONObject().put(
            "user_equip",
            JSONObject()
                .put("item_id", 63784)
                .put("name", "某套装扮")
                .put("properties", props("image_preview" to "https://i0.hdslb.com/bfs/garb/item/p.png")),
        ).toString()
        assertEquals("https://i0.hdslb.com/bfs/garb/item/p.png", ThemeThumb.of(json))
    }

    @Test
    fun thumb_from_garb_shape() {
        // 从「装扮库 → 皮肤」应用后回存的就是这种形态：没有 properties，只有落好的路径
        val json = JSONObject()
            .put("id", 63784)
            .put("name", "")
            .put("headBgPath", "file:///data/user/0/com.bilipnp.app/files/garb/1/63784/0/head_bg.png")
            .put("sideBgPath", "https://i0.hdslb.com/bfs/garb/item/side.png")
            .toString()
        assertEquals(
            "file:///data/user/0/com.bilipnp.app/files/garb/1/63784/0/head_bg.png",
            ThemeThumb.of(json),
        )
    }

    @Test
    fun thumb_from_garb_shape_remote_fallback() {
        val json = JSONObject()
            .put("name", "")
            .put("headBgPath", "")
            .put("sideBgPath", "https://i0.hdslb.com/bfs/garb/item/side.png")
            .toString()
        assertEquals("https://i0.hdslb.com/bfs/garb/item/side.png", ThemeThumb.of(json))
    }

    @Test
    fun thumb_empty_when_nothing_usable() {
        assertEquals("", ThemeThumb.of(""))
        assertEquals("", ThemeThumb.of("{}"))
        assertEquals("", ThemeThumb.of("not json"))
        assertEquals("", ThemeThumb.of(JSONObject().put("name", "x").toString()))
    }
}
