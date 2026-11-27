package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf

/**
 * 批次8 · A 区设置页动作：解析服务器 / 访问密钥 / 复制访问密钥。
 *
 * 红线条目（有单测锁定）：
 * 1. **不内置任何服务器**：这里只读写用户输入，代码里没有默认地址。
 * 2. **访问密钥永不落日志**：日志只记 [UnlockPolicy.maskAccessKey] 的掩码形态。
 * 3. 服务器地址只接受 http/https（[UnlockPolicy.validateServer]）。
 */
internal object UnlockAction {

    private const val TITLE_ACCESS_KEY = "访问密钥"
    private const val BUTTON_OK = "保存"
    private const val BUTTON_CANCEL = "取消"
    private const val BUTTON_COPY = "复制到剪贴板"
    private const val HINT_ACCESS_KEY = "留空表示不带密钥"
    private const val MSG_SAVED = "已保存"
    private const val MSG_SAVE_FAILED = "保存失败：值超长或该键未开放"
    private const val MSG_COPIED = "访问密钥已复制"
    private const val MSG_NOTHING_TO_COPY = "当前没有设置访问密钥"
    private const val MSG_NO_ACTIVITY = "打开输入框失败：当前界面不可用，请重进设置页再试"

    /** 剪贴板标签：与 `CopyGuardFeature` 的自噬白名单保持一致（本模块写入 ⇒ 不被复制治理吞掉）。 */
    internal const val CLIP_LABEL = "bilipnp-access-key"

    private val main = Handler(Looper.getMainLooper())

    /** 区域键 → Prefs 常量。 */
    internal fun serverKeyOf(area: String): String? = when (area) {
        "hk" -> Prefs.K_ROAM_HK_SERVER
        "th" -> Prefs.K_ROAM_TH_SERVER
        "tw" -> Prefs.K_ROAM_TW_SERVER
        "cn" -> Prefs.K_ROAM_CN_SERVER
        else -> null
    }


    /** 编辑访问密钥（只存值，不返回值本身给调用方）。 */
    fun editAccessKey(ctx: Context, onResult: (String) -> Unit) {
        promptSingleLine(
            ctx = ctx,
            title = TITLE_ACCESS_KEY,
            hintText = HINT_ACCESS_KEY,
            current = Prefs.string(Prefs.K_ROAM_ACCESS_KEY),
            onResult = { text ->
                val value = text.trim()
                val ok = Prefs.putLocal(Prefs.K_ROAM_ACCESS_KEY, value)
                Logger.i("roam", "access key saved ok=$ok masked=${UnlockPolicy.maskAccessKey(value)}")
                onResult(if (ok) "$TITLE_ACCESS_KEY$MSG_SAVED" else MSG_SAVE_FAILED)
            },
        )
    }

    /** 把已保存的访问密钥复制到剪贴板（上游 `copy_accessKey`）。 */
    fun copyAccessKey(ctx: Context, onResult: (String) -> Unit) {
        val key = Prefs.string(Prefs.K_ROAM_ACCESS_KEY).trim()
        if (key.isEmpty()) {
            onResult(MSG_NOTHING_TO_COPY)
            return
        }
        runCatching {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, key))
        }.onSuccess {
            Logger.i("roam", "access key copied masked=${UnlockPolicy.maskAccessKey(key)}")
            onResult(MSG_COPIED)
        }.onFailure {
            Logger.w("roam", "access key copy failed: ${it.javaClass.simpleName}")
            onResult("复制失败：${it.javaClass.simpleName}")
        }
    }

    /** 访问密钥按钮的三种动作（一次弹框让用户选保存/复制）。 */
    fun accessKeyMenu(ctx: Context, onResult: (String) -> Unit) {
        val host = resolveActivity(ctx)
        if (host == null) {
            Logger.w("roam", "access key menu: no activity in context chain")
            onResult(MSG_NO_ACTIVITY)
            return
        }
        main.post {
            runCatching {
                AlertDialog.Builder(host, dialogThemeOf(host))
                    .setTitle(TITLE_ACCESS_KEY)
                    .setMessage("当前：${UnlockPolicy.maskAccessKey(Prefs.string(Prefs.K_ROAM_ACCESS_KEY)).ifEmpty { "（未设置）" }}")
                    .setPositiveButton("编辑") { _, _ -> editAccessKey(host, onResult) }
                    .setNeutralButton(BUTTON_COPY) { _, _ -> copyAccessKey(host, onResult) }
                    .setNegativeButton(BUTTON_CANCEL, null)
                    .show()
            }.onFailure {
                Logger.w("roam", "access key dialog failed: ${it.javaClass.simpleName}")
                onResult("$MSG_NO_ACTIVITY（${it.javaClass.simpleName}）")
            }
        }
    }

    private fun promptSingleLine(
        ctx: Context,
        title: String,
        hintText: String,
        current: String,
        onResult: (String) -> Unit,
    ) {
        val host = resolveActivity(ctx)
        if (host == null) {
            Logger.w("roam", "prompt($title): no activity in context chain")
            onResult(MSG_NO_ACTIVITY)
            return
        }
        main.post {
            runCatching {
                val input = EditText(host).apply {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                    hint = hintText
                    setText(current)
                    setSelection(text.length)
                }
                val box = LinearLayout(host).apply {
                    orientation = LinearLayout.VERTICAL
                    val pad = (16 * host.resources.displayMetrics.density).toInt()
                    setPadding(pad, pad / 2, pad, 0)
                    addView(input)
                    addView(TextView(host).apply {
                        text = hintText
                        textSize = 11f
                        alpha = 0.7f
                    })
                }
                AlertDialog.Builder(host, dialogThemeOf(host))
                    .setTitle(title)
                    .setView(box)
                    .setPositiveButton(BUTTON_OK) { _, _ -> onResult(input.text?.toString().orEmpty()) }
                    .setNegativeButton(BUTTON_CANCEL, null)
                    .show()
            }.onFailure {
                Logger.w("roam", "prompt($title) failed: ${it.javaClass.simpleName}")
                onResult("$MSG_NO_ACTIVITY（${it.javaClass.simpleName}）")
            }
        }
    }

    private fun resolveActivity(ctx: Context?): Activity? {
        var cur: Context? = ctx
        var depth = 0
        while (cur is ContextWrapper && depth < 8) {
            if (cur is Activity) return cur
            cur = cur.baseContext
            depth++
        }
        return cur as? Activity
    }
}
