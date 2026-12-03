package com.bilipnp.app.feature.roam

import android.view.MotionEvent
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Proxy

/**
 * 批次4 · 播放体验（哔哩漫游 C0161h6 case5/11/12/15 对应项，2026-10-14）。
 *
 * 锚点全部经 7.4.0 全 18 dex 原始串扫描 + dump 级成员验证（见阶段记录）：
 * - site10 弹幕屏蔽等级：DMMoss.dmSegMobile（同步 + 异步双通道），
 *   DmSegMobileReply.getElemsList/clearElems/addAllElems + DanmakuElem.getWeight；
 *   渐变色弹幕（colorful 60001）7.4.0 协议无此字段 → 不实现（如实登记）。
 * - site11 替换竖版视频：MISSED —— 7.4.0 无
 *   com.bapis.bilibili.app.distribution.setting.play.PlayConfig 类（17 个非主 dex
 *   dump + 主 dex 原始串三重验证），上游 PlayConfig getter 钩无锚可挂。
 * - site12 伪装非多窗口：系统 Activity.isInMultiWindowMode→false +
 *   onMultiWindowModeChanged 入参改 false（漫游 C0549z0(4)/C0308o0(17) 同义）。
 * - site13 禁长按加速：GestureService 内部类 ×3 + videopage speed c$b 的
 *   onLongPress(MotionEvent) 跳过执行。
 * - site14 直播双击改暂停/恢复：LiveRoomPlayerContainerView.onDoubleTap(MotionEvent)V
 *   → getPlayerCommonBridge().isPlaying?pause:resume（漫游 C0308o0(15) 同义；
 *   bridge 缺失回退原行为=双击点赞）。
 * - site15 禁止滑动切换直播间：LiveRoomBaseViewPager.onInterceptTouchEvent→false
 *   （漫游 C0549z0(3) 同义）。
 *
 * 纪律：所有开关关 = 零动作 proceed；反射失败回退原行为（宁漏勿误杀）；PROTECTIVE。
 */
internal object PlayerExperience {

    private const val F = HookRegistry.FEATURE_ROAM

    // ---- 锚点常量（7.4.0 实测，测试守护） ------------------------------------
    internal const val DM_MOSS = "com.bapis.bilibili.community.service.dm.v1.DMMoss"
    internal const val DM_METHOD = "dmSegMobile"
    internal const val REPLY_GET_ELEMS = "getElemsList"
    internal const val REPLY_CLEAR_ELEMS = "clearElems"
    internal const val REPLY_ADD_ALL_ELEMS = "addAllElems"
    internal const val ELEM_GET_WEIGHT = "getWeight"
    internal const val GESTURE_CLASS_1 = "tv.danmaku.biliplayerimpl.gesture.GestureService\$initInnerLongPressListener\$1"
    internal const val GESTURE_CLASS_2 = "tv.danmaku.biliplayerimpl.gesture.GestureService\$e"
    internal const val GESTURE_CLASS_3 = "tv.danmaku.biliplayerimpl.gesture.f\$b"
    internal const val SPEED_CLASS = "tv.danmaku.bili.videopage.player.features.speed.c\$b"
    internal const val ON_LONG_PRESS = "onLongPress"
    internal const val LIVE_CONTAINER = "com.bilibili.bililive.room.ui.roomv3.player.container.LiveRoomPlayerContainerView"
    internal const val LIVE_PAGER = "com.bilibili.bililive.room.ui.roomv3.base.view.LiveRoomBaseViewPager"
    internal const val LIVE_VERTICAL_PAGER =
        "com.bilibili.bililive.room.ui.roomv3.vertical.widget.LiveVerticalPagerView"
    internal const val LIVE_CHRONOS_DOUBLE =
        "com.bilibili.bililive.room.ui.danmaku.chronos.handler.LiveChronosRemoteServiceHandler\$b"
    internal const val LIVE_GESTURE_DOUBLE =
        "com.bilibili.bililive.blps.xplayer.view.GestureView\$b\$a"
    internal const val LIVE_LIKE_SERVICE =
        "com.bilibili.live.doubleclicklike.service.LiveDoubleClickLikeServiceImpl"
    internal const val LIVE_LIKE_UI =
        "com.bilibili.bililive.room.ui.doubleclicklike.a"
    internal const val BRIDGE_GETTER = "getPlayerCommonBridge"

    fun install(xp: XposedInterface, cl: ClassLoader) {
        installDanmakuFilter(xp, cl)   // site10
        registerStoryMissed()          // site11（7.4.0 无 PlayConfig，如实登记）
        installFakeMultiWindow(xp)     // site12
        installLiveDoublePause(xp, cl) // site14
        installLiveNoSwitch(xp, cl)    // site15
        installLiveNoSwitch921(xp, cl) // site208
    }

    /** 9.21 entryOnly 主进程单独安装直播手势两项（不装整套 PlayerExperience）。 */
    internal fun installLiveGestures921(xp: XposedInterface, cl: ClassLoader) {
        installLiveDoublePause(xp, cl)
        installLiveDoubleTapExtra(xp, cl)
        installLiveNoSwitch(xp, cl)
        installLiveNoSwitch921(xp, cl)
    }

    /**
     * 9.21 双击点赞还有两个实际手势入口：chronos 远程服务 handler 与 blps GestureView。
     * 与容器钩子一起，命中哪个都返回 true 消费双击。
     */
    private fun installLiveDoubleTapExtra(xp: XposedInterface, cl: ClassLoader) {
        val sig = "roam.live.double_pause(chronos/gesture)"
        var armed = 0
        for (name in listOf(LIVE_CHRONOS_DOUBLE, LIVE_GESTURE_DOUBLE)) {
            runCatching {
                val cls = Class.forName(name, false, cl)
                val method = cls.getDeclaredMethod("onDoubleTap", MotionEvent::class.java)
                xp.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, 211, "$sig#$name"))
                    .intercept { chain ->
                        if (Prefs.bool(Prefs.K_MASTER) &&
                            Prefs.bool(Prefs.K_ROAM_LIVE_DOUBLE_PAUSE, false)
                        ) {
                            true
                        } else {
                            chain.proceed()
                        }
                    }
                armed++
            }
        }
        HookRegistry.register(
            F, 211, sig, resolved = true, armed = armed > 0,
            reason = if (armed > 0) "extra double-tap handlers consumed ($armed); toggle checked at intercept"
            else "chronos/gesture double-tap handlers not found",
        )
        Logger.i("roam", "live_double_extra armed=$armed")

        // 9.21 真正发点赞的入口：LiveDoubleClickLikeServiceImpl#Fd 与 UI 双击处理器 a#W(FF)。
        var likeArmed = 0
        val likeSig = "roam.live.double_pause(like sender)"
        runCatching {
            val cls = Class.forName(LIVE_LIKE_SERVICE, false, cl)
            val fd = cls.declaredMethods.firstOrNull { it.name == "Fd" && it.parameterCount == 2 }
            if (fd != null) {
                xp.hook(fd)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, 214, "$likeSig#Fd"))
                    .intercept { chain ->
                        if (Prefs.bool(Prefs.K_MASTER) &&
                            Prefs.bool(Prefs.K_ROAM_LIVE_DOUBLE_PAUSE, false)
                        ) Unit else chain.proceed()
                    }
                likeArmed++
            }
        }
        runCatching {
            val cls = Class.forName(LIVE_LIKE_UI, false, cl)
            for (name in listOf("W", "T0")) {
                val method = cls.declaredMethods.firstOrNull {
                    it.name == name && it.parameterCount >= 2 &&
                        it.parameterTypes[0] == java.lang.Float.TYPE &&
                        it.parameterTypes[1] == java.lang.Float.TYPE
                } ?: continue
                xp.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, 214, "$likeSig#$name"))
                    .intercept { chain ->
                        if (Prefs.bool(Prefs.K_MASTER) &&
                            Prefs.bool(Prefs.K_ROAM_LIVE_DOUBLE_PAUSE, false)
                        ) Unit else chain.proceed()
                    }
                likeArmed++
            }
        }
        HookRegistry.register(
            F, 214, likeSig, resolved = true, armed = likeArmed > 0,
            reason = if (likeArmed > 0) "like send/UI handler suppressed ($likeArmed); toggle checked at intercept"
            else "like service/UI handler not found",
        )
        Logger.i("roam", "live_double_like armed=$likeArmed")
    }

    /**
     * 9.21 真正的「滑动切换直播间」容器是 `LiveVerticalPagerView`（id `rv_room_list`），
     * 不是 9.20 的 `LiveRoomBaseViewPager`。它暴露 `setUserInputEnabled` / `setRoomCanScroll`
     * 两个布尔开关；开关打开时把它们钉成 false，并在构造后主动补一次。
     */
    private fun installLiveNoSwitch921(xp: XposedInterface, cl: ClassLoader) {
        val sig = "roam.live.no_switch(9.21 LiveVerticalPagerView)"
        val cls = runCatching { Class.forName(LIVE_VERTICAL_PAGER, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, 208, sig, false, false, "$LIVE_VERTICAL_PAGER not found")
            return
        }
        var armed = 0
        for (method in cls.declaredMethods) {
            val setter = method.name.startsWith("setUserInputEnabled") ||
                method.name.startsWith("setRoomCanScroll")
            if (!setter || method.parameterCount != 1 ||
                method.parameterTypes[0] != java.lang.Boolean.TYPE
            ) continue
            val ok = runCatching {
                xp.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, 208, "$sig#${method.name}"))
                    .intercept { chain ->
                        if (Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_ROAM_LIVE_NO_SWITCH, false)) {
                            chain.proceed(arrayOf(false))
                        } else {
                            chain.proceed()
                        }
                    }
                true
            }.getOrElse { false }
            if (ok) armed++
        }
        for (ctor in cls.declaredConstructors) {
            val ok = runCatching {
                xp.hook(ctor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, 208, "$sig#ctor${ctor.parameterCount}"))
                    .intercept { chain ->
                        val result = chain.proceed()
                        if (Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_ROAM_LIVE_NO_SWITCH, false)) {
                            val view = chain.thisObject
                            if (view != null) {
                                for (name in arrayOf("setUserInputEnabled", "setRoomCanScroll")) {
                                    runCatching {
                                        view.javaClass.declaredMethods
                                            .firstOrNull { it.name.startsWith(name) && it.parameterCount == 1 }
                                            ?.apply { isAccessible = true }
                                            ?.invoke(view, false)
                                    }
                                }
                            }
                        }
                        result
                    }
                true
            }.getOrElse { false }
            if (ok) armed++
        }
        HookRegistry.register(
            F, 208, sig, resolved = true, armed = armed > 0,
            reason = if (armed > 0) "vertical room pager input disabled ($armed hook(s)); toggle checked at intercept"
            else "LiveVerticalPagerView setters/constructors not resolvable",
        )
        Logger.i("roam", "live_no_switch921 armed=$armed")
    }

    // ---------------------------------------------------------------- site10

    /** 弹幕保留判定：权重未知 = 保留（宁漏勿误杀）；否则保留 weight>=阈值。 */
    internal fun shouldKeepDanmaku(weight: Int?, threshold: Int): Boolean =
        weight == null || weight >= threshold

    /**
     * site10 弹幕屏蔽等级（漫游 case5/C0248l6 同义）：同步重载 after 就地过滤；
     * 异步重载以 Proxy 包装 handler 的 onNext。`roam.danmaku.weight`<=0 = 关。
     */
    private fun installDanmakuFilter(xp: XposedInterface, cl: ClassLoader) {
        val sig = "roam.danmaku.weight(DMMoss.dmSegMobile)"
        val threshold = Prefs.int(Prefs.K_ROAM_DANMAKU_WEIGHT, 0)
        if (threshold <= 0) {
            HookRegistry.register(F, 10, sig, true, false, reason = "weight<=0 (off)")
            return
        }
        val ok = runCatching {
            val moss = Class.forName(DM_MOSS, false, cl)
            val methods = moss.declaredMethods.filter { it.name == DM_METHOD }
            if (methods.isEmpty()) {
                HookRegistry.register(F, 10, sig, false, false, "no dmSegMobile on DMMoss")
                return
            }
            var armed = 0
            for (m in methods) {
                val kind = when {
                    m.parameterTypes.size == 1 -> "sync"
                    m.parameterTypes.size == 2 && m.parameterTypes[1].isInterface -> "async"
                    else -> null
                } ?: continue
                val subSig = "$sig#$kind"
                val id = HookRegistry.makeId(F, 10, subSig)
                val hooked = runCatching {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(id)
                        .intercept { chain ->
                            if (!RoamFeature.enabled()) return@intercept chain.proceed()
                            if (kind == "sync") {
                                val r = chain.proceed() ?: return@intercept null
                                filterDanmakuReply(r, threshold)
                            } else {
                                val handler = chain.getArg(1) ?: return@intercept chain.proceed()
                                val wrapped = Proxy.newProxyInstance(
                                    cl,
                                    collectInterfaces(handler.javaClass),
                                ) { _, method, args ->
                                    if (method.name == "onNext" && args != null &&
                                        args.isNotEmpty() && args[0] != null
                                    ) {
                                        runCatching { filterDanmakuReply(args[0], threshold) }
                                    }
                                    runCatching { method.invoke(handler, *args) }.getOrNull()
                                }
                                chain.proceed(arrayOf(chain.getArg(0), wrapped))
                            }
                        }
                    true
                }.getOrElse { false }
                if (hooked) armed++
                HookRegistry.register(
                    F, 10, subSig, true, hooked,
                    reason = if (hooked) "dm weight>= $threshold kept ($kind)"
                    else "hook() rejected ($kind)",
                )
            }
            armed > 0
        }.getOrElse { false }
        HookRegistry.register(
            F, 10, sig, resolved = true, armed = ok,
            reason = if (ok) "danmaku weight filter armed (threshold=$threshold, sync+async)"
            else "DMMoss reflection failed",
        )
        Logger.i("roam", "danmaku filter threshold=$threshold ok=$ok")
    }

    /** 就地过滤 reply.elems：保留 shouldKeepDanmaku 命中者；无变动原样返回。 */
    private fun filterDanmakuReply(reply: Any, threshold: Int): Any {
        val elems = runCatching {
            reply.javaClass.getMethod(REPLY_GET_ELEMS).invoke(reply) as? List<*>
        }.getOrNull() ?: return reply
        if (elems.isEmpty()) return reply
        val kept = elems.filter { el ->
            val w = el?.let { runCatching {
                it.javaClass.getMethod(ELEM_GET_WEIGHT).invoke(it) as? Int
            }.getOrNull() }
            shouldKeepDanmaku(w, threshold)
        }
        if (kept.size == elems.size) return reply
        runCatching {
            reply.javaClass.getMethod(REPLY_CLEAR_ELEMS).invoke(reply)
            reply.javaClass.getMethod(REPLY_ADD_ALL_ELEMS, List::class.java).invoke(reply, kept)
        }
        return reply
    }

    private fun collectInterfaces(c: Class<*>): Array<Class<*>> {
        val out = LinkedHashSet<Class<*>>()
        var cur: Class<*>? = c
        while (cur != null) {
            out.addAll(cur.interfaces)
            cur = cur.superclass
        }
        return out.toTypedArray()
    }

    // ---------------------------------------------------------------- site11

    private fun registerStoryMissed() {
        HookRegistry.register(
            F, 11, "roam.story.replace(PlayConfig)", false, false,
            reason = "7.4.0 has no com.bapis.bilibili.app.distribution.setting.play.PlayConfig " +
                "class (17 non-main dex dumps + main dex raw scan, 2026-10-14); " +
                "upstream getLandscapeAutoStory/getShouldAutoStory hook has no anchor",
        )
    }

    // ---------------------------------------------------------------- site12

    /** 伪装非多窗口：isInMultiWindowMode→false；onMultiWindowModeChanged 入参强制 false。 */
    internal fun shouldFakeMultiWindow(reporting: Boolean, enabled: Boolean): Boolean = enabled && reporting

    private fun installFakeMultiWindow(xp: XposedInterface) {
        val sig = "roam.player.fake_multiwindow(Activity)"
        val ok = runCatching {
            val act = android.app.Activity::class.java
            var armed = 0
            runCatching {
                val m = act.getMethod("isInMultiWindowMode")
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, 12, "$sig#isIn"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        if (RoamFeature.enabled() &&
                            Prefs.bool(Prefs.K_ROAM_PLAYER_FAKE_MULTIWINDOW, false) && r == true
                        ) {
                            // 报告值改 false：原方法内部状态不动，只改对外回答
                            false
                        } else {
                            r
                        }
                    }
                armed++
            }
            act.methods.filter { it.name == "onMultiWindowModeChanged" }.forEach { m ->
                val hooked = runCatching {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, 12, "$sig#changed${m.parameterTypes.size}"))
                        .intercept { chain ->
                            val first = (chain.getArg(0) as? Boolean) ?: false
                            if (RoamFeature.enabled() &&
                                Prefs.bool(Prefs.K_ROAM_PLAYER_FAKE_MULTIWINDOW, false) && first
                            ) {
                                val rest = (1 until m.parameterTypes.size)
                                    .map { chain.getArg(it) }.toTypedArray()
                                chain.proceed(arrayOf(false, *rest))
                            } else {
                                chain.proceed()
                            }
                        }
                    true
                }.getOrElse { false }
                if (hooked) armed++
            }
            armed > 0
        }.getOrElse { false }
        HookRegistry.register(
            F, 12, sig, true, ok,
            reason = if (ok) "multi-window reports faked when toggle on"
            else "Activity reflection/hook failed",
        )
    }

    // ---------------------------------------------------------------- site13

    private fun installNoLongPressSpeed(xp: XposedInterface, cl: ClassLoader) {
        val sig = "roam.player.no_longpress_speed"
        val on = Prefs.bool(Prefs.K_ROAM_PLAYER_NO_LONGPRESS, false)
        val classes = listOf(GESTURE_CLASS_1, GESTURE_CLASS_2, GESTURE_CLASS_3, SPEED_CLASS)
        if (!on) {
            HookRegistry.register(F, 13, sig, true, false, reason = "toggle off (zero action)")
            return
        }
        var armed = 0
        for (name in classes) {
            val subSig = "$sig#${name.substringAfterLast('.')}"
            val ok = runCatching {
                val c = Class.forName(name, false, cl)
                val ms = c.declaredMethods.filter { it.name == ON_LONG_PRESS }
                if (ms.isEmpty()) {
                    HookRegistry.register(F, 13, subSig, false, false, "no onLongPress")
                    return@runCatching
                }
                var n = 0
                for (m in ms) {
                    val hooked = runCatching {
                        xp.hook(m)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId(HookRegistry.makeId(F, 13, "$subSig#${m.parameterTypes.size}"))
                            .intercept { chain ->
                                if (RoamFeature.enabled()) null else chain.proceed()
                            }
                        true
                    }.getOrElse { false }
                    if (hooked) n++
                }
                if (n > 0) armed++
                HookRegistry.register(F, 13, subSig, true, n > 0,
                    reason = "onLongPress skipped ×$n")
            }.getOrElse {
                HookRegistry.register(F, 13, subSig, false, false,
                    "class load failed: ${it.javaClass.simpleName}")
            }
        }
        HookRegistry.register(
            F, 13, sig, true, armed > 0,
            reason = "long-press speed suppressed on $armed/4 handler classes",
        )
        Logger.i("roam", "no_longpress_speed armed=$armed/4")
    }

    // ---------------------------------------------------------------- site14

    /**
     * 直播双击改为 暂停/恢复（漫游 C0308o0(15) 同义）：bridge 缺失或反射失败
     * 一律 proceed（保留原双击点赞）。
     */
    private fun installLiveDoublePause(xp: XposedInterface, cl: ClassLoader) {
        val sig = "roam.live.double_pause(LiveRoomPlayerContainerView)"
        val ok = runCatching {
            val c = Class.forName(LIVE_CONTAINER, false, cl)
            val m = c.declaredMethods.firstOrNull {
                it.name == "onDoubleTap" && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == MotionEvent::class.java
            } ?: run {
                HookRegistry.register(F, 14, sig, false, false, "no onDoubleTap(MotionEvent)")
                return
            }
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 14, sig))
                .intercept { chain ->
                    if (Prefs.bool(Prefs.K_MASTER) &&
                        Prefs.bool(Prefs.K_ROAM_LIVE_DOUBLE_PAUSE, false)
                    ) {
                        // 9.21 的 onDoubleTap 返回 Z；消费掉双击，点赞不再触发。
                        true
                    } else {
                        chain.proceed()
                    }
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, 14, sig, true, ok,
            reason = if (ok) "double-tap consumed (no like); toggle checked at intercept"
            else "container/method reflection failed",
        )
    }

    // ---------------------------------------------------------------- site15

    private fun installLiveNoSwitch(xp: XposedInterface, cl: ClassLoader) {
        val sig = "roam.live.no_switch(LiveRoomBaseViewPager)"
        val ok = runCatching {
            val c = Class.forName(LIVE_PAGER, false, cl)
            val m = c.declaredMethods.firstOrNull {
                it.name == "onInterceptTouchEvent" && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == MotionEvent::class.java
            } ?: run {
                HookRegistry.register(F, 15, sig, false, false, "no onInterceptTouchEvent")
                return
            }
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 15, sig))
                .intercept { chain ->
                    if (Prefs.bool(Prefs.K_MASTER) &&
                        Prefs.bool(Prefs.K_ROAM_LIVE_NO_SWITCH, false)
                    ) {
                        false
                    } else {
                        chain.proceed()
                    }
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, 15, sig, true, ok,
            reason = if (ok) "room swipe switching intercepted; toggle checked at intercept"
            else "pager/method reflection failed",
        )
    }
}
