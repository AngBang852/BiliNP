package com.bilipnp.app.feature.roam

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * 「长按封面保存封面」（2026-12-11 用户）。
 *
 * ## 宿主结构（9.21 真机取证）
 *
 * 首页长按卡片弹出的「更多」菜单是 **原生** `BottomSheetDialogFragment`：
 * `com.bilibili.pegasus.feedbackdialog.FeedbackDialogFragmentV5`，菜单项为
 * 「添加至稍后再看 / 不感兴趣：当前视频 / UP / 我的世界」。
 * 它的内容虽然是 `ComposeView`（构造里 `setContent`），但**外层容器是原生 View**，
 * 所以我们不碰 Compose：在弹窗的 decor 上叠一颗自己的按钮即可。
 *
 * 封面地址来自 fragment 的两个 `String` 字段（构造参数 `(String, String, Z)` 直接赋值），
 * 运行时挑出 `http` 开头的那一个；拿不到就静默不显示按钮。
 *
 * ## 行为
 *
 * 开关打开后，长按首页封面 → 弹窗底部出现「保存封面」→ 点击下载并写进系统「下载」目录
 * （API 29+ 走 MediaStore.Downloads，旧系统写公共 Downloads 目录）。
 *
 * 红线：开关默认关；任何反射/网络失败都只 toast，不影响宿主菜单本身。
 */
internal object CoverSaveFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 254
    private const val SIG = "pegasus.feedbackdialog#onViewCreated"
    private const val SITE_LONG = 255
    private const val SIG_LONG = "framework.view#performLongClick"
    private const val FRAGMENT = "com.bilibili.pegasus.feedbackdialog.FeedbackDialogFragmentV5"
    private const val TAG = "cover_save"

    /** 保存目录：下载/BiliNP（模块自己的专属文件夹，和别的功能共用同一处）。 */
    private const val FOLDER = "BiliNP"

    fun enabled(): Boolean = Prefs.bool(Prefs.K_ROAM_SAVE_COVER)

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(FRAGMENT, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "$FRAGMENT not in host classloader")
            return
        }
        val method = pickLifecycle(cls)
        if (method == null) {
            HookRegistry.register(F, SITE, SIG, true, false, "no onViewCreated/onStart on $FRAGMENT")
            return
        }
        val ok = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val result = chain.proceed()
                    runCatching { attach(chain.thisObject, chain.args.getOrNull(0)) }
                    result
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, SITE, SIG, true, ok,
            reason = if (ok) "${method.name} -> 保存封面 pill on feedback sheet" else "hook() rejected",
        )
        Logger.i("roam", "cover_save arm=${method.name} armed=$ok")
        installLongPress(xp)
    }

    /** 长按那一刻把卡片上的封面抓成位图（弹窗自己不带封面地址）。 */
    private fun installLongPress(xp: XposedInterface) {
        val m = runCatching { View::class.java.getDeclaredMethod("performLongClick") }.getOrNull()
        if (m == null) {
            HookRegistry.register(F, SITE_LONG, SIG_LONG, false, false, "View#performLongClick not resolvable")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_LONG, SIG_LONG))
                .intercept { chain ->
                    val view = chain.thisObject as? View
                    if (view != null && enabled()) runCatching { captureCover(view) }
                    chain.proceed()
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, SITE_LONG, SIG_LONG, true, ok,
            reason = if (ok) "View#performLongClick -> snapshot cover bitmap" else "hook() rejected",
        )
        Logger.i("roam", "cover_save arm=longpress armed=$ok")
    }

    private fun pickLifecycle(cls: Class<*>): java.lang.reflect.Method? {
        val viewBundle = runCatching {
            cls.getDeclaredMethod("onViewCreated", View::class.java, android.os.Bundle::class.java)
        }.getOrNull()
        if (viewBundle != null) return viewBundle
        return runCatching { cls.getDeclaredMethod("onStart") }.getOrNull()
    }

    /** 弹窗出现后：读出封面地址，在 decor 上叠一颗「保存封面」按钮。 */
    private fun attach(fragment: Any?, firstArg: Any?) {
        if (fragment == null) return
        if (com.bilipnp.app.BuildConfig.DEBUG) {
            Logger.i("roam", "cover_save attach enabled=${enabled()} arg=${firstArg?.javaClass?.simpleName}")
        }
        if (!enabled()) return
        val view = (firstArg as? View) ?: runCatching {
            fragment.javaClass.getMethod("getView").invoke(fragment) as? View
        }.getOrNull() ?: return
        val ctx = view.context ?: return
        if (com.bilipnp.app.BuildConfig.DEBUG) {
            val chain = StringBuilder()
            var node: View? = view
            var depth = 0
            while (node != null && depth < 10) {
                val lp = node.layoutParams
                chain.append(node.javaClass.simpleName)
                    .append('#').append(runCatching { node.id }.getOrDefault(0))
                    .append(' ').append(node.width).append('x').append(node.height)
                    .append(" lp=").append(lp?.width).append('x').append(lp?.height)
                    .append(" | ")
                node = node.parent as? View
                depth++
            }
            Logger.i("roam", "cover_save chain $chain")
        }
        // 弹窗自身不带封面地址（构造参数与 map 里都没有），改用长按时抓到的封面位图。
        val cover = lastCover?.takeIf { System.currentTimeMillis() - it.first < 15_000 }?.second ?: return
        view.post {
            runCatching { injectRow(ctx, view, cover) }
        }
    }

    /** 长按时抓到的那张封面（位图 + 时间戳）。 */
    @Volatile private var lastCover: Pair<Long, android.graphics.Bitmap>? = null

    /**
     * 首页卡片长按：把被按的那张卡片里的封面图抓成位图。
     *
     * 宿主的更多菜单不带封面地址（`FeedbackDialogFragmentV5` 的构造参数与 map 里都没有），
     * 但封面此刻已经画在 ImageView 上，直接抓图最省事，也不依赖图片库的内部实现。
     */
    private fun captureCover(root: View) {
        val image = largestImage(root)
        if (com.bilipnp.app.BuildConfig.DEBUG) {
            Logger.i("roam", "cover_save capture cls=${root.javaClass.simpleName} image=${image?.javaClass?.simpleName}")
        }
        if (image == null) return
        if (image.width <= 0 || image.height <= 0) return
        runCatching {
            val bitmap = android.graphics.Bitmap.createBitmap(
                image.width, image.height, android.graphics.Bitmap.Config.ARGB_8888,
            )
            image.draw(android.graphics.Canvas(bitmap))
            lastCover = System.currentTimeMillis() to bitmap
        }
    }

    private fun largestImage(view: View): View? {
        var best: View? = null
        var bestArea = 0
        fun walk(v: View) {
            if (v is android.widget.ImageView && v.drawable != null) {
                val area = v.width * v.height
                if (area > bestArea) { bestArea = area; best = v }
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(view)
        return best
    }

    /** 封面地址：构造参数里两个 String，挑 http 开头的那一个；找不到就扫全部 String 字段。 */
    private fun coverUrl(fragment: Any): String? {
        val names = arrayOf("J", "K")
        for (name in names) {
            val value = stringField(fragment, name)
            if (value != null && value.startsWith("http", true)) return value
        }
        for (field in fragment.javaClass.declaredFields) {
            if (field.type != String::class.java) continue
            val value = runCatching {
                field.isAccessible = true
                field.get(fragment) as? String
            }.getOrNull()
            if (value != null && value.startsWith("http", true)) return value
        }
        if (com.bilipnp.app.BuildConfig.DEBUG) {
            val dump = names.joinToString(" ") { name ->
                "$name=${stringField(fragment, name)?.take(40).orEmpty()}"
            }
            val fields = fragment.javaClass.declaredFields.joinToString(", ") { field ->
                runCatching {
                    field.isAccessible = true
                    val value = field.get(fragment)
                    val text = when (value) {
                        null -> "null"
                        is String -> value.take(40)
                        else -> value.javaClass.simpleName
                    }
                    "${field.name}:${field.type.simpleName}=$text"
                }.getOrDefault("${field.name}:?")
            }
            val args = runCatching {
                (fragment.javaClass.getMethod("getArguments").invoke(fragment) as? android.os.Bundle)
                    ?.keySet()?.joinToString(",")
            }.getOrNull()
            val map = runCatching {
                fragment.javaClass.getDeclaredField("I").apply { isAccessible = true }
                    .get(fragment) as? Map<*, *>
            }.getOrNull()
            val mapDump = map?.entries?.joinToString(", ") { (k, v) ->
                "$k=${(v as? String)?.take(50) ?: v?.javaClass?.simpleName}"
            }
            val list = runCatching {
                fragment.javaClass.getDeclaredField("H").apply { isAccessible = true }
                    .get(fragment) as? List<*>
            }.getOrNull()
            val listDump = list?.joinToString(", ") { it?.javaClass?.simpleName ?: "null" }
            Logger.i("roam", "cover_save no-url $dump | map=$mapDump | list=$listDump | args=$args")
        }
        return null
    }

    private fun stringField(target: Any, name: String): String? = runCatching {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target) as? String
    }.getOrNull()

    /**
     * 把「保存封面」做成**和宿主菜单项一样的一行**：同样的圆角卡片底、同样的行高、
     * 左侧线性图标 + 16sp 文字。
     *
     * 宿主菜单内容是 `ComposeView`，插不进去；所以把 ComposeView 连同我们的行一起放进
     * 一个纵向容器里，整行就长在菜单的卡片内部，视觉上和原生项一致。
     */
    private fun injectRow(ctx: Context, anchor: View, cover: android.graphics.Bitmap) {
        val parent = anchor.parent as? ViewGroup ?: return
        if (parent.findViewWithTag<View>(TAG) != null) return
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val row = LinearLayout(ctx).apply {
            tag = TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(dp(16), 0, dp(16), 0)
            // 宿主分组卡片实测底色 #242628；这一行是「最后一组」的追加行，只圆下面两角。
            background = GradientDrawable().apply {
                cornerRadii = floatArrayOf(
                    0f, 0f, 0f, 0f,
                    dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat(),
                )
                setColor(0xFF242628.toInt())
            }
            isClickable = true
            isFocusable = true
        }
        val icon = hostIcon(ctx)
        if (icon != null) {
            row.addView(android.widget.ImageView(ctx).apply {
                setImageDrawable(icon)
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(14) })
        } else {
            row.addView(DownloadGlyph(ctx), LinearLayout.LayoutParams(dp(15), dp(15)).apply {
                marginEnd = dp(14)
            })
        }
        val label = TextView(ctx).apply {
            text = "保存封面"
            textSize = 14f
            setTextColor(0xFFF2F2F5.toInt())
            includeFontPadding = false
        }
        row.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.setOnClickListener { saveBitmap(ctx, cover, label) }

        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(8))
            // 分组内行与行之间那条细线（左侧留白），让这一行读起来是同一张卡的下一行。
            addView(View(ctx).apply { setBackgroundColor(0xFF2E3033.toInt()) },
                LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { marginStart = dp(16) })
            addView(row, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        // 视图链：ComposeView → FrameLayout(wrap) → CoordinatorLayout → …
        // 那个 FrameLayout 就是弹窗内容容器（圆角底色画在它上面）。做法：
        // 把 ComposeView 的高度加高一行（内容仍顶对齐，底部多出空白），
        // 再把我们这一行放进容器的**底部**——于是行落在菜单底色内部、紧贴最后一项。
        val container = anchor.parent as? ViewGroup ?: return
        val baseHeight = if (anchor.height > 0) anchor.height else anchor.measuredHeight
        if (baseHeight <= 0) return
        val rowHeight = dp(52)
        // Compose 内容底部自带约 32dp 留白；把它抵掉，这一行才真正贴住最后一项。
        val bottomPad = dp(32)
        anchor.layoutParams = (anchor.layoutParams ?: FrameLayout.LayoutParams(-1, baseHeight)).apply {
            height = baseHeight + rowHeight - bottomPad
        }
        container.addView(
            wrap,
            FrameLayout.LayoutParams(-1, rowHeight, Gravity.BOTTOM),
        )
        row.alpha = 0f
        row.animate().alpha(1f).setDuration(120L).start()
    }

    /**
     * 直接复用宿主的图标资源：按常见名字去宿主包里找 drawable，找到就用它自己的图，
     * 线宽/圆角/视觉重量和菜单里其它项天然一致；找不到才退回自绘图标。
     */
    private fun hostIcon(ctx: Context): android.graphics.drawable.Drawable? {
        val pkg = "tv.danmaku.bili"
        for (name in ICON_CANDIDATES) {
            val id = runCatching { ctx.resources.getIdentifier(name, "drawable", pkg) }.getOrDefault(0)
            if (id == 0) continue
            val drawable = runCatching { ctx.getDrawable(id) }.getOrNull() ?: continue
            runCatching { drawable.setTint(0xFFE6E6EA.toInt()) }
            if (com.bilipnp.app.BuildConfig.DEBUG) {
                Logger.i("roam", "cover_save host icon=$name")
            }
            return drawable
        }
        return null
    }

    private val ICON_CANDIDATES = listOf(
        "ic_download", "ic_file_download", "ic_action_download", "icon_download",
        "bili_ic_download", "ic_download_line", "ic_download_white", "ic_video_download",
        "ic_save", "ic_save_line", "ic_save_white", "ic_cover_save", "ic_download_cover",
        "ic_pic_download", "ic_image_download",
    )

    /** 和宿主菜单同风格的线性下载图标（托盘 + 下箭头）。 */
    private class DownloadGlyph(ctx: Context) : View(ctx) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = resources.displayMetrics.density * 1.8f
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
            color = 0xFFE6E6EA.toInt()
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w / 2f
            canvas.drawLine(cx, h * 0.12f, cx, h * 0.62f, paint)
            val path = android.graphics.Path().apply {
                moveTo(cx - w * 0.18f, h * 0.42f)
                lineTo(cx, h * 0.64f)
                lineTo(cx + w * 0.18f, h * 0.42f)
            }
            canvas.drawPath(path, paint)
            val tray = android.graphics.Path().apply {
                moveTo(w * 0.16f, h * 0.70f)
                lineTo(w * 0.16f, h * 0.88f)
                lineTo(w * 0.84f, h * 0.88f)
                lineTo(w * 0.84f, h * 0.70f)
            }
            canvas.drawPath(tray, paint)
        }
    }

    private fun saveBitmap(ctx: Context, bitmap: android.graphics.Bitmap, pill: TextView) {
        pill.isEnabled = false
        pill.text = "保存中…"
        Thread {
            val result = runCatching { writeBitmap(ctx, bitmap) }
            val activity = com.bilipnp.app.core.util.HostActivity.unwrap(ctx)
            activity?.runOnUiThread {
                val message = result.getOrElse { "保存失败：${it.javaClass.simpleName}" }
                Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
                pill.text = "保存封面"
                pill.isEnabled = true
            }
        }.apply { name = "bilinp-cover-save" }.start()
    }

    private fun writeBitmap(ctx: Context, bitmap: android.graphics.Bitmap): String {
        val name = "bilinp_cover_${System.currentTimeMillis()}.jpg"
        val bytes = java.io.ByteArrayOutputStream().use { out ->
            bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, out)
            out.toByteArray()
        }
        return write(ctx, name, bytes)
    }

    private fun write(ctx: Context, name: String, bytes: ByteArray): String {
        val mime = when (name.substringAfterLast('.')) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "image/jpeg"
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return "保存失败：无法创建文件"
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            ctx.contentResolver.update(uri, values, null, null)
            return "已保存到下载：$name"
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER)
        dir.mkdirs()
        File(dir, name).writeBytes(bytes)
        return "已保存到下载：$name"
    }

    private fun register(resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE, SIG, resolved, armed, reason)
    }
}
