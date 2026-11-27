package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs

/**
 * 「长按播放速度」（批次23，site 113）的判据层。
 *
 * 上游 `patches/PlaybackSpeedPatch.kt` 是**编译期**注入：
 * ```java
 * @Keep public static float longPressSpeed(float speed) {
 *     if (speed == 2.0f || speed == 3.0f) return Settings.LongPressPlaybackSpeed();
 *     return speed;
 * }
 * ```
 * patcher 把宿主里「长按改速」的调用点改成先过这个方法。7.4.0 没有可注入的字节码，
 * 所以本模块用**运行期两段式**复刻同一语义：
 *
 * 1. 钩宿主 4 个长按手势 handler（[LongPressSpeedFeature.GESTURES]）的
 *    `onLongPress(MotionEvent)` —— 进入时打时间戳（不改行为）；
 * 2. 钩播放器核心 `tv.danmaku.biliplayerimpl.core.r0#b(F)`（改速入口；
 *    dxq 实测签名 `b(F)V`，`0x1` = public）—— 时间戳新鲜且请求值恰好是 2x/3x 时，
 *    把参数换成用户设定值。
 *
 * 与上游的差异（如实写明）：
 * - 上游是「编译器级精确替换」，本模块靠「长按后 ≤[MARKER_TTL_MS] 内出现的 2x/3x 改速请求」
 *   这一时序特征判定；用户在这 400ms 内手动点 2x 也会被改写（极端场景，代价仅一次改速）；
 * - 上游允许任意浮点值，本模块给六档固定档位（与「视频默认播放速度」的取值风格一致）。
 */
internal object LongPressSpeedPolicy {

    internal const val SITE = 113

    internal const val SIG = "roam.player.long_press_speed(onLongPress marker + r0#b(F))"

    internal const val KEY = Prefs.K_ROAM_LONG_PRESS_SPEED

    /** `"0"` = 关闭。 */
    internal const val OFF = "0"

    /** 长按后多久内出现的改速请求算「长按触发」。 */
    internal const val MARKER_TTL_MS = 400L

    /** 宿主长按默认用的两档速度（上游判据逐字：`speed == 2.0f || speed == 3.0f`）。 */
    internal val HOST_LONG_PRESS_SPEEDS = floatArrayOf(2.0f, 3.0f)

    internal val CHOICES: Array<CharSequence> =
        arrayOf(OFF, "1.5", "2.0", "2.5", "3.0", "4.0")

    internal val CHOICE_LABELS: Array<CharSequence> =
        arrayOf("关闭（长按沿用宿主默认）", "1.5x", "2.0x", "2.5x", "3.0x", "4.0x")

    internal val KEYS: List<String> = listOf(KEY)

    /** 解析设定值：非法/非正/关闭一律 null（= 本项零动作）。 */
    internal fun parse(raw: String?): Float? {
        val v = raw?.trim()?.toFloatOrNull() ?: return null
        return if (v > 0f) v else null
    }

    /** 该请求值是否属于「宿主长按会用到的默认档」。 */
    internal fun isLongPressDefaultSpeed(incoming: Float): Boolean =
        HOST_LONG_PRESS_SPEEDS.any { it == incoming }

    /**
     * 是否要把这次改速请求换成用户设定值。
     *
     * @param markerAgeMs 距最近一次长按的时间；负值表示还没有长按记录。
     */
    internal fun shouldOverride(
        enabled: Boolean,
        configured: Float?,
        incoming: Float,
        markerAgeMs: Long,
    ): Boolean {
        if (!enabled) return false
        if (configured == null) return false
        if (markerAgeMs < 0L || markerAgeMs > MARKER_TTL_MS) return false
        if (!isLongPressDefaultSpeed(incoming)) return false
        // 设定值与宿主默认档相同：没必要改写（写回去也只多一次调用）
        return configured != incoming
    }

    internal fun describe(configured: Float?): String =
        if (configured == null) "off" else "long-press -> ${trimFloat(configured)}x"

    /** `2.0f -> "2"`、`1.5f -> "1.5"`（只用于描述，不参与判定）。 */
    internal fun trimFloat(v: Float): String =
        if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString()

    internal fun versionNote(): String =
        "7.4.0: 上游是编译期注入 longPressSpeed(speed)（2.0f/3.0f 时替换），" +
            "本模块改为运行期两段式：onLongPress 打时间戳 + r0#b(F) 改速入口就近替换（TTL ${MARKER_TTL_MS}ms）。" +
            "半装：靠时序特征判定，长按后 400ms 内手动选 2x/3x 也会被改写一次。"
}
