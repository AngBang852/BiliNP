package com.bilipnp.app.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `HttpText` 请求头语义的回归测试（审核报告 H-2）。
 *
 * 背景：`request()` 曾在 `body != null` 分支里**无条件**把 `Content-Type` 写成
 * `application/x-www-form-urlencoded`，把 `postJson()` 传进来的 `application/json`
 * 覆盖掉。微软翻译（Azure v3）只认 JSON 请求体，于是每次都是 400 →
 * `parseMicrosoft` 拿到 null → 字幕翻译静默退回英文，功能"看起来只是翻不出来"。
 *
 * 这里不联网、不碰 `HttpURLConnection`，只钉住纯函数 [HttpText.headersWithContentType]。
 */
class HttpTextTest {

    @Test
    fun `no body means no content type header is added`() {
        assertEquals(emptyMap<String, String>(), HttpText.headersWithContentType(emptyMap(), hasBody = false))
        assertEquals(
            mapOf("Authorization" to "Bearer t"),
            HttpText.headersWithContentType(mapOf("Authorization" to "Bearer t"), hasBody = false),
        )
    }

    @Test
    fun `body without explicit content type falls back to form encoding`() {
        val out = HttpText.headersWithContentType(emptyMap(), hasBody = true)
        assertEquals("application/x-www-form-urlencoded", out["Content-Type"])
    }

    @Test
    fun `explicit json content type is preserved`() {
        val headers = mapOf("Content-Type" to "application/json", "Authorization" to "Bearer t")
        val out = HttpText.headersWithContentType(headers, hasBody = true)
        assertEquals("application/json", out["Content-Type"])
        assertEquals("Bearer t", out["Authorization"])
    }

    @Test
    fun `content type key matching is case insensitive`() {
        assertEquals(
            "application/json",
            HttpText.headersWithContentType(mapOf("content-type" to "application/json"), hasBody = true)["content-type"],
        )
        assertEquals(
            "application/json",
            HttpText.headersWithContentType(mapOf("CONTENT-TYPE" to "application/json"), hasBody = true)["CONTENT-TYPE"],
        )
        // 大小写不同也算"已指定"：不能再补一个默认值进去（否则两个键并存，行为取决于实现）
        assertFalse(
            HttpText.headersWithContentType(mapOf("Content-type" to "application/json"), hasBody = true)
                .keys.any { it.equals("Content-Type", true) && it != "Content-type" },
        )
    }

    @Test
    fun `caller headers are never dropped`() {
        val headers = mapOf("X-Test" to "1", "Content-Type" to "text/plain")
        val out = HttpText.headersWithContentType(headers, hasBody = true)
        assertEquals(headers.size, out.size)
        assertTrue(out.containsValue("1"))
        assertTrue(out.containsValue("text/plain"))
    }
}
