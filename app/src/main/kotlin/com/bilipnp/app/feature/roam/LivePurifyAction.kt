package com.bilipnp.app.feature.roam

import android.app.AlertDialog
import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.dialogThemeOf
import com.bilipnp.app.feature.entry.PrefKit

/**
 * 「净化直播间浮窗」的动作层：宿主（非原生界面）模式下点行弹多选框。
 *
 * 原生 / WebUI 走 `MenuKit.checkListRow` → `checklist:live_purify` 子页，**不走这里**；
 * 本对象只为「宿主 Preference 界面」这条老路径保留一个可用的编辑入口。
 */
internal object LivePurifyAction {

    internal const val MSG_SAVED = "已保存，重进直播间生效"
    internal const val MSG_FAILED = "保存失败：该键未开放，请检查模块配置"

    fun prompt(ctx: Context, onResult: (String) -> Unit) {
        val labels = LivePurifyPolicy.TYPES.map { it.first }.toTypedArray()
        val checked = BooleanArray(LivePurifyPolicy.TYPES.size)
        val picked = LivePurifyPolicy.current()
        LivePurifyPolicy.TYPES.forEachIndexed { i, (_, token) -> checked[i] = token in picked }

        runCatching {
            AlertDialog.Builder(ctx, dialogThemeOf(ctx))
                .setTitle(LivePurifyPolicy.TITLE)
                .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
                .setPositiveButton("保存") { _, _ ->
                    val next = LivePurifyPolicy.TYPES.indices
                        .filter { checked[it] }
                        .map { LivePurifyPolicy.TYPES[it].second }
                        .toSet()
                    val ok = Prefs.putLocal(LivePurifyPolicy.KEY, next.joinToString("\n"))
                    // 勾过就清掉旧的总闸键，避免「新键空 + 旧键 true = 全选」的歧义
                    Prefs.putLocal(Prefs.K_ROAM_PURIFY_LIVE_POPUPS, false)
                    onResult(if (ok) MSG_SAVED else MSG_FAILED)
                }
                .setNegativeButton("取消", null)
                .show()
        }.onFailure {
            onResult("打开多选框失败：当前界面不可用，请重进设置页再试")
        }
    }

    /** 供 `MenuKit` 的勾选子页复用的候选（与 [LivePurifyPolicy.TYPES] 同一份）。 */
    fun candidates(): List<Pair<String, String>> = LivePurifyPolicy.TYPES

    /** 摘要（供宿主模式的行文案）。 */
    fun summary(): String = LivePurifyPolicy.summary(Prefs.tokenSet(LivePurifyPolicy.KEY))
}
