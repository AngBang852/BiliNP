package com.bilipnp.app.feature.compat

import android.os.Handler
import android.os.Looper
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.CopyOnWriteArrayList

/**
 * compat 修复共用 Activity.onResume 中枢（上游 bili-part-fix 的
 * ActivityResumeCoordinator + RetryScheduler 合并移植）。
 *
 * 只钩一次 android.app.onResume，按「activity 类名 → 消费者」分发；
 * 各修复注册自己的目标类名与恢复动作（如动态评论 300/900/2200ms 重试）。
 * 消费者异常一律吞掉，不阻断宿主 resume。
 */
internal object PartFixResumeHub {

    private const val F = HookRegistry.FEATURE_COMPAT
    private const val SITE = 9

    class Consumer(
        /** 只对类名全等的 activity 生效（热路径 O(1) 字符串比较）。 */
        val activityClass: String,
        /** resume 分发动作（内部自带 runCatching，异常不阻断宿主）。 */
        val onResumed: (activity: Any) -> Unit,
    )

    private val consumers = CopyOnWriteArrayList<Consumer>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val sig = "android.app.Activity#onResume"
        val ok = runCatching {
            val activity = Class.forName("android.app.Activity", false, cl)
            val onResume = activity.getDeclaredMethod("onResume")
            val id = HookRegistry.makeId(F, SITE, sig)
            xp.hook(onResume).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val r = chain.proceed()
                    val act = chain.thisObject
                    if (act != null) {
                        val name = act.javaClass.name
                        for (c in consumers) {
                            if (c.activityClass == name) {
                                runCatching { c.onResumed(act) }
                            }
                        }
                    }
                    r
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, SITE, sig, resolved = ok, armed = ok,
            reason = if (ok) "resume hub armed; consumers=${consumers.size}"
            else "android.app.Activity.onResume not hookable",
        )
        Logger.i("compat", "resume hub ok=$ok")
    }

    /**
     * 幂等注册：**同 (类名, 动作实例)** 不重复挂。
     *
     * ★ 2026-10-22 修正：原来只按类名去重 ⇒ 第二个消费者（`AutoLikeFeature`）注册同一个
     * Activity 时被**静默丢弃**，表现为"resume 回调永远收不到、自动点赞拿不到活动"。
     * 现在按「类名 + 动作」去重：同一类名允许多个消费者，各自独立收到回调。
     */
    fun register(activityClass: String, onResumed: (Any) -> Unit) {
        val c = Consumer(activityClass, onResumed)
        val dup = consumers.any { it.activityClass == c.activityClass && it.onResumed === c.onResumed }
        if (!dup) consumers.add(c)
    }

    /** 主线程延迟重试序列：每次动作失败（返回 false）才排下一档。 */
    fun scheduleRetry(activity: Any, delaysMs: LongArray, attempt: (Any) -> Boolean) {
        val ref = java.lang.ref.WeakReference(activity)
        fun schedule(index: Int) {
            if (index >= delaysMs.size) return
            mainHandler.postDelayed({
                val act = ref.get() ?: return@postDelayed
                runCatching { if (!attempt(act)) schedule(index + 1) }
                    .onFailure { schedule(index + 1) }
            }, delaysMs[index])
        }
        schedule(0)
    }
}
