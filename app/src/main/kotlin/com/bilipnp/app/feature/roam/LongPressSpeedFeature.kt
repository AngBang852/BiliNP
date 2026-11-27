package com.bilipnp.app.feature.roam

import android.os.SystemClock
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface

/**
 * 「长按播放速度」（site 113）的装钩层。
 *
 * 两段式：
 * - **marker**：宿主 4 个长按手势 handler 的 `onLongPress(MotionEvent)` 进入时记时间戳，
 *   行为原样 `proceed()`（与 site13「禁长按加速」互不干扰，两条 hook 各自独立）；
 * - **apply**：播放器核心 `tv.danmaku.biliplayerimpl.core.r0#b(F)`（改速入口）上，
 *   时间戳新鲜且入参是宿主长按默认档（2.0f / 3.0f）时，把入参换成用户设定值。
 *
 * 判据全部在 [LongPressSpeedPolicy]（纯函数，可单测）；本文件只做反射与装钩。
 * 反射失败一律「原样 proceed」——宁漏勿误杀。
 */
internal object LongPressSpeedFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    /**
     * 宿主长按手势 handler。
     *
     * ★ 9.20.0（dexsql dataset-2）：旧 `biliplayerimpl.gesture.*` 与
     * `videopage.player.features.speed.c$b` 全部消失；新候选：
     * - `com.bilibili.playerbizcommon.gesture.OnLongPressListener` —— 接口，
     *   `onLongPress(MotionEvent)Z` / `onLongPressEnd(MotionEvent)V`；
     * - `com.bilibili.ship.theseus2.united.player.TripleSpeedService` —— 三倍速服务；
     * - `...player.gesture.TheseusPlayerGestureService` —— 手势服务本体。
     * 接口方法在部分 ROM 上不可直接 hook，失败按老规矩原样 proceed（宁漏勿误杀）。
     */
    internal val GESTURES = listOf(
        "com.bilibili.playerbizcommon.gesture.OnLongPressListener",
        "com.bilibili.ship.theseus2.united.player.TripleSpeedService",
        "com.bilibili.ship.theseus2.united.player.gesture.TheseusPlayerGestureService",
        "tv.danmaku.biliplayerimpl.gesture.GestureService\$initInnerLongPressListener\$1",
        "tv.danmaku.biliplayerimpl.gesture.GestureService\$e",
        "tv.danmaku.biliplayerimpl.gesture.f\$b",
        "tv.danmaku.bili.videopage.player.features.speed.c\$b",
    )

    internal const val ON_LONG_PRESS = "onLongPress"

    /** 短状态行（`HookRegistry.report()` 超 8192 字符会被 Logger 脱敏，见批次13 教训）。 */
    private val statuses = linkedMapOf<String, String>()

    /** 最近一次长按的时间戳（`elapsedRealtime`，0 = 还没有记录）。 */
    @Volatile
    private var markerAt: Long = 0L

    internal fun configured(): Float? =
        LongPressSpeedPolicy.parse(Prefs.string(LongPressSpeedPolicy.KEY, LongPressSpeedPolicy.OFF))

    internal fun enabled(): Boolean = RoamFeature.enabled() && configured() != null

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        statuses.clear()
        markerAt = 0L
        val on = enabled()
        val target = configured()
        val gestures = if (on) armMarkers(xp, cl) else 0
        val apply = if (on) armApply(xp, cl, target) > 0 else false
        HookRegistry.register(
            F, LongPressSpeedPolicy.SITE, LongPressSpeedPolicy.SIG,
            resolved = true,
            armed = on && gestures > 0 && apply,
            reason = when {
                !on -> "开关关闭（取值 ${Prefs.string(LongPressSpeedPolicy.KEY, LongPressSpeedPolicy.OFF)}）"
                gestures == 0 -> "no onLongPress handler found"
                !apply -> "${PlaybackSpeedPolicy.PLAYER_CLASS}#${PlaybackSpeedPolicy.METHOD_UPDATE_SPEED}(F) not resolvable"
                else -> "long-press speed -> ${LongPressSpeedPolicy.trimFloat(target ?: 0f)}x on $gestures handler(s)"
            },
        )
        statuses["gestures"] = "$gestures/4"
        statuses["apply"] = if (apply) "on" else "off"
        Logger.i(
            "roam",
            "long_press_speed batch23: " +
                statuses.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                "  [site${LongPressSpeedPolicy.SITE} onLongPress marker + " +
                "${PlaybackSpeedPolicy.PLAYER_CLASS}#${PlaybackSpeedPolicy.METHOD_UPDATE_SPEED}(F)]",
        )
    }

    /** 给每个手势类的 `onLongPress` 挂「只记时间戳」的钩，返回成功类数。 */
    private fun armMarkers(xp: XposedInterface, cl: ClassLoader): Int {
        var armed = 0
        for (name in GESTURES) {
            val ok = runCatching {
                val c = Class.forName(name, false, cl)
                var n = 0
                for (m in c.declaredMethods.filter { it.name == ON_LONG_PRESS }) {
                    val hooked = runCatching {
                        xp.hook(m)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId(
                                HookRegistry.makeId(
                                    F, LongPressSpeedPolicy.SITE,
                                    "marker#${name.substringAfterLast('.')}#${m.parameterTypes.size}",
                                ),
                            )
                            .intercept { chain ->
                                markerAt = SystemClock.elapsedRealtime()
                                chain.proceed()
                            }
                        true
                    }.getOrElse { false }
                    if (hooked) n++
                }
                n > 0
            }.getOrElse { false }
            if (ok) armed++
        }
        return armed
    }

    /** 在改速入口上挂替换钩，返回挂上的方法数。 */
    private fun armApply(xp: XposedInterface, cl: ClassLoader, target: Float?): Int {
        val cls = runCatching {
            Class.forName(PlaybackSpeedPolicy.PLAYER_CLASS, false, cl)
        }.getOrNull() ?: return 0
        val method = CompatReflect.findMethod(cls, PlaybackSpeedPolicy.METHOD_UPDATE_SPEED, 1) ?: return 0
        if (method.parameterTypes[0] != Float::class.javaPrimitiveType) return 0
        return runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(
                    HookRegistry.makeId(
                        F, LongPressSpeedPolicy.SITE,
                        "apply#${PlaybackSpeedPolicy.METHOD_UPDATE_SPEED}(F)",
                    ),
                )
                .intercept { chain ->
                    val incoming = chain.getArg(0) as? Float
                    val age = if (markerAt == 0L) -1L else SystemClock.elapsedRealtime() - markerAt
                    if (incoming != null &&
                        LongPressSpeedPolicy.shouldOverride(enabled(), target, incoming, age)
                    ) {
                        // 用掉这次标记：同一段长按只改写第一条改速请求
                        markerAt = 0L
                        chain.proceed(arrayOf<Any?>(target ?: incoming))
                    } else {
                        chain.proceed()
                    }
                }
            1
        }.getOrElse { 0 }
    }
}
