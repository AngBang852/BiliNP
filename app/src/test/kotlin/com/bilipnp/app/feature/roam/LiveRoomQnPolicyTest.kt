package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次21「默认原画」（直播）判据层单测。
 *
 * 纪律：这里只断言**纯函数**与**锚点常量**；JSON 手术（`org.json`）与反射签名（`LibBili`）
 * 在运行期才有，不进单测 —— 但常量与比较器逐条钉住，防止后人照抄上游踩空。
 */
class LiveRoomQnPolicyTest {

    @Test
    fun `anchor constants are literal`() {
        assertEquals(111, LiveRoomQnPolicy.SITE)
        assertEquals("/xlive/app-room/v2/index/getRoomPlayInfo", LiveRoomQnPolicy.API_PATH)
        assertEquals("10000", LiveRoomQnPolicy.TARGET_QN)
        assertEquals("qn", LiveRoomQnPolicy.PARAM_QN)
        assertEquals("roam.live.max_qn", LiveRoomQnPolicy.KEY)
        assertEquals("hevc", LiveRoomQnPolicy.CODEC_HEVC)
        assertTrue(LiveRoomQnPolicy.SIG.contains("getRoomPlayInfo"))
        assertTrue(LiveRoomQnPolicy.SIG.contains("best codec"))
        assertEquals(listOf(Prefs.K_ROAM_LIVE_MAX_QN), LiveRoomQnPolicy.KEYS)
        assertEquals("com.bilibili.nativelibrary.LibBili", AppSigner.LIB_BILI)
    }

    @Test
    fun `room play info is matched by path not by whole url`() {
        val url = "https://api.live.bilibili.com" + LiveRoomQnPolicy.API_PATH + "?room_id=1&qn=0"
        assertTrue(LiveRoomQnPolicy.isRoomPlayInfo(url))
        // 只有路径参与判定：query 里出现同名字符串不算命中
        assertFalse(LiveRoomQnPolicy.isRoomPlayInfo("https://api.live.bilibili.com/x/other?u=${LiveRoomQnPolicy.API_PATH}"))
        assertFalse(LiveRoomQnPolicy.isRoomPlayInfo("https://api.live.bilibili.com/xlive/app-room/v2/index/getOtherPlayInfo?qn=0"))
        // 子串语义：路径里带完整 API_PATH 后缀的仍在命中范围（与模块其它路径判定同一纪律）
        assertTrue(LiveRoomQnPolicy.isRoomPlayInfo("https://api.live.bilibili.com${LiveRoomQnPolicy.API_PATH}/v2?qn=0"))
        assertFalse(LiveRoomQnPolicy.isRoomPlayInfo(null))
    }

    @Test
    fun `path and query split ignores fragment`() {
        val url = "https://a.b/c/d?qn=0&room_id=7#frag"
        assertEquals("https://a.b/c/d", LiveRoomQnPolicy.pathOf(url))
        assertEquals("qn=0&room_id=7", LiveRoomQnPolicy.queryOf(url))
        assertEquals("", LiveRoomQnPolicy.queryOf("https://a.b/c/d"))
        assertEquals("https://a.b/c/d", LiveRoomQnPolicy.pathOf("https://a.b/c/d"))
    }

    @Test
    fun `param lookup is raw and order preserving`() {
        val q = "room_id=7&qn=0&qn=80"
        assertEquals("0", LiveRoomQnPolicy.paramOrNull(q, "qn"))
        assertEquals("7", LiveRoomQnPolicy.paramOrNull(q, "room_id"))
        assertNull(LiveRoomQnPolicy.paramOrNull(q, "absent"))
        assertNull(LiveRoomQnPolicy.paramOrNull("", "qn"))
        // 没有 '=' 的片段视为空值，不当成缺失
        assertEquals("", LiveRoomQnPolicy.paramOrNull("flag&qn=1", "flag"))
    }

    @Test
    fun `only missing or zero qn needs raising`() {
        assertTrue(LiveRoomQnPolicy.needsRaise(null))
        assertTrue(LiveRoomQnPolicy.needsRaise(""))
        assertTrue(LiveRoomQnPolicy.needsRaise("0"))
        assertFalse(LiveRoomQnPolicy.needsRaise("80"))
        assertFalse(LiveRoomQnPolicy.needsRaise("10000"))
    }

    @Test
    fun `resign params drop ts and sign then force qn`() {
        val raw = "appkey=abc&ts=1700000000&sign=deadbeef&qn=80&room_id=7"
        val params = LiveRoomQnPolicy.resignParams(raw)
        assertEquals("10000", params["qn"])
        assertEquals("7", params["room_id"])
        assertEquals("abc", params["appkey"])
        assertFalse(params.containsKey("ts"))
        assertFalse(params.containsKey("sign"))
        // 原表不被污染
        assertEquals("80", LiveRoomQnPolicy.paramOrNull(raw, "qn"))
    }

    @Test
    fun `signed url keeps scheme host path and rejects blank query`() {
        val url = "https://api.live.bilibili.com" + LiveRoomQnPolicy.API_PATH + "?qn=0"
        assertEquals(
            "https://api.live.bilibili.com" + LiveRoomQnPolicy.API_PATH + "?qn=10000&sign=x",
            LiveRoomQnPolicy.signedUrl(url, "qn=10000&sign=x"),
        )
        assertNull(LiveRoomQnPolicy.signedUrl(url, ""))
        assertNull(LiveRoomQnPolicy.signedUrl(url, "   "))
    }

    @Test
    fun `best codec prefers more accept qn then smaller delta then non hevc`() {
        // ① accept_qn 条数多者胜，即便差值更大
        assertEquals(
            1,
            LiveRoomQnPolicy.bestCodecIndex(
                acceptCounts = listOf(1, 3),
                deltas = listOf(0, 5000),
                codecNames = listOf("avc", "hevc"),
            ),
        )
        // ② 条数相同时差值小者胜
        assertEquals(
            0,
            LiveRoomQnPolicy.bestCodecIndex(
                acceptCounts = listOf(2, 2),
                deltas = listOf(0, 1),
                codecNames = listOf("hevc", "avc"),
            ),
        )
        // ③ 两条都一样时非 hevc 胜（hevc 排最后）
        assertEquals(
            0,
            LiveRoomQnPolicy.bestCodecIndex(
                acceptCounts = listOf(2, 2),
                deltas = listOf(0, 0),
                codecNames = listOf("avc", "hevc"),
            ),
        )
        assertEquals(
            1,
            LiveRoomQnPolicy.bestCodecIndex(
                acceptCounts = listOf(2, 2),
                deltas = listOf(0, 0),
                codecNames = listOf("hevc", "avc"),
            ),
        )
        // ④ 空表 / 三表取最短
        assertEquals(-1, LiveRoomQnPolicy.bestCodecIndex(emptyList(), emptyList(), emptyList()))
        assertEquals(0, LiveRoomQnPolicy.bestCodecIndex(listOf(1), listOf(0), listOf("avc", "hevc")))
    }

    @Test
    fun `describe and version note spell out differences`() {
        assertEquals("off", LiveRoomQnPolicy.describe(false))
        assertEquals("qn=10000 + best codec", LiveRoomQnPolicy.describe(true))
        val note = LiveRoomQnPolicy.versionNote()
        assertNotNull(note)
        listOf(
            LiveRoomQnPolicy.API_PATH,
            "LibBili#signQuery",
            "accept_qn",
            "hevc",
            "半装",
        ).forEach { assertTrue("versionNote 缺 $it", note.contains(it)) }
    }

    @Test
    fun `prefs key is whitelisted and defaults to false`() {
        assertTrue(Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_LIVE_MAX_QN))
        assertTrue(Prefs.K_ROAM_LIVE_MAX_QN.startsWith("roam.live."))
        assertEquals(false, defaults()[Prefs.K_ROAM_LIVE_MAX_QN])
        assertTrue("DEFAULTS 规模异常", defaults().size > 150)
    }

    private fun defaults(): Map<String, Any> {
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return field.get(Prefs) as Map<String, Any>
    }
}
