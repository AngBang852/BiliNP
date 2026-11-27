package com.bilipnp.app.feature.adblock

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AB 配置面：纯逻辑层 [AbConfigPolicy] + 装钩层的类型闸门 [AbConfigFeature.decideFor]。
 *
 * 这一批测试盯三件事：
 *
 * 1. **键名逐字对齐上游**（`ff.` / `ijkplayer.` 前缀抄错一个字符 = 覆盖永不命中，
 *    而宿主不会报错，真机上表现为「开关开了但没效果」这种最难查的故障）；
 * 2. **覆盖表只含开启项**（未开启的键不出现在表里 ⇒ 不干预宿主）；
 * 3. **P2P 一键三键的目标值方向相反**（AB 族 true / ijk 族 false，上游逐字），
 *    这是最容易在重构里被「顺手统一」掉的地方。
 */
class AbConfigPolicyTest {

    /** 五个开关的配置键：字面量 / 白名单 / 默认值全部钉住（`add_channel` 2026-10-21 整项下线）。 */
    private val switchKeys = listOf(
        "adblock.disable_avif" to Prefs.K_ADBLOCK_DISABLE_AVIF,
        "adblock.disallow_privacy_info" to Prefs.K_ADBLOCK_DISALLOW_PRIVACY,
        "roam.force_old_fav" to Prefs.K_ROAM_FORCE_OLD_FAV,
        "roam.disable_p2p_upload" to Prefs.K_ROAM_DISABLE_P2P_UPLOAD,
        "roam.disable_webview_alert" to Prefs.K_ROAM_DISABLE_WEBVIEW_ALERT,
    )

    // ---- 配置面契约（少一个键 ⇒ 真机上静默写不进去）----------------------------

    @Test
    fun `every ab switch key is whitelisted and allowed`() {
        for ((literal, key) in switchKeys) {
            assertEquals(literal, key)
            assertTrue(literal, Prefs.KEY_WHITELIST.contains(key))
            assertTrue(literal, Prefs.isAllowedKey(key))
        }
    }

    @Test
    fun `every ab switch defaults to off`() {
        // 默认关是刻意的：AB 覆盖会改变宿主行为，装完模块不改任何开关时行为必须与原生一致。
        for ((literal, key) in switchKeys) {
            assertFalse(literal, Prefs.bool(key))
        }
    }

    // ---- AB 键字面量（逐字抄上游）----------------------------------------------

    @Test
    fun `ab key literals match upstream verbatim`() {
        assertEquals("ff.image.avif_degrade", AbConfigPolicy.KEY_AVIF_DEGRADE)
        assertEquals("ff_noavif_enable", AbConfigPolicy.KEY_NO_AVIF)
        assertEquals("ff_player_fav_new", AbConfigPolicy.KEY_FAV_NEW)
        assertEquals("ff_channel_redirect_to_search", AbConfigPolicy.KEY_CHANNEL_REDIRECT)
        assertEquals("ff_live_room_player_close_p2p", AbConfigPolicy.KEY_P2P_LIVE_CLOSE)
        assertEquals("ijkplayer.p2p_hot_push", AbConfigPolicy.KEY_P2P_HOT_PUSH)
        assertEquals("ijkplayer.p2p_upload", AbConfigPolicy.KEY_P2P_UPLOAD)
        assertEquals("ijkplayer.p2p_download", AbConfigPolicy.KEY_P2P_DOWNLOAD)
        assertEquals(
            "ff.webview.controller.switch_tips_whitelist",
            AbConfigPolicy.KEY_WEBVIEW_TIPS_WHITELIST,
        )
        // 不在上游表里、但 7.4.0 真正在用的两个键（证据见各自的 KDoc）
        assertEquals("ff_image_avif_disable", AbConfigPolicy.KEY_IMAGE_AVIF_DISABLE)
        assertEquals("ff_open_collect_app_list", AbConfigPolicy.KEY_PRIVACY_APP_LIST)
    }

    @Test
    fun `privacy keys are the ten upstream literals`() {
        assertEquals(10, AbConfigPolicy.PRIVACY_KEYS.size)
        assertEquals(
            listOf(
                "ff_open_privacy.applist.info", "ff_open_bssid", "ff_open_imei_all",
                "ff_open_applist.info_all", "ff_open_applist.pk_all", "ff_open_privacy.pkglist",
                "ff_open_mac", "ff_open_meid_all", "ff_open_ssid", "ff_open_device_id_all",
            ),
            AbConfigPolicy.PRIVACY_KEYS,
        )
    }

    // ---- 覆盖表 -----------------------------------------------------------------

    @Test
    fun `all switches off yields an empty override table`() {
        assertTrue(AbConfigPolicy.overrides(AbConfigPolicy.Switches.ALL_OFF).isEmpty())
    }

    @Test
    fun `each switch only writes its own keys`() {
        val all = AbConfigPolicy.Switches.ALL_OFF

        assertEquals(
            mapOf(
                AbConfigPolicy.KEY_AVIF_DEGRADE to true,
                AbConfigPolicy.KEY_NO_AVIF to true,
                AbConfigPolicy.KEY_IMAGE_AVIF_DISABLE to true,
            ),
            AbConfigPolicy.overrides(all.copy(disableAvif = true)),
        )
        assertEquals(
            mapOf(AbConfigPolicy.KEY_FAV_NEW to false),
            AbConfigPolicy.overrides(all.copy(forceOldFav = true)),
        )
        assertEquals(
            mapOf(AbConfigPolicy.KEY_WEBVIEW_TIPS_WHITELIST to false),
            AbConfigPolicy.overrides(all.copy(disableWebviewAlert = true)),
        )
    }

    @Test
    fun `privacy switch writes all ten keys to false`() {
        val out = AbConfigPolicy.overrides(AbConfigPolicy.Switches.ALL_OFF.copy(disallowPrivacy = true))
        assertEquals(10, AbConfigPolicy.PRIVACY_KEYS.size)
        for (k in AbConfigPolicy.PRIVACY_KEYS) assertEquals(k, false, out[k])
        // 上游那 10 个键在 7.4.0 读不到（dex 0 命中），真正会被读的是这一个
        // （Lcom/bilibili/privacy/Privacy;->getInstalledApplications / getInstalledPackages）
        assertEquals(11, out.size)
        assertEquals(false, out[AbConfigPolicy.KEY_PRIVACY_APP_LIST])
    }

    @Test
    fun `p2p switch flips three keys in opposite directions`() {
        // 上游逐字：AB 族置 true、ijk 族置 false。统一方向会「关掉 p2p 却让直播 p2p 保持开启」。
        val out = AbConfigPolicy.overrides(AbConfigPolicy.Switches.ALL_OFF.copy(disableP2pUpload = true))
        assertEquals(
            mapOf(
                AbConfigPolicy.KEY_P2P_LIVE_CLOSE to true,
                AbConfigPolicy.KEY_P2P_HOT_PUSH to false,
                AbConfigPolicy.KEY_P2P_UPLOAD to false,
            ),
            out,
        )
    }

    @Test
    fun `prefer stable cdn switch only disables p2p download`() {
        // 上游 Settings.kt:42 + ConfigPatch.kt:63：这条挂在已有的「优选稳定CDN」开关上，
        // 不在菜单上新增条目（线路层在 UposFeature，这里只是缺的那一半）。
        val out = AbConfigPolicy.overrides(AbConfigPolicy.Switches.ALL_OFF.copy(preferStableCdn = true))
        assertEquals(mapOf(AbConfigPolicy.KEY_P2P_DOWNLOAD to false), out)
    }

    @Test
    fun `disable avif switch also writes the 7_4_0 key`() {
        // 上游那两个键在 7.4.0 的 dex 里连字面量都不存在（原始字节搜索 0 命中），宿主真正读的是
        // ff_image_avif_disable（classes3.dex，引用者 Lcom/bilibili/lib/image2/fresco/format/a;->a()Z）。
        // 少了这一条，「禁用AVIF图像格式」在真机上就是开了没效果。
        val out = AbConfigPolicy.overrides(AbConfigPolicy.Switches.ALL_OFF.copy(disableAvif = true))
        assertEquals(true, out[AbConfigPolicy.KEY_IMAGE_AVIF_DISABLE])
        assertEquals(3, out.size)
    }

    @Test
    fun `all switches on covers exactly the declared key set`() {
        // 完整性守卫：overrides() 里新增了键却忘了加进 ALL_KEYS 时，这条会红。
        val on = AbConfigPolicy.Switches(
            disableAvif = true, disallowPrivacy = true, forceOldFav = true,
            disableP2pUpload = true, disableWebviewAlert = true,
            preferStableCdn = true,
        )
        assertEquals(AbConfigPolicy.ALL_KEYS, AbConfigPolicy.overrides(on).keys)
    }

    // ---- decide ------------------------------------------------------------------

    @Test
    fun `decide returns null for a missing key`() {
        val overrides = AbConfigPolicy.overrides(AbConfigPolicy.Switches.ALL_OFF.copy(forceOldFav = true))
        assertNull(AbConfigPolicy.decide(null, overrides))
        assertNull(AbConfigPolicy.decide("ff.something.else", overrides))
    }

    @Test
    fun `decide returns the override value for a hit`() {
        val overrides = AbConfigPolicy.overrides(AbConfigPolicy.Switches.ALL_OFF.copy(forceOldFav = true))
        assertEquals(false, AbConfigPolicy.decide(AbConfigPolicy.KEY_FAV_NEW, overrides))
    }

    // ---- 装钩层的类型闸门 --------------------------------------------------------

    @Test
    fun `type gate passes through when defValue is not a Boolean`() {
        val overrides = AbConfigPolicy.overrides(AbConfigPolicy.Switches.ALL_OFF.copy(forceOldFav = true))
        // 同一个键被按 String / Long / null 读取时【绝不】返回 Boolean：
        // 上游是无条件返回定值，那会把 ClassCastException 打进宿主逻辑。
        for (defValue in listOf<Any?>(null, 1L, "yes", 1.5, listOf("x"))) {
            assertNull(
                "defValue=$defValue",
                AbConfigFeature.decideFor(AbConfigPolicy.KEY_FAV_NEW, defValue, overrides),
            )
        }
    }

    @Test
    fun `type gate decides normally for a boolean defValue`() {
        val overrides = AbConfigPolicy.overrides(AbConfigPolicy.Switches.ALL_OFF.copy(forceOldFav = true))
        assertEquals(
            false,
            AbConfigFeature.decideFor(AbConfigPolicy.KEY_FAV_NEW, true, overrides),
        )
        // 键不在覆盖表里 ⇒ 不干预，宿主的原值原样保留。
        assertNull(AbConfigFeature.decideFor("ff.unknown", true, overrides))
    }

    @Test
    fun `type gate is inert when nothing is switched on`() {
        assertNull(
            AbConfigFeature.decideFor(AbConfigPolicy.KEY_AVIF_DEGRADE, false, emptyMap()),
        )
    }
}
