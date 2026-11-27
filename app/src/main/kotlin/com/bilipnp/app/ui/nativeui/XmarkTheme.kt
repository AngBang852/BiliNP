package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color

/**
 * Xmark-Tools 的设计 token，逐值照搬。
 *
 * 来源：`_upstream/xmark-tools/index.html` 的 `:root`（31–48 行）。它整套色板就是 **iOS 系统色**，
 * 一个自定义色都没有 —— 品牌感完全由玻璃材质承担，不靠配色。本项目照抄这个决定。
 *
 * ```
 * --tx:  #1c1c1e   主文字（近黑）
 * --tx2: #3a3a3c   次文字
 * --tx3: #8e8e93   弱文字（iOS secondaryLabel）
 * --ac:  #007aff   主色（iOS systemBlue）
 * --ok:  #34c759   成功（iOS systemGreen）
 * --er:  #ff3b30   危险（iOS systemRed）
 * ```
 *
 * 尺寸同样照搬：圆角 10/16、字号 11/14/17、底栏高 64、药丸 30% 白、
 * 弹簧 `cubic-bezier(0.34, 1.52, 0.64, 1)`（12% 过冲）。
 */
internal object XmarkTheme {
    // ---- 色板（iOS 系统色，亮色模式） ----
    const val TX = 0xFF1C1C1E.toInt()
    const val TX2 = 0xFF3A3A3C.toInt()
    const val TX3 = 0xFF8E8E93.toInt()
    const val AC = 0xFF007AFF.toInt()
    const val OK = 0xFF34C759.toInt()
    const val ER = 0xFFFF3B30.toInt()

    // ---- 色板（深色模式：iOS 深色系统的对应值） ----
    private const val TX_DARK = 0xFFF2F2F7.toInt()
    private const val TX2_DARK = 0xFFEBEBF0.toInt()
    private const val TX3_DARK = 0xFF98989F.toInt()
    const val AC_DARK = 0xFF0A84FF.toInt()
    const val OK_DARK = 0xFF30D158.toInt()
    const val ER_DARK = 0xFFFF453A.toInt()

    // ---- 尺寸 ----
    const val R_SM = 10f
    const val R_MD = 16f
    const val R_PILL = 999f
    const val FS_XS = 11f
    const val FS_SM = 14f
    const val FS_MD = 17f
    const val FS_TITLE = 27f

    /** 页面左右留白与卡片内距（Xmark `.container` 是 `padding: 0 16px`，卡片 `padding:16px`）。 */
    const val PAD_PAGE = 16
    const val PAD_CARD = 16
    const val GAP_CARD = 16

    /** 底栏胶囊（Xmark `.floating-dock`：`padding:8px 12px`，内容高 48，总高约 64）。 */
    const val DOCK_HEIGHT = 64
    const val DOCK_BOTTOM = 20

    // ---- 玻璃材质常数（照抄 Xmark 四个组件的白膜） ----
    /** `.card` / `.st-main` / `.st-mini` 的 `background: rgba(255,255,255,.03)`。 */
    const val FILM_CARD = 0.03f
    /** `.floating-dock` 的 `background: rgba(255,255,255,.04)`。 */
    const val FILM_DOCK = 0.04f
    /** `#dockPill` 的 `background: rgba(255,255,255,.30)`。 */
    const val FILM_PILL = 0.30f
    const val SATURATE = 1.6f

    // ---- 弹簧（Xmark 两条 cubic-bezier） ----
    /**
     * `--spring: cubic-bezier(0.34,1.52,0.64,1)`，过冲 12% —— 卡片入场用。
     *
     * Android 的 `PathInterpolator` 接收的是 `Path`，把四个控制点变成三次贝塞尔：
     * `p0 = (0,0)`、`p1 = (x1,y1)`、`p2 = (x2,y2)`、`p3 = (1,1)`。
     */
    val SPRING: android.view.animation.Interpolator = spring(0.34f, 1.52f, 0.64f, 1f)

    /** `--spring-sm: cubic-bezier(0.34,1.38,0.64,1)`，过冲 6% —— 药丸滑动用。 */
    val SPRING_SM: android.view.animation.Interpolator = spring(0.34f, 1.38f, 0.64f, 1f)

    fun spring(x1: Float, y1: Float, x2: Float, y2: Float): android.view.animation.Interpolator {
        val path = android.graphics.Path()
        path.moveTo(0f, 0f)
        path.cubicTo(x1, y1, x2, y2, 1f, 1f)
        return android.view.animation.PathInterpolator(path)
    }

    // ---- 语义色（跟随主题） ----
    fun text(ctx: Context) = if (dark(ctx)) TX_DARK else TX
    fun textDim(ctx: Context) = if (dark(ctx)) TX2_DARK else TX2
    fun textFaint(ctx: Context) = if (dark(ctx)) TX3_DARK else TX3
    fun accent(ctx: Context) = if (dark(ctx)) AC_DARK else AC
    fun ok(ctx: Context) = if (dark(ctx)) OK_DARK else OK
    fun danger(ctx: Context) = if (dark(ctx)) ER_DARK else ER

    fun dark(ctx: Context): Boolean = UiPrefs.isDark(ctx,
        ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES)

    /**
     * Xmark 的字体降级链：
     * `'ZhiYuan', 'OPPO Sans', 'MiSans', 'HarmonyOS Sans', 'PingFang SC', -apple-system, …`
     *
     * 前四级都是**国产 ROM 的系统字体**（智源 / OPPO / 小米 / 鸿蒙）—— 那个页面明确知道自己跑在
     * 什么机器上。Android 上 `Typeface.create(name)` 对不存在的字体族会静默回落到默认字体，
     * 所以照抄这条链等价于「有就优先、没有就下一级」。
     */
    private val FONT_CHAIN = listOf(
        "ZhiYuan", "OPPO Sans", "MiSans", "HarmonyOS Sans",
        "PingFang SC", "Source Han Sans", "Noto Sans CJK SC", "sans-serif",
    )

    /** 粗体（Xmark `font-weight:700` 的标题）：链上第一级能用的 medium/bold 变体。 */
    fun titleTypeface(): android.graphics.Typeface {
        for (name in FONT_CHAIN) {
            val face = runCatching { android.graphics.Typeface.create(name, android.graphics.Typeface.BOLD) }
                .getOrNull() ?: continue
            if (face != android.graphics.Typeface.DEFAULT_BOLD) return face
        }
        return android.graphics.Typeface.DEFAULT_BOLD
    }

    /** 正文（`font-weight:400/500`）。 */
    fun bodyTypeface(): android.graphics.Typeface {
        for (name in FONT_CHAIN) {
            val face = runCatching { android.graphics.Typeface.create(name, android.graphics.Typeface.NORMAL) }
                .getOrNull() ?: continue
            if (face != android.graphics.Typeface.DEFAULT) return face
        }
        return android.graphics.Typeface.DEFAULT
    }

    /** 等宽（日志用）。 */
    fun monoTypeface(): android.graphics.Typeface = android.graphics.Typeface.MONOSPACE

    /** iOS 风格的分隔线：`1px solid rgba(0,0,0,.06)`。 */
    fun hairline(ctx: Context) = if (dark(ctx)) 0x14FFFFFF else 0x0F000000

    /**
     * 强调色列表：11 个预设 + 第 12 格由用户自定义（`AppearanceValues.customAccent`）。
     *
     * 前六个是 iOS 系统色（Xmark 原版就这六个）；补齐的五个从 Tailwind 500/600 里挑，
     * 挑选标准是 **CIEDE2000 最小色差不低于 18**（见 tools/_accent_best.py 的穷举结果）。
     * 之前那版「珊瑚 / 薄荷 / 靛蓝」和已有的「樱粉 / 青碧 / 晴空」只差 11–15，
     * 在 34px 的圆点上看起来就是同一个颜色。
     */
    val ACCENT_CHOICES = listOf(
        "晴空" to 0xFF007AFF.toInt(),   // systemBlue（默认）
        "鸢紫" to 0xFFA855F7.toInt(),
        "樱粉" to 0xFFEC4899.toInt(),
        "朱红" to 0xFFEF4444.toInt(),
        "琥珀" to 0xFFF97316.toInt(),
        "赭石" to 0xFFA16207.toInt(),
        "柠黄" to 0xFFEAB308.toInt(),
        "草绿" to 0xFF84CC16.toInt(),
        "松绿" to 0xFF10B981.toInt(),
        "青碧" to 0xFF06B6D4.toInt(),
        "石墨" to 0xFF78716C.toInt(),
    )

    /** 自定义色盘占用的下标（第 12 格，与 webui 的 CUSTOM_ACCENT 一致）。 */
    const val ACCENT_CUSTOM_INDEX = 11


    /** 中文数字标签用不着，但某些组件要一个"透明色"占位。 */
    val TRANSPARENT = Color.TRANSPARENT
}
