package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf

/**
 * 「开启自定义链接」的**动作层**（对齐上游 `F5` case2 的交互）：
 * 点一下 → 输入 `bilibili://` 链接 → 校验 → 存进配置 → 立刻 `ACTION_VIEW` 打开。
 *
 * 这是**设置页动作**、不是装钩功能 —— 理由见 [CustomLinkPolicy] 文件头
 * （上游全仓 `"custom_link"` 只有 4 处命中，没有任何运行期读取点）。
 * 因此本文件里没有一行是给宿主装钩的：它只用到宿主进程里已经可用的 framework 类。
 */
internal object CustomLinkAction {

    const val TITLE = "自定义链接"

    /** 上游失败提示原文（`C0232kc.e(12, "格式不正确")`）见 [CustomLinkPolicy.MSG_BAD_SCHEME]。 */
    const val BUTTON_OPEN = "打开"
    const val BUTTON_CANCEL = "取消"
    const val MSG_OPENED = "已打开："
    const val MSG_NO_HANDLER = "没有应用能处理该链接"
    const val MSG_DIALOG_FAILED = "打开输入框失败："

    /** F9：`ctx.resources.getIdentifier` 与弹框都需要一个真 Activity；拿不到时给一句人话，而不是 `BadTokenException`。 */
    const val MSG_NO_ACTIVITY = "打开输入框失败：当前界面不可用，请重进设置页再试"

    /** F10：写入被 Prefs 白名单/长度门禁拒掉时的独立文案（不能再说「已打开」）。 */
    const val MSG_SAVE_FAILED = "保存配置失败：该键未开放或链接过长（上限 ${CustomLinkPolicy.MAX_LENGTH} 字符）"

    /**
     * 弹输入框并处理结果；[onResult] 拿到的是**给用户看的一行话**（由调用方决定 toast 还是别的方式）。
     */
    fun prompt(ctx: Context, onResult: (String) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            // F9：调用方给的多半是 Preference 的 `getContext()`（可能是 ContextThemeWrapper/Application），
            // 直接拿它弹 AlertDialog 会 BadTokenException；先沿 ContextWrapper 链找 Activity。
            val host = resolveActivity(ctx)
            if (host == null) {
                Logger.w("roam", "custom_link: no activity in context chain")
                onResult(MSG_NO_ACTIVITY)
                return@post
            }
            runCatching {
                val stored = Prefs.string(Prefs.K_ROAM_CUSTOM_LINK)
                val input = EditText(host).apply {
                    hint = CustomLinkPolicy.HINT
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                    setText(stored)
                    setSelection(text?.length ?: 0)
                }
                // 主题统一走 core/util/DialogTheme.kt（F19：此前三个文件各抄一份）。
                AlertDialog.Builder(host, dialogThemeOf(host))
                    .setTitle(TITLE)
                    .setView(input)
                    .setPositiveButton(BUTTON_OPEN) { _, _ ->
                        onResult(submit(host, CustomLinkPolicy.validate(input.text?.toString())))
                    }
                    .setNegativeButton(BUTTON_CANCEL, null)
                    .show()
            }.onFailure {
                Logger.w("roam", "custom_link dialog failed: ${it.javaClass.simpleName}")
                onResult(MSG_DIALOG_FAILED + it.javaClass.simpleName)
            }
        }
    }

    /**
     * 校验结果落地：**先存再开**（顺序与上游一致 —— `putString` 在 `startActivity` 之前），
     * 返回给用户看的一行话。纯函数式的部分在 [CustomLinkPolicy]，这里只做副作用。
     *
     * F10：`Prefs.putLocal` 是有门禁的（白名单 + 长度 + 写限流），被拒时返回 false；
     * 此时必须报「保存失败」而不是「已打开」—— 否则配置静默丢失，用户以为存住了。
     */
    fun submit(ctx: Context, verdict: CustomLinkVerdict): String {
        val url = verdict.url
            ?: return verdict.message ?: CustomLinkPolicy.MSG_BAD_SCHEME
        if (!Prefs.putLocal(Prefs.K_ROAM_CUSTOM_LINK, url)) {
            Logger.w("roam", "custom_link: Prefs.putLocal rejected (whitelist/limit)")
            return MSG_SAVE_FAILED
        }
        Logger.d("roam", CustomLinkPolicy.describe(verdict))
        return open(ctx, url)
    }

    /** 发 `ACTION_VIEW`。非 Activity 的 Context 必须带 `NEW_TASK`，否则直接抛异常。 */
    fun open(ctx: Context, url: String): String {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        if (ctx !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(intent)
            MSG_OPENED + url
        } catch (e: ActivityNotFoundException) {
            Logger.w("roam", "custom_link no handler: ${e.javaClass.simpleName}")
            MSG_NO_HANDLER
        } catch (e: Exception) {
            // 上游这里没兜住，用户会直接吃一个崩溃；本模块统一降级成一行提示。
            Logger.w("roam", "custom_link open failed: ${e.javaClass.simpleName}")
            MSG_NO_HANDLER
        }
    }

    /** 沿 `ContextWrapper` 链找 Activity（F9；与 [CopyGuardFeature.resolveActivity]、`VideoExportAction.asActivity` 同一套做法）。 */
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
