package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs

/**
 * 批次30 · 重定义双指缩放手势（`PlayerMenu` 里「重定义双指缩放手势」那一项）。
 *
 * ## 上游形态（`patches/PlayerGestureDetectorPatch.kt`，逐字要点）
 * patcher 给播放器的缩放手势检测器注入三个 `@Keep` 回调：
 * - `onScaleBegin`：`scale = 1f`；
 * - `onScale`：`scale *= detector.scaleFactor`；
 * - `onScaleEnd`：`if (ScaleToSwitchRatio())` → `if (scale > 1f) AspectRatio.RATIO_CENTER_CROP
 *   else AspectRatio.RATIO_ADJUST_CONTENT`，变了就 `player.setAspectRatio(新值)` + 主线程 300ms 后 toast + 震动 30ms。
 *
 * ## 7.4.0 锚点（实测，2026-10-17）
 * - 手势入口唯一：`tv.danmaku.biliplayerimpl.gesture.GestureService$e`
 *   （`onScaleBegin(ScaleGestureDetector)Z` / `onScale(...)Z` / `onScaleEnd(...)V`）；
 * - 比例枚举：`tv.danmaku.videoplayer.core.videoview.AspectRatio`，常量
 *   `RATIO_16_9_INSIDE` / `RATIO_4_3_INSIDE` / `RATIO_ADJUST_CONTENT` / `RATIO_ADJUST_SCREEN` /
 *   `RATIO_CENTER_CROP` / `RATIO_FULL_SCREEN`；
 * - 写入方法：`tv.danmaku.biliplayerv2.service.c0#setAspectRatio(AspectRatio)V`；
 *   详情页播放器 `tv.danmaku.bili.videopage.player.c` 侧对应 `am(AspectRatio, Z)V`；
 * - 播放器实例：`GestureService$e` 只持有 `GestureService`（字段 `c`），拿不到播放器 ⇒ 另开一个
 *   **捕获钩**（site 124）钩 `<player>#T0()`（读当前比例），把 `chain.thisObject` 记进弱引用。
 *
 * ## 与上游的差异（如实写明）
 * 1. 上游是注入回调、手上直接有 `player`；本模块只能靠 weak 捕获，**捕获不到就什么都不做**；
 * 2. 上游的手势提示 toast + 震动不搬（那属于宿主 UI 待遇，硬插会与「不锁屏」等项打架）；
 * 3. 阈值加了死区（[FILL_THRESHOLD] / [FIT_THRESHOLD]），避免手指轻微抖动就换比例。
 */
internal object PinchRatioPolicy {

    const val SITE_CAPTURE = 121
    const val SITE_BEGIN = 122
    const val SITE_SCALE = 123
    const val SITE_END = 124

    const val SIG_CAPTURE = "roam.pinch_ratio(player.T0 capture)"
    const val SIG_BEGIN = "roam.pinch_ratio(GestureService\$e.onScaleBegin)"
    const val SIG_SCALE = "roam.pinch_ratio(GestureService\$e.onScale)"
    const val SIG_END = "roam.pinch_ratio(GestureService\$e.onScaleEnd)"

    const val KEY = Prefs.K_ROAM_PINCH_RATIO

    const val GESTURE_CLASS = "tv.danmaku.biliplayerimpl.gesture.GestureService\$e"
    const val M_BEGIN = "onScaleBegin"
    const val M_SCALE = "onScale"
    const val M_END = "onScaleEnd"

    /** 播放器候选（先找 `c0`，再找详情页播放器）。 */
    val PLAYER_CLASSES: List<String> = listOf(
        "tv.danmaku.biliplayerv2.service.c0",
        "tv.danmaku.bili.videopage.player.c",
    )

    /** 读当前比例的方法（用于捕获播放器实例）。 */
    const val M_READ_RATIO = "T0"

    /** 写比例的方法：`c0` 是 `setAspectRatio`，详情页播放器是 `am`。 */
    val WRITE_METHODS: List<String> = listOf("setAspectRatio", "am")

    const val ENUM_CLASS = "tv.danmaku.videoplayer.core.videoview.AspectRatio"

    /** 放大过阈值 → 铺满（裁切）；缩小过阈值 → 适应内容。 */
    const val RATIO_FILL = "RATIO_CENTER_CROP"
    const val RATIO_FIT = "RATIO_ADJUST_CONTENT"

    const val FILL_THRESHOLD = 1.15f
    const val FIT_THRESHOLD = 0.87f
    const val SCALE_MIN = 0.1f
    const val SCALE_MAX = 10f

    val KEYS: List<String> = listOf(KEY)

    /** 累乘一次手势缩放因子（带上下限，防极端手势把值撑爆）。 */
    fun accumulate(previous: Float, factor: Float): Float {
        val raw = previous * factor
        if (raw.isNaN() || raw <= 0f) return previous
        return raw.coerceIn(SCALE_MIN, SCALE_MAX)
    }

    /** 手势结束时的目标比例常量名；落在死区里返回 null（不动）。 */
    fun decision(scale: Float): String? = when {
        scale.isNaN() -> null
        scale >= FILL_THRESHOLD -> RATIO_FILL
        scale <= FIT_THRESHOLD -> RATIO_FIT
        else -> null
    }

    fun isOn(): Boolean = Prefs.bool(KEY, false)

    fun describe(on: Boolean): String = if (on) "pinch>${FILL_THRESHOLD} -> $RATIO_FILL, pinch<${FIT_THRESHOLD} -> $RATIO_FIT" else "off"

    /** 单测守护：把「上游注入 / 本模块捕获式」与「半装边界」钉在文案里。 */
    fun versionNote(): String =
        "上游 PlayerGestureDetectorPatch 是 patcher 注入 onScale/onScaleBegin/onScaleEnd；" +
            "7.4.0 改钩 GestureService\$e 三个方法 + 弱引用捕获播放器（$M_READ_RATIO）；" +
            "半装：捕获不到播放器实例时不做任何事，也不搬上游的 toast 与震动"
}
