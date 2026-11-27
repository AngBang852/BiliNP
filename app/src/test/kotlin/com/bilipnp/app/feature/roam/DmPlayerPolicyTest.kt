package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「弹幕与播放器 protobuf 面」六项的纯逻辑单测（批次15）。
 *
 * 上游落点：`patches/protobuf/hooks/DmSegMobile.kt:38-50`（时间点空降）、
 * `DmView.kt:58-64`（旧版面板，改 kv 实验位 `dm_config_panel_exp`）、`DmView.kt:165-171`（AI 中文字幕）、
 * `PlayURLPlayConf.kt:22-23`（记住无损）、`ViewContinuousPlay.kt:22-23`（禁自动连播）、
 * `ViewProgress.kt:49-50`（关章节进度条）。
 *
 * 宿主锚点：classes12/13.dex 实测（2026-10-17）——`DMMoss{dmView, dmSegMobile}`、
 * `DmSegMobileReply.getElemsList` + `DanmakuElem{getAction, setAction, getContent}`、
 * `DmViewReply{getSubtitle, getPlayerConfig}` + `VideoSubtitle.getSubtitlesList` +
 * `SubtitleItem{getLan, setLan, setType}` + `SubtitleType.CC` +
 * `DanmuPlayerViewConfig.clearDanmukuPlayerConfigPanel`、
 * `PlayURLMoss.playConf` → `PlayConfReply.getPlayConf()PlayAbilityConf` → `getLossLessConf()CloudConf`
 * → `getConfValue()ConfValue` → `setSwitchVal(Z)`、
 * `ViewMoss{continuousPlay, viewProgress}` + `ContinuousPlayReply.clearRelates` +
 * `ViewProgressReply.setPointPermanent(Z)`。
 */
class DmPlayerPolicyTest {

    // ---------------- 锚点与站点号 ----------------

    @Test
    fun `host anchors are the dex-verified ones`() {
        assertEquals("com.bapis.bilibili.community.service.dm.v1.DMMoss", DmPlayerPolicy.DM_MOSS)
        assertEquals("dmView", DmPlayerPolicy.DM_VIEW_METHOD)
        assertEquals("dmSegMobile", DmPlayerPolicy.DM_SEG_METHOD)
        assertEquals("getElemsList", DmPlayerPolicy.ELEMS_LIST)
        assertEquals("setAction", DmPlayerPolicy.ELEM_SET_ACTION)
        assertEquals("airborne:", DmPlayerPolicy.AIRBORNE_PREFIX)
        assertEquals("getSubtitlesList", DmPlayerPolicy.SUBTITLE_LIST)
        assertEquals("ai-zh", DmPlayerPolicy.LAN_AI_ZH)
        assertEquals("zh-Hans", DmPlayerPolicy.LAN_HANS)
        assertEquals("CC", DmPlayerPolicy.SUB_TYPE_CC)
        assertEquals("com.bapis.bilibili.app.playurl.v1.PlayURLMoss", DmPlayerPolicy.PLAYURL_MOSS)
        assertEquals("playConf", DmPlayerPolicy.PLAY_CONF_METHOD)
        assertEquals("getPlayConf", DmPlayerPolicy.PLAY_CONF_GET)
        assertEquals("getLossLessConf", DmPlayerPolicy.LOSS_LESS_CONF)
        assertEquals("setSwitchVal", DmPlayerPolicy.SET_SWITCH_VAL)
        assertEquals("com.bapis.bilibili.app.view.v1.ViewMoss", DmPlayerPolicy.VIEW_MOSS)
        assertEquals("clearRelates", DmPlayerPolicy.CLEAR_RELATES)
        assertEquals("setPointPermanent", DmPlayerPolicy.SET_POINT_PERMANENT)
        // 旧版面板走的是「清 playerConfig 上的面板配置」，不是上游的 kv 实验位
        assertEquals("clearDanmukuPlayerConfigPanel", DmPlayerPolicy.DM_CLEAR_PANEL)
    }

    @Test
    fun `the six sites are distinct and continue batch14`() {
        val sites = listOf(
            DmPlayerPolicy.SITE_TIME_AIRBORNE,
            DmPlayerPolicy.SITE_AI_SUBTITLE,
            DmPlayerPolicy.SITE_LOSSLESS,
            DmPlayerPolicy.SITE_AUTO_NEXT,
            DmPlayerPolicy.SITE_SEGMENTED,
            DmPlayerPolicy.SITE_OLD_PANEL,
        )
        assertEquals("六个站点号必须互不相同", sites.size, sites.toSet().size)
        // 批次13 占 59..63、批次14 占 64..66，本批取 67..72
        assertEquals(listOf(67, 68, 69, 70, 71, 72), sites.sorted())
        assertEquals("本站有两项共用 dmView，sig 必须不同", 6, setOf(
            DmPlayerPolicy.SIG_TIME_AIRBORNE,
            DmPlayerPolicy.SIG_AI_SUBTITLE,
            DmPlayerPolicy.SIG_OLD_PANEL,
            DmPlayerPolicy.SIG_LOSSLESS,
            DmPlayerPolicy.SIG_AUTO_NEXT,
            DmPlayerPolicy.SIG_SEGMENTED,
        ).size)
    }

    @Test
    fun `version note records the 7_4_0 deviations`() {
        val note = DmPlayerPolicy.versionNote()
        // 上游 kv 方案在 7.4.0 不成立（DmViewReply 无 kv），必须留在代码里防复读
        assertTrue(note, note.contains("danmukuPlayerConfigPanel"))
        // 上游写 reply.playConf.lossLessConf，7.4.0 的类型是 PlayAbilityConf
        assertTrue(note, note.contains("PlayAbilityConf"))
        assertTrue(note, note.contains("CC"))
    }

    // ---------------- 时间点空降 ----------------

    @Test
    fun `airborne converts upstream regex hits to milliseconds`() {
        // 上游：totalSeconds = 秒 + 分*60 + 时*3600，再 *1000
        assertEquals("airborne:83000", DmPlayerPolicy.airborneAction("前面有人提到 1:23 的地方", "0"))
        assertEquals("airborne:3723000", DmPlayerPolicy.airborneAction("1:02:03 名场面", ""))
        // 全角冒号也要认（上游正则是 [:：]）：12*3600 + 34*60 + 56 = 45296 秒
        assertEquals("airborne:45296000", DmPlayerPolicy.airborneAction("12：34：56 之后", "0"))
    }

    @Test
    fun `airborne skips already-marked or timeless danmaku`() {
        // 已有 airborne: 前缀 → 不覆盖（上游第一个判断）
        assertNull(DmPlayerPolicy.airborneAction("1:23", "airborne:9000"))
        // 没有时间点 → 不写
        assertNull(DmPlayerPolicy.airborneAction("哈哈哈哈哈", "0"))
        assertNull(DmPlayerPolicy.airborneAction(null, "0"))
        assertNull(DmPlayerPolicy.airborneAction("", ""))
    }

    // ---------------- AI 中文字幕 ----------------

    @Test
    fun `ai subtitle is promoted only without any simplified chinese`() {
        assertTrue(DmPlayerPolicy.shouldPromoteAiSubtitle(listOf("ai-zh")))
        assertTrue(DmPlayerPolicy.shouldPromoteAiSubtitle(listOf("en-US", "ai-zh")))
        // 已有简中 → 不动
        assertFalse(DmPlayerPolicy.shouldPromoteAiSubtitle(listOf("zh-CN", "ai-zh")))
        assertFalse(DmPlayerPolicy.shouldPromoteAiSubtitle(listOf("zh-Hans", "ai-zh")))
        // 没有 ai-zh → 没得升
        assertFalse(DmPlayerPolicy.shouldPromoteAiSubtitle(listOf("en-US", "ja")))
        assertFalse(DmPlayerPolicy.shouldPromoteAiSubtitle(emptyList()))
    }

    // ---------------- 无损 / 连播 / 章节 ----------------

    @Test
    fun `lossless and segmented and permanent values follow upstream writes`() {
        // 上游 reply.playConf.lossLessConf.confValue.switchVal = 记忆值（本模块钉为 true）
        assertEquals(true, DmPlayerPolicy.losslessSwitchValue(true))
        assertNull(DmPlayerPolicy.losslessSwitchValue(false))
        // 上游 reply.pointPermanent = false
        assertEquals(false, DmPlayerPolicy.pointPermanentValue(true))
        assertNull(DmPlayerPolicy.pointPermanentValue(false))
    }

    // ---------------- 摘要 ----------------

    @Test
    fun `describe names the enabled subset`() {
        assertEquals(
            "off",
            DmPlayerPolicy.describe(false, false, false, false, false, false),
        )
        assertEquals("airborne", DmPlayerPolicy.describe(true, false, false, false, false, false))
        assertEquals(
            "airborne+old_panel+ai_subtitle+lossless+no_auto_next+no_segmented",
            DmPlayerPolicy.describe(true, true, true, true, true, true),
        )
    }

    // ---------------- 配置面：白名单 + 默认关 ----------------

    @Test
    fun `all six keys are whitelisted and namespaced`() {
        for (key in DmPlayerPolicy.KEYS) {
            assertTrue("$key 必须在 Prefs.KEY_WHITELIST 里", Prefs.KEY_WHITELIST.contains(key))
        }
        assertEquals("六项全清单不能有重复", 6, DmPlayerPolicy.KEYS.toSet().size)
        assertTrue(DmPlayerPolicy.KEYS.all { it.startsWith("roam.dm.") })
        // 上游 key 逐字对照（old_dm_panel / auto_select_ai_subtitle / time_airborne /
        // remember_lossless_setting / disable_auto_next_play / disable_segmented_section）
        assertTrue(
            DmPlayerPolicy.KEYS.containsAll(
                listOf(
                    "roam.dm.old_panel",
                    "roam.dm.auto_select_ai_subtitle",
                    "roam.dm.time_airborne",
                    "roam.dm.remember_lossless",
                    "roam.dm.disable_auto_next_play",
                    "roam.dm.disable_segmented_section",
                ),
            ),
        )
    }

    @Test
    fun `all six keys default to false`() {
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>

        for (key in DmPlayerPolicy.KEYS) {
            assertTrue("DEFAULTS 缺少 $key", defaults.containsKey(key))
            assertEquals("$key 的默认值必须是 false（装上即无行为变化）", false, defaults[key])
        }
    }
}
