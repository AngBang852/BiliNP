package com.bilipnp.app.feature.sponsor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * 失败文案（对抗审查 F11）：**用户界面里不许出现异常类名**。
 */
class SponsorMessagesTest {

    @Test
    fun `io failures read as a network problem`() {
        val text = SponsorMessages.failureText(IOException("timeout"))
        assertTrue(text.contains("网络"))
        assertFalse("class name leaked to the user", text.contains("IOException"))
    }

    @Test
    fun `socket timeout is treated as io`() {
        val text = SponsorMessages.failureText(SocketTimeoutException("read timed out"))
        assertTrue(text.contains("网络"))
    }

    @Test
    fun `unavailable payload reads as a server side gap`() {
        // 这正是 SponsorClient.fetchUserStats 抛出的那条：IllegalStateException("views unavailable")
        val text = SponsorMessages.failureText(IllegalStateException("views unavailable"))
        assertTrue(text.contains("服务端"))
        assertFalse(text.contains("IllegalStateException"))
        assertFalse(text.contains("views unavailable"))
    }

    @Test
    fun `unknown errors stay generic and never quote the class name`() {
        val text = SponsorMessages.failureText(RuntimeException("boom"))
        assertEquals("拉取失败：未知错误", text)
        assertFalse(text.contains("RuntimeException"))
    }

    @Test
    fun `empty message never yields a dangling colon`() {
        val text = SponsorMessages.failureText(IllegalStateException())
        assertTrue(text.isNotBlank())
        assertFalse(text.contains("： ")) 
    }
}
