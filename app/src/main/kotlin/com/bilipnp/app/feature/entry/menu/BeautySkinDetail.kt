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
 * 「美化 → 皮肤详情 / 分类 / 本地装扮分类解析」子系统（2026-12-31 审核修复 P2-2：从 BeautySubMenus.kt
 * 整体搬出，34 个成员 / 约 690 行）。
 *
 * 内容：skinDetail 页面、categoryEntries / Entry、applyOne、applySpaceBgNow、canonCat / catList /
 * saveCatList / rememberCat、readDetail / writeDetail / detailFile / clearDetail / clearLegacyDetail /
 * collectUrls、badIdSet / markBadId、fetchDetailOnce、CAT_LABEL / APPLY_CATS / SAVE_CATS 等。
 * 原 BeautySubMenus 保留入边名字的薄委托 / 别名（见其文件头）。
 */
internal object BeautySkinDetail {

    // 2026-12-31 审核修复（P2-2）：皮肤首页子系统整体搬到 BeautySkinHome.kt，下面为原入口的薄委托。
    internal const val MAX_IMAGE_BYTES = BeautySkinHome.MAX_IMAGE_BYTES

    internal const val MAX_MOTION_BYTES = BeautySkinHome.MAX_MOTION_BYTES


    internal fun refresh() = BeautySkinHome.refresh()


    internal fun fetchBytes(url: String, timeoutMs: Int = 10_000, maxBytes: Long = MAX_IMAGE_BYTES): ByteArray? =
        BeautySkinHome.fetchBytes(url, timeoutMs, maxBytes)


    private fun skinMotionOfProps(props: org.json.JSONObject?): String =
        BeautySkinHome.skinMotionOfProps(props)


    private fun skinDynamicOfProps(props: org.json.JSONObject?): Boolean =
        BeautySkinHome.skinDynamicOfProps(props)


    /** 2026-11-10：把细分归到「我的主题」里的那一项，保证记录能对上。 */
    internal fun canonCat(cat: String): String = when (cat) {
        "emoji_package" -> "emoji"
        // ★★★ 19:59 **「应用动态卡片窜到评论背景」的真正根因就在这一份 canonCat**：
        //   13:44 我只改了 LocalGarbAssets 里那份，菜单页这份仍然把 card_bg / comment_bg
        //   归并成 `card` ⇒ 三个页面读写同一个 `roam.list.card` 与同一个文件槽，
        //   应用任意一个都会覆盖另外两个。现在三个分类彻底独立。
        // ★★★ 2026-11-17 01:45 **「本地装扮库应用评论背景 → 菜单页看不到」的最终答案**：
        //   B 站套装里「评论背景」这个键就叫 **card_bg**（CAT_LABEL 里 card_bg 与 comment_bg
        //   中文名都是"评论背景"），而菜单页读的是 comment_bg ⇒ 永远对不上。
        //   现在把 comment_bg 归一化到 card_bg：两边读写同一份列表与同一个文件槽。
        //   注意 `card`（动态卡片）保持独立，不受影响。
        // ★ 2026-11-17 03:00 **撤销 01:48 的归一化**：它导致「应用评论背景跑到动态卡片页」。
        //   B 站套装里只有一个 card 键，无法从数据区分这两个页面 ⇒ 只能靠"在哪个页面点应用"区分。
        //   所以 comment_bg 与 card_bg 必须**各自独立**；取图时借用 card 的字段即可（见 GarbImageKeys.cover）。
        else -> cat
    }

    /** 分类本地列表：`roam.list.<cat>` = [{name,url}]。 */
    internal fun catList(cat: String): List<org.json.JSONObject> {
        val raw = Prefs.string("roam.list." + cat)
        if (raw.isBlank()) return emptyList()
        val arr = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<org.json.JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { out.add(it) }
        }
        return out
    }


    internal fun saveCatList(cat: String, list: List<org.json.JSONObject>) {
        com.bilipnp.app.core.util.Logger.i(
            "entry", "saveCatList cat=" + cat + " size=" + list.size,
        )
        val arr = org.json.JSONArray()
        list.forEach { arr.put(it) }
        Prefs.putLocal("roam.list." + cat, arr.toString())
    }

    // ★ 2026-12-09 `saveEmojiPackRecord` 已删除（表情「应用」下线，没有调用方了）。

    /** 应用某个部件时顺手记进本地列表（2026-11-12 加 source）。 */

    // ★ 2026-11-16 23:58 恢复：23:45 的一次错误编辑把这份定义整段删掉了，
    //   导致 CAT_LABEL / APPLY_CATS / SAVE_CATS / applySuitItem 全部丢失、项目编译不过。
    //   下面按 APK 反编译结果原样恢复（jadx 输出可对照）。
    internal val CAT_LABEL = mapOf(
        "skin" to "主题皮肤",
        "pendant" to "头像框",
        "space_bg" to "空间背景",
        // ★ 2026-12-09：表情包保留（装扮库能筛选/查看/保存到本地）；
        //   `"emoji"`（本地表情面板分类）随表情功能删除。
        "emoji_package" to "表情包",
        "card" to "动态卡片",
        "card_bg" to "评论背景",
        "comment_bg" to "评论背景",
        "thumbup" to "点赞效果",
        "loading" to "加载动画",
        "play_icon" to "进度条",
    )


    // ★ 2026-12-11：动态卡片 / 评论背景 / 点赞效果 / 加载动画 / 进度条都已从「可应用」移除。
    internal val APPLY_CATS = setOf("skin", "pendant", "space_bg")


    // 这些分类只保留「保存到本地」；其中评论背景 / 点赞效果 / 加载动画 / 进度条
    // 是 2026-12-11 下线后仍要求保留保存按钮的四项。
    internal val SAVE_CATS = setOf(
        "emoji_package", "card", "card_bg", "comment_bg",
        "thumbup", "loading", "play_icon", "space_bg", "skin",
    )


    private fun rememberCat(
        cat: String,
        name: String,
        url: String,
        source: String = "",
        thumb: String = "",
        anim: String = "",
    ) {
        if (url.isBlank()) return
        val canon = canonCat(cat)
        com.bilipnp.app.core.util.Logger.i(
            "entry", "applySaved cat=" + cat + " canon=" + canon + " name=" + name,
        )
        // 2026-11-13：统一存归一化后的地址（`//host/…` → `https://host/…`），
        // 否则旧记录点「应用」还是会把协议相对地址写回功能键，挂件依旧不显示。
        val target = com.bilipnp.app.feature.roam.GarbImageKeys.normalize(url)
        val list = catList(canon).toMutableList()
        // **根因**：
        //   这里原来遇到同 url 记录就 `return`，于是**重新应用同一张动图时
        //   `anim` 永远不会被更新**，记录里留着的还是旧的共享路径（已被忽略）⇒ 静图。
        //   改成：已存在就**更新** thumb/anim/name，而不是直接返回。
        val idx = list.indexOfFirst { it.optString("url") == target }
        if (idx >= 0) {
            val rec = list[idx]
            if (thumb.isNotBlank()) rec.put("thumb", thumb)
            if (anim.isNotBlank()) rec.put("anim", anim)
            if (name.isNotBlank()) rec.put("name", name)
            if (source.isNotBlank()) rec.put("source", source)
            saveCatList(canon, list)
            return
        }
        val rec = org.json.JSONObject().put("name", name).put("url", target).put("source", source)
        if (thumb.isNotBlank()) rec.put("thumb", thumb)   // 缩略图（小尺寸 data URL）
        if (anim.isNotBlank()) rec.put("anim", anim)      // 动图（空间头图的本地 mp4）
        list.add(0, rec)
        while (list.size > 30) list.removeAt(list.size - 1)
        saveCatList(canon, list)
    }

    // ---- 皮肤 -------------------------------------------------------------

    /**
     * 「皮肤」子页（2026-11-10）：总开关 + 当前应用 + 本地已保存主题列表。
     */

    /**
     * 同步执行「图 → 本地空间头图」，返回给人看的消息。
     *
     * 2026-11-13：装扮详情的「空间背景 → 应用」原来只写 `suit_items.space_bg`
     * + `roam.space_bg_url`，**没有下载本地文件、也没开 [SpaceCoverOverride]** ——
     * 服务端字段本地写进去不渲染，所以「应用不生效」。现在两条入口共用这一份实现。
     */
    internal fun applySpaceBgNow(ctx: Context, url: String, name: String = "", anim: String = ""): String {
        if (url.isBlank()) return "这张图没有可用地址"
        val host = Prefs.appContext ?: ctx
        val dir = (host.getExternalFilesDir(null) ?: host.filesDir).let {
            java.io.File(it, "space").apply { mkdirs() }
        }
        val target = java.io.File(dir, "space_bg.img")
        val ok = runCatching {
            val bytes = fetchBytes(url, 10_000, MAX_IMAGE_BYTES) ?: return@runCatching false
            target.writeBytes(bytes)
            target.length() > 0
        }.getOrDefault(false)
        if (!ok) return "空间头图下载失败，没写入"

        // ★ 2026-12-07：动图（收藏集的签名 mp4）下到 `space_bg.motion.mp4`。
        //   下失败就清掉旧动图标记，回落静图（避免换了静图还在播上一张）。
        val motionFile = java.io.File(dir, "space_bg.motion.mp4")
        var motionOk = false
        if (anim.isNotBlank()) {
            motionOk = runCatching {
                // ★ 2026-12-07：收藏集的签名 mp4 动辄上百 MB（实测 115MB），
                //   原来 20s 超时经常下不完 ⇒ motionOk=false ⇒ 应用后是静图。
                //   这里给 90s，并按"文件是否真的写出"判定。
                val bytes = fetchBytes(anim, 90_000, MAX_MOTION_BYTES) ?: return@runCatching false
                if (bytes.isEmpty()) return@runCatching false
                motionFile.writeBytes(bytes)
                motionFile.length() > 0L
            }.getOrDefault(false)
        }
        // **根因**：
        //   记录里的 `anim` 全都指向同一个 `space_bg.motion.mp4`（"当前生效"那份，
        //   每次应用都被覆盖），所以点任何一条都播同一个视频。
        //   这里给每条记录各存一份**独立的动图源文件**（按内容 hash 命名），
        //   记录指向自己那份；应用某条时再复制成 space_bg.motion.mp4。
        var motionRecordPath = ""
        if (motionOk) {
            motionRecordPath = runCatching {
                val bytes = motionFile.inputStream().use {
                    com.bilipnp.app.core.util.SafeIo.readBytesCapped(it, MAX_MOTION_BYTES)
                }
                val srcDir = java.io.File(dir, "src").apply { mkdirs() }
                val h = java.security.MessageDigest.getInstance("SHA-1")
                    .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
                    .take(16) + ".mp4"
                val f = java.io.File(srcDir, h)
                if (!f.exists() || f.length() == 0L) f.writeBytes(bytes)
                "file://" + f.absolutePath
            }.getOrDefault("")
        }
        if (motionOk) {
            Prefs.putLocal(
                com.bilipnp.app.feature.roam.SpaceCoverOverride.K_MOTION_FILE,
                motionFile.absolutePath,
            )
            Prefs.putLocal(com.bilipnp.app.feature.roam.SpaceCoverOverride.K_MOTION_ON, true)
        } else {
            Prefs.putLocal(com.bilipnp.app.feature.roam.SpaceCoverOverride.K_MOTION_ON, false)
            runCatching { motionFile.delete() }
        }

        Prefs.putLocal(
            com.bilipnp.app.feature.roam.SpaceCoverOverride.K_FILE,
            target.absolutePath,
        )
        Prefs.putLocal(com.bilipnp.app.feature.roam.SpaceCoverOverride.K_ON, true)
        // ★ 2026-12-07：页面开关键也要一起打开 —— `switchOn()` 要求两个键都为真，
        //   否则「应用」之后功能仍然不生效（用户会以为应用没反应）。
        Prefs.putLocal(com.bilipnp.app.feature.roam.SpaceCoverOverride.K_PAGE_ON, true)
        Prefs.putLocal("roam.space_bg_url", "file://" + target.absolutePath)
        // 记录"最近一次应用的头图名称"——名称显示用它，而不是列表第一条
        Prefs.putLocal(
            com.bilipnp.app.feature.roam.SpaceCoverImageHook.K_APPLIED_NAME,
            name.ifBlank { "本地空间头图" },
        )
        //   `file://` 在 WebUI（about:blank 页面）里加载不了，这里额外生成一张
        //   256px 的 data URL 给页面缩略图用（原图 3MB 直接 base64 会拖死 WebView）。
        var thumbData = ""
        runCatching {
            val bmp = android.graphics.BitmapFactory.decodeFile(target.absolutePath)
                ?: return@runCatching
            val side = 256
            val scale = side.toFloat() / maxOf(bmp.width, bmp.height)
            val small = android.graphics.Bitmap.createScaledBitmap(
                bmp,
                (bmp.width * scale).toInt().coerceAtLeast(1),
                (bmp.height * scale).toInt().coerceAtLeast(1),
                true,
            )
            val bos = java.io.ByteArrayOutputStream()
            small.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, bos)
            if (small !== bmp) small.recycle()
            bmp.recycle()
            val b64 = android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
            thumbData = "data:image/jpeg;base64," + b64
            Prefs.putLocal("roam.space_bg_thumb", thumbData)
        }
        // ★ 2026-11-13：记录里**不能**都指向 `space/space_bg.img` —— 那是"当前生效"
        //   那一份，每次应用都会覆盖它，于是列表里点旧记录「应用」看到的是最后一张图
        // 这里给每个来源各存一份 src 文件，
        //   记录指向自己那份；应用某条记录时再把它复制成 space_bg.img。
        val recordPath = runCatching {
            val src = if (url.startsWith("file://")) {
                java.io.File(url.removePrefix("file://"))
            } else target
            val bytes = src.inputStream().use {
                com.bilipnp.app.core.util.SafeIo.readBytesCapped(it, MAX_IMAGE_BYTES)
            }
            val srcDir = java.io.File(dir, "src").apply { mkdirs() }
            val name0 = java.security.MessageDigest.getInstance("SHA-1")
                .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
                .take(16) + ".img"
            val f = java.io.File(srcDir, name0)
            if (!f.exists() || f.length() == 0L) f.writeBytes(bytes)
            "file://" + f.absolutePath
        }.getOrDefault("file://" + target.absolutePath)
        rememberCat(
            "space_bg", name.ifBlank { "本地空间头图" }, recordPath, "本地文件", thumbData,
            anim = motionRecordPath,
        )
        Logger.i("entry", "space_bg local applied bytes=" + target.length() + " motion=" + motionOk)
        return when {
            motionOk -> "已应用为本地空间头图（动图，只有你自己看得到）"
            anim.isNotBlank() -> "动图下载失败（签名可能已过期），已应用静图；重开收藏集再试"
            else -> "已应用为本地空间头图（只有你自己看得到）"
        }
    }

    // ---- 收藏集（典藏卡）缓存与抓取 -------------------------------------


    /**
     * 详情缓存（2026-11-10 第二轮重做）：**每套一个文件**。
     *
     *
     * 根因有两条，都出在旧实现「所有详情塞进一个 Prefs 字符串」：
     * 1. `suit/detail` 一份响应 ~38KB，`Prefs` 单值上限 256KB ⇒ **缓存到第 7 套左右就写不进去了**
     *    （`putLocal` 静默丢弃），这套主题此后永远「正在加载」；
     * 2. 加载失败/没写进去时，`skinDetail` 每次渲染都开一个新线程重抓，抓完又 `refresh()`
     *    → 页面重绘 → 还是空 → 再抓……**无限循环**，表现就是一直闪、一直在跳。
     *
     * 现在：
     * - 缓存落到 `files/bilipnp/detail/<id>.json`（无大小上限，一次写一个文件）；
     * - 每套最多抓一次（[detailInflight]），失败记进 [detailFailed]，
     *   页面显示「抓取失败 + 重新抓取」而不是自动重试；
     * - 只在**真的抓到**时才 `refresh()`。
     */
    private fun detailDir(ctx: Context): java.io.File =
        java.io.File(ctx.filesDir, "bilipnp/detail")


    private fun detailFile(ctx: Context, id: Long): java.io.File =
        java.io.File(detailDir(ctx), "$id.json")


    internal fun readDetail(ctx: Context, id: Long): String {
        val f = detailFile(ctx, id)
        if (!f.isFile || f.length() == 0L) {
            // 兼容旧版：早期把详情存在 Prefs 里，读一次就迁移过来
            val legacy = readLegacyDetail(id)
            if (legacy.isNotBlank()) {
                runCatching { writeDetail(ctx, id, legacy) }
                return legacy
            }
            return ""
        }
        return runCatching { f.readText() }.getOrDefault("")
    }


    private fun writeDetail(ctx: Context, id: Long, json: String) {
        runCatching {
            val dir = detailDir(ctx)
            dir.mkdirs()
            val f = detailFile(ctx, id)
            f.writeText(json)
            // 顺便把超过 20 套的旧文件清掉，避免无限增长
            val files = dir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
            files.drop(20).forEach { runCatching { it.delete() } }
            // 顺手把「这套包含哪些部件」记进索引，供本地装扮库筛选
            runCatching { PartIndex.record(ctx, id, json) }
        }.onFailure { Logger.w("entry", "detail cache write failed " + it.javaClass.simpleName) }
    }


    private fun clearDetail(ctx: Context, id: Long) {
        runCatching { detailFile(ctx, id).delete() }
        runCatching { clearLegacyDetail(id) }
    }


    /** 旧版缓存（单键 JSON），只用于一次性迁移。 */
    private const val K_DETAIL_CACHE = "roam.detail_cache"


    private fun readLegacyDetail(id: Long): String {
        val raw = Prefs.string(K_DETAIL_CACHE)
        if (raw.isBlank()) return ""
        val obj = runCatching { org.json.JSONObject(raw) }.getOrNull() ?: return ""
        return obj.optString(id.toString())
    }


    private fun clearLegacyDetail(id: Long) {
        val raw = Prefs.string(K_DETAIL_CACHE)
        if (raw.isBlank()) return
        val obj = runCatching { org.json.JSONObject(raw) }.getOrNull() ?: return
        runCatching { obj.remove(id.toString()) }
        Prefs.putLocal(K_DETAIL_CACHE, obj.toString())
    }


    /** 正在抓取的 id（防重复线程）。 */
    private val detailInflight = java.util.Collections.synchronizedSet(HashSet<Long>())


    /** 抓取失败过的 id（不再自动重试，等用户点「重新抓取」）。 */
    private val detailFailed = java.util.Collections.synchronizedSet(HashSet<Long>())

    /**
     * 后台抓一次详情；成功才刷新页面。
     *
     * @return true = 这次真的起了抓取（调用方照常显示「正在加载」）；
     *         false = 已在抓 / 已失败过（调用方显示失败页或继续等）
     */

    /** 详情接口确认“没有内容”的 id（持久化），列表里不再展示。 */
    internal fun badIdSet(): MutableSet<Long> =
        Prefs.string("roam.skinlib.badids").split(',')
            .mapNotNull { it.trim().toLongOrNull() }.toMutableSet()


    private fun markBadId(id: Long) {
        val s = badIdSet()
        if (s.add(id)) Prefs.putLocal("roam.skinlib.badids", s.joinToString(","))
    }


    private fun fetchDetailOnce(ctx: Context, id: Long): Boolean {
        if (id in detailInflight || id in detailFailed) return false
        detailInflight.add(id)
        Bg.io {
            val detail = runCatching { GarbCrawler.fetchDetail(id) }.getOrNull()
            // 有 suit_items 或顶层 properties 才算有内容；否则标记为坏条目
            val hasContent = detail != null && (
                detail.optJSONObject("suit_items") != null ||
                    detail.optJSONObject("properties") != null ||
                    detail.optJSONObject("data")?.optJSONObject("suit_items") != null
                )
            val ok = hasContent
            Logger.i("entry", "detail fetch id=$id ok=$ok len=" + (detail?.toString()?.length ?: -1))
            if (ok) {
                writeDetail(ctx, id, detail.toString())
                detailFailed.remove(id)
            } else {
                detailFailed.add(id)
                markBadId(id)
            }
            detailInflight.remove(id)
            // 成功失败都刷新：失败时页面要从「正在加载」切到「抓取失败 + 重新抓取」。
            // 不会无限循环——fetchDetailOnce 遇到 detailFailed 里的 id 直接返回 false。
            refresh()
        }
        return true
    }


    /**
     * 装扮详情（2026-11-10 改版）：**每个部件分类一行**，右侧显示数量，点进去才是具体条目。
     *
     * 「装扮库里点开皮肤应该改成显示收藏集、卡面背景、表情包等等这些条目
     * 多张的不单独一个个显示，应该点进去再显示有几个并显示缩略图和应用和保存按钮，
     * 外面就不要应用和保存按钮了」。
     *
     * ⇒ 本页只做**分类索引**（不再有应用/保存按钮），条目在 [skinCat] 里。
     */
    fun skinDetail(ctx: Context, cl: ClassLoader, id: Long): List<UiNode> {
        if (id <= 0L) return listOf(UiNode.Note("装扮 id 无效"))
        val cached = readDetail(ctx, id)
        if (cached.isBlank()) {
            val started = fetchDetailOnce(ctx, id)
            val reload = UiNode.Action(
                title = "重新抓取", key = "beauty:detail_reload", summary = "",
            ) {
                detailFailed.remove(id)
                fetchDetailOnce(ctx, id)
                refresh()
            }
            return if (started) {
                listOf(UiNode.Note("正在加载 #$id 的详情…"), reload)
            } else {
                listOf(
                    UiNode.Note("这套装扮的详情没抓到（网络或接口问题）。点下面重新抓取，不会自动重试。"),
                    reload,
                )
            }
        }

        val detail = runCatching { org.json.JSONObject(cached) }.getOrNull()
            ?: return listOf(UiNode.Note("详情解析失败"))

        val nodes = ArrayList<UiNode>()
        val policy = com.bilipnp.app.feature.roam.GarbDetailPolicy
        val name = policy.nameOf(detail).ifBlank { "装扮 #$id" }
        nodes.add(UiNode.Note(name))

        //   实测详情接口只有三种形态（见 GarbDetailPolicy 的 KDoc）：
        //   ① 套装（有 suit_items）② 单品（顶层 properties 就是皮肤）③ 空壳（真没数据）。
        //   旧代码只认 ①，②③ 一律报「suit_items 缺失」，所以看起来"全是没数据"。
        val suit = policy.suitItemsOf(detail)?.takeIf { it.length() > 0 }
            ?: policy.singleAsSuit(detail)
        if (suit == null) {
            nodes.add(UiNode.Note(policy.reason(detail)))
            nodes.add(
                UiNode.Buttons(
                    title = "",
                    key = "beauty:detail_dead",
                    summary = "",
                    items = listOf(
                        UiNode.Buttons.Item(label = "重新抓取") {
                            clearDetail(ctx, id)
                            detailFailed.remove(id)
                            fetchDetailOnce(ctx, id)
                            refresh()
                        },
                        UiNode.Buttons.Item(label = "返回上一页", danger = false) {
                            // 交给页面自己的返回（WebUI 会把这条当成动作，这里只是提示）
                            MenuKit.toast(ctx, "点顶部的「返回上一页」回列表")
                        },
                    ),
                ),
            )
            return nodes
        }
        if (policy.classify(detail) == com.bilipnp.app.feature.roam.GarbDetailPolicy.Kind.SINGLE) {
            nodes.add(
                UiNode.Note(
                    "这是「单品」装扮（没有分部件），皮肤数据直接可用；下面按分类列出。",
                ),
            )
        }
        for (cat in suit.keys()) {
            val arr = suit.optJSONArray(cat) ?: continue
            if (arr.length() == 0) continue
            val label = CAT_LABEL[cat] ?: cat
            // 2026-11-10：数量必须和分类页里的条目数**完全一致**，否则用户点进去
            // 看到 8 条、外面写 16 个。统一走 categoryEntries() 数。
            val count = categoryEntries(ctx, id, cat, arr, "").size
            val tags = ArrayList<String>()
            if (cat in APPLY_CATS) tags.add("可应用")
            if (cat in SAVE_CATS) tags.add("可保存")
            nodes.add(
                UiNode.Nav(
                    title = label,
                    key = "beauty:detail_cat:" + cat,
                    summary = count.toString() + " 个" +
                        (if (tags.isEmpty()) "" else " · " + tags.joinToString("/")),
                    pageId = MenuKit.PAGE_SKIN_CAT_PREFIX + id + ":" + cat,
                ),
            )
        }
        nodes.add(
            UiNode.Action(title = "重新抓取详情", key = "beauty:detail_reload2", summary = "") {
                clearDetail(ctx, id)
                detailFailed.remove(id)
                fetchDetailOnce(ctx, id)
                refresh()
            },
        )
        return nodes
    }


    /**
     * 每类部件的**缩略图优先键** —— 已抽到 [com.bilipnp.app.feature.roam.GarbImageKeys]。
     *
     * 为什么必须这样（2026-11-10 「收藏集卡面显示的缩略图不对……卡面背景也是感觉
     * 不太对。空间背景显示的第一张感觉不太对」）：
     * `suit/detail` 的 properties 里混着 `image_preview_small`（小预览）和
     * `fan_no_image`（粉丝牌图标），`JSONObject` 键序不保证，按"所有 http 图"收就会抓错。
     * 现在按分类的明确优先顺序取第一张，空间背景按横/竖「组」拆。
     */
    private fun collectUrls(cat: String, props: org.json.JSONObject): List<String> =
        com.bilipnp.app.feature.roam.GarbImageKeys.images(cat, props)


    /** 空间背景：第 index 组（0 起）的横/竖图。 */
    private fun spaceBgPair(props: org.json.JSONObject, index: Int): Pair<String, String> =
        com.bilipnp.app.feature.roam.GarbImageKeys.spacePairs(props)
            .getOrNull(index) ?: ("" to "")


    /** 这套空间背景有几组。 */
    private fun spaceBgCount(props: org.json.JSONObject): Int =
        com.bilipnp.app.feature.roam.GarbImageKeys.spacePairs(props).size


    /**
     * 一个「可展示条目」：标题 + 缩略图 + 应用/保存要用的载荷。
     * [motion] = 该条目的动图 mp4（空间背景或动态主题皮肤，可为空）；
     * [dynamic] = 主题皮肤是否为动态主题（我的页背景 mp4 或底栏图标动画）。
     */
    internal class Entry(
        val title: String,
        val thumb: String,
        val saveUrls: List<String>,
        val onApply: () -> Unit,
        val motion: String = "",
        val dynamic: Boolean = false,
    )


    /**
     * 把一个部件分类拆成**可见条目**（2026-11-10）。
     *
     * - `space_bg`：一组横+竖图算一条（最多 8 条），缩略图用横图；
     * - 其它分类：一个 item 算一条，缩略图按 [CAT_IMAGE_KEYS] 挑。
     */
    internal fun categoryEntries(
        ctx: Context,
        id: Long,
        cat: String,
        arr: org.json.JSONArray,
        detailName: String,
    ): List<Entry> {
        val label = CAT_LABEL[cat] ?: cat
        val out = ArrayList<Entry>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val props = item.optJSONObject("properties") ?: continue
            val itemName = item.optString("name").trim().ifBlank { label }
            // 显示名：一套装扮里同类部件往往同名，带序号才分得清
            val nameWithIndex =
                if (arr.length() > 1) itemName + " " + (i + 1) + "/" + arr.length() else itemName
            if (cat == "space_bg") {
                val n = spaceBgCount(props)
                for (k in 0 until n) {
                    val (land, port) = spaceBgPair(props, k)
                    val urls = listOf(land, port).filter { it.startsWith("http") }
                    // ★ 2026-12-24：空间背景的属性里除了 imageN_landscape/portrait 静图，还有
                    //   space_N_mp4_horizontal / space_N_mp4_vertical（动图 mp4）。
                    //   实测 20 份缓存详情（58 组）里这两个字段全是空串，所以目前只有静图可看；
                    //   有值时预览走 previewMedia 的动图分支（下载缓存 → 播放）。
                    val motion = listOf(
                        "space_${k + 1}_mp4_horizontal", "space_${k + 1}_mp4_vertical",
                    ).map { com.bilipnp.app.feature.roam.GarbImageKeys.normalize(props.optString(it)) }
                        .firstOrNull { it.startsWith("http") }.orEmpty()
                    out.add(
                        Entry(
                            title = nameWithIndex + " · 第 " + (k + 1) + "/" + n + " 组",
                            thumb = land,
                            saveUrls = urls,
                            onApply = { applyOne(ctx, id, cat, props, item, k) },
                            motion = motion,
                        ),
                    )
                }
                continue
            }
            val urls = collectUrls(cat, props)
            //   emoji_package 的 properties 里有 `item_emoji_list`（整包 20 张），
            //   旧实现只存了包封面 `image` 一张。
            val saveUrls = when {
                cat == "emoji_package" -> {
                    val pack = com.bilipnp.app.feature.roam.GarbImageKeys
                        .emojiPackImages(props)
                    if (pack.isNotEmpty()) pack else urls
                }
                // 点赞动效的 .bin/.svga 是 SVGA 容器，不是图片；保存只存预览图，
                // 避免把二进制文件当成 PNG 塞进相册。
                cat == "thumbup" -> urls.filterNot {
                    it.substringBefore('?').endsWith(".bin", true) ||
                        it.substringBefore('?').endsWith(".svga", true)
                }
                else -> urls
            }
            val emoteCount =
                if (cat == "emoji_package") saveUrls.size else 0
            // ★ 2026-12-24：主题皮肤区分动态/静态 —— 我的页背景 mp4（head_myself_mp4_bg / _list）
            //   或底栏图标动画（tail_icon_ani=true）即动态主题；其余为静态主题。
            val skinMotion = if (cat == "skin") skinMotionOfProps(props) else ""
            val skinDynamic = cat == "skin" && skinDynamicOfProps(props)
            out.add(
                Entry(
                    title = if (emoteCount > 0) nameWithIndex + " · " + emoteCount + " 个表情" else nameWithIndex,
                    // 缩略图用「展示用方图」，保存仍用原图（两者键不同，见 GarbImageKeys）
                    thumb = com.bilipnp.app.feature.roam.GarbImageKeys
                        .cover(cat, props),
                    saveUrls = saveUrls,
                    onApply = { applyOne(ctx, id, cat, props, item, 0) },
                    motion = skinMotion,
                    dynamic = skinDynamic,
                ),
            )
        }
        return out
    }


    private fun applyOne(
        ctx: Context,
        id: Long,
        cat: String,
        props: org.json.JSONObject,
        item: org.json.JSONObject,
        imageIndex: Int,
    ) {
        Bg.io {
            val msg = runCatching {
                when (cat) {
                    "skin" -> {
                        // ★★ 2026-12-06：
                        //   这里原来传空名字给 applyFromProps，然后再拿 Garb JSON 以
                        //   `装扮#<id>` 为名**存第二次**。applyFromProps 内部已经
                        //   saveToLibrary（带真名 + user_equip 形态，缩略图可算），
                        //   这次二次入库只会造出一条「名字是编号、JSON 是 Garb 形态、
                        //   取不到 properties 所以没有缩略图」的重复条目。
                        //   现在名字由 applyFromProps 自己补全，这里不再重复入库。
                        ThemeApplyFeature.applyFromProps(ctx, id, "", props) { }
                        "已应用并保存到本地"
                    }
                    "pendant" -> {
                        // 2026-11-13：原来只认 image_avatar / garb_avatar，挂件 properties
                        // 若用别的键（image / image_preview）就拿不到 url → 写空值 →
                        // 功能永远 enabled=false，表现就是「点了应用没变化」。
                        // 现在按 GarbImageKeys 的挂件优先键取（宽松判定，不卡扩展名）。
                        val keys = com.bilipnp.app.feature.roam.GarbImageKeys
                        val url = keys.normalize(
                            keys.cover("pendant", props)
                                .ifBlank { props.optString("image_enhance") }
                                .ifBlank { props.optString("image") }
                                .ifBlank { props.optString("garb_avatar") }
                                .ifBlank { props.optString("image_avatar") },
                        )
                        if (!url.startsWith("http") || url.contains("/bfs/face/")) {
                            "这套没有可用的挂件图（properties 里只有默认头像占位）"
                        } else {
                            Prefs.putLocal(PendantFeature.K_PENDANT_URL, url)
                            Prefs.putLocal(PendantFeature.K_PENDANT_ON, true)
                            rememberCat(
                                "pendant",
                                item.optString("name").ifBlank { "头像挂件" },
                                url,
                            )
                            Logger.i("entry", "pendant applied img=" + url.take(110))
                            "已应用头像框（重启哔哩哔哩生效）"
                        }
                    }
                    // ★ 2026-12-11：评论背景 / 点赞效果 / 加载动画 / 进度条应用已整体下线。
                    "loading", "comment_bg", "play_icon", "thumbup", "card_bg" -> {
                        "「" + (CAT_LABEL[cat] ?: cat) + "」只支持「保存」到本地，不支持应用"
                    }
                    "space_bg" -> {
                        // 2026-11-10：写进当前主题的 suit_items，由宿主自己渲染
                        // 2026-11-12：同时记本地列表（名称 + 来源 = 装扮名），
                        //   页面顶部「当前空间头图」行才有东西可显示。
                        // ★ 2026-11-13：**服务端字段本地写不渲染**（要大会员），
                        //   「应用不生效」就是这条路径只写了 suit_items。现在必须
                        //   走本地文件 + SpaceCoverOverride（只自己可见）。
                        val land = props.optString("image${imageIndex + 1}_landscape")
                            .ifBlank { props.optString("image${imageIndex + 1}_portrait") }
                        applySpaceBgNow(
                            ctx,
                            land,
                            item.optString("name").ifBlank { "空间头图" } +
                                " 第 " + (imageIndex + 1) + " 张",
                        )
                    }
                    // ★ 2026-12-09 表情「应用」已下线（9.21 发不出去）。
                    //   装扮详情页对表情包只保留「保存」（图片进相册），不再写任何
                    //   本地表情库 / 主题字段。
                    "emoji_package", "emoji" -> {
                        "表情包只支持「保存」到本地，不支持应用"
                    }
                    "card" -> {
                        // ★ 2026-12-11：动态卡片应用已整体下线，装扮详情只保留「保存」。
                        "动态卡片只支持「保存」到本地，不支持应用"
                    }
                    "card_bg" -> {
                        // B 站套装里 card_bg 就是「评论背景」；应用已下线，只保留保存。
                        "「评论背景」只支持「保存」到本地，不支持应用"
                    }
                    else -> "「" + (CAT_LABEL[cat] ?: cat) + "」暂不支持应用"
                }
            }.getOrDefault("应用失败")
            MenuKit.toast(ctx, msg.toString())
        }
    }

}
