package com.bilipnp.app.feature.music

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.os.Handler
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import com.bilipnp.app.ui.nativeui.UiTheme
import java.util.concurrent.Executors

/**
 * 缩略图池（2026-12-31 第二轮重构：从 MusicOverlay 搬出的「列表行封面」加载器）。
 *
 * 歌单页 / 收藏夹详情 / 搜索结果三处的行封面都走这里：内存缓存命中直接贴；
 * 否则同一 URL 的多个容器排队等一次下载（独立 3 线程池，不占歌词、搜索、收藏夹写的单线程 worker）。
 *
 * 构造时注入主线程 Handler 与「覆盖层是否已关」回调；覆盖层 dismiss 时调 [shutdown]。
 */
internal class MusicThumbs(
    private val kit: MusicUiKit,
    private val main: Handler,
    private val isClosed: () -> Boolean,
) {
    private val pool = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "BiliNP-Music-Cover").apply { isDaemon = true }
    }
    private val waiters = HashMap<String, ArrayList<FrameLayout>>()

    /** 给容器贴一张圆角缩略图；缓存没有就后台下载（同 URL 只下一次，多个容器共享回调）。 */
    fun load(container: FrameLayout, url: String) {
        if (url.isBlank()) return
        CoverCache.get(url)?.let {
            set(container, it)
            return
        }
        val list = waiters[url]
        if (list != null) {
            list.add(container)
            return
        }
        waiters[url] = arrayListOf(container)
        val task = Runnable {
            val bmp = runCatching {
                val bytes = BiliMusicApi.fetchBytes(url) ?: return@runCatching null
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
            if (bmp != null) CoverCache.put(url, bmp)
            main.post {
                val targets = waiters.remove(url).orEmpty()
                if (isClosed() || bmp == null) return@post
                for (target in targets) set(target, bmp)
            }
        }
        runCatching { pool.execute(task) }.onFailure { waiters.remove(url) }
    }

    /** 覆盖层关闭时收尾（清等待表 + 停线程池）。 */
    fun shutdown() {
        waiters.clear()
        runCatching { pool.shutdownNow() }
    }

    private fun set(container: FrameLayout, bmp: Bitmap) {
        val act = kit.activityRef
        val iv = ImageView(act).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, UiTheme.dp(act, 10f))
                }
            }
            setImageBitmap(bmp)
        }
        container.removeAllViews()
        container.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }
}
