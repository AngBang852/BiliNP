package com.bilipnp.app.ui.nativeui

import android.app.Activity
import android.content.Intent
import com.bilipnp.app.core.util.Logger
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * **字体文件选择器**（2026-10-31 用户：「字体文件要是系统文件选择器」）。
 *
 * 与 [LocalImagePicker] 同一套链路（Dialog 拿不到 `onActivityResult`，结果借宿主
 * `Activity#onActivityResult` 钩子回收），区别有二：
 *
 * 1. 起的是 `ACTION_OPEN_DOCUMENT`（系统「文件」选择器），mime 放宽到通配（部分 ROM 不认
 *    `font/` 前缀，而扩展名校验在下面自己会做）；
 * 2. 选中的字体**复制到模块外部私有目录** `Android/data/<pkg>/files/bilipnp/fonts/`。
 *    这一步是必须的：SAF 给的是 `content://`，而字幕画布走 `Typeface.createFromFile`，
 *    要的是**文件路径**。外部私有目录落在 `/storage/emulated/` 下，正好满足
 *    [com.bilipnp.app.feature.roam.SubtitleStylePolicy.FONT_ROOTS]
 *    的「只认用户空间字体」收敛，不需要任何存储权限（Android 4.4+ 私有外部目录免权限）。
 */
internal object LocalFontPicker {

    private val pending = AtomicReference<((String?) -> Unit)?>(null)

    /** 待处理请求码（与图片选择器、宿主请求码段都隔开）。 */
    @Volatile
    var requestCode: Int = 0
        private set

    /** 允许的字体扩展名（与 [com.bilipnp.app.feature.roam.SubtitleStylePolicy] 一致）。 */
    private val EXTENSIONS = listOf(".ttf", ".otf", ".ttc", ".otc")

    fun request(activity: Activity, code: Int, onPicked: (String?) -> Unit) {
        pending.set(onPicked)
        requestCode = code
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("font/*", "application/x-font-ttf",
                "application/octet-stream", "*/*"))
        }
        runCatching {
            activity.startActivityForResult(intent, code)
            Logger.i("roam", "font picker launched code=$code")
        }.onFailure {
            Logger.w("roam", "font picker launch failed: ${it.javaClass.simpleName}")
            pending.set(null)
        }
    }

    /**
     * 处理结果：把字体复制到 `Android/data/<pkg>/files/bilipnp/fonts/<name>`，回调该路径。
     *
     * @return true = 这次结果属于本模块（调用方可以吞掉）
     */
    fun handleResult(activity: Activity, code: Int, resultCode: Int, data: Intent?): Boolean {
        if (code != requestCode) return false
        requestCode = 0
        // 双入口（dispatchActivityResult + onActivityResult）：第二次进入时 pending 已被取走，
        // 直接认领退出，避免把同一个字体文件复制两遍。
        val cb = pending.getAndSet(null) ?: return true
        if (resultCode != Activity.RESULT_OK || data?.data == null) {
            cb?.invoke(null)
            return true
        }
        val uri = data.data!!
        // ★★ 2026-12-04 修（审核 P1-52）：字体文件的 `copyTo` 原来跑在**主线程**
        //   （Activity 结果回调里），ttc 可达数十 MB ⇒ 选完字体界面直接卡死。
        //   现在搬后台，结果回主线程回调。
        Thread({
            val path = runCatching {
                var name = "subtitle_font"
                runCatching {
                    activity.contentResolver.query(uri, null, null, null, null)?.use { c ->
                        val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0 && c.moveToFirst()) name = c.getString(idx) ?: name
                    }
                }
                val ext = EXTENSIONS.firstOrNull { name.lowercase().endsWith(it) }
                    ?: return@runCatching null      // 扩展名不对：拒绝，避免把任意文件当字体
                val dir = File(activity.getExternalFilesDir(null), "bilipnp/fonts").apply { mkdirs() }
                val target = File(dir, "font" + ext)
                activity.contentResolver.openInputStream(uri)?.use { input ->
                    target.outputStream().use { out -> input.copyTo(out) }
                } ?: return@runCatching null
                Logger.i("roam", "subtitle font saved: ${target.length() / 1024}KB -> ${target.absolutePath}")
                target.absolutePath
            }.getOrNull()
            android.os.Handler(android.os.Looper.getMainLooper()).post { cb?.invoke(path) }
        }, "font-import").apply { isDaemon = true }.start()
        return true
    }
}
