package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次4 · 播放体验 纯逻辑与锚点常量守护（2026-10-14）。
 *
 * 锚点值全部来自 7.4.0 全 18 dex 原始串扫描 + dump 级成员验证（阶段记录-2026-10-14）：
 * - DMMoss / dmSegMobile / DmSegMobileReply.elems 三方法 / DanmakuElem.getWeight；
 * - GestureService 三内部类 + videopage speed c$b 的 onLongPress；
 * - LiveRoomPlayerContainerView.onDoubleTap(MotionEvent) + getPlayerCommonBridge；
 * - LiveRoomBaseViewPager.onInterceptTouchEvent(MotionEvent)。
 */
class PlayerExperienceTest {

    // ---- 弹幕保留判定 -----------------------------------------------------------

    @Test
    fun danmaku_unknownWeight_kept() {
        assertTrue(PlayerExperience.shouldKeepDanmaku(null, 5))
    }

    @Test
    fun danmaku_weightBelowThreshold_dropped() {
        assertFalse(PlayerExperience.shouldKeepDanmaku(3, 4))
    }

    @Test
    fun danmaku_weightAtThreshold_kept() {
        assertTrue(PlayerExperience.shouldKeepDanmaku(4, 4))
    }

    @Test
    fun danmaku_weightAboveThreshold_kept() {
        assertTrue(PlayerExperience.shouldKeepDanmaku(9, 6))
    }

    @Test
    fun danmaku_thresholdZero_keepsEverything() {
        // 阈值 0 = 功能关（install 层已拦截，纯函数兜底语义一致）
        assertTrue(PlayerExperience.shouldKeepDanmaku(0, 0))
    }

    // ---- 伪装多窗口纯逻辑 -------------------------------------------------------

    @Test
    fun fakeMultiWindow_onlyWhenEnabledAndReporting() {
        assertTrue(PlayerExperience.shouldFakeMultiWindow(reporting = true, enabled = true))
        assertFalse(PlayerExperience.shouldFakeMultiWindow(reporting = true, enabled = false))
        assertFalse(PlayerExperience.shouldFakeMultiWindow(reporting = false, enabled = true))
        assertFalse(PlayerExperience.shouldFakeMultiWindow(reporting = false, enabled = false))
    }

    // ---- 锚点常量契约（7.4.0 实测值） -------------------------------------------

    @Test
    fun anchors_danmaku() {
        assertEquals("com.bapis.bilibili.community.service.dm.v1.DMMoss", PlayerExperience.DM_MOSS)
        assertEquals("dmSegMobile", PlayerExperience.DM_METHOD)
        assertEquals("getElemsList", PlayerExperience.REPLY_GET_ELEMS)
        assertEquals("clearElems", PlayerExperience.REPLY_CLEAR_ELEMS)
        assertEquals("addAllElems", PlayerExperience.REPLY_ADD_ALL_ELEMS)
        assertEquals("getWeight", PlayerExperience.ELEM_GET_WEIGHT)
    }

    @Test
    fun anchors_gestureClasses() {
        assertEquals(
            "tv.danmaku.biliplayerimpl.gesture.GestureService\$initInnerLongPressListener\$1",
            PlayerExperience.GESTURE_CLASS_1,
        )
        assertEquals("tv.danmaku.biliplayerimpl.gesture.GestureService\$e", PlayerExperience.GESTURE_CLASS_2)
        assertEquals("tv.danmaku.biliplayerimpl.gesture.f\$b", PlayerExperience.GESTURE_CLASS_3)
        assertEquals(
            "tv.danmaku.bili.videopage.player.features.speed.c\$b",
            PlayerExperience.SPEED_CLASS,
        )
        assertEquals("onLongPress", PlayerExperience.ON_LONG_PRESS)
    }

    @Test
    fun anchors_liveClasses() {
        assertEquals(
            "com.bilibili.bililive.room.ui.roomv3.player.container.LiveRoomPlayerContainerView",
            PlayerExperience.LIVE_CONTAINER,
        )
        assertEquals(
            "com.bilibili.bililive.room.ui.roomv3.base.view.LiveRoomBaseViewPager",
            PlayerExperience.LIVE_PAGER,
        )
        assertEquals("getPlayerCommonBridge", PlayerExperience.BRIDGE_GETTER)
    }

    // ---- Prefs 键契约 -----------------------------------------------------------

    @Test
    fun prefsKeys_newBatch4() {
        assertEquals("roam.danmaku.weight", Prefs.K_ROAM_DANMAKU_WEIGHT)
        assertEquals("roam.player.no_longpress_speed", Prefs.K_ROAM_PLAYER_NO_LONGPRESS)
        assertEquals("roam.player.fake_multiwindow", Prefs.K_ROAM_PLAYER_FAKE_MULTIWINDOW)
        assertEquals("roam.live.double_pause", Prefs.K_ROAM_LIVE_DOUBLE_PAUSE)
        assertEquals("roam.live.no_switch", Prefs.K_ROAM_LIVE_NO_SWITCH)
        assertTrue(Prefs.K_ROAM_DANMAKU_WEIGHT.startsWith(Prefs.K_ROAM_PREFIX))
        assertTrue(Prefs.K_ROAM_PLAYER_NO_LONGPRESS.startsWith(Prefs.K_ROAM_PREFIX))
        assertTrue(Prefs.K_ROAM_LIVE_NO_SWITCH.startsWith(Prefs.K_ROAM_PREFIX))
    }
}
