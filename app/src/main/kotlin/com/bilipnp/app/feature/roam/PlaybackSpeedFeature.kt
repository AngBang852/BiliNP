package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger

/**
 * ⚠️10「视频默认播放速度」的**应用半边**装钩层（site 7）。纯逻辑与锚点取证见
 * [PlaybackSpeedPolicy]。
 *
 * 两个钩子（都在 `tv.danmaku.biliplayerimpl.core.r0`，file_id=9 = classes10.dex）：
 * 1. `u8(Ltv/danmaku/biliplayerimpl/core/r0;Ltv/danmaku/ijk/media/player/IMediaPlayer;)V`
 *    —— 7.4.0 唯一的 `"[ijk][callback]player onPrepared"` 载体（private static final）。
 *    **只做一件事**：在 `proceed()` 前后开一次窗口；纯音频
 *    （`getVideoSarNum() <= 0`）不开，等价上游 `if (player != null && player.videoSarNum <= 0) return speed`。
 * 2. `b(F)V` —— 更新倍速入口（public）。窗口开着时才把入参改写成 [targetSpeed]；
 *    菜单里手动选速走的是同一条路径，但那时窗口是关的，因此不会被覆盖 —— 与上游
 *    "只插在 onPrepared 那条 `(F)V` 之前"的语义一致。
 *
 * 三条来自批次8 第七段对抗审查（D3/D5/D6）的修正：
 * - **D3**：两个目标方法都不是 public（`u8` = `access_flags 26`，`b` 虽 public 也一并开），
 *   钩前先 `isAccessible = true`（项目既有先例 `DownloadThreadFeature` / `ImageSaveFeature` / `PlayerHook`）。
 * - **D5**：窗口改用 [AtomicInteger] 深度计数，而不是单布尔 —— 嵌套 `onPrepared` 时
 *   内层 `finally` 不会提前关掉外层的窗口。
 * - **D6**：按**播放器实例**去重（[WeakReference] 记住上次已应用的实例），对齐上游
 *   `PlaybackSpeedPatch.playerCache` 的语义：同一个实例只应用一次，宿主复用实例切集 /
 *   广告恢复时不会盖掉用户手选的倍速。
 */
internal object PlaybackSpeedFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    /** 窗口深度：>0 表示当前调用栈里有 onPrepared 正在进行。 */
    private val windowDepth = AtomicInteger(0)

    /** 上一个已应用过的播放器实例（弱引用，不拖住宿主对象）。 */
    @Volatile
    private var lastAppliedPlayer: WeakReference<Any>? = null

    /** 「倍速记忆」开关（= `RoamToggle.PLAYBACK_SPEED`）。 */
    internal fun rememberOn(): Boolean = RoamFeature.toggleEnabled(RoamToggle.PLAYBACK_SPEED)

    /** 本次要应用的倍速；`null` = 保持宿主原值。 */
    internal fun targetSpeed(): Float? = PlaybackSpeedPolicy.resolve(
        rememberOn(),
        Prefs.long(Prefs.K_ROAM_PLAYBACK_SPEED_VALUE, 0L),
        Prefs.string(Prefs.K_ROAM_PLAYBACK_SPEED_DEFAULT),
    )

    /** 记忆或默认倍速任一开启即需要装钩。 */
    internal fun enabled(): Boolean =
        RoamFeature.enabled() &&
            (rememberOn() ||
                PlaybackSpeedPolicy.parseSpeed(Prefs.string(Prefs.K_ROAM_PLAYBACK_SPEED_DEFAULT)) > 0f)

    internal fun summary(): String = PlaybackSpeedPolicy.describe(
        rememberOn(),
        Prefs.long(Prefs.K_ROAM_PLAYBACK_SPEED_VALUE, 0L),
        Prefs.string(Prefs.K_ROAM_PLAYBACK_SPEED_DEFAULT),
    )

    /** 仅用于单测与日志：当前配置下是否会真的改写入参。 */
    internal fun willApplyNow(): Boolean = enabled() && targetSpeed() != null

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!enabled()) {
            register(PlaybackSpeedPolicy.SIG_ON_PREPARED, false, false, GATE_OFF)
            register(PlaybackSpeedPolicy.SIG_UPDATE_SPEED, false, false, GATE_OFF)
            return
        }
        val playerClass = runCatching {
            Class.forName(PlaybackSpeedPolicy.PLAYER_CLASS, false, cl)
        }.getOrNull()
        if (playerClass == null) {
            register(PlaybackSpeedPolicy.SIG_ON_PREPARED, false, false, CLASS_MISSING)
            register(PlaybackSpeedPolicy.SIG_UPDATE_SPEED, false, false, CLASS_MISSING)
            return
        }
        armOnPrepared(xp, playerClass)
        armUpdateSpeed(xp, playerClass)
        Logger.i("roam", HookRegistry.report())
    }

    private fun armOnPrepared(xp: XposedInterface, playerClass: Class<*>) {
        val sig = PlaybackSpeedPolicy.SIG_ON_PREPARED
        val method = playerClass.declaredMethods.firstOrNull {
            it.name == PlaybackSpeedPolicy.METHOD_ON_PREPARED &&
                it.parameterCount == 2 &&
                it.parameterTypes[0] == playerClass &&
                it.returnType == Void.TYPE
        }
        if (method == null) {
            register(sig, false, false, "onPrepared signature not found in ${playerClass.name}")
            return
        }
        method.isAccessible = true
        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, PlaybackSpeedPolicy.SITE, sig))
                .intercept { chain -> onPrepared(chain) }
        }.exceptionOrNull()
        val armed = failure == null
        register(
            sig, true, armed,
            if (armed) {
                "onPrepared opens the one-shot apply window (per player instance)"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
    }

    private fun armUpdateSpeed(xp: XposedInterface, playerClass: Class<*>) {
        val sig = PlaybackSpeedPolicy.SIG_UPDATE_SPEED
        val method = playerClass.declaredMethods.firstOrNull {
            it.name == PlaybackSpeedPolicy.METHOD_UPDATE_SPEED &&
                it.parameterCount == 1 &&
                it.parameterTypes[0] == Float::class.javaPrimitiveType &&
                it.returnType == Void.TYPE
        }
        if (method == null) {
            register(sig, false, false, "updateSpeed(F)V signature not found in ${playerClass.name}")
            return
        }
        method.isAccessible = true
        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, PlaybackSpeedPolicy.SITE, sig))
                .intercept { chain -> updateSpeed(chain) }
        }.exceptionOrNull()
        val armed = failure == null
        register(
            sig, true, armed,
            if (armed) {
                "rewrites the onPrepared speed argument while the window is open"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
    }

    /** onPrepared：决定要不要开窗口，并记下"这个实例已经应用过"。 */
    private fun onPrepared(chain: XposedInterface.Chain): Any? {
        val player = chain.getArg(1)
        val sar = if (player == null) {
            null
        } else {
            CompatReflect.callMethod(player, PlaybackSpeedPolicy.METHOD_VIDEO_SAR_NUM) as? Int
        }
        val skip = PlaybackSpeedPolicy.isAudioOnly(sar) ||
            PlaybackSpeedPolicy.sameInstance(player, lastAppliedPlayer?.get())
        if (skip) return chain.proceed()

        windowDepth.incrementAndGet()
        try {
            return chain.proceed()
        } finally {
            windowDepth.decrementAndGet()
            lastAppliedPlayer = player?.let { WeakReference(it) }
        }
    }

    /** 更新倍速：窗口开着且与目标值不同才改写入参。 */
    private fun updateSpeed(chain: XposedInterface.Chain): Any? {
        val original = chain.getArg(0) as? Float
        val target = if (windowDepth.get() > 0) targetSpeed() else null
        if (original == null || target == null || !PlaybackSpeedPolicy.shouldApply(original, target)) {
            return chain.proceed()
        }
        Logger.i("roam", "playback speed applied on prepared: $original -> $target")
        return chain.proceed(arrayOf<Any?>(target))
    }

    private fun register(sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(
            F, PlaybackSpeedPolicy.SITE, sig,
            resolved = resolved, armed = armed, reason = reason,
        )
    }

    private const val GATE_OFF =
        "master/roam feature off, or 倍速记忆关且默认倍速未设置"
    private const val CLASS_MISSING = "tv.danmaku.biliplayerimpl.core.r0 not found"
}
