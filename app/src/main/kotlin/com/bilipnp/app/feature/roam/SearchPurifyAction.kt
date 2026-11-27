package com.bilipnp.app.feature.roam

import android.app.AlertDialog
import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.dialogThemeOf
import com.bilipnp.app.feature.adblock.SearchPurifyPage

/**
 * 「净化搜索页面」的动作层：宿主（非原生界面）模式下点行弹多选框。
 *
 * 原生 / WebUI 走 `MenuKit.checkListRow` → `checklist:search_purify` 子页，**不走这里**。
 * 2026-10-31 用户：「净化搜索页面……应为勾选不为开关」。
 */
internal object SearchPurifyAction {

    internal const val MSG_SAVED = "已保存，重进搜索页生效"
    internal const val MSG_FAILED = "保存失败：该键未开放，请检查模块配置"

    fun prompt(ctx: Context, onResult: (String) -> Unit) {
        val labels = SearchPurifyPage.TYPES.map { it.first }.toTypedArray()
        val picked = Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES)
        val checked = BooleanArray(SearchPurifyPage.TYPES.size) {
            SearchPurifyPage.TYPES[it].second in picked
        }

        runCatching {
            AlertDialog.Builder(ctx, dialogThemeOf(ctx))
                .setTitle("净化搜索页面")
                .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
                .setPositiveButton("保存") { _, _ ->
                    val next = SearchPurifyPage.TYPES.indices
                        .filter { checked[it] }
                        .map { SearchPurifyPage.TYPES[it].second }
                        .toSet()
                    val ok = Prefs.putTokenSet(Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES, next)
                    onResult(if (ok) MSG_SAVED else MSG_FAILED)
                }
                .setNegativeButton("取消", null)
                .show()
        }.onFailure {
            onResult("打开多选框失败：当前界面不可用，请重进设置页再试")
        }
    }
}
