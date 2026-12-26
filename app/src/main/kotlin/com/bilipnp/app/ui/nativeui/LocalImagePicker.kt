package com.bilipnp.app.ui.nativeui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import com.bilipnp.app.core.util.Logger
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * 「本地图片」选择器 —— SAF（`ACTION_OPEN_DOCUMENT`）选图，结果走静态回调。
 *
 * ## 2026-11-06 重写根因
 *
 * 旧实现有三处断点，任何一处命中都表现为「点了没反应」或「选了不生效」：
 *
 * 1. **`ACTION_GET_CONTENT` + `createChooser`**：chooser 包装会吃掉请求码语义，
 *    且部分 ROM 上「文件/图库」解析失败抛 `ActivityNotFoundException` 被
 *    `runCatching` 吞掉 —— 用户点按钮后**什么都不会发生**（连 Toast 都没有）。
 *    现在改成不带 chooser 的 `ACTION_OPEN_DOCUMENT`（SAF，系统「文件」界面，
 *    minSdk 27 全覆盖，不需要任何存储权限），并在 `request()` 返回 false 时
 *    走 [onFailure] 让调用方弹 Toast —— 静默失败从此不可能。
 * 2. **选完不生效**：旧回调只 `pushWallpaper(null)`，而 `MenuBridge.wallpaper()`
 *    只认内置 1..8 索引，选中的图根本不会被读回来。现在把选中图**复制进模块
 *    私有目录** `files/bilipnp/custom_bg.jpg` 并把 `UiPrefs.background` 置 0
 *    （0 = 本地图片，`AppearanceValues.normalized()` 的钳制 0..8 本来就允许），
 *    `MenuBridge.wallpaper()` 见 0 就读这张文件 —— 选完立刻生效、重启后仍然生效。
 * 3. **`file://` 在 WebView 里被静默拦**：`loadDataWithBaseURL(null, ...)` 的页面
 *    origin 为 null，`file://` 子资源默认不可访问，宿主端旧代码推 `file://` URL
 *    实际上显示不出来。现在 `handleResult` 直接把字节编码成 `data:` URL 回传
 *    （[Picked.url]），调用方推给页面立即可用，不依赖任何文件访问开关。
 *
 * ## SAF 细节
 *
 * - `takePersistableUriPermission`：把选中的 grant 存下来，万一文件读写在本次
 *   回调之外还要重试，URI 仍然可读（虽然本实现「选完即复制」，这条是双保险）。
 * - 复制用 `contentResolver.openInputStream`，无路径假设，兼容所有 provider。
 */
internal object LocalImagePicker {

    /** 空间头图选图用的请求码（不要和其它调用方撞车）。 */
    const val CODE_SPACE_BG = 0x7103

    /** 本地图片硬上限：源文件 16 MiB、单边 8192、总像素 3200 万，防止 readBytes/Base64 OOM。 */
    private const val MAX_SOURCE_BYTES = 16L * 1024 * 1024
    private const val MAX_DIMENSION = 8192
    private const val MAX_PIXELS = 32_000_000L

    /** 选中结果：本地落盘路径 + 可直接给 WebView 的 data URL。 */
    data class Picked(val path: String, val url: String)

    /** 回调：(成功 = Picked / 用户取消或失败 = null)。 */
    private val pending = AtomicReference<((Picked?) -> Unit)?>(null)

    /** 启动失败（无可用选择器等）：由调用方弹 Toast，绝不静默。 */
    private val failure = AtomicReference<((String) -> Unit)?>(null)

    /** 待处理的请求码（与宿主请求码段隔开）。 */
    @Volatile
    var requestCode: Int = 0
        private set

    /**
     * 发起选图。
     *
     * @return true = Intent 已发出；false = 启动失败（[onFailure] 已回调提示文案）。
     */
    fun request(activity: Activity, code: Int, onPicked: (Picked?) -> Unit, onFailure: (String) -> Unit): Boolean {
        pending.set(onPicked)
        failure.set(onFailure)
        requestCode = code
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }
        // 2026-11-06 诊断「本地图片点了没反应」：发起前留痕（调用方 Activity + 请求码）。
        Logger.i("ui", "picker request: act=" + activity.javaClass.name + " code=$code")
        val ok = runCatching {
            activity.startActivityForResult(intent, code)
            Logger.i("ui", "image picker launched code=$code")
            true
        }.getOrElse {
            // 异常类型 + 消息都要打出来（runCatching 吞异常是旧版「点了没反应」的嫌疑点）。
            Logger.w("ui", "image picker launch failed: ${it.javaClass.name}: ${it.message}")
            false
        }
        if (!ok) {
            pending.set(null)
            failure.set(null)
            onFailure("打不开图片选择器（${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}）")
        }
        return ok
    }

    /**
     * 处理选择结果：复制字节 → `files/bilipnp/custom_bg.jpg` → data URL → 回调。
     *
     * @return true = 这次结果属于本模块（调用方可以吞掉）
     */
    fun handleResult(activity: Activity, code: Int, resultCode: Int, data: Intent?): Boolean {
        if (code != requestCode) return false
        // ★ 2026-11-24：用完立刻清码，避免下一次别处的结果被旧码误认领（选择器串号）
        requestCode = 0
        // 2026-11-07 诊断：选择器回来一定要留痕（成功/取消/失败三种都要可见）。
        Logger.i("ui", "picker result: code=$code result=$resultCode hasUri=${data?.data != null}")
        val cb = pending.getAndSet(null)
        val fb = failure.getAndSet(null)
        if (cb == null && fb == null) {
            // 结果回收现在有**两个**入口（见 HostResultBridge）：`Activity#dispatchActivityResult`
            // 与 `Activity#onActivityResult`。同一个结果会到两次，第一次已经把 pending 取走 ——
            // 第二次认领后立即退出，不重复复制文件、不重复回写 prefs。
            return true
        }
        if (resultCode != Activity.RESULT_OK || data?.data == null) {
            cb?.invoke(null)
            return true
        }
        // ★★ 2026-12-04 修（审核 P1-52）：`import()` 会 `readBytes` 整张图（手机相册常见
        //   十几 MB）+ `BitmapFactory` 解一次 bounds + `writeBytes` + Base64 编码，
        //   原来**全在主线程**（Activity 结果回调里）⇒ 选完图界面卡住甚至 ANR。
        //   现在整段搬后台，结果回主线程回调。
        Thread({
            val picked = runCatching { import(activity, data.data!!) }.getOrElse {
                Logger.w("webui", "custom bg import failed: ${it.javaClass.simpleName}: ${it.message}")
                null
            }
            if (picked != null) {
                // 切到「本地模式」：background = 0，MenuBridge.wallpaper() 见 0 读 custom_bg.jpg。
                // init 幂等（已初始化则跳过）；确保宿主进程里冷回调也能落盘。
                // ★ 2026-11-13：只有「换模块壁纸」这条用法的请求码才切壁纸。
                //   空间头图（[CODE_SPACE_BG]）只是借这个选择器取一张图，
                // 之前一起把 `UiPrefs.background` 改成 0
                //   「选本地图片设置的头图，模块菜单背景也跟着变了」。
                if (code != CODE_SPACE_BG) {
                    runCatching {
                        UiPrefs.init(activity)
                        UiPrefs.update { it.copy(background = 0) }
                    }
                }
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (picked == null) fb?.invoke("图片过大或读取失败")
                cb?.invoke(picked)
            }
        }, "bg-import").apply { isDaemon = true }.start()
        return true
    }

    /** 选中 URI → 复制到私有目录 + 编码 data URL。 */
    private fun import(activity: Activity, uri: Uri): Picked {
        // 双保险：SAF grant 尽量持久化（读失败也不致命 —— 选完即复制，不依赖后续访问）。
        runCatching {
            activity.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        val bytes = activity.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) continue
                total += n
                if (total > MAX_SOURCE_BYTES) throw IllegalStateException("image exceeds $MAX_SOURCE_BYTES bytes")
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: throw IllegalStateException("empty stream")
        if (bytes.isEmpty()) throw IllegalStateException("empty image")
        // 落盘前先解码一次：坏文件（扩展名是图但内容不是）在这里就暴露，不留给页面。
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IllegalStateException("not an image")
        if (bounds.outWidth > MAX_DIMENSION || bounds.outHeight > MAX_DIMENSION ||
            bounds.outWidth.toLong() * bounds.outHeight.toLong() > MAX_PIXELS
        ) {
            throw IllegalStateException("image dimensions exceed limit")
        }
        val dir = File(activity.filesDir, "bilipnp").apply { mkdirs() }
        val file = File(dir, "custom_bg.jpg")
        file.writeBytes(bytes)
        Logger.i("webui", "custom bg saved: ${bytes.size / 1024}KB -> ${file.absolutePath}")
        // data URL 直接给页面：MIME 取解码出的真实类型（png/webp 都行，别硬编码 jpeg）。
        val mime = bounds.outMimeType?.takeIf { it.startsWith("image/") } ?: "image/jpeg"
        val url = "data:$mime;base64," +
            android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        return Picked(file.absolutePath, url)
    }

    /** 本地背景图文件（`files/bilipnp/custom_bg.jpg`）；`MenuBridge.wallpaper()` 的 0 号来源。 */
    fun backgroundFile(ctx: Context): File = File(File(ctx.filesDir, "bilipnp"), "custom_bg.jpg")

    /** 删除本地背景图（「恢复默认」等场景）。 */
    fun clear(ctx: Context) {
        runCatching { backgroundFile(ctx).delete() }
    }
}
