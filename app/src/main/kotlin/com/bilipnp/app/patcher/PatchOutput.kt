package com.bilipnp.app.patcher

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException

/**
 * 打包产物落盘（2026-12-15）：从应用私有目录改到**公共下载目录的模块专属目录**
 * `Download/BiliNP/`，用户可直接在文件管理器/下载应用里找到产物。
 *
 * - Android 10+（API 29）：通过 MediaStore.Downloads 写入（不需要存储权限），
 *   先 IS_PENDING=1 写完再置 0；同名旧产物（本应用创建的）原地覆盖。
 * - Android 9 及以下（API 27-28）：直接写
 *   `Environment.getExternalStoragePublicDirectory(DIRECTORY_DOWNLOADS)/BiliNP/`，
 *   需要 WRITE_EXTERNAL_STORAGE（PatchController 在开始打包前请求）；安装 Uri 走 FileProvider
 *   （file_paths.xml 的 `external-path` 已声明 `Download/BiliNP/`）。
 */
object PatchOutput {

    const val SUBDIR = "BiliNP"
    private const val RELATIVE_PATH = "Download/$SUBDIR/"
    private const val MIME_APK = "application/vnd.android.package-archive"

    /** 产物描述：content Uri（安装用）+ 用户可读路径。 */
    data class Artifact(val uri: Uri, val displayPath: String, val fileName: String)

    fun write(ctx: Context, source: File, displayName: String): Artifact {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            writeScoped(ctx, source, displayName)
        } else {
            writeLegacy(ctx, source, displayName)
        }
    }

    /** 用户在下载目录里的可见路径（如 `Download/BiliNP/bilibili-9.21.0-arm64-v8a-bilipnp.apk`）。 */
    fun displayPath(fileName: String): String = RELATIVE_PATH + fileName

    private fun writeScoped(ctx: Context, source: File, displayName: String): Artifact {
        val resolver = ctx.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        // 先找同名旧产物（本应用创建的条目才能覆盖；失败就走新建）。
        val existingId = runCatching {
            resolver.query(
                collection,
                arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?",
                arrayOf(displayName, RELATIVE_PATH),
                null,
            )?.use { c -> if (c.moveToFirst()) c.getLong(0) else null }
        }.getOrNull()

        if (existingId != null) {
            val uri = ContentUris.withAppendedId(collection, existingId)
            var started = false
            val ok = runCatching {
                val pending = resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 1) },
                    null,
                    null,
                )
                if (pending <= 0) throw IOException("标记旧产物为 pending 失败")
                started = true
                resolver.openOutputStream(uri, "wt")?.use { out ->
                    source.inputStream().use { it.copyTo(out) }
                } ?: throw IOException("openOutputStream 返回 null")
                val done = resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                    null,
                    null,
                )
                if (done <= 0) throw IOException("清除旧产物 pending 标记失败")
                true
            }.getOrDefault(false)
            if (ok) return Artifact(uri, displayPath(displayName), displayName)
            // 覆盖失败后旧条目可能已经处于 IS_PENDING=1 或内容已被截断：
            // 先尽力清 pending，再删除它，避免 Downloads 里留下不可见的僵尸条目；
            // 随后走新建条目分支。
            if (started) {
                runCatching {
                    resolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                        null,
                        null,
                    )
                }
                runCatching { resolver.delete(uri, null, null) }
            }
        }

        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, MIME_APK)
            put(MediaStore.Downloads.RELATIVE_PATH, RELATIVE_PATH)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: throw IOException("无法在下载目录创建产物")
        try {
            resolver.openOutputStream(uri, "wt")?.use { out ->
                source.inputStream().use { it.copyTo(out) }
            } ?: throw IOException("无法写入下载目录")
            resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                null,
                null,
            )
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
        // MediaStore 可能在重名时自动加后缀，回读实际文件名。
        val actualName = runCatching {
            resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull() ?: displayName
        return Artifact(uri, displayPath(actualName), actualName)
    }

    private fun writeLegacy(ctx: Context, source: File, displayName: String): Artifact {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            SUBDIR,
        )
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IOException("无法创建下载目录: ${dir.absolutePath}")
        }
        val out = File(dir, displayName)
        source.inputStream().use { input -> out.outputStream().use { input.copyTo(it) } }
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", out)
        return Artifact(uri, displayPath(displayName), displayName)
    }
}
