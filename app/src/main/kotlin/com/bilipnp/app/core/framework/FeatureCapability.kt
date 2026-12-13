package com.bilipnp.app.core.framework

import com.bilipnp.app.core.resolve.AnchorResolver
import com.bilipnp.app.core.resolve.GeneratedAnchors
import com.bilipnp.app.core.util.Logger

/**
 * feature 级能力矩阵（2026-12-13）。
 *
 * ## 要解决什么
 *
 * 现在「这个版本能不能用」只有两档：全局版本门（`HostVersion.V1_SUPPORTED`）
 * 和 `entryOnly` 手工白名单。2026-12-13 起只适配 9.21.0，新版本来了仍然只有
 * 两种选择：全量拒装，或全量放行后看着一堆 MISSED 猜哪条链路残了。
 *
 * 能力矩阵把粒度下沉到 feature：每个 feature 用 `HookRegistry` 的
 * `armed/total` 算一个等级，日志里一眼看到「谁全中、谁半残、谁全灭」。
 *
 * ## 当前只做观测，不参与放行
 *
 * 放行决策需要真机逐 feature 验证（armed ≠ 行为正确），所以本对象**不**被
 * `Module` 用来决定装不装，只在装完后打一行汇总。等积累几个版本的
 * `capability` 日志，再讨论「按等级放行」。
 *
 * ## 阈值为什么不是「全中」
 *
 * `armed == total` 是最诚实的 FULL，但宿主每个版本都会漂几条边缘站点
 * （例如 `adblock` 149 个站点里 25 条是 R8 改名后的已知 MISS）。
 * 因此允许「≥95% 且样本 ≥5」也算 FULL —— 再低就必须人工看
 * `reportOf(feature)`，不能让计数掩盖残。
 */
object FeatureCapability {

    enum class Level { FULL, PARTIAL, NONE, UNKNOWN }

    /** FULL 的宽松阈值（仅当 total ≥ [FULL_MIN_SITES] 时生效）。 */
    private const val FULL_RATIO = 0.95
    private const val FULL_MIN_SITES = 5

    /** 单个 feature 的等级。 */
    fun of(feature: String): Level {
        val (armed, total) = HookRegistry.statsOf(feature)
        if (total == 0) return Level.UNKNOWN
        if (armed == total) return Level.FULL
        if (armed == 0) return Level.NONE
        if (total >= FULL_MIN_SITES && armed.toDouble() / total >= FULL_RATIO) return Level.FULL
        return Level.PARTIAL
    }

    /**
     * 关键锚点是否全部解析成功（2026-12-13）。
     *
     * `of()` 按站点总数算，可能「95% 命中但缺的正是核心」——`HookRegistry` 注释里的
     * A5 教训。这里单独看 `anchors/anchors.json` 里标了 `critical: true` 的锚点：
     *
     * @return null = 本 feature 没标 critical（不参与判定）；
     *   true = 全部 resolved；false = 有任一未解析/未命中。
     */
    fun criticalOf(feature: String): Boolean? {
        val specs = GeneratedAnchors.of(feature).filter { it.critical }
        if (specs.isEmpty()) return null
        return specs.all { AnchorResolver.resultOf(it.id)?.resolved == true }
    }

    /**
     * 核心锚点缺失的 feature 列表（2026-12-13「装 + 提示」策略）。
     *
     * 产品决定：critical 缺失**不阻断装钩**，只提示 —— 拦掉整个 feature 的代价
     * 比「部分功能失效」更大，而且用户能自己决定要不要降级宿主。
     */
    fun warnings(): List<String> = HookRegistry.ALL_FEATURES
        .filter { criticalOf(it) == false }
        .sorted()

    /** 逐 feature 一行；失败分类取自 [HookRegistry.statsByKind]。 */
    fun report(): String = buildString {
        append("capability:")
        val byKind = HookRegistry.statsByKind()
        for (f in HookRegistry.ALL_FEATURES.sorted()) {
            val (armed, total) = HookRegistry.statsOf(f)
            append("\n  ").append(pad(of(f))).append(' ').append(f)
            append(" armed=").append(armed).append('/').append(total)
            if (total == 0) {
                append(" (no site)")
            } else if (armed < total) {
                val missed = total - armed
                append(" missed=").append(missed)
            }
            // 关键锚点：null = 本 feature 没标 critical，不参与判定
            append(" critical=").append(
                when (criticalOf(f)) {
                    null -> "NA"
                    true -> "OK"
                    false -> "MISS"
                },
            )
        }
        if (byKind.isNotEmpty()) {
            append("\n  kinds=")
            append(
                byKind.entries.sortedBy { it.key.name }
                    .joinToString(",") { "${it.key.name}:${it.value}" },
            )
        }
    }

    /** 打一行汇总（entryOnly 与完整路径装完后各一次）。 */
    fun log() {
        Logger.i("capability", report())
    }

    private fun pad(level: Level): String = when (level) {
        Level.FULL -> "FULL   "
        Level.PARTIAL -> "PARTIAL"
        Level.NONE -> "NONE   "
        Level.UNKNOWN -> "UNKNOWN"
    }
}
