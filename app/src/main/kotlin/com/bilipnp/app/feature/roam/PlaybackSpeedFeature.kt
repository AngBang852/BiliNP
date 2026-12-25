package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.hook.IHookBridge
import com.bilipnp.app.core.util.Logger

/**
 * 播放倍速的两项运行期改造（2026-12-24 初版，2026-12-25 修正默认倍速挂点）：
 *
 * 1. **默认倍速**：进入播放器后把倍速设成用户选的档位（不用每次手动调）；
 * 2. **长按加速倍速**：长按屏幕的临时加速倍率可改（宿主默认 2x / 3x）。
 *
 * ## 9.25 实测结构（classes16.dex 反编译）
 *
 * `com.bilibili.player.tangram.basic.PlaySpeedManagerImpl`：
 *
 * ```
 * a: MutableStateFlow<Float>     常驻倍速（构造时 1.0f；改它 = 真正改播放倍速）
 * b: MutableStateFlow<Float?>    临时倍速（长按期间的值；null = 不生效）
 * b(F, Continuation)             retainTemporarySpeed —— 只管长按临时倍速，不是默认倍速入口！
 * g(): Flow<Float>               combine(a, b) { 临时 ?: 常驻 } + distinctUntilChanged
 * ```
 *
 * 链路（逐层反编译核对）：
 * - `com.bilibili.ship.theseus.keel.player.b`（Dagger `qcf0` 的 PageScope 单例，每个播放页 new 一个）
 *   构造时 `new PlaySpeedManagerImpl()`；它的 `s(F)` 就是 `a.setValue(f)`；
 * - `PCSFacadeImpl`（`run$2$3` 的 collectPlaySpeed）收集 `ne32.g()`，每次发射都调
 *   `IPlayerCoreService.setPlaySpeed(f)` —— 由真正的 core service 把倍速落到播放器；
 * - 菜单选档（TheseusSpeedFunctionWidget$a）/ 全屏更多菜单（q1k2）→ `b.s(f)` → a 变 → g() 发射 → core。
 *
 * ## 上一版为什么没生效
 *
 * 上一版把「默认倍速」也挂在 `PlaySpeedManagerImpl.b(F, Continuation)` 上，等宿主以 1.0f
 * 调用它。但该方法反编译名就是 `retainTemporarySpeed`：只有长按加速才会调用（真机日志里只有
 * 2.0x → 2.5x），播放器初始的 1.0f 只是 `a` 的字段初值，根本不会走这个方法 ⇒ 默认倍速永远不触发。
 *
 * ## 这一版的两个挂点
 *
 * - **默认倍速**：钩 `PlaySpeedManagerImpl.<init>()V`（after）。构造完立刻把 `a` 的 StateFlow
 *   设成用户档位；`g()` 的首次发射就是该值 ⇒ PCSFacadeImpl 把它交给 core service ⇒ 实际倍速、
 *   菜单高亮（`keel.player.b.j()` 读 `b ?: a`）都一致。每个播放器实例（= 每个播放页）只设一次，
 *   之后用户手动改速照常走宿主 `s(F)`，不会被顶回去。
 * - **长按加速**：仍钩 `PlaySpeedManagerImpl.b(F, Continuation)`。调用栈含长按/手势标记且
 *   请求值恰为 2x/3x ⇒ 换成用户配置的「长按加速倍速」。长按结束宿主取消协程 → b 置 null →
 *   g() 回到 a（默认倍速），无需额外处理。
 *
 * ## 边界（如实说明）
 *
 * - 两项都关闭（"0"）⇒ 零动作：构造钩不写值，长按钩直接 proceed()。
 * - 读配置失败 / Prefs 未初始化 ⇒ 不改（宁漏勿误杀）。
 * - 默认倍速在「新建播放器实例」时套用：同一个播放页里自动连播 / 点相关视频复用同一实例时
 *   保持当前倍速（用户手动改过的也保持），回到列表再进新播放页会重新套默认值。
 */
internal object PlaybackSpeedFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    // 2026-12-24：218 —— 215 已被 ktor qn 那条占着（真机 hook 报告里撞号），挑一个日志里没出现的空号。
    internal const val SITE = 218
    internal const val SIG_TEMP = "roam.playback_speed(longpress)"
    internal const val SIG_DEFAULT = "roam.playback_speed(default)"

    private const val SPEED_MGR = "com.bilibili.player.tangram.basic.PlaySpeedManagerImpl"

    /** 调用栈里出现这些词就认为是长按/手势触发的改速。 */
    private val LONG_PRESS_MARKERS = arrayOf(
        "onLongPress", "LongPress", "longPress", "gesture", "Gesture",
    )

    /**
     * 2026-12-25：早装 + registerFeatures 晚装都会调 [install]（冷启动首个播放页可能在
     * DexWarmUp 等待期内创建），用 CAS 保证只装一次，避免重复 hook 报 DUPLICATE id。
     */
    @Volatile
    private var installed = false

    fun install(xp: IHookBridge, cl: ClassLoader) {
        if (installed) return
        synchronized(this) {
            if (installed) return
            val cls = runCatching { Class.forName(SPEED_MGR, false, cl) }.getOrNull()
            if (cls == null) {
                HookRegistry.register(F, SITE, SIG_DEFAULT, resolved = false, armed = false, reason = "$SPEED_MGR not found")
                HookRegistry.register(F, SITE, SIG_TEMP, resolved = false, armed = false, reason = "$SPEED_MGR not found")
                Logger.w("roam", "playback_speed class not found: $SPEED_MGR")
                return
            }

            val defaultArmed = installDefault(xp, cls)
            val tempArmed = installLongPress(xp, cls)
            installed = true
            Logger.i("roam", "playback_speed armed default=$defaultArmed longpress=$tempArmed site=$SITE")
        }
    }

    /**
     * 默认倍速：`PlaySpeedManagerImpl.<init>()V` 之后把常驻倍速 StateFlow `a` 写成配置值。
     */
    private fun installDefault(xp: IHookBridge, cls: Class<*>): Boolean {
        var armed = false
        var reason = "PlaySpeedManagerImpl.<init>() not found"
        runCatching {
            val ctor = cls.getDeclaredConstructor()
            ctor.isAccessible = true
            xp.hook(ctor)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_DEFAULT))
                .intercept { chain ->
                    val result = chain.proceed()
                    runCatching {
                        val obj = chain.thisObject ?: return@runCatching
                        val speed = PlaybackSpeedPolicy.defaultSpeed() ?: return@runCatching
                        val flow = obj.javaClass.getDeclaredField("a").apply { isAccessible = true }.get(obj)
                            ?: return@runCatching
                        flow.javaClass.getMethod("setValue", Any::class.java)
                            .invoke(flow, java.lang.Float.valueOf(speed))
                        Logger.i(
                            "roam",
                            "playback_speed default=" + PlaybackSpeedPolicy.format(speed) +
                                " applied on new PlaySpeedManagerImpl",
                        )
                    }
                    result
                }
            armed = true
            reason = "PlaySpeedManagerImpl.<init>() after: seed persistent speed (StateFlow a) with default"
        }.onFailure {
            reason = "hook failed: ${it.javaClass.simpleName}: ${it.message}"
            Logger.w("roam", "playback_speed default hook failed: ${it.javaClass.simpleName}: ${it.message}")
        }
        HookRegistry.register(F, SITE, SIG_DEFAULT, resolved = true, armed = armed, reason = reason)
        return armed
    }

    /**
     * 长按加速：`PlaySpeedManagerImpl.b(F, Continuation)`（= retainTemporarySpeed）。
     * 只在请求值恰为宿主长按档（2x/3x）且调用栈带手势标记时替换成配置值。
     */
    private fun installLongPress(xp: IHookBridge, cls: Class<*>): Boolean {
        var armed = false
        var reason = "PlaySpeedManagerImpl.b(F,Continuation) not found"
        runCatching {
            val m = cls.declaredMethods.firstOrNull {
                it.name == "b" &&
                    it.parameterCount == 2 &&
                    it.parameterTypes[0] == java.lang.Float.TYPE
            } ?: return@runCatching
            m.isAccessible = true
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_TEMP))
                .intercept { chain ->
                    val requested = (chain.getArg(0) as? Float) ?: 0f
                    val fixed = runCatching { decideLongPress(requested) }.getOrNull()
                    if (fixed == null || fixed == requested) {
                        chain.proceed()
                    } else {
                        Logger.i(
                            "roam",
                            "playback_speed longpress " + PlaybackSpeedPolicy.format(requested) + " -> " +
                                PlaybackSpeedPolicy.format(fixed) +
                                " [raw lp=" + PlaybackSpeedPolicy.rawLongPressSpec() + "]",
                        )
                        chain.proceed(arrayOf(fixed, chain.getArg(1)))
                    }
                }
            armed = true
            reason = "override PlaySpeedManagerImpl.b(F,Continuation): long-press temporary speed only"
        }.onFailure {
            reason = "hook failed: ${it.javaClass.simpleName}: ${it.message}"
            Logger.w("roam", "playback_speed longpress hook failed: ${it.javaClass.simpleName}: ${it.message}")
        }
        HookRegistry.register(F, SITE, SIG_TEMP, resolved = true, armed = armed, reason = reason)
        return armed
    }

    /**
     * 长按加速的判定（纯逻辑，方便单测）：
     * 请求值必须是宿主的 2x/3x（长按档），且调用栈里有手势标记，才返回配置的倍速；否则 null = 原样放行。
     */
    internal fun decideLongPress(requested: Float, callerIsLongPress: Boolean = isLongPressCaller()): Float? {
        if (requested <= 0f) return null
        val longPress = PlaybackSpeedPolicy.longPressSpeed() ?: return null
        if (!PlaybackSpeedPolicy.isLongPressSpeed(requested)) return null
        if (!callerIsLongPress) return null
        return longPress
    }

    /** 当前调用栈里是否有长按/手势标记。 */
    private fun isLongPressCaller(): Boolean {
        val frames = Throwable().stackTrace
        for (f in frames) {
            val cn = f.className
            // 跳过本模块与框架自身
            if (cn.startsWith("com.bilipnp.") || cn.startsWith("java.") || cn.startsWith("android.")) continue
            val mn = f.methodName
            for (marker in LONG_PRESS_MARKERS) {
                if (cn.contains(marker, ignoreCase = true) || mn.contains(marker, ignoreCase = true)) {
                    return true
                }
            }
        }
        return false
    }
}
