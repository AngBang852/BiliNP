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
 * 「按类型过滤」的动作层：16 项多选（上游 `customize_home_recommend` 的 `CheckBoxGroupPreference`）。
 *
 * 口径与底栏/顶部标签一致：**勾选 = 隐藏**，默认全不勾 = 不过滤。
 * 值写进 [HomeFilterConfig.KEY_TYPES]（`roam.home.types`，换行分隔的上游 value）。
 */
internal object HomeRecommendTypeAction {

    const val MSG_SAVE_FAILED = "保存失败：该键未开放或配置过长"

    fun prompt(ctx: Context, onResult: (String) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            val host = resolveActivity(ctx)
            if (host == null) {
                Logger.w("roam", "home_types: no activity in context chain")
                onResult("打开配置框失败：当前界面不可用")
                return@post
            }
            val selected = HomeRecommendTypePolicy.parse(Prefs.string(HomeRecommendTypePolicy.KEY))
            val checked = BooleanArray(HomeRecommendTypePolicy.VALUES.size) {
                HomeRecommendTypePolicy.VALUES[it].toString() in selected
            }
            // 与上游一致：有行内说明的项在标签后用括号补上（例如「通知（追番更新、活动提示）」）。
            val labels = HomeRecommendTypePolicy.VALUES.indices.map { i ->
                val label = HomeRecommendTypePolicy.LABELS[i].toString()
                val hint = HomeRecommendTypePolicy.SUMMARIES.getOrNull(i).orEmpty()
                if (hint.isEmpty()) label else "$label（$hint）"
            }.toTypedArray()
            runCatching {
                AlertDialog.Builder(host, dialogThemeOf(host))
                    .setTitle(HomeRecommendTypePolicy.TITLE)
                    .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                        if (which in checked.indices) checked[which] = isChecked
                    }
                    .setPositiveButton("保存") { _, _ -> onResult(save(checked)) }
                    .setNegativeButton("取消", null)
                    .show()
            }.onFailure {
                Logger.w("roam", "home_types dialog failed: ${it.javaClass.simpleName}")
                onResult("打开配置框失败：" + it.javaClass.simpleName)
            }
        }
    }

    /**
     * 落库：勾中的 value 原样写入（空 = 清空 = 不过滤）。
     *
     * 不设「至少留一项」的限制 —— 类型过滤全勾最多是把首页清空，用户自己看得到，
     * 而上游同样不拦（与底栏必须留一项不同：那种情况会让导航消失）。
     */
    fun save(checked: BooleanArray): String {
        val chosen = HomeRecommendTypePolicy.VALUES
            .filterIndexed { i, _ -> checked.getOrElse(i) { false } }
            .map { it.toString() }
            .toSet()
        val raw = HomeRecommendTypePolicy.serialize(chosen)
        if (!Prefs.putLocal(HomeRecommendTypePolicy.KEY, raw)) {
            Logger.w("roam", "home_types: Prefs.putLocal rejected")
            return MSG_SAVE_FAILED
        }
        // 勾选即启用：顺手把旧隐藏开关写 true，避免历史 false 残留再次阻断。
        Prefs.putLocal(HomeFilterConfig.KEY_TYPES_ENABLED, chosen.isNotEmpty())
        Logger.i("roam", HomeRecommendTypePolicy.describe(raw))
        return "已保存：重启或下拉刷新首页后生效"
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
