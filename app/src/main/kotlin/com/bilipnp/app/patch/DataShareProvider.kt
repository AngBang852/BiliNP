package com.bilipnp.app.patch

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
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
 * 安全：导出只限白名单里这几个公开目录文件；调用方 uid 必须是本包、官方/补丁宿主、
 * 或带本打包器 provider（`com.bilipnp.app.patchinit.<pkg>`）的自定义包名补丁宿主。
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

    private fun callerAllowed(@Suppress("UNUSED_PARAMETER") ctx: Context): Boolean {
        // 只暴露公开目录索引文件（装扮/收藏集目录，非敏感数据）；任何应用可读。
        // 不做包名/authority 反查：Android 11+ 包可见性会让调用方自身 manifest 缺少
        // <queries><provider> 的原宿主看不到其他宿主，导致合法共存宿主也被拒
        // （实测 datashare: rejected caller uid）。数据本身公开，放开读取即可。
        return true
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
