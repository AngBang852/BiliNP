package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.util.ProtoBridge
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ParseRequestPolicy` 的契约单测：全部断言都落在**上游判定行**对应的行为上
 * （`R0.java:30` 的区域表、`C0331p1.java:53-67` 的 URL 与参数、`:58` 的链接改写）。
 */
class ParseRequestPolicyTest {

    // —— 区域表（逐字对齐上游 R0.java:30） ——

    @Test
    fun `area table matches the upstream seven entries`() {
        assertEquals(7, ParseRequestPolicy.TYPE_MAP.size)
        assertEquals(ParseRequestPolicy.AreaType("cn", "陆(影)", ParseRequestPolicy.KIND_MOVIE), ParseRequestPolicy.areaTypeOf(931))
        assertEquals(ParseRequestPolicy.AreaType("hk", "港(影)", ParseRequestPolicy.KIND_MOVIE), ParseRequestPolicy.areaTypeOf(364364))
        assertEquals(ParseRequestPolicy.AreaType("tw", "台(影)", ParseRequestPolicy.KIND_MOVIE), ParseRequestPolicy.areaTypeOf(889464))
        assertEquals(ParseRequestPolicy.AreaType("th", "泰", ParseRequestPolicy.KIND_BANGUMI), ParseRequestPolicy.areaTypeOf(114))
        assertEquals(ParseRequestPolicy.AreaType("cn", "陆", ParseRequestPolicy.KIND_BANGUMI), ParseRequestPolicy.areaTypeOf(514))
        assertEquals(ParseRequestPolicy.AreaType("hk", "港", ParseRequestPolicy.KIND_BANGUMI), ParseRequestPolicy.areaTypeOf(1919))
        assertEquals(ParseRequestPolicy.AreaType("tw", "台", ParseRequestPolicy.KIND_BANGUMI), ParseRequestPolicy.areaTypeOf(810))
    }

    @Test
    fun `unknown types are not taken over`() {
        assertNull(ParseRequestPolicy.areaTypeOf(1))
        assertNull(ParseRequestPolicy.areaTypeOf(0))
        assertNull(ParseRequestPolicy.areaTypeOf(-1))
        assertNull(ParseRequestPolicy.areaTypeOf(Int.MAX_VALUE))
    }

    @Test
    fun `upstream type strings are the ones the server expects`() {
        assertEquals("7", ParseRequestPolicy.upstreamTypeOf(ParseRequestPolicy.KIND_BANGUMI))
        assertEquals("8", ParseRequestPolicy.upstreamTypeOf(ParseRequestPolicy.KIND_MOVIE))
        assertNull(ParseRequestPolicy.upstreamTypeOf("other"))
        assertNull(ParseRequestPolicy.upstreamTypeOf(null))
    }

    // —— 开关判定（R0.java:2679 的 search_area_* + :2656 的 hidden 前置） ——

    @Test
    fun `bangumi and movie switches gate their own kind only`() {
        assertTrue(ParseRequestPolicy.kindEnabled(ParseRequestPolicy.KIND_BANGUMI, true, false))
        assertFalse(ParseRequestPolicy.kindEnabled(ParseRequestPolicy.KIND_BANGUMI, false, true))
        assertTrue(ParseRequestPolicy.kindEnabled(ParseRequestPolicy.KIND_MOVIE, false, true))
        assertFalse(ParseRequestPolicy.kindEnabled(ParseRequestPolicy.KIND_MOVIE, true, false))
        assertFalse(ParseRequestPolicy.kindEnabled(null, true, true))
    }

    @Test
    fun `hidden switch is a precondition like upstream`() {
        val server = "https://example.com"
        assertTrue(ParseRequestPolicy.shouldHandle(114, true, false, true, server))
        assertFalse(ParseRequestPolicy.shouldHandle(114, true, false, false, server))
        assertFalse(ParseRequestPolicy.shouldHandle(114, false, false, true, server))
        assertFalse(ParseRequestPolicy.shouldHandle(114, true, false, true, null))
        assertFalse(ParseRequestPolicy.shouldHandle(114, true, false, true, "   "))
        assertFalse(ParseRequestPolicy.shouldHandle(999, true, true, true, server))
    }

    @Test
    fun `movie type only needs the movie switch`() {
        assertTrue(ParseRequestPolicy.shouldHandle(931, false, true, true, "https://a.example"))
        assertFalse(ParseRequestPolicy.shouldHandle(931, true, false, true, "https://a.example"))
    }

    // —— 服务器规范化 ——

    @Test
    fun `server normalization keeps only the authority`() {
        assertEquals("https://example.com", ParseRequestPolicy.baseOf("example.com"))
        assertEquals("https://example.com", ParseRequestPolicy.baseOf("https://example.com"))
        assertEquals("https://example.com", ParseRequestPolicy.baseOf("  https://example.com  "))
        assertEquals("https://example.com", ParseRequestPolicy.baseOf("https://example.com/"))
        assertEquals("https://example.com", ParseRequestPolicy.baseOf("https://example.com/api/v2?x=1#f"))
        assertEquals("https://example.com:8443", ParseRequestPolicy.baseOf("example.com:8443"))
        assertEquals("http://example.com", ParseRequestPolicy.baseOf("http://example.com"))
    }

    @Test
    fun `server normalization rejects junk`() {
        assertNull(ParseRequestPolicy.baseOf(null))
        assertNull(ParseRequestPolicy.baseOf(""))
        assertNull(ParseRequestPolicy.baseOf("   "))
        assertNull(ParseRequestPolicy.baseOf("ftp://example.com"))
        assertNull(ParseRequestPolicy.baseOf("https://exa mple.com"))
        assertNull(ParseRequestPolicy.baseOf("https://user@example.com"))
        assertNull(ParseRequestPolicy.baseOf("https://"))
        assertNull(ParseRequestPolicy.baseOf("localhost"))
    }

    // —— 搜索 URL（C0331p1.java:53-67 逐字契约） ——

    @Test
    fun `th url carries the bstar params and the intl path`() {
        val url = ParseRequestPolicy.searchUrl("example.com", "th", "7", listOf("keyword" to "abc"))
        assertEquals(
            "https://example.com/intl/gateway/v2/app/search/type" +
                "?keyword=abc&type=7&appkey=7d089525d3611b1c&build=1001310&mobi_app=bstar_a" +
                "&platform=android&s_locale=zh_SG&c_locale=zh_SG&sim_code=52004&lang=hans",
            url,
        )
    }

    @Test
    fun `other areas use the classic path with build and area`() {
        val url = ParseRequestPolicy.searchUrl("example.com", "hk", "8", listOf("keyword" to "abc"))
        assertEquals(
            "https://example.com/x/v2/search/type?keyword=abc&type=8&build=6400000&area=hk",
            url,
        )
    }

    @Test
    fun `url keeps the user scheme and port`() {
        val url = ParseRequestPolicy.searchUrl("http://example.com:8080", "tw", "7", emptyList())
        assertTrue(url!!.startsWith("http://example.com:8080/x/v2/search/type?"))
        assertTrue(url.contains("area=tw"))
    }

    @Test
    fun `url is null without a usable server`() {
        assertNull(ParseRequestPolicy.searchUrl(null, "hk", "8", emptyList()))
        assertNull(ParseRequestPolicy.searchUrl("", "hk", "8", emptyList()))
        assertNull(ParseRequestPolicy.searchUrl("localhost", "hk", "8", emptyList()))
    }

    @Test
    fun `extra params override originals with the same name`() {
        val query = ParseRequestPolicy.queryOf(
            listOf("type" to "999", "keyword" to "a b"),
            listOf("type" to "7"),
        )
        // 只断言「覆盖 + 编码」，不锁参数顺序：上游 `C0331p1.c` 也不依赖顺序，
        // 而顺序取决于内部用的 Map 实现（LinkedHashMap 保留首次插入位置）。
        val pairs = query.orEmpty().split("&").toSet()
        assertEquals(setOf("keyword=a+b", "type=7"), pairs)
        assertFalse(pairs.any { it.startsWith("type=999") })
    }

    @Test
    fun `empty values are dropped from the query`() {
        assertEquals("type=7", ParseRequestPolicy.queryOf(listOf("keyword" to ""), listOf("type" to "7")))
        assertNull(ParseRequestPolicy.queryOf(emptyList(), emptyList()))
    }

    @Test
    fun `query is rejected when it grows past the cap`() {
        val huge = "x".repeat(ParseRequestPolicy.MAX_QUERY_LEN + 10)
        assertNull(ParseRequestPolicy.queryOf(listOf("keyword" to huge), listOf("type" to "7")))
    }

    // —— 链接改写（C0331p1.java:58） ——

    @Test
    fun `bstar links are rewritten to the anime host`() {
        val body = """{"items":[{"uri":"bstar://bangumi/season/12345"}]}"""
        val out = ParseRequestPolicy.rewriteLinks(body)
        assertTrue(out!!.contains("https://bangumi.bilibili.com/anime/12345"))
        assertFalse(out.contains("bstar://"))
    }

    @Test
    fun `bodies without bstar links are returned untouched`() {
        val body = """{"items":[{"uri":"https://www.bilibili.com/video/BV1"}]}"""
        assertEquals(body, ParseRequestPolicy.rewriteLinks(body))
        assertNull(ParseRequestPolicy.rewriteLinks(null))
    }

    // —— 分页 ——

    @Test
    fun `page number is fixed at one and page size falls back to twenty`() {
        assertEquals("1", ParseRequestPolicy.pnOf())
        assertEquals("20", ParseRequestPolicy.psOf(null))
        assertEquals("20", ParseRequestPolicy.psOf(0))
        assertEquals("20", ParseRequestPolicy.psOf(101))
        assertEquals("20", ParseRequestPolicy.psOf(-5))
        assertEquals("30", ParseRequestPolicy.psOf(30))
    }

    // —— 摘要 ——

    @Test
    fun `summary distinguishes the four states`() {
        val off = ParseRequestPolicy.describe(false, false, true, emptyMap())
        val noHidden = ParseRequestPolicy.describe(true, false, false, mapOf("th" to "https://a.example"))
        val noServer = ParseRequestPolicy.describe(true, false, true, emptyMap())
        val ready = ParseRequestPolicy.describe(true, true, true, mapOf("th" to "https://a.example", "hk" to "https://b.example"))
        assertEquals("未开启", off)
        assertTrue(noHidden.contains("隐藏"))
        assertTrue(noServer.contains("解析服务器"))
        assertTrue(ready.contains("th"))
        assertTrue(ready.contains("hk"))
        assertNotEquals(noServer, ready)
        assertNotEquals(noHidden, noServer)
    }

    @Test
    fun `summary only lists areas usable for the enabled kinds`() {
        val bangumiOnly = ParseRequestPolicy.describe(true, false, true, mapOf("hk" to "https://a.example"))
        assertTrue(bangumiOnly.contains("hk"))
        val movieOnly = ParseRequestPolicy.describe(false, true, true, mapOf("hk" to "https://a.example"))
        assertTrue(movieOnly.contains("hk"))
        val none = ParseRequestPolicy.describe(true, false, true, mapOf("hk" to ""))
        assertTrue(none.contains("没有可用"))
    }

    // —— 常量稳定（防手滑改契约） ——

    @Test
    fun `contract constants stay stable`() {
        assertEquals(57, ParseRequestPolicy.SITE)
        assertEquals("/intl/gateway/v2/app/search/type", ParseRequestPolicy.SEARCH_PATH_TH)
        assertEquals("/x/v2/search/type", ParseRequestPolicy.SEARCH_PATH_DEFAULT)
        assertEquals("7d089525d3611b1c", ParseRequestPolicy.TH_APPKEY)
        assertEquals("1001310", ParseRequestPolicy.TH_BUILD)
        assertEquals("6400000", ParseRequestPolicy.DEFAULT_BUILD)
        assertEquals("bstar://bangumi/season/", ParseRequestPolicy.BSTAR_PREFIX)
        assertEquals("https://bangumi.bilibili.com/anime/", ParseRequestPolicy.BSTAR_REPLACEMENT)
        assertEquals(2, ParseRequestPolicy.ALL_SIGS.size)
        assertEquals(ParseRequestPolicy.ALL_SIGS.toSet().size, ParseRequestPolicy.ALL_SIGS.size)
        for (sig in ParseRequestPolicy.ALL_SIGS) assertTrue(sig.startsWith("roam."))
    }

    // —— playurl：A 区「解锁番剧限制 / 解除下载限速」的运行期契约（site58） ——

    @Test
    fun `snake of is the inverse of camelize for request getters`() {
        assertEquals("ep_id", ParseRequestPolicy.snakeOf("EpId"))
        assertEquals("avid", ParseRequestPolicy.snakeOf("Avid"))
        assertEquals("fnval", ParseRequestPolicy.snakeOf("Fnval"))
        assertEquals("fnver", ParseRequestPolicy.snakeOf("Fnver"))
        assertEquals("fourk", ParseRequestPolicy.snakeOf("Fourk"))
        assertEquals("", ParseRequestPolicy.snakeOf(""))
        // 派生 getter 的名字（XxxBytes）也是这条规则的结果，由 paramsOf 过滤
        assertEquals("ep_id_bytes", ParseRequestPolicy.snakeOf("EpIdBytes"))
    }

    private class FakeRequest {
        fun getEpId(): Long = 12345L
        fun getCid(): Long = 678L
        fun getQn(): Int = 80
        fun getFourk(): Int = 0
        fun getDownload(): Boolean = true
        fun getTeenagersMode(): Boolean = false
        fun getSpmid(): String = "spmid.value"
        fun getFromSpmid(): String = ""
        fun getEpIdBytes(): Any = "raw bytes"
        fun getEpIdList(): List<Any> = listOf("x")
        fun getSomeEnum(): Any = Any()
        fun getSomething(): Any? = null
        fun notAGetter(): Int = 1
    }

    @Test
    fun `params of keeps live request fields and drops defaults and derived getters`() {
        val params = ParseRequestPolicy.paramsOf(FakeRequest()).toMap()
        assertEquals("12345", params["ep_id"])
        assertEquals("678", params["cid"])
        assertEquals("80", params["qn"])
        assertEquals("1", params["download"])
        assertEquals("spmid.value", params["spmid"])
        assertFalse(params.containsKey("fourk"))          // 0 = 缺省，不带
        assertFalse(params.containsKey("teenagers_mode")) // false = 缺省，不带
        assertFalse(params.containsKey("from_spmid"))     // 空串，不带
        assertFalse(params.containsKey("ep_id_bytes"))    // 派生 getter
        assertFalse(params.containsKey("ep_id_list"))     // 派生 getter
        assertFalse(params.containsKey("some_enum"))      // 非标量，跳过
        assertFalse(params.containsKey("something"))      // null，跳过
        assertFalse(params.containsKey("not_a_getter"))
    }

    @Test
    fun `params of never exceeds the cap`() {
        val capped = ParseRequestPolicy.paramsOf(FakeRequest(), maxParams = 2)
        assertEquals(2, capped.size)
    }

    @Test
    fun `params of tolerates a null request`() {
        assertTrue(ParseRequestPolicy.paramsOf(null).isEmpty())
    }

    @Test
    fun `play url picks the intl path and extra params for th`() {
        val url = ParseRequestPolicy.playUrl(
            "https://th.example.com",
            "th",
            "key123",
            listOf("ep_id" to "42"),
        )!!
        assertTrue(url.startsWith("https://th.example.com/intl/gateway/v2/ogv/playurl?"))
        assertTrue(url.contains("ep_id=42"))
        assertTrue(url.contains("area=th"))
        assertTrue(url.contains("access_key=key123"))
        assertTrue(url.contains("appkey=7d089525d3611b1c"))
        assertTrue(url.contains("mobi_app=bstar_a"))
        assertTrue(url.contains("platform=android"))
    }

    @Test
    fun `play url picks the pgc path for other areas`() {
        val url = ParseRequestPolicy.playUrl("https://hk.example.com/", "hk", null, emptyList())!!
        assertTrue(url.startsWith("https://hk.example.com/pgc/player/api/playurl?"))
        assertTrue(url.contains("area=hk"))
        assertFalse(url.contains("access_key"))
        assertFalse(url.contains("mobi_app"))
        // 非泰区不加 build（上游只把原请求参数 + area + access_key 转发过去）
        assertFalse(url.contains("build="))
    }

    @Test
    fun `play url refuses a missing or unusable server`() {
        assertNull(ParseRequestPolicy.playUrl(null, "hk", "k", emptyList()))
        assertNull(ParseRequestPolicy.playUrl("", "hk", "k", emptyList()))
        assertNull(ParseRequestPolicy.playUrl("ftp://hk.example.com", "hk", "k", emptyList()))
        assertNull(ParseRequestPolicy.playUrl("$1", "hk", "k", emptyList()))
        assertNull(ParseRequestPolicy.playUrl("a b.example.com", "hk", "k", emptyList()))
        // 裸主机名是**接受**的（与 site57 搜索同一个 `baseOf`：`host`/`host:port` 都补齐 https）
        assertEquals(
            "https://hk.example.com/pgc/player/api/playurl?area=hk&access_key=k",
            ParseRequestPolicy.playUrl("hk.example.com", "hk", "k", emptyList()),
        )
    }

    @Test
    fun `routing needs a switch plus a server`() {
        assertTrue(ParseRequestPolicy.shouldRoute(true, false, false, "https://a.example"))
        assertTrue(ParseRequestPolicy.shouldRoute(false, true, true, "https://a.example"))
        assertFalse(ParseRequestPolicy.shouldRoute(false, true, false, "https://a.example"))
        assertFalse(ParseRequestPolicy.shouldRoute(false, false, true, "https://a.example"))
        assertFalse(ParseRequestPolicy.shouldRoute(true, false, false, null))
        assertFalse(ParseRequestPolicy.shouldRoute(true, false, false, " "))
    }

    @Test
    fun `old rest play url json is moved into the protobuf shape`() {
        val old = JSONObject(
            """
            {"dash":{"duration":12345,"minBufferTime":1.5,
             "video":[{"id":80,"baseUrl":"https://v.example/1.m4s",
                       "backupUrl":["https://v.example/1b.m4s"],"bandwidth":1000,
                       "codecid":7,"width":1920,"height":1080,"frameRate":"60/1","codecs":"avc1"},
                      {"id":64,"base_url":"https://v.example/2.m4s","bandwidth":500}],
             "audio":[{"id":30280,"baseUrl":"https://a.example/1.m4s","bandwidth":128}]}}
            """.trimIndent(),
        )
        val adapted = ParseRequestPolicy.adaptPlayUrlJson(old)!!
        val info = adapted.getJSONObject("video_info")
        val streams = info.getJSONArray("stream_list")
        assertEquals(2, streams.length())
        val first = streams.getJSONObject(0).getJSONObject("dash_video")
        assertEquals("https://v.example/1.m4s", first.getString("base_url"))
        assertEquals("https://v.example/1b.m4s", first.getJSONArray("backup_url").getString(0))
        assertEquals(1000L, first.getLong("bandwidth"))
        assertEquals(7L, first.getLong("codecid"))
        assertEquals(1920L, first.getLong("width"))
        assertEquals("60/1", first.getString("frame_rate"))
        assertEquals("avc1", first.getString("codecs"))
        // 下划线形态的 base_url 也认
        val second = streams.getJSONObject(1).getJSONObject("dash_video")
        assertEquals("https://v.example/2.m4s", second.getString("base_url"))
        // 音频进 dash_audio
        assertEquals("https://a.example/1.m4s", info.getJSONArray("dash_audio").getJSONObject(0).getString("base_url"))
        assertEquals(12345L, info.getLong("duration"))
        // 字段名按 camelize 规则能对上 7.4.0 的 setter
        assertEquals("VideoInfo", ProtoBridge.camelize("video_info"))
        assertEquals("StreamList", ProtoBridge.camelize("stream_list"))
        assertEquals("DashVideo", ProtoBridge.camelize("dash_video"))
        assertEquals("BaseUrl", ProtoBridge.camelize("base_url"))
    }

    @Test
    fun `a response that already speaks protobuf names is passed through`() {
        val modern = JSONObject("""{"video_info":{"duration":9}}""")
        assertSame(modern, ParseRequestPolicy.adaptPlayUrlJson(modern))
    }

    @Test
    fun `a response without any dash video is not adapted`() {
        assertNull(ParseRequestPolicy.adaptPlayUrlJson(null))
        assertNull(ParseRequestPolicy.adaptPlayUrlJson(JSONObject("""{"quality":80}""")))
        assertNull(ParseRequestPolicy.adaptPlayUrlJson(JSONObject("""{"dash":{"video":[]}}""")))
        assertNull(ParseRequestPolicy.adaptPlayUrlJson(JSONObject("""{"dash":{"video":[{"bandwidth":1}]}}""")))
        // 兜底：裸 data（没有 data 包装）也能被搬移
        val bare = ParseRequestPolicy.adaptPlayUrlJson(JSONObject("""{"dash":{"video":[{"baseUrl":"https://x/y.m4s"}]}}"""))
        assertEquals("https://x/y.m4s", bare!!.getJSONObject("video_info").getJSONArray("stream_list").getJSONObject(0).getJSONObject("dash_video").getString("base_url"))
    }

    @Test
    fun `playurl contract constants stay stable`() {
        assertEquals("/intl/gateway/v2/ogv/playurl", ParseRequestPolicy.PLAYURL_PATH_TH)
        assertEquals("/pgc/player/api/playurl", ParseRequestPolicy.PLAYURL_PATH_DEFAULT)
        assertEquals("area", ParseRequestPolicy.PARAM_AREA)
        assertEquals("access_key", ParseRequestPolicy.PARAM_ACCESS_KEY)
        assertEquals(40, ParseRequestPolicy.MAX_PARAMS)
    }
}
