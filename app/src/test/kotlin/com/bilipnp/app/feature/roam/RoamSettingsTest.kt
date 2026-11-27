package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RoamSettings] 的 JVM 单测。
 *
 * 最后一个用例是**法律红线的回归守护**：注册表里永远不允许出现
 * 区域解锁 / 代理 / CDN 改写类开关（技术方案 §5.4.4 / R11）。
 */
class RoamSettingsTest {

    @Test
    fun `registry has eight toggles with stable keys`() {
        assertEquals(8, RoamSettings.REGISTRY.size)
        assertEquals(
            listOf(
                "roam.comment_copy", "roam.comment_copy_enhance", "roam.copy_comment",
                "roam.playback_speed", "roam.subtitle_save",
                "roam.home_filter", "roam.live_float", "roam.live_qoe",
            ),
            RoamSettings.REGISTRY.map { it.key },
        )
    }

    /**
     * 批次7 新增不变量：注册表键必须全部在 [Prefs.KEY_WHITELIST] 里。
     * 少了这一条就会出现"设置页能开关、推送通道拒写"的静默失效。
     */
    @Test
    fun `every toggle key is whitelisted in Prefs`() {
        for (t in RoamSettings.REGISTRY) {
            assertTrue(
                "toggle key ${t.key} missing from Prefs.KEY_WHITELIST",
                Prefs.KEY_WHITELIST.contains(t.key),
            )
        }
    }

    /** 键必须唯一（byKey 索引依赖这条）。 */
    @Test
    fun `toggle keys are unique and resolvable`() {
        val keys = RoamSettings.REGISTRY.map { it.key }
        assertEquals(keys.size, keys.toSet().size)
        for (k in keys) assertEquals(k, RoamToggle.fromKey(k)?.key)
        assertNull(RoamToggle.fromKey("roam.no_such_key"))
    }

    @Test
    fun `all toggles default off`() {
        // 功能默认关（BLOCKER-3 默认值表纪律）：装上即无行为变化
        assertTrue(RoamSettings.REGISTRY.none { it.default })
    }

    @Test
    fun `effective requires master and feature switches`() {
        val t = RoamToggle.COMMENT_COPY
        // 全开 + 用户覆盖开 → 生效
        assertTrue(RoamSettings.effective(t, master = true, featureOn = true, stored = true))
        // 总开关关 → 一律关
        assertFalse(RoamSettings.effective(t, master = false, featureOn = true, stored = true))
        // feature 关 → 一律关
        assertFalse(RoamSettings.effective(t, master = true, featureOn = false, stored = true))
        // 未存储 → 回落默认（false）
        assertFalse(RoamSettings.effective(t, master = true, featureOn = true, stored = null))
    }

    @Test
    fun `storedValue only resolves known keys`() {
        assertEquals(true, RoamSettings.storedValue("roam.playback_speed", true))
        assertEquals(false, RoamSettings.storedValue("roam.playback_speed", false))
        assertNull(RoamSettings.storedValue("roam.unknown_key", true))
        assertNull(RoamSettings.storedValue(null, true))
    }

    @Test
    fun `summary lists every toggle`() {
        val s = RoamSettings.summary(RoamToggle.entries.associateWith { false })
        assertEquals(
            "roam.comment_copy=false,roam.comment_copy_enhance=false,roam.copy_comment=false," +
                "roam.playback_speed=false,roam.subtitle_save=false," +
                "roam.home_filter=false,roam.live_float=false,roam.live_qoe=false",
            s,
        )
    }

    @Test
    fun `registry never contains the forbidden red-line switches`() {
        // 法律红线（上游 Cease & Desist 的四类行为）：键不得出现
        val forbidden = listOf("region", "proxy", "cdn", "unlock", "auth", "limit")
        for (t in RoamSettings.REGISTRY) {
            for (f in forbidden) {
                assertFalse(
                    "toggle key ${t.key} must never contain '$f'",
                    t.key.contains(f, ignoreCase = true),
                )
                assertFalse(
                    "toggle label ${t.label} must never contain '$f'",
                    t.label.contains(f, ignoreCase = true),
                )
            }
        }
    }
}
