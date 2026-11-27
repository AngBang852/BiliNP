package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.compat.DecodeModeFeature
import com.bilipnp.app.feature.compat.DecodeModePolicy
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.quality.DefaultQnPolicy
import com.bilipnp.app.feature.roam.LongPressSpeedPolicy
import com.bilipnp.app.feature.roam.PlaybackSpeedFeature
import com.bilipnp.app.feature.roam.PlaybackSpeedPolicy
import com.bilipnp.app.feature.roam.MemberAudioPolicy
import com.bilipnp.app.feature.roam.SubtitleTranslatePolicy
import com.bilipnp.app.feature.roam.TrialVipFeature
import com.bilipnp.app.feature.roam.TrialVipPolicy

/**
 * 「播放器」页 —— 对应 BiliRoamingX `biliroaming_setting_customize_player.xml`。
 *
 * 行序 = 上游 XML 的**分组顺序 + 组内声明顺序**（用户 m00068 要求「其他菜单项也一样排序」）：
 * ```
 * [category_quality]   half_screen_quality → full_screen_quality → full_screen_quality_mobile
 * [category_subtitle]  auto_generate_subtitle → subtitle_translate_server → customize_subtitle_style
 *                      → subtitle_import_save → auto_select_ai_subtitle
 * [category_speed]     default_speed → long_press_speed → override_speed
 *                      → disable_player_long_press → remember_playback_speed
 * [category_other]     player_version → remember_lossless_setting → disable_segmented_section
 *                      → disable_auto_next_play → scale_to_switch_ratio → disable_p2p_upload
 *                      → prefer_stable_cdn → custom_access_key
 * [category_unstable]  trial_vip_quality → force_hw_codec
 * ```
 * 上游没有、本模块自带的行一律挂在**同类项正下方**（标题带「本模块额外项」）：
 * - 「画质增强」→ 清晰度组末尾（同组即同类）。
 * - 「扫描字幕目录」「保存当前字幕」→ 紧接「导入及保存字幕」。
 * - 「字幕样式」= 上游 `customize_subtitle_style` 那一行，做成 [MenuKit.nav] **子页入口**
 *   （2026-10-30 用户 m00001 纠正：字幕样式是一项，八项细节在子页里，不能平铺成本页的一张卡片）。
 *   ⚠ 别再把它做成 `MenuKit.section`：用户明确否决过「单独一张卡片」。
 * - 「应用 UPOS 到所有视频」→ 紧接「优选稳定CDN」；「弹幕屏蔽等级」「播放升级错误兜底」→ 本组末尾。
 *
 * 位置调整（相对上一版）：`默认播放速度` 从组尾挪到速度组**首位**（上游 `default_speed` 就是第一条），
 * 并去掉它标题上的「本模块额外项」——它是上游项；`播放器版本` 从组尾挪到其它组**首位**（上游该组第一条）；
 * `禁用免费试看大会员清晰度` 从「解锁番剧限制」页搬回本页「实验性」组首位（上游 `trial_vip_quality` 的位置）。
 *
 * 7.4.0 没有实现点的项一律写成只读说明行（不写成可点开关），小字直接给出实测证据
 * （见 `MenuKit.todo` 里对「僵尸开关」的说明）。
 */
internal object PlayerMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        // —— 清晰度（上游 category_quality）——
        MenuKit.section(screen, ctx, cl, "清晰度") {
            // 批次18：三项默认清晰度。上游按半屏/全屏分别在宿主起播路径取值；7.4.0 的 PlayViewReq
            // 没有屏幕状态字段，故本模块按「全屏档按网络生效 + 半屏档只作全屏关闭时的默认」
            // 实现（只提升不降低），详见 DefaultQnPolicy 的 KDoc 与 docs/阶段记录-2026-10-17.md。
            // ★ 2026-10-30 用户：「几个清晰度选项里的选项数量不全」——
            //   档位列表已按上游 arrays.xml 逐项补齐（半屏 14 项 / 全屏 13 项，含 8K/杜比/HDR/240P）。
            // ★ 2026-10-31 用户两轮：
            //   ① 「清晰度选择……都要为圆点选择和我的页页面样式要统一」→ 用圆点单选；
            //   ② 「清晰度选项怎么都铺开了？？放子页啊」→ 14 档不能平铺在播放器页。
            //   ⇒ 每项只留**一行入口**（摘要显示当前档位），点进去是圆点子页。
            it(
                MenuKit.radioSubRow(
                    ctx, cl, Prefs.K_ROAM_QN_HALF, "半屏清晰度",
                    DefaultQnPolicy.HALF_LABELS, DefaultQnPolicy.HALF_VALUES,
                    read = { Prefs.string(Prefs.K_ROAM_QN_HALF, DefaultQnPolicy.OFF) },
                ) { Prefs.putLocal(Prefs.K_ROAM_QN_HALF, it) },
            )
            it(
                MenuKit.radioSubRow(
                    ctx, cl, Prefs.K_ROAM_QN_FULL_WIFI, "Wi-Fi网络视频全屏清晰度",
                    DefaultQnPolicy.FULL_LABELS, DefaultQnPolicy.FULL_VALUES,
                    read = { Prefs.string(Prefs.K_ROAM_QN_FULL_WIFI, DefaultQnPolicy.OFF) },
                ) { Prefs.putLocal(Prefs.K_ROAM_QN_FULL_WIFI, it) },
            )
            it(
                MenuKit.radioSubRow(
                    ctx, cl, Prefs.K_ROAM_QN_FULL_MOBILE, "移动网络视频全屏清晰度",
                    DefaultQnPolicy.FULL_LABELS, DefaultQnPolicy.FULL_VALUES,
                    read = { Prefs.string(Prefs.K_ROAM_QN_FULL_MOBILE, DefaultQnPolicy.OFF) },
                ) { Prefs.putLocal(Prefs.K_ROAM_QN_FULL_MOBILE, it) },
            )
            // ★ 2026-10-30 用户：「下面再加一个小窗清晰度跟跟随全屏清晰度」。
            it(
                MenuKit.radioSubRow(
                    ctx, cl, Prefs.K_ROAM_QN_MINI, "小窗清晰度",
                    DefaultQnPolicy.MINI_LABELS, DefaultQnPolicy.MINI_VALUES,
                    read = { Prefs.string(Prefs.K_ROAM_QN_MINI, DefaultQnPolicy.OFF) },
                ) { Prefs.putLocal(Prefs.K_ROAM_QN_MINI, it) },
            )
            // ★ 2026-10-30 用户：「无限试用会员画质改名为开启会员画质，和去除免费试看会员画质提示
            //   的小字说明去除」。⇒ 两行都改成**无摘要**（第二参数传空串）。
            //   语义：这一行 = 伪装 VIP + 请求提档（**不是**改试看次数，见 TrialVipPolicy 文件头）。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_TRIAL_VIP_QUALITY, TrialVipPolicy.TITLE, ""))
            // ★ 2026-10-31 用户：「开启会员音频去除小字和（杜比 / Hi-Res）移到会员画质下面」。
            //   ⇒ 标题去掉括号后缀、摘要传空串、并**紧跟「开启会员画质」**（原来在「去除免费试看」之后）。
            //   语义：
            //   - Hi-Res（`LossLessItem.needVip`）**真的能放开**（和视频流一样直接置 false）；
            //   - 杜比（`DolbyItem`）没有 needVip 字段 ⇒ 只能放开 `ArcConf`/`CloudConf` 能力位，
            //     且只有在服务端确实下发了杜比音轨（`dash.audio` 里有 id=30250）时才有意义。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_MEMBER_AUDIO, MemberAudioPolicy.TITLE, ""))
            // 这一行 = 只关「可试看 / 试看中」倒计时与提示（trialAble 读成 false）。
            // dex 实证：`resolver/j` 只被 `widget/quality/*` 这些 UI 组件消费，播放链路不读它
            // ⇒ 只影响提示，不影响能不能播，也不改次数（remainingTimes 服务端下发、UI 只读）。
            it(
                MenuKit.switchRow(
                    ctx, cl, Prefs.K_ROAM_DISABLE_TRY_WATCH_VIP, "去除免费试看会员画质提示", "",
                ),
            )

        }

        // —— 字幕（上游 category_subtitle）——
        MenuKit.section(screen, ctx, cl, "字幕") {
            // ★ 2026-10-30 用户 m00001：「生成字幕加开关」（原先是 MenuKit.todo 灰字占位，无键）。
            //   上游 auto_generate_subtitle 是一个开关控两条管线，两条都已落地：
            //   ① 繁中 → 生成简中轨 = SubtitleInjectFeature（site49，本键与「强制简中」取 OR）；
            //   ② 英文 → 三方翻译 = SubtitleTranslateFeature（site116，走下面那行的服务商配置）。
            // ★ 2026-10-31 用户：「生成字幕的说明去掉」「小字说明都去掉」⇒ 本组摘要一律空串。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SUBTITLE_GENERATE, "生成字幕", ""))
            // 上游第 2 条 subtitle_translate_server：**单选项**（上游就是 BLRadioGroupEntrancePreference
            // 子页单选）。原生侧 UiNode.Cycle 已下发 options/values ⇒ WebUI 点行即进子页选档
            // （不是「点 9 次轮换」，也不是弹窗）。
            it(
                MenuKit.radioSubRow(
                    ctx, cl, Prefs.K_ROAM_SUBTITLE_TRANSLATE, "翻译服务提供商",
                    SubtitleTranslatePolicy.CHOICE_LABELS, SubtitleTranslatePolicy.CHOICES,
                    read = {
                        Prefs.string(Prefs.K_ROAM_SUBTITLE_TRANSLATE, SubtitleTranslatePolicy.OFF)
                    },
                ) { Prefs.putLocal(Prefs.K_ROAM_SUBTITLE_TRANSLATE, it) },
            )
            // 上游第 3 条 customize_subtitle_style：**一行入口**，点进去才是样式细节
            // （见 [SubtitleStyleMenu]）。2026-10-30 用户 m00001 纠正过：字幕样式是一项，
            // 不能把细节平铺在本页、更不能单独做成一张分组卡片。
            it(
                MenuKit.nav(
                    ctx, cl, "bilipnp_nav_subtitle_style", "字幕样式",
                    "", MenuKit.PAGE_SUBTITLE_STYLE,
                ),
            )
            // ★ 2026-10-31 用户：「导入及保存字幕、保存当前字幕、字幕语言控制、生成简中字幕这几项删了」。
            //   连同依赖「导入及保存字幕」开关的「扫描字幕目录」一并移除 —— 开关没了它只会
            //   导入一堆永远不会出现在字幕列表里的轨（空钩）。键与逻辑全部保留在
            //   SubtitleImportFeature / SubtitleConfigFeature / SubtitleInjectFeature 里，
            //   想恢复只需把这几行加回来。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_DM_AI_SUBTITLE, "自动选择AI中文字幕", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SUBTITLE_FORCE_HANS, "强制简中字幕", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SUBTITLE_INJECT_T2CN, "生成轨带简繁转换参数（需先开强制简中字幕）", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SUBTITLE_FORCE_MULTI, "强制双语字幕", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SUBTITLE_LOCK_POSITION, "锁定字幕位置", ""))
        }

        // —— 速度（上游 category_speed）——
        MenuKit.section(screen, ctx, cl, "速度") {
            // ★ 2026-10-31 用户：「播放速度都要为圆点选择」「视频默认播放速度项目删掉」
            //   ⇒ 「默认播放速度」整行删除（键与 PlaybackSpeedFeature 的应用逻辑保留），
            //     剩下的「长按播放速度」改成圆点单选。
            it(
                MenuKit.radioSubRow(
                    ctx, cl, Prefs.K_ROAM_LONG_PRESS_SPEED, "长按播放速度",
                    LongPressSpeedPolicy.CHOICE_LABELS, LongPressSpeedPolicy.CHOICES,
                    read = {
                        Prefs.string(Prefs.K_ROAM_LONG_PRESS_SPEED, LongPressSpeedPolicy.OFF)
                    },
                ) { Prefs.putLocal(Prefs.K_ROAM_LONG_PRESS_SPEED, it) },
            )
            // ★ 2026-10-31 用户：「自定义播放速度列表……删掉」（7.4.0 无实现点的只读说明行）。
            // ★ 2026-10-31 用户：「禁止长按倍速播放、记住播放速度变化说明小字删掉」⇒ 摘要空串。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_PLAYER_NO_LONGPRESS, "禁止长按倍速播放", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_PLAYBACK_SPEED, "记住播放速度变化", ""))
            // ★ 2026-10-31 用户：「视频默认播放速度点不了没有子选项，小字删掉」
            //   ⇒ 那条 `PlaybackSpeedPolicy.TITLE` 只读信息行整行删除
            //   （它是「应用半边」的状态展示，既点不动也没有子项）。
            //   键 `roam.playback_speed_default` 与 PlaybackSpeedFeature 的应用逻辑全部保留。
        }

        // —— 其它（上游 category_other）——
        MenuKit.section(screen, ctx, cl, "其它") {
            // ★ 2026-10-31 用户：「其他里播放器版本、记住无损设置开关状态、应用 UPOS 到所有视频、
            //   自定义访问密钥、线路改写说明、弹幕屏蔽等级、播放升级错误兜底、UPOS/CDN 选项删掉。」
            //   ⇒ 本组只留下这些「删不掉也不该删」的：
            //   键与逻辑全部保留在各自 Feature/Policy 里，想恢复把对应行加回来即可。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_DM_NO_SEGMENTED, "全局关闭章节进度条", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_DM_NO_AUTO_NEXT, "小窗播放时禁止自动连播相关视频", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_PINCH_RATIO, "重定义双指缩放手势", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_DISABLE_P2P_UPLOAD, "禁止直播及视频P2P上传", ""))
            // ★ 2026-10-31 用户：「强制硬解改名为解码方式改到其他卡片里，smartauto 改为自动，
            //   解码模式状态删掉」。
            //   ⇒ 从「实验性」组搬到本组、改名「解码方式」、档位文案「Smart Auto」→「自动」，
            //     并删掉原来那条 `DecodeModeFeature.TITLE_HINT` 状态说明行。
            it(
                MenuKit.cycleRow(
                    ctx, cl, Prefs.K_DECODER_MODE, "解码方式",
                    MenuKit.DECODER_LABELS, MenuKit.DECODER_VALUES,
                    Prefs.string(Prefs.K_DECODER_MODE, DecodeModePolicy.DEFAULT_MODE),
                ) { Prefs.putLocal(Prefs.K_DECODER_MODE, it) },
            )
            // 「伪装未处于多窗口模式」按上游位置归到「视频详情页 → 其它」组，本页不重复列。
            // ★ 2026-11-08 用户：「播放器设置我是说的在播放器界面改，不是还跑到模块菜单里去改」
            //   ⇒ 双击快退/快进秒数改到播放器顶栏「设置」里，菜单不再重复一行。
        }
    }
}
