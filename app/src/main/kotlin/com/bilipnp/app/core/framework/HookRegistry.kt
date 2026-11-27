package com.bilipnp.app.core.framework

import com.bilipnp.app.core.util.Logger
import java.util.concurrent.ConcurrentHashMap

/**
 * Hook 注册表（技术方案 §3.5，**机制已推翻重做**）。
 *
 * ⚠️ 历史教训：本表最初的设计是「同一 `Method` 的多条 hook **串成一条
 * `intercept` 链**」。该立论前提**已被证伪**：
 *
 * 1. libxposed 框架**本身**就支持同一 `Method` 上挂多条 hook，并**按
 *    `setPriority` 定序**，无需自建单链。
 * 2. 自建单链会**丧失逐 hook 摘钩能力** —— `HookHandle.unhook()` 是已验证的
 *    收益来源（省过桥 + 省该方法的 deopt 税，而 deopt 代价由**所有调用方共担**）。
 * 3. 两来源的 `proceed` 语义**恰好相反**（bili-hook 无改动走 `chain.proceed()`；
 *    bili-part-fix 总是 `chain.proceed(chain.getArgs().toArray())`），自建单链
 *    必须强行裁定唯一语义，否则同名回调在两条链上行为不一致。
 *
 * ⇒ 本表的职责收敛为**只做登记 + 观测**，链交给框架。
 *
 * ⚠️ id 静默覆盖（架构评审 A2）：官方语义为「同一模块在同一可执行体上，
 * **同 id 的新 hook 会原子替换旧 hook，旧 handle 立即失效**」—— 无异常、无日志，
 * 表现为「某功能莫名失效」。而 bili-hook 的 `HookRuntime` **完全不 setId**，
 * bili-part-fix 的 id 里**含 callback 类名**，两套策略不能直接混用。
 * ⇒ 本模块统一用 [makeId]，并在注册期做**唯一性断言**，重复即 fail-loud。
 */
object HookRegistry {

    const val FEATURE_ADBLOCK = "adblock"
    const val FEATURE_QUALITY = "quality"
    const val FEATURE_SPONSOR = "sponsor"
    const val FEATURE_COMPAT = "compat"
    const val FEATURE_ROAM = "roam"
    const val FEATURE_ENTRY = "entry"

    val ALL_FEATURES: Set<String> =
        setOf(FEATURE_ADBLOCK, FEATURE_QUALITY, FEATURE_SPONSOR, FEATURE_COMPAT, FEATURE_ROAM, FEATURE_ENTRY)

    /** 单个装钩点的登记结果。 */
    data class Entry(
        val id: String,
        val feature: String,
        val site: String,
        /** 目标解析结果：resolved 才能装。 */
        val resolved: Boolean,
        /** 是否真的 armed（已挂上）。 */
        val armed: Boolean,
        /** 未装的真实原因 —— 必须逐条可读，不得被聚合计数掩盖。 */
        val reason: String,
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    /** 已注册 id 的唯一性守卫：同 id 二次注册是**编程错误**，必须 fail-loud。 */
    private val claimedIds = ConcurrentHashMap.newKeySet<String>()

    /**
     * id 规范：`featureId + '.' + siteIndex + '.' + 目标签名哈希`。
     *
     * 不用「类.方法」粒度 —— 两个 feature 钩同一方法时会**静默互相覆盖**。
     */
    fun makeId(feature: String, siteIndex: Int, targetSig: String): String =
        "$feature.$siteIndex.${targetSig.hashCode().toUInt().toString(16)}"

    /**
     * 登记一个装钩点。
     *
     * @param update 允许用同一个 id **改写**已有登记（运行期解析出实现类后补挂的场景，见
     *   `feature/adblock/AbConfigFeature.kt`）。默认 false：同 id 二次注册是编程错误。
     *   只有「同一个 site 的登记结论在运行期被推翻」时才传 true —— 让面板上的
     *   `MISSED` 变成真实的 `ARMED`，而不是靠一条日志让人去猜。
     * @return true 表示登记成功（含 [update] 的改写）；false 表示 id 重复且未允许改写。
     */
    fun register(
        feature: String,
        siteIndex: Int,
        targetSig: String,
        resolved: Boolean,
        armed: Boolean,
        reason: String,
        update: Boolean = false,
    ): Boolean {
        val id = makeId(feature, siteIndex, targetSig)
        if (!claimedIds.add(id)) {
            if (!update) {
                // fail-loud：同 id 会让框架**静默替换**已有 hook，绝不能放过
                Logger.e("hook", "DUPLICATE hook id=$id feature=$feature site=$siteIndex")
                return false
            }
            entries[id] = Entry(id, feature, siteIndex.toString(), resolved, armed, reason)
            Logger.i(
                "hook",
                "update id=$id site=$siteIndex -> ${if (armed) "ARMED" else "MISSED"} : $reason",
            )
            return true
        }
        entries[id] = Entry(id, feature, siteIndex.toString(), resolved, armed, reason)
        return true
    }

    /**
     * 逐 feature × 逐锚点的安装报告（技术方案 §3.5 诊断粒度）。
     *
     * ★ 为什么不能只报聚合计数：架构评审 A5 实测 `qualityHooks < 3` 这类聚合门
     * 会在"丢了 2 个装钩点"时**仍然通过** —— 计数达标，功能已残。
     * 因此报告必须逐锚点列出 resolved/missed。
     */
    fun report(): String {
        val sb = StringBuilder("hook report:")
        for (f in ALL_FEATURES.sorted()) {
            val mine = entries.values.filter { it.feature == f }
            if (mine.isEmpty()) {
                sb.append("\n  [$f] (no site registered)")
                continue
            }
            val armed = mine.count { it.armed }
            sb.append("\n  [$f] armed=$armed/${mine.size}")
            for (e in mine.sortedBy { it.id }) {
                sb.append("\n    - ${e.site} ${if (e.armed) "ARMED" else "MISSED"} : ${e.reason}")
            }
        }
        return sb.toString()
    }

    /** (已 armed, 已登记总数) —— 供模块菜单显示一行摘要；明细仍看 [report]。 */
    fun stats(): Pair<Int, Int> = entries.values.count { it.armed } to entries.size

    /** 单个 feature 的装钩点统计（模块菜单每个功能子页各显示自己那一份）。 */
    fun statsOf(feature: String): Pair<Int, Int> {
        val list = entries.values.filter { it.feature == feature }
        return list.count { it.armed } to list.size
    }

    /** 单个 feature 的逐锚点明细（菜单里点开看）。 */
    fun reportOf(feature: String): String = buildString {
        val list = entries.values.filter { it.feature == feature }.sortedBy { it.site }
        if (list.isEmpty()) {
            append("（本进程没有为 ").append(feature).append(" 注册任何装钩点）")
            return@buildString
        }
        for (e in list) {
            append(if (e.armed) "ARMED  " else "MISSED ")
            append('#').append(e.site).append("  ").append(e.reason).append('\n')
        }
    }

    fun clear() {
        entries.clear()
        claimedIds.clear()
    }
}
