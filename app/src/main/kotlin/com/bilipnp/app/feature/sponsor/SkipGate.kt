package com.bilipnp.app.feature.sponsor

/**
 * 跳过判定门（上游 BiliSponsorSkip `SkipController.kt` 尾部纯函数语义移植）：
 * - [shouldAutoSkip]：自动跳过（AUTO_SKIP 分类）是否生效；
 * - [shouldPresentManualNotice]：MANUAL_SKIP 分类是否弹「跳过」操作提示；
 * - [enteredContinuously]：播放位置是否**连续播放**进入片段（非用户 seek 跳入）。
 *
 * 连续播放判定（上游常量原样）：长按倍速最多 3×，留少量容差；
 * 两次采样间隔超过 5s 视为不连续（可能 seek 过）。
 */
internal object SkipGate {

    const val MAX_CONTINUOUS_PLAYBACK_RATE = 3L
    const val CONTINUOUS_PLAYBACK_TOLERANCE_MS = 750L
    const val MAX_CONTINUOUS_SAMPLE_GAP_MS = 5_000L
    const val SEGMENT_START_WINDOW_MS = 2_000L



    fun enteredContinuously(
        previousPositionMs: Long?,
        currentPositionMs: Long,
        segmentStartMs: Long?,
        elapsedMs: Long?,
    ): Boolean {
        if (
            previousPositionMs == null ||
            segmentStartMs == null ||
            elapsedMs == null ||
            elapsedMs !in 1..MAX_CONTINUOUS_SAMPLE_GAP_MS ||
            previousPositionMs >= segmentStartMs ||
            currentPositionMs < segmentStartMs
        ) return false

        val advancedMs = currentPositionMs - previousPositionMs
        val maximumContinuousAdvanceMs =
            elapsedMs * MAX_CONTINUOUS_PLAYBACK_RATE + CONTINUOUS_PLAYBACK_TOLERANCE_MS
        return advancedMs in 0..maximumContinuousAdvanceMs
    }
}
