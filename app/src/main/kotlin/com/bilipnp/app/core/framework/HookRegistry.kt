package com.bilipnp.app.core.framework

import com.bilipnp.app.core.util.Logger
import java.util.Locale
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
 *    必须强行裁定唯一语义，否则同名回调在两条链上行为不一致。
 *
 * ⇒ 本表的职责收敛为**只做登记 + 观测**，链交给框架。
 *
 * ⚠️ id 静默覆盖（架构评审 A2）：官方语义为「同一模块在同一可执行体上，
 * **同 id 的新 hook 会原子替换旧 hook，旧 handle 立即失效**」—— 无异常、无日志，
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

    /**
     * 装钩失败的**结构化分类**（2026-12-13）。
     *
     * 为什么需要：`reason` 原本是自由字符串，`armed=14` 这类聚合门在「丢了 2 个装钩点」时
     * 仍会通过（本类注释里自己写过这条教训）。分类之后，`statsByKind()` 能回答
     * 「这个版本是类名漂了（NO_CLASS）还是方法签名变了（NO_METHOD）」——
     * 这是后续能力矩阵（FULL / PARTIAL / NONE）的输入。
     *
     * 迁移策略：353 处旧调用保持 `String` 重载（归为 [RAW]），按 feature 逐步迁移；
     * 未迁移的不会被误分类，只是统计里算作 `RAW`。
     */
    enum class ReasonKind {
        /** 成功挂上。 */
        ARMED,
        /** 类不存在（R8 改名 / 整类移除）。 */
        NO_CLASS,
        /** 类在，但方法/签名找不到。 */
        NO_METHOD,
        /** 方法是 abstract，框架不能 hook。 */
        ABSTRACT,
        /** 装钩过程抛异常。 */
        THREW,
        /** 版本门 / 进程门 / 开关主动拒绝。 */
        GATE,
        /** 开关关闭，主动不装（不是失败）。 */
        DISABLED,
        /** 锚点解析未命中（类/方法都可能）。 */
        MISS,
        /** 旧调用点的自由字符串，未结构化。 */
        RAW,
    }

    /** 结构化原因：`kind` 供统计，`text` 供人读（日志/菜单原样展示）。 */
    data class Reason(val kind: ReasonKind, val text: String) {
        override fun toString(): String = text

        companion object {
            fun raw(text: String) = Reason(ReasonKind.RAW, text)
            fun armed(text: String) = Reason(ReasonKind.ARMED, text)
            fun noClass(name: String) = Reason(ReasonKind.NO_CLASS, "class not found: $name")
            fun noMethod(sig: String) = Reason(ReasonKind.NO_METHOD, "method not found: $sig")
            fun abstractMethod(sig: String) = Reason(ReasonKind.ABSTRACT, "abstract method: $sig")
            fun threw(sig: String, t: Throwable) =
                Reason(ReasonKind.THREW, "$sig threw ${t.javaClass.simpleName}: ${t.message}")
            fun gate(text: String) = Reason(ReasonKind.GATE, text)
            fun disabled(text: String) = Reason(ReasonKind.DISABLED, text)
            fun miss(text: String) = Reason(ReasonKind.MISS, text)
        }
    }

    /**
     * 旧字符串 reason → 结构化 [ReasonKind]（2026-12-16）。
     *
     * 245 处 `register(...)` 里绝大多数仍走字符串重载；如果继续一律归 `RAW`，
     * `statsByKind()` 的分布图就只有一个柱子，「类名漂了」和「签名变了」分不出来。
     *
     * 这是一层**过渡分类器**：新代码请直接用 [Reason] 的结构化工厂；旧代码不改，
     * 由本函数按 reason 文本 + resolved/armed 判定。判断顺序按「强特征优先」：
     * 异常 > 抽象 > 主动关闭 > 版本/进程门 > 锚点未命中 > 类/方法缺失 > RAW。
     */
    internal fun classifyLegacy(text: String, resolved: Boolean, armed: Boolean): ReasonKind {
        if (armed) return ReasonKind.ARMED
        val t = text.lowercase(Locale.ROOT)
        if (t.contains("duplicate")) return ReasonKind.RAW
        if (t.contains("abstract")) return ReasonKind.ABSTRACT
        if (t.contains("threw") || t.contains("exception") || t.contains("failed") ||
            t.contains("error:")
        ) {
            return ReasonKind.THREW
        }
        if (t.contains("disabled") || t.contains("switch off") ||
            t.contains("no filter configured") || t.contains("已关闭") || t.contains("主动关闭")
        ) {
            return ReasonKind.DISABLED
        }
        if (t.contains("gate") || t.contains("blocked") || t.contains("not supported") ||
            t.contains("unsupported") || t.contains("version") || t.contains("proc") ||
            t.contains("总闸")
        ) {
            return ReasonKind.GATE
        }
        if (t.contains("anchor") && (t.contains("miss") || t.contains("unresolved"))) {
            return ReasonKind.MISS
        }
        if (t.contains("class not found") || t.contains("no class") || t.contains("class missing")) {
            return ReasonKind.NO_CLASS
        }
        // 旧注释式 reason：`7.4.0 anchors absent: ... class ... 0-hit` / `no descriptors`
        // 说的是「这些类/描述符在宿主里不存在」，不是方法签名漂移。
        if (t.contains("anchors absent") || t.contains("descriptor") || t.contains("not found on host") ||
            t.contains("0-hit")
        ) {
            return ReasonKind.NO_CLASS
        }
        // 「已被新路径取代」= 主动不装，不是失败。
        if (t.contains("superseded")) return ReasonKind.DISABLED
        if (t.contains("not found") || t.contains("absent") || t.contains("missing") ||
            t.contains("no such") || t.contains("unresolved") || t.contains("unavailable") ||
            t.contains("unhooked") || t.contains("no method")
        ) {
            // `hasHonor() not found` / `X#y not found` / `no (JSONArray)->List method` 算方法；
            // `viewunite package ... absent` / `class not found` 算类。
            val methodish = t.contains("#") || t.contains("(") || t.contains("method") ||
                t.contains("signature") || t.contains("overload") ||
                Regex("""\b[a-z][a-z0-9_]*\s+(not found|absent|missing)""").containsMatchIn(t)
            return if (methodish) ReasonKind.NO_METHOD else ReasonKind.NO_CLASS
        }
        if (!resolved) return ReasonKind.MISS
        return ReasonKind.RAW
    }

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
        /** 结构化分类（旧调用点默认 [ReasonKind.RAW]）。 */
        val kind: ReasonKind = if (armed) ReasonKind.ARMED else ReasonKind.RAW,
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    /** 已注册 id 的唯一性守卫：同 id 二次注册是**编程错误**，必须 fail-loud。 */
    private val claimedIds = ConcurrentHashMap.newKeySet<String>()

    /**
     * 已输出过的条目 id（2026-12-13 日志收敛）。
     *
     * 现状：`report()` 被 50+ 个 feature 各调一次，每次遍历**全部** entries 拼字符串；
     * 而 `Logger.MAX_PLAIN_LEN = 8192`，全量报告超长会被整条降级成
     * `<redacted len=...>` —— 既刷屏又看不到内容。
     *
     * 改为「只输出自上次以来新增的条目」：调用点零改动，总输出量等于原来的一次全量，
     * 且每条只出现一次。`reportOf(feature)` 仍保留全量语义（菜单/手动排查用）。
     */
    private val reportedIds = ConcurrentHashMap.newKeySet<String>()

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
    ): Boolean = register(
        feature, siteIndex, targetSig, resolved, armed,
        Reason(classifyLegacy(reason, resolved, armed), reason),
        update,
    )

    /**
     * 结构化重载（2026-12-13）：`kind` 参与 [statsByKind] 统计，`text` 原样进日志。
     *
     * 旧调用点仍走上面的 `String` 版本，行为不变；迁移按 feature 逐步进行。
     */
    fun register(
        feature: String,
        siteIndex: Int,
        targetSig: String,
        resolved: Boolean,
        armed: Boolean,
        reason: Reason,
        update: Boolean = false,
    ): Boolean {
        val id = makeId(feature, siteIndex, targetSig)
        if (!claimedIds.add(id)) {
            if (!update) {
                // fail-loud：同 id 会让框架**静默替换**已有 hook，绝不能放过
                Logger.e("hook", "DUPLICATE hook id=$id feature=$feature site=$siteIndex")
                return false
            }
            entries[id] = Entry(id, feature, siteIndex.toString(), resolved, armed, reason.text, reason.kind)
            Logger.i(
                "hook",
                "update id=$id site=$siteIndex -> ${if (armed) "ARMED" else "MISSED"} : $reason",
            )
            return true
        }
        entries[id] = Entry(id, feature, siteIndex.toString(), resolved, armed, reason.text, reason.kind)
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
        val all = entries.values
        val fresh = all.filter { it.id !in reportedIds }
        if (fresh.isNotEmpty()) reportedIds.addAll(fresh.map { it.id })
        val armed = all.count { it.armed }
        val sb = StringBuilder("hook report: armed=$armed/${all.size}")
        // 失败分类：一眼看出这个版本是「类名漂了」还是「方法签名变了」。
        val missedKinds = all.filter { !it.armed }.groupingBy { it.kind }.eachCount()
        if (missedKinds.isNotEmpty()) {
            sb.append(" missed=")
            sb.append(
                missedKinds.entries.sortedBy { it.key.name }
                    .joinToString(",") { "${it.key.name}:${it.value}" },
            )
        }
        if (fresh.isEmpty()) return sb.toString()
        // 单次最多列 60 条：再长就有被 Logger 降级的风险（MAX_PLAIN_LEN=8192），
        // 明细仍可用 reportOf(feature) 查。
        var shown = 0
        for (f in fresh.map { it.feature }.distinct().sorted()) {
            val mine = fresh.filter { it.feature == f }.sortedBy { it.site }
            sb.append("\n  [$f] armed=${mine.count { it.armed }}/${mine.size} (new)")
            for (e in mine) {
                if (shown >= MAX_REPORT_LINES) {
                    sb.append("\n    … (+").append(fresh.size - shown).append(" more, see reportOf)")
                    return sb.toString()
                }
                sb.append("\n    - ${e.site} ${if (e.armed) "ARMED" else "MISSED"} : ${e.reason}")
                shown++
            }
        }
        return sb.toString()
    }

    /** (已 armed, 已登记总数) —— 供模块菜单显示一行摘要；明细仍看 [report]。 */
    fun stats(): Pair<Int, Int> = entries.values.count { it.armed } to entries.size

    /**
     * 按结构化原因聚合的失败分布（2026-12-13）。
     *
     * 能力矩阵的输入：`NO_CLASS` 多 = R8 改名/整类移除；`NO_METHOD` 多 = 方法签名漂移；
     * `GATE`/`DISABLED` 多 = 版本门或开关主动拒绝，不是适配问题。
     */
    fun statsByKind(): Map<ReasonKind, Int> = entries.values.groupingBy { it.kind }.eachCount()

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
            // 未装的条目带上结构化原因，一眼能看出是「类名漂了」还是「签名变了」。
            append(if (e.armed) "ARMED  " else "MISSED[" + e.kind.name + "] ")
            append('#').append(e.site).append("  ").append(e.reason).append('\n')
        }
    }

    fun clear() {
        entries.clear()
        claimedIds.clear()
        reportedIds.clear()
    }

    /** 单次 [report] 最多列出的明细条数（防止超长被 Logger 降级）。 */
    private const val MAX_REPORT_LINES = 60
}
