package com.bilipnp.app.feature.video

import android.app.Activity
import android.os.SystemClock
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.hook.IHookBridge
import com.bilipnp.app.core.util.Logger
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 场景闸门：视频超分（FxSr）/ 视频补帧（FxMemc）在两类场景里会让画面抖动/闪烁，直接跳过。
 *
 * 1. 直播间（2026-12-28）：通透/老飞宇66 横屏游戏直播，只开 sr 或只开 memc 录屏都出现
 *    ±12px 级水平跳变，两者都关不闪；直播时跳过。
 * 2. 竖屏视频播放器 StoryVideoActivity（2026-12-29）：1080x1920 / 1078x1920 的竖屏视频在
 *    1440x2821 窗口里铺满高度显示时，宿主给的 mDisplayRect 比窗口宽（如 -38,125,1479,2821），
 *    超分按裁剪后的 rect 重画会把画面横向压扁约 5%（1517→1440），补帧的光流也在整窗
 *    1440x2821 上插帧——用户反馈「竖屏视频播放画面间歇抖动」。竖屏播放器里跳过 sr/memc，
 *    普通点播（含 story 之外的横屏全屏）不受影响。
 * 3. ★ 2027-01-02：竖屏视频「全屏」= `StoryTransparentActivity`（详情页半屏点全屏后覆盖在
 *    UnitedBizDetailsActivity 上的透明播放页，继承 StoryVideoActivity）。原来闸门只看
 *    `ActivityThread.mActivities` 的 paused/stopped 标志、缓存 1.2 秒：进/出全屏后最多 1.2 秒
 *    仍沿用旧结论 —— 全屏里补帧/超分按全屏 rect（日志实测 rect=-69,147,1510,2954，比 1440 宽）
 *    多处理若干帧再突然停掉，画面就会「闪一下」。现在改成在 Activity 生命周期上直接记账：
 *    onResume 返回后登记、onPause/onDestroy 一进来就摘掉，闸门随页面切换**立刻**翻转，
 *    不再有 1.2 秒窗口。反射扫 mActivities 只保留作「生命周期钩子还没见过任何事件」时的兜底。
 */
internal object LiveSceneGate {
    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 264
    private const val SIG_PREFIX = "fx.gate(Activity#"

    @Volatile private var at = 0L
    @Volatile private var cachedLive = false
    @Volatile private var cachedStory = false

    /** 生命周期钩子见过的事件数；>0 之后 inLiveRoom/inStoryVideo 以集合为准（毫秒级翻转）。 */
    @Volatile private var hookEvents = 0

    /** 当前处于 resumed（前台）的直播 / 竖屏视频 Activity 实例（onPause 即摘除）。 */
    private val resumedLive = Collections.newSetFromMap(ConcurrentHashMap<Any, Boolean>())
    private val resumedStory = Collections.newSetFromMap(ConcurrentHashMap<Any, Boolean>())

    private val installed = AtomicBoolean(false)

    /** 装 Activity 生命周期钩子（幂等）。调用点在 ModuleCore 装 FxSr/FxMemc 之前，常装、开关现查。 */
    fun install(xp: IHookBridge) {
        if (!installed.compareAndSet(false, true)) return
        var armed = 0
        armed += hookLifecycle(xp, "onResume", resumed = true)
        armed += hookLifecycle(xp, "onPause", resumed = false)
        armed += hookLifecycle(xp, "onDestroy", resumed = false)
        HookRegistry.register(
            F, SITE, SIG_PREFIX + "lifecycle)", true, armed > 0,
            if (armed > 0) "armed on $armed Activity lifecycle hook(s) -> live/story scene flags"
            else "hook() failed / Activity lifecycle method not found",
        )
        Logger.i("roam", "fx gate lifecycle hooks armed=$armed")
    }

    private fun hookLifecycle(xp: IHookBridge, name: String, resumed: Boolean): Int {
        val m = runCatching { Activity::class.java.getDeclaredMethod(name) }.getOrNull() ?: return 0
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_PREFIX + name + ")"))
                .intercept { chain ->
                    if (resumed) {
                        // onResume 走完（宿主已把 Activity 置为 resumed）再登记
                        val r = chain.proceed()
                        mark(chain.thisObject, true)
                        r
                    } else {
                        // onPause / onDestroy 一进来就摘掉（离开前台）
                        mark(chain.thisObject, false)
                        chain.proceed()
                    }
                }
        }.isSuccess
        return if (ok) 1 else 0
    }

    private fun mark(obj: Any?, resumed: Boolean) {
        val act = obj as? Activity ?: return
        val name = act.javaClass.name
        val live = name.contains("LiveRoomActivity")
        val story = name.contains("StoryVideoActivity") || name.contains("StoryTransparentActivity")
        hookEvents++
        if (!live && !story) return
        if (resumed) {
            if (live) resumedLive.add(act)
            if (story) resumedStory.add(act)
        } else {
            if (live) resumedLive.remove(act)
            if (story) resumedStory.remove(act)
        }
    }

    /** 是否在直播间（LiveRoomActivity 在前台）。 */
    fun inLiveRoom(): Boolean {
        if (hookEvents > 0) return resumedLive.isNotEmpty()
        refresh()
        return cachedLive
    }

    /** 是否在竖屏视频播放器（StoryVideoActivity / StoryTransparentActivity 在前台）。 */
    fun inStoryVideo(): Boolean {
        if (hookEvents > 0) return resumedStory.isNotEmpty()
        refresh()
        return cachedStory
    }

    /** 兜底：生命周期钩子还没见过事件时，反射扫 ActivityThread.mActivities（缓存 1.2 秒）。 */
    private fun refresh() {
        val now = SystemClock.uptimeMillis()
        if (now - at < 1200L) return
        at = now
        var live = false
        var story = false
        runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val thread = atClass.getMethod("currentActivityThread").invoke(null) ?: return@runCatching
            val f = atClass.getDeclaredField("mActivities").apply { isAccessible = true }
            val map = f.get(thread) as? Map<*, *> ?: return@runCatching
            for (v in map.values) {
                if (v == null) continue
                val paused = runCatching {
                    v.javaClass.getDeclaredField("paused").apply { isAccessible = true }.getBoolean(v)
                }.getOrDefault(true)
                val stopped = runCatching {
                    v.javaClass.getDeclaredField("stopped").apply { isAccessible = true }.getBoolean(v)
                }.getOrDefault(true)
                if (!paused && !stopped) {
                    val act = runCatching {
                        v.javaClass.getDeclaredField("activity").apply { isAccessible = true }.get(v)
                    }.getOrNull()
                    val name = act?.javaClass?.name ?: ""
                    if (name.contains("LiveRoomActivity")) live = true
                    if (name.contains("StoryVideoActivity") || name.contains("StoryTransparentActivity")) story = true
                }
            }
        }
        cachedLive = live
        cachedStory = story
    }
}
