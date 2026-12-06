package com.bilipnp.app.feature.roam

import org.json.JSONObject

/**
 * **主题缩略图解析**（2026-12-06）。
 *
 * 事故：用户「本地装扮库里应用皮肤后，我的主题里的皮肤列表里出现只有编号没有缩略图的条目」。
 *
 * 根因是「存进去的 JSON 有两种形态」，而取图只认了其中一种：
 * ```
 * ① user_equip 形态（仓库/爬取/导入）：{"user_equip":{name, properties:{image_preview,…}}}
 * ② Garb 形态（装扮库「应用」后回存）：{name, headBgPath, headMineBgPath, sideBgPath, …}
 * ```
 * `BeautySubMenus.skinThumbOf` 只按 ① 找 `properties`，遇到 ② 直接返回空串 →
 * 列表里那一行只剩标题；而 ② 存进去时名字又传的是空串，于是标题退化成
 * `装扮#63784` 这种纯编号。
 *
 * 这里把「从任意形态的主题 JSON 里取一张能当缩略图的图」收敛成一个函数，
 * 入库时算一次存进 `ThemeLibrary.Item.thumb`，列表渲染直接读，不再每次重算。
 */
internal object ThemeThumb {

    /** Garb 形态里的图字段（顺序 = 视觉重要性：空间头图 > 我的页头图 > 侧栏 > 底栏）。 */
    private val GARB_KEYS = arrayOf(
        "headBgPath", "headMineBgPath", "headMineSquaredBgPath",
        "sideBgPath", "sideBottomBgPath", "tailBgPath",
    )

    /**
     * 从一份主题 JSON 里取缩略图 URL。
     *
     * @return http(s) / file:// / data: 地址；真的没有图时返回空串
     */
    fun of(json: String): String {
        if (json.isBlank()) return ""
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return ""
        val eq = root.optJSONObject("user_equip") ?: root

        // ① properties 形态：走装扮详情同一套取图口径
        val props = eq.optJSONObject("properties") ?: eq.optJSONObject("data")
        if (props != null) {
            val url = runCatching { GarbImageKeys.cover("skin", props) }.getOrDefault("")
            if (url.isNotBlank()) return url
        }

        // ② Garb 形态：直接读已经落好的资源路径
        for (k in GARB_KEYS) {
            val v = eq.optString(k).trim()
            if (usable(v)) return GarbImageKeys.normalize(v)
        }
        return ""
    }

    /** 只接受真正能加载的地址（http/file/data），排除空串与相对路径。 */
    private fun usable(v: String): Boolean {
        if (v.length < 8) return false
        return v.startsWith("http") || v.startsWith("file://") || v.startsWith("data:image")
    }
}
