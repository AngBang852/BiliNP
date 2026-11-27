package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf

/**
 * 「需要隐藏的顶部标签」的动作层：固定 7 项多选对话框（对应上游 `customize_home_tab` 的
 * `CheckBoxGroupPreference`），勾中的写进 [Prefs.K_ROAM_HIDE_TOP_TABS]。
 *
 * 与 [BottomBarAction] 的差别：底栏的候选是**运行期捕获**的（每个版本/每个账号都不同），
 * 顶部标签是**固定 7 类**（上游写死的 entries/values），所以这里不需要捕获、永远可点。
 */
internal object HomeTabAction {

    /** 弹 7 项多选；[onResult] 拿到给用户看的一行话。 */
    fun prompt(ctx: Context, onResult: (String) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            val host = resolveActivity(ctx)
            if (host == null) {
                Logger.w("roam", "hide_top_tabs: no activity in context chain")
                onResult(HomeTabPolicy.MSG_DIALOG_FAILED + "当前界面不可用")
                return@post
            }
            val hidden = HomeTabPolicy.parse(Prefs.string(HomeTabPolicy.KEY))
            val checked = BooleanArray(HomeTabPolicy.VALUES.size) {
                HomeTabPolicy.VALUES[it].toString() in hidden
            }
            runCatching {
                AlertDialog.Builder(host, dialogThemeOf(host))
                    .setTitle(HomeTabPolicy.TITLE)
                    .setMultiChoiceItems(HomeTabPolicy.LABELS, checked) { _, which, isChecked ->
                        if (which in checked.indices) checked[which] = isChecked
                    }
                    .setPositiveButton("保存") { _, _ -> onResult(save(checked)) }
                    .setNegativeButton("取消", null)
                    .show()
            }.onFailure {
                Logger.w("roam", "hide_top_tabs dialog failed: ${it.javaClass.simpleName}")
                onResult(HomeTabPolicy.MSG_DIALOG_FAILED + it.javaClass.simpleName)
            }
        }
    }

    /**
     * 勾选结果落地：全勾等于把顶部标签清空，直接拒绝（上游设置页文案也是「请勿全部选择」）。
     * 全不勾 = 全部显示（写空串，不是写 7 个值）。
     */
    fun save(checked: BooleanArray): String {
        val chosen = HomeTabPolicy.VALUES.filterIndexed { index, _ -> checked.getOrElse(index) { false } }
            .map { it.toString() }
        if (chosen.size >= HomeTabPolicy.VALUES.size) return HomeTabPolicy.MSG_KEEP_ONE
        val raw = HomeTabPolicy.serialize(chosen)
        if (!Prefs.putLocal(HomeTabPolicy.KEY, raw)) {
            Logger.w("roam", "hide_top_tabs: Prefs.putLocal rejected")
            return HomeTabPolicy.MSG_SAVE_FAILED
        }
        Logger.i("roam", HomeTabPolicy.describe(raw))
        return HomeTabPolicy.MSG_SAVED
    }

    /** 沿 `ContextWrapper` 链找 Activity（与 [BottomBarAction] 同一套做法）。 */
    private fun resolveActivity(ctx: Context?): Activity? {
        var c = ctx
        var guard = 0
        while (c != null && guard++ < 8) {
            if (c is Activity) return c
            c = (c as? ContextWrapper)?.baseContext
        }
        return null
    }
}
