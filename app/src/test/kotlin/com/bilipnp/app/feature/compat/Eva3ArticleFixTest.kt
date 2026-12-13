package com.bilipnp.app.feature.compat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次2 site3「EVA3/Opus 专栏渲染修复」纯逻辑 JVM 单测。
 * 运行期锚点（ColumnWebView$b/y.onPageFinished、BiliWebView.evaluateJavascript/
 * loadUrl、ColumnDetailActivity）已在 classes2/classes13 dump 实测。
 */
class Eva3ArticleFixTest {

    @Test
    fun `inject only on read native urls`() {
        assertTrue(Eva3ArticleFix.shouldInjectUrl("https://www.bilibili.com/read/native?id=123"))
        assertTrue(Eva3ArticleFix.shouldInjectUrl("https://m.bilibili.com/read/native?from=search"))
        assertFalse(Eva3ArticleFix.shouldInjectUrl(null))
        assertFalse(Eva3ArticleFix.shouldInjectUrl(""))
        assertFalse(Eva3ArticleFix.shouldInjectUrl("https://www.bilibili.com/read/cv123"))
    }

    @Test
    fun `script keeps idempotence guard and payload keys`() {
        val s = Eva3ArticleFix.SCRIPT
        assertTrue(s.contains("data-bili740-fixed"))
        assertTrue(s.contains("__INITIAL_STATE__"))
        assertTrue(s.contains(".eva3-content"))
        assertTrue(s.contains("opus.content.paragraphs"))
        // 无 '$'：三引号模板安全冗余校验（防后续重构成模板串时炸编译）
        assertFalse("SCRIPT must stay dollar-free", s.contains('$'))
    }

    @Test
    fun `anchor class names match 740 dex dump`() {
        assertEquals("com.bilibili.column.web.ColumnWebView\$b", Eva3ArticleFix.CLIENT)
        assertEquals("com.bilibili.column.web.y", Eva3ArticleFix.BASE_CLIENT)
        assertEquals("com.bilibili.app.comm.bh.BiliWebView", Eva3ArticleFix.WEB_VIEW)
        // 9.20.0：`com.bilibili.app.comm.bh.interfaces.h` 改名为 `...interfaces.ValueCallback`，
        // 另有 `...bhwebview.api.interfaces.ValueCallback` 重载（实现里两条依次尝试）。
        assertEquals("com.bilibili.app.comm.bh.interfaces.ValueCallback", Eva3ArticleFix.CALLBACK)
        assertEquals(
            "com.bilibili.app.comm.bhwebview.api.interfaces.ValueCallback",
            Eva3ArticleFix.CALLBACK_920_B,
        )
        assertEquals("com.bilibili.column.ui.detail.ColumnDetailActivity", Eva3ArticleFix.ACTIVITY)
        assertEquals("/read/native", Eva3ArticleFix.URL_MARK)
        assertTrue(longArrayOf(800L, 2500L, 6000L).contentEquals(Eva3ArticleFix.LOADURL_DELAYS))
        assertTrue(longArrayOf(500L, 1800L, 4500L).contentEquals(Eva3ArticleFix.RESUME_DELAYS))
    }
}
