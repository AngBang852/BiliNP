package com.bilipnp.app.feature.unlock

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 本地代理路由解析的回归测试（审核报告 M-1）。
 *
 * 这层是换源播放唯一的安全边界（token 门禁）也是唯一的路由入口：
 * 它错一处，症状都只是"黑屏"，所以必须由测试钉住而不是靠真机试。
 */
class ProxyRouteParserTest {

    private val token = "0123456789abcdef0123456789abcdef"

    // ---------------- 播放页 / 脚本 ----------------

    @Test
    fun `player page is matched with and without query`() {
        assertEquals(ProxyRoute.Player, ProxyRouteParser.parse("/$token/p", token))
        // ★ 关键回归：查询串若参与 split('/')，第二段会变成 `p?url=…`，永远匹配不到 "p"
        assertEquals(
            ProxyRoute.Player,
            ProxyRouteParser.parse("/$token/p?url=https%3A%2F%2Fexample.com%2Fa.m3u8&title=x", token),
        )
    }

    @Test
    fun `hls script accepts both relative and legacy names`() {
        assertEquals(ProxyRoute.HlsJs, ProxyRouteParser.parse("/$token/hls.js", token))
        assertEquals(ProxyRoute.HlsJs, ProxyRouteParser.parse("/$token/hls.min.js", token))
    }

    // ---------------- 媒体条目 ----------------

    @Test
    fun `media routes parse the id and ignore the extension`() {
        assertEquals(ProxyRoute.Media(7), ProxyRouteParser.parse("/$token/m/7.m3u8", token))
        assertEquals(ProxyRoute.Media(12), ProxyRouteParser.parse("/$token/s/12", token))
        assertEquals(ProxyRoute.Media(12), ProxyRouteParser.parse("/$token/s/12.ts", token))
        assertEquals(ProxyRoute.Media(3), ProxyRouteParser.parse("/$token/t/3.ts", token))
        assertEquals(ProxyRoute.Media(99), ProxyRouteParser.parse("/$token/m/99", token))
    }

    // ---------------- 不匹配 ----------------

    @Test
    fun `wrong token never matches`() {
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/deadbeef/m/1.m3u8", token))
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/$token" + "0/m/1.m3u8", token))
        // 大小写不同也算不同 token
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/${token.uppercase()}/p", token))
    }

    @Test
    fun `empty token never matches anything`() {
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/p", ""))
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("//p", ""))
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/x/p", ""))
    }

    @Test
    fun `tokenless legacy routes are rejected`() {
        // 旧路由：这正是 M-1 要堵掉的形态
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/m/1.m3u8", token))
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/s/1", token))
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/p", token))
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/hls.js", token))
    }

    @Test
    fun `ids that cannot exist are rejected`() {
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/$token/m/0.m3u8", token))
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/$token/m/-1.m3u8", token))
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/$token/m/abc.m3u8", token))
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/$token/m/", token))
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/$token/m", token))
    }

    @Test
    fun `unknown routes and malformed paths are rejected`() {
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("", token))
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/", token))
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/$token", token))
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/$token/", token))
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/$token/x/1", token))
        assertEquals(ProxyRoute.NotFound, ProxyRouteParser.parse("/$token/player.html", token))
    }

    @Test
    fun `query and fragment are stripped before routing`() {
        assertEquals(ProxyRoute.Media(5), ProxyRouteParser.parse("/$token/s/5.ts?x=1", token))
        assertEquals(ProxyRoute.Media(5), ProxyRouteParser.parse("/$token/s/5.ts#frag", token))
    }
}
