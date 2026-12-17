package com.bilipnp.app.core.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `AnnouncementFeed` 的回归测试（2026-12-17）。
 *
 * 公告是「作者写什么、用户看到什么」的唯一入口，所以校验必须钉死：
 * 过期的不显示、缺 id 的跳过（无法去重）、同 id 只留一条、长文本截断。
 */
class AnnouncementFeedTest {

    private val today = "2026-12-17"

    private fun item(
        id: String = "20261217-01",
        title: String = "维护公告",
        content: String = "今晚 23:00 维护",
        level: String = "info",
        publishedAt: String = "2026-12-17",
        expiresAt: String = "2026-12-31",
    ) = """{"id":"$id","title":"$title","content":"$content","level":"$level","publishedAt":"$publishedAt","expiresAt":"$expiresAt"}"""

    private fun feed(vararg items: String) = """{"schema":1,"items":[${items.joinToString(",")}]}"""

    @Test
    fun `valid feed parses all fields`() {
        val list = AnnouncementFeed.parse(feed(item()), today)!!
        assertEquals(1, list.size)
        val a = list[0]
        assertEquals("20261217-01", a.id)
        assertEquals("维护公告", a.title)
        assertEquals("今晚 23:00 维护", a.content)
        assertEquals("info", a.level)
        assertEquals("2026-12-17", a.publishedAt)
        assertEquals("2026-12-31", a.expiresAt)
    }

    @Test
    fun `schema must be the integer 1`() {
        assertNull(AnnouncementFeed.parse("""{"schema":2,"items":[]}""", today))
        assertNull(AnnouncementFeed.parse("""{"schema":"1","items":[]}""", today))
        assertNull(AnnouncementFeed.parse("not json", today))
        assertNull(AnnouncementFeed.parse("", today))
    }

    @Test
    fun `empty or missing items is a valid empty list`() {
        assertTrue(AnnouncementFeed.parse("""{"schema":1,"items":[]}""", today)!!.isEmpty())
        assertTrue(AnnouncementFeed.parse("""{"schema":1}""", today)!!.isEmpty())
    }

    @Test
    fun `expired items are filtered out`() {
        val list = AnnouncementFeed.parse(
            feed(
                item(id = "old", expiresAt = "2026-12-16"),
                item(id = "today", expiresAt = "2026-12-17"),
                item(id = "forever", expiresAt = ""),
            ),
            today,
        )!!
        assertEquals(listOf("today", "forever"), list.map { it.id })
        assertTrue(AnnouncementFeed.isExpired(list[0], "2026-12-18"))
        assertTrue(!AnnouncementFeed.isExpired(list[1], "2099-01-01"))
    }

    @Test
    fun `items without id title or content are skipped`() {
        val list = AnnouncementFeed.parse(
            feed(
                item(id = ""),
                item(title = ""),
                item(content = "   "),
                item(id = "ok"),
            ),
            today,
        )!!
        assertEquals(listOf("ok"), list.map { it.id })
    }

    @Test
    fun `duplicate ids keep the first`() {
        val list = AnnouncementFeed.parse(
            feed(item(id = "dup", title = "第一条"), item(id = "dup", title = "第二条")),
            today,
        )!!
        assertEquals(1, list.size)
        assertEquals("第一条", list[0].title)
    }

    @Test
    fun `level defaults to info and important is kept`() {
        val list = AnnouncementFeed.parse(
            feed(item(id = "a", level = "whatever"), item(id = "b", level = "IMPORTANT")),
            today,
        )!!
        assertEquals("info", list[0].level)
        assertEquals("important", list[1].level)
    }

    @Test
    fun `long fields are truncated and items capped`() {
        val long = "字".repeat(AnnouncementFeed.MAX_TITLE_CHARS + 20)
        val one = AnnouncementFeed.parse(feed(item(title = long)), today)!!
        assertEquals(AnnouncementFeed.MAX_TITLE_CHARS, one[0].title.length)

        val many = (1..AnnouncementFeed.MAX_ITEMS + 5).map { item(id = "id$it") }
        val capped = AnnouncementFeed.parse(feed(*many.toTypedArray()), today)!!
        assertEquals(AnnouncementFeed.MAX_ITEMS, capped.size)
    }
}