package com.bilipnp.app.feature.sponsor

/**
 * 一次判定结果。
 */
sealed interface SkipDecision {
    /** 需要跳转，且原因可解释（用于诊断与统计）。 */
    data class Skip(val toMs: Long, val segment: SkipSegment) : SkipDecision

    /** 进入静音片段：调用方把播放器音量压到 0（不 seek）。 */
    data class Mute(val segment: SkipSegment) : SkipDecision

    /** 离开静音片段：恢复原音量。 */
    data object Unmute : SkipDecision

    data object None : SkipDecision
}

/**
 * 跳过的**决策核心**：纯逻辑，无 Android 依赖，可在 JVM 上完整单测。
 *
 * 与宿主的耦合只有两处（在 [PlayerHook] 里）：
 * 1. 读当前播放位置；
 * 2. 执行一次 seek。
 *
 * 所有边界都在这里收敛：
 * - 只有 `AUTO_SKIP` 分类才产生跳转（`MANUAL_SKIP` / `SHOW_OVERLAY` 只用于画标注）；
 * - 短于 [minSegmentMs] 的片段忽略，避免"跳了个寂寞"；
 * - 同一片段只跳一次 —— seek 可能被宿主拒绝或位置回弹，
 *   没有这个闸门会变成"反复 seek"的死循环；
 * - 位置落在片段**中间**时是否跳过可配置（上游为独立开关）；
 * - 片段起点 2 秒窗口（上游 SEGMENT_START_WINDOW_MS）内也视为命中；
 * - MANUAL_SKIP 片段在 [manualCandidate] 中暴露，由调用方弹「跳过」动作提示。
 */
class SkipController(
    private val modeOf: (SponsorCategory) -> CategoryMode,
    private val minSegmentMs: Long = DEFAULT_MIN_SEGMENT_MS,
    private val skipWhenEnteringMiddle: Boolean = true,
    private val minimumDuration: (() -> Long)? = null,
) {
    private fun minDuration() = (minimumDuration?.invoke() ?: minSegmentMs).coerceAtLeast(0L)

    private var segments: List<SkipSegment> = emptyList()
    private val consumed = HashSet<String>()
    private var currentKey: String = ""

    /** 上游 PlayerUiInjector/SkipController 需要的回读状态：时长与最近位置。 */
    @Volatile
    var durationMs: Long = 0L
        private set

    @Volatile
    var lastPositionMs: Long = -1L
        private set

    private var prevPositionMs: Long = -1L
    private var prevAtMs: Long = 0L

    /** 当前是否处于「已静音」状态（只在状态翻转时给决策，见 `decideMute`）。 */
    private var mutedNow: Boolean = false

    /**
     * 静音总开关（由 [SponsorFeature] 注入 `Prefs.K_SPONSOR_MUTE`）。
     *
     * 用 lambda 而不是直接读 Prefs：`SkipController` 是纯逻辑类，JVM 单测里没有 Android SP，
     * 注入点让它可测。null = 不限制（单测默认）。
     */
    var muteEnabled: (() -> Boolean)? = null

    /** 切换视频/分 P 时调用，清空状态。 */
    fun onVideoChanged(bvid: String, cid: Long) {
        val key = "$bvid/$cid"
        if (key == currentKey) return
        currentKey = key
        segments = emptyList()
        consumed.clear()
        durationMs = 0L
        lastPositionMs = -1L
        prevPositionMs = -1L
        prevAtMs = 0L
    }

    /** 拿到新数据后调用。已消费的片段在切换视频前不会被重复跳过。 */
    fun onSegments(list: List<SkipSegment>) {
        segments = list
        // ★ 2026-11-01：数据版本 +1 —— 让 `SponsorUi.poke()` 知道「有新数据，必须重绘」。
        //   否则它靠「按钮组已挂 + 草稿未变」提前返回，标记永远画不出来。
        dataGeneration++
    }

    /** 片段数据版本（每次 [onSegments] 递增）。 */
    @Volatile
    var dataGeneration: Int = 0
        private set

    fun updateDuration(ms: Long) {
        durationMs = ms
    }

    /** 当前需要画在进度条上的片段（`DISABLED` 的分类不画）。 */
    fun overlaySegments(): List<SkipSegment> = segments.filter { modeOf(it) != CategoryMode.DISABLED }

    /** `activeBy` 过滤语义：非 DISABLED 且时长 ≥ 最短阈值。 */
    fun isActive(segment: SkipSegment): Boolean =
        modeOf(segment) != CategoryMode.DISABLED && segment.durationMs >= minDuration()

    /**
     * 判定当前位置是否需要跳转 / 静音。
     *
     * ★ 2026-10-31：按 [SkipSegment.action] 分流 ——
     * - `SKIP`（默认）：走原来的 seek 决策；
     * - `MUTE`：进片段返回 [SkipDecision.Mute]（调用方把音量压 0），出片段返回
     *   [SkipDecision.Unmute]；**不 seek**（画面照看，只是不听广告）；
     * - `FULL` / `POI`：不进自动决策（`FULL` 只在 UI 标注，`POI` 只做手动跳点）。
     */
    fun decide(positionMs: Long, nowMs: Long = System.currentTimeMillis()): SkipDecision {
        if (positionMs < 0L) return SkipDecision.None
        val elapsed = if (prevAtMs > 0L) (nowMs - prevAtMs).coerceAtLeast(0L) else null

        // 静音片的进入/退出先判：它与跳转是两套状态，且静音不会消费片段。
        val muteDecision = decideMute(positionMs)
        if (muteDecision != SkipDecision.None) {
            prevPositionMs = positionMs
            prevAtMs = nowMs
            lastPositionMs = positionMs
            return muteDecision
        }

        var decision: SkipDecision = SkipDecision.None
        for (s in segments) {
            if (s.action != ActionType.SKIP) continue
            if (s.durationMs < minDuration()) continue
            if (modeOf(s) != CategoryMode.AUTO_SKIP) continue
            if (s.uuid.isNotEmpty() && s.uuid in consumed) continue

            val inside = positionMs >= s.startMs && positionMs < s.endMs
            if (!inside) continue

            // 上游 shouldAutoSkip 语义：起点 2s 窗口内或连续播放进入才跳；
            // 深处中途进入（用户 seek 落入）遵循 skipWhenEnteringMiddle 开关。
            val deepInside = positionMs > s.startMs + SkipGate.SEGMENT_START_WINDOW_MS
            if (deepInside && !skipWhenEnteringMiddle) {
                val entered = SkipGate.enteredContinuously(
                    prevPositionMs.takeIf { it >= 0 }, positionMs, s.startMs, elapsed,
                )
                if (!entered) {
                    // ★ 2026-12-04 修：原来这里直接 `return SkipDecision.None`，跳过了函数
                    //   末尾的 prevPositionMs/prevAtMs 更新 ⇒ 下一拍 `enteredContinuously`
                    //   拿到的 previous 仍是旧采样点、elapsed 持续放大，连续播放判定永久失真
                    //   （关闭 `skip_on_seek` 后表现为「深处进入永不判定」）。
                    prevPositionMs = positionMs
                    prevAtMs = nowMs
                    lastPositionMs = positionMs
                    return SkipDecision.None
                }
            }

            if (s.uuid.isNotEmpty()) consumed += s.uuid
            decision = SkipDecision.Skip(s.endMs, s)
            break
        }
        prevPositionMs = positionMs
        prevAtMs = nowMs
        lastPositionMs = positionMs
        return decision
    }

    /**
     * 静音片的进入/退出判定（2026-10-31 新增）。
     *
     * 语义：**任一** `mute` 片段覆盖当前位置 ⇒ 应该静音；否则应该恢复。
     * 用 [mutedNow] 记住上一次给出的状态，只在**状态翻转**时返回决策，
     * 免得每个 tick 都调一次播放器 setVolume（那是高频路径）。
     *
     * `AUTO_SKIP` 分类才自动静音；`MANUAL_SKIP` 的静音片与手动跳过同样需要用户点一下
     * （这里简化为「只在 AUTO_SKIP 时自动静音」，与上游 `muteSegments` 默认行为一致）。
     */
    private fun decideMute(positionMs: Long): SkipDecision {
        if (muteEnabled != null && !muteEnabled!!.invoke()) return SkipDecision.None
        val hit = segments.firstOrNull { s ->
            s.action == ActionType.MUTE &&
                modeOf(s) == CategoryMode.AUTO_SKIP &&
                s.durationMs >= minDuration() &&
                positionMs >= s.startMs && positionMs < s.endMs
        }
        val shouldMute = hit != null
        if (shouldMute == mutedNow) return SkipDecision.None
        mutedNow = shouldMute
        return if (shouldMute && hit != null) SkipDecision.Mute(hit) else SkipDecision.Unmute
    }

    /**
     * MANUAL_SKIP 提示候选：当前位置命中的第一个手动片段（起点 2s 窗口内或
     * 连续播放进入；深处 seek 落入不提示，上游 shouldPresentManualNotice 同语义）。
     * 调用方负责同一片段的展示去重与离开后的 dismiss。
     */
    fun manualCandidate(positionMs: Long, nowMs: Long = System.currentTimeMillis(), includeSeekInside: Boolean = false): SkipSegment? {
        if (positionMs < 0L) return null
        val elapsed = if (prevAtMs > 0L) (nowMs - prevAtMs).coerceAtLeast(0L) else null
        for (s in segments) {
            if (s.durationMs < minDuration()) continue
            if (modeOf(s) != CategoryMode.MANUAL_SKIP) continue
            val inside = positionMs >= s.startMs && positionMs < s.endMs
            if (!inside) continue
            if (!includeSeekInside && positionMs > s.startMs + SkipGate.SEGMENT_START_WINDOW_MS) {
                val entered = SkipGate.enteredContinuously(
                    prevPositionMs.takeIf { it >= 0 }, positionMs, s.startMs, elapsed,
                )
                if (!entered) continue
            }
            return s
        }
        return null
    }

    /** 供宿主回读：跳转失败时撤销消费标记，允许下次重试。 */
    fun markFailed(segment: SkipSegment) {
        if (segment.uuid.isNotEmpty()) consumed -= segment.uuid
    }

    private fun modeOf(s: SkipSegment): CategoryMode {
        val cat = SponsorCategory.of(s.category)
        // 未知分类：保守处理为忽略，而不是当作默认开启
        return if (cat == null) CategoryMode.DISABLED else modeOf(cat)
    }

    companion object {
        /** 短于 1 秒的片段没有跳转价值，且常见于社区误标。 */
        const val DEFAULT_MIN_SEGMENT_MS = 1_000L
    }
}
