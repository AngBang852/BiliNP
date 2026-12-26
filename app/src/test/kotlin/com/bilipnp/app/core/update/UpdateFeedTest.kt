package com.bilipnp.app.core.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `UpdateFeed` 的回归测试（2026-12-17）。
 *
 * 「检查更新」的失败几乎都发生在**数据**这一侧：清单被缓存成旧格式、versionCode 写成字符串、
 * 下载链接被镜像替换成 http、changes 里混进一个两万字的句子。这些都不需要设备、不需要网络，
 * 用纯函数直接钉住；`UpdateCenter` 那边只剩下取字节与存结论。
 */
class UpdateFeedTest {

    private fun feed(
        schema: Int = 1,
        versionName: String = "1.5",
        versionCode: Any = 12,
        channel: String = "stable",
        changes: String = """["修复 A","新增 B"]""",
        download: String = """{"url":"https://t.me/BiliNP_APP","sha256":"${"a".repeat(64)}"}""",
    ) = """
        {
          "schema": $schema,
          "channel": "$channel",
          "versionName": "$versionName",
          "versionCode": $versionCode,
          "publishedAt": "2026-12-20",
          "notes": "一句话",
          "changes": $changes,
          "download": $download,
          "home": "https://t.me/BiliNP_APP"
        }
    """.trimIndent()

    @Test
    fun `valid feed parses every stable field`() {
        val u = UpdateFeed.parse(feed())
        assertTrue(u != null)
        u!!
        assertEquals("1.5", u.versionName)
        assertEquals(12, u.versionCode)
        assertEquals("stable", u.channel)
        assertEquals("2026-12-20", u.publishedAt)
        assertEquals(listOf("修复 A", "新增 B"), u.changes)
        assertEquals("https://t.me/BiliNP_APP", u.download?.url)
        assertEquals("a".repeat(64), u.download?.sha256)
        assertEquals("https://t.me/BiliNP_APP", u.home)
    }

    @Test
    fun `network parser rejects missing or invalid detached signature`() {
        val raw = feed()
        assertNull(UpdateFeed.parseVerified(raw, null))
        assertNull(UpdateFeed.parseVerified(raw, "not-a-signature"))
        assertNull(UpdateFeed.parseVerified(raw, "A".repeat(600)))
        assertNull(UpdateFeed.parseVerified(null, "AAAA"))
    }

    @Test
    fun `unknown schema is rejected instead of guessed`() {
        assertNull(UpdateFeed.parse(feed(schema = 2)))
        assertNull(UpdateFeed.parse(feed(schema = 0)))
        assertNull(UpdateFeed.parse(""))
        assertNull(UpdateFeed.parse("<html>404</html>"))
    }

    @Test
    fun `versionCode must be a positive integer`() {
        assertNull(UpdateFeed.parse(feed(versionCode = 0)))
        assertNull(UpdateFeed.parse(feed(versionCode = -3)))
        // 字符串型 versionCode：org.json 会尝试转换，非数字则 0 → 拒绝。
        assertNull(UpdateFeed.parse(feed(versionCode = "\"1.5\"")))
        // 浮点同样拒绝：12.5 截成 12 会悄悄变成另一个版本。
        assertNull(UpdateFeed.parse(feed(versionCode = "12.5")))
        assertNull(UpdateFeed.parse("""{"schema":"1","versionName":"1.5","versionCode":12}"""))
        assertNull(UpdateFeed.parse(feed(versionName = "  ")))
    }

    @Test
    fun `stable never accepts beta, beta accepts both`() {
        val beta = feed(channel = "beta")
        assertNull(UpdateFeed.parse(beta, UpdateFeed.CHANNEL_STABLE))
        assertTrue(UpdateFeed.parse(beta, UpdateFeed.CHANNEL_BETA) != null)
        assertTrue(UpdateFeed.parse(feed(channel = "stable"), UpdateFeed.CHANNEL_BETA) != null)
    }

    @Test
    fun `changes are trimmed, blank items dropped and long lines cut`() {
        val long = "很".repeat(UpdateFeed.MAX_CHANGE_CHARS + 50)
        val u = UpdateFeed.parse(feed(changes = """["  A  ","",  "   ", "$long"]"""))!!
        assertEquals(2, u.changes.size)
        assertEquals("A", u.changes[0])
        assertEquals(UpdateFeed.MAX_CHANGE_CHARS, u.changes[1].length)
    }

    @Test
    fun `changes list is capped`() {
        val many = (1..UpdateFeed.MAX_CHANGES + 10).joinToString(",", "[", "]") { "\"c$it\"" }
        val u = UpdateFeed.parse(feed(changes = many))!!
        assertEquals(UpdateFeed.MAX_CHANGES, u.changes.size)
    }

    @Test
    fun `download link outside whitelist drops download but keeps the update`() {
        val http = UpdateFeed.parse(feed(download = """{"url":"http://example.com/a.apk"}"""))!!
        assertNull(http.download)
        assertEquals(12, http.versionCode)

        val evil = UpdateFeed.parse(feed(download = """{"url":"https://evil-jsdelivr.net/a.apk"}"""))!!
        assertNull(evil.download)

        val jsd = UpdateFeed.parse(feed(download = """{"url":"https://fastly.jsdelivr.net/gh/u/r@v1.5/a.apk"}"""))!!
        assertEquals("https://fastly.jsdelivr.net/gh/u/r@v1.5/a.apk", jsd.download?.url)
        // 没给 sha256 时保留条目、只留空串（不是错误，只是没法核对）。
        assertEquals("", jsd.download?.sha256)
    }

    @Test
    fun `bad home link is blanked, not leaked into the UI`() {
        val raw = """{"schema":1,"versionName":"1.5","versionCode":12,"home":"http://t.me/BiliNP_APP"}"""
        assertEquals("", UpdateFeed.parse(raw)!!.home)
    }

    @Test
    fun `version comparison uses the code only`() {
        assertTrue(UpdateFeed.isNewer(12, 11))
        assertFalse(UpdateFeed.isNewer(11, 11))
        assertFalse(UpdateFeed.isNewer(10, 11))
    }

    @Test
    fun `ignoring one version still allows a later one`() {
        assertFalse(UpdateFeed.shouldNotice(12, 12))
        assertFalse(UpdateFeed.shouldNotice(12, 13))
        assertTrue(UpdateFeed.shouldNotice(13, 12))
        assertTrue(UpdateFeed.shouldNotice(12, 0))
    }

    @Test
    fun `link whitelist requires https and known hosts`() {
        assertTrue(UpdateFeed.isAllowedLink("https://cdn.jsdelivr.net/gh/u/r@main/a.json"))
        assertTrue(UpdateFeed.isAllowedLink("https://github.com/u/r/releases/download/v1.5/a.apk"))
        assertTrue(UpdateFeed.isAllowedLink("https://raw.githubusercontent.com/u/r/main/update/update.json"))
        assertTrue(UpdateFeed.isAllowedLink("https://t.me/BiliNP_APP"))
        assertFalse(UpdateFeed.isAllowedLink("http://github.com/u/r"))
        assertFalse(UpdateFeed.isAllowedLink("https://github.com.evil.example/a.apk"))
        assertFalse(UpdateFeed.isAllowedLink("https://evil-jsdelivr.net/a.apk"))
        assertFalse(UpdateFeed.isAllowedLink("file:///sdcard/a.apk"))
        assertFalse(UpdateFeed.isAllowedLink(""))
    }
}