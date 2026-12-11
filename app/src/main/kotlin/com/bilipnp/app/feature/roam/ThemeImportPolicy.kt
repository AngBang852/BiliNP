package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs

/**
 * 「导入自制主题配置」的纯逻辑层（2026-11-05 按上游 `MiscFragment#onSkinClick` 重做）。
 *
 * ## 上游口径（`_upstream/brx_src/.../settings/fragments/MiscFragment.kt:115-160`）
 *
 * ```kotlin
 * private fun onSkinClick() {
 *     val view = EditText(context); view.setText(Settings.SkinJson())
 *     AlertDialog.Builder(context)
 *         .setView(wrapper)
 *         .setTitle(Utils.getString("biliroaming_skin_json_pref_title"))   // 导入自制主题配置
 *         .setPositiveButton(android.R.string.ok, null)                    // 确定
 *         .setNegativeButton(Utils.getString("biliroaming_skin_get"), null) // 获取（跳模板仓库）
 *         .setNeutralButton(Utils.getString("biliroaming_skin_import_from_file"), null) // 从 json 文件导入
 *     // 确定：text.runCatchingOrNull { toJSONObject() } == null → "请填入有效的json格式主题"
 *     //       否则 Settings.SkinJson.save(text) 然后 changeThemeState(true) → Themes.applyCustomTheme
 * }
 * ```
 *
 * 三个关键点，与上一版（我自创 `{"accent":...}` 格式）完全不同：
 * 1. 存的是**整份皮肤 JSON 原文**（`skin_json` 键），不做字段级改写；
 * 2. 校验只有一条：**能不能 `toJSONObject()`**；不合法就提示「请填入有效的json格式主题」；
 * 3. 生效走 `Themes.applyCustomTheme`（读 `user_equip` / `load_equip` 下发 garb 皮肤），
 *    并且依赖 `skin`（启用自制主题）这个开关。
 *
 * 本模块对应：`roam.theme_json` 存原文，`roam.skin` 是「启用自制主题」开关。
 */
internal object ThemeImportPolicy {

    const val DIALOG_TITLE = "导入自制主题配置"
    const val HINT = "{\"user_equip\":{\"id\":123,\"name\":\"本地装扮\"}}"
    const val BUTTON_OK = "确定"
    const val BUTTON_CANCEL = "取消"
    const val BUTTON_GET = "获取"
    const val BUTTON_FILE = "从 json 文件导入"

    /** 上游文案：`biliroaming_skin_invalid` = 请填入有效的json格式主题。 */
    const val MSG_INVALID = "请填入有效的 json 格式主题"
    const val MSG_EMPTY = "内容为空：请粘贴主题 json"
    const val MSG_OK = "已保存主题配置"

    internal data class Result(
        val ok: Boolean,
        val name: String = "",
        val id: Long = -1L,
        val message: String = "",
    )

    /** 只做上游那一条校验：是不是合法 JSON 对象（不挑字段）。 */
    fun parse(text: String?): Result {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return Result(false, message = MSG_EMPTY)
        val obj = runCatching { org.json.JSONObject(raw) }.getOrNull()
            ?: return Result(false, message = MSG_INVALID)
        // 上游 Themes.customThemeId()：有 user_equip 就取里面的 id，否则取顶层 id
        val target = obj.optJSONObject("user_equip") ?: obj
        val id = target.optLong("id", -1L)
        val name = target.optString("name", target.optString("colorName", "")).trim()
        return Result(ok = true, name = name, id = id, message = MSG_OK)
    }

    /**
     * 保存 + 入库（**不再在菜单上回显任何数据**，切换统一去「我的主题」）。
     *
     * 2026-11-08 用户：「导入自制主题还显示已导入什么干什么？点了弹出来的对话框里还显示数据干什么，
     * 现在这个导入应该只起导入作用，导入后不显示任何数据，切换也是在我的主题里切换。」
     */
    fun apply(text: String?): String {
        val raw = text?.trim().orEmpty()
        val r = parse(raw)
        if (!r.ok) return r.message
        val normalized = ThemeLibrary.normalize(raw) ?: raw
        ThemeLibrary.save(normalized, r.name.ifEmpty { "导入的主题" })
        Prefs.putLocal(Prefs.K_ROAM_THEME_JSON, normalized)
        Prefs.putLocal(Prefs.K_ROAM_SKIN, true)
        return "已导入，可在「本地装扮」里切换"
    }

    /** 菜单行摘要：固定文案，不显示任何已导入内容。 */
    fun summary(): String = "粘贴或选文件导入，导入后到「本地装扮」里切换"
}
