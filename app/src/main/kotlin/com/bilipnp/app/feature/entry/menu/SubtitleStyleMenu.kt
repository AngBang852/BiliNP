package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.roam.SubtitleStyleAction
import com.bilipnp.app.feature.roam.SubtitleStyleFeature
import com.bilipnp.app.feature.roam.SubtitleStylePolicy

/**
 * 子页「字幕样式」—— 对应上游 `customize_subtitle_style`
 * （`CustomizeSubtitleStyleFragment`，见 `_upstream/settings-xml/biliroaming_setting_customize_player.xml:54-57`）。
 *
 * ## 形态（2026-10-30 用户 m00001 纠正过一次，2026-10-31 又改一轮）
 *
 * 用户 m00001：「加一个字幕样式，字幕字号（竖屏）、字幕字号（横屏）、字幕描边宽度、字幕填充色、
 * 字幕描边色、字幕加粗、去掉字幕背景、字幕位置偏移这些放进字幕样式里」。
 * 第一版做成了播放器页里的独立卡片，被否掉 ⇒ 现在是播放器页一行入口 + 本页承载全部细节。
 *
 * 2026-10-31 用户第二轮原话：
 * 「字幕样式里自定义字幕样式改成总开关，字幕字号竖屏和横屏修改改成拖动条选择吧、然后里面加个
 *   开关不要那个不覆盖选项，描边宽度也是一样，字幕描边和填充颜色里面改成预制几种颜色和色盘选择，
 *   字幕偏移也是拖动条，字体文件要是系统文件选择器，字幕样式说明删了，加一个阴影效果选项」
 *
 * ⇒ 本页这一轮的形态：
 * - 第一行「自定义字幕样式」= **总开关**（关着时本页所有项都不生效），不再挂长摘要；
 * - 字号（竖 + 横）/ 描边宽度 / 位置偏移 / 阴影半径 = **开关 + 拖动条**，拖动条里没有「不覆盖」档
 *   （「不覆盖」改由各自的开关键表达，关掉即不覆盖宿主原值）；
 * - 填充色 / 描边色 = **开关 + 预置色块 + 色盘**；
 * - 字体文件 = **系统文件选择器**（SAF，`ACTION_OPEN_DOCUMENT`），不再让用户手打路径；
 * - 新增「字幕阴影效果」；
 * - 删掉页尾的「字幕样式说明」。
 *
 * 全部只作用于模块侧 libbili 字幕画布（`com.bilibili.cron.Canvas`，site48），不写宿主设置。
 */
internal object SubtitleStyleMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "字幕样式") {
            // 总开关（2026-10-31 用户：「自定义字幕样式改成总开关」）——
            // 它关着时下面所有项都不生效（见 SubtitleStyleFeature.install 的门控）。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SUBTITLE_STYLE_ENABLED, "自定义字幕样式", ""))

            // ---- 字幕预览（2026-10-31 用户：「字幕样式里加上字幕预览」） ----
            // 放最前面：改任何一项都能立刻在预览里看到，不必退出去进视频验证。
            it(
                MenuKit.subtitlePreviewRow(
                    ctx, cl, "字幕预览", "",
                    "字幕预览效果 Subtitle Preview",
                ) { SubtitleStyleFeature.previewSpec() },
            )

            // ---- 字号（竖屏 / 横屏）：开关 + 拖动条 ----
            it(
                MenuKit.sliderRow(
                    ctx, cl,
                    Prefs.K_ROAM_SUBTITLE_STYLE_FONT_ON, Prefs.K_ROAM_SUBTITLE_STYLE_FONT_SIZE,
                    "字幕字号（竖屏）", "", "sp",
                    SubtitleStylePolicy.FONT_SIZE_MIN, SubtitleStylePolicy.FONT_SIZE_MAX,
                    readValue = {
                        Prefs.int(Prefs.K_ROAM_SUBTITLE_STYLE_FONT_SIZE, SubtitleStylePolicy.FONT_SIZE_DEFAULT)
                    },
                    writeValue = { Prefs.putLocal(Prefs.K_ROAM_SUBTITLE_STYLE_FONT_SIZE, it) },
                    fallbackLabels = SubtitleStylePolicy.fontLabels(),
                    fallbackValues = SubtitleStylePolicy.fontValues(),
                ),
            )
            it(
                MenuKit.sliderRow(
                    ctx, cl,
                    Prefs.K_ROAM_SUBTITLE_STYLE_FONT_LAND_ON, Prefs.K_ROAM_SUBTITLE_STYLE_FONT_SIZE_LAND,
                    "字幕字号（横屏）", "", "sp",
                    SubtitleStylePolicy.FONT_SIZE_MIN, SubtitleStylePolicy.FONT_SIZE_MAX,
                    readValue = {
                        Prefs.int(Prefs.K_ROAM_SUBTITLE_STYLE_FONT_SIZE_LAND, SubtitleStylePolicy.FONT_SIZE_DEFAULT)
                    },
                    writeValue = { Prefs.putLocal(Prefs.K_ROAM_SUBTITLE_STYLE_FONT_SIZE_LAND, it) },
                    fallbackLabels = SubtitleStylePolicy.fontLabels(),
                    fallbackValues = SubtitleStylePolicy.fontValues(),
                ),
            )

            // ---- 描边宽度：开关 + 拖动条（0.1 步，用十分位整数表达） ----
            it(
                MenuKit.sliderRow(
                    ctx, cl,
                    Prefs.K_ROAM_SUBTITLE_STYLE_STROKE_ON, Prefs.K_ROAM_SUBTITLE_STYLE_STROKE_WIDTH,
                    "字幕描边宽度", "", "",
                    SubtitleStylePolicy.STROKE_TENTHS_MIN, SubtitleStylePolicy.STROKE_TENTHS_MAX,
                    decimals = 1,
                    readValue = {
                        SubtitleStylePolicy.widthToTenths(Prefs.string(Prefs.K_ROAM_SUBTITLE_STYLE_STROKE_WIDTH))
                    },
                    writeValue = {
                        Prefs.putLocal(Prefs.K_ROAM_SUBTITLE_STYLE_STROKE_WIDTH,
                            SubtitleStylePolicy.tenthsToWidth(it))
                    },
                    fallbackLabels = SubtitleStylePolicy.strokeLabels(),
                    fallbackValues = SubtitleStylePolicy.strokeValues(),
                ),
            )

            // ---- 填充色 / 描边色：开关 + 预置色块 + 色盘 ----
            it(
                MenuKit.colorRow(
                    ctx, cl,
                    Prefs.K_ROAM_SUBTITLE_STYLE_FILL_ON, Prefs.K_ROAM_SUBTITLE_STYLE_FILL_COLOR,
                    "字幕填充色", "",
                    SubtitleStylePolicy.PALETTE,
                    fallbackLabels = arrayOf<CharSequence>("跟随宿主"),
                    fallbackValues = arrayOf<CharSequence>(""),
                    onHostPick = {
                        SubtitleStyleAction.promptColor(
                            ctx, Prefs.K_ROAM_SUBTITLE_STYLE_FILL_COLOR, SubtitleStyleAction.TITLE_FILL,
                        ) { msg -> MenuKit.toast(ctx, msg) }
                    },
                ),
            )
            it(
                MenuKit.colorRow(
                    ctx, cl,
                    Prefs.K_ROAM_SUBTITLE_STYLE_STROKE_COLOR_ON, Prefs.K_ROAM_SUBTITLE_STYLE_STROKE_COLOR,
                    "字幕描边色", "",
                    SubtitleStylePolicy.PALETTE,
                    fallbackLabels = arrayOf<CharSequence>("跟随宿主"),
                    fallbackValues = arrayOf<CharSequence>(""),
                    onHostPick = {
                        SubtitleStyleAction.promptColor(
                            ctx, Prefs.K_ROAM_SUBTITLE_STYLE_STROKE_COLOR, SubtitleStyleAction.TITLE_STROKE,
                        ) { msg -> MenuKit.toast(ctx, msg) }
                    },
                ),
            )

            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SUBTITLE_STYLE_BOLD, "字幕加粗", "字幕文本加粗（走画笔 setFakeBoldText）"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SUBTITLE_STYLE_REMOVE_BG, "去掉字幕背景", "不再绘制字幕底框（短路画布的 drawPath）"))

            // ---- 位置偏移：开关 + 拖动条 ----
            it(
                MenuKit.sliderRow(
                    ctx, cl,
                    Prefs.K_ROAM_SUBTITLE_STYLE_OFFSET_ON, Prefs.K_ROAM_SUBTITLE_STYLE_OFFSET_DP,
                    "字幕位置偏移", "", "dp",
                    SubtitleStylePolicy.OFFSET_MIN, SubtitleStylePolicy.OFFSET_MAX,
                    readValue = {
                        Prefs.int(Prefs.K_ROAM_SUBTITLE_STYLE_OFFSET_DP, 0)
                    },
                    writeValue = { Prefs.putLocal(Prefs.K_ROAM_SUBTITLE_STYLE_OFFSET_DP, it) },
                    fallbackLabels = SubtitleStylePolicy.offsetLabels(),
                    fallbackValues = SubtitleStylePolicy.offsetValues(),
                ),
            )

            // ---- 字体文件：系统文件选择器（SAF） ----
            // ★ 2026-10-31 用户：「小字说明都去掉」⇒ 摘要只显示**当前值**（文件名），
            //   没有设置时显示「跟随宿主」这四个字，不再写「点击从系统文件里选…」那种说明。
            it(
                MenuKit.actionRow(
                    ctx, cl, Prefs.K_ROAM_SUBTITLE_STYLE_TYPEFACE, SubtitleStyleAction.TITLE_FONT,
                    SubtitleStyleAction.fontDisplayName(),
                ) { SubtitleStyleAction.pickFontFile(ctx) { msg -> MenuKit.toast(ctx, msg) } },
            )

            // ---- 阴影效果（2026-10-31 新增） ----
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SUBTITLE_STYLE_SHADOW, "字幕阴影效果", "给字幕加一层投影（画笔 setShadowLayer），浅色画面上更清楚"))
            it(
                MenuKit.sliderRow(
                    ctx, cl,
                    Prefs.K_ROAM_SUBTITLE_STYLE_SHADOW, Prefs.K_ROAM_SUBTITLE_STYLE_SHADOW_RADIUS,
                    "阴影半径", "", "",
                    SubtitleStylePolicy.SHADOW_TENTHS_MIN, SubtitleStylePolicy.SHADOW_TENTHS_MAX,
                    decimals = 1,
                    readValue = {
                        SubtitleStylePolicy.radiusToTenths(Prefs.string(Prefs.K_ROAM_SUBTITLE_STYLE_SHADOW_RADIUS))
                    },
                    writeValue = {
                        Prefs.putLocal(Prefs.K_ROAM_SUBTITLE_STYLE_SHADOW_RADIUS,
                            SubtitleStylePolicy.tenthsToRadius(it))
                    },
                    fallbackLabels = arrayOf<CharSequence>("关", "开"),
                    fallbackValues = arrayOf<CharSequence>("0", "1"),
                ),
            )
        }
    }
}
