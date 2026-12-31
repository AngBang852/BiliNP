package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.HttpText
import com.bilipnp.app.core.util.Bg
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.roam.GarbColorOverride
import com.bilipnp.app.feature.roam.GarbCrawler
import com.bilipnp.app.feature.roam.PendantFeature
import com.bilipnp.app.feature.roam.SkinAssets
import com.bilipnp.app.feature.roam.SkinIndex
import com.bilipnp.app.feature.roam.SkinLibraryStore
import com.bilipnp.app.feature.roam.SkinMall
import com.bilipnp.app.feature.roam.DCardLibraryStore
import com.bilipnp.app.feature.roam.ThemeApplyFeature
import com.bilipnp.app.feature.roam.ThemeImportPolicy
import com.bilipnp.app.feature.roam.ThemeRepoAction
import com.bilipnp.app.feature.roam.sync.SyncEngine
import com.bilipnp.app.ui.nativeui.PatchWaveView
import com.bilipnp.app.ui.nativeui.SyncPanel
import com.bilipnp.app.ui.nativeui.UiNode

/**
 * 「美化 → 皮肤首页」子系统（2026-12-31 审核修复 P2-2：从 BeautySubMenus.kt 整体搬出，26 个成员 / 约 740 行）。
 *
 * 内容：skinHome 页面、applySkin / deleteSkin、皮肤缩略与预览（previewImage / previewMedia /
 * showStillPreview / showVideoPreview / showImageIn）、compactDialog / addExpressiveLoading、
 * fetchBytes、refresh / doRefresh / refreshRunnable、skin…OfProps / theme…OfProps 解析等。
 * 原 BeautySubMenus 保留同名薄委托（skinHome / confirmDelete / fetchBytes / previewMedia /
 * refresh / skinDynamicOfProps / skinMotionOfProps / MAX_IMAGE_BYTES / MAX_MOTION_BYTES）。
 */
internal object BeautySkinHome {

    internal const val MAX_IMAGE_BYTES = 32L * 1024 * 1024

    internal const val MAX_MOTION_BYTES = 256L * 1024 * 1024


    internal fun refresh() {
        // 2026-11-10：**合并短时间内的多次刷新**。
        // 用户报「一直跳动」：异步任务（抓详情 / 拉列表 / 应用主题）常常在几十毫秒内
        // 连着触发好几次 refresh，每次都整页重建 → 卡片弹簧动画重播、滚动位置回弹，
        // 视觉上就是"页面在跳"。这里合成一次，120ms 内只重建一回。
        runCatching {
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            main.removeCallbacks(refreshRunnable)
            main.postDelayed(refreshRunnable, 120)
        }.onFailure {
            // 极端情况（没有 Looper）：退回同步刷新，功能优先
            doRefresh()
        }
    }


    private val refreshRunnable = Runnable { doRefresh() }


    private fun doRefresh() {
        // 2026-11-10：WebUI 页必须让宿主重取节点，否则翻页要退出重进
        runCatching {
            com.bilipnp.app.ui.nativeui.NativeMenuActions.current?.onRefreshRequested?.invoke()
        }
        // 2026-12-31：hook 仍在 BeautySubMenus（@Volatile var，同文件声明在同一行，闭包分析漏了它）。
        runCatching { BeautySubMenus.hook?.invoke() }
    }


    /** 图片预览框（2026-11-10）：支持 http 与 data: base64。 */
    internal fun previewImage(ctx: Context, url: String) {
        if (url.isBlank()) {
            MenuKit.toast(ctx, "没有可预览的图片")
            return
        }
        val iv = android.widget.ImageView(ctx).apply {
            adjustViewBounds = true
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setPadding(24, 24, 24, 24)
        }
        val dialog = android.app.AlertDialog.Builder(
            ctx, com.bilipnp.app.core.util.dialogThemeOf(ctx),
        )
            .setTitle("预览")
            .setView(iv)
            .setNegativeButton("关闭", null)
            .create()
        dialog.show()
        Bg.io {
            val bmp = runCatching {
                val bytes = fetchBytes(url, 10_000, MAX_IMAGE_BYTES) ?: return@runCatching null
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
            if (bmp != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    iv.setImageBitmap(bmp)
                }
            }
        }
    }

    /**
     * 删除确认框（2026-11-10）：带「彻底删除本地文件」勾选框。
     *
     * 勾上 → 连同本地文件一起删；不勾 → 只从列表移除。
     */

    internal fun confirmDelete(ctx: Context, what: String, onDone: (Boolean) -> Unit) {
        val host = com.bilipnp.app.core.util.dialogThemeOf(ctx)
        val px = { v: Int -> com.bilipnp.app.ui.nativeui.NativeUi.px(ctx, v) }
        // ★
        //   ① 「删除框位置不对，没有和文字对齐、挨着」——带 text 的 CheckBox 在宿主主题下
        //      按钮/文字基线各走各的，再加 48px 左内边距，看起来勾选框缩在左边、文字很远；
        //   ② 「删除框和文字都没和上面的标题对齐」——对话框内容面板的左右内边距与标题
        //      不是同一个值，固定 padding 对不齐。
        //   现在：CheckBox(无文字) + TextView 横向行，垂直居中、6dp 间距；对话框 show 之后
        //   用标题（android.R.id.alertTitle）的窗口 X 与行的窗口 X 求差，整体 translationX
        //   对齐 —— 不依赖具体主题的 padding 数值。
        val check = android.widget.CheckBox(
            com.bilipnp.app.ui.nativeui.UiTheme.controlContext(ctx),
        ).apply {
            text = ""
            minimumWidth = px(24)
            minimumHeight = px(24)
            buttonTintList = com.bilipnp.app.ui.nativeui.FeatureOverview.checkedColors(ctx)
        }
        val label = android.widget.TextView(ctx).apply {
            text = "彻底删除本地文件"
            textSize = 14f
            setTextColor(com.bilipnp.app.ui.nativeui.UiTheme.text(ctx))
        }
        val box = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = px(48)
            setPadding(0, px(4), 0, 0)
            addView(check, android.widget.LinearLayout.LayoutParams(px(24), px(24)))
            addView(
                label,
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = px(6) },
            )
            setOnClickListener { check.performClick() }
        }
        // 弹框本身可能失败（ctx 不是 Activity /
        // 主题不兼容），原来被 runCatching 吞掉，什么都不发生。
        // 现在：弹不出来就按「只从列表移除」直接执行，保证删除一定生效。
        val shown = runCatching {
            val dialog = android.app.AlertDialog.Builder(ctx, host)
                .setTitle("删除「$what」")
                .setView(box)
                .setPositiveButton("删除") { _, _ -> onDone(check.isChecked) }
                .setNegativeButton("取消", null)
                .create()
            dialog.setOnShowListener {
                // 布局完成后再对齐：标题的左缘（窗口坐标）− 行的左缘 = 需要平移的距离。
                box.post {
                    runCatching {
                        // AlertDialog 的标题 id 是 framework 内部的 `alertTitle`（不在
                        // android.R.id 里），运行时按名字查；查不到再退回公开的 android.R.id.title。
                        val res = ctx.resources
                        val titleId = res.getIdentifier("alertTitle", "id", "android")
                            .takeIf { it != 0 } ?: android.R.id.title
                        val title = dialog.findViewById<android.view.View>(titleId)
                        if (title != null && title.width > 0) {
                            val t = IntArray(2); title.getLocationInWindow(t)
                            val b = IntArray(2); box.getLocationInWindow(b)
                            val delta = t[0] - b[0]
                            if (delta != 0) box.translationX = delta.toFloat()
                        }
                    }
                }
            }
            dialog.show()
            true
        }.getOrDefault(false)
        if (!shown) onDone(false)
    }


    /**
     * 大图预览：**静图与动图共用一套框**（2026-12-06
     * 「我的主题启动图页点缩略图应该要能和收藏集一样显示大图来看包括静图动图」）。
     *
     * - `motionUrl` 空 → 静态大图（[showImageIn] 异步解码，支持 data:/file:///http）；
     * - `motionUrl` 非空 → [compactDialog] 里放 `VideoView` 循环播放，静音；
     *   播不了（签名过期 / CDN 拒绝）退回 [stillUrl] 并提示重开收藏集刷新签名。
     *
     * @param title 预览框顶部标题（卡名 / 启动图名）
     * @param stillUrl 静图地址（动图的首帧也走这里兜底）
     */
    internal fun previewMedia(ctx: Context, title: String, stillUrl: String, motionUrl: String) {
        Logger.i(
            "roam",
            "preview media title=" + title + " motion=" + motionUrl.takeLast(80) +
                " still=" + stillUrl.take(40),
        )
        val still = stillUrl.ifBlank { motionUrl }
        if (motionUrl.isBlank()) {
            showStillPreview(ctx, title, still)
            return
        }
        // file:// / data: 直接交给 VideoView；http(s) 先带 UA/Referer 下载到缓存，
        // 避免 VideoView 裸请求被 CDN 403（-11「点开只显示静图」）。
        if (!motionUrl.startsWith("http")) {
            showVideoPreview(ctx, title, still, motionUrl)
            return
        }
        val cache = java.io.File(
            ctx.cacheDir,
            "preview_motion_" + Integer.toHexString(motionUrl.hashCode()) + ".mp4",
        )
        if (cache.isFile && cache.length() >= 4096L) {
            showVideoPreview(ctx, title, still, "file://" + cache.absolutePath)
            return
        }
        // ★ 2026-12-24：需要下载动图时先弹出预览框显示 M3 Expressive LoadingIndicator，
        //   下载完再切到播放（之前下载期间没有任何反馈，像点了没反应）。
        val act0 = com.bilipnp.app.core.util.HostActivity.resolve(ctx)
        val loadingDlg = java.util.concurrent.atomic.AtomicReference<CompactDialog?>(null)
        if (act0 != null) {
            val shown = java.util.concurrent.CountDownLatch(1)
            act0.runOnUiThread {
                runCatching {
                    val dlg = compactDialog(act0, title)
                    addExpressiveLoading(act0, dlg.body)
                    dlg.show()
                    loadingDlg.set(dlg)
                }
                shown.countDown()
            }
            runCatching { shown.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS) }
        }
        Bg.io {
            val bytes = fetchBytes(motionUrl, 60_000, MAX_MOTION_BYTES)
            loadingDlg.get()?.let { d -> act0?.runOnUiThread { runCatching { d.dismiss() } } }
            if (bytes == null || bytes.size < 4096) {
                MenuKit.toast(ctx, "动图下载失败（签名可能已过期），只显示首帧；重开收藏集刷新签名")
                showStillPreview(ctx, title, still)
                return@io
            }
            runCatching { cache.writeBytes(bytes) }
            if (cache.isFile && cache.length() >= 4096L) {
                showVideoPreview(ctx, title, still, "file://" + cache.absolutePath)
            } else {
                showStillPreview(ctx, title, still)
            }
        }
    }


    /** 静态大图预览（紧凑框；拿不到 Activity 时退回系统预览）。 */
    private fun showStillPreview(ctx: Context, title: String, still: String) {
        val act0 = com.bilipnp.app.core.util.HostActivity.resolve(ctx)
        if (act0 == null) {
            previewImage(ctx, still)
            return
        }
        act0.runOnUiThread {
            runCatching {
                val dlg = compactDialog(act0, title)
                dlg.show()
                showImageIn(dlg, still)
            }.onFailure { previewImage(ctx, still) }
        }
    }


    /** 动图预览：TextureView + MediaPlayer（与启动图覆盖层同一套，避免 VideoView 在弹窗里报 what=1）。 */
    private fun showVideoPreview(ctx: Context, title: String, still: String, motionUrl: String) {
        val act = com.bilipnp.app.core.util.HostActivity.resolve(ctx) ?: run {
            previewImage(ctx, still)
            return
        }
        act.runOnUiThread {
            runCatching {
                val dlg = compactDialog(act, title)
                val tv = android.view.TextureView(act).apply { isOpaque = false }
                // ★ 2026-12-11：body 是 wrap_content，子 View 用 MATCH_PARENT 高度会量成 0，
                //   TextureView/VideoView 拿不到 Surface，MediaPlayer 直接 what=1。
                //   这里给视频一个明确的封顶高度（与 compactDialog 的 62% 上限一致）。
                val videoH = (act.resources.displayMetrics.heightPixels * 0.62f).toInt()
                // ★ 2026-12-24：缓冲/准备期间显示打包同款 M3 Expressive LoadingIndicator，首帧就绪后淡入画面。
                val stage = android.widget.FrameLayout(act)
                tv.alpha = 0f
                stage.addView(tv, android.widget.FrameLayout.LayoutParams(-1, -1))
                dlg.body.addView(stage, android.widget.FrameLayout.LayoutParams(-1, videoH))
                val loading = addExpressiveLoading(act, stage, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
                val mp = android.media.MediaPlayer()
                val released = java.util.concurrent.atomic.AtomicBoolean(false)
                fun release() {
                    if (released.compareAndSet(false, true)) {
                        runCatching { mp.release() }
                    }
                }
                var fellBack = false
                fun fallback(what: Int) {
                    Logger.w("roam", "preview video error what=$what")
                    if (fellBack) return
                    fellBack = true
                    loading.wave.setRunning(false)
                    tv.visibility = android.view.View.GONE
                    MenuKit.toast(ctx, "动图播放失败，已切换到首帧（可重开收藏集刷新签名）")
                    showImageIn(dlg, still)
                    release()
                }
                tv.surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(
                        surface: android.graphics.SurfaceTexture,
                        width: Int,
                        height: Int,
                    ) {
                        if (released.get()) return
                        runCatching {
                            mp.setSurface(android.view.Surface(surface))
                            val uri = android.net.Uri.parse(motionUrl)
                            when (uri.scheme) {
                                "file" -> mp.setDataSource(uri.path)
                                "content" -> mp.setDataSource(act, uri)
                                else -> mp.setDataSource(motionUrl)
                            }
                            mp.isLooping = true
                            mp.setVolume(0f, 0f)
                            mp.setOnPreparedListener { p ->
                                runCatching { p.start() }
                                loading.wave.setRunning(false)
                                loading.box.visibility = android.view.View.GONE
                                if (com.bilipnp.app.ui.nativeui.UiPrefs.motionOn()) {
                                    tv.animate().alpha(1f).setDuration(240L)
                                        .setInterpolator(android.view.animation.PathInterpolator(0.05f, 0.7f, 0.1f, 1f)).start()
                                } else tv.alpha = 1f
                            }
                            mp.setOnErrorListener { _, what, extra ->
                                Logger.w("roam", "preview video error what=$what extra=$extra")
                                fallback(what)
                                true
                            }
                            mp.prepareAsync()
                        }.onFailure {
                            Logger.w("roam", "preview video open failed " + it.javaClass.simpleName)
                            fallback(-1)
                        }
                    }

                    override fun onSurfaceTextureSizeChanged(
                        surface: android.graphics.SurfaceTexture,
                        width: Int,
                        height: Int,
                    ) = Unit

                    override fun onSurfaceTextureDestroyed(surface: android.graphics.SurfaceTexture): Boolean {
                        loading.wave.setRunning(false)
                        release()
                        return true
                    }

                    override fun onSurfaceTextureUpdated(surface: android.graphics.SurfaceTexture) = Unit
                }
                dlg.dialog.setOnDismissListener { loading.wave.setRunning(false); release() }
                dlg.show()
            }.onFailure {
                previewImage(ctx, still)
            }
        }
    }

    // ---- 紧凑预览框（2026-12-05） --------------------------------------------


    /** 预览框：高度封顶、圆角、跟随界面风格，不是全屏。 */
    private class CompactDialog(
        val dialog: android.app.Dialog,
        val body: android.widget.FrameLayout,
    ) {
        fun show() = dialog.show()
        fun dismiss() = runCatching { dialog.dismiss() }
    }


    private fun compactDialog(act: android.app.Activity, title: String): CompactDialog {
        val dm = act.resources.displayMetrics
        val maxH = (dm.heightPixels * 0.62f).toInt()
        val maxW = (dm.widthPixels * 0.9f).toInt()

        val dialog = android.app.Dialog(act, com.bilipnp.app.core.util.dialogThemeOf(act))
        val root = android.widget.LinearLayout(act).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val pad = (12 * dm.density).toInt()
            setPadding(pad, pad, pad, pad)
            background = com.bilipnp.app.ui.nativeui.UiTheme.pill(
                act, com.bilipnp.app.ui.nativeui.UiTheme.container(act), 0,
            )
        }
        if (title.isNotBlank()) {
            root.addView(
                com.bilipnp.app.ui.nativeui.NativeUi.text(
                    act, title,
                    com.bilipnp.app.ui.nativeui.UiTokens.FS_SM,
                    com.bilipnp.app.ui.nativeui.NativeUi.Tone.MUTED,
                ).apply { setPadding(0, 0, 0, (8 * dm.density).toInt()) },
            )
        }
        // 高度封顶：超过 62% 屏高就裁到 62%，保持宽高比由 scaleType 处理
        val body = object : android.widget.FrameLayout(act) {
            override fun onMeasure(w: Int, h: Int) {
                super.onMeasure(
                    w,
                    android.view.View.MeasureSpec.makeMeasureSpec(maxH, android.view.View.MeasureSpec.AT_MOST),
                )
            }
        }
        root.addView(body, android.widget.LinearLayout.LayoutParams(-1, -2))
        val close = com.bilipnp.app.ui.nativeui.NativeUi.text(
            act, "关闭",
            com.bilipnp.app.ui.nativeui.UiTokens.FS_SM,
            com.bilipnp.app.ui.nativeui.NativeUi.Tone.ACCENT, bold = true,
        ).apply {
            gravity = android.view.Gravity.END
            val p = (10 * dm.density).toInt()
            setPadding(p, p, 0, 0)
            isClickable = true
            setOnClickListener { runCatching { dialog.dismiss() } }
        }
        root.addView(close)
        dialog.setContentView(root)
        dialog.window?.setLayout(maxW, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.window?.setGravity(android.view.Gravity.CENTER)
        return CompactDialog(dialog, body)
    }


    /** 预览框加载态持有者：占位容器 + 打包同款 M3 Expressive LoadingIndicator。 */
    private class LoadingHolder(val box: android.widget.FrameLayout, val wave: PatchWaveView)


    /**
     * 预览框加载态（2026-12-24）：复用「打包」页的 [PatchWaveView]（Material 3 Expressive
     * LoadingIndicator：7 形状弹簧 morph + 匀速旋转，颜色跟 UiTheme.primary），居中显示。
     * [heightPx] 默认 120dp 占位；视频舞台传 MATCH_PARENT 时铺满舞台、形状仍居中。
     */
    private fun addExpressiveLoading(
        ctx: Context,
        parent: android.view.ViewGroup,
        heightPx: Int = (120 * ctx.resources.displayMetrics.density).toInt(),
    ): LoadingHolder {
        val box = android.widget.FrameLayout(ctx)
        val wave = PatchWaveView(ctx).apply {
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.CENTER,
            )
        }
        box.addView(wave)
        parent.addView(box, android.widget.FrameLayout.LayoutParams(-1, heightPx))
        wave.setRunning(true)
        return LoadingHolder(box, wave)
    }


    /**
     * 在预览框里放一张静态图（异步解码）：加载期间显示 [PatchWaveView]（与打包页同一个
     * M3 Expressive LoadingIndicator），图到位后停掉动画、图片做一次淡入 + 轻微放大的
     * Expressive 过渡；解码失败则停动画并提示「图片加载失败」，不会一直转圈。
     */
    private fun showImageIn(dlg: CompactDialog, url: String) {
        if (url.isBlank()) return
        val act = dlg.dialog.context
        dlg.body.removeAllViews()
        val loading = addExpressiveLoading(act, dlg.body)
        val iv = android.widget.ImageView(act).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            visibility = android.view.View.GONE
        }
        dlg.body.addView(iv, android.widget.FrameLayout.LayoutParams(-1, -2))
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        Bg.io {
            val bmp = runCatching {
                val bytes = fetchBytes(url, 10_000, MAX_IMAGE_BYTES) ?: return@runCatching null
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
            main.post {
                if (iv.parent == null) return@post // 已被新的预览替换
                runCatching {
                    loading.wave.setRunning(false)
                    if (bmp != null) {
                        iv.setImageBitmap(bmp)
                        iv.visibility = android.view.View.VISIBLE
                        loading.box.visibility = android.view.View.GONE
                        if (com.bilipnp.app.ui.nativeui.UiPrefs.motionOn()) {
                            iv.alpha = 0f; iv.scaleX = 0.92f; iv.scaleY = 0.92f
                            iv.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(280L)
                                .setInterpolator(android.view.animation.PathInterpolator(0.05f, 0.7f, 0.1f, 1f))
                                .start()
                        } else {
                            iv.alpha = 1f; iv.scaleX = 1f; iv.scaleY = 1f
                        }
                    } else {
                        loading.box.removeAllViews()
                        loading.box.addView(
                            com.bilipnp.app.ui.nativeui.NativeUi.text(
                                act, "图片加载失败", 14f, com.bilipnp.app.ui.nativeui.NativeUi.Tone.MUTED,
                            ),
                            android.widget.FrameLayout.LayoutParams(-2, -2, android.view.Gravity.CENTER),
                        )
                    }
                }
            }
        }
    }


    /**
     * 取字节：`data:` / `file://` / http(s) 三种都能读（2026-12-06 抽出来给动图复用）。
     *
     * http 带 UA + Referer，与「保存到相册」同一套头 —— 裸 `openStream()` 会被
     * `i0.hdslb.com` / `upos-*` 的部分路径拒掉。
     *
     * @return null = 读失败（非 2xx / 网络异常 / 空 body）
     */
    internal fun fetchBytes(
        url: String,
        timeoutMs: Int = 10_000,
        maxBytes: Long = MAX_IMAGE_BYTES,
    ): ByteArray? = runCatching {
        when {
            url.startsWith("data:") -> {
                val encoded = url.substringAfter(',', "")
                // Base64 编码长度约 4/3，先做长度预检，避免超大数据先解码再占内存。
                if (encoded.length.toLong() > maxBytes * 4L / 3L + 16L) return null
                val decoded = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
                if (decoded.size.toLong() > maxBytes) return null
                decoded
            }
            url.startsWith("file://") -> {
                val file = java.io.File(url.removePrefix("file://"))
                file.inputStream().use {
                    com.bilipnp.app.core.util.SafeIo.readBytesCapped(it, maxBytes)
                }
            }
            else -> {
                val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                    setRequestProperty("Referer", "https://www.bilibili.com/")
                }
                try {
                    if (conn.responseCode !in 200..299) return null
                    conn.inputStream.use {
                        com.bilipnp.app.core.util.SafeIo.readBytesCapped(it, maxBytes)
                    }
                } finally {
                    conn.disconnect()
                }
            }
        }
    }.getOrNull()


    /**
     * 「皮肤」子页（2026-12-06 重排：对齐启动图页）。
     *
     * 「做我的主题里的皮肤页的项目的缩略图显示，皮肤页改成和启动页一样的
     * 下面显示列表有应用有删除，上面显示当前应用的皮肤。」
     *
     * 布局：
     * 1. 顶部开关（启用自制主题）；
     * 2. **当前应用的皮肤**：缩略图 + 名字（没有可显示的主题时不占位）；
     * 3. **列表放最下面**：每套皮肤一行缩略图 + 名字 + 「应用」「删除」两个按钮。
     *
     * 缩略图取值：`GarbImageKeys.cover("skin", properties)`，优先 `image_preview`，
     * 其次 `image_cover`、`head_bg`（与装扮详情页同一套口径）。
     */
    fun skinHome(ctx: Context, cl: ClassLoader): List<UiNode> {
        val nodes = ArrayList<UiNode>()
        nodes.add(UiNode.Switch(
            title = "启用本地主题",
            key = Prefs.K_ROAM_SKIN,
            summary = "",
            read = { Prefs.bool(Prefs.K_ROAM_SKIN) },
            write = { Prefs.putLocal(Prefs.K_ROAM_SKIN, it) },
        ))
        // ★ 2026-12-06：历史条目自愈 —— 修复前从「装扮库 → 皮肤」应用的记录
        //   名字是空的（显示成 `装扮#63784`）、JSON 是 Garb 形态（取不到缩略图）。
        //   走后台线程（要解析几 MB 的本地索引），改完由 hook 触发一次重绘。
        runCatching { com.bilipnp.app.feature.roam.ThemeLibrary.upgradeAsync(ctx) }
        val items = com.bilipnp.app.feature.roam.ThemeLibrary.items()
        val currentName = runCatching {
            com.bilipnp.app.feature.roam.ThemeLibrary.currentName(ctx)
        }.getOrDefault("")
        // ---- 导入主题入口（2026-12-06 从美化页顶层移进来；放在当前皮肤上面）----
        nodes.add(
            UiNode.Nav(
                title = "导入主题",
                key = "beauty:skin_import",
                summary = "粘贴或选文件导入，导入后到「本地装扮」里切换",
                pageId = MenuKit.PAGE_THEME_IMPORT,
            ),
        )
        // ---- 当前应用的皮肤 ----
        val currentThumb = currentSkinThumb(ctx, items, currentName)
        if (currentThumb.second.isNotBlank() || currentName.isNotBlank()) {
            // ★ 2026-12-24：当前主题也标动态/静态，点缩略图可看大图（动态主题播动图）。
            val curItem = items.firstOrNull { it.name == currentName }
            val curMotion = curItem?.let { themeMotionOf(it.json) }.orEmpty()
            val curDynamic = curItem?.let { themeDynamicOf(it.json) } ?: runCatching {
                val g = org.json.JSONObject(Prefs.string(com.bilipnp.app.feature.roam.ThemeApplyFeature.K_ROAM_THEME_GARB))
                val v = g.optString("headMineBgAnimatorPath").trim()
                v.startsWith("http") || v.startsWith("file:")
            }.getOrDefault(false)
            nodes.add(
                UiNode.Thumb(
                    title = "当前主题皮肤",
                    key = "beauty:skin_current",
                    summary = currentName.ifBlank { "未命名" } + " · " + (if (curDynamic) "动态主题" else "静态主题"),
                    url = currentThumb.second,
                    preview = {
                        previewMedia(
                            ctx, currentName.ifBlank { "当前主题皮肤" },
                            currentThumb.second.ifBlank { curMotion }, curMotion,
                        )
                    },
                    items = emptyList(),
                ),
            )
        }
        // ---- 下面：本地主题列表 ----
        if (items.isEmpty()) {
            nodes.add(UiNode.Note("本地还没有保存的主题"))
        } else {
            nodes.add(UiNode.Note("本地主题库（" + items.size + "）"))
            for (item in items) {
                // ★ 2026-12-24：本地主题库同样区分动态 / 静态主题，点缩略图看大图（动态主题播动图）。
                val thumbUrl = item.thumb.ifBlank { skinThumbOf(item.json) }
                val motion = themeMotionOf(item.json)
                val dynamic = themeDynamicOf(item.json)
                val summary = listOf(
                    if (item.name == currentName) "当前应用" else "",
                    if (dynamic) "动态主题" else "静态主题",
                ).filter { it.isNotEmpty() }.joinToString(" · ")
                nodes.add(
                    UiNode.Thumb(
                        title = item.name,
                        key = "beauty:skin_row:" + item.name.hashCode(),
                        summary = summary,
                        // ★ 2026-12-06：优先用入库时算好的 thumb（Garb 形态也能取到图），
                        //   再退回按 JSON 现算。
                        url = thumbUrl,
                        preview = { previewMedia(ctx, item.name, thumbUrl.ifBlank { motion }, motion) },
                        items = listOf(
                            UiNode.Buttons.Item(label = "应用") { applySkin(ctx, item) },
                            UiNode.Buttons.Item(label = "删除", danger = true) {
                                deleteSkin(ctx, item)
                            },
                        ),
                    ),
                )
            }
        }
        return nodes
    }


    /** 应用一套本地主题（下载资源 → 写 theme_json / garb）。 */
    private fun applySkin(ctx: Context, item: com.bilipnp.app.feature.roam.ThemeLibrary.Item) {
        MenuKit.toast(ctx, "正在应用「" + item.name + "」…")
        // ★ 2026-12-06：历史条目里有「Garb 形态」的记录（没有 properties），
        //   ThemeApplyFeature.apply 对它只会回一句「既没有 package_url 也没有 properties」。
        //   这类条目按 id 走本地索引 / 联网抓详情重放，别让列表里的「应用」变成死按钮。
        val hasProps = runCatching {
            val root = org.json.JSONObject(item.json)
            val eq = root.optJSONObject("user_equip") ?: root
            eq.optJSONObject("properties") != null || eq.optJSONObject("data") != null
        }.getOrDefault(false)
        if (!hasProps && item.id > 0L) {
            Bg.io {
                val msg = com.bilipnp.app.feature.roam.ThemeRepoAction
                    .applyById(ctx, item.id, item.name)
                MenuKit.toast(ctx, msg)
                refresh()
            }
            return
        }
        // ThemeApplyFeature.apply 自带后台线程，完成回调里再提示真实结果；
        // 旧实现用外层 Thread 包住，提示会在下载开始时就提前弹出（假“已应用”）。
        com.bilipnp.app.feature.roam.ThemeApplyFeature.apply(ctx, item.json) { msg ->
            MenuKit.toast(ctx, msg)
            refresh()
        }
    }


    /**
     * 从一份主题 JSON 里取皮肤缩略图。
     *
     * `ThemeLibrary` 存的是规范化后的 `{"user_equip":{...}}`，`properties` 可能在
     * `user_equip` 下，也可能直接是裸装扮对象；都兼容。
     *
     * ★ 2026-12-06：统一交给 `ThemeThumb` —— 它还认得**Garb 形态**
     *   （`headBgPath` 等），而这里原来只找 `properties`，
     *   从「装扮库 → 皮肤」应用后回存的记录因此恒为灰块。
     */
    private fun skinThumbOf(json: String): String =
        runCatching { com.bilipnp.app.feature.roam.ThemeThumb.of(json) }.getOrDefault("")


    /**
     * 当前生效皮肤的缩略图（名字 + URL）。
     *
     * 先按名字在主题库里找；找不到再读当前生效的 garb JSON（`roam.theme_garb`）
     * 里的头图字段 —— 从「本地装扮库」应用的主题不会进 `roam.theme_json`，
     * 但 `ThemeLibrary.currentName(ctx)` 能拿到它的名字。
     */
    private fun currentSkinThumb(
        ctx: Context,
        items: List<com.bilipnp.app.feature.roam.ThemeLibrary.Item>,
        currentName: String,
    ): Pair<String, String> {
        val matched = items.firstOrNull { it.name == currentName }
        if (matched != null) {
            val url = matched.thumb.ifBlank { skinThumbOf(matched.json) }
            if (url.isNotBlank()) return currentName to url
        }
        // 从「本地装扮库」应用的主题不进主题库清单时，直接读当前生效的 Garb JSON。
        // ★ 2026-12-06：交给 ThemeThumb —— 它同时认 properties 与 Garb 两种形态。
        val garbRaw = Prefs.string(com.bilipnp.app.feature.roam.ThemeApplyFeature.K_ROAM_THEME_GARB)
        val url = runCatching {
            com.bilipnp.app.feature.roam.ThemeThumb.of(garbRaw)
        }.getOrDefault("")
        return currentName to url
    }


    /** 删除一条本地主题（2026-11-10：从列表里点名字后面的「删除」）。 */
    private fun deleteSkin(ctx: Context, item: com.bilipnp.app.feature.roam.ThemeLibrary.Item) {
        val name = item.name
        val show = {
            confirmDelete(ctx, name) { delFiles ->
                val ok = runCatching {
                    com.bilipnp.app.feature.roam.ThemeLibrary.delete(item)
                }.getOrDefault(false)
                MenuKit.toast(
                    ctx,
                    if (!ok) "删除失败"
                    else if (delFiles) "已彻底删除「" + name + "」"
                    else "已从列表移除",
                )
                refresh()
            }
        }
        // WebUI 的桥回调不一定在主线程 —— 弹框必须先回主线程。
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) show()
        else android.os.Handler(android.os.Looper.getMainLooper()).post { show() }
    }

    // ---- 启动图 -----------------------------------------------------------


    /** 主题皮肤 properties 的动图地址：优先 `head_myself_mp4_bg`，否则取 `head_myself_mp4_bg_list`（JSON 字符串数组）里第一条 http。 */
    internal fun skinMotionOfProps(props: org.json.JSONObject?): String {
        if (props == null) return ""
        val direct = props.optString("head_myself_mp4_bg").trim()
        if (direct.startsWith("http") || direct.startsWith("file:")) return direct
        val list = props.optString("head_myself_mp4_bg_list").trim()
        if (list.startsWith("[")) {
            val arr = runCatching { org.json.JSONArray(list) }.getOrNull() ?: return ""
            for (i in 0 until arr.length()) {
                val u = arr.optString(i).trim()
                if (u.startsWith("http")) return u
            }
        }
        return ""
    }


    /** 主题皮肤是否动态：我的页背景有 mp4，或底栏图标有动画（`tail_icon_ani=true`）。 */
    internal fun skinDynamicOfProps(props: org.json.JSONObject?): Boolean =
        props != null && (skinMotionOfProps(props).isNotEmpty() || props.optBoolean("tail_icon_ani", false))


    /** 主题库条目 JSON（`user_equip` 形态或 Garb 形态）里取 properties；Garb 形态返回 null。 */
    private fun themePropsOf(json: String): org.json.JSONObject? = runCatching {
        val root = org.json.JSONObject(json)
        val eq = root.optJSONObject("user_equip") ?: root
        eq.optJSONObject("properties") ?: eq.optJSONObject("data")
    }.getOrNull()


    /** 主题库条目 JSON 的动图地址；Garb 形态退回 `headMineBgAnimatorPath`。 */
    private fun themeMotionOf(json: String): String {
        val props = themePropsOf(json)
        if (props != null) return skinMotionOfProps(props)
        return runCatching {
            val root = org.json.JSONObject(json)
            val eq = root.optJSONObject("user_equip") ?: root
            val v = eq.optString("headMineBgAnimatorPath").trim()
            if (v.startsWith("http") || v.startsWith("file:")) v else ""
        }.getOrDefault("")
    }


    /** 主题库条目是否动态主题（Garb 形态没有 tail_icon_ani，只看动图地址）。 */
    private fun themeDynamicOf(json: String): Boolean {
        val props = themePropsOf(json)
        if (props != null) return skinDynamicOfProps(props)
        return themeMotionOf(json).isNotEmpty()
    }


}
