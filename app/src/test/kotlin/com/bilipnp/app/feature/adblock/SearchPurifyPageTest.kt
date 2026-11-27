package com.bilipnp.app.feature.adblock

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SearchPurifyPage] 的纯逻辑单测 —— 逐条对照上游四个实现文件的行为。
 *
 * 上游可再读（都在 `_scratch_brx\brx_src\integrations\...\patches\`）：
 * `okhttp\hooks\SearchDefaultWords.kt` / `protobuf\hooks\SearchDefaultWords.kt` /
 * `okhttp\hooks\SearchRecommend.kt` / `okhttp\hooks\SearchSquare.kt`。
 *
 * ★ 勘误：本文件早前写着「`rewriteBody` 依赖 `org.json`，JVM 单测不可用」——**这是错的**。
 * `app\build.gradle.kts` 里有 `testImplementation(files("libs/json-20240303.jar"))`（真 org.json），
 * `ConfigBackupTest` 早就在跑 `JSONObject(...)`。所以 `rewriteBody` 的三条分支
 * 完全可以、也必须在这里测（见文件末尾）。
 */
class SearchPurifyPageTest {

    @Test
    fun `actionFor returns NONE when the type set is empty`() {
        val paths = listOf(
            SearchPurifyPage.PATH_DEFAULT_WORDS,
            SearchPurifyPage.PATH_RECOMMEND,
            SearchPurifyPage.PATH_SQUARE,
        )
        paths.forEach { path ->
            assertEquals(
                "空集必须一处都不动（上游宿主默认行为）：$path",
                SearchPurifyPage.Action.NONE,
                SearchPurifyPage.actionFor(path, emptySet()),
            )
        }
    }

    @Test
    fun `actionFor returns NONE for null or unknown paths`() {
        assertEquals(
            SearchPurifyPage.Action.NONE,
            SearchPurifyPage.actionFor(null, setOf(SearchPurifyPage.TOKEN_WORDS)),
        )
        assertEquals(
            SearchPurifyPage.Action.NONE,
            SearchPurifyPage.actionFor("/x/v2/search/other", setOf(SearchPurifyPage.TOKEN_WORDS)),
        )
    }

    @Test
    fun `defaultwords only fires when the words token is checked`() {
        assertEquals(
            SearchPurifyPage.Action.DEFAULT_WORDS,
            SearchPurifyPage.actionFor(SearchPurifyPage.PATH_DEFAULT_WORDS, setOf("words")),
        )
        assertEquals(
            "只勾 trending 不该动默认关键词（上游正是如此）",
            SearchPurifyPage.Action.NONE,
            SearchPurifyPage.actionFor(SearchPurifyPage.PATH_DEFAULT_WORDS, setOf("trending")),
        )
    }

    @Test
    fun `recommend and square fire whenever the set is non-empty`() {
        // 上游这两条的闸是「集合非空」，不是「勾了对应项」——必须照做
        assertEquals(
            SearchPurifyPage.Action.RECOMMEND,
            SearchPurifyPage.actionFor(SearchPurifyPage.PATH_RECOMMEND, setOf("words")),
        )
        assertEquals(
            SearchPurifyPage.Action.SQUARE,
            SearchPurifyPage.actionFor(SearchPurifyPage.PATH_SQUARE, setOf("words")),
        )
    }

    @Test
    fun `TYPES mirrors the upstream array`() {
        assertEquals(3, SearchPurifyPage.TYPES.size)
        assertEquals(
            listOf("默认关键词", "热搜", "发现"),
            SearchPurifyPage.TYPES.map { it.first },
        )
        assertEquals(
            listOf("words", "trending", "recommend"),
            SearchPurifyPage.TYPES.map { it.second },
        )
    }

    @Test
    fun `path constants match the upstream url fragments`() {
        assertEquals("/x/v2/search/defaultwords", SearchPurifyPage.PATH_DEFAULT_WORDS)
        assertEquals("/x/v2/search/recommend", SearchPurifyPage.PATH_RECOMMEND)
        assertEquals("/x/v2/search/square", SearchPurifyPage.PATH_SQUARE)
    }

    @Test
    fun `labelOf and summary are human readable`() {
        assertEquals("热搜", SearchPurifyPage.labelOf("trending"))
        assertEquals("unknown", SearchPurifyPage.labelOf("unknown"))
        assertEquals("未选择（不干预搜索页）", SearchPurifyPage.summary(emptySet()))
        assertEquals("默认关键词、发现", SearchPurifyPage.summary(setOf("words", "recommend")))
    }

    // ------------------------------------------------------------------
    // rewriteBody —— 真正会改宿主响应体的那段，必须逐分支钉住
    // ------------------------------------------------------------------

    private fun rewrite(body: String?, path: String?, vararg types: String): String? =
        SearchPurifyPage.rewriteBody(body, path, types.toSet())

    @Test
    fun `rewriteBody returns null whenever nothing should be touched`() {
        val body = """{"code":0,"data":{"list":[1,2]}}"""
        // 空集 / null 路径 / 未知路径 ⇒ 一眼不看 body，必须原样不动
        assertNull(rewrite(body, SearchPurifyPage.PATH_RECOMMEND))
        assertNull(rewrite(body, null, "words"))
        assertNull(rewrite(body, "/x/v2/search/other", "words"))
        // body 本身为空/为 null 也不必动手
        assertNull(rewrite(null, SearchPurifyPage.PATH_RECOMMEND, "recommend"))
        assertNull(rewrite("", SearchPurifyPage.PATH_RECOMMEND, "recommend"))
    }

    @Test
    fun `rewriteBody survives malformed json instead of throwing`() {
        // 上游宿主返回非 JSON（或截断）时不能让拦截器崩掉整条请求链
        assertNull(rewrite("not json at all", SearchPurifyPage.PATH_RECOMMEND, "recommend"))
        assertNull(rewrite("{", SearchPurifyPage.PATH_SQUARE, "trending"))
    }

    @Test
    fun `DEFAULT_WORDS nulls the data field`() {
        val out = rewrite(
            """{"code":0,"data":{"list":[1,2]}}""",
            SearchPurifyPage.PATH_DEFAULT_WORDS,
            "words",
        )
        assertNotNull(out)
        val json = JSONObject(out!!)
        assertEquals(0, json.getInt("code"))
        assertTrue("上游把 data 整个换成 JSON null", json.isNull("data"))
    }

    @Test
    fun `RECOMMEND clears the list only when recommend is checked`() {
        val body = """{"code":0,"data":{"list":[{"recommend_reason":"x","id":1}]}}"""

        // 勾了 recommend：清空 list
        val cleared = JSONObject(rewrite(body, SearchPurifyPage.PATH_RECOMMEND, "recommend")!!)
        assertEquals(
            0,
            cleared.getJSONObject("data").getJSONArray("list").length(),
        )

        // 只勾 words（集合非空但不是 recommend）：list 保留，但推荐理由照抹
        val kept = JSONObject(rewrite(body, SearchPurifyPage.PATH_RECOMMEND, "words")!!)
        val list = kept.getJSONObject("data").getJSONArray("list")
        assertEquals("上游的闸是「集合非空」，不是「勾了 recommend」", 1, list.length())
        assertFalse(
            "recommend_reason 是上游的无条件行为，任何非空集合都该抹掉",
            list.getJSONObject(0).has("recommend_reason"),
        )
        assertEquals(1, list.getJSONObject(0).getInt("id"))
    }

    @Test
    fun `RECOMMEND strips recommend_reason from every list element`() {
        val body = """{"code":0,"data":{"list":[
            {"recommend_reason":"a","id":1},
            {"id":2},
            {"recommend_reason":"c","id":3}
        ]}}"""
        val list = JSONObject(rewrite(body, SearchPurifyPage.PATH_RECOMMEND, "words")!!)
            .getJSONObject("data").getJSONArray("list")
        assertEquals(3, list.length())
        for (i in 0 until list.length()) {
            assertFalse(list.getJSONObject(i).has("recommend_reason"))
        }
    }

    private fun squareBody(): String = """{"code":0,"data":[
        {"type":"trending","data":{"list":[{"recommend_reason":"t","id":1}]}},
        {"type":"recommend","data":{"list":[{"recommend_reason":"r","id":2}]}},
        {"type":"video","data":{"list":[{"recommend_reason":"v","id":3}]}}
    ]}"""

    private fun JSONArray.lengthOf(index: Int): Int =
        getJSONObject(index).getJSONObject("data").getJSONArray("list").length()

    @Test
    fun `SQUARE clears list per element type and always strips recommend_reason`() {
        val arr = JSONObject(
            rewrite(squareBody(), SearchPurifyPage.PATH_SQUARE, "trending", "recommend")!!,
        ).getJSONArray("data")

        assertEquals("type=trending 且勾了 trending ⇒ 清空", 0, arr.lengthOf(0))
        assertEquals("type=recommend 且勾了 recommend ⇒ 清空", 0, arr.lengthOf(1))
        assertEquals("type=video 与勾选项无关 ⇒ 不动", 1, arr.lengthOf(2))
    }

    @Test
    fun `SQUARE keeps trending when only recommend is checked but still strips its reasons`() {
        val arr = JSONObject(
            rewrite(squareBody(), SearchPurifyPage.PATH_SQUARE, "recommend")!!,
        ).getJSONArray("data")

        // trending 没勾 ⇒ 列表保留
        assertEquals(1, arr.lengthOf(0))
        // 但 type 不是 recommend ⇒ 不抹理由（上游只对 type=="recommend" 抹）
        assertTrue(
            arr.getJSONObject(0).getJSONObject("data").getJSONArray("list")
                .getJSONObject(0).has("recommend_reason"),
        )

        // recommend 勾了 ⇒ 清空
        assertEquals(0, arr.lengthOf(1))
        // video 一动不动
        assertEquals(1, arr.lengthOf(2))
        assertTrue(
            arr.getJSONObject(2).getJSONObject("data").getJSONArray("list")
                .getJSONObject(0).has("recommend_reason"),
        )
    }

    @Test
    fun `SQUARE tolerates odd data shapes`() {
        // data 不是数组、元素不是对象 ⇒ 原样返回（不抛异常）
        val notArray = """{"code":0,"data":{"list":[]}}"""
        assertNotNull(rewrite(notArray, SearchPurifyPage.PATH_SQUARE, "trending"))

        val oddElems = """{"code":0,"data":[1,null,{"type":"trending"}]}"""
        val out = rewrite(oddElems, SearchPurifyPage.PATH_SQUARE, "trending")
        assertNotNull(out)
        assertEquals(3, JSONObject(out!!).getJSONArray("data").length())
    }
}
