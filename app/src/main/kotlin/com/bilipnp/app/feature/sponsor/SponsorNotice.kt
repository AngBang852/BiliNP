package com.bilipnp.app.feature.sponsor

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicReference

/**
 * 空降通知桥（上游 `InteractivePlayerNotice`/`SkipController.showToast` 紧凑移植）。
 *
 * 两级降级：
 * 1. 宿主播放器原生 PlayerToast（`tv.danmaku.biliplayerv2.widget.toast.PlayerToast`），
 *    服务实例经 `ToastService` 构造器钩捕获（无 DexKit，主路径）——
 *    支持「跳过」动作按钮，用于 MANUAL_SKIP 的手动提示；
 * 2. 系统 Toast（永远可用，无动作按钮）——两种信息提示（已跳过/发现片段）与降级路径。
 *
 * PlayerToast 构造契约（上游 createActionToast 逐项）：
 * Bundle 构造器 → setLevel(2)/setQueueType(48)/setToastType(18)/setLocation(32)/
 * setDuration(ms clamp 1s..100s)/setCreateTime(now)/setExtraString(extra_title/
 * extra_action_text)/setExtraBoolean(extra_need_close=true)/setClickListener(Proxy)。
 */
internal object SponsorNotice {

    private const val TOAST_CLASS = "tv.danmaku.biliplayerv2.widget.toast.PlayerToast"
    private const val IMPL_CLASS = "tv.danmaku.biliplayerimpl.toast.ToastService"

    /** 上游哨兵：PlayerToast 按挂钟计时，100s 关闭原生自动过期，由控制器在离开片段时主动 dismiss。 */
    internal const val PERSISTENT_NOTICE_DURATION_MS = 100_000L
    internal const val MIN_DURATION_MS = 1_000L
    internal const val MAX_DURATION_MS = 100_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceRef = AtomicReference<WeakReference<Any>?>(null)
    private val activeToast = AtomicReference<Any?>(null)

    @Volatile
    private var playerToastClass: Class<*>? = null

    /** 捕获 ToastService 实例（构造器钩 after）。 */
    fun install(xp: XposedInterface, cl: ClassLoader) {
        playerToastClass = runCatching { Class.forName(TOAST_CLASS, false, cl) }.getOrNull() ?: return
        val impl = runCatching { Class.forName(IMPL_CLASS, false, cl) }.getOrNull() ?: return
        var n = 0
        for (ctor in impl.declaredConstructors) {
            runCatching {
                xp.hook(ctor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("sponsor.notice.capture.${n++}")
                    .intercept { chain ->
                        val result = chain.proceed()
                        capture(chain.thisObject)
                        result
                    }
            }
        }
    }

    private fun capture(candidate: Any?) {
        if (candidate == null) return
        serviceRef.set(WeakReference(candidate))
    }

    /** 系统 Toast（主线程投递，任何进程状态可用）。 */
    fun toast(message: String) {
        mainHandler.post {
            runCatching {
                val ctx = currentApplication() ?: return@post
                Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
            }.onFailure { Logger.w("sponsor", "toast: ${it.javaClass.simpleName}") }
        }
    }

    /**
     * 带动作按钮的原生提示；原生桥不可用时返回 false（调用方降级为 [toast]）。
     * 上游语义：showAction(message, actionText, durationMs, onAction, onDismiss)。
     */
    fun showAction(
        message: String,
        actionText: String,
        durationMs: Long,
        onAction: () -> Unit,
        onDismiss: () -> Unit,
    ): Boolean {
        // ★ 2026-11-01 诊断（用户：「没看到跳过按钮」）：逐段记录失败原因，
        //   否则 `return false` 是静默的，完全看不出卡在哪一步。
        val service = serviceRef.get()?.get()
        if (service == null) {
            Logger.w("sponsor", "showAction: ToastService not captured yet")
            return false
        }
        val toastCls = playerToastClass
        if (toastCls == null) {
            Logger.w("sponsor", "showAction: PlayerToast class absent")
            return false
        }
        return runCatching {
            val ctor = toastCls.declaredConstructors.firstOrNull {
                it.parameterTypes.firstOrNull() == Bundle::class.java
            } ?: run {
                Logger.w("sponsor", "showAction: no Bundle ctor")
                return false
            }
            ctor.isAccessible = true
            val toast = when (ctor.parameterTypes.size) {
                1 -> ctor.newInstance(Bundle())
                2 -> ctor.newInstance(Bundle(), null)
                else -> return false
            }
            toastCls.getMethod("setLevel", Int::class.javaPrimitiveType).invoke(toast, 2)
            toastCls.getMethod("setQueueType", Int::class.javaPrimitiveType).invoke(toast, 48)
            toastCls.getMethod("setToastType", Int::class.javaPrimitiveType).invoke(toast, 18)
            toastCls.getMethod("setLocation", Int::class.javaPrimitiveType).invoke(toast, 32)
            toastCls.getMethod("setDuration", Long::class.javaPrimitiveType)
                .invoke(toast, durationMs.coerceIn(MIN_DURATION_MS, MAX_DURATION_MS))
            toastCls.getMethod("setCreateTime", Long::class.javaPrimitiveType)
                .invoke(toast, System.currentTimeMillis())
            toastCls.getMethod("setExtraString", String::class.java, String::class.java)
                .invoke(toast, "extra_title", message)
            toastCls.getMethod("setExtraString", String::class.java, String::class.java)
                .invoke(toast, "extra_action_text", actionText)
            toastCls.getMethod("setExtraBoolean", String::class.java, Boolean::class.javaPrimitiveType)
                .invoke(toast, "extra_need_close", true)

            val listenerMethod = toastCls.methods.firstOrNull {
                it.name == "setClickListener" && it.parameterCount == 1 && it.parameterTypes[0].isInterface
            } ?: return false
            val listenerType = listenerMethod.parameterTypes[0]
            val listener = Proxy.newProxyInstance(
                toastCls.classLoader, arrayOf(listenerType),
            ) { proxy, method, args ->
                when {
                    method.name == "toString" -> "bilipnp.PlayerToastListener"
                    method.name == "hashCode" -> System.identityHashCode(proxy)
                    method.name == "equals" -> proxy === args?.firstOrNull()
                    method.name == "onDismiss" -> { onDismiss(); null }
                    method.parameterTypes.contentEquals(
                        arrayOf(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType),
                    ) -> { onAction(); null }
                    else -> null
                }
            }
            listenerMethod.invoke(toast, listener)
            val show = showMethodOf(service, toastCls) ?: run {
                Logger.w("sponsor", "showAction: no show(PlayerToast) on ${service.javaClass.simpleName}")
                return false
            }
            activeToast.set(toast)
            mainHandler.post {
                runCatching {
                    show.invoke(service, toast)
                    Logger.i("sponsor", "playerToast shown: $message")
                }.onFailure { Logger.w("sponsor", "playerToast show: ${it.javaClass.simpleName}") }
            }
            true
        }.getOrElse {
            Logger.w("sponsor", "showAction: ${it.javaClass.simpleName}")
            false
        }
    }

    /** show 方法：先按名精确匹配，再退化为「单参 = PlayerToast 类型」的名字无关扫描。 */
    private fun showMethodOf(service: Any, toastCls: Class<*>): java.lang.reflect.Method? =
        service.javaClass.methods.firstOrNull {
            it.name == "show" && it.parameterCount == 1 && it.parameterTypes[0].isAssignableFrom(toastCls)
        } ?: service.javaClass.methods.firstOrNull {
            it.parameterCount == 1 && toastCls.isAssignableFrom(it.parameterTypes[0])
        }

    fun dismiss() {
        val service = serviceRef.get()?.get() ?: return
        val toast = activeToast.getAndSet(null) ?: return
        val toastCls = playerToastClass ?: return
        val show = showMethodOf(service, toastCls)
        val dismiss = service.javaClass.methods.firstOrNull {
            it.parameterCount == 1 && toastCls.isAssignableFrom(it.parameterTypes[0]) && it !== show
        } ?: return
        mainHandler.post {
            runCatching { dismiss.invoke(service, toast) }
                .onFailure { Logger.w("sponsor", "playerToast dismiss: ${it.javaClass.simpleName}") }
        }
    }

    private fun currentApplication(): android.content.Context? = runCatching {
        CompatReflect.callStatic(
            Class.forName("android.app.ActivityThread"), "currentApplication",
        ) as? android.content.Context
    }.getOrNull()
}
