package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CustomLinkPolicy] 的 JVM 单测（批次7 E 区「开启自定义链接」的判定层）。
 *
 * 这一层守两种用户可感的故障：
 * ① 用户手打的一条正常深链被判"格式不正确"（**假拒**，功能像坏了）；
 * ② 一条根本发不出去/发不动的串被判通过并**存进配置**（**假收**，
 *    存进去之后每次点开都失败，且配置里留了一条垃圾）。
 *
 * 第三、四组用例锁的是与上游的第一处偏离（scheme 大小写），
 * 第六、七组锁的是第二处偏离（长度上限与配置值域同一把尺子）。
 */
class CustomLinkPolicyTest {

    // --------------------------------------------------------------- 空与空白

    @Test
    fun `blank input is rejected as empty`() {
        for (raw in listOf(null, "", "   ", "\n\t ")) {
            val verdict = CustomLinkPolicy.validate(raw)
            assertFalse("[$raw] 不该通过", verdict.open)
            assertEquals(CustomLinkPolicy.MSG_EMPTY, verdict.message)
            assertNull(verdict.url)
        }
    }

    @Test
    fun `trim is applied before validation`() {
        val verdict = CustomLinkPolicy.validate("  bilibili://video/123  ")
        assertTrue(verdict.open)
        assertEquals("bilibili://video/123", verdict.url)
        assertNull(verdict.message)
    }

    // --------------------------------------------------------------- scheme 判定

    @Test
    fun `missing scheme is rejected with upstream wording`() {
        for (raw in listOf(
            "https://www.bilibili.com/video/BV1xx411c7mD",
            "www.bilibili.com",
            "video/123",
            "bilibili2://video/123",
            "bilibili:/video/123",
            "bilibili:video/123",
        )) {
            val verdict = CustomLinkPolicy.validate(raw)
            assertFalse("[$raw] 不该通过", verdict.open)
            assertEquals(CustomLinkPolicy.MSG_BAD_SCHEME, verdict.message)
        }
        // 上游原文（F5.java L61 C0232kc.e(12, "格式不正确")）必须还在提示里
        assertTrue(CustomLinkPolicy.MSG_BAD_SCHEME.startsWith("格式不正确"))
    }

    @Test
    fun `scheme-only link is rejected`() {
        for (raw in listOf("bilibili://", "  bilibili://  ", "BILIBILI://")) {
            val verdict = CustomLinkPolicy.validate(raw)
            assertFalse("[$raw] 不该通过", verdict.open)
            assertEquals(CustomLinkPolicy.MSG_SCHEME_ONLY, verdict.message)
        }
    }

    // --------------------------------------------------------------- 偏离 1：scheme 大小写

    @Test
    fun `scheme case is ignored so hand-typed links are accepted`() {
        // 上游 startsWith 是大小写敏感的，会把这三种判成"格式不正确"（见文件头偏离 1）
        for (raw in listOf("BiliBili://video/123", "BILIBILI://video/123", "BiLiBiLi://space/1")) {
            val verdict = CustomLinkPolicy.validate(raw)
            assertTrue("[$raw] 应当通过", verdict.open)
        }
    }

    @Test
    fun `only the scheme is lowercased, the rest is untouched`() {
        assertEquals(
            "bilibili://Video/ABC?From=Home",
            CustomLinkPolicy.validate("BILIBILI://Video/ABC?From=Home").url,
        )
    }

    // --------------------------------------------------------------- 偏离 2：长度上限

    @Test
    fun `link exactly at the limit passes`() {
        val url = CustomLinkPolicy.SCHEME_PREFIX + "a".repeat(CustomLinkPolicy.MAX_LENGTH - 11)
        assertEquals(CustomLinkPolicy.MAX_LENGTH, url.length)
        val verdict = CustomLinkPolicy.validate(url)
        assertTrue(verdict.open)
        assertEquals(url, verdict.url)
    }

    @Test
    fun `one char over the limit is rejected`() {
        val url = CustomLinkPolicy.SCHEME_PREFIX + "a".repeat(CustomLinkPolicy.MAX_LENGTH - 10)
        assertEquals(CustomLinkPolicy.MAX_LENGTH + 1, url.length)
        val verdict = CustomLinkPolicy.validate(url)
        assertFalse(verdict.open)
        assertEquals(CustomLinkPolicy.MSG_TOO_LONG, verdict.message)
        assertNull(verdict.url)
    }

    @Test
    fun `limit stays within the prefs string domain`() {
        // Prefs 的字符串值域上限是 1000；判定上限一旦大于它，就会出现
        // "校验通过 → 写入被静默丢弃" 的静默失败（见文件头偏离 2）。
        assertEquals(1000, CustomLinkPolicy.MAX_LENGTH)
    }

    // --------------------------------------------------------------- 报告与摘要

    @Test
    fun `verdict flags are consistent`() {
        val ok = CustomLinkPolicy.validate("bilibili://video/123")
        assertEquals(true, ok.open)
        assertNull(ok.message)
        // F20：这里原来是 `assertNull(ok.url?.let { null })` —— 恒真，等于什么都没测。
        // 真正该锁的是「通过校验时 url 一定非空，且仍是那条 bilibili:// 链接」。
        assertNotNull(ok.url)
        assertEquals("bilibili://video/123", ok.url)
        assertTrue(ok.url!!.startsWith(CustomLinkPolicy.SCHEME_PREFIX))

        val bad = CustomLinkPolicy.validate("nope")
        assertEquals(false, bad.open)
        assertNull(bad.url)
        assertTrue(bad.message!!.isNotEmpty())
    }

    @Test
    fun `summary tells set and unset apart`() {
        val unset = CustomLinkPolicy.summary(null)
        assertTrue(unset.contains("当前未设置"))
        assertFalse(unset.contains("当前："))

        val blank = CustomLinkPolicy.summary("   ")
        assertTrue("空白等于未设置", blank.contains("当前未设置"))

        val set = CustomLinkPolicy.summary("bilibili://video/123")
        assertTrue(set.contains("当前：bilibili://video/123"))
    }

    @Test
    fun `describe carries the decision but not the link body`() {
        val ok = CustomLinkPolicy.describe(CustomLinkPolicy.validate("bilibili://video/123"))
        assertTrue(ok.contains("open=true"))
        assertTrue(ok.contains("len=20"))
        assertFalse("日志不落正文（BV/uid 之类不该进 logcat）", ok.contains("video/123"))

        val bad = CustomLinkPolicy.describe(CustomLinkPolicy.validate("https://www.bilibili.com"))
        assertTrue(bad.contains("open=false"))
        assertTrue(bad.contains("len=0"))
    }

    @Test
    fun `prefix constant matches upstream literal`() {
        assertEquals("bilibili://", CustomLinkPolicy.SCHEME_PREFIX)
        assertEquals("bilibili://video/123", CustomLinkPolicy.HINT)
    }
}
