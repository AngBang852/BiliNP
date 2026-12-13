package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「不锁定屏幕旋转方向」的纯逻辑单测（批次19）。
 *
 * 上游落点：`patches/protobuf/hooks/PlayURLPlayViewUGC.kt:61-80`（运行期响应侧，
 * 不是 patcher 注入）——`Utils.isHd() && NotLockOrientation()` →
 * `height > width ? SCREEN_ORIENTATION_UNSPECIFIED : SCREEN_ORIENTATION_BEHIND`。
 *
 * 宿主锚点（dxq.py，2026-10-17，classes12.dex 逐条已验）：
 * `PlayURLMoss#playView`、`PlayViewReply#hasVideoInfo/getVideoInfo`、
 * `VideoInfo#getStreamListList`、`Stream#hasDashVideo/getDashVideo`、
 * `DashVideo#getWidth/getHeight`、`VideoDetailsActivity#onCreate/onPause/onResume`（0x4）。
 */
class NolockOrientationPolicyTest {

    @Test
    fun `host anchors are the dex-verified ones`() {
        assertEquals(107, NolockOrientationPolicy.SITE)
        assertEquals(108, NolockOrientationPolicy.SITE_ACTIVITY)
        assertEquals("com.bapis.bilibili.app.playurl.v1.PlayURLMoss", NolockOrientationPolicy.PLAYURL_MOSS)
        assertEquals("playView", NolockOrientationPolicy.PLAY_VIEW)
        // 9.20+ 统一详情页类名（7.4.0 的 `com.bilibili.video.videodetail.VideoDetailsActivity`
        // 已不在新宿主里；见 NolockOrientationPolicy 的 KDoc 与 versionNote()）。
        assertEquals(
            "com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity",
            NolockOrientationPolicy.ACTIVITY_CLASS,
        )
        assertEquals("onResume", NolockOrientationPolicy.ACTIVITY_TRACK_METHOD)
        assertEquals("setRequestedOrientation", NolockOrientationPolicy.SET_REQUESTED_ORIENTATION)
        // 方向常量：ActivityInfo 的真实取值，不许漂移
        assertEquals(-1, NolockOrientationPolicy.ORIENT_UNSPECIFIED)
        assertEquals(3, NolockOrientationPolicy.ORIENT_BEHIND)
        // 两个 site 不能撞：一个管响应、一个管活动追踪
        assertTrue(NolockOrientationPolicy.SITE != NolockOrientationPolicy.SITE_ACTIVITY)
        assertTrue(NolockOrientationPolicy.SIG != NolockOrientationPolicy.SIG_ACTIVITY)
        assertTrue(NolockOrientationPolicy.SIG.contains("nolock_orientation"))
        assertTrue(NolockOrientationPolicy.SIG_ACTIVITY.contains("nolock_orientation"))
    }

    @Test
    fun `version note keeps the degradation on record`() {
        val note = NolockOrientationPolicy.versionNote()
        // 锚点事实
        assertTrue(note, note.contains("PlayURLMoss"))
        assertTrue(note, note.contains("streamListList"))
        assertTrue(note, note.contains("dashVideo"))
        assertTrue(note, note.contains("VideoDetailsActivity"))
        // 半装事实：没有上游的 isHd 前置
        assertTrue(note, note.contains("isHd"))
        assertTrue(note, note.contains("半装"))
    }

    @Test
    fun `portrait video asks for unspecified orientation`() {
        assertEquals(
            NolockOrientationPolicy.ORIENT_UNSPECIFIED,
            NolockOrientationPolicy.orientationFor(1080, 1920),
        )
        // 1 像素差也算竖屏
        assertEquals(NolockOrientationPolicy.ORIENT_UNSPECIFIED, NolockOrientationPolicy.orientationFor(1080, 1081))
    }

    @Test
    fun `landscape and square video ask for behind`() {
        assertEquals(NolockOrientationPolicy.ORIENT_BEHIND, NolockOrientationPolicy.orientationFor(1920, 1080))
        // 正方形不算竖屏（上游条件是严格的 height > width）
        assertEquals(NolockOrientationPolicy.ORIENT_BEHIND, NolockOrientationPolicy.orientationFor(1080, 1080))
        assertEquals(NolockOrientationPolicy.ORIENT_BEHIND, NolockOrientationPolicy.orientationFor(1, 1))
    }

    @Test
    fun `dirty sizes never change the orientation`() {
        assertNull(NolockOrientationPolicy.orientationFor(0, 0))
        assertNull(NolockOrientationPolicy.orientationFor(0, 1920))
        assertNull(NolockOrientationPolicy.orientationFor(1080, 0))
        assertNull(NolockOrientationPolicy.orientationFor(-1080, -1920))
        assertNull(NolockOrientationPolicy.orientationFor(1080, -1))
    }

    @Test
    fun `describe covers both states`() {
        assertEquals("off", NolockOrientationPolicy.describe(false))
        assertTrue(NolockOrientationPolicy.describe(true).contains("UNSPECIFIED"))
        assertTrue(NolockOrientationPolicy.describe(true).contains("BEHIND"))
    }

    @Test
    fun `the key is whitelisted namespaced and defaults to off`() {
        assertEquals(Prefs.K_ROAM_NOLOCK_ORIENTATION, NolockOrientationPolicy.KEY)
        assertEquals("roam.nolock_orientation", Prefs.K_ROAM_NOLOCK_ORIENTATION)
        assertTrue(Prefs.K_ROAM_NOLOCK_ORIENTATION.startsWith("roam."))
        assertTrue(
            "必须在 Prefs.KEY_WHITELIST 里",
            Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_NOLOCK_ORIENTATION),
        )

        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertTrue("DEFAULTS 缺少该键", defaults.containsKey(Prefs.K_ROAM_NOLOCK_ORIENTATION))
        assertFalse(
            "默认值必须是 false（装上即无行为变化）",
            defaults[Prefs.K_ROAM_NOLOCK_ORIENTATION] == true,
        )
    }
}
