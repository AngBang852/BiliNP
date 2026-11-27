package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/**
 * 「竖屏模式视频过滤」的装钩层（site 104）。
 *
 * 两个钩点（同一 site、两个 sig，id 由 `makeId(F, SITE, SIG)` 区分）：
 * - `com.bilibili.video.story.api.StoryFeedResponse#getItems()Ljava/util/List;`
 * - `com.bilibili.video.story.api.StoryFeedResponse$Data#getItems()Ljava/util/List;`
 *
 * 两个都挂的原因：宿主可能取外层响应、也可能取 `getData()` 里的 items，任一路径被读到都过滤掉，
 * 且**不改动宿主原集合**（过滤总是返回新建的 `ArrayList`，命中 0 条时原样返回宿主对象）。
 */
internal object StoryFilterFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    private val statuses = linkedMapOf<String, String>()

    internal fun enabled(): Boolean =
        RoamFeature.enabled() && StoryFilterPolicy.types().isNotEmpty()

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        statuses.clear()
        arm(xp, cl, StoryFilterPolicy.HOST_CLASS, StoryFilterPolicy.SIG_ITEMS)
        arm(xp, cl, StoryFilterPolicy.HOST_DATA_CLASS, StoryFilterPolicy.SIG_DATA_ITEMS)
        Logger.i(
            "roam",
            "story_filter batch16: " +
                statuses.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                "  [site104 story feed types=${StoryFilterPolicy.describe(StoryFilterPolicy.types())}]",
        )
        Logger.i("roam", HookRegistry.report())
    }

    private fun arm(xp: XposedInterface, cl: ClassLoader, hostClass: String, sig: String) {
        val types = StoryFilterPolicy.types()
        if (!RoamFeature.enabled() || types.isEmpty()) {
            register(sig, false, false, "开关关闭或类型清单为空（未装钩）")
            return
        }
        val cls = runCatching { Class.forName(hostClass, false, cl) }.getOrNull()
        if (cls == null) {
            register(sig, false, false, "$hostClass not found on host")
            return
        }
        val method = runCatching {
            cls.getDeclaredMethod(StoryFilterPolicy.METHOD_ITEMS)
        }.getOrNull()
        if (method == null) {
            register(sig, false, false, "$hostClass#${StoryFilterPolicy.METHOD_ITEMS} not resolvable")
            return
        }
        val getGoto = runCatching {
            Class.forName(StoryFilterPolicy.DETAIL_CLASS, false, cl)
                .getDeclaredMethod(StoryFilterPolicy.DETAIL_GET_GOTO)
        }.getOrNull()
        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, StoryFilterPolicy.SITE, sig))
                .intercept { chain ->
                    val result = chain.proceed()
                    runCatching { filter(result, getGoto, types) }.getOrNull() ?: result
                }
        }.exceptionOrNull()
        val armed = failure == null
        register(
            sig, true, armed,
            if (armed) {
                "armed on $hostClass#${StoryFilterPolicy.METHOD_ITEMS} -> " +
                    StoryFilterPolicy.describe(types)
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
    }

    /**
     * 命中 0 条返回 null（调用方下发宿主原对象）；有命中则返回新建的保留列表。
     * `getGoto` 反射不到时也返回 null —— 宁漏勿误杀。
     */
    private fun filter(list: Any?, getGoto: Method?, types: List<String>): Any? {
        val src = list as? List<*> ?: return null
        if (src.isEmpty()) return null
        val getter = getGoto ?: return null
        val kept = src.filterNot { item ->
            runCatching {
                StoryFilterPolicy.isBlocked(getter.invoke(item) as? String, types)
            }.getOrDefault(false)
        }
        if (kept.size == src.size) return null
        Logger.i("roam", "story filter: removed ${src.size - kept.size}/${src.size}")
        return ArrayList<Any?>(kept)
    }

    private fun register(sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        val ok = HookRegistry.register(F, StoryFilterPolicy.SITE, sig, resolved, armed, reason)
        statuses[sig.substringAfter('(').trimEnd(')')] = when {
            !ok -> "DUP"
            armed -> "ARMED"
            else -> "MISSED"
        }
    }
}
