package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf

/**
 * 「多行文本列表」的通用动作层：一个键 = 一段换行分隔的文本。
 *
 * 背景（评审 P1「反向缺口」）：有一批键**运行期确实被读**，但菜单里从来没有任何编辑入口 ——
 * 评论/搜索关键词过滤、动态关键词过滤、热门列表过滤、首页底部标签、空间净化键、
 * 自定义我的页面隐藏标题。用户只能靠手工导入配置文件才能用上，等于功能半装。
 *
 * 这些键的值域都是「`\n` 分隔、条数有限、总长有限」的字符串，形状完全一致，所以只做一个
 * 通用对话框，不每个键写一个 Action。`PrefKit` 里没有输入行（只有 switch/list/nav/cycle/info），
 * 因此走 `infoRowClickable` + 自建对话框，与 [SubtitleStyleAction] / [BottomBarAction] 同一套写法。
 *
 * 判定口径：
 * - 空输入 = **清除**（写空串，回到「不过滤」）；
 * - 行数 / 总长超限在本地先拦，给出确切原因，而不是让 `Prefs` 门禁回一句笼统的失败；
 * - 点「取消」不回调、不写键。
 */
internal object TextListAction {

    const val BUTTON_SAVE = "保存"
    const val BUTTON_CLEAR = "清除"
    const val BUTTON_CANCEL = "取消"

    /** 与 `Prefs.MAX_STRING_LEN` 对齐（那边是 private，这里显式复述并加回归测试守护）。 */
    const val MAX_LEN = 1000

    /** 与 `Prefs.MAX_STRSET_ITEMS` 对齐：换行分隔的条数上限。 */
    const val MAX_LINES = 64

    const val MSG_NO_ACTIVITY = "打开输入框失败：当前界面不可用，请重进设置页再试"
    const val MSG_SAVE_FAILED = "保存失败：该键未开放，请检查模块配置"
    const val MSG_TOO_LONG = "内容太长：上限 $MAX_LEN 个字符"
    const val MSG_TOO_MANY_LINES = "条目太多：上限 $MAX_LINES 行"
    const val MSG_CLEARED = "已清除，该项不再生效"
    const val MSG_SAVED = "已保存"

    /** 逐行去空行、去首尾空白，保留用户书写顺序（规则按顺序生效）。 */
    internal fun normalize(raw: String?): String =
        raw.orEmpty().split('\n').map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")

    internal fun lineCount(raw: String?): Int = normalize(raw).let { if (it.isEmpty()) 0 else it.count { c -> c == '\n' } + 1 }

    /**
     * 校验并写键：空 → 清除；超限 → 只报错；合法 → 写规整值。返回一行人话。
     *
     * 只做**形状**校验（长度/条数），内容语义（关键词 vs 正则）交给各自的 Policy —— 菜单侧
     * 不应该重复实现过滤规则。
     */
    internal fun submit(key: String, raw: String?): String {
        val value = normalize(raw)
        if (value.isEmpty()) {
            return if (Prefs.putLocal(key, "")) MSG_CLEARED else MSG_SAVE_FAILED
        }
        if (value.length > MAX_LEN) return MSG_TOO_LONG
        if (lineCount(value) > MAX_LINES) return MSG_TOO_MANY_LINES
        return if (Prefs.putLocal(key, value)) {
            Logger.i("roam", "text list $key: ${lineCount(value)} 条")
            MSG_SAVED
        } else {
            MSG_SAVE_FAILED
        }
    }

    /** 行摘要：`未设置（点击填写）` 或 `已配置 N 条`，给 `infoRowClickable` 当 subtitle。 */
    internal fun summary(key: String, unit: String = "条"): String {
        val n = lineCount(Prefs.string(key))
        return if (n == 0) "未设置（点击填写）" else "已配置 $n $unit"
    }

    /**
     * 弹多行输入框。三条出口都回调 [onResult]：保存 / 清除 → `submit` 的一行话；
     * 开不出框 → [MSG_NO_ACTIVITY]。点「取消」不回调。
     */
    fun prompt(ctx: Context, key: String, title: String, hint: String, onResult: (String) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            val host = resolveActivity(ctx)
            // ★ 2026-10-17：真机「点了没反应」排查用留痕 —— 只要这行出现，说明回调跑到了、
            //   后面没弹框就一定是 `AlertDialog` 自身的问题（会紧跟 `text_list dialog failed:`）。
            Logger.i("roam", "text_list prompt: key=$key title=$title host=${host?.javaClass?.simpleName ?: "<null>"}")
            if (host == null) {
                Logger.w("roam", "text_list: no activity in context chain")
                onResult(MSG_NO_ACTIVITY)
                return@post
            }
            runCatching {
                val input = EditText(host).apply {
                    this.hint = hint
                    // ★ 与 SubtitleStyleAction 同口径：NO_SUGGESTIONS 属于 inputType 掩码，
                    //   而 IME_FLAG_NO_PERSONALIZED_LEARNING(0x1000000) 在 inputType 的
                    //   0x00ff0000 掩码之外 —— 混进 inputType 等于没写，必须放 imeOptions。
                    inputType = InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                    minLines = 4
                    setText(Prefs.string(key))
                    setSelection(text?.length ?: 0)
                }
                AlertDialog.Builder(host, dialogThemeOf(host))
                    .setTitle(title)
                    .setView(input)
                    .setPositiveButton(BUTTON_SAVE) { _, _ -> onResult(submit(key, input.text?.toString())) }
                    .setNeutralButton(BUTTON_CLEAR) { _, _ -> onResult(submit(key, "")) }
                    .setNegativeButton(BUTTON_CANCEL, null)
                    .show()
            }.onFailure {
                Logger.w("roam", "text_list dialog failed: ${it.javaClass.simpleName}")
                onResult(MSG_NO_ACTIVITY)
            }
        }
    }

    // ---- 逗号分隔模式（用户 2026-10-20：关键词不要一行一个，直接用逗号分隔）----------

    /** 逗号/顿号/换行都当分隔符，去掉空项；写回时统一用英文逗号连接。 */
    internal fun normalizeCsv(raw: String?): String =
        raw.orEmpty()
            .split(',', '，', '、', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(",")

    internal fun itemCountCsv(raw: String?): Int {
        val n = normalizeCsv(raw)
        return if (n.isEmpty()) 0 else n.count { it == ',' } + 1
    }

    /** 摘要（逗号模式）：`未设置（点击填写）` / `已配置 N 个`。 */
    internal fun summaryCsv(key: String, unit: String = "个"): String {
        val n = itemCountCsv(Prefs.string(key))
        return if (n == 0) "未设置（点击填写）" else "已配置 $n $unit"
    }

    /** 校验并写键（逗号模式）：空 = 清除；超长/超条数只报错。 */
    internal fun submitCsv(key: String, raw: String?): String {
        val value = normalizeCsv(raw)
        if (value.isEmpty()) {
            return if (Prefs.putLocal(key, "")) MSG_CLEARED else MSG_SAVE_FAILED
        }
        if (value.length > MAX_LEN) return MSG_TOO_LONG
        if (itemCountCsv(value) > MAX_LINES) return MSG_TOO_MANY_LINES
        return if (Prefs.putLocal(key, value)) {
            Logger.i("roam", "text list(csv) $key: ${itemCountCsv(value)} 项")
            MSG_SAVED
        } else {
            MSG_SAVE_FAILED
        }
    }

    /**
     * 弹**单行**输入框（逗号分隔），与多行版的三出口一致：保存 / 清除 / 取消。
     *
     * 用户要求：关键词直接用逗号分隔就行，中英文逗号都行 —— 所以这里只给一个输入框、
     * 显示时把已有值统一成"逗号分隔"的形式，省得用户还要数行。
     */
    fun promptCsv(ctx: Context, key: String, title: String, hint: String, onResult: (String) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            val host = resolveActivity(ctx)
            Logger.i("roam", "text_list(csv) prompt: key=$key host=${host?.javaClass?.simpleName ?: "<null>"}")
            if (host == null) {
                Logger.w("roam", "text_list(csv): no activity in context chain")
                onResult(MSG_NO_ACTIVITY)
                return@post
            }
            runCatching {
                val current = Prefs.string(key).split(',', '，', '、', '\n')
                    .map { it.trim() }.filter { it.isNotEmpty() }.joinToString("，")
                val input = EditText(host).apply {
                    this.hint = hint
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                    setSingleLine(true)
                    setText(current)
                    setSelection(text?.length ?: 0)
                }
                AlertDialog.Builder(host, dialogThemeOf(host))
                    .setTitle(title)
                    .setView(input)
                    .setPositiveButton(BUTTON_SAVE) { _, _ -> onResult(submitCsv(key, input.text?.toString())) }
                    .setNeutralButton(BUTTON_CLEAR) { _, _ -> onResult(submitCsv(key, "")) }
                    .setNegativeButton(BUTTON_CANCEL, null)
                    .show()
            }.onFailure {
                Logger.w("roam", "text_list(csv) dialog failed: ${it.javaClass.simpleName}")
                onResult(MSG_NO_ACTIVITY)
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
