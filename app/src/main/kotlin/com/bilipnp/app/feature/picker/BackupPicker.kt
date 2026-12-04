package com.bilipnp.app.feature.picker

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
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
 *
 * ★ 2026-12-04 安全批1：
 *   1. 复制从**宿主主线程**挪到后台线程 —— 整包备份含本地素材，几百 MB 时
 *      主线程 copy 必然 ANR（用户视角是「选完文件就卡死」）；
 *   2. 加**大小上限**（[MAX_BYTES]），避免误选超大文件把 /data 写满；
 *   3. 去掉 `EXTRA_MIME_TYPES` 里的通配符项（原来混进了 `*` + `/` + `*`）——
 *      它与 `type=application/zip` 自相矛盾，等于放开了所有文件类型，
 *      用户很容易在选择器里点到无关文件。
 */
internal object BackupPicker {

    const val CODE_BACKUP = 0x7104

    /** 备份 zip 上限：整包含 `files/garb-local` 素材，512 MB 足够（再大不是正常备份）。 */
    private const val MAX_BYTES = 512L * 1024 * 1024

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
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/octet-stream"))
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

        // ① 先看 provider 声明的大小：超限直接失败，不碰磁盘
        val declared = sizeOf(activity, uri)
        if (declared > MAX_BYTES) {
            Logger.w("ui", "backup rejected too large ($declared bytes)")
            fb?.invoke("备份文件过大（超过 512MB）")
            return true
        }

        // ② 复制搬后台线程，复制完回主线程回调
        Thread({
            val target = File(ConfigFiles.dir(activity), ConfigBundle.IMPORT_ZIP)
            val ok = runCatching {
                target.parentFile?.mkdirs()
                activity.contentResolver.openInputStream(uri)?.use { ins ->
                    target.outputStream().use { outs -> copyCapped(ins, outs) }
                } ?: throw IllegalStateException("openInputStream null")
                target.length() > 0
            }.getOrDefault(false)
            if (!ok) runCatching { target.delete() }
            val len = runCatching { target.length() }.getOrDefault(0L)
            if (ok) Logger.i("ui", "backup picked: $len bytes")
            Handler(Looper.getMainLooper()).post {
                // 复制期间宿主 Activity 可能已被销毁：回调方弹窗会 BadTokenException
                val dead = activity.isFinishing || activity.isDestroyed
                if (ok && !dead) cb?.invoke(target) else fb?.invoke("备份文件读取失败")
            }
        }, "backup-copy").apply { isDaemon = true }.start()
        return true
    }

    /** provider 声明的大小；拿不到返回 -1（不当作超限，由 [copyCapped] 兜底）。 */
    private fun sizeOf(ctx: Context, uri: Uri): Long = runCatching {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.SIZE)
            if (idx >= 0 && c.moveToFirst() && !c.isNull(idx)) c.getLong(idx) else -1L
        } ?: -1L
    }.getOrDefault(-1L)

    /** 带上限的拷贝：超过 [MAX_BYTES] 抛异常，半截文件会被删掉。 */
    private fun copyCapped(input: java.io.InputStream, output: java.io.OutputStream) {
        var total = 0L
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > MAX_BYTES) throw IllegalStateException("backup exceeds $MAX_BYTES bytes")
            output.write(buf, 0, n)
        }
    }
}
