package com.bilipnp.app.feature.unlock

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 换源匹配逻辑的单测（2026-11-05，「解锁番剧」重做）。
 *
 * 锁的是**会不会播错片**：
 * 1. 名称归一化与相似度（同番不同写法要过，不同番要拒）；
 * 2. 集号解析（第3集 / 03 / EP12 都要认，第10集不能被当成第1集）；
 * 3. `vod_play_url` 里定位目标集（多线路取最后一条、名字匹配优先、顺序兜底）；
 * 4. 规则 JSON 解析与极简 JSONPath。
 */
class UnlockMatchTest {

    // ---------- 相似度 ----------

    @Test
    fun `same title with season suffix still matches`() {
        val s = UnlockMatch.similarity(
            "葬送的芙莉莲 第二季",
            "葬送的芙莉莲 第2季",
        )
        assertTrue("应足够高，实际 $s", s >= UnlockMatch.ACCEPT_SIMILARITY)
    }

    @Test
    fun `different titles are rejected`() {
        val s = UnlockMatch.similarity("葬送的芙莉莲", "进击的巨人")
        assertTrue("不应通过，实际 $s", s < UnlockMatch.ACCEPT_SIMILARITY)
    }

    @Test
    fun `bracket noise is ignored`() {
        assertEquals(
            UnlockMatch.normalize("葬送的芙莉莲"),
            UnlockMatch.normalize("【独家】葬送的芙莉莲（第二季）"),
        )
    }

    @Test
    fun `qualifier words are dropped`() {
        assertEquals(
            UnlockMatch.normalize("葬送的芙莉莲 国语版 1080P"),
            UnlockMatch.normalize("葬送的芙莉莲"),
        )
    }

    // ---------- 集号 ----------

    @Test
    fun `episode number from chinese form`() {
        assertEquals(3, UnlockMatch.episodeOf("第3集"))
        assertEquals(12, UnlockMatch.episodeOf("第 12 话"))
    }

    @Test
    fun `episode number from ep form`() {
        assertEquals(12, UnlockMatch.episodeOf("EP12"))
    }

    @Test
    fun `episode ten is not read as one`() {
        assertEquals(10, UnlockMatch.episodeOf("第10集"))
        assertFalse(UnlockMatch.isEpisode("第10集", 1))
    }

    // ---------- 从播放串里取集 ----------

    /** "$" 在 Kotlin 字符串里是模板前缀，这里统一用 D 拼，避免转义地狱。 */
    private val D = 36.toChar().toString()

    private val playUrl: String = buildString {
        append("线路A").append(D).append(D).append(D)
        append("第1集").append(D).append("https://a.com/1.m3u8")
        append("#第2集").append(D).append("https://a.com/2.m3u8")
        append("#第3集").append(D).append("https://a.com/3.m3u8")
        append(D).append(D).append(D).append("线路B")
        append(D).append(D).append(D)
        append("第1集").append(D).append("https://b.com/1.m3u8")
        append("#第2集").append(D).append("https://b.com/2.m3u8")
        append("#第3集").append(D).append("https://b.com/3.m3u8")
    }

    @Test
    fun `pick episode when road name follows separator`() {
        // 真机实测形态：$$$ 之后是线路名（lzm3u8），剧集串在第一段
        val raw = "第01集" + D + "https://a/1.m3u8#第02集" + D + "https://a/2.m3u8" +
            D + D + D + "liangzi" + D + D + D + "lzm3u8"
        assertEquals("https://a/2.m3u8", UnlockMatch.pickEpisodeUrl(raw, 2))
    }

    @Test
    fun `pick episode from multi road uses first valid road`() {
        // 两条线路都合法时取**第一条**（A 线路），不再取最后一条
        assertEquals("https://a.com/2.m3u8", UnlockMatch.pickEpisodeUrl(playUrl, 2))
    }

    @Test
    fun `pick falls back to positional when names lack numbers`() {
        val raw = "线路A" + D + D + D + "https://x/1.m3u8#" + D + "https://x/2.m3u8#" + D + "https://x/3.m3u8"
        assertEquals("https://x/2.m3u8", UnlockMatch.pickEpisodeUrl(raw, 2))
    }

    @Test
    fun `pick returns null when episode missing`() {
        assertNull(UnlockMatch.pickEpisodeUrl("第1集" + D + "https://a/1.m3u8", 9))
    }

    @Test
    fun `single episode movie returns its url`() {
        assertEquals("https://a/movie.m3u8", UnlockMatch.pickEpisodeUrl("正片" + D + "https://a/movie.m3u8", 1))
    }


    // ---------- JSONPath 索引（2026-11-05：MacCMS detail 返回 list[0]） ----------

    @Test
    fun `jsonpath supports index form`() {
        val root = JSONObject(
            """{"list":[{"vod_id":1,"vod_play_url":"第01集${'$'}https://a/1.m3u8"}],"code":1}""",
        )
        assertEquals("第01集\$https://a/1.m3u8", TinyJsonPath.pickValue(root, "${'$'}.list[0].vod_play_url"))
        assertEquals(1, TinyJsonPath.pickValue(root, "${'$'}.list[0].vod_id"))
    }

    @Test
    fun `jsonpath nested array field still works`() {
        val root = JSONObject("""{"info":{"rows":[{"vod_name":"A"},{"vod_name":"B"}]}}""")
        val rows = TinyJsonPath.pickArray(root, "${'$'}.info.rows[*]")
        assertEquals(2, rows.size)
        assertEquals("B", TinyJsonPath.pickValue(rows[1], "${'$'}.vod_name"))
    }
    // ---------- 规则解析 ----------

    private val ruleJson = """
    {
      "api": "2", "version": "1.2.1", "name": "girigiri",
      "baseUrl": "https://ani.example.com",
      "searchApiConfig": {
        "request": { "method": "GET", "url": "https://api.example.com/get_list",
                     "query": { "vod_name": "{keyword}" } },
        "listPath": "${'$'}.info.rows[*]",
        "namePath": "${'$'}.vod_name",
        "sourcePath": "${'$'}.vod_id"
      },
      "chapterApiConfig": {
        "request": { "url": "https://api.example.com/get_detail", "query": { "vod_id": "{source}" } },
        "roadEpisodesPath": "${'$'}.info.vod_play_url",
        "roadSeparator": "$${'$'}${'$'}", "episodeSeparator": "#", "fieldSeparator": "${'$'}"
      }
    }
    """

    @Test
    fun `parse api mode rule`() {
        val rules = UnlockRuleParser.parseList("[$ruleJson]")
        assertEquals(1, rules.size)
        val r = rules[0]
        assertTrue(r.usable)
        assertEquals("girigiri", r.name)
        assertEquals(2, r.api)
    }

    @Test
    fun `xpath rule is not usable`() {
        val r = UnlockRuleParser.parse(JSONObject("""{"api":"1","name":"age","baseUrl":"https://a"}"""))
        assertFalse(r!!.usable)
    }

    @Test
    fun `placeholder expansion`() {
        val r = UnlockRuleParser.parseList("[$ruleJson]")[0]
        val (url, q) = r.search.expand("芙莉莲", "123")
        assertEquals("https://api.example.com/get_list", url)
        assertEquals("芙莉莲", q["vod_name"])
    }

    // ---------- 极简 JSONPath ----------

    @Test
    fun `jsonpath array form`() {
        val root = JSONObject("""{"info":{"rows":[{"vod_name":"A"},{"vod_name":"B"}]}}""")
        val list = TinyJsonPath.pickArray(root, "$.info.rows[*]")
        assertEquals(2, list.size)
    }

    @Test
    fun `jsonpath scalar form`() {
        val root = JSONObject("""{"info":{"vod_play_url":"x#y"}}""")
        assertEquals("x#y", TinyJsonPath.pickValue(root, "$.info.vod_play_url"))
    }
}
