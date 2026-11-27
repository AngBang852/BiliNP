package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * site58「番剧解析」（`PlayServerFeature`）在 JVM 上的可测面：门控、摘要、常量。
 *
 * JVM 单测里 `Prefs.sp` 为 null ⇒ 所有读取返回默认值（服务器全空）⇒ `enabled()` 必为 false，
 * 这正是「没填服务器就不装钩」的断言。
 */
class PlayServerFeatureTest {

    @Test
    fun `no server means the feature stays off`() {
        assertTrue(PlayServerFeature.activeServers().isEmpty())
        assertFalse(PlayServerFeature.enabled())
    }

    @Test
    fun `summary names both switches and the missing server`() {
        val text = PlayServerFeature.summary()
        assertTrue(text.contains("解锁番剧限制"))
        assertTrue(text.contains("下载限速"))
        assertTrue(text.contains("未填写"))
    }

    @Test
    fun `summary reports the live switch state`() {
        // 两个开关默认都是关的（Prefs 默认值），摘要必须如实说「关」
        assertFalse(PlayServerFeature.mainFuncOn())
        assertFalse(PlayServerFeature.fixDownloadOn())
        assertTrue(PlayServerFeature.summary().contains("关"))
    }

    @Test
    fun `signatures are unique and namespaced`() {
        assertTrue(PlayServerFeature.SIG_PGC.startsWith("roam."))
        assertTrue(PlayServerFeature.SIG_PGC_COMIC.startsWith("roam."))
        assertFalse(PlayServerFeature.SIG_PGC == PlayServerFeature.SIG_PGC_COMIC)
        assertEquals("番剧解析状态", PlayServerFeature.TITLE_FOR_MENU)
    }

    @Test
    fun `the keys the feature reads are whitelisted`() {
        val keys = listOf(
            Prefs.K_ROAM_MAIN_FUNC,
            Prefs.K_ROAM_FIX_DOWNLOAD,
            Prefs.K_ROAM_HK_SERVER,
            Prefs.K_ROAM_TH_SERVER,
            Prefs.K_ROAM_TW_SERVER,
            Prefs.K_ROAM_CN_SERVER,
            Prefs.K_ROAM_ACCESS_KEY,
        )
        for (key in keys) {
            assertTrue("键 $key 不在白名单里", Prefs.KEY_WHITELIST.contains(key))
            assertTrue("键 $key 被 isAllowedKey 拒绝", Prefs.isAllowedKey(key))
        }
    }

    @Test
    fun `area order follows the unlock policy`() {
        // 四区顺序必须与「解析服务器」菜单行一致，否则「第一个填了的区」会与用户预期不符
        assertEquals(listOf("hk", "th", "tw", "cn"), UnlockPolicy.AREAS)
    }
}
