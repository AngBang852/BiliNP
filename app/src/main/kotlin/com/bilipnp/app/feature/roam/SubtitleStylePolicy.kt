package com.bilipnp.app.feature.roam

import java.io.File

/**
 * 自定义字幕样式 —— **真移植**（清单 D 区行 198，上游键 `custom_subtitle` 系列）。
 *
 * ## 上游干了什么（逐行取证，不是按键名猜的）
 *
 * - 补丁层 `_scratch\biliNP_rev\repos\BiliRoamingX\patches\src\main\kotlin\app\revanced\patches\bilibili\video\subtitle\patch\SubtitlePatch.kt:26-94`：
 *   `com.bilibili.cron.Canvas` 的 `setPaint` 插尾调 helper、`drawPath` **头短路**（helper 返回 true 就整段跳过 = 去背景）、
 *   `measureTextImpl` 方法体**整体替换**为 helper、`drawText` 改名 `drawTextReal` 后新建一个转调 helper；
 *   另把 `GetDanmakuConfig$SubtitleConfig` 与 `DanmakuConfigChange$SubtitleConfig` 的
 *   `setBottomMargin(Float)` 改指 `offset(Float)`。
 * - 运行时层 `_scratch\biliNP_rev\repos\BiliRoamingX\integrations\app\src\main\java\app\revanced\bilibili\patches\SubtitlePatch.java:21-82`：
 *   `measureTextImpl` 里先按样式改 `paint`（`setStrokeWidth` / `setFakeBoldText` / `setTypeface` /
 *   `setTextSize` 横竖屏两档），再走宿主原本的「量文本 → 建 StaticLayout」逻辑；
 *   `drawText` 里把 `fillColor` / `strokeColor` 两个 int 字段换成用户配色，然后**先画描边再画填充**；
 *   `drawPath` 的 helper 只返回一个布尔（是否去背景）；`offset(Float)` = `Settings.SubtitleOffset + offset`。
 * - 参数快照 `_scratch\biliNP_rev\repos\BiliRoamingX\integrations\app\src\main\java\app\revanced\bilibili\utils\SubtitleParamsCache.java`：
 *   `update()` 读设置；其中 **`canvas.maxWidth != 0.0f` 是「这是字幕、不是弹幕」的区分位**。
 *
 * ## 7.4.0 锚点（dexsql 直读 raw dex 实证，见 `docs\评审-字幕两项-2026-10-15.md`）
 *
 * `Lcom/bilibili/cron/Canvas;` 在 classes.dex（file_id=1，32 个方法），关键成员全在：
 * `measureTextImpl(Ljava/lang/String;)Landroid/graphics/Rect;`、`drawText(Ljava/lang/String;FFZ)V`、
 * `drawPath(Landroid/graphics/Path;Z)V`、`setPaint(ZIIFIIFLandroid/graphics/Typeface;FZFIIZ)V`；
 * 字段 `paint:Landroid/text/TextPaint;`、`fillColor:I`、`strokeColor:I`、`maxWidth:F`、
 * `staticLayout:Landroid/text/StaticLayout;`。**这四个方法与 `create()` 在 Java 侧零调用者**
 * （只有 native/JNI 调用）⇒ 正是 Xposed 该挂的位置。
 * 偏移锚点 `…/receive/GetDanmakuConfig$SubtitleConfig;->setBottomMargin(Ljava/lang/Float;)V` 与
 * `…/send/DanmakuConfigChange$SubtitleConfig;->setBottomMargin(Ljava/lang/Float;)V`（classes10.dex，file_id=9）。
 *
 * ## 与上游的**刻意差异**（写在这里，免得以后当缺陷改）
 *
 * 1. **不改宿主 dex、不做字节码替换**：上游是 ReVanced 静态补丁（把方法体整体换掉），本模块是运行期
 *    Xposed 钩子 —— 只「改 paint / 改颜色字段 / 短路 drawPath / 改 offset 实参」，宿主原本的
 *    量文本与建布局逻辑照旧跑（它本来就会用我们改过的 paint）。
 * 2. **样式不落宿主 SP**：`subtitle_stroke_color` / `subtitle_stroke_width` / `subtitle_offset` /
 *    `subtitle_font` / `subtitle_remove_bg` 等 15 个上游键在 7.4.0 全 18 dex **零命中**，
 *    宿主设置面没有样式项 ⇒ 样式存在本模块自己的 SP（[com.bilipnp.app.core.config.Prefs]）。
 * 3. **不做本地繁简转换**：项A 的转换交给服务端（`zh_converter=t2cn`），本模块不内置字典、不下载、不代理。
 * 4. **`0` 一律表示「不覆盖」**：上游的键有各自的默认值（例如默认描边宽度非零），本模块全默认关/零，
 *    避免「装上就被改样式」。
 */
internal object SubtitleStylePolicy {


    /** 取值上限（防止用户输入把画布撑爆；超限一律夹紧而不是拒绝）。 */
    internal const val MAX_FONT_SIZE_SP = 96
    internal const val MAX_STROKE_WIDTH = 8.0f
    internal const val MAX_OFFSET_DP = 200
    internal const val MAX_FONT_PATH_LEN = 200

    /** 字体路径解析缓存上限（见 [normalizeFontPathCached]）。 */
    internal const val FONT_PATH_CACHE_MAX = 8

    /**
     * 字体文件的**值域收敛**：只认用户空间（`/sdcard`、`/storage/emulated/0`、
     * `/storage/self/primary`）下的 `.ttf` / `.otf` / `.ttc` / `.otc`。
     *
     * 注意 KDoc 里不能写「`/storage/emulated/` 加星号」那种简写：Kotlin 的块注释是**可嵌套**的，
     * 那个写法里的斜杠加星号会被当成嵌套注释的开始，整个文件后半段会被注释掉
     * （编译报 `Missing '}'` + `Unclosed comment`，与真实语法错误位置完全不相干）。
     *
     * 为什么必须收敛：`Prefs` 的键白名单只挡**键名**（禁 `path`/`dir` 字样），挡不住
     * 值里塞 `/data/data/tv.danmaku.bili/...`。而本项会把值喂给
     * `Typeface.createFromFile`，那就是一次配置驱动的文件读取 —— 收敛到用户空间 +
     * 字体扩展名，等于把「任意文件读取」压回「读一个用户自己放进去的字体」。
     * 越界一律返回 `""`（= 不覆盖字体），不抛、不记路径。
     */
    internal val FONT_ROOTS = listOf("/sdcard/", "/storage/emulated/", "/storage/self/primary/")
    internal val FONT_EXTENSIONS = listOf(".ttf", ".otf", ".ttc", ".otc")

    /** 画布字段名（7.4.0 smali 实证，见文件头）。 */
    internal const val FIELD_PAINT = "paint"
    internal const val FIELD_FILL_COLOR = "fillColor"
    internal const val FIELD_STROKE_COLOR = "strokeColor"
    internal const val FIELD_STATIC_LAYOUT = "staticLayout"

    /** 宿主类与方法签名（装钩层按名字 + 参数个数匹配）。 */
    internal const val CANVAS_CLASS = "com.bilibili.cron.Canvas"
    internal const val METHOD_MEASURE_TEXT_IMPL = "measureTextImpl"
    internal const val METHOD_DRAW_TEXT = "drawText"
    internal const val METHOD_DRAW_PATH = "drawPath"
    internal const val METHOD_SET_PAINT = "setPaint"

    internal const val CONFIG_CLASS_RECEIVE =
        "tv.danmaku.biliplayerv2.service.interact.biz.chronos.chronosrpc.methods.receive.GetDanmakuConfig\$SubtitleConfig"
    internal const val CONFIG_CLASS_SEND =
        "tv.danmaku.biliplayerv2.service.interact.biz.chronos.chronosrpc.methods.send.DanmakuConfigChange\$SubtitleConfig"
    internal const val METHOD_SET_BOTTOM_MARGIN = "setBottomMargin"

    /** 站点号（[com.bilipnp.app.core.framework.HookRegistry] 登记用）。 */
    internal const val SITE = 48

    internal const val SIG_MEASURE = "roam.subtitle_style(Canvas.measureTextImpl)"
    internal const val SIG_SET_PAINT = "roam.subtitle_style(Canvas.setPaint)"
    internal const val SIG_DRAW_TEXT = "roam.subtitle_style(Canvas.drawText)"
    internal const val SIG_DRAW_PATH = "roam.subtitle_style(Canvas.drawPath)"
    internal const val SIG_OFFSET_RECEIVE =
        "roam.subtitle_style(GetDanmakuConfig\$SubtitleConfig.setBottomMargin)"
    internal const val SIG_OFFSET_SEND =
        "roam.subtitle_style(DanmakuConfigChange\$SubtitleConfig.setBottomMargin)"

    internal const val TITLE = "自定义字幕样式"
    internal const val SUMMARY = ""

    /** 单选分组（字幕颜色等 UI 用）——与页面样式共用的圆点行不需要单独字段。 */

    /**
     * 解析后的样式快照（**纯数据，不碰 Android 类型**，单测直接构造）。
     *
     * `fillColorArgb` / `strokeColorArgb` 为 `null` 表示「用户没设置 → 不覆盖宿主原值」。
     *
     * ★ 2026-10-31 用户改版：字号 / 描边宽度 / 偏移 三项改成「开关 + 拖动条」，
     *   颜色两项改成「开关 + 预置色/色盘」，并新增阴影。开关在 `resolve` 时就被折进
     *   「是否覆盖」语义，所以本快照保持「0 / null = 不覆盖」的旧口径不变。
     */
    internal data class Style(
        val enabled: Boolean = false,
        val fontSizeSp: Int = 0,
        val fontSizeLandscapeSp: Int = 0,
        val strokeWidth: Float = 0f,
        val bold: Boolean = false,
        val fillColorArgb: Int? = null,
        val strokeColorArgb: Int? = null,
        val removeBackground: Boolean = false,
        val offsetDp: Int = 0,
        val fontPath: String = "",
        val shadow: Boolean = false,
        val shadowRadius: Float = 0f,
    ) {

        /** 会不会动画笔/颜色（决定 site48 的 measure/drawText/setPaint 三个钩子要不要装）。 */
        val touchesCanvas: Boolean
            get() = enabled && (fontSizeSp > 0 || fontSizeLandscapeSp > 0 || strokeWidth > 0f ||
                bold || fillColorArgb != null || strokeColorArgb != null || fontPath.isNotEmpty() ||
                shadow)

        /** 会不会短路 `drawPath`（去背景）。 */
        val skipsBackground: Boolean
            get() = enabled && removeBackground

        /** 会不会改位置偏移（决定偏移钩子要不要装）。 */
        val touchesOffset: Boolean
            get() = enabled && offsetDp != 0

        /** 字号：横屏优先用横屏档，缺失则回落竖屏档；`0` = 不覆盖。 */
        fun fontSizeFor(landscape: Boolean): Int = when {
            landscape && fontSizeLandscapeSp > 0 -> fontSizeLandscapeSp
            else -> fontSizeSp
        }

        /**
         * 样式指纹：只在**值**变化时才让宿主重建 `StaticLayout`（清 `staticLayout` 字段）。
         *
         * 宿主 `measureTextImpl` 有一条缓存捷径 —— `staticLayout != null && staticLayout.getText().equals(text)`
         * 就直接返回旧布局（见上游同款逻辑）。样式改了但文本没改时，那条捷径会把旧字号一直用下去，
         * 所以本模块在指纹变化时主动清一次该字段。
         */
        val token: String
            get() = "e=$enabled;fs=$fontSizeSp/$fontSizeLandscapeSp;sw=$strokeWidth;b=$bold;" +
                "f=$fillColorArgb;s=$strokeColorArgb;bg=$removeBackground;o=$offsetDp;ft=$fontPath;" +
                "sh=$shadow/$shadowRadius"
    }

    /**
     * 从原始配置值解析成 [Style]（纯函数：所有夹紧、容错都在这里，装钩层不做判断）。
     *
     * 容错口径：非法颜色 → `null`（不覆盖）；非法描边宽度 → `0`（不覆盖）；
     * 字号/偏移超限 → 夹到上限；字体路径不存在 → `""`（不覆盖，避免每帧 `Typeface.createFromFile` 抛异常）。
     */
    internal fun resolve(
        enabled: Boolean,
        fontSizeSp: Int,
        fontSizeLandscapeSp: Int,
        strokeWidthRaw: String,
        bold: Boolean,
        fillColorRaw: String,
        strokeColorRaw: String,
        removeBackground: Boolean,
        offsetDp: Int,
        fontPathRaw: String,
        fontOn: Boolean = true,
        fontLandOn: Boolean = true,
        strokeOn: Boolean = true,
        fillOn: Boolean = true,
        strokeColorOn: Boolean = true,
        offsetOn: Boolean = true,
        shadow: Boolean = false,
        shadowRadiusRaw: String = "0",
    ): Style = Style(
        enabled = enabled,
        // ★ 2026-10-31：逐项开关关掉 ⇒ 折成「0 = 不覆盖」，快照口径不变。
        fontSizeSp = if (fontOn) clampFontSize(fontSizeSp) else 0,
        fontSizeLandscapeSp = if (fontLandOn) clampFontSize(fontSizeLandscapeSp) else 0,
        strokeWidth = if (strokeOn) clampStrokeWidth(parseFloat(strokeWidthRaw)) else 0f,
        bold = bold,
        fillColorArgb = if (fillOn) parseColor(fillColorRaw) else null,
        strokeColorArgb = if (strokeColorOn) parseColor(strokeColorRaw) else null,
        removeBackground = removeBackground,
        offsetDp = if (offsetOn) clampOffset(offsetDp) else 0,
        fontPath = normalizeFontPathCached(fontPathRaw),
        shadow = shadow,
        shadowRadius = if (shadow) clampShadowRadius(parseFloat(shadowRadiusRaw)) else 0f,
    )

    /** 阴影半径上限（`setShadowLayer` 半径过大在部分 ROM 上直接不画，夹紧更稳）。 */
    internal const val MAX_SHADOW_RADIUS = 12.0f

    internal fun clampShadowRadius(r: Float): Float = when {
        r.isNaN() -> 0f
        r <= 0f -> 0f
        r > MAX_SHADOW_RADIUS -> MAX_SHADOW_RADIUS
        else -> r
    }

    internal fun clampFontSize(sp: Int): Int = sp.coerceIn(0, MAX_FONT_SIZE_SP)

    internal fun clampStrokeWidth(w: Float): Float = when {
        w.isNaN() -> 0f
        w <= 0f -> 0f
        w > MAX_STROKE_WIDTH -> MAX_STROKE_WIDTH
        else -> w
    }

    internal fun clampOffset(dp: Int): Int = dp.coerceIn(-MAX_OFFSET_DP, MAX_OFFSET_DP)

    /**
     * 宽松解析浮点串：空串/垃圾/`NaN`/`Inf` 一律 `0`（不覆盖），不做异常。
     *
     * `NaN` 必须显式挡掉：`"NaN".toFloatOrNull()` 在 Kotlin 里**是成功的**（返回 NaN），
     * 而 NaN 一路进到 `paint.setStrokeWidth` 会让描边整个消失 —— 表现是「开了描边反而
     * 没描边」，属于最难排查的一类。`Inf` 同理。
     */
    internal fun parseFloat(raw: String?): Float {
        val f = raw?.trim()?.replace(',', '.')?.toFloatOrNull() ?: return 0f
        return if (f.isFinite()) f else 0f
    }

    /**
     * 解析颜色：接受 `#RRGGBB` / `#AARRGGBB` / `RRGGBB` / `0xAARRGGBB`（大小写均可）。
     *
     * 6 位一律补 `FF` 不透明前缀。其它长度（3 位缩写、>8 位）与任何非法字符 → `null`。
     * 刻意不用 `android.graphics.Color.parseColor`：那个在 JVM 单测里跑不起来，而解析规则
     * 恰恰是最容易写错、最该被测的部分。
     */
    internal fun parseColor(raw: String?): Int? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        val hex = when {
            s.startsWith("#") -> s.substring(1)
            s.startsWith("0x", ignoreCase = true) -> s.substring(2)
            else -> s
        }
        if (hex.length != 6 && hex.length != 8) return null
        if (hex.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
        val v = hex.toLongOrNull(16) ?: return null
        return if (hex.length == 6) (0xFF000000L or v).toInt() else v.toInt()
    }

    /** 反解成 `#AARRGGBB`（菜单摘要与日志用，永不输出用户没设置的占位）。 */
    internal fun formatColor(argb: Int): String {
        val hex = (argb.toLong() and 0xFFFFFFFFL).toString(16).padStart(8, '0')
        return "#" + hex.uppercase()
    }

    /** 颜色摘要：`null` → 空串（调用方决定怎么显示「未设置」）。 */
    internal fun colorText(argb: Int?): String = argb?.let { formatColor(it) } ?: ""

    /**
     * 字体路径规整：去空白；空 / 超长 / 含 `..` / 扩展名不对 / 不在用户空间 /
     * 非普通文件一律返回 `""`（= 不覆盖字体）。
     *
     * 检查文件存在性是**故意的**：`Typeface.createFromFile` 对不存在的路径会抛，
     * 而这里每帧都会读一次，宁可在解析期就把它降级成「不覆盖」。
     * 收敛规则见 [FONT_ROOTS] / [FONT_EXTENSIONS]；这里用 `canonicalPath` 复核，
     * 是为了让 `/sdcard` 这类符号链接归一后再判一次根目录，防「链接指到 /data」。
     */
    internal fun normalizeFontPath(raw: String?): String {
        val v = raw?.trim().orEmpty()
        if (!fontPathAllowed(v)) return ""
        return runCatching {
            val f = File(v)
            if (!f.isFile) return@runCatching ""
            val canonical = f.canonicalPath.lowercase()
            if (FONT_ROOTS.none { canonical.startsWith(it) }) return@runCatching ""
            if (FONT_EXTENSIONS.none { canonical.endsWith(it) }) return@runCatching ""
            v
        }.getOrDefault("")
    }

    /**
     * [normalizeFontPath] 里**不碰文件系统**的那一半：长度 / 遍历 / 扩展名 / 根目录。
     *
     * 单独抽出来是为了可测：单测跑在桌面 JVM 上，`/sdcard` 根本不存在，
     * 混着 `isFile` 就只剩「全拒绝」一条断言可写，等于没测到收敛规则本身。
     */
    internal fun fontPathAllowed(raw: String?): Boolean {
        val v = raw?.trim().orEmpty()
        if (v.isEmpty() || v.length > MAX_FONT_PATH_LEN) return false
        if (v.contains("..")) return false
        val lower = v.lowercase()
        if (FONT_EXTENSIONS.none { lower.endsWith(it) }) return false
        return FONT_ROOTS.any { lower.startsWith(it) }
    }

    /**
     * [normalizeFontPath] 的缓存版 —— 装钩层的取样式路径**每帧**都会走一次，
     * 而 `File.isFile` 是一次系统调用，不能放在每帧路径上。
     *
     * 缓存键就是原始串（不同路径各自独立解析，不会互相污染）；上限 8 条，
     * 超了整体清空 —— 用户不会真的配 8 个以上字体路径，这只是防呆。
     */
    private val fontPathCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    internal fun normalizeFontPathCached(raw: String?): String {
        val v = raw?.trim().orEmpty()
        fontPathCache[v]?.let { return it }
        val resolved = normalizeFontPath(v)
        if (fontPathCache.size >= FONT_PATH_CACHE_MAX) fontPathCache.clear()
        fontPathCache[v] = resolved
        return resolved
    }

    /** 一行摘要（菜单行 subtitle / 启动日志）。 */
    internal fun describe(style: Style): String {
        if (!style.enabled) return "未启用"
        val parts = ArrayList<String>(6)
        if (style.fontSizeSp > 0) parts.add("竖屏 ${style.fontSizeSp}sp")
        if (style.fontSizeLandscapeSp > 0) parts.add("横屏 ${style.fontSizeLandscapeSp}sp")
        if (style.strokeWidth > 0f) parts.add("描边宽 ${trimFloat(style.strokeWidth)}")
        if (style.bold) parts.add("粗体")
        style.fillColorArgb?.let { parts.add("填充 ${formatColor(it)}") }
        style.strokeColorArgb?.let { parts.add("描边 ${formatColor(it)}") }
        if (style.removeBackground) parts.add("去背景")
        if (style.offsetDp != 0) parts.add("偏移 ${style.offsetDp}dp")
        if (style.fontPath.isNotEmpty()) parts.add("自定义字体")
        if (style.shadow) parts.add("阴影 ${trimFloat(style.shadowRadius)}")
        return if (parts.isEmpty()) "已启用但未设置任何样式" else parts.joinToString(" · ")
    }

    /** 浮点去掉多余的 `.0`（`2.0` → `2`，`1.5` → `1.5`）。 */
    internal fun trimFloat(v: Float): String =
        if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString()

    // ---- 菜单控件参数（放在 policy 里，单测可校验边界） --------------------------

    /** 字号拖动条：8–48 sp（用户 2026-10-31：「改成拖动条选择……不要那个不覆盖选项」）。 */
    internal const val FONT_SIZE_MIN = 8
    internal const val FONT_SIZE_MAX = 48

    /** 字号默认值（打开开关时用）。 */
    internal const val FONT_SIZE_DEFAULT = 32

    /** 描边宽度拖动条：以 0.1 为单位存整数（5 = 0.5，80 = 8.0），与既有 `*0.1` 口径一致。 */
    internal const val STROKE_TENTHS_MIN = 5
    internal const val STROKE_TENTHS_MAX = 80


    /** 偏移拖动条：-100 – 100 dp。 */
    internal const val OFFSET_MIN = -100
    internal const val OFFSET_MAX = 100

    /** 阴影半径拖动条：以 0.1 为单位存整数（5 = 0.5，120 = 12.0）。 */
    internal const val SHADOW_TENTHS_MIN = 5
    internal const val SHADOW_TENTHS_MAX = 120


    /** 描边宽度：十分位整数 ↔ 浮点串。 */
    internal fun tenthsToWidth(t: Int): String = trimFloat(t.coerceIn(STROKE_TENTHS_MIN, STROKE_TENTHS_MAX) / 10f)

    internal fun widthToTenths(raw: String?): Int =
        (parseFloat(raw) * 10f).toInt().coerceIn(STROKE_TENTHS_MIN, STROKE_TENTHS_MAX)

    /** 阴影半径：十分位整数 ↔ 浮点串（与描边宽度同一套换算，页面 `decimals = 1` 才能对齐）。 */
    internal fun tenthsToRadius(t: Int): String =
        trimFloat(t.coerceIn(SHADOW_TENTHS_MIN, SHADOW_TENTHS_MAX) / 10f)

    internal fun radiusToTenths(raw: String?): Int =
        (parseFloat(raw) * 10f).toInt().coerceIn(SHADOW_TENTHS_MIN, SHADOW_TENTHS_MAX)

    /**
     * 预置调色板（用户 2026-10-31：「字幕预置颜色也不是常用的颜色啊，数量加上色盘保证只占一排」）。
     *
     * 用**经典字幕配色**（ARIB / 广播字幕那套 8 色）：白、黄、青、绿、品红、红、蓝、黑。
     * 这不是随便挑的「好看颜色」，而是字幕行业里长期在用的高对比色 ——
     * 白字黑边是默认观感，黄/青/绿在浅色画面上也能压住背景。
     *
     * **数量固定 8 个**：加上行尾那个色盘按钮正好 9 个，在手机宽度下排成一行不换行
     * （见 `components.css` 的 `.row-swatches{flex-wrap:nowrap}`）。
     */
    internal val PALETTE: List<String> = listOf(
        "#FFFFFFFF", // 白
        "#FFFFFF00", // 黄
        "#FF00FFFF", // 青
        "#FF00FF00", // 绿
        "#FFFF00FF", // 品红
        "#FFFF0000", // 红
        "#FF0000FF", // 蓝
        "#FF000000", // 黑
    )

    /**
     * 颜色行的当前值归一：空串或不在调色板里都算「自定义」，
     * 页面据此把色盘按钮标成选中态并把色块画成实际颜色。
     */
    internal fun isCustomColor(raw: String?): Boolean {
        val v = raw?.trim().orEmpty()
        return v.isNotEmpty() && v !in PALETTE
    }

    // ---- 宿主（非原生界面）路径的降级档位 ----
    // 原生界面与 WebUI 走「开关 + 拖动条」；只有宿主 Preference 界面（老路径）没有滑块，
    // 才退化成档位轮换。这里给出与拖动条同值域的档位。

    internal fun fontValues(): Array<CharSequence> =
        arrayOf("16", "20", "24", "28", "32", "40", "48")

    internal fun fontLabels(): Array<CharSequence> =
        arrayOf("16 sp", "20 sp", "24 sp", "28 sp", "32 sp", "40 sp", "48 sp")

    internal fun strokeValues(): Array<CharSequence> =
        arrayOf("0.5", "1", "1.5", "2", "3", "4", "6", "8")

    internal fun strokeLabels(): Array<CharSequence> = strokeValues()

    internal fun offsetValues(): Array<CharSequence> =
        arrayOf("-40", "-24", "-16", "-8", "0", "8", "16", "24", "40")

    internal fun offsetLabels(): Array<CharSequence> =
        arrayOf("-40 dp", "-24 dp", "-16 dp", "-8 dp", "0 dp", "8 dp", "16 dp", "24 dp", "40 dp")

    /** 把 0–1 的 HSV 换成 `#AARRGGBB`（色盘回写用，纯函数、可单测）。 */
    internal fun hsvToHex(h: Float, s: Float, v: Float): String {
        val hh = ((h % 360f) + 360f) % 360f
        val ss = s.coerceIn(0f, 1f)
        val vv = v.coerceIn(0f, 1f)
        val c = vv * ss
        val x = c * (1f - kotlin.math.abs((hh / 60f) % 2f - 1f))
        val m = vv - c
        val (r1, g1, b1) = when {
            hh < 60f -> Triple(c, x, 0f)
            hh < 120f -> Triple(x, c, 0f)
            hh < 180f -> Triple(0f, c, x)
            hh < 240f -> Triple(0f, x, c)
            hh < 300f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        val r = ((r1 + m) * 255f).toInt().coerceIn(0, 255)
        val g = ((g1 + m) * 255f).toInt().coerceIn(0, 255)
        val b = ((b1 + m) * 255f).toInt().coerceIn(0, 255)
        return "#FF" + listOf(r, g, b).joinToString("") { it.toString(16).padStart(2, '0').uppercase() }
    }
}
