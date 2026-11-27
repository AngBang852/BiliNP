package com.bilipnp.app.feature.roam

import android.app.AlertDialog
import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.dialogThemeOf
import com.bilipnp.app.feature.adblock.SearchTypeFilter

/**
 * 「按类型净化搜索结果」的动作层：宿主（非原生界面）模式下点行弹多选框。
 *
 * 原生 / WebUI 走 `MenuKit.checkListRow` → `checklist:search_types` 子页，**不走这里**。
 * 2026-10-31 用户：「按类型净化搜索结果应为勾选不为开关」。
 */
internal object SearchTypeAction {

    internal const val MSG_SAVED = "已保存，重进搜索页生效"
    internal const val MSG_FAILED = "保存失败：该键未开放，请检查模块配置"

    fun prompt(ctx: Context, onResult: (String) -> Unit) {
        val labels = SearchTypeFilter.TYPES.map { it.first }.toTypedArray()
        val picked = Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_TYPES)
        val checked = BooleanArray(SearchTypeFilter.TYPES.size) {
            SearchTypeFilter.TYPES[it].second in picked
        }

        runCatching {
            AlertDialog.Builder(ctx, dialogThemeOf(ctx))
                .setTitle("按类型净化搜索结果")
                .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
                .setPositiveButton("保存") { _, _ ->
                    val next = SearchTypeFilter.TYPES.indices
                        .filter { checked[it] }
                        .map { SearchTypeFilter.TYPES[it].second }
                        .toSet()
                    val ok = Prefs.putTokenSet(Prefs.K_ADBLOCK_SEARCH_TYPES, next)
                    onResult(if (ok) MSG_SAVED else MSG_FAILED)
                }
                .setNegativeButton("取消", null)
                .show()
        }.onFailure {
            onResult("打开多选框失败：当前界面不可用，请重进设置页再试")
        }
    }
}
