package com.bilipnp.app.feature.unlock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「解析线路」简化格式的解析校验（2026-11-06）。
 *
 * 用户要求：一条线路只填**名称 + 接口地址**（`{"name":"乐子","base":"https://…/api.php/provide/vod/"}`），
 * 内部由 [UnlockRuleParser.macCmsRule] 补全成 MacCMS 规则。这组测试锁住三件事：
 * 1. 简化格式能被 [UnlockRuleParser.parseList] 直接吃下且可用；
 * 2. 地址归一化（只填域名 / 只填站点 / 填完整接口）都能得到同一个请求地址；
 * 3. `api=1` 的 XPath 老规则**不会**被误补全成可用（回归 UnlockMatchTest 的既有断言）。
 */
class UnlockLineFormatTest {

    private val dollar = 36.toChar().toString()

    @Test
    fun `simplified line parses into usable maccms rule`() {
        val text = """[{"name":"乐子","base":"https://cj.lziapi.com/api.php/provide/vod/"}]"""
        val rules = UnlockRuleParser.parseList(text)
        assertEquals(1, rules.size)
        val r = rules[0]
        assertTrue("简化格式应可用", r.usable)
        assertTrue("应标记为线路格式", r.fromLine)
        assertEquals(2, r.api)
        assertEquals("乐子", r.name)
        // 搜索 / 详情两个请求都要落在用户填的接口上
        assertEquals("https://cj.lziapi.com/api.php/provide/vod/", r.search.url)
        assertEquals("https://cj.lziapi.com/api.php/provide/vod/", r.detail.url)
        assertEquals("list", r.search.query["ac"])
        assertEquals("{keyword}", r.search.query["wd"])
        assertEquals("detail", r.detail.query["ac"])
        assertEquals("{source}", r.detail.query["ids"])
    }

    @Test
    fun `json paths and separators match builtin shape`() {
        val r = UnlockRuleParser.macCmsRule("x", "0", "https://a.com/api.php/provide/vod/")
        assertEquals("${dollar}.list[*]", r.searchListPath)
        assertEquals("${dollar}.vod_name", r.searchNamePath)
        assertEquals("${dollar}.vod_id", r.searchSourcePath)
        assertEquals("${dollar}.list[0].vod_play_url", r.roadEpisodesPath)
        assertEquals(dollar + dollar + dollar, r.roadSeparator)
        assertEquals("#", r.episodeSeparator)
        assertEquals(dollar, r.fieldSeparator)
    }

    @Test
    fun `address normalization covers the three common inputs`() {
        val full = "https://cj.lziapi.com/api.php/provide/vod/"
        assertEquals(full, UnlockRuleParser.normalizeApiUrl(full))
        // 只填站点：补 api.php/provide/vod/
        assertEquals(full, UnlockRuleParser.normalizeApiUrl("https://cj.lziapi.com"))
        // 只填域名：补协议头 + 接口路径
        assertEquals(full, UnlockRuleParser.normalizeApiUrl("cj.lziapi.com"))
        // 已经是别的 MacCMS 前缀（inc/apijson.php）时原样保留
        val other = "https://api.1080zyku.com/inc/apijson.php/provide/vod/"
        assertEquals(other, UnlockRuleParser.normalizeApiUrl(other))
    }

    @Test
    fun `xpath rule with api 1 is still unusable`() {
        val r = UnlockRuleParser.parse(
            org.json.JSONObject("""{"api":"1","name":"age","baseUrl":"https://a"}"""),
        )
        assertFalse(r!!.usable)
    }
}
