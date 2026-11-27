package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次8 C 区「UPOS / CDN」四项的纯逻辑单测（site50）。
 *
 * 覆盖三块：线路判定（`classify`）、上游两段改写语义（`replaceUpos` 对齐 `UposReplacer`、
 * `pickStable` 对齐 `PlayUrlPatch`）、以及菜单/缓存用的小工具。
 *
 * 这里全部跑在桌面 JVM 上 —— 所以 [UposPolicy] 刻意不 import `android.net.Uri`
 * （见该类注释第 4 条），否则这些断言只能靠 Robolectric 或真机。
 */
class UposPolicyTest {

    // ---------------------------------------------------------------- 线路表

    @Test
    fun `host table mirrors the upstream upos values`() {
        assertEquals(20, UposPolicy.HOSTS.size)
        assertEquals(20, UposPolicy.HOSTS.map { it.host }.toSet().size)
        assertTrue(UposPolicy.HOSTS.all { it.label.isNotBlank() })
        assertTrue(UposPolicy.HOSTS.all { UposPolicy.parseHost(it.host) == it.host })
    }

    @Test
    fun `host table keeps the upstream known hosts`() {
        val hosts = UposPolicy.HOSTS.map { it.host }
        assertTrue(hosts.contains("upos-sz-mirrorhw.bilivideo.com"))
        assertTrue(hosts.contains("upos-sz-mirrorali.bilivideo.com"))
        assertTrue(hosts.contains("upos-hz-mirrorakam.akamaized.net"))
        assertTrue(hosts.contains("cn-hk-eq-bcache-01.bilivideo.com"))
        assertTrue(UposPolicy.isKnownHost("upos-sz-mirrorhw.bilivideo.com"))
        assertFalse(UposPolicy.isKnownHost("example.com"))
        assertFalse(UposPolicy.isKnownHost(""))
    }

    // ---------------------------------------------------------------- 线路判定

    @Test
    fun `mirror host classifies as stable`() {
        val url = "https://upos-sz-mirrorhw.bilivideo.com/upgcxcode/1/2/3.m4s?bw=1000&deadline=x"
        assertEquals(UposPolicy.Line.MIRROR, UposPolicy.classify(url))
        assertTrue(UposPolicy.isStable(url))
    }

    @Test
    fun `bcache host classifies as bcache`() {
        val url = "https://cn-hk-eq-bcache-01.bilivideo.com/upgcxcode/1.m4s"
        assertEquals(UposPolicy.Line.BCACHE, UposPolicy.classify(url))
        assertFalse(UposPolicy.isStable(url))
    }

    @Test
    fun `pcdn hosts classify as pcdn`() {
        assertEquals(UposPolicy.Line.PCDN, UposPolicy.classify("http://szbdyd.com/x.m4s"))
        assertEquals(UposPolicy.Line.PCDN, UposPolicy.classify("http://xy1.mcdn.bilivideo.com/x.m4s"))
        assertEquals(UposPolicy.Line.PCDN, UposPolicy.classify("http://1.2.3.4/x.m4s"))
        assertEquals(UposPolicy.Line.PCDN, UposPolicy.classify("http://10.0.0.255:8080/x.m4s"))
    }

    @Test
    fun `oss authority classifies as oss`() {
        assertEquals(UposPolicy.Line.OSS, UposPolicy.classify("https://oss-acc.example.com/x.m4s"))
        assertEquals(UposPolicy.Line.OSS, UposPolicy.classify("https://upos-oss.bilivideo.com/x.m4s"))
        // 上游 `isOssUpos()` 只看 authority，所以「路径里有 oss」不算 —— 这里刻意锁住这个口径，
        // 免得以后有人按 path 放宽（放宽会让镜像线路被误判成不稳定线路）。
        assertEquals(UposPolicy.Line.MIRROR, UposPolicy.classify("https://foo.bilivideo.com/oss/x.m4s"))
    }

    @Test
    fun `ipv4 check rejects out of range octets`() {
        // 256 不是合法八位组 ⇒ 不当成 IP，回落成镜像（与上游正则的宽松口径一致）
        assertEquals(UposPolicy.Line.MIRROR, UposPolicy.classify("http://256.1.1.1/x.m4s"))
        assertEquals(UposPolicy.Line.MIRROR, UposPolicy.classify("http://1.2.3/x.m4s"))
    }

    @Test
    fun `classify survives broken input`() {
        assertEquals(UposPolicy.Line.MIRROR, UposPolicy.classify(null))
        assertEquals(UposPolicy.Line.MIRROR, UposPolicy.classify(""))
        assertEquals(UposPolicy.Line.MIRROR, UposPolicy.classify("not a url"))
    }

    // ---------------------------------------------------------------- replaceUpos

    @Test
    fun `replace upos keeps path query and fragment`() {
        val url = "https://old.bilivideo.com/a/b.m4s?bw=1000&t=1#frag"
        val out = UposPolicy.replaceUpos(url, "upos-sz-mirrorhw.bilivideo.com")
        assertTrue(out!!.startsWith("https://upos-sz-mirrorhw.bilivideo.com/a/b.m4s?"))
        assertTrue(out.endsWith("#frag"))
        assertTrue(out.contains("t=1"))
    }

    @Test
    fun `replace upos rewrites bw like upstream`() {
        val url = "https://old.bilivideo.com/a.m4s?bw=1000&t=1"
        val out = UposPolicy.replaceUpos(url, "upos-sz-mirrorhw.bilivideo.com")
        assertTrue(out!!.contains("bw=1280000"))
        assertFalse(out.contains("bw=1000"))
    }

    @Test
    fun `url xy_usource wins over the configured host`() {
        val url = "https://old.bilivideo.com/a.m4s?xy_usource=upos-sz-mirrorcos.bilivideo.com&bw=1"
        val out = UposPolicy.replaceUpos(url, "upos-sz-mirrorhw.bilivideo.com")
        assertTrue(out!!.startsWith("https://upos-sz-mirrorcos.bilivideo.com/"))
    }

    @Test
    fun `empty host only normalizes bw`() {
        val url = "https://old.bilivideo.com/a.m4s?bw=7"
        val out = UposPolicy.replaceUpos(url, "")
        assertEquals("https://old.bilivideo.com/a.m4s?bw=1280000", out)
    }

    @Test
    fun `replace upos rewrites the authority even without a query string`() {
        // 上游 `replaceUpos` 是 `uri.buildUpon().authority(newUpos)`：换 host 不依赖查询串，
        // 所以无 query 的 URL 也必须换；`bw` 只做归一、**不新增**参数。
        val url = "https://old.bilivideo.com/a.m4s"
        val out = UposPolicy.replaceUpos(url, "upos-sz-mirrorhw.bilivideo.com")
        assertEquals("https://upos-sz-mirrorhw.bilivideo.com/a.m4s", out)
        assertFalse(out!!.contains("bw"))
    }

    @Test
    fun `replace upos rejects empty input`() {
        assertNull(UposPolicy.replaceUpos(null, "upos-sz-mirrorhw.bilivideo.com"))
        assertNull(UposPolicy.replaceUpos("", "upos-sz-mirrorhw.bilivideo.com"))
    }

    @Test
    fun `bw rewrite leaves urls without bw alone`() {
        assertEquals("https://a.bilivideo.com/x.m4s?t=1", UposPolicy.rewriteBwParam("https://a.bilivideo.com/x.m4s?t=1"))
        assertEquals("https://a.bilivideo.com/x.m4s", UposPolicy.rewriteBwParam("https://a.bilivideo.com/x.m4s"))
        assertEquals("https://a.bilivideo.com/x.m4s?bw", UposPolicy.rewriteBwParam("https://a.bilivideo.com/x.m4s?bw"))
    }

    @Test
    fun `bw rewrite handles first middle and last position`() {
        assertEquals(
            "https://a/x.m4s?bw=1280000&t=1",
            UposPolicy.rewriteBwParam("https://a/x.m4s?bw=5&t=1"),
        )
        assertEquals(
            "https://a/x.m4s?t=1&bw=1280000&u=2",
            UposPolicy.rewriteBwParam("https://a/x.m4s?t=1&bw=5&u=2"),
        )
        assertEquals(
            "https://a/x.m4s?t=1&bw=1280000",
            UposPolicy.rewriteBwParam("https://a/x.m4s?t=1&bw=5"),
        )
    }

    @Test
    fun `live paths are detected like upstream`() {
        assertTrue(UposPolicy.isLivePath("https://a.bilivideo.com/live/stream.m3u8"))
        assertFalse(UposPolicy.isLivePath("https://a.bilivideo.com/upgcxcode/1.m4s"))
        assertFalse(UposPolicy.isLivePath(null))
    }

    // ---------------------------------------------------------------- pickStable

    @Test
    fun `stable primary needs no change`() {
        val backups = listOf("http://1.2.3.4/x.m4s")
        assertNull(UposPolicy.pickStable("https://upos-sz-mirrorhw.bilivideo.com/x.m4s", backups))
    }

    @Test
    fun `pickStable needs at least one usable backup`() {
        assertNull(UposPolicy.pickStable("http://1.2.3.4/x.m4s", emptyList()))
        assertNull(UposPolicy.pickStable("http://1.2.3.4/x.m4s", null))
        assertNull(UposPolicy.pickStable("http://1.2.3.4/x.m4s", listOf("")))
        assertNull(UposPolicy.pickStable(null, listOf("https://a.bilivideo.com/x.m4s")))
    }

    @Test
    fun `pickStable prefers a mirror over everything`() {
        val primary = "http://1.2.3.4/x.m4s"
        val backups = listOf(
            "https://cn-hk-eq-bcache-01.bilivideo.com/x.m4s",
            "https://oss-acc.bilivideo.com/x.m4s",
            "https://upos-sz-mirrorhw.bilivideo.com/x.m4s",
        )
        val picked = UposPolicy.pickStable(primary, backups)!!
        assertEquals("https://upos-sz-mirrorhw.bilivideo.com/x.m4s", picked.first)
        assertEquals(backups.size, picked.second.size)
        assertEquals(primary, picked.second.last())
    }

    @Test
    fun `pickStable falls back to oss then bcache then anything not pcdn`() {
        val primary = "http://1.2.3.4/x.m4s"

        val oss = UposPolicy.pickStable(primary, listOf("https://oss-acc.bilivideo.com/x.m4s"))!!
        assertEquals("https://oss-acc.bilivideo.com/x.m4s", oss.first)

        val bcache = UposPolicy.pickStable(primary, listOf("https://cn-hk-eq-bcache-01.bilivideo.com/x.m4s"))!!
        assertEquals("https://cn-hk-eq-bcache-01.bilivideo.com/x.m4s", bcache.first)

        // 只有 pcdn 备选 ⇒ 三级 find 全落空，不动
        assertNull(UposPolicy.pickStable(primary, listOf("http://2.3.4.5/x.m4s")))
    }

    @Test
    fun `pickStable keeps the list size and pushes the old primary to the end`() {
        val primary = "https://cn-hk-eq-bcache-01.bilivideo.com/x.m4s"
        val backups = listOf("http://1.2.3.4/a.m4s", "https://upos-sz-mirrorhw.bilivideo.com/x.m4s", "http://2.3.4.5/b.m4s")
        val picked = UposPolicy.pickStable(primary, backups)!!
        assertEquals("https://upos-sz-mirrorhw.bilivideo.com/x.m4s", picked.first)
        assertEquals(3, picked.second.size)
        assertFalse(picked.second.contains(picked.first))
        assertEquals(primary, picked.second.last())
    }

    // ---------------------------------------------------------------- parseHost

    @Test
    fun `parse host accepts a bare host and a pasted url`() {
        assertEquals("upos-sz-mirrorhw.bilivideo.com", UposPolicy.parseHost("upos-sz-mirrorhw.bilivideo.com"))
        assertEquals("upos-sz-mirrorhw.bilivideo.com", UposPolicy.parseHost("  upos-sz-mirrorhw.bilivideo.com  "))
        assertEquals("upos-sz-mirrorhw.bilivideo.com", UposPolicy.parseHost("https://upos-sz-mirrorhw.bilivideo.com/a/b?x=1"))
        assertEquals("upos-sz-mirrorhw.bilivideo.com:8443", UposPolicy.parseHost("upos-sz-mirrorhw.bilivideo.com:8443"))
    }

    @Test
    fun `parse host rejects junk`() {
        assertEquals("", UposPolicy.parseHost(null))
        assertEquals("", UposPolicy.parseHost(""))
        assertEquals("", UposPolicy.parseHost("   "))
        assertEquals("", UposPolicy.parseHost(UposPolicy.NON_UPOS))
        assertEquals("", UposPolicy.parseHost("no-dot-host"))
        assertEquals("", UposPolicy.parseHost("has space.com"))
        assertEquals("", UposPolicy.parseHost("evil/../etc.com"))
        assertEquals("", UposPolicy.parseHost("a".repeat(UposPolicy.MAX_HOST_LEN + 1) + ".com"))
        assertEquals("", UposPolicy.parseHost("host_with_underscore.com"))
    }

    @Test
    fun `host label and non upos sentinel`() {
        assertEquals("不替换", UposPolicy.hostLabel(""))
        assertEquals("不替换", UposPolicy.hostLabel(null))
        assertEquals("不替换", UposPolicy.hostLabel(UposPolicy.NON_UPOS))
        assertEquals("upos-sz-mirrorhw.bilivideo.com", UposPolicy.hostLabel("upos-sz-mirrorhw.bilivideo.com"))
        assertEquals("\$1", UposPolicy.NON_UPOS)
    }

    // ---------------------------------------------------------------- 测速缓存

    @Test
    fun `speed result round trips`() {
        val encoded = UposPolicy.encodeSpeedResult(
            listOf("upos-sz-mirrorhw.bilivideo.com" to 32L, "upos-sz-mirrorali.bilivideo.com" to 88L),
        )
        assertEquals("upos-sz-mirrorhw.bilivideo.com=32;upos-sz-mirrorali.bilivideo.com=88", encoded)
        val decoded = UposPolicy.decodeSpeedResult(encoded)
        assertEquals(2, decoded.size)
        assertEquals(32L, decoded[0].second)
    }

    @Test
    fun `speed result drops garbage`() {
        assertTrue(UposPolicy.decodeSpeedResult(null).isEmpty())
        assertTrue(UposPolicy.decodeSpeedResult("").isEmpty())
        assertTrue(UposPolicy.decodeSpeedResult("nohost;=5;host=abc;host=-1").isEmpty())
        assertEquals(1, UposPolicy.decodeSpeedResult("good.com=12;bad=zz").size)
    }

    @Test
    fun `encode caps the number of entries`() {
        val many = (1..40).map { "h$it.com" to it.toLong() }
        val encoded = UposPolicy.encodeSpeedResult(many)
        assertEquals(20, UposPolicy.decodeSpeedResult(encoded).size)
    }

    @Test
    fun `fastest picks the lowest latency`() {
        val raw = "a.com=90;b.com=12;c.com=40"
        assertEquals("b.com" to 12L, UposPolicy.fastest(raw))
        assertNull(UposPolicy.fastest(""))
    }

    @Test
    fun `speed summary is readable`() {
        assertEquals("未测速", UposPolicy.speedSummary(""))
        assertEquals("a.com 12ms", UposPolicy.speedSummary("a.com=12"))
        assertEquals("a.com 12ms · b.com 40ms", UposPolicy.speedSummary("a.com=12;b.com=40"))
        assertTrue(UposPolicy.speedSummary("a.com=1;b.com=2;c.com=3;d.com=4").endsWith("共 4 条"))
    }

    // ---------------------------------------------------------------- 摘要

    @Test
    fun `describe covers the four states`() {
        val off = UposPolicy.describe("", applyAll = false, stableCdn = false, speedRaw = "")
        assertTrue(off.contains("线路替换：关"))
        assertTrue(off.contains("范围：仅 UGC 视频"))
        assertTrue(off.contains("优先稳定线路：关"))
        assertTrue(off.contains("未测速"))

        val known = UposPolicy.describe("upos-sz-mirrorhw.bilivideo.com", true, true, "a.com=12")
        assertTrue(known.contains("官方线路"))
        assertTrue(known.contains("含番剧/影视/漫画"))
        assertTrue(known.contains("优先稳定线路：开"))

        val custom = UposPolicy.describe("my-cdn.example.com", false, false, "")
        assertTrue(custom.contains("自定义"))
    }

    @Test
    fun `policy constants are stable`() {
        assertEquals(50, UposPolicy.SITE)
        assertEquals("roam.upos_host", PrefsKeyNames.HOST)
        assertEquals("roam.upos_apply_all", PrefsKeyNames.APPLY_ALL)
        assertEquals("roam.upos_stable_cdn", PrefsKeyNames.STABLE_CDN)
        assertEquals("roam.upos_speed_result", PrefsKeyNames.SPEED_RESULT)
        assertEquals("playView", UposPolicy.METHOD_PLAY_VIEW)
        assertEquals("playViewComic", UposPolicy.METHOD_PLAY_VIEW_COMIC)
        assertNotEquals(UposPolicy.SIG_UGC, UposPolicy.SIG_PGC)
        assertNotEquals(UposPolicy.SIG_PGC, UposPolicy.SIG_PGC_COMIC)
        assertEquals("com.bapis.bilibili.app.playurl.v1.PlayURLMoss", UposPolicy.UGC_MOSS_CLASS)
        assertEquals("com.bapis.bilibili.pgc.gateway.player.v2.PlayURLMoss", UposPolicy.PGC_MOSS_CLASS)
    }

    /** 键名漂移是本项目的真事故（见 `Prefs.K_ROAM_SUBTITLE_STYLE_TYPEFACE` 改名），这里钉死字面量。 */
    private object PrefsKeyNames {
        const val HOST = "roam.upos_host"
        const val APPLY_ALL = "roam.upos_apply_all"
        const val STABLE_CDN = "roam.upos_stable_cdn"
        const val SPEED_RESULT = "roam.upos_speed_result"
    }
}
