package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf

/**
 * 「屏蔽分区」的勾选弹窗（勾选 = 屏蔽）。
 *
 * 候选来自 [HomeTaxonomy.list]（运行期攒出来的分区名）；一个都没攒到时给一句
 * 「先刷一次首页」，不弹空列表。
 */
internal object HomeTaxonomyAction {

    const val MSG_EMPTY = "分区名单为空：先刷一次首页，再回来勾选"
    const val MSG_SAVE_FAILED = "保存失败：该键未开放或配置过长"
    const val MSG_SAVED = "已保存，下拉刷新首页后生效"

    fun promptCategories(ctx: Context, onResult: (String) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            val host = resolveActivity(ctx)
            if (host == null) {
                Logger.w("roam", "home_categories: no activity in context chain")
                onResult("打开配置框失败：当前界面不可用")
                return@post
            }
            val all = HomeTaxonomy.candidates()
            if (all.isEmpty()) {
                onResult(MSG_EMPTY)
                return@post
            }
            val selected = HomeTaxonomy.selected()
            val labels = all.toTypedArray()
            val checked = BooleanArray(all.size) { all[it] in selected }
            runCatching {
                AlertDialog.Builder(host, dialogThemeOf(host))
                    .setTitle("屏蔽分区（勾选）")
                    .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                        if (which in checked.indices) checked[which] = isChecked
                    }
                    .setPositiveButton("保存") { _, _ ->
                        val chosen = all.filterIndexed { i, _ -> checked.getOrElse(i) { false } }
                        onResult(
                            if (HomeTaxonomy.saveSelected(chosen)) MSG_SAVED else MSG_SAVE_FAILED,
                        )
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }.onFailure {
                Logger.w("roam", "home_categories dialog failed: ${it.javaClass.simpleName}")
                onResult("打开配置框失败：" + it.javaClass.simpleName)
            }
        }
    }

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
