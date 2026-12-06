package com.bilipnp.app.feature.roam.sync

/**
 * 「拉取数据」同步引擎的公共模型（2026-12-05）。
 *
 * 两个入口共用一套状态机：
 * - 本地装扮库：官方目录 + `suit/detail` 逐条核验（去空壳）；
 * - 收藏集卡面：官方 `sort_type=0` 目录 + `lottery/detail/v2` 卡面核验。
 *
 * 设计口径见 `docs/2026-12-05_装扮库与收藏集_拉取数据方案.md`。
 */

/** 拉取模式。 */
internal enum class SyncMode(val key: String, val label: String) {
    /** 只核验新增 / 过期 / 上次失败的条目。 */
    INCREMENTAL("incremental", "仅增量"),

    /** 全部候选逐条核验。 */
    FULL("full", "全量核验"),
    ;

    companion object {
        fun of(key: String?): SyncMode =
            entries.firstOrNull { it.key == key } ?: INCREMENTAL
    }
}

/** 任务阶段。 */
internal enum class SyncPhase(val label: String) {
    IDLE("空闲"),
    SCAN("扫描目录"),
    DIFF("合并去重"),
    VERIFY("核验详情"),
    COMMIT("提交结果"),
    PAUSED("已暂停"),
    STOPPED("已停止"),
    CANCELLED("已取消"),
    FAILED("失败"),
    DONE("完成"),
    ;

    /** 是否属于「任务还活着」的阶段。 */
    val busy: Boolean get() = this == SCAN || this == DIFF || this == VERIFY || this == COMMIT

    /** 是否属于「有结果但不在跑」。 */
    val finished: Boolean get() = this == STOPPED || this == CANCELLED || this == FAILED || this == DONE
}

/**
 * 进度快照（UI 每秒读一次，纯内存，不碰文件）。
 */
internal data class SyncSnapshot(
    val kind: String = "",
    val mode: SyncMode = SyncMode.INCREMENTAL,
    val phase: SyncPhase = SyncPhase.IDLE,
    val done: Int = 0,
    val total: Int = 0,
    val ok: Int = 0,
    val empty: Int = 0,
    val failed: Int = 0,
    val skipped: Int = 0,
    val added: Int = 0,
    val updated: Int = 0,
    val currentId: Long = 0L,
    val currentName: String = "",
    val startedAt: Long = 0L,
    val updatedAt: Long = 0L,
    /** 最近 30 秒的平均速度（条/秒）。 */
    val rate: Double = 0.0,
    /** 预计剩余秒数；0 = 未知。 */
    val etaSec: Long = 0L,
    val message: String = "",
    /** 暂停原因（自动暂停时给用户看）。 */
    val pauseReason: String = "",
    /** 是否是「被限速后自动暂停」（到点会自动继续）。 */
    val autoPaused: Boolean = false,
    /** 自动恢复倒计时（秒）；0 = 不会自动恢复。 */
    val autoResumeInSec: Long = 0L,
    /** 扫描/合并阶段已收条目数（此时 total 还是 0，不能显示 0%）。 */
    val scanned: Int = 0,
    /** true = 还不知道总量（SCAN/DIFF），进度条应显示「来回扫」而不是 0%。 */
    val indeterminate: Boolean = false,
) {
    val percent: Int get() = if (total <= 0) 0 else ((done.toLong() * 100L) / total).toInt().coerceIn(0, 100)
    val active: Boolean get() = phase.busy || phase == SyncPhase.PAUSED
}

/** 一条核验结果（journal 一行）。 */
internal data class JournalEntry(
    val id: Long,
    val ok: Boolean,
    val name: String = "",
    val cover: String = "",
    val parts: String = "",
    val hasPkg: Boolean = false,
    /** 装扮：suit / single；收藏集：ok / empty。 */
    val kind: String = "",
    val cards: Int = 0,
    val at: Long = System.currentTimeMillis(),
)

/** 目录里的一条候选。 */
internal data class Candidate(
    val id: Long,
    val name: String,
    /** catalog（在线目录）/ legacy（旧索引）/ preset（内置预置）。 */
    val source: String = "catalog",
    val cover: String = "",
    val lotteryId: Long = 0L,
    val sold: String = "",
)

/** 确认弹窗用的预算。 */
internal data class SyncBudget(
    val requests: Int,
    val minutes: Int,
    val mb: Int,
    val note: String = "",
)

/** 断点恢复信息。 */
internal data class RestoreInfo(
    val kind: String,
    val mode: SyncMode,
    val phase: SyncPhase,
    val done: Int,
    val total: Int,
    val updatedAt: Long,
)

/** 一次核验的结果分类。 */
internal enum class VerifyKind {
    OK,
    EMPTY,
    /** 被限速（412）：不能当空壳，留待重试。 */
    THROTTLED,
    /** 网络/解析失败：留待重试。 */
    FAILED,
}

internal data class VerifyResult(
    val kind: VerifyKind,
    val name: String = "",
    val cover: String = "",
    val parts: String = "",
    val hasPkg: Boolean = false,
    val detailKind: String = "",
    val cards: Int = 0,
    val message: String = "",
)

/** 任务种类 → 给人看的名字。 */
internal fun kindLabel(kind: String): String = when (kind) {
    "skin" -> "本地装扮库"
    "dcard" -> "收藏集卡面"
    else -> kind
}
