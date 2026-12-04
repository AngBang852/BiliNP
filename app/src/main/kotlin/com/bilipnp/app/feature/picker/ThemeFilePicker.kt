package com.bilipnp.app.feature.picker

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import com.bilipnp.app.core.util.Logger
import java.io.ByteArrayOutputStream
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
 *
 * ★ 2026-12-04 安全批1：读取加了**大小上限 + 后台线程**。原来在主线程
 *   `bufferedReader().readText()` 整文件读入，用户在文件选择器里误选一个大文件
 *   就会直接把宿主进程 OOM 掉（用户视角是「点选文件后 B 站闪退」）。
 */
internal object ThemeFilePicker {

    private const val TAG = "picker.theme"
    const val REQUEST_CODE = 20056

    /** 主题配置文本上限：再大的"主题 JSON"都不是正常输入（2 MB 已远超实际）。 */
    private const val MAX_BYTES = 2L * 1024 * 1024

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
        // ① 先看 SIZE（provider 声明的大小）：超限直接失败，不进读取路径
        val declared = sizeOf(act, uri)
        if (declared > MAX_BYTES) {
            Logger.w(TAG, "theme file rejected too large ($declared bytes)")
            cb(null)
            return true
        }
        // ② 读取搬后台线程，读完回主线程回调（回调方要更新 UI）
        Thread({
            val text = runCatching { readText(act, uri) }.getOrNull()
            Logger.i(TAG, "theme file: " + (name(act, uri)?.take(24) ?: "-") + " len=" + (text?.length ?: -1))
            Handler(Looper.getMainLooper()).post {
                // 异步期间宿主 Activity 可能已被销毁：此时回调方弹窗会 BadTokenException
                if (act.isFinishing || act.isDestroyed) cb(null) else cb(text)
            }
        }, "theme-file-read").apply { isDaemon = true }.start()
        return true
    }

    /** provider 声明的大小；拿不到返回 -1（不当作超限）。 */
    private fun sizeOf(ctx: Context, uri: Uri): Long = runCatching {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.SIZE)
            if (idx >= 0 && c.moveToFirst() && !c.isNull(idx)) c.getLong(idx) else -1L
        } ?: -1L
    }.getOrDefault(-1L)

    /**
     * 带上限的读取。
     *
     * 即便 provider 没给 SIZE（`-1`），这里也会在读到 [MAX_BYTES] 时中止，
     * 所以「读多少」永远有界。
     */
    private fun readText(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_BYTES) throw IllegalStateException("over $MAX_BYTES bytes")
                out.write(buf, 0, n)
            }
            out.toByteArray().toString(Charsets.UTF_8)
        }
    }.getOrNull()

    private fun name(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    }.getOrNull()
}
