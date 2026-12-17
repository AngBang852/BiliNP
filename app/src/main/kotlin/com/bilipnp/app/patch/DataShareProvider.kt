package com.bilipnp.app.patch

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import java.io.File

/**
 * 补丁/共存宿主之间的「公开目录数据」共享 provider（只读，白名单文件名）。
 *
 * 用途：装扮索引 / 收藏集索引等缓存在各宿主自己的 `files/bilipnp/` 与
 * `Android/data/<pkg>/files/` 下；共存版是全新包名/新数据目录，打开这些页面会是空的
 * （实测 log：`skin_index: file missing`）。共存版启动时可从原补丁宿主
 * （authority `com.bilipnp.app.datashare`）把已有索引复制过来，见 [SiblingDataImporter]。
 *
 * 安全：导出只限白名单里这几个公开目录文件；调用方必须是本包或与本补丁宿主
 * 同签名的共存版宿主（原版与共存版由同一把本机自签证书签名），第三方应用读取被拒。
 */
class DataShareProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? = "application/octet-stream"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (mode != "r") return null
        val ctx = context ?: return null
        if (!callerAllowed(ctx)) {
            Log.w(TAG, "datashare: rejected caller uid")
            return null
        }
        val name = uri.path?.trimStart('/') ?: return null
        val file = resolve(ctx, name)
        if (file == null || !file.isFile) {
            Log.w(TAG, "datashare: reject/miss path=$name")
            return null
        }
        return runCatching {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }.onFailure { Log.w(TAG, "datashare: open failed ${it.javaClass.simpleName}") }.getOrNull()
    }

    private fun resolve(ctx: Context, name: String): File? = when (name) {
        "np-skin-index.json" -> File(ctx.getExternalFilesDir(null), "np-skin-index.json")
        "bilipnp/skin-index.json" -> File(ctx.filesDir, "bilipnp/skin-index.json")
        "bilipnp/skin-rejected.json" -> File(ctx.filesDir, "bilipnp/skin-rejected.json")
        "bilipnp/dcard-index.json" -> File(ctx.filesDir, "bilipnp/dcard-index.json")
        else -> null
    }

    private fun callerAllowed(ctx: Context): Boolean {
        // 只允许本进程或与本补丁宿主同签名的调用方（原版/共存版补丁宿主由同一把
        // 本机自签证书签名）。任何第三方应用即使知道 authority，也拿不到索引。
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) return true
        val pm = ctx.packageManager
        val packages = runCatching { pm.getPackagesForUid(uid) }.getOrNull() ?: return false
        return packages.any { pkg ->
            runCatching {
                pm.checkSignatures(ctx.packageName, pkg) == PackageManager.SIGNATURE_MATCH
            }.getOrDefault(false)
        }
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        private const val TAG = "BiliNP-Patch"
    }
}
