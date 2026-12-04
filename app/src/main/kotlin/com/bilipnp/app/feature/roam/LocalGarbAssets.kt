package com.bilipnp.app.feature.roam

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * **本地装扮素材库**（2026-11-14）。
 *
 * 用户：「做评论背景、动态卡片、点赞效果、加载动画、进度条这几个功能，
 * 和头像挂件页一样，本地实现就行」。
 *
 * ## 为什么必须本地
 *
 * 这五类部件在宿主里都读服务端的 `user_equip.suit_items`（`/x/resource/show/skin`），
 * 本地往 `theme_garb` 里写只在「主题主结构」那条链路生效，分部件一律回原版 ——
 * 已经反复验证过（见 `ThemeApplyFeature` 的 KDoc 与 §9 系列记录）。
 *
 * 所以和头像挂件一样：**把图下载到本地，在渲染那一层换成 `file://`**，
 * 只影响本机，别人看到的仍是原来的。
 *
 * ## 存储契约
 *
 * ```
 * files/garb-local/<cat>.img      ← 当前生效的那张（每个分类一个槽）
 * roam.local.<cat>.on = true      ← 该分类是否启用本地替换
 * roam.local.<cat>.file = 路径     ← 当前生效文件
 * ```
 */
internal object LocalGarbAssets {

    private const val TAG = "roam"

    /** 支持本地替换的分类（与「我的主题」里那几行同名）。
     *
     * ★ 2026-11-14 用户实测：「评论背景就是和卡片背景一样，区别就是卡片背景缩略图
     *   没显示主题编号」—— B 站套装接口里根本没有 `comment_bg` 这个分类
     *   （实测 2097/2268/1463 的 suit_items 只有 card/card_bg/emoji_package/
     *   loading/pendant/skin/space_bg/thumbup）。所以评论背景 = `card`（卡片），
     *   不再单列，避免两个页面各存一份、互不相通。
     */
    // ★★★ 13:35 用户：「评论背景应到动态卡片页，动态卡片应到评论背景页来回窜」——
    //   根因是 canonCat 把 comment_bg / card_bg 都归并成 `card`，三者共用同一个槽位和键，
    //   应用任意一个都会覆盖另外两个。现在**彻底拆开**，各自独立。
    val CATS = listOf("card", "card_bg", "comment_bg", "thumbup", "loading", "play_icon")

    fun isCat(cat: String): Boolean = cat in CATS

    fun enabled(cat: String): Boolean =
        Prefs.bool(onKey(cat)) && localFile(cat) != null

    fun onKey(cat: String) = "roam.local." + cat + ".on"

    /**
     * 归并后的开关键：`comment_bg` / `card_bg` 都归到 `card`。
     *
     * ★ 2026-11-14 根因：页面开关写的是 `roam.on.comment_bg`，而渲染端读的是
     *   `roam.local.card.on` —— 两个键不一样，所以「启用了也不生效」。
     */
    fun canonCat(cat: String): String = when (cat) {
        // ★ 13:35 不再归并：comment_bg / card_bg / card 各用各的文件与开关
        //   （历史合并会导致"应用 A 变成 B"，用户实测多次反馈过）
        // ★★★ 2026-11-17 01:45 **「本地装扮库应用评论背景 → 菜单页看不到」的最终答案**：
        //   B 站套装里「评论背景」这个键就叫 **card_bg**（CAT_LABEL 里 card_bg 与 comment_bg
        //   的中文名都是"评论背景"），而菜单页读的是 comment_bg ⇒ 永远对不上。
        //   现在把 comment_bg 归一化到 card_bg：两边读写同一份列表与同一个文件槽。
        //   注意 `card`（动态卡片）保持独立，不受影响。
        // ★ 2026-11-17 03:00 **撤销 01:48 的归一化**：它导致「应用评论背景跑到动态卡片页」。
        //   B 站套装里只有一个 card 键，无法从数据区分这两个页面 ⇒ 只能靠"在哪个页面点应用"区分。
        //   所以 comment_bg 与 card_bg 必须**各自独立**；取图时借用 card 的字段即可（见 GarbImageKeys.cover）。
        else -> cat
    }

    fun ifGarbCat(cat: String): String =
        if (isCat(canonCat(cat))) onKey(canonCat(cat)) else "roam.on." + cat

    /**
     * 该分类链路是否启用。
     *
     * ★ 2026-11-22：**只认自己的键**。历史上这里把 `card` / `card_bg` / `comment_bg`
     *   互相当别名检查，结果「开了动态卡片」⇒ `isOn("comment_bg")` 也返回 true
     *   ⇒ 评论区跟着换成动态卡片那张图。三个分类现在是独立的，必须各认各的。
     *   兼容旧版本只写 `roam.on.<cat>` 的记录。
     */
    fun isOn(cat: String): Boolean {
        val c = canonCat(cat)
        val local = onKey(c)
        // ★ 2026-11-23：本地键**显式存在**时以它为准（包括 false）——
        //   否则用户关掉「动态卡片」后，历史键 `roam.on.card=true` 会把它顶回来。
        if (Prefs.contains(local)) return Prefs.bool(local)
        return Prefs.bool("roam.on." + c)
    }

    private fun fileKey(cat: String) = "roam.local." + cat + ".file"

    /** 当前生效的本地文件（不存在 / 为空返回 null）。 */
    fun localFile(cat: String): File? {
        val path = Prefs.string(fileKey(cat))
        if (path.isBlank()) return null
        val f = File(path)
        return if (f.isFile && f.length() > 0L) f else null
    }

    private val legacyDone = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * 旧版本只写了 `roam.<cat>_url`，没有落本地槽位（真机日志里会出现
     * `comment_bg item probe: file=-1`）。首次需要时把旧值导入成真正的本地文件。
     *
     * 只尝试一次/分类，失败不反复联网；成功后 `roam.local.<cat>.file` 指向新文件。
     */
    fun ensureLocalFile(cat: String): File? {
        localFile(cat)?.let { return it }
        if (!legacyDone.add(cat)) return null
        val legacy = Prefs.string("roam." + cat + "_url")
        if (legacy.isBlank()) return null
        val ctx = Prefs.appContext ?: return null
        // ★ 2026-12-04：**不在调用线程下载**。
        //
        //   本方法的调用方之一是 `LocalGarbImageHook` 的 `ImageRequestBuilder#url` 钩子，
        //   跑在**主线程**（图片加载链路）。原实现在这里同步 `apply()` → `readBytes(url)`
        //   （15s 超时）⇒ 要么 `NetworkOnMainThreadException` 被 `runCatching` 吞掉
        //   （表现为"迁移永远不成功"），要么直接 ANR。
        //
        //   现在：本次返回 null（调用方放行原 URL，用户看到官方图），
        //   后台导入完成后下一次调用就会命中 `localFile`。`legacyDone` 仍然保证只触发一次。
        Thread({
            runCatching {
                Logger.i(
                    TAG,
                    "local_asset: import legacy cat=" + cat + " len=" + legacy.length +
                        " scheme=" + legacy.substringBefore("://"),
                )
                val msg = apply(ctx, cat, legacy, label = label(cat))
                Logger.i(TAG, "local_asset: legacy import cat=" + cat + " ok=" + msg.startsWith("已应用"))
            }.onFailure {
                Logger.w(TAG, "local_asset: legacy import failed " + it.javaClass.simpleName)
            }
        }, "garb-legacy-import").apply { isDaemon = true }.start()
        return null
    }

    /**
     * 该分类的落盘位置。
     *
     * ★ 2026-11-23 用户：「重新应用一个动态卡片没变」——
     *   原来固定写 `garb-local/<cat>.img`，重新应用时**路径没变、内容变了**，
     *   宿主图片加载器按 URI 缓存，直接返回旧图 ⇒ 看起来没换。
     *   现在每次应用都带时间戳生成新文件名，旧文件随后删除，URI 变化必然重新加载。
     */
    private fun slot(ctx: Context, cat: String): File {
        val dir = File(ctx.filesDir, "garb-local").apply { mkdirs() }
        return File(dir, cat + "_" + System.currentTimeMillis() + ".img")
    }

    /**
     * 把 [url]（http / data: / file://）落盘成本地素材并启用。
     *
     * @param previewUrl 列表/当前项预览用的官方图（通常是 `*_preview_small` 方图）。
     *   不传就从 [url] 自己生成。**实际替换永远用 [url] 原图** —— 动态卡片页请求的是
     *   `card.image`（180×102），评论背景请求 `card_bg.image`（972×162），都不是方图；
     *   历史上拿 preview 当主图，导致 `src` 与宿主实际请求的 URL 对不上、永远不替换。
     * @return 给人看的结果文案
     */
    fun apply(
        ctx: Context,
        cat: String,
        url: String,
        name: String = "",
        /** 给人看的分类名（评论背景 / 动态卡片 …）；不传就用 [label]。 */
        label: String? = null,
        previewUrl: String? = null,
        /** 同分类的其它官方资源（thumbup 的 image_ani / image_ani_cut 等）。 */
        extraUrls: List<String> = emptyList(),
    ): String {
        if (!isCat(cat)) return "不支持的分类：$cat"
        if (url.isBlank()) return "这张图没有可用地址"
        val target = slot(ctx, cat)
        val ok = runCatching {
            val bytes = readBytes(url)
            target.writeBytes(bytes)
            target.length() > 0
        }.getOrDefault(false)
        if (!ok) return "下载失败，没写入"

        // 记下旧文件，切到新文件后删掉，避免目录越积越多
        val oldPath = Prefs.string(fileKey(cat))
        Prefs.putLocal(fileKey(cat), target.absolutePath)
        Prefs.putLocal(onKey(cat), true)
        Prefs.putLocal("roam." + cat + "_url", "file://" + target.absolutePath)
        runCatching {
            if (oldPath.isNotBlank()) {
                val old = File(oldPath)
                if (old.absolutePath != target.absolutePath) old.delete()
            }
        }
        // 旧预览先失效；下面生成失败时菜单页会回落到原图，而不是继续显示上一张。
        Prefs.putLocal("roam.local." + cat + ".view", "")
        Prefs.putLocal("roam.local." + cat + ".square", "")
        // ★ 2026-11-22：记下「宿主会请求的官方地址」。图片层 / 动态卡片模型层靠它精确匹配。
        //   `.src` = 实际替换源（原图），`.alt` = 预览方图；两者都允许命中。
        val src = GarbImageKeys.normalize(url)
        Prefs.putLocal("roam.local." + cat + ".src", src)
        val preview = previewUrl?.let { GarbImageKeys.normalize(it) }
            ?.takeIf { it.isNotBlank() && it != src && !it.startsWith("data:") }
        Prefs.putLocal("roam.local." + cat + ".alt", preview.orEmpty())
        // 同分类可能有多个资源（例如 thumbup 的 image_preview / image_ani / image_ani_cut）。
        // 每个 URL 单独落盘并在 localFileForUrl 里按实际请求的 URL 返回对应文件。
        val extra = ArrayList<String>()
        val stamp = System.currentTimeMillis()
        runCatching {
            var i = 0
            for (raw in extraUrls) {
                val nu = GarbImageKeys.normalize(raw)
                if (nu.isBlank() || nu == src || nu == preview) continue
                val ext = nu.substringBefore('?').substringAfterLast('.')
                    .lowercase().takeIf { it in setOf("bin", "png", "jpg", "jpeg", "webp", "gif") }
                    ?: "img"
                val f = File(target.parentFile, cat + "_x" + i + "_" + stamp + "." + ext)
                val bytes = readBytes(nu)
                if (bytes.isEmpty()) continue
                f.writeBytes(bytes)
                extra.add(nu + "|" + f.absolutePath)
                i++
            }
        }.onFailure { Logger.w(TAG, "local_asset extra failed cat=$cat " + it.javaClass.simpleName) }
        Prefs.putLocal("roam.local." + cat + ".extra", extra.joinToString("\n"))
        Logger.i(TAG, "local_asset: extra cat=$cat n=" + extra.size)
        // 预览图：方图用官方 `*_preview_small`；「当前」宽图用**原图**（卡片 438×132 /
        // 评论背景 972×162）。拿方图去拉宽会变形、图案被切。
        runCatching {
            val thumbBytes = if (preview != null) readBytes(preview) else target.readBytes()
            val thumbBmp = android.graphics.BitmapFactory.decodeByteArray(thumbBytes, 0, thumbBytes.size)
            if (thumbBmp != null) {
                val side = minOf(thumbBmp.width, thumbBmp.height).coerceAtLeast(1)
                val sq = android.graphics.Bitmap.createBitmap(
                    thumbBmp, (thumbBmp.width - side) / 2, (thumbBmp.height - side) / 2, side, side,
                )
                val sqFile = File(target.parentFile, cat + "_square_" + stamp + ".img")
                java.io.FileOutputStream(sqFile).use {
                    sq.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
                if (sq !== thumbBmp) sq.recycle()
                Prefs.putLocal("roam.local." + cat + ".square", sqFile.absolutePath)
            }
            val mainBmp = if (preview != null) {
                android.graphics.BitmapFactory.decodeFile(target.absolutePath)
            } else {
                thumbBmp
            }
            if (mainBmp != null) {
                val view = cropRightTransparent(mainBmp)
                if (view != null) {
                    val vf = File(target.parentFile, cat + "_view_" + stamp + ".img")
                    java.io.FileOutputStream(vf).use {
                        view.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                    }
                    if (view !== mainBmp) view.recycle()
                    Prefs.putLocal("roam.local." + cat + ".view", vf.absolutePath)
                }
                if (mainBmp !== thumbBmp) mainBmp.recycle()
            }
            if (thumbBmp != null) thumbBmp.recycle()
            Logger.i(TAG, "local_asset: preview saved cat=$cat")
        }.onFailure { Logger.w(TAG, "local_asset preview failed " + it.javaClass.simpleName) }

        Logger.i(TAG, "local_asset: applied cat=$cat bytes=" + target.length())
        // ★ 2026-11-23：点赞动效是 SVGA，宿主从 `files/garb/<mid>/load_equip/<base64(url)>`
        //   直接读文件，不经过 ImageRequestBuilder。这里把缓存文件就地覆盖成本地内容。
        runCatching { syncEquipCache(ctx, cat) }
        return "已应用本地「" + (label ?: label(cat)) + "」（只有你自己看得到）"
    }

    /**
     * 把宿主 `load_equip` 缓存里**属于本分类**的官方文件覆盖成本地文件。
     *
     * 文件名是原 URL 的 base64；解码后与 `.src` / `.alt` / `.extra` 比对，
     * 命中就把本地字节写进去。点赞动效（SVGA）走的就是这条路。
     */
    fun syncEquipCache(ctx: Context, cat: String) {
        val pairs = ArrayList<Pair<String, File>>()
        localFile(cat)?.let { f ->
            val src = Prefs.string("roam.local." + cat + ".src")
            if (src.isNotBlank()) pairs.add(src to f)
        }
        val alt = Prefs.string("roam.local." + cat + ".alt")
        val square = Prefs.string("roam.local." + cat + ".square")
        if (alt.isNotBlank() && square.isNotBlank()) {
            File(square).takeIf { it.isFile && it.length() > 0 }?.let { pairs.add(alt to it) }
        }
        for ((u, p) in extraEntries(cat)) {
            File(p).takeIf { it.isFile && it.length() > 0 }?.let { pairs.add(u to it) }
        }
        if (pairs.isEmpty()) return

        val root = File(ctx.filesDir, "garb")
        if (!root.isDirectory) return
        var n = 0
        var scanned = 0
        root.listFiles()?.forEach { midDir ->
            val dir = File(midDir, "load_equip")
            if (!dir.isDirectory) return@forEach
            dir.listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                scanned++
                val decoded = decodeBase64Name(f.name) ?: return@forEach
                val hit = pairs.firstOrNull { sameImageUrl(it.first, decoded) } ?: return@forEach
                runCatching {
                    val bytes = hit.second.readBytes()
                    if (f.length() != bytes.size.toLong() || !f.readBytes().contentEquals(bytes)) {
                        f.writeBytes(bytes)
                        n++
                    }
                }
            }
        }
        if (n > 0) Logger.i(TAG, "local_asset: load_equip overwritten cat=$cat n=$n scanned=$scanned")
    }

    /** 文件名是 base64(原 URL)，URL-safe / 标准 / 无 padding 都试一遍。 */
    private fun decodeBase64Name(name: String): String? {
        val seg = android.net.Uri.decode(name.substringBefore('?').substringBefore('.'))
        if (seg.isBlank()) return null
        fun dec(flags: Int) = runCatching {
            String(android.util.Base64.decode(seg, flags), Charsets.UTF_8)
        }.getOrNull()
        return dec(android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
            ?: dec(android.util.Base64.DEFAULT)
    }

    private fun sameImageUrl(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank()) return false
        val x = normImageUrl(a)
        val y = normImageUrl(b)
        return x == y || x.substringAfterLast('/') == y.substringAfterLast('/')
    }

    /** 读 URL 的字节：支持 http / data: / file://。 */
    fun readBytes(url: String): ByteArray = when {
        url.startsWith("data:") ->
            android.util.Base64.decode(url.substringAfter(',', ""), android.util.Base64.DEFAULT)
        url.startsWith("file://") -> File(url.removePrefix("file://")).readBytes()
        else -> {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 15000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) BiliApp/7040300")
                setRequestProperty("Referer", "https://www.bilibili.com/")
            }
            try {
                if (conn.responseCode !in 200..299) throw IllegalStateException("http " + conn.responseCode)
                conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
        }
    }

    fun label(cat: String): String = when (cat) {
        "comment_bg" -> "评论背景"
        "card" -> "动态卡片"
        "card_bg" -> "卡片背景"
        "thumbup" -> "点赞效果"
        "loading" -> "加载动画"
        "play_icon" -> "进度条"
        // ★★★ 2026-11-17 01:45 **「本地装扮库应用评论背景 → 菜单页看不到」的最终答案**：
        //   B 站套装里「评论背景」这个键就叫 **card_bg**（CAT_LABEL 里 card_bg 与 comment_bg
        //   的中文名都是"评论背景"），而菜单页读的是 comment_bg ⇒ 永远对不上。
        //   现在把 comment_bg 归一化到 card_bg：两边读写同一份列表与同一个文件槽。
        //   注意 `card`（动态卡片）保持独立，不受影响。
        // ★ 2026-11-17 03:00 **撤销 01:48 的归一化**：它导致「应用评论背景跑到动态卡片页」。
        //   B 站套装里只有一个 card 键，无法从数据区分这两个页面 ⇒ 只能靠"在哪个页面点应用"区分。
        //   所以 comment_bg 与 card_bg 必须**各自独立**；取图时借用 card 的字段即可（见 GarbImageKeys.cover）。
        else -> cat
    }

    /** 关闭本地替换（恢复宿主原样）。 */
    fun clear(cat: String) {
        Prefs.putLocal(onKey(cat), false)
        Prefs.putLocal(fileKey(cat), "")
    }
    /** 裁掉**四周**透明（左右都要裁，原图图案在中间）。 */
    private fun cropRightTransparent(bmp: android.graphics.Bitmap): android.graphics.Bitmap? =
        runCatching {
            fun colOpaque(x: Int): Boolean {
                var y = 0
                while (y < bmp.height) {
                    if (android.graphics.Color.alpha(bmp.getPixel(x, y)) > 8) return true
                    y += 4
                }
                return false
            }
            var left = -1
            var right = -1
            for (x in 0 until bmp.width) {
                if (!colOpaque(x)) continue
                if (left < 0) left = x
                right = x
            }
            if (left < 0 || right <= left) null
            else {
                val w = right - left + 1
                val cropped = android.graphics.Bitmap.createBitmap(bmp, left, 0, w, bmp.height)
                // ★★ 03:41 用户：「关键图案就没显示」—— 原图是**带 alpha 的 PNG**，
                //   页面背景是深色，半透明的图案直接看不见。这里铺一层深色底再合成。
                val out = android.graphics.Bitmap.createBitmap(w, bmp.height, android.graphics.Bitmap.Config.ARGB_8888)
                val cv2 = android.graphics.Canvas(out)
                // ★ 12:22 用户反复「背景是黑色」—— 这里原来铺了一层深色底（为了在深色页面上看得见），
                //   结果预览图四周永远一圈黑。改成**不铺底**，保留透明。
                //   （缩略图那边用 CSS background:none，透明就是页面底色，不会再有黑框。）
                cv2.drawBitmap(cropped, 0f, 0f, null)
                if (cropped !== bmp) cropped.recycle()
                out
            }
        }.getOrNull()

    /**
     * 懒生成「裁掉四周透明」的预览图（用户没重新应用过也能立刻用上）。
     *
     * ★ 2026-11-22：必须读**自己分类**的 `.view`。历史上这里写死
     *   `roam.local.card.view4`，评论背景页拿到的永远是动态卡片的预览 ⇒「当前评论背景」不换。
     */
    fun viewFile(ctx: Context, cat: String = "card"): File? {
        val key = "roam.local." + cat + ".view"
        val v = Prefs.string(key)
        if (v.isNotBlank()) {
            val f = File(v)
            if (f.isFile && f.length() > 0L && aspectLooksRight(f, cat)) return f
        }
        val src = localFile(cat)
        Logger.i(TAG, "viewFile: cat=" + cat + " src=" + (src?.absolutePath ?: "null"))
        if (src == null) return null
        return runCatching {
            val bmp = android.graphics.BitmapFactory.decodeFile(src.absolutePath)
            Logger.i(TAG, "viewFile: decoded=" + (bmp != null))
            if (bmp == null) return@runCatching null
            val view = cropRightTransparent(bmp) ?: return@runCatching null
            val vf = File(src.parentFile, cat + "_view.img")
            java.io.FileOutputStream(vf).use {
                view.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            val w = view.width
            val h = view.height
            if (view !== bmp) view.recycle()
            bmp.recycle()
            Prefs.putLocal(key, vf.absolutePath)
            Logger.i(TAG, "local_asset: view image cat=" + cat + " " + w + "x" + h)
            vf
        }.getOrNull()
    }

    /** 预览图的 data URL（按分类取自己的文件；没有就返回空）。 */
    fun viewUrlFor(ctx: Context, cat: String): String {
        val f = viewFile(ctx, cat) ?: return ""
        if (!f.isFile || f.length() == 0L || f.length() > 500_000L) return ""
        val b = runCatching { f.readBytes() }.getOrNull() ?: return ""
        return "data:image/png;base64," + android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP)
    }

    fun viewUrl(ctx: Context): String = viewUrlFor(ctx, "card")

    /**
     * 宿主实际请求的 URL 是否属于 [cat] 已应用的官方素材（原图或预览方图都算）。
     *
     * 归一化：去掉 query 与 `@…` 缩放后缀；再按完整路径或文件名比对。
     * B 站加载图片时会带 `@1280w.webp` / `?x-oss-process=...`，精确字符串比较必然失败。
     */
    fun matchesSrc(cat: String, url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val candidates = ArrayList<String>(4)
        candidates.add(Prefs.string("roam.local." + cat + ".src"))
        candidates.add(Prefs.string("roam.local." + cat + ".alt"))
        for ((u, _) in extraEntries(cat)) candidates.add(u)
        for (s in candidates) {
            if (s.isBlank()) continue
            val a = normImageUrl(s)
            val b = normImageUrl(url)
            if (a == b) return true
            if (a.substringAfterLast('/') == b.substringAfterLast('/')) return true
        }
        return false
    }

    /**
     * 按**实际请求的 URL**选本地文件：命中 `.alt`（预览方图）时返回方图缩略，
     * 命中 `.src`/extra（原图 / 动效 .bin）时返回对应文件。
     * 否则列表页的缩略请求也会被换成横带原图，显示被拉变形。
     */
    fun localFileForUrl(cat: String, url: String?): File? {
        val main = ensureLocalFile(cat) ?: return null
        if (url.isNullOrBlank()) return main
        val alt = Prefs.string("roam.local." + cat + ".alt")
        if (alt.isNotBlank()) {
            val a = normImageUrl(alt)
            val b = normImageUrl(url)
            if (a == b || a.substringAfterLast('/') == b.substringAfterLast('/')) {
                val sq = Prefs.string("roam.local." + cat + ".square")
                if (sq.isNotBlank()) {
                    val f = File(sq)
                    if (f.isFile && f.length() > 0L) return f
                }
            }
        }
        for ((u, path) in extraEntries(cat)) {
            val a = normImageUrl(u)
            val b = normImageUrl(url)
            if (a == b || a.substringAfterLast('/') == b.substringAfterLast('/')) {
                val f = File(path)
                if (f.isFile && f.length() > 0L) return f
            }
        }
        return main
    }

    /** `url|path` 行 → (url, path)。 */
    private fun extraEntries(cat: String): List<Pair<String, String>> {
        val raw = Prefs.string("roam.local." + cat + ".extra")
        if (raw.isBlank()) return emptyList()
        return raw.split('\n').mapNotNull { line ->
            val i = line.indexOf('|')
            if (i <= 0) null else line.substring(0, i) to line.substring(i + 1)
        }
    }

    /** 本分类的**动图文件**（webp/gif 动画），没有就回落到主文件。 */
    fun animatedFile(cat: String): File? {
        val cands = ArrayList<File>()
        localFile(cat)?.let { cands.add(it) }
        for ((_, p) in extraEntries(cat)) {
            File(p).takeIf { it.isFile && it.length() > 0L }?.let { cands.add(it) }
        }
        if (cands.isEmpty()) return null
        for (f in cands) {
            val head = runCatching {
                f.inputStream().use { ins ->
                    val buf = ByteArray(8192)
                    val n = ins.read(buf)
                    if (n <= 0) "" else String(buf, 0, n, Charsets.ISO_8859_1)
                }
            }.getOrNull().orEmpty()
            if (head.contains("ANMF") || head.contains("GIF89a") || head.contains("ANIM")) return f
        }
        return cands.firstOrNull {
            it.name.endsWith(".webp", true) || it.name.endsWith(".gif", true)
        } ?: cands.first()
    }

    /** 本分类的**动效文件**（`.bin` / `.svga`），没有就回落到主文件。 */
    fun animationFile(cat: String): File? {
        for ((_, p) in extraEntries(cat)) {
            val f = File(p)
            if (f.isFile && f.length() > 0L &&
                (p.endsWith(".bin", true) || p.endsWith(".svga", true))
            ) {
                return f
            }
        }
        return localFile(cat)
    }

    /** 诊断用：当前分类记录的官方源地址。 */
    fun debugSrc(cat: String): String = Prefs.string("roam.local." + cat + ".src")

    private fun normImageUrl(u: String): String {
        var s = u.substringBefore('?')
        val at = s.indexOf('@')
        if (at > 0) s = s.substring(0, at)
        return s
    }

    /**
     * 旧版本生成的 `.view` 是 150×150 方图；卡片/评论背景的官方素材是横带。
     * 比例不对就当作旧缓存，重新从原图生成。否则升级后「当前预览」一直还是小方图。
     */
    private fun aspectLooksRight(f: File, cat: String): Boolean {
        return runCatching {
            val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(f.absolutePath, o)
            if (o.outWidth <= 0 || o.outHeight <= 0) return@runCatching false
            val ratio = o.outWidth.toFloat() / o.outHeight.toFloat()
            when (cat) {
                "card" -> ratio >= 1.8f
                // 评论背景官方 972×162 裁掉透明后可能是窄高（图案只有一小块），
                // 不能要求横比；旧缓存是 150×150 正方，按「非正方」区分即可。
                "card_bg", "comment_bg" -> o.outWidth != o.outHeight
                else -> true
            }
        }.getOrDefault(true)
    }
}
