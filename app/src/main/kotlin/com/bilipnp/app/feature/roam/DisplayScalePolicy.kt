package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import kotlin.math.roundToInt

/**
 * 「调整显示大小」（批次24）的纯逻辑。
 *
 * 上游 `patches/DpiPatch.java` 是**编译期注入**：
 *
 * ```java
 * @Keep
 * public static void onCronSetDisplayDensity(float density) { ... }
 * ```
 *
 * 由 ReVanced patcher 把宿主自己的「密度设置」调用点换成它。7.4.0 里没有可注入的字节码，
 * 而且 `_scratch/dxq.py str "setDisplayDensity"` 只命中 classes2.dex 一条**字符串表条目**、
 * `owner` 找不到持有类 ⇒ 宿主侧不存在运行期可钩的密度设置方法。
 *
 * 于是本模块改钩**框架层**：`android.content.res.Resources#getDisplayMetrics()`
 * （boot classpath，签名稳定、7.4.0 与任何 Android 版本都在），把返回的
 * `DisplayMetrics` 按比例缩放一次。因为 `dp/sp` 的换算都经过这份 metrics，
 * 整机（本进程内）的文本与控件尺寸会跟着变。
 *
 * **半装边界**（同时写在 [Prefs.K_ROAM_DISPLAY_SCALE] 的 KDoc 与菜单小字里）：
 * - 只改 `density` / `scaledDensity` / `densityDpi`，不动 `widthPixels`/`heightPixels`；
 * - 已经 inflate 出来、已经量过尺寸的视图不会自动重排，需要重新进入页面才看得到效果；
 * - px 硬编码尺寸不受影响（那是像素，不是 dp）。
 */
internal object DisplayScalePolicy {

    /** 站点号（roam 命名空间内，批次24）。 */
    const val SITE = 114

    const val SIG = "roam.display_scale(Resources.getDisplayMetrics)"

    const val KEY = Prefs.K_ROAM_DISPLAY_SCALE

    /** 关闭档的字面值（与 DEFAULTS 一致）。 */
    const val OFF = "1.0"

    /** 宿主侧没有任何密度入口，锚点只能落在框架类上。 */
    const val HOST_RESOURCES = "android.content.res.Resources"

    const val METHOD_GET_DISPLAY_METRICS = "getDisplayMetrics"

    const val MIN_SCALE = 0.75f
    const val MAX_SCALE = 1.5f

    /** 允许的最小 `densityDpi`（再低会让部分 View 的 1px 边框消失）。 */
    const val MIN_DENSITY_DPI = 72

    val SCALES: Array<CharSequence> = arrayOf("1.0", "0.85", "0.9", "1.1", "1.15", "1.25")

    val CHOICE_LABELS: Array<CharSequence> =
        arrayOf("关闭（跟随系统）", "85%", "90%", "110%", "115%", "125%")

    val KEYS: List<String> = listOf(KEY)

    /** 取值 → 缩放比例；`null` 表示不缩放（关闭档 / 非法值 / 夹取后正好是 1.0）。 */
    fun parse(raw: String?): Float? {
        val v = raw?.trim()?.toFloatOrNull() ?: return null
        if (v <= 0f || v.isNaN() || v.isInfinite()) return null
        val c = clamp(v)
        if (c == 1.0f) return null
        return c
    }

    fun clamp(scale: Float): Float = scale.coerceIn(MIN_SCALE, MAX_SCALE)

    fun shouldScale(scale: Float?): Boolean = scale != null && scale != 1.0f

    /**
     * 按比例算出新的三元组，顺序为 `[density, scaledDensity, densityDpi]`。
     *
     * 纯函数：入参是**原始值**，所以切档时只要拿原始值重算，不会累积放大。
     */
    fun scaled(density: Float, scaledDensity: Float, densityDpi: Int, scale: Float): FloatArray {
        val s = clamp(scale)
        val dpi = (densityDpi * s).roundToInt().coerceAtLeast(MIN_DENSITY_DPI)
        return floatArrayOf(density * s, scaledDensity * s, dpi.toFloat())
    }

    fun describe(scale: Float?): String =
        if (scale == null) "off" else "display x${trim(scale)}"

    /** `0.85f` → `"0.85"`、`1.10f` → `"1.1"`（菜单小字与日志共用）。 */
    fun trim(v: Float): String {
        val rounded = (v * 100f).roundToInt() / 100f
        val s = rounded.toString()
        return if (s.endsWith(".0")) s.substring(0, s.length - 2) else s
    }

    fun versionNote(): String =
        "上游 DpiPatch 是编译期注入 onCronSetDisplayDensity；7.4.0 无宿主密度入口" +
            "（setDisplayDensity 只有字符串表条目）⇒ 本模块钩框架 $HOST_RESOURCES#" +
            "$METHOD_GET_DISPLAY_METRICS()，按比例改 density / scaledDensity / densityDpi。" +
            "半装：不重排已 inflate 的视图，不动 px 硬编码。"
}
