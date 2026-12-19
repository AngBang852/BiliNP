package com.bilipnp.app.feature.music

import android.graphics.Bitmap
import android.util.LruCache

/**
 * 封面/缩略图内存缓存（2026-12-19）。
 *
 * 之前每次进入播放器都重新下载封面（用户反馈「每次进播放器封面都要重新加」）：
 * `MusicPlayback` 里的 `coverCache` 只服务通知，界面用的 `ImageView` 是新建的、没有图。
 * 这里给界面层一份进程级 LruCache，进出播放器/切页都直接命中。
 */
internal object CoverCache {

    private val cache = LruCache<String, Bitmap>(24)

    fun get(url: String): Bitmap? = if (url.isBlank()) null else cache.get(url)

    fun put(url: String, bmp: Bitmap) {
        if (url.isNotBlank()) cache.put(url, bmp)
    }

    /** 小尺寸模糊背图（96×96），单独一档，避免每次重算。 */
    private val blur = LruCache<String, Bitmap>(16)

    fun getBlur(url: String): Bitmap? = if (url.isBlank()) null else blur.get(url)

    fun putBlur(url: String, bmp: Bitmap) {
        if (url.isNotBlank()) blur.put(url, bmp)
    }
}
