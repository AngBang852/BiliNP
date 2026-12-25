package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs

/**
 * 播放倍速相关的**纯逻辑**（2026-12-24）：
 *
 * - 「默认倍速」：进入播放页（新建播放器实例）时把常驻倍速设成用户选的档位
 *   （由 [PlaybackSpeedFeature] 的 `PlaySpeedManagerImpl.<init>` 钩写入 StateFlow `a`）；
 * - 「长按加速倍速」：长按屏幕的临时加速倍率（宿主默认 2x / 3x）。
 *
 * 两个档位都用字符串存（`"0"` = 关闭，其它 = 倍速数值），
 * 与项目里「清晰度 / 超分目标」同一形态：值即档位，读不到就是不改。
 */
internal object PlaybackSpeedPolicy {

    /** 关闭（不覆盖宿主）。 */
    const val OFF = "0"

    /** 圆点单选的档位文案。 */
    val LABELS: Array<CharSequence> = arrayOf(
        "关闭", "0.5x", "0.75x", "1.0x", "1.25x", "1.5x", "2.0x", "2.5x", "3.0x",
    )

    /** 与 [LABELS] 一一对应的存储值。 */
    val VALUES: Array<CharSequence> = arrayOf(
        OFF, "0.5", "0.75", "1.0", "1.25", "1.5", "2.0", "2.5", "3.0",
    )

    /** 解析存储值 → 倍速；`"0"` / 空 / 非法 / 非正数一律 null（= 不改）。 */
    fun parse(spec: String?): Float? {
        val t = spec?.trim().orEmpty()
        if (t.isEmpty() || t == OFF) return null
        val v = t.toFloatOrNull() ?: return null
        return if (v > 0f) v else null
    }

    /** 默认倍速（null = 不改）。读取失败（Prefs 未 init）也返回 null。 */
    fun defaultSpeed(): Float? = runCatching {
        parse(Prefs.string(Prefs.K_ROAM_PLAYER_DEFAULT_SPEED, OFF))
    }.getOrNull()

    /** 长按加速倍速（null = 不改）。 */
    fun longPressSpeed(): Float? = runCatching {
        parse(Prefs.string(Prefs.K_ROAM_PLAYER_LONG_PRESS_SPEED, OFF))
    }.getOrNull()

    /** 诊断用：默认倍速的原始存储值。 */
    fun rawDefaultSpec(): String = runCatching {
        Prefs.string(Prefs.K_ROAM_PLAYER_DEFAULT_SPEED, OFF)
    }.getOrDefault("?")

    /** 诊断用：长按加速倍速的原始存储值。 */
    fun rawLongPressSpec(): String = runCatching {
        Prefs.string(Prefs.K_ROAM_PLAYER_LONG_PRESS_SPEED, OFF)
    }.getOrDefault("?")

    /** 宿主长按加速用的就是这两档；只有这两个值才认为「这一次改速是长按触发的」。 */
    fun isLongPressSpeed(v: Float): Boolean = v == 2f || v == 3f

    /** 倍速 → `1.5x` 这种文案。 */
    fun format(v: Float): String {
        val rounded = Math.round(v * 100f) / 100f
        return if (rounded == Math.floor(rounded.toDouble()).toFloat()) {
            String.format(java.util.Locale.US, "%.1fx", rounded)
        } else {
            String.format(java.util.Locale.US, "%.2fx", rounded)
        }
    }

    /** 菜单摘要：当前档位文案（关闭时显示「关闭」）。 */
    fun summary(spec: String?): String {
        val v = parse(spec) ?: return "关闭"
        return format(v)
    }
}
