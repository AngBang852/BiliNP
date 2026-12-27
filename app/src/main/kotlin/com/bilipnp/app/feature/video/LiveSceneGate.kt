package com.bilipnp.app.feature.video

import android.os.SystemClock

/**
 * 直播场景判断（2026-12-28）：视频超分 / 视频补帧在直播间里会让画面左右抖动
 * （真机：通透/老飞宇66 横屏游戏直播，只开 sr 或只开 memc 录屏都出现 ±12px 级水平跳变，
 * 两者都关不闪；用户确认「不闪」）。直播时这两个功能直接跳过，点播不受影响。
 *
 * 用 ActivityThread 的 mActivities 取未 paused/stopped 的 Activity 类名（含 LiveRoomActivity），
 * 缓存 1.2 秒，避免每帧反射。
 */
internal object LiveSceneGate {
    @Volatile private var at = 0L
    @Volatile private var cached = false

    fun inLiveRoom(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - at < 1200L) return cached
        at = now
        cached = runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val thread = atClass.getMethod("currentActivityThread").invoke(null) ?: return@runCatching false
            val f = atClass.getDeclaredField("mActivities").apply { isAccessible = true }
            val map = f.get(thread) as? Map<*, *> ?: return@runCatching false
            var found = false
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
                    if (name.contains("LiveRoomActivity")) {
                        found = true
                        break
                    }
                }
            }
            found
        }.getOrDefault(false)
        return cached
    }
}
