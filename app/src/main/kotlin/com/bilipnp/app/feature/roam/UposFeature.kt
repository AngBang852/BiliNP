package com.bilipnp.app.feature.roam

import io.github.libxposed.api.XposedInterface
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect

/**
 * 批次8 · C 区「UPOS / CDN」四项的**装钩半边**（site50，见 [UposPolicy] 的长注释）。
 *
 * 装两个/三个钩子，全部在 **playurl 响应对象**上原地改写，不发任何网络请求：
 *
 * 1. UGC：`com.bapis.bilibili.app.playurl.v1.PlayURLMoss#playView(PlayViewReq)` —— 视频页/普通播放。
 * 2. PGC：`com.bapis.bilibili.pgc.gateway.player.v2.PlayURLMoss#playView(PlayViewReq)` —— 番剧/影视，
 *    仅当「应用 UPOS 到所有视频」开启时装。
 * 3. PGC 漫画：同上的 `playViewComic(PlayViewReq)`，同样受该开关门控。
 *
 * ## 与既有 site0（空降助手身份钩）共用同一方法
 *
 * `SponsorFeature` 的 site0 已经钩了 UGC 的 `PlayURLMoss#playView(PlayViewReq)`（只为拿视频身份）。
 * 两个钩子的 id 不同（`feature+site+sig`），libxposed 允许同一方法挂多个钩子，链式调用互不影响；
 * 但**顺序不保证**，所以本实现只做「改写响应对象」，不依赖空降助手先跑。
 *
 * ## 失败一律降级
 *
 * 类/方法找不到、反射抛异常、`setBaseUrl` 失败：全部只记一行日志，**绝不改动响应**，
 * 也绝不因为本功能把播放打断（`setExceptionMode(PROTECTIVE)`）。
 */
internal object UposFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = UposPolicy.SITE

    private fun host(): String = Prefs.string(Prefs.K_ROAM_UPOS_HOST)

    private fun applyAll(): Boolean = Prefs.bool(Prefs.K_ROAM_UPOS_APPLY_ALL)

    private fun stableCdn(): Boolean = Prefs.bool(Prefs.K_ROAM_UPOS_STABLE_CDN)

    // ---- 熔断（2026-11-01）----------------------------------------------------
    //
    // 目的：自定义 UPOS 域名不可用时，播放器会不停重试 playurl，表现为「一直缓冲」。
    // 判定：**10 秒窗口内改写超过 6 次** ⇒ 说明播放器在反复重试 ⇒ 熔断，原样放行。
    // 复位：切到另一个视频（新的 reply 里 URL 全变）不会自动复位 —— 熔断按**进程**生效，
    //       因为不可用的域名对每个视频都不可用。用户改配置后由菜单写入新值触发复位。

    private val tripLock = Any()
    private var tripWindowStart = 0L
    private var tripCount = 0

    @Volatile
    private var tripped = false


    /** 配置变更后复位熔断（用户改了域名就再给一次机会）。 */
    fun resetTrip() {
        synchronized(tripLock) {
            tripped = false
            tripCount = 0
            tripWindowStart = 0L
        }
    }

    /**
     * 记一次改写并判断是否该熔断。
     *
     * @return true = 已熔断，调用方应**原样放行**
     */
    private fun tripped(): Boolean {
        if (tripped) return true
        synchronized(tripLock) {
            if (tripped) return true
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - tripWindowStart > TRIP_WINDOW_MS) {
                tripWindowStart = now
                tripCount = 0
            }
            tripCount++
            if (tripCount > TRIP_MAX_REWRITES) {
                tripped = true
                Logger.w(
                    "roam",
                    "upos: CIRCUIT OPEN after $tripCount rewrites in ${TRIP_WINDOW_MS}ms " +
                        "-> passthrough (custom host likely unreachable, playback loop avoided)",
                )
                return true
            }
        }
        return false
    }

    /** 熔断窗口：10 秒。 */
    private const val TRIP_WINDOW_MS = 10_000L

    /** 窗口内允许的最大改写次数（正常起播 1-2 次就够）。 */
    private const val TRIP_MAX_REWRITES = 6

    /** 两个开关都关时不必装钩（此时本功能整体是空转）。 */
    fun enabled(): Boolean =
        RoamFeature.enabled() && (UposPolicy.parseHost(host()).isNotEmpty() || stableCdn())

    fun summary(): String = UposPolicy.describe(
        host = host(),
        applyAll = applyAll(),
        stableCdn = stableCdn(),
        speedRaw = Prefs.string(Prefs.K_ROAM_UPOS_SPEED_RESULT),
    )

    fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!enabled()) {
            // resolved 的语义是「锚点是否解析到了」（对抗审查 E5）：门控关闭时根本没去解析，
            // 记 true 会让运行信息面板显示「已解析、只是没装」，与事实不符。
            register(UposPolicy.SIG_UGC, resolved = false, armed = false, reason = GATE_OFF)
            register(UposPolicy.SIG_PGC, resolved = false, armed = false, reason = GATE_OFF)
            register(UposPolicy.SIG_PGC_COMIC, resolved = false, armed = false, reason = GATE_OFF)
            return
        }

        arm(xp, cl, UposPolicy.UGC_MOSS_CLASS, UposPolicy.UGC_REQ_CLASS, UposPolicy.METHOD_PLAY_VIEW, UposPolicy.SIG_UGC)

        if (applyAll()) {
            arm(xp, cl, UposPolicy.PGC_MOSS_CLASS, UposPolicy.PGC_REQ_CLASS, UposPolicy.METHOD_PLAY_VIEW, UposPolicy.SIG_PGC)
            arm(
                xp, cl, UposPolicy.PGC_MOSS_CLASS, UposPolicy.PGC_REQ_CLASS,
                UposPolicy.METHOD_PLAY_VIEW_COMIC, UposPolicy.SIG_PGC_COMIC,
            )
        } else {
            register(UposPolicy.SIG_PGC, resolved = false, armed = false, reason = APPLY_ALL_OFF)
            register(UposPolicy.SIG_PGC_COMIC, resolved = false, armed = false, reason = APPLY_ALL_OFF)
        }

        Logger.i("roam", HookRegistry.report())
    }

    // ------------------------------------------------------------------ 装钩

    private fun arm(
        xp: XposedInterface,
        cl: ClassLoader,
        mossClassName: String,
        reqClassName: String,
        methodName: String,
        sig: String,
    ) {
        val moss = runCatching { Class.forName(mossClassName, false, cl) }.getOrNull()
        val req = runCatching { Class.forName(reqClassName, false, cl) }.getOrNull()
        if (moss == null || req == null) {
            register(sig, resolved = false, armed = false, reason = "class absent: $mossClassName")
            return
        }
        // 只认「单参 = PlayViewReq、有返回值」的那个 playView（异步重载返回 void，不是我们要的）。
        val method = moss.declaredMethods.firstOrNull {
            it.name == methodName && it.parameterCount == 1 &&
                it.parameterTypes[0] == req && it.returnType != Void.TYPE
        }
        if (method == null) {
            register(sig, resolved = false, armed = false, reason = "method absent: $mossClassName#$methodName")
            return
        }

        var armed = false
        var failure: Throwable? = null
        try {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, sig))
                .intercept { chain ->
                    val original = chain.proceed()
                    if (original == null) null else rewrite(original)
                }
            armed = true
        } catch (t: Throwable) {
            failure = t
        }
        register(
            sig,
            resolved = true,
            armed = armed,
            reason = if (armed) "armed on $mossClassName#$methodName" else "hook() failed: ${failure?.javaClass?.simpleName}",
        )
    }

    private fun register(sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE, sig, resolved, armed, reason)
    }

    // ------------------------------------------------------------------ 改写

    /**
     * 原地改写一条 playurl 响应。返回**同一个**对象（响应对象是可变 protobuf 消息），
     * 一处都没改时也原样返回——交给链上的其它钩子继续看。
     */
    private fun rewrite(reply: Any): Any? {
        val host = UposPolicy.parseHost(host())
        val stable = stableCdn()
        if (host.isEmpty() && !stable) return reply

        // ★★ 2026-11-01 死循环缓冲修复（用户：「视频一直缓冲、没有数据流量」）。
        //
        // 真机 logcat 实证：
        // ```
        // upos: rewrote 9 stream(s) (hostLen=32, stable=false)
        // playView identity ...
        // （2.4 秒后完全重复，持续 5 分钟）
        // ```
        // 用户填的自定义 UPOS 域名不可用 ⇒ 播放器拿到的地址拉不到数据 ⇒ 重新请求 playurl
        // ⇒ 又被改写 ⇒ 死循环。
        //
        // ⇒ 熔断：短时间内改写次数超阈值就**自动停用改写**（原样放行），
        //   让播放器能用官方线路正常播；日志里明说已熔断，用户能在菜单里看到原因。
        if (tripped()) return reply

        val videoInfo = CompatReflect.callMethod(reply, UposPolicy.METHOD_GET_VIDEO_INFO) ?: return reply

        var changed = 0
        val streams = CompatReflect.callMethod(videoInfo, UposPolicy.METHOD_GET_STREAM_LIST) as? List<*>
        streams.orEmpty().forEach { stream ->
            val dash = stream?.let { CompatReflect.callMethod(it, UposPolicy.METHOD_GET_DASH_VIDEO) } ?: return@forEach
            rememberSample(dash)
            if (rewriteDash(dash, host, stable)) changed++
        }
        val audios = CompatReflect.callMethod(videoInfo, UposPolicy.METHOD_GET_DASH_AUDIO_LIST) as? List<*>
        audios.orEmpty().forEach { dash ->
            if (dash != null) {
                rememberSample(dash)
                if (rewriteDash(dash, host, stable)) changed++
            }
        }
        if (changed > 0) {
            // 只记长度：用户手填的服务器地址是可关联到个人的自建服务标识（对抗审查 E4）。
            Logger.i(
                "roam",
                "upos: rewrote $changed stream(s) (hostLen=${host.length}, stable=$stable)",
            )
        }
        return reply
    }

    /** 顺手给测速留一条真实地址样本（只在内存里，见 `UposSample`）。 */
    private fun rememberSample(dash: Any) {
        val url = CompatReflect.callMethod(dash, UposPolicy.METHOD_GET_BASE_URL) as? String
        UposSample.remember(url)
    }

    /**
     * 改写单个 `DashVideo` / `DashItem`（两者方法名相同，靠反射统一处理）。
     *
     * 顺序与上游一致：**先挑稳定线路**（`PlayUrlPatch`），**再换 authority**（`UposReplacer`）。
     * 备选列表长度保持不变（挑线是「原主线路与备选交换」，不是增删），否则 `setBackupUrl` 的下标会错位。
     */
    private fun rewriteDash(dash: Any, host: String, stable: Boolean): Boolean {
        val base = CompatReflect.callMethod(dash, UposPolicy.METHOD_GET_BASE_URL) as? String
        if (base.isNullOrEmpty()) return false
        val backups = (CompatReflect.callMethod(dash, UposPolicy.METHOD_GET_BACKUP_URL_LIST) as? List<*>)
            ?.mapNotNull { it as? String }
            .orEmpty()

        // 显式标类型：这两个变量在下面的 `let` / `map` 闭包里被赋值与读取，
        // 让编译器不必做（也做不了的）智能转换。
        var primary: String = base
        var list: List<String> = backups

        if (stable && !UposPolicy.isLivePath(primary)) {
            UposPolicy.pickStable(primary, list)?.let { picked ->
                primary = picked.first
                list = picked.second
            }
        }
        if (host.isNotEmpty()) {
            primary = UposPolicy.replaceUpos(primary, host) ?: primary
            list = list.map { UposPolicy.replaceUpos(it, host) ?: it }
        } else {
            // 对抗审查 E8：上游 `UposReplacer.replaceUpos(upos, needReplace)` 是**先无条件**
            // `replaceUposBw()`（`bw=` 归一成 1280000）**再**换 authority。这里把归一与换 host 解耦，
            // 只有「稳定线路」开着、host 没填时也照上游归一一次（`rewriteBwParam` 幂等）。
            primary = UposPolicy.rewriteBwParam(primary)
            list = list.map { UposPolicy.rewriteBwParam(it) }
        }
        if (primary == base && list == backups) return false

        if (!CompatReflect.invokeVoid(dash, UposPolicy.METHOD_SET_BASE_URL, primary)) {
            Logger.w("roam", "upos: setBaseUrl failed on ${dash.javaClass.simpleName}")
            return false
        }
        list.forEachIndexed { index, url ->
            CompatReflect.invokeVoid(dash, UposPolicy.METHOD_SET_BACKUP_URL, index, url)
        }
        return true
    }

    private const val GATE_OFF = "gate: roam master/feature off, or no upos host and stable cdn off"
    private const val APPLY_ALL_OFF = "gate: apply-to-all off (PGC/漫画不在替换范围)"
}
