package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import org.json.JSONArray
import org.json.JSONObject

/**
 * **自定义主题色 → 注入 Garb 颜色**（2026-11-09 修正）。
 *
 * 之前 `ThemeColorFeature` 钩的是 `tv.danmaku.bili.ui.theme.a#d/e/f/g`，dex 求证后
 * 发现这四个 getter **只被 `ThemeStoreActivity$h.bind` 与 `theme.b.a/b` 调用** ——
 * 也就是只影响「主题商店」那一页的取色，**根本不参与全局主题色**，所以用户看到的是
 * 「开关开了没反应」。
 *
 * 真正驱动全局配色的是 **Garb 的颜色字段**（`fontColor` / `sideBgColor` / `tailColor` /
 * `btnBgStartColor` …），而 Garb 我们已经整份接管（五层钩子）。所以正确的做法是：
 * 在把 Garb 交给宿主之前，**按用户选的颜色重写这些字段**。
 *
 * 派生规则沿用上游 `generateColorArray`：主色 / 亮度 -20% / 亮度 +10% / 半透明。
 */
internal object GarbColorOverride {

    private const val TAG = "roam"

    /**
     * **恒等**（2026-11-09 第二次撤回）。
     *
     * 实测结论：只要往 Garb 里写颜色，宿主就把这份 Garb 当成「当前主题」应用下去，
     * 于是主题颜色页里**所有色块都变成这个颜色**，其它主题色点了也无效
     * （用户：「其他颜色显示的颜色和自定义颜色一样了，其他颜色选了不生效了」）。
     *
     * 所以这里不再改任何颜色字段；自定义颜色的「上色」改由别的层负责。
     */
    fun apply(rawJson: String): String = rawJson

    /**
     * **对比度兜底**（2026-11-09 用户：「设置顶部栏和返回按钮不可见」）。
     *
     * 第三方主题的配色经常把「顶栏背景」和「顶栏文字/图标」设成同一个色，
     * 结果进设置页时顶部栏和返回箭头都看不见。
     *
     * 这里只做一件事：把 `fontColor`（顶栏文字/图标色）调整到与 `sideBgColor`
     * （顶栏背景）有足够反差 —— 背景亮就给深字，背景暗就给白字。
     * 主题原本配色反差够大时**一个字节都不改**。
     */
    /**
     * 恒等（2026-11-09 收回）。
     *
     * 用户追问「设置页顶栏原本应该是什么颜色」——说明对比度兜底把**原本正确的顶栏配色**
     * 改坏了。结论：模块不再碰任何颜色字段，顶栏恢复主题自带配色。
     */
    fun ensureContrast(rawJson: String): String = rawJson

    /** 旧实现留档（不再调用）。 */
    private fun ensureContrastLegacy(rawJson: String): String {
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return rawJson
        val bg = obj.optInt("sideBgColor", 0)
        val fg = obj.optInt("fontColor", 0)
        if (bg == 0 && fg == 0) return rawJson          // 没设颜色，不动
        val bgLum = luminance(bg)
        val fgLum = luminance(fg)
        if (kotlin.math.abs(bgLum - fgLum) >= 0.35) return rawJson   // 反差够，不动
        val fixed = if (bgLum > 0.55) 0xFF1E1E1E.toInt() else 0xFFFFFFFF.toInt()
        runCatching {
            obj.put("fontColor", fixed)
            obj.put("mainFontColor", fixed)
        }
        Logger.i(TAG, "contrast guard: fg forced to " + Integer.toHexString(fixed))
        return obj.toString()
    }

    /** 相对亮度（0..1）。 */
    private fun luminance(argb: Int): Double {
        val r = ((argb shr 16) and 0xFF) / 255.0
        val g = ((argb shr 8) and 0xFF) / 255.0
        val b = (argb and 0xFF) / 255.0
        fun lin(c: Double) = if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)
    }

    /** 供「我的主题」等处判断是否正在覆盖。 */
    fun active(): Boolean = ThemeColorFeature.themeColorOn() && ThemeColorFeature.effectiveColor() != null

    // ---- 本地装扮库搜索词 / 仓库名字缓存（子页用）----------------------------

    const val K_SKINLIB_QUERY = "roam.skinlib_query"
    const val K_REPO_NAMES = "roam.repo_names"

    fun repoNames(): List<String> {
        val raw = Prefs.string(K_REPO_NAMES)
        if (raw.isBlank()) return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "")
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    fun saveRepoNames(names: List<String>) {
        val arr = JSONArray()
        names.forEach { arr.put(it) }
        Prefs.putLocal(K_REPO_NAMES, arr.toString())
    }
}
