package com.bilipnp.app.feature.roam

/**
 * 字幕配置级控制（site46）—— 上游 `auto_generate_subtitle` 的**键值半边**。
 *
 * ## 这一项现在是怎么落地的（批次8 第六段收口）
 *
 * 「生成简中字幕」拆成两个半边，缺一不可：
 * 1. **本文件（site46）**：把播放器设置里主字幕语言键的读取值强制成 `zh-CN`，
 *    让宿主自己去选/显示简中轨道；
 * 2. **`SubtitleInjectFeature`（site49）**：钩 `DMMoss.dmView`，在回包里追加一条合成的
 *    `zh-CN` 轨道（URL 带 `zh_converter=t2cn`，转换在服务端做）—— 这才是「生成」。
 *
 * 「自定义字幕样式」是清单里另一行，落在 `SubtitleStyleFeature`（site48）。
 *
 * ## 曾经的两处误判（留档，避免再犯）
 *
 * - 「简中字幕在 7.4.0 无锚、只能做配置级」：**错**。真正的锚点是轨道注入点
 *   `DMMoss.dmView`，上游 `SubtitleHook.kt:350-363` 干的就是伪造一条 `zh-CN` 项。
 *   只盯设置面就会漏掉它 —— 与「上游键名不等于上游干了什么」是同一条教训的另一面：
 *   **清单里的功能名也不等于功能只能从设置面实现**。
 * - 「字幕样式绘制在 native、Java 侧改不了」：**错**。画布是 Java 类
 *   `com.bilibili.cron.Canvas`（dexsql file_id=1，即 classes.dex；32 个方法，字段
 *   `paint` / `fillColor` / `strokeColor` / `maxWidth` / `staticLayout` / `alignment` 已 smali 实证），
 *   上游 BiliRoamingX `SubtitlePatch.kt:26-94` 正是**静态改这个类**（`setPaint` 插尾、
 *   `drawPath` 头短路去背景、`measureTextImpl` 整体替换、`drawText` 改名 `drawTextReal`
 *   后新建转调），本模块改成运行期钩子。注意这些方法在 dex 里**没有任何 Java 调用者**，
 *   即只从 JNI 进入 —— 运行期钩子照样成立。
 *   7.4.0 宿主设置面确实没有样式键（`subtitle_stroke_color` / `subtitle_stroke_width` /
 *   `subtitle_offset` / `subtitle_font` / `subtitle_remove_bg` 在 18 dex 全 0 命中），
 *   所以样式配置存在模块侧 SP（`roam.subtitle_style_*`）。
 *
 * ## 播放器设置模型（site46 的依据）
 *
 * 接口 `tv.danmaku.biliplayerv2.service.setting.c`（`getBoolean(String,Z)` / `getString(String,String)`），
 * 读点在 `tv.danmaku.biliplayerimpl.setting.b`；字幕相关键只有四个
 * （`danmaku_subtitle_lan_main` / `danmaku_subtitle_lan_vice` / `danmaku_subtitle_multi` / `danmaku_subtitle_drag`）。
 *
 * ## 刻意偏离
 *
 * 1. **只改读取、不写回**：仅在 `getString` / `getBoolean` 上替换返回值，不动宿主的落盘（`putXxx`），
 *    用户关掉开关后宿主原值仍在。
 * 2. 强制简中写死 `zh-CN`（宿主真实语言代码；写 `zh-Hans` 会匹配不到任何轨道，见 [ZH_CN]）。
 */
internal object SubtitleConfigPolicy {
    internal const val HOST_IMPL_CLASS = "tv.danmaku.biliplayerimpl.setting.b"
    internal const val HOST_INTERFACE = "tv.danmaku.biliplayerv2.service.setting.c"

    internal const val METHOD_GET_STRING = "getString"
    internal const val METHOD_GET_BOOLEAN = "getBoolean"

    internal const val KEY_LAN_MAIN = "danmaku_subtitle_lan_main"
    internal const val KEY_LAN_VICE = "danmaku_subtitle_lan_vice"
    internal const val KEY_MULTI = "danmaku_subtitle_multi"
    internal const val KEY_DRAG = "danmaku_subtitle_drag"

    /**
     * 宿主语言代码（简中）。
     *
     * ★ 必须是 `zh-CN`，**不是** `zh-Hans`（批次8 第五段字幕复评更正）：
     * 7.4.0 全 18 dex 的字符串池里根本没有 `zh-Hans`（只有 `zh-CN` / `zh-Hant` / `zh_CN` /
     * `zh_HK` / `zh_TW` / `cn` / `zh`），而字幕轨道的匹配点 `tv.danmaku.biliplayerv2.utils.d;->f`
     * 是对 `getLan()` 的**精确匹配** —— 写 `zh-Hans` 等于匹配不到任何轨道（开关形同虚设）。
     * 上游伪造简中项时用的也是 `zh-CN`。
     */
    internal const val ZH_CN = "zh-CN"

    internal const val SIG_STRING = "roam.subtitle_force_hans(setting.b.getString lan_main)"
    internal const val SIG_BOOLEAN = "roam.subtitle_force_multi(setting.b.getBoolean multi/drag)"

    internal const val TITLE = "字幕语言控制"
    internal const val SUMMARY = "强制主字幕简中（与 site49 的合成 zh-CN 轨道配合才完整）、强制双语、锁定字幕位置"

    /**
     * 「强制简中」真正生效的条件：开关打开 **且** 当前视频确实有 zh-CN 轨。
     *
     * 上游只补轨、从不改设置读值，所以那边没有这个坑；本模块为了让「简中」真的被选中
     * 才去改 `danmaku_subtitle_lan_main`。但无条件下发 `zh-CN` 会把「只有英文字幕」
     * 的视频切到一条不存在的轨道上（黑字幕/空字幕），所以这里要求 site49 已经确认过
     * 当前视频有简中轨（宿主的或注入的）。
     */
    internal fun effectiveForceHans(switchOn: Boolean, zhCnSeen: Boolean): Boolean = switchOn && zhCnSeen

    /** 菜单摘要：把三个开关的实际状态写清楚，并说明「强制简中」的额外前提。 */
    internal fun summaryOf(
        forceHans: Boolean,
        observed: Boolean,
        zhCnSeen: Boolean,
        forceMulti: Boolean,
        lockPosition: Boolean,
    ): String {
        val hans = when {
            !forceHans -> "强制简中：关"
            !observed -> "强制简中：开（进入视频后按该视频是否有 zh-CN 轨生效）"
            zhCnSeen -> "强制简中：开（本条视频有 zh-CN 轨）"
            else -> "强制简中：开，但本条视频没有 zh-CN 轨，暂不改语言"
        }
        return "$hans · 强制双语：${if (forceMulti) "开" else "关"} · 锁定字幕位置：${if (lockPosition) "开" else "关"}"
    }

    /** `getString` 的返回值改写：只有强制简中 + 键命中主字幕语言才改。 */
    internal fun overrideString(key: String?, forceHans: Boolean): String? {
        if (!forceHans) return null
        return if (key == KEY_LAN_MAIN) ZH_CN else null
    }

    /** `getBoolean` 的返回值改写：双语开关强制 true；拖拽强制 false（锁位置）。 */
    internal fun overrideBoolean(key: String?, forceMulti: Boolean, lockPosition: Boolean): Boolean? = when {
        key == null -> null
        key == KEY_MULTI && forceMulti -> true
        key == KEY_DRAG && lockPosition -> false
        else -> null
    }

    /** 只记是否生效与键名，不记其它运行数据。 */
    internal fun describe(forceHans: Boolean, forceMulti: Boolean, lockPosition: Boolean, any: Boolean): String =
        "subtitle hans=$forceHans multi=$forceMulti lock=$lockPosition hooks=${if (any) "armed" else "none"}"
}
