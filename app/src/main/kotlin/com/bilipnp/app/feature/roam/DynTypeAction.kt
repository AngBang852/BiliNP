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
 * 「关注页 → 按类型过滤」的动作层：26 项多选对话框。
 *
 * 上游是 `app.revanced.bilibili.widget.CheckBoxGroupPreference`（`biliroaming_setting_filter_dynamic_by_type.xml`），
 * 本模块用统一的 `AlertDialog#setMultiChoiceItems` 实现 —— 与「按类型过滤（首页）」
 * （[HomeRecommendTypeAction]）、「需要隐藏的项目」同一套写法，交互一致。
 *
 * 口径：**勾选 = 过滤掉**（与上游 `DynListBase` 的 `typeArray.contains(cardType) → remove` 一致）。
 */
internal object DynTypeAction {

    const val MSG_SAVE_FAILED = "保存失败：该键未开放或配置过长"

    /** 弹多选框。 */
    fun prompt(ctx: Context, onResult: (String) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            val host = resolveActivity(ctx)
            if (host == null) {
                Logger.w("roam", "dyn_types: no activity in context chain")
                onResult("打开配置框失败：当前界面不可用")
                return@post
            }
            val picked = DynFilterPolicy.parseTypes(Prefs.string(Prefs.K_ROAM_DYN_TYPES))
            val checked = BooleanArray(DynFilterPolicy.TYPE_VALUES.size) {
                DynFilterPolicy.TYPE_VALUES[it] in picked
            }
            val labels = DynFilterPolicy.TYPE_LABELS.toTypedArray()
            runCatching {
                AlertDialog.Builder(host, dialogThemeOf(host))
                    .setTitle(DynFilterPolicy.TYPE_TITLE)
                    .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                        if (which in checked.indices) checked[which] = isChecked
                    }
                    .setPositiveButton("保存") { _, _ ->
                        val chosen = DynFilterPolicy.TYPE_VALUES
                            .filterIndexed { i, _ -> checked.getOrElse(i) { false } }
                            .toSet()
                        onResult(save(chosen))
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }.onFailure {
                Logger.w("roam", "dyn_types dialog failed: ${it.javaClass.simpleName}")
                onResult("打开配置框失败：" + it.javaClass.simpleName)
            }
        }
    }

    /** 落库：勾中的类型编号写入（空 = 清空 = 不按类型过滤）。 */
    fun save(picked: Set<Int>): String {
        val raw = DynFilterPolicy.serializeTypes(picked)
        if (!Prefs.putLocal(Prefs.K_ROAM_DYN_TYPES, raw)) {
            Logger.w("roam", "dyn_types: Prefs.putLocal rejected")
            return MSG_SAVE_FAILED
        }
        Logger.i("roam", "dyn_types saved=${picked.size} types")
        return if (picked.isEmpty()) "已清空，不再按类型过滤" else "已保存，过滤 ${picked.size} 种类型"
    }

    /** 菜单行摘要：已选几个类型（列出前 3 个名字）。 */
    fun summary(): String {
        val picked = DynFilterPolicy.parseTypes(Prefs.string(Prefs.K_ROAM_DYN_TYPES))
        if (picked.isEmpty()) return ""
        val names = DynFilterPolicy.TYPE_VALUES.filter { it in picked }
            .mapNotNull { DynFilterPolicy.labelOf(it) }
        val head = names.take(3).joinToString("、")
        return if (names.size > 3) "$head 等 ${names.size} 种" else head
    }

    /** 从 Context 链里找 Activity（对话框必须有宿主）。 */
    private fun resolveActivity(ctx: Context): Activity? {
        var c: Context? = ctx
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return c as? Activity
    }
}

/**
 * 「关注页 → 按关键词过滤」的菜单摘要（编辑走通用的 [TextListAction] 多行输入框）。
 */
internal object DynKeywordAction {

    /** 摘要：已配几个关键词（中段省略不便读，只报数量）。 */
    fun summary(): String {
        val n = DynFilterPolicy.parseKeywords(Prefs.string(Prefs.K_ROAM_DYN_KEYWORDS)).size
        return if (n == 0) "" else "已配置 $n 个关键词"
    }
}
