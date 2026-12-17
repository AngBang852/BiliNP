package com.bilipnp.app.patch

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import com.bilipnp.app.core.util.SafeIo
import java.io.File

/**
 * 共存版首次启动时，从原补丁宿主（`tv.danmaku.bili` 的 DataShare provider，
 * authority `com.bilipnp.app.datashare`）复制公开目录索引缓存过来：
 *   - np-skin-index.json（external files）
 *   - bilipnp/skin-index.json、skin-rejected.json、dcard-index.json（files）
 * 目标文件已存在（有数据）则跳过；原宿主未装/未打补丁时静默跳过（页面仍可用「拉取数据」）。
 */
object SiblingDataImporter {
    private const val TAG = "BiliNP-Patch"
    private const val SOURCE_AUTHORITY = "com.bilipnp.app.datashare"
    private const val OFFICIAL_PKG = "tv.danmaku.bili"

    /** 单个索引文件的导入上限，防止伪造 provider 用超大流占满磁盘。 */
    private const val MAX_IMPORT_BYTES = 32L * 1024 * 1024

    private val FILES = listOf(
        "np-skin-index.json" to true,
        "bilipnp/skin-index.json" to false,
        "bilipnp/skin-rejected.json" to false,
        "bilipnp/dcard-index.json" to false,
    )

    fun importAsync(ctx: Context) {
        val app = ctx.applicationContext ?: ctx
        if (app.packageName == OFFICIAL_PKG) return // 原补丁宿主自己是数据源
        Thread({ importSync(app) }, "bilipnp-sibling-data").apply { isDaemon = true }.start()
    }

    private fun importSync(ctx: Context) {
        val cr = ctx.contentResolver
        var imported = 0
        for ((rel, external) in FILES) {
            val target = if (external) File(ctx.getExternalFilesDir(null), rel) else File(ctx.filesDir, rel)
            if (target.isFile && target.length() > 0L) continue
            val tmp = File(target.path + ".tmp")
            val result = runCatching {
                // 只接受与原补丁宿主同签名的 provider，防止 authority 被第三方抢占后
                // 把伪造索引导入共存宿主。
                val provider = ctx.packageManager.resolveContentProvider(SOURCE_AUTHORITY, 0)
                    ?: throw IllegalStateException("provider unavailable")
                val sameSigner = provider.packageName == ctx.packageName || runCatching {
                    ctx.packageManager.checkSignatures(ctx.packageName, provider.packageName) ==
                        PackageManager.SIGNATURE_MATCH
                }.getOrDefault(false)
                if (!sameSigner) throw IllegalStateException("provider signer mismatch")
                val uri = Uri.parse("content://$SOURCE_AUTHORITY/$rel")
                val input = cr.openInputStream(uri) ?: throw IllegalStateException("provider unavailable")
                input.use { src ->
                    target.parentFile?.mkdirs()
                    tmp.outputStream().use { dst -> SafeIo.copyCapped(src, dst, MAX_IMPORT_BYTES) }
                    if (target.exists() && !target.delete()) throw IllegalStateException("old file")
                    if (!tmp.renameTo(target)) throw IllegalStateException("rename failed")
                }
                if (target.length() <= 0L) throw IllegalStateException("empty")
            }
            if (result.isFailure) runCatching { tmp.delete() }
            if (result.isSuccess) {
                imported++
                Log.i(TAG, "sibling data import ok: $rel (${target.length()} B)")
            } else {
                Log.i(TAG, "sibling data import skipped: $rel (${result.exceptionOrNull()?.javaClass?.simpleName})")
            }
        }
        if (imported > 0) Log.i(TAG, "sibling data imported $imported file(s) from original host")
    }
}
