package com.bilipnp.app.feature.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [DmFeedbackFeature] 的 JVM 单测（参考实现「屏蔽弹幕氛围反馈」的运行时等价实现）。
 *
 * 口径逐字对齐上游 `DmQoeShow.kt`：只认 `/x/v2/dm/qoe/show` 且 HTTP 200，
 * 响应体换成固定 `{"code":0,"data":{"show":false,"info":null}}`。
 */
class DmFeedbackFeatureTest {

    @Test
    fun `target path matches`() {
        assertTrue(DmFeedbackFeature.isTarget("/x/v2/dm/qoe/show"))
    }

    @Test
    fun `other paths do not match`() {
        assertFalse(DmFeedbackFeature.isTarget("/x/v2/dm/qoe/show2"))
        assertFalse(DmFeedbackFeature.isTarget("/x/v2/dm/qoe"))
        assertFalse(DmFeedbackFeature.isTarget("/x/v2/reply/main"))
        assertFalse(DmFeedbackFeature.isTarget(""))
        assertFalse(DmFeedbackFeature.isTarget(null))
    }

    @Test
    fun `query string is not part of the compared path`() {
        // 运行期比对的是 okhttp3 HttpUrl#encodedPath，本身不含 query；
        // 这里把这个前提固化成断言，避免以后有人改成 startsWith 之类。
        assertFalse(DmFeedbackFeature.isTarget("/x/v2/dm/qoe/show?aid=1"))
    }

    @Test
    fun `fixed body disables the popup`() {
        assertEquals("""{"code":0,"data":{"show":false,"info":null}}""", DmFeedbackFeature.FIXED_BODY)
    }
}
