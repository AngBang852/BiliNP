package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import kotlin.math.roundToInt

/**
 * 自定义主题色 —— **按上游 BiliRoamingX 的真实做法重做**（2026-11-05）。
 *
 * ## 上游到底怎么做（`_upstream/brx_src/` 原文，不是猜的）
 *
 * 1. `integrations/.../patches/CustomThemePatch.kt` 往宿主注入**两套假主题**：
 *    `CUSTOM_THEME_ID1 = 114514` / `CUSTOM_THEME_ID2 = 1919810`（名字 `custom1` / `custom2`），
 *    并把宿主的三张表**改成 public 后塞进去**：
 *    - `getThemeNames()`  → `Map<String,Int>`（主题名 → id）
 *    - `getColorArray()`  → `SparseArray<IntArray>`（id → 4 个派生色）
 *    - `getAllThemes()`   → `Map<Long,Any>`（id → Garb 主题对象）
 *    - `getColorIds()`    → `SparseArray<Int>`（WebActivity 用）
 * 2. 4 个派生色由 `generateColorArray(primary)` 算：原色 / 降亮度 20% / 提亮度 10% / 半透明版。
 * 3. `patches/.../misc/theme/fingerprints/` 下的指纹给出锚点：
 *    - `ThemeNameFingerprint`：`<clinit>` 里有 `const/4 0x7` + `Integer.valueOf`，字符串 `purple`
 *    - `ThemeHelperFingerprint`：字符串 `theme_entries_last_key`，`(Context)I`
 *    - `ThemeColorsFingerprint`：字符串 `GarbThemeColors(garb=`
 *    - `SkinListFingerprint`：`ThemeStoreActivity` 里 `(BiliSkinList;Z)V`
 *    - `ThemeClickFingerprint`：`ThemeStoreActivity$*#onClick(View)V` + 字符串 `activity://main/login/`
 *    - `ThemeProcessorFingerprint`：字符串 `theme2-account`，参数 `BiliSkinList`
 * 4. 点击主题格子（`onThemeClick`）：若点的是我们那两个假 id → 弹 `ColorChooseDialog` →
 *    存颜色 → `refresh()` + `delayRefresh()`（重建 4 色 + 重建 Garb）→ `closeCustomSkin()` →
 *    再调原始 onClick（让宿主自己去切主题）。
 *
 * ## 本模块的等价实现（不注入假主题，只改颜色）
 *
 * 宿主真实主题走 `tv.danmaku.bili.ui.theme.a` 的取色器（`d`/`e`/`f`/`g`，实测签名 `(I)I`）。
 * 我们把它们的返回值替换成按上游 `generateColorArray` 算出的 4 个颜色 —— **同一套派生公式**，
 * 效果等价于上游「选中自选颜色」那条路径，但不需要往宿主表里塞假 id（LSPosed 改不了静态表初始化）。
 *
 * 颜色来源：`roam.custom_theme`（`#RRGGBB` / `#AARRGGBB`）。
 */
internal object ThemeColorFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    internal const val SITE = 44

    /** 是否改写取色器：上游 `custom_theme` 一个开关。 */
    internal fun themeColorOn(): Boolean = Prefs.bool(Prefs.K_ROAM_CUSTOM_THEME_ENABLED)

    /** 「少女粉」在 host 取色表里的槽位 id（实测 d#2 → #FFFF6699）。 */
    internal const val ID_PINK = 2

    /** 同一抹粉在表里还有一个 id（实测 d#8 也是 #FFFF6699）。 */
    internal const val ID_PINK_ALT = 8

    /** 采样去重：key 首次出现返回 true。 */
    private val probeSeen = java.util.Collections.synchronizedSet(HashSet<String>())

    private fun seenAdd(key: String): Boolean = probeSeen.add(key)

    internal fun colorRaw(): String = Prefs.string(Prefs.K_ROAM_CUSTOM_THEME)

    /**
     * 宿主自己的主色（2026-11-09 用户：「设置颜色官方有自己的页面」）。
     *
     * 颜色由 **B站 官方主题页** 设置，模块不提供色盘：
     * 钩 `tv.danmaku.bili.ui.theme.a#a(Context)I`（全局主色 getter）时把返回值缓存到这里，
     * 之后把这份主色注入 Garb 的颜色字段，让装扮驱动的界面也跟着变。
     */
    internal const val K_HOST_PRIMARY = "roam.host_primary"

    /** 一次性修复标记（2026-11-09 颜色污染事故）。 */
    internal const val K_RECOVERED = "roam.color_recovered"

    /** 第二轮清场标记（2026-11-09 22:4x：残留的自定义色仍会把界面染成紫色）。 */
    internal const val K_RECOVERED2 = "roam.color_recovered2"

    /**
     * 当前要用的 4 个色槽（2026-11-09）。
     *
     * 用户确认两件事：**模块只要一个开关**、**官方主题颜色页里没有「自定义颜色」**。
     * 所以「自定义主题色」的真实语义是：**把当前装扮（Garb）自己的颜色拿去当全站主题色** ——
     * 装扮本来只影响我的页/侧栏这些地方，开了这个开关后顶栏、按钮等也跟着用装扮的配色。
     *
     * 颜色来源优先级：
     * 1. `roam.custom_theme`（如果用户以前用模块色盘存过，兼容）
     * 2. 当前 Garb 的颜色字段（fontColor / sideBgColor / tailColor / btnBgStartColor）
     */
    internal fun slots(): IntArray? {
        if (!RoamFeature.enabled() || !themeColorOn()) return null
        ThemeColorPolicy.argbOf(colorRaw())?.let { return deriveColors(it) }
        val garb = Prefs.string(ThemeApplyFeature.K_ROAM_THEME_GARB)
        if (garb.isBlank()) return null
        val obj = runCatching { org.json.JSONObject(garb) }.getOrNull() ?: return null
        val main = obj.optInt("fontColor", 0)
        val side = obj.optInt("sideBgColor", 0)
        val tail = obj.optInt("tailColor", 0)
        val btn = obj.optInt("btnBgStartColor", 0)
        if ((main or side or tail or btn) == 0) return null
        return intArrayOf(
            if (main != 0) main else tail,
            if (side != 0) side else main,
            if (tail != 0) tail else main,
            if (btn != 0) btn else main,
        )
    }

    /**
     * **用户主动选过的颜色**（2026-11-09）。
     *
     * 只有点了「自定义颜色」并应用过才有值；没选过返回 null，
     * 取色器钩子就原样放行 —— 「该是什么颜色就是什么颜色」。
     */
    internal fun userColor(): Int? {
        if (!themeColorOn()) return null
        return ThemeColorPolicy.argbOf(colorRaw())
    }

    /** 当前是否真的会改写返回值（开关开 + 颜色合法）。 */
    internal fun effectiveColor(): Int? = userColor()

    /**
     * 2026-11-09 结论：**7.4.0 的官方主题页没有自定义颜色入口**（用户实测确认），
     * 宿主也没有「用户自选主色」这项设置 —— 所以「自定义主题色」在本版本里没有可驱动的来源。
     *
     * 保留开关与取色器钩子（一旦宿主将来放开自定义色就能直接生效），
     * 但**不再**把颜色注入 Garb（那会把官方主题页的调色板挤成单色）。
     */
    internal const val NOTE_NO_HOST_PICKER = "宿主 7.4.0 无自定义颜色入口"

    /**
     * **上游 `generateColorArray(primary)` 的原样移植**（`CustomThemePatch.kt:169-186`）：
     * ```
     * colors[0] = primary
     * colors[1] = HSV 亮度 -20%
     * colors[2] = HSV 亮度 +10%
     * colors[3] = 0xFFFFFFFF and colors[1] or 0xB4000000   // 半透明
     * ```
     * 返回 4 个槽位的颜色，按取色器名 `d/e/f/g` 顺序对应。
     */
    internal fun deriveColors(primary: Int): IntArray {
        val out = IntArray(4)
        out[0] = primary
        val (h, s, v) = rgbToHsv(primary)
        out[1] = hsvToRgb(h, s, (v - v * 0.2f).coerceIn(0f, 1f))
        out[2] = hsvToRgb(h, s, (v + v * 0.1f).coerceIn(0f, 1f))
        out[3] = (0xB4 shl 24) or (out[1] and 0xFFFFFF)
        return out
    }

    /**
     * RGB → HSV，纯 Kotlin 实现。
     *
     * 不用 `android.graphics.Color.colorToHSV`：它在 JVM 单测里是桩（返回全 0），
     * 派生公式就无法被验证；自己算一遍语义与平台一致（h 0..360，s/v 0..1）。
     */
    internal fun rgbToHsv(color: Int): Triple<Float, Float, Float> {
        val r = ((color shr 16) and 0xFF) / 255f
        val g = ((color shr 8) and 0xFF) / 255f
        val b = (color and 0xFF) / 255f
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        val d = max - min
        val s = if (max == 0f) 0f else d / max
        val h = when {
            d == 0f -> 0f
            max == r -> 60f * (((g - b) / d) % 6f)
            max == g -> 60f * (((b - r) / d) + 2f)
            else -> 60f * (((r - g) / d) + 4f)
        }
        return Triple(if (h < 0f) h + 360f else h, s, max)
    }

    /** HSV → RGB（h 0..360），与 `Color.HSVToColor` 同语义。 */
    internal fun hsvToRgb(h: Float, s: Float, v: Float): Int {
        val c = v * s
        val x = c * (1 - kotlin.math.abs((h / 60f) % 2 - 1))
        val m = v - c
        val triple = when {
            h < 60f -> Triple(c, x, 0f)
            h < 120f -> Triple(x, c, 0f)
            h < 180f -> Triple(0f, c, x)
            h < 240f -> Triple(0f, x, c)
            h < 300f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        val r = ((triple.first + m) * 255f).roundToInt().coerceIn(0, 255)
        val g = ((triple.second + m) * 255f).roundToInt().coerceIn(0, 255)
        val b = ((triple.third + m) * 255f).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** 取色器名 → 4 色槽位（上游 `ThemeColorPatch` 里 d/e/f/g 对应 GarbThemeColors 的 4 个字段）。 */
    internal fun slotOf(name: String): Int = when (name) {
        "d" -> 0
        "e" -> 1
        "f" -> 2
        "g" -> 3
        else -> 0
    }

    internal fun summary(): String = ThemeColorPolicy.describe(
        enabled = themeColorOn(),
        raw = colorRaw(),
        hostFound = true,
    ) + "（键 roam.custom_theme，写 #RRGGBB）"

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        // ★ 2026-11-09 一次性修复：之前把颜色写进 Garb，宿主那份「当前主题」被改成了这个颜色
        //   并落盘，导致主题颜色页所有色块全变同色、其它主题色点了没反应。
        //   这里做一次清场：清掉自定义色 + 关掉自制主题，让宿主回到自己的默认配色。
        runCatching {
            if (!Prefs.bool(K_RECOVERED2)) {
                Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME, "")
                Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME_ENABLED, false)
                Prefs.putLocal(Prefs.K_ROAM_SKIN, false)
                Prefs.putLocal(ThemeApplyFeature.K_ROAM_THEME_GARB, "")
                Prefs.putLocal(K_RECOVERED2, true)
                Logger.i("roam", "theme_color: recovery-2 done (colors reset to host default)")
            }
        }
        if (!RoamFeature.enabled()) {
            HookRegistry.register(
                F, SITE, ThemeColorPolicy.SIG,
                resolved = true, armed = false,
                reason = "roam master/feature off (gate)",
            )
            return
        }

        val hostClass = runCatching { Class.forName(ThemeColorPolicy.HOST_CLASS, false, cl) }.getOrNull()
        if (hostClass == null) {
            HookRegistry.register(
                F, SITE, ThemeColorPolicy.SIG,
                resolved = false, armed = false,
                reason = "${ThemeColorPolicy.HOST_CLASS} not found",
            )
            Logger.i("roam", HookRegistry.report())
            return
        }

        // ★ 2026-11-09 用户方案：**只把「少女粉」这一项做成可改的**。
        //   实测该页 `theme.a#d(int)` 的取值表：
        //     1 → #FF2D2D2D 主题黑   2 → #FFFF6699 少女粉   3 → #FFF44336 高能红
        //     4 → #FFFFC107 咸蛋黄   5 → #FF8BC34A 早苗绿   6 → #FF2196F3 宝石蓝
        //     7 → #FF9C27B0 罗兰紫
        //   所以只改写 **id == 2** 的那一路：其它行完全不受影响，不会再全表同色。
        var armedCount = 0
        for (name in ThemeColorPolicy.GETTERS) {
            val method = hostClass.declaredMethods.firstOrNull {
                it.name == name && it.parameterCount == 1 && it.returnType == Int::class.javaPrimitiveType
            }
            val sig = "${ThemeColorPolicy.SIG}/$name"
            if (method == null) {
                HookRegistry.register(F, SITE, sig, resolved = false, armed = false, reason = "not found")
                continue
            }
            val slot = slotOf(name)
            val armed = runCatching {
                xp.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, sig))
                    .intercept { chain ->
                        val arg = (chain.getArg(0) as? Int) ?: 0
                        val out = chain.proceed() as? Int ?: 0
                        val key = name + "#" + arg
                        if (seenAdd(key)) {
                            Logger.i("roam", "color_probe " + key + " -> " + String.format("#%08X", out))
                        }
                        // 只覆盖「少女粉」这一槽，且必须用户真的选过颜色
                        if ((arg == ID_PINK || arg == ID_PINK_ALT) && themeColorOn()) {
                            userColor()?.let { return@intercept deriveColors(it)[slot] }
                        }
                        out
                    }
            }.isSuccess
            if (armed) armedCount++
            HookRegistry.register(
                F, SITE, sig, resolved = true, armed = armed,
                reason = if (armed) "改写 id=2（少女粉）→ 自定义色，其余放行" else "hook() rejected",
            )
        }
        // ★ 2026-11-09：只挂「主色捕获」用于显示/诊断，**不改写任何返回值**。
        val primaryGetter = hostClass.declaredMethods.firstOrNull {
            it.name == "a" && it.parameterCount == 1 &&
                it.parameterTypes[0] == android.content.Context::class.java &&
                it.returnType == Int::class.javaPrimitiveType
        }
        if (primaryGetter != null) {
            runCatching {
                xp.hook(primaryGetter)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE + 1, "theme.a#a(Context)"))
                    .intercept { chain ->
                        val out = chain.proceed() as? Int ?: 0
                        runCatching {
                            val hex = String.format("#%08X", out)
                            if (Prefs.string(K_HOST_PRIMARY) != hex) {
                                Prefs.putLocal(K_HOST_PRIMARY, hex)
                                Logger.i("roam", "theme_color: host primary captured")
                            }
                        }
                        // ★ 2026-11-09：这里**只记录、不改写**。
                        //   之前为了让颜色立刻生效改成「返回自定义色」，副作用是
                        //   主题颜色页里每一行的色块都跟着变成同一个颜色
                        //   （用户反馈：改颜色，上面的颜色跟着变）。
                        //   现在颜色只走 Garb 字段（GarbColorOverride），并且主题颜色页不接管 Garb。
                        out
                    }
            }
        }

        Logger.i("roam", ThemeColorPolicy.describe(themeColorOn(), colorRaw(), hostFound = true))
        Logger.i(
            "roam",
            "theme_color: armed " + armedCount + "/" + ThemeColorPolicy.GETTERS.size +
                " (只在「主题颜色」页选过色后改写，未选放行)",
        )
    }
}
