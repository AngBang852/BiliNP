package com.bilipnp.app.core.util

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 后台任务统一入口（2026-12-30 审核修复 P1-5）。
 *
 * ## 为什么要有它
 *
 * 全仓原本有 70+ 处裸 `Thread { … }.apply { isDaemon = true }.start()`：每次点一下菜单
 * 就新建一条 OS 线程（如 `BeautySubMenus.kt` 一个文件 17 处、`SponsorAccountApi.kt` 5 处），
 * 无上限、无复用、无线程名规范；连续点几下就是几十条线程同时抢 I/O 与 CPU。
 *
 * 这里给「发出去就不用管」的后台任务（网络请求、图片解码、导出/保存、索引重建）一个
 * 有界共享池：
 * - 最多 4 条并发（空闲 30s 回收），队列无界（任务本身都是短任务）；
 * - 线程名 `bilipnp-bg-N`、daemon（不阻止进程退出）；
 * - 任务抛出的异常只记类名（与 [Logger] 脱敏口径一致），不会让工作线程悄悄死掉。
 *
 * ## 什么时候**不要**用它
 *
 * - 需要**串行顺序**的任务（如下载完再安装的单一 worker、日志写线程、卡顿探针轮询线程）——
 *   它们依赖「同一条线程按提交顺序执行」或常驻循环，继续用各自的专用 Thread；
 * - 需要 `Future.cancel` 或阻塞等待结果的调用方 —— 这里只提供 fire-and-forget。
 */
object Bg {

    private const val MAX = 4
    private const val KEEP_ALIVE_SEC = 30L

    /**
     * ★ 2026-12-30 审核修复补正：`ThreadPoolExecutor(core=2, max=4, 无界队列)` 是经典陷阱 ——
     *   只有队列满才会扩到 max，无界队列永远不满 ⇒ 实际并发只有 2 条。
     *   这里把 core 也设为 4，并用 `allowCoreThreadTimeOut(true)` 让空闲线程 30s 后回收，
     *   既保证最多 4 条并发，又不常驻线程。
     */
    private val POOL_SIZE = MAX

    private val seq = AtomicInteger(0)

    private val pool: ThreadPoolExecutor by lazy {
        ThreadPoolExecutor(
            POOL_SIZE,
            POOL_SIZE,
            KEEP_ALIVE_SEC,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
            ThreadFactory { r ->
                Thread(r, "bilipnp-bg-" + seq.incrementAndGet()).apply { isDaemon = true }
            },
        ).apply { allowCoreThreadTimeOut(true) }
    }

    /** 提交一个后台任务（IO / 网络 / 图片解码 / 导出）。执行器已关闭时静默丢弃。 */
    fun io(block: () -> Unit) {
        try {
            pool.execute {
                runCatching(block).onFailure {
                    Logger.w("lifecycle", "bg task failed: ${it.javaClass.simpleName}")
                }
            }
        } catch (_: Throwable) {
            // RejectedExecutionException（进程退出/执行器已关闭）：丢弃即可，不阻塞调用方。
        }
    }
}
