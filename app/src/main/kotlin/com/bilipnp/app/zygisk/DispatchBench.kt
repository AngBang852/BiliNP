package com.bilipnp.app.zygisk

import android.util.Log
import androidx.annotation.Keep
import com.bilipnp.app.core.hook.IHookBridge
/**
 * hook 分发固定成本基准（Zygisk 模式）。
 *
 * ## 为什么需要它
 *
 * 2026-12-14 的真机数据里出现了两个互相矛盾的现象：
 *
 *  1. 稳态（不动屏幕）时我们自己的净开销只有 **~2% 主线程**
 *     （`GarbManager#getCurGarb` 每 10s 200 次 × 0.4ms 等）；
 *  2. 用户仍然说「和 LSPosed 差很多」。
 *
 * 提交流程里已经修掉 8 个业务热点，主线程卡顿探针抓到的栈**全是宿主自己的帧**。
 * 剩下唯一的假设是：**LSPlant 的每次 hook 触发（JNI 隧道 + 反射回调）比 LSPosed
 * 的 ART entrypoint 分发贵**。这个假设一直没被量化过 —— 这里用同一份代码、
 * 同一个进程、同一台机器把它量出来。
 *
 * ## 怎么读结果
 *
 * ```
 * BiliNPZ : bench plain=38ns/op hooked=1704ns/op overhead=1666ns/op (n=20000)
 * ```
 *
 * - `plain`：不加 hook 时调用一次被测方法（含 JIT 后的正常路径）；
 * - `hooked`：装上一条「什么都不做、直接 proceed」的 hook 后调用一次；
 * - `overhead`：两者之差 = **每触发一次 hook 我们这边的固定成本**。
 *
 * 判读：
 * - `overhead` 在 **1~3µs** ⇒ 引擎没问题，卡顿来自业务拦截器（继续砍热点）；
 * - `overhead` 在 **10µs 以上** ⇒ 引擎隧道太贵，必须走「少装钩 / 惰性装钩 /
 *   把每帧钩子改成采样」的路子，光改业务代码没用。
 */
@Keep
object DispatchBench {

    private const val TAG = "BiliNPZ"

    /** 被测方法：`@Synchronized` 是为了降低被 JIT 内联进调用点的概率。 */
    @Keep
    class Probe {
        @Synchronized
        fun ping(x: Int): Int = x + 1
    }

    private val done = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 在后台线程跑一次（主线程上一律不跑：几千次调用会把首帧挤掉）。 */
    fun runOnceAsync(n: Int = 20_000) {
        if (!done.compareAndSet(false, true)) return
        Thread({
            runCatching { run(n) }
                .onSuccess { Log.i(TAG, it) }
                .onFailure { Log.e(TAG, "bench failed", it) }
        }, "bilinp-bench").apply { isDaemon = true }.start()
    }

    fun run(n: Int): String {
        val method = Probe::class.java.getDeclaredMethod("ping", Int::class.javaPrimitiveType)
        val probe = Probe()

        // 预热：两边都先跑一轮，避免把解释执行 / JIT 冷启动算进来。
        repeat(2_000) { probe.ping(it) }

        val plainNs = time {
            var acc = 0
            for (i in 0 until n) acc += probe.ping(i)
            if (acc == Int.MIN_VALUE) Log.w(TAG, "bench: acc=$acc")
        }

        val reg = ArtHookBridge.hookWithHooker(method, "bilipnp.bench", 0, ArtHookBridge.MODE_DEFAULT,
            object : IHookBridge.Hooker {
                override fun intercept(chain: IHookBridge.Chain): Any? = chain.proceed()
            })
        if (reg == null) return "bench: hook failed (LSPlant refused $method)"

        repeat(2_000) { probe.ping(it) }
        val hookedNs = time {
            var acc = 0
            for (i in 0 until n) acc += probe.ping(i)
            if (acc == Int.MIN_VALUE) Log.w(TAG, "bench: acc=$acc")
        }

        // 只摘回调、不卸 LSPlant（物理 unhook 会让在途调用失效），方法保留隧道。
        ArtHookBridge.remove(method, reg)

        val plain = plainNs / n
        val hooked = hookedNs / n
        return "bench plain=${plain}ns/op hooked=${hooked}ns/op overhead=${hooked - plain}ns/op (n=$n)"
    }

    private inline fun time(block: () -> Unit): Long {
        val t = System.nanoTime()
        block()
        return System.nanoTime() - t
    }
}
