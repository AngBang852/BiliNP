package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * site55「解除播放限制」纯逻辑单测。
 *
 * 这一项的核心风险不是算法而是**口径**：只动四项能力、只做「不给→给」、不碰会员字段。
 * 所以这里的断言重心在常量/名单/门控语义，而不是复杂计算。
 */
class PlayLimitPolicyTest {

    @Test
    fun `the four upstream confs are targeted and nothing else`() {
        assertEquals(
            listOf("getBackgroundPlayConf", "getCastConf", "getSmallWindowConf", "getLockScreenConf"),
            PlayLimitPolicy.CONF_GETTERS,
        )
        // 每一项都必须以 getXxxConf 形态出现（反射是按名字取的）。
        assertTrue(PlayLimitPolicy.CONF_GETTERS.all { it.startsWith("get") && it.endsWith("Conf") })
        // 点赞/投币/清晰度这类不属于「播放限制」的子能力一个都不能进来。
        assertFalse(PlayLimitPolicy.CONF_GETTERS.any { it.contains("Like") || it.contains("Coin") })
        assertFalse(PlayLimitPolicy.CONF_GETTERS.any { it.contains("Definition") || it.contains("Selections") })
    }

    @Test
    fun `getters and labels line up one to one`() {
        assertEquals(PlayLimitPolicy.CONF_GETTERS.size, PlayLimitPolicy.CONF_LABELS.size)
        assertEquals(PlayLimitPolicy.CONF_GETTERS.size, PlayLimitPolicy.CONF_GETTERS.toSet().size)
        assertEquals(PlayLimitPolicy.CONF_LABELS.size, PlayLimitPolicy.CONF_LABELS.toSet().size)
        assertTrue(PlayLimitPolicy.CONF_LABELS.all { it.isNotBlank() })
    }

    @Test
    fun `unlock only flips a value the host denied`() {
        assertTrue(PlayLimitPolicy.shouldUnlock(enabled = true, hostShow = false))
        // 宿主已经给了就别动（不剥夺宿主能力）。
        assertFalse(PlayLimitPolicy.shouldUnlock(enabled = true, hostShow = true))
        // 开关关着时无论如何都不动。
        assertFalse(PlayLimitPolicy.shouldUnlock(enabled = false, hostShow = false))
        assertFalse(PlayLimitPolicy.shouldUnlock(enabled = false, hostShow = true))
    }

    @Test
    fun `describe distinguishes off and on`() {
        val off = PlayLimitPolicy.describe(false)
        val on = PlayLimitPolicy.describe(true)
        assertNotEquals(off, on)
        assertTrue(off.contains("已关闭"))
        assertTrue(on.contains("已开启"))
        // 开着时要把四项都点出来，避免「开了但不知道开了什么」。
        assertTrue(PlayLimitPolicy.CONF_LABELS.all { on.contains(it) })
    }

    @Test
    fun `conf summary lists all four labels`() {
        val summary = PlayLimitPolicy.confSummary()
        assertTrue(PlayLimitPolicy.CONF_LABELS.all { summary.contains(it) })
        assertTrue(summary.contains(" / "))
    }

    @Test
    fun `anchors are stable`() {
        assertEquals(55, PlayLimitPolicy.SITE)
        assertEquals("getPlayConf", PlayLimitPolicy.METHOD_GET_PLAY_CONF)
        // javalite 生成的字段名带下划线，写错就永远写不进字段。
        assertEquals("show_", PlayLimitPolicy.FIELD_SHOW)
        assertEquals("getShow", PlayLimitPolicy.METHOD_GET_SHOW)
        assertEquals("roam.unlock_play_limit(PlayURLMoss.playView)", PlayLimitPolicy.SIG_UGC)
        assertEquals("roam.unlock_play_limit.pgc(PlayURLMoss.playView)", PlayLimitPolicy.SIG_PGC)
        assertNotEquals(PlayLimitPolicy.SIG_UGC, PlayLimitPolicy.SIG_PGC)
    }

    @Test
    fun `title and summary are non empty and mention the server free nature`() {
        assertEquals("解除播放限制", PlayLimitPolicy.TITLE)
        assertTrue(PlayLimitPolicy.SUMMARY.isNotBlank())
        assertTrue(PlayLimitPolicy.SUMMARY.contains("解析服务器"))
    }

    @Test
    fun `the pref key is whitelisted and defaults to off`() {
        assertEquals("roam.unlock_play_limit", Prefs.K_ROAM_UNLOCK_PLAY_LIMIT)
        assertTrue(Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_UNLOCK_PLAY_LIMIT))
        assertTrue(Prefs.isAllowedKey(Prefs.K_ROAM_UNLOCK_PLAY_LIMIT))
        // 键名不含 path/dir，不会被 isAllowedKey 的路径闸拒掉。
        assertFalse(Prefs.K_ROAM_UNLOCK_PLAY_LIMIT.contains("path"))
        assertFalse(Prefs.K_ROAM_UNLOCK_PLAY_LIMIT.contains("dir"))
        // JVM 单测里 sp 为 null ⇒ 读到默认值 false。
        assertFalse(Prefs.bool(Prefs.K_ROAM_UNLOCK_PLAY_LIMIT))
    }

    @Test
    fun `the feature is off by default so no hook is armed`() {
        assertFalse(PlayLimitFeature.enabled())
        assertEquals(PlayLimitPolicy.describe(false), PlayLimitFeature.summary())
    }

    @Test
    fun `conf getters map onto their setters`() {
        // builder 往返用（对抗审查 E1 的修法）：getBackgroundPlayConf -> setBackgroundPlayConf。
        assertEquals("setBackgroundPlayConf", PlayLimitPolicy.setterOf("getBackgroundPlayConf"))
        assertEquals("setCastConf", PlayLimitPolicy.setterOf("getCastConf"))
        assertEquals("setSmallWindowConf", PlayLimitPolicy.setterOf("getSmallWindowConf"))
        assertEquals("setLockScreenConf", PlayLimitPolicy.setterOf("getLockScreenConf"))
        assertNull(PlayLimitPolicy.setterOf("setCastConf"))
        assertNull(PlayLimitPolicy.setterOf("get"))
        assertNull(PlayLimitPolicy.setterOf(""))
        PlayLimitPolicy.CONF_GETTERS.forEach { assertNotNull(PlayLimitPolicy.setterOf(it)) }
    }

    @Test
    fun `builder round trip constants stay stable`() {
        assertEquals("setPlayConf", PlayLimitPolicy.METHOD_SET_PLAY_CONF)
        assertEquals("toBuilder", PlayLimitPolicy.METHOD_TO_BUILDER)
        assertEquals("build", PlayLimitPolicy.METHOD_BUILD)
        assertEquals("show_", PlayLimitPolicy.FIELD_SHOW)
        assertEquals("getShow", PlayLimitPolicy.METHOD_GET_SHOW)
    }
}
