package com.bilipnp.app.feature.roam

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import com.bilipnp.app.core.util.Logger
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * **装扮配套资源下载 + 保存到相册**（2026-11-09）。
 *
 * 一份装扮的详情响应里 `suit_items` 包含（skin.db 全库统计）：
 * ```
 * card           7309  收藏集卡面
 * skin           3672  主题（garb.conf 用的那套）
 * emoji_package  3668  表情包（props.item_ids 指向具体表情）
 * card_bg        3660  卡背
 * space_bg       3657  空间背景（横/竖各 8 张）
 * thumbup         912  点赞动效（image_ani / image_preview）
 * loading         760  加载动画
 * play_icon       760  进度条
 * pendant         156  头像框（image / image_avatar / garb_avatar）
 * emoji           124  单枚表情
 * ```
 *
 * 本文件负责**下载**这部分（纯图片 URL → 本地），并能把图片**写进系统相册**
 * （MediaStore，Android 10+ 无需存储权限）。
 *
 * 注意：下载 ≠ 能佩戴。头像框和表情包的「使用」需要接管宿主各自的取数接口
 * （`PendantAvatarFrameLayout` / 表情面板），不属于同一套 Garb 链路 —— 见文件尾注释。
 */
internal object SkinAssets {

    private const val TAG = "roam"
    private const val TIMEOUT_MS = 15000

    /** 各类配套资源在 properties 里的图片字段名。 */
    private val IMAGE_KEYS = listOf(
        "image", "image_avatar", "image_cover", "image_preview", "image_preview_big",
        "image_preview_small", "icon", "squared_image", "static_icon_image",
        "card_img", "image_ani", "image_ani_cut", "loading_url", "loading_frame_url",
        "image1_landscape", "image1_portrait", "image2_landscape", "image2_portrait",
        "image3_landscape", "image3_portrait", "image4_landscape", "image4_portrait",
        "image5_landscape", "image5_portrait", "image6_landscape", "image6_portrait",
        "image7_landscape", "image7_portrait", "image8_landscape", "image8_portrait",
    )

    /**
     * 从一份装扮详情响应里抽所有可下载的图片。
     *
     * @return (类别, 文件名, URL) 列表
     */
    fun collectImages(detail: JSONObject): List<Triple<String, String, String>> {
        val out = ArrayList<Triple<String, String, String>>()
        val items = detail.optJSONObject("suit_items") ?: return out
        val cats = items.keys()
        while (cats.hasNext()) {
            val cat = cats.next()
            val arr = items.optJSONArray(cat) ?: continue
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val props = obj.optJSONObject("properties") ?: continue
                val itemId = obj.optLong("item_id", 0L)
                for (key in IMAGE_KEYS) {
                    val url = props.optString(key)
                    if (!url.startsWith("http")) continue
                    // ★ 2026-11-13：挂件的 `image_avatar` 落在 `/bfs/face/`，是所有套装
                    //   共用的默认头像占位图，不当资源保存（否则相册里多一张"陌生人的脸"）。
                    if (url.contains("/bfs/face/")) continue
                    val ext = url.substringAfterLast('.', "png").take(4)
                        .let { if (it.any { c -> !c.isLetterOrDigit() }) "png" else it }
                    out.add(Triple(cat, "${cat}_${itemId}_$key.$ext", url))
                }
            }
        }
        return out
    }

    /** 下载全部图片到 `files/garb-assets/<itemId>/`，返回成功数。 */
    fun downloadAll(ctx: Context, itemId: Long, detail: JSONObject): Int {
        val list = collectImages(detail)
        if (list.isEmpty()) return 0
        val dir = File(File(ctx.filesDir, "garb-assets"), itemId.toString()).apply { mkdirs() }
        var ok = 0
        for ((_, name, url) in list) {
            val out = File(dir, name)
            if (out.isFile && out.length() > 0) {
                ok++
                continue
            }
            if (runCatching { download(url, out); out.length() > 0 }.getOrDefault(false)) ok++
        }
        Logger.i(TAG, "assets: id=$itemId total=" + list.size + " downloaded=" + ok)
        return ok
    }

    /**
     * 把某套装扮的全部配套图片保存到系统相册。
     *
     * Android 10+ 走 MediaStore（无需任何权限）；失败退回应用外部目录。
     *
     * @return 保存成功的张数
     */
    fun saveToGallery(ctx: Context, itemId: Long, detail: JSONObject): Int {
        val list = collectImages(detail)
        if (list.isEmpty()) return 0
        val name = detail.optString("name", "item_$itemId").replace(Regex("[/\\\\:*?\"<>|]"), "_")
        var saved = 0
        for ((cat, fileName, url) in list) {
            val bytes = runCatching { readBytes(url) }.getOrNull() ?: continue
            if (bytes.size < 64) continue
            val displayName = "BiliNP_${name}_${cat}_$fileName"
            val ok = runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                    put(MediaStore.Images.Media.MIME_TYPE, mimeOf(fileName))
                    put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/BiliNP")
                }
                val uri = ctx.contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values,
                ) ?: return@runCatching false
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } != null
            }.getOrDefault(false)
            if (ok) saved++
        }
        Logger.i(TAG, "gallery: id=$itemId total=" + list.size + " saved=" + saved)
        return saved
    }

    /**
     * 把指定的一批图片保存到相册（2026-11-09：按类别保存用）。
     *
     * @param files (文件名, URL) 列表
     * @return 成功张数
     */
    fun saveImagesToGallery(
        ctx: Context,
        itemName: String,
        files: List<Pair<String, String>>,
    ): Int {
        val safe = itemName.replace(Regex("[/\\\\:*?\"<>|]"), "_")
        var saved = 0
        for ((fileName, url) in files) {
            val bytes = runCatching { readBytes(url) }.getOrNull() ?: continue
            if (bytes.size < 64) continue
            val displayName = "BiliNP_${safe}_$fileName"
            val ok = runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                    put(MediaStore.Images.Media.MIME_TYPE, mimeOf(fileName))
                    put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/BiliNP")
                }
                val uri = ctx.contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values,
                ) ?: return@runCatching false
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } != null
            }.getOrDefault(false)
            if (ok) saved++
        }
        return saved
    }

    private fun mimeOf(fileName: String): String = when {
        fileName.endsWith(".jpg", true) || fileName.endsWith(".jpeg", true) -> "image/jpeg"
        fileName.endsWith(".webp", true) -> "image/webp"
        fileName.endsWith(".gif", true) -> "image/gif"
        else -> "image/png"
    }

    /**
     * 把一段 mp4 存进相册（`Movies/BiliNP`）。
     *
     * 2026-12-05 用户：「点保存动图为什么没保存只保存了静图」——
     * 收藏集动图卡的应用/保存一直传的是 `card_img`，mp4 从来没被保存过。
     * 签名地址约 2 小时有效，所以是「点保存时立刻下」而不是缓存。
     */
    fun saveVideoToGallery(ctx: Context, itemName: String, url: String): Boolean {
        if (url.isBlank()) return false
        val safe = itemName.replace(Regex("[/\\\\:*?\"<>|]"), "_")
        // 视频比图片大得多，超时放宽到 60s
        val bytes = runCatching { readBytes(url, 60_000) }.getOrNull() ?: return false
        if (bytes.size < 4096) return false
        val name = if (safe.endsWith(".mp4", true)) safe else "$safe.mp4"
        return runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "BiliNP_$name")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MOVIES + "/BiliNP",
                )
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            val uri = ctx.contentResolver.insert(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values,
            ) ?: return@runCatching false
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return@runCatching false
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                ctx.contentResolver.update(uri, values, null, null)
            }
            true
        }.getOrDefault(false)
    }

    private fun readBytes(url: String, timeoutMs: Int = TIMEOUT_MS): ByteArray? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) BiliApp/7040300")
            setRequestProperty("Referer", "https://www.bilibili.com/")
        }
        if (conn.responseCode !in 200..299) {
            conn.disconnect()
            return null
        }
        val b = conn.inputStream.use { it.readBytes() }
        conn.disconnect()
        b
    }.getOrNull()

    private fun download(url: String, out: File) {
        val bytes = readBytes(url) ?: return
        out.writeBytes(bytes)
    }
}

/*
 * ---- 「使用」这部分为什么不在本文件 ------------------------------------------
 *
 * 下载只是拿文件，真正「佩戴 / 发送」需要接管宿主各自的取数接口，三者互相独立：
 *
 * 1. **头像框**（`pendant`，156 套）
 *    宿主渲染走 `tv.danmaku.bili.widget.PendantAvatarFrameLayout`，
 *    数据来自用户资料的 pendant 字段（`com.bapis...UserPendant`），
 *    与 `Garb` 无关（Garb 类里根本没有 pendant 字段）。要接管得另写一套
 *    「用户资料 pendant 改写」钩子。
 *
 * 2. **表情包**（`emoji_package`，3668 套）
 *    表情面板的数据来自独立的表情列表接口，要能发送得改写该接口的返回，
 *    或者在表情面板填充时注入 —— 属于另一条链路。
 *
 * 3. **收藏集卡面 / 卡背 / 空间背景 / 点赞动效**
 *    纯图片，本文件的 `saveToGallery` 已经能存进相册；
 *    「设为空间背景」需要改写空间背景接口，同理属于另一条链路。
 */
