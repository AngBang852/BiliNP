package com.bilipnp.app.ui.nativeui

/**
 * Immutable, versioned appearance state. Pure Kotlin so migration and limits are testable.
 *
 * The optics defaults are the values the reference page itself ships
 * (`_upstream/xmark-tools/index.html`: sliders `lsStrength=26`, `lsEdge=34`, `lsRimW=4`,
 * `lsRimB=15`, `lsTint=0`, `--blur:4px`), so a fresh install looks like Xmark-Tools before any
 * tuning. Aberration has no Xmark counterpart; it follows `rdev/liquid-glass-react`.
 */
internal data class AppearanceValues(
    val theme: String = "light",
    val accent: Int = 0,
    /** 自定义强调色（ARGB）。0 = 未设置，此时回落到 [accent] 的预设色。 */
    val customAccent: Int = 0,
    val background: Int = 1,
    val backgroundDim: Int = 18,
    val backgroundBlur: Int = 0,
    val backgroundZoom: Int = 100,
    val backgroundX: Int = 50,
    val backgroundY: Int = 50,
    val saturation: Int = 100,
    /**
     * 背景亮度（2026-10-29 用户：「背景图片调整选项加一个背景亮度」）。
     *
     * 100 = 原图；>100 提亮、<100 压暗。和「淡化」不同 ——
     * 淡化是整体透明度（会露出底色），亮度只改图本身，卡片与文字的对比关系不变。
     */
    val brightness: Int = 100,
    /** 玻璃模糊半径。上游滑杆的默认值就是 18（CSS 里那个 4px 只是 :root 初值）。 */
    val blur: Int = 18,
    val refraction: Int = 26,
    val edge: Int = 34,
    val rimWidth: Int = 4,
    val rimBrightness: Int = 15,
    val tint: Int = 0,
    val aberration: Int = 60,
    val glass: Int = 24,
    val radius: Int = 16,
    val fontPercent: Int = 100,
    val density: Int = 100,
    val motion: Boolean = true,
    val refractionOn: Boolean = true,
) {
    fun normalized() = copy(
        theme = theme.takeIf { it in listOf("system", "light", "dark") } ?: "light",
        accent = accent.coerceIn(0, XmarkTheme.ACCENT_CUSTOM_INDEX), background = background.coerceIn(0, 8),
        backgroundDim = backgroundDim.coerceIn(0, 80), backgroundBlur = backgroundBlur.coerceIn(0, 24),
        backgroundZoom = backgroundZoom.coerceIn(100, 180),
        backgroundX = backgroundX.coerceIn(0, 100), backgroundY = backgroundY.coerceIn(0, 100),
        saturation = saturation.coerceIn(0, 180), brightness = brightness.coerceIn(40, 180),
        blur = blur.coerceIn(0, 40),
        refraction = refraction.coerceIn(0, 60), edge = edge.coerceIn(0, 80),
        rimWidth = rimWidth.coerceIn(0, 20), rimBrightness = rimBrightness.coerceIn(0, 50),
        tint = tint.coerceIn(0, 30), aberration = aberration.coerceIn(0, 100),
        glass = glass.coerceIn(0, 100), radius = radius.coerceIn(10, 36),
        fontPercent = fontPercent.coerceIn(85, 140), density = density.coerceIn(80, 130),
    )

    /** A material preset does not change the user's wallpaper, crop, type size or spacing. */
    fun preset(name: String): AppearanceValues = when (name) {
        "frost" -> copy(blur = 24, refraction = 18, edge = 30, rimWidth = 2,
            rimBrightness = 14, tint = 3, aberration = 30, glass = 48, refractionOn = true)
        "plain" -> copy(blur = 0, refraction = 0, edge = 0, rimWidth = 0,
            rimBrightness = 0, tint = 0, aberration = 0, glass = 94, refractionOn = false)        else -> copy(blur = 18, refraction = 26, edge = 34, rimWidth = 4,
            rimBrightness = 15, tint = 0, aberration = 60, glass = 24, refractionOn = true)
    }.normalized()

    fun toMap(): Map<String, Any> = linkedMapOf(
        "schema" to SCHEMA, "theme.mode" to theme, "accent" to accent,
        "accent.custom" to customAccent, "background" to background,
        "background.dim" to backgroundDim, "background.blur" to backgroundBlur,
        "background.zoom" to backgroundZoom, "background.x" to backgroundX, "background.y" to backgroundY,
        "saturation" to saturation, "brightness" to brightness, "blur" to blur, "refraction" to refraction, "edge" to edge,
        "rim.width" to rimWidth, "rim.brightness" to rimBrightness, "tint" to tint,
        "aberration" to aberration, "glass" to glass, "radius" to radius,
        "font.percent" to fontPercent, "density" to density,
        "motion" to motion, "refraction.on" to refractionOn,
    )

    companion object {
        /** 4: 11 个预设强调色 + 第 12 格自定义色盘（`accent.custom`）；blur 默认对齐上游 18。 */
        const val SCHEMA = 4

        /** What schema 2 wrote when the user never touched a slider. */
        private val SCHEMA2_DEFAULTS = mapOf(
            "blur" to 9, "refraction" to 32, "edge" to 22, "rim.width" to 2,
            "rim.brightness" to 10, "tint" to 4,
        )

        /**
         * schema 3 的 blur 默认值是 4（跟着 CSS `:root` 抄错了），上游滑杆默认是 18。
         * 只有仍等于旧默认值的条目才迁移，用户自己调过的一律保留。
         */
        private val SCHEMA3_DEFAULTS = mapOf("blur" to 4)

        /** Wrong stored types fall back per key rather than crashing the whole settings window. */
        fun fromMap(map: Map<String, *>): AppearanceValues {
            val d = AppearanceValues()
            val schema = (map["schema"] as? Number)?.toInt() ?: 1
            fun i(key: String, fallback: Int) = (map[key] as? Number)?.toInt() ?: fallback
            /** A key still sitting on the previous schema's default was never customised. */
            fun optics(key: String, fallback: Int): Int {
                val stored = (map[key] as? Number)?.toInt() ?: return fallback
                if (schema < SCHEMA && SCHEMA2_DEFAULTS[key] == stored) return fallback
                if (schema < SCHEMA && SCHEMA3_DEFAULTS[key] == stored) return fallback
                return stored
            }
            fun b(key: String, fallback: Boolean) = map[key] as? Boolean ?: fallback
            val oldFont = when (i("font", 1)) { 0 -> 90; 2 -> 112; else -> 100 }
            return AppearanceValues(
                theme = map["theme.mode"] as? String ?: d.theme, accent = i("accent", d.accent),
                customAccent = i("accent.custom", d.customAccent),
                background = i("background", d.background), backgroundDim = i("background.dim", d.backgroundDim),
                backgroundBlur = i("background.blur", d.backgroundBlur), backgroundZoom = i("background.zoom", 100),
                backgroundX = i("background.x", 50), backgroundY = i("background.y", 50),
                saturation = i("saturation", 100), brightness = i("brightness", d.brightness),
                blur = optics("blur", d.blur),
                refraction = optics("refraction", d.refraction), edge = optics("edge", d.edge),
                rimWidth = optics("rim.width", d.rimWidth),
                rimBrightness = optics("rim.brightness", d.rimBrightness), tint = optics("tint", d.tint),
                aberration = i("aberration", d.aberration),
                glass = i("glass", d.glass), radius = i("radius", d.radius),
                fontPercent = i("font.percent", oldFont), density = i("density", d.density),
                motion = b("motion", d.motion), refractionOn = b("refraction.on", d.refractionOn),
            ).normalized()
        }
    }
}
