package com.bilipnp.app.feature.roam

import android.app.AlertDialog
import android.content.Context
import com.bilipnp.app.core.util.dialogThemeOf

/**
 * 「需要屏蔽的元素」的动作层：宿主（非原生界面）模式下点行弹多选框。
 *
 * 原生 / WebUI 走 `MenuKit.checkListRow` → `checklist:space_elements` 子页，**不走这里**。
 */
internal object SpaceHideAction {

    internal const val MSG_SAVED = "已保存，重进用户空间页生效"
    internal const val MSG_FAILED = "保存失败：该键未开放，请检查模块配置"

    fun prompt(ctx: Context, onResult: (String) -> Unit) {
        val labels = SpaceHidePolicy.TYPES.map { it.first }.toTypedArray()
        val picked = SpaceHidePolicy.current()
        val checked = BooleanArray(SpaceHidePolicy.TYPES.size) { SpaceHidePolicy.TYPES[it].second in picked }

        runCatching {
            AlertDialog.Builder(ctx, dialogThemeOf(ctx))
                .setTitle("需要屏蔽的元素")
                .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
                .setPositiveButton("保存") { _, _ ->
                    val next = SpaceHidePolicy.TYPES.indices
                        .filter { checked[it] }
                        .map { SpaceHidePolicy.TYPES[it].second }
                    onResult(if (SpaceHidePolicy.save(next)) MSG_SAVED else MSG_FAILED)
                }
                .setNegativeButton("取消", null)
                .show()
        }.onFailure {
            onResult("打开多选框失败：当前界面不可用，请重进设置页再试")
        }
    }
}
