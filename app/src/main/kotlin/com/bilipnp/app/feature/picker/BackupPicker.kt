package com.bilipnp.app.feature.picker

import android.app.Activity
import android.content.Intent
import android.net.Uri
import com.bilipnp.app.core.config.ConfigBundle
import com.bilipnp.app.core.config.ConfigFiles
import com.bilipnp.app.core.util.Logger
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * **备份文件选择器**（2026-11-24）。
 *
 * 用户：「点恢复配置应该是打开文件选择器选择备份的文件然后恢复」。
 *
 * 走 SAF `ACTION_OPEN_DOCUMENT`（type=`application/zip`，不限制后缀），
 * 选中后把文件复制到宿主私有目录的 `bilipnp-backup.import.zip`，
 * 再交给 [ConfigBundle.readImport] 解包恢复。
 */
internal object BackupPicker {

    const val CODE_BACKUP = 0x7104

    private val pending = AtomicReference<((File?) -> Unit)?>(null)
    private val failure = AtomicReference<((String) -> Unit)?>(null)

    @Volatile
    var requestCode: Int = 0
        private set

    fun request(
        activity: Activity,
        onPicked: (File?) -> Unit,
        onFailure: (String) -> Unit,
    ): Boolean {
        pending.set(onPicked)
        failure.set(onFailure)
        requestCode = CODE_BACKUP
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/octet-stream", "*/*"))
        }
        val ok = runCatching {
            activity.startActivityForResult(intent, CODE_BACKUP)
            Logger.i("ui", "backup picker launched")
            true
        }.getOrElse {
            Logger.w("ui", "backup picker launch failed: ${it.javaClass.simpleName}")
            false
        }
        if (!ok) {
            pending.set(null)
            failure.set(null)
            onFailure("打不开文件选择器")
        }
        return ok
    }

    fun handleResult(activity: Activity, code: Int, resultCode: Int, data: Intent?): Boolean {
        if (code != requestCode) return false
        requestCode = 0
        val cb = pending.getAndSet(null)
        val fb = failure.getAndSet(null)
        if (cb == null && fb == null) return true
        if (resultCode != Activity.RESULT_OK || data?.data == null) {
            cb?.invoke(null)
            return true
        }
        val uri: Uri = data.data!!
        val target = File(ConfigFiles.dir(activity), ConfigBundle.IMPORT_ZIP)
        val ok = runCatching {
            target.parentFile?.mkdirs()
            activity.contentResolver.openInputStream(uri)?.use { ins ->
                target.outputStream().use { outs -> ins.copyTo(outs) }
            } ?: throw IllegalStateException("openInputStream null")
            target.length() > 0
        }.getOrDefault(false)
        if (!ok) {
            fb?.invoke("备份文件读取失败")
            return true
        }
        Logger.i("ui", "backup picked: ${target.length()} bytes")
        cb?.invoke(target)
        return true
    }
}
