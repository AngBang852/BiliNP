package com.bilipnp.app.feature.picker

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Bg
import com.bilipnp.app.core.util.Logger
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.ref.WeakReference

/**
 * 本地图片选择（启动图 / 启动 Logo 用，2026-11-08 v4）。
 *
 * **存储契约（借鉴模块菜单背景的成熟做法——自包含、不依赖文件路径）**：
 * - 启动图（image 槽）：压缩到 ≤150KB 原始字节 → base64 → **data URL 直接存配置**。
 *   读取方（SplashFeature）从配置解码，不经过任何文件系统 —— 宿主进程里
 *   「文件写成功但新进程读不到」的怪现象与它彻底无关。
 * - Logo（logo 槽）：宿主图像库要 URL，走**文件**；主目标为外置
   * `getExternalFilesDir`（同 uid、免权限、ROM 不清理、adb 可 `ls` 验证），
 *   内部 filesDir 兜底。
 *
 * 配置里最终存的值：`data:image/jpeg;base64,…`（启动图）或 `file://…`（Logo）。
 * 旧值（`local` 哨兵 / 旧 file:// 路径）由 SplashFeature 兼容读取。
 */
internal object SplashImagePicker {

    /** ★ 必须用白名单 tag「roam」，否则日志被脱敏（picker.splash 实测被 redact）。 */
    private const val TAG = "roam"
    private const val BASE_CODE = 20060

    /** 两个槽位各自一个 requestCode，避免并发选择时串号。 */
    const val SLOT_IMAGE = 0
    const val SLOT_LOGO = 1

    /** data URL 原始字节上限：150KB → base64 ≈ 200K 字符，稳在 Prefs 256KB 上限内。 */
    private const val MAX_RAW_BYTES = 150_000

    /**
     * 用户选的**源文件**上限（2026-12-04 安全批1）。
     *
     * 原实现 `openInputStream(uri)?.use { it.readBytes() }` 无上限读入整个文件 ——
     * 虽然已经在后台线程，但读几百 MB 进堆仍会 OOM 掉宿主进程（后台 OOM 一样杀进程）。
     * 20 MB 足够覆盖手机相册里的任何单张图（HEIF/PNG/超采样 JPEG 都不超过这个量级）。
     */
    private const val MAX_SOURCE_BYTES = 20L * 1024 * 1024

    private val pending = HashMap<Int, WeakReference<(String?) -> Unit>>()

    /** 打开系统图片选择器；成功回调存储值，取消/失败回调 null。 */
    fun request(act: Activity, slot: Int, onPicked: (String?) -> Unit) {
        pending[slot] = WeakReference(onPicked)
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { act.startActivityForResult(intent, BASE_CODE + slot) }
            .onFailure {
                Logger.w(TAG, "splash picker start failed: " + it.javaClass.simpleName)
                pending.remove(slot)
                onPicked(null)
            }
    }

    /** 由 [HostResultBridge] 转发；返回 true = 属于本 picker。 */
    fun handleResult(act: Activity, code: Int, result: Int, data: Intent?): Boolean {
        val slot = code - BASE_CODE
        if (slot != SLOT_IMAGE && slot != SLOT_LOGO) return false
        val cb = pending.remove(slot)?.get()
        if (cb == null) return true
        if (result != Activity.RESULT_OK) {
            cb(null)
            return true
        }
        val uri: Uri = data?.data ?: run { cb(null); return true }
        // 压缩/写文件放后台线程，避免 ANR；结果回主线程
        Bg.io {
            val stored = runCatching { import(act, uri, slot) }
                .onFailure { Logger.w(TAG, "splash import failed: " + it.javaClass.simpleName) }
                .getOrNull()
            Logger.i(TAG, "slot=$slot storedLen=" + (stored?.length ?: -1))
            Handler(Looper.getMainLooper()).post {
                // 异步期间宿主 Activity 可能已被销毁：回调方弹窗会 BadTokenException
                if (act.isFinishing || act.isDestroyed) cb(null) else cb(stored)
            }
        }
        return true
    }

    /** 读取 → 压缩 → 产出存储值。image=data URL；logo=file://（外置主+内置兜底）。 */
    private fun import(ctx: Context, uri: Uri, slot: Int): String? {
        val bytes = readSourceCapped(ctx, uri) ?: return null
        if (bytes.size < 64) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        return if (slot == SLOT_IMAGE) {
            jpegDataUrl(bytes, maxDim = 2160)
        } else {
            val raw = compressedBytes(bytes, maxDim = 640, jpeg = false) ?: return null
            val path = writeLogo(ctx, raw)
            if (path == null) null else "file://$path"
        }
    }

    /**
     * 带上限读源文件（[MAX_SOURCE_BYTES]）。
     *
     * 先看 provider 声明的 SIZE 直接拒绝，再在流式读取里二次兜底 ——
     * provider 不给 SIZE 的 URI（部分第三方文件管理器）也读不出界。
     */
    private fun readSourceCapped(ctx: Context, uri: Uri): ByteArray? = runCatching {
        val declared = ctx.contentResolver.query(
            uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null,
        )?.use { c ->
            val idx = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
            if (idx >= 0 && c.moveToFirst() && !c.isNull(idx)) c.getLong(idx) else -1L
        } ?: -1L
        if (declared > MAX_SOURCE_BYTES) {
            Logger.w(TAG, "image rejected too large ($declared bytes)")
            return null
        }
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_SOURCE_BYTES) {
                    Logger.w(TAG, "image read exceeded limit")
                    return null
                }
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }.getOrNull()

    /** Logo 文件落盘：外置主目标 + 内部兜底，返回第一个成功的绝对路径。 */
    private fun writeLogo(ctx: Context, raw: ByteArray): String? {
        val name = "logo.img"
        val targets = LinkedHashSet<File>()
        val appCtx = Prefs.appContext
        runCatching {
            appCtx?.getExternalFilesDir(null)?.let {
                targets.add(File(File(it, "splash").apply { mkdirs() }, name))
            }
        }
        appCtx?.filesDir?.let { targets.add(File(File(it, "splash").apply { mkdirs() }, name)) }
        runCatching { targets.add(File(File(ctx.filesDir, "splash").apply { mkdirs() }, name)) }
        var first: String? = null
        for (out in targets) {
            val ok = runCatching { out.writeBytes(raw) }.isSuccess
            Logger.i(TAG, "logo wrote=" + ok + " path=" + out.absolutePath)
            if (ok && first == null) first = out.absolutePath
        }
        return first
    }

    /** 解码（按 maxDim 采样）→ JPEG 质量迭代压到 maxRaw 内 → data URL。 */
    private fun jpegDataUrl(bytes: ByteArray, maxDim: Int): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var scale = 1f
        while (true) {
            val sample = bestSample(bounds.outWidth, bounds.outHeight, (maxDim * scale).toInt())
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
            var q = 88
            while (q >= 45) {
                val raw = ByteArrayOutputStream().use { bos ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, q, bos)
                    bos.toByteArray()
                }
                if (raw.size <= MAX_RAW_BYTES) {
                    bmp.recycle()
                    Logger.i(TAG, "image jpeg q=$q bytes=" + raw.size)
                    return "data:image/jpeg;base64," +
                        Base64.encodeToString(raw, Base64.NO_WRAP)
                }
                q -= 8
            }
            bmp.recycle()
            if (scale <= 0.35f) return null
            scale *= 0.7f
        }
    }

    /** 采样解码再压缩，返回原始字节（PNG 用于 Logo，保留透明度）。 */
    private fun compressedBytes(bytes: ByteArray, maxDim: Int, jpeg: Boolean): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val sample = bestSample(bounds.outWidth, bounds.outHeight, maxDim)
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val raw = ByteArrayOutputStream().use { bos ->
            bmp.compress(
                if (jpeg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG,
                90, bos,
            )
            bos.toByteArray()
        }
        bmp.recycle()
        return raw
    }

    /** 计算 inSampleSize，使较长边不超过 maxDim 的约 1.5 倍。 */
    private fun bestSample(w: Int, h: Int, maxDim: Int): Int {
        var s = 1
        if (maxDim <= 0) return s
        while ((w / (s * 2)) >= maxDim || (h / (s * 2)) >= maxDim) s *= 2
        return s
    }
}
