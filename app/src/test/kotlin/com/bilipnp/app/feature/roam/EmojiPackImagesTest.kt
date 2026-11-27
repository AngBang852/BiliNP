package com.bilipnp.app.feature.roam

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 表情包**整套**解析（2026-11-11 用户：
 * 「表情包点保存都只有一张保存，应该是有一套的表情包啊？」）。
 *
 * 真数据（item 428210001 的 `suit_items.emoji_package[0].properties`）：
 * ```
 * image            = 包封面（旧实现只存了这张 → 只保存 1 张）
 * item_emoji_list  = "[{\"name\":\"这是啥龙\",\"image\":\"…\"}, …]"  共 20 条
 * items[]          = [{name:"[装扮_这是啥龙]", properties:{image:"…"}}, …]
 * ```
 */
class EmojiPackImagesTest {

    private val realProps = JSONObject(
        """{
          "addable":"true",
          "image":"https://i0.hdslb.com/bfs/garb/cover.png",
          "item_emoji_list":"[{\"name\":\"这是啥龙\",\"image\":\"https://a/1.png\"},{\"name\":\"这是啥狗\",\"image\":\"https://a/2.png\"},{\"name\":\"打个招呼\",\"image\":\"https://a/3.png\"}]",
          "size":"L"
        }""",
    )

    @Test
    fun parses_all_emotes_from_item_emoji_list() {
        val imgs = GarbImageKeys.emojiPackImages(realProps)
        assertEquals(listOf("https://a/1.png", "https://a/2.png", "https://a/3.png"), imgs)
    }

    @Test
    fun parses_names_in_same_order() {
        val names = GarbImageKeys.emojiPackNames(realProps)
        assertEquals(listOf("这是啥龙", "这是啥狗", "打个招呼"), names)
    }

    @Test
    fun falls_back_to_items_array_when_list_missing() {
        val props = JSONObject(
            """{"image":"https://a/cover.png",
               "items":[{"name":"[x_a]","properties":{"image":"https://a/x1.png"}},
                        {"name":"[x_b]","properties":{"image":"https://a/x2.png"}}]}""",
        )
        assertEquals(listOf("https://a/x1.png", "https://a/x2.png"),
            GarbImageKeys.emojiPackImages(props))
    }

    @Test
    fun empty_when_nothing_usable() {
        assertEquals(emptyList<String>(), GarbImageKeys.emojiPackImages(JSONObject("""{"size":"L"}""")))
    }

    @Test
    fun broken_json_in_list_does_not_throw() {
        val props = JSONObject("""{"item_emoji_list":"[not json"}""")
        assertTrue(GarbImageKeys.emojiPackImages(props).isEmpty())
    }

    @Test
    fun ignores_non_image_entries() {
        val props = JSONObject(
            """{"item_emoji_list":"[{\"name\":\"a\",\"image\":\"ftp://x\"},{\"name\":\"b\",\"image\":\"https://a/ok.png\"}]"}""",
        )
        assertEquals(listOf("https://a/ok.png"), GarbImageKeys.emojiPackImages(props))
    }
}