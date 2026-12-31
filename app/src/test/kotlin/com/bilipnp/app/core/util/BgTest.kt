package com.bilipnp.app.core.util

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Bg 共享后台池的回归测试（2026-12-30 审核修复 P1-5）。
 *
 * 钉住三件事：任务确实在 `bilipnp-bg-N` 的 daemon 线程上跑；任务抛异常不会把工作线程带死
 * （后续任务照常执行）；核心线程可超时回收（不阻止 JVM 退出）。
 */
class BgTest {

    @Test
    fun `io runs task on named daemon thread`() {
        val latch = CountDownLatch(1)
        var name = ""
        var daemon = false
        Bg.io {
            name = Thread.currentThread().name
            daemon = Thread.currentThread().isDaemon
            latch.countDown()
        }
        assertTrue("Bg.io 任务 3 秒内未执行", latch.await(3, TimeUnit.SECONDS))
        assertTrue("线程名应以 bilipnp-bg- 开头: $name", name.startsWith("bilipnp-bg-"))
        assertTrue("工作线程应为 daemon", daemon)
    }

    @Test
    fun `failing task does not break the pool`() {
        val latch = CountDownLatch(1)
        Bg.io { throw IllegalStateException("boom") }
        Bg.io { latch.countDown() }
        assertTrue("异常任务之后池应继续工作", latch.await(3, TimeUnit.SECONDS))
    }

    @Test
    fun `multiple tasks all complete`() {
        val n = 8
        val latch = CountDownLatch(n)
        repeat(n) { Bg.io { latch.countDown() } }
        assertTrue("8 个任务应全部完成", latch.await(5, TimeUnit.SECONDS))
    }

    /**
     * 回归：`ThreadPoolExecutor(core=2, max=4, 无界队列)` 实际只会起 2 条线程。
     * 这里让 4 个任务互相等待「全部开始」—— 只有 4 条真并发线程才能通过。
     */
    @Test
    fun `pool runs up to four tasks concurrently`() {
        val started = CountDownLatch(4)
        val release = CountDownLatch(1)
        val done = CountDownLatch(4)
        repeat(4) {
            Bg.io {
                started.countDown()
                release.await(3, TimeUnit.SECONDS)
                done.countDown()
            }
        }
        assertTrue("应有 4 条并发工作线程", started.await(3, TimeUnit.SECONDS))
        release.countDown()
        assertTrue(done.await(3, TimeUnit.SECONDS))
    }
}
