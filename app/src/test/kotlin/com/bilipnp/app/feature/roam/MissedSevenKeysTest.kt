package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次8 第八段（MISSED 复验后补做）新增的 7 个键的配置面契约。
 *
 * 7 个键分布在三个 feature（site51/52/53）与启动图四项（site54）里，
 * 这里集中断言「都在白名单、都能过 `isAllowedKey`、默认值都是关」——
 * 少一个键就会在真机上静默写不进去（`Prefs.putLocal` 会直接返回 false）。
 */
class MissedSevenKeysTest {

    private val switches = listOf(
        "roam.splash_force_full" to Prefs.K_ROAM_SPLASH_FORCE_FULL,
        "roam.splash_dark_background" to Prefs.K_ROAM_SPLASH_DARK_BG,
    )

    private val urls = listOf(
        "roam.splash_logo_url" to Prefs.K_ROAM_SPLASH_LOGO_URL,
        "roam.splash_image_url" to Prefs.K_ROAM_SPLASH_IMAGE_URL,
    )

    @Test
    fun `every new key is whitelisted and allowed`() {
        for ((literal, key) in switches + urls) {
            assertTrue(literal, literal == key)
            assertTrue(literal, Prefs.KEY_WHITELIST.contains(key))
            assertTrue(literal, Prefs.isAllowedKey(key))
        }
    }

    @Test
    fun `every new switch defaults to off`() {
        for ((_, key) in switches) {
            assertFalse(key, Prefs.bool(key))
        }
    }

    @Test
    fun `both url keys default to empty so nothing is replaced`() {
        for ((_, key) in urls) {
            assertTrue(key, Prefs.string(key).isEmpty())
        }
    }
}
