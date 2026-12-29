package com.bilipnp.app.feature.video

import android.os.SystemClock

/**
 * 场景闸门：视频超分（FxSr）/ 视频补帧（FxMemc）在两类场景里会让画面抖动，直接跳过。
 *
 * 1. 直播间（2026-12-28）：通透/老飞宇66 横屏游戏直播，只开 sr 或只开 memc 录屏都出现
 *    ±12px 级水平跳变，两者都关不闪；直播时跳过。
 * 2. 竖屏视频播放器 StoryVideoActivity（2026-12-29）：1080x1920 / 1078x1920 的竖屏视频在
 *    1440x2821 窗口里铺满高度显示时，宿主给的 mDisplayRect 比窗口宽（如 -38,125,1479,2821），
 *    超分按裁剪后的 rect 重画会把画面横向压扁约 5%（1517→1440），补帧的光流也在整窗
 *    1440x2821 上插帧——用户反馈「竖屏视频播放画面间歇抖动」。竖屏播放器里跳过 sr/memc，
 *    普通点播（含 story 之外的横屏全屏）不受影响。
 *
 * 用 ActivityThread 的 mActivities 取未 paused/stopped 的 Activity 类名，缓存 1.2 秒，避免每帧反射。
 */
internal object LiveSceneGate {
    @Volatile private var at = 0L
    @Volatile private var cachedLive = false
    @Volatile private var cachedStory = false

    /** 是否在直播间（LiveRoomActivity 在前台且未 paused/stopped）。 */
    fun inLiveRoom(): Boolean {
        refresh()
        return cachedLive
    }

    /** 是否在竖屏视频播放器（StoryVideoActivity 在前台且未 paused/stopped）。 */
    fun inStoryVideo(): Boolean {
        refresh()
        return cachedStory
    }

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
                    if (name.contains("StoryVideoActivity")) story = true
                }
            }
        }
        cachedLive = live
        cachedStory = story
    }
}
