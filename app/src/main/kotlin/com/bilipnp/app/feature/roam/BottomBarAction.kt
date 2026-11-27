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
 * 「需要隐藏的底栏项目」的动作层 —— **勾选 = 隐藏**，默认一个都不勾 = 全部显示。
 *
 * ## 语义统一（2026-10-19 用户定案）
 *
 * 用户原话：「怎么又和需要展示的底栏项目语义相反了？算了统一语义吧，都做成勾选隐藏好吧。
 * 另外默认情况下就是没有设置的情况下就是都不勾选都显示。」
 *
 * 于是底栏对齐顶部标签（[HomeTabAction]）的口径：
 * - 勾中 = 隐藏该项；不勾 = 显示；
 * - 配置默认空 ⇒ 全都不勾 ⇒ 全部显示；
 * - 全勾 = 把底栏清空 ⇒ 拒绝保存（[BottomBarPolicy.MSG_KEEP_ONE]）。
 *
 * 存储仍是 `roam.hide_bottom_items`（隐藏集），勾选项**原样写入**，UI 层不再取反；
 * 运行期过滤与 `roam.drawer` 直接吃这份集合。
 *
 * ## 旧键迁移（不留暗坑）
 *
 * 旧键 `adblock.home.tabs` 仍被 `JsonHookFeature.purifyHomeTabs` 消费但没有 UI 入口了：
 * - 打开对话框时，勾选状态 = 「在 `roam.hide_bottom_items` 里 **或** 在 `adblock.home.tabs` 里」；
 * - 保存时把两份并集里的「当前存在的项」写进 `roam.hide_bottom_items`，并把旧键写空
 *   （一次迁移，之后单一来源）。
 */
internal object BottomBarAction {

    /** 写入被 Prefs 门禁拒掉时的文案（与 [CustomLinkAction.MSG_SAVE_FAILED] 同一类问题）。 */
    const val MSG_SAVE_FAILED = "保存失败：该键未开放或配置过长"

    /**
     * 弹多选对话框（勾选 = 隐藏）。
     *
     * 候选来源见 [BottomBarFeature.candidates]：运行期捕获 → 宿主 tab 缓存文件 → 空
     * （空时给明确提示，不会「点了没反应」）。
     */
    fun promptHide(ctx: Context, onResult: (String) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            val host = resolveActivity(ctx)
            if (host == null) {
                Logger.w("roam", "hide_bottom: no activity in context chain")
                onResult(BottomBarPolicy.MSG_DIALOG_FAILED + "当前界面不可用")
                return@post
            }
            val entries = BottomBarFeature.candidates(ctx)
            if (entries.isEmpty()) {
                Logger.w("roam", "hide_bottom: no candidates (capture empty, host tab cache unusable)")
                onResult(BottomBarPolicy.MSG_NO_CAPTURE)
                return@post
            }

            // 旧键并进来一起算：设过 adblock.home.tabs 的用户看到的勾选状态必须与真实底栏一致。
            val hidden = BottomBarPolicy.parseHidden(BottomBarFeature.hiddenRaw()) +
                BottomBarPolicy.parseHidden(Prefs.string(Prefs.K_ADBLOCK_HOME_TABS))
            val labels = entries
                .map { if (it.name.isNotEmpty()) "${it.name}（${it.id}）" else it.id }
                .toTypedArray()
            val checked = BooleanArray(entries.size) { BottomBarPolicy.isHidden(entries[it], hidden) }

            runCatching {
                AlertDialog.Builder(host, dialogThemeOf(host))
                    .setTitle(BottomBarPolicy.TITLE_HIDE)
                    .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                        if (which in checked.indices) checked[which] = isChecked
                    }
                    .setPositiveButton(BottomBarPolicy.BUTTON_OK) { _, _ ->
                        onResult(saveHide(checked, entries))
                    }
                    .setNegativeButton(BottomBarPolicy.BUTTON_CANCEL, null)
                    .show()
            }.onFailure {
                Logger.w("roam", "hide_bottom dialog failed: ${it.javaClass.simpleName}")
                onResult(BottomBarPolicy.MSG_DIALOG_FAILED + it.javaClass.simpleName)
            }
        }
    }

    /**
     * 勾选结果落地：[checked] 与 [entries] 等长，**勾中 = 隐藏**。
     *
     * - 一个都不勾 ⇒ 写空串并关掉开关（= 恢复「全部显示」，这是默认状态）；
     * - 全勾 ⇒ 拒绝（底栏会空，首页无法导航）；
     * - 顺带清空旧键 `adblock.home.tabs`（迁移，见类注释）。
     */
    fun saveHide(checked: BooleanArray, entries: List<BottomBarPolicy.BottomEntry>): String {
        if (entries.isEmpty()) return BottomBarPolicy.MSG_NO_CAPTURE
        val chosen = entries.filterIndexed { index, _ -> checked.getOrElse(index) { false } }
        if (chosen.size >= entries.size) return BottomBarPolicy.MSG_KEEP_ONE

        val values = chosen.map { if (it.id.isNotEmpty()) it.id else it.name }
        val raw = BottomBarPolicy.serialize(values)
        if (!Prefs.putLocal(Prefs.K_ROAM_HIDE_BOTTOM_ITEMS, raw)) {
            Logger.w("roam", "hide_bottom: Prefs.putLocal rejected items")
            return MSG_SAVE_FAILED
        }
        if (!Prefs.putLocal(Prefs.K_ROAM_HIDE_BOTTOM_ENABLED, chosen.isNotEmpty())) {
            Logger.w("roam", "hide_bottom: Prefs.putLocal rejected enabled flag")
            return MSG_SAVE_FAILED
        }
        // 迁移：旧键从此不再有 UI，留着只会造成「设置页全勾上却仍少项」的幽灵状态。
        if (Prefs.string(Prefs.K_ADBLOCK_HOME_TABS).isNotEmpty()) {
            if (Prefs.putLocal(Prefs.K_ADBLOCK_HOME_TABS, "")) {
                Logger.i("roam", "hide_bottom: migrated legacy key adblock.home.tabs into roam.hide_bottom_items")
            } else {
                Logger.w("roam", "hide_bottom: legacy key adblock.home.tabs not cleared (write rejected)")
            }
        }
        Logger.i(
            "roam",
            BottomBarPolicy.describe(entries.size, chosen.size, entries.size - chosen.size),
        )
        return BottomBarPolicy.MSG_SAVED
    }

    /** 沿 `ContextWrapper` 链找 Activity（与 [HomeTabAction] 同一套做法）。 */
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
