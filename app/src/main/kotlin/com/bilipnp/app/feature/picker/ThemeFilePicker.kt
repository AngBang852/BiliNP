package com.bilipnp.app.feature.picker

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import com.bilipnp.app.core.util.Logger
import java.lang.ref.WeakReference

/**
 * 「导入自制主题配置」的**文件选择**（2026-11-08 用户：「要能选着文件导入」）。
 *
 * 之前只能把整份皮肤 JSON 粘进输入框；现在多一条「选文件」路径：
 * 用 ACTION_OPEN_DOCUMENT 打开系统文件选择器（json / 纯文本），读文本后交给调用方。
 *
 * 结果回到**宿主 Activity**（模块代码注入在 B 站进程里），所以走
 * [HostResultBridge] 的 `dispatchActivityResult` / `onActivityResult` 双钩子转发，
 * requestCode 固定 [REQUEST_CODE]，未知码一律忽略。
 */
internal object ThemeFilePicker {

    private const val TAG = "picker.theme"
    const val REQUEST_CODE = 20056

    private var pending: WeakReference<((String?) -> Unit)>? = null

    /** 打开系统文件选择器；选中后回调文件内容（失败回调 null）。 */
    fun request(act: Activity, onPicked: (String?) -> Unit) {
        pending = WeakReference(onPicked)
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            // 主题 JSON 常见 .json / .txt，两个都收
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf("application/json", "text/plain", "text/*", "application/octet-stream"),
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { act.startActivityForResult(intent, REQUEST_CODE) }
            .onFailure {
                Logger.w(TAG, "start picker failed: " + it.javaClass.simpleName)
                pending = null
                onPicked(null)
            }
    }

    /** 由 [HostResultBridge] 转发；返回 true = 这个 requestCode 属于本 picker。 */
    fun handleResult(act: Activity, code: Int, result: Int, data: Intent?): Boolean {
        if (code != REQUEST_CODE) return false
        val cb = pending?.get()
        pending = null
        if (cb == null) return true
        if (result != Activity.RESULT_OK) {
            cb(null)
            return true
        }
        val uri: Uri? = data?.data
        if (uri == null) {
            cb(null)
            return true
        }
        val text = runCatching { readText(act, uri) }.getOrNull()
        Logger.i(TAG, "theme file: " + (name(act, uri)?.take(24) ?: "-") + " len=" + (text?.length ?: -1))
        cb(text)
        return true
    }

    private fun readText(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
    }.getOrNull()

    private fun name(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    }.getOrNull()
}
