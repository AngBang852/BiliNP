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
 * 「美化 → 本地装扮 → 启动图」子系统（2026-12-31 审核修复 P2-2：从 BeautySubMenus.kt 整体搬出，
 * 17 个成员 / 约 425 行）。
 *
 * 内容：splashHome 页面、SplashEntry、splashEntries / saveSplashEntries / rememberSplash / splashList /
 * saveSplashList、applyImageAsSplash、promptImageTarget、refreshSplashAnim、fileNameOf、
 * K_SPLASH_LIST / K_SPLASH_CUR_NAME / K_SPLASH_CUR_SOURCE，以及转发到 BeautySkinHome / BeautySkinDetail /
 * BeautyItemHome 的 refresh / fetchBytes / previewMedia / confirmDelete / MAX_IMAGE_BYTES / MAX_MOTION_BYTES 别名。
 * 原 BeautySubMenus 保留入边名字的薄委托（见其文件头）。
 */
internal object BeautySplash {

    internal const val MAX_IMAGE_BYTES = BeautyItemHome.MAX_IMAGE_BYTES


    internal fun refresh() = BeautyItemHome.refresh()


    internal fun fetchBytes(url: String, timeoutMs: Int = 10_000, maxBytes: Long = MAX_IMAGE_BYTES): ByteArray? =
        BeautyItemHome.fetchBytes(url, timeoutMs, maxBytes)


    internal fun previewMedia(ctx: Context, title: String, stillUrl: String, motionUrl: String) =
        BeautyItemHome.previewMedia(ctx, title, stillUrl, motionUrl)


    internal fun confirmDelete(ctx: Context, what: String, onDone: (Boolean) -> Unit) =
        BeautyItemHome.confirmDelete(ctx, what, onDone)


    internal const val MAX_MOTION_BYTES = BeautySkinDetail.MAX_MOTION_BYTES


    /**
     * 任意图片 → 启动页（模块自己的启动图替换）。
     *
     * **根因找到了**：
     *   `SplashFeature.localSplashBitmap()` 只认 `data:image` / `file://` / `local` 三种，
     *   直接写 http URL 会落到 `else -> null`，永远没图。
     *   ⇒ 这里**先把图下载到本地**（`splash/image.img`），再写 `local` 哨兵，
     *   符合 2026-11-08 v4 的存储契约。
     *
     *   加了 `anim` 参数：动图卡除了首帧 `image.img`，还把签名 mp4 下到
     *   `splash/image.mp4` 并打开 `roam.splash_image_motion`；覆盖层用
     *   `TextureView + MediaPlayer` 播它。**静图始终保留**（首帧兜底 / 窗口背景 /
     *   列表缩略图），mp4 下载失败就自动退回静图，不会出现黑屏。
     *
     * @param anim 动图（签名 mp4）地址；空 = 只应用静图，同时**清掉**旧的动图标记
     *   （否则换回静图后启动页还在播上一张的动图）
     */
    internal fun applyImageAsSplash(
        ctx: Context,
        url: String,
        name: String = "",
        source: String = "",
        anim: String = "",
    ) {
        if (url.isBlank()) {
            MenuKit.toast(ctx, "这张图没有可用地址")
            return
        }
        Bg.io {
            // ★ 2026-11-12：必须写到**宿主**的外部目录 —— SplashFeature 读取时用的是
            //   `Prefs.appContext`（宿主 tv.danmaku.bili），菜单里的 ctx 可能是模块自己，
            //   写到模块目录就读不到（真机日志：`ext=[logo.img] int=[]`）。
            val host = com.bilipnp.app.core.config.Prefs.appContext ?: ctx
            val dir = (host.getExternalFilesDir(null) ?: host.filesDir).let {
                java.io.File(it, "splash").apply { mkdirs() }
            }
            val stillFile = java.io.File(dir, com.bilipnp.app.feature.roam.SplashFeature.STILL_FILE)
            val motionFile = java.io.File(dir, com.bilipnp.app.feature.roam.SplashFeature.MOTION_FILE)

            val stillOk = runCatching {
                val bytes = fetchBytes(url, 10_000) ?: return@runCatching false
                stillFile.writeBytes(bytes)
                stillFile.length() > 0L
            }.getOrDefault(false)
            if (!stillOk) {
                MenuKit.toast(ctx, "启动图下载失败，没写入")
                return@io
            }

            // ---- 动图：下载 mp4；失败就删掉旧文件并回落静图 ----
            var motionOk = false
            if (anim.isNotBlank()) {
                motionOk = runCatching {
                    val bytes = fetchBytes(anim, 60_000, MAX_MOTION_BYTES) ?: return@runCatching false
                    // 少于 4KB 基本是错误页 / 空壳，别当视频写进去
                    if (bytes.size < 4096) return@runCatching false
                    motionFile.writeBytes(bytes)
                    motionFile.length() > 4096L
                }.getOrDefault(false)
            }
            if (!motionOk) runCatching { motionFile.delete() }

            Prefs.putLocal(Prefs.K_ROAM_SPLASH_IMAGE_URL, "local")
            Prefs.putLocal(Prefs.K_ROAM_SPLASH_IMAGE_ON, true)
            Prefs.putLocal(Prefs.K_ROAM_SPLASH_MOTION, motionOk)
            Prefs.putLocal(K_SPLASH_CUR_NAME, name)
            Prefs.putLocal(K_SPLASH_CUR_SOURCE, source)
            // 记录里**始终**保留 anim（哪怕这次下载失败）：这张卡本来就是动图，
            // 保留下来列表才会继续显示「应用动图 / 应用静图」两个按钮，
            // 重开收藏集后 `promptImageTarget` 会用新签名覆盖它，一次自愈。
            rememberSplash(url, name = name, source = source, anim = anim)
            Logger.i(
                "entry",
                "splash apply still=" + stillFile.length() + "B motion=" + motionOk +
                    (if (motionOk) " " + motionFile.length() + "B" else ""),
            )
            MenuKit.toast(
                ctx,
                when {
                    motionOk -> "已应用动图到启动页（下次冷启动生效）"
                    anim.isNotBlank() -> "动图下载失败（签名可能已过期），已应用静图；重开收藏集再试"
                    else -> "已应用到启动页（下次冷启动生效）"
                },
            )
            refresh()
        }
    }


    /**
     * 旧启动图记录只有**过期的远程签名**。按 `source` 回查本地收藏集，重新拉一次
     * `lottery/detail/v2`，拿同名卡的新 `animation` 直链。
     */
    private fun refreshSplashAnim(ctx: Context, e: SplashEntry): String? = runCatching {
        val acts = com.bilipnp.app.feature.roam.DCardLibraryStore.all(ctx)
        val key = e.source.substringBefore("·").trim()
        val entry = acts.firstOrNull { it.name == e.source }
            ?: acts.firstOrNull { it.name == key }
            ?: acts.firstOrNull { e.source.contains(it.name) || it.name.contains(key) }
        if (entry == null) {
            Logger.w("roam", "splash refresh miss act source=" + e.source + " acts=" + acts.size)
            return@runCatching null
        }
        val act = com.bilipnp.app.feature.roam.DigitalCardPolicy.Act(
            entry.id, entry.lotteryId, entry.name, entry.cover, entry.sold,
        )
        val cards = com.bilipnp.app.feature.roam.DigitalCard.cards(act)
        val card = cards.firstOrNull { it.name == e.name }
            ?: cards.firstOrNull { it.name.contains(e.name) || e.name.contains(it.name) }
            ?: cards.firstOrNull { it.image == e.url }
        if (card == null) {
            Logger.w(
                "roam",
                "splash refresh miss card name=" + e.name + " act=" + entry.id +
                    " cards=" + cards.size,
            )
            return@runCatching null
        }
        Logger.i(
            "roam",
            "splash refresh anim name=" + e.name + " act=" + entry.id +
                " cards=" + cards.size + " anim=" + card.animation.take(60),
        )
        card.animation.takeIf { it.startsWith("http") }
    }.getOrNull()


    /** 本地启动图库（2026-11-10）：选过的图都记下来，可随时切回。 */
    private const val K_SPLASH_LIST = "roam.splash_images"


    /**
     * 一条启动图记录（2026-11-12：从纯 URL 升级成带名字与来源）。
     *
     * 2026-12-06 再加 [anim]：收藏集动图卡应用成启动图后，`url` 只是**静图**（列表缩略图
     * 与兜底画面），真正的启动图是签名 mp4。签名约 2 小时过期，所以这里存原地址，
     * 点「应用」时重新下载；过期就退回静图并提示重开收藏集。
     */
    internal data class SplashEntry(
        val url: String,
        val name: String,
        val source: String,
        val anim: String = "",
    ) {
        /** 这条记录是不是动图（能播才叫动图）。 */
        val motion: Boolean get() = anim.isNotBlank()
    }


    /**
     * 读启动图列表。
     *
     * 兼容三种格式：纯字符串数组（最旧）/ `{url,name,source}`（2026-11-12）/
     * `{url,name,source,anim}`（2026-12-06 动图）。旧记录没有名字就用 URL 文件名兜底。
     */
    internal fun splashEntries(): List<SplashEntry> {
        val raw = Prefs.string(K_SPLASH_LIST)
        if (raw.isBlank()) return emptyList()
        val arr = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<SplashEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
            if (o != null) {
                val u = o.optString("url")
                if (u.isBlank()) continue
                out.add(
                    SplashEntry(
                        u,
                        o.optString("name").ifBlank { fileNameOf(u) },
                        o.optString("source"),
                        o.optString("anim"),
                    ),
                )
            } else {
                val u = arr.optString(i, "")
                if (u.isNotBlank()) out.add(SplashEntry(u, fileNameOf(u), ""))
            }
        }
        return out
    }


    internal fun fileNameOf(url: String): String {
        if (url.startsWith("data:")) return "本地图片"
        val n = url.substringBefore('?').substringAfterLast('/')
        return n.ifBlank { "启动图" }
    }


    internal fun saveSplashEntries(list: List<SplashEntry>) {
        val arr = org.json.JSONArray()
        for (e in list) {
            arr.put(
                org.json.JSONObject()
                    .put("url", e.url)
                    .put("name", e.name)
                    .put("source", e.source)
                    .put("anim", e.anim),
            )
        }
        Prefs.putLocal(K_SPLASH_LIST, arr.toString())
    }


    /**
     * 记一条启动图。
     *
     * @param name 显示名（本地图给文件名，卡面给卡名）
     * @param source 来源（「本地文件 · 路径」/「主题 · 名称」/「收藏集 · 名称」）
     * @param anim 动图（签名 mp4）地址；空 = 静图。同一个 `url` 再次记录时**以新值为准**
     *   （动图卡重开收藏集后签名会刷新，旧签名已经不能播）。
     */
    private fun rememberSplash(
        url: String,
        name: String = "",
        source: String = "",
        anim: String = "",
    ) {
        if (url.isBlank()) return
        val list = splashEntries().toMutableList()
        list.removeAll { it.url == url }
        list.add(0, SplashEntry(url, name.ifBlank { fileNameOf(url) }, source, anim))
        while (list.size > 30) list.removeAt(list.size - 1)
        saveSplashEntries(list)
    }


    /** 「当前启动图」行的 key。 */
    private const val K_SPLASH_CUR_NAME = "roam.splash_cur_name"

    private const val K_SPLASH_CUR_SOURCE = "roam.splash_cur_source"


    /**
     * 「启动图」子页（2026-11-12 重排）。
     *
     * - 「选择本地图片」「选择 Logo 图片」改成**按钮放一行**；
     * - 启动图列表直接给**预览缩略图**，不要「预览」按钮；
     * - 标题不用「启动图 1/2」，直接显示**文件名**（本地图=本地文件名，卡面=原名称）；
     * - 每行还要显示**来源**（本地文件地址 / 主题名 / 收藏集名）；
     * - 列表放到**最下面**；开关类不再分两张卡片。
     */
    fun splashHome(ctx: Context, cl: ClassLoader): List<UiNode> {
        val nodes = ArrayList<UiNode>()
        nodes.add(
            UiNode.Switch(
                title = "替换启动图",
                key = Prefs.K_ROAM_SPLASH_IMAGE_ON,
                summary = "",
                read = { Prefs.bool(Prefs.K_ROAM_SPLASH_IMAGE_ON) },
                write = { Prefs.putLocal(Prefs.K_ROAM_SPLASH_IMAGE_ON, it) },
            ),
        )
        nodes.add(
            UiNode.Switch(
                title = "替换启动 Logo",
                key = Prefs.K_ROAM_SPLASH_LOGO_ON,
                summary = "",
                read = { Prefs.bool(Prefs.K_ROAM_SPLASH_LOGO_ON) },
                write = { Prefs.putLocal(Prefs.K_ROAM_SPLASH_LOGO_ON, it) },
            ),
        )
        // 两个「选择」并排一行
        nodes.add(
            UiNode.Buttons(
                title = "",
                key = "beauty:splash_pick_row",
                summary = "",
                items = listOf(
                    UiNode.Buttons.Item(label = "选择本地图片") {
                        // 2026-11-12：直接弹系统图库；**取消时不写任何记录**
                        com.bilipnp.app.feature.roam.SplashAction
                            .promptImageDirect(ctx) { ok, msg ->
                                if (ok) {
                                    val url = Prefs.string(Prefs.K_ROAM_SPLASH_IMAGE_URL)
                                    Prefs.putLocal(K_SPLASH_CUR_NAME, fileNameOf(url))
                                    Prefs.putLocal(K_SPLASH_CUR_SOURCE, "本地文件")
                                    rememberSplash(url, source = "本地文件")
                                }
                                MenuKit.toast(ctx, msg)
                                refresh()
                            }
                    },
                    UiNode.Buttons.Item(label = "选择 Logo 图片") {
                        com.bilipnp.app.feature.roam.SplashAction.promptLogo(ctx) { msg ->
                            MenuKit.toast(ctx, msg)
                            refresh()
                        }
                    },
                ),
            ),
        )
        nodes.add(
            UiNode.Switch(
                title = "强制满屏启动图",
                key = Prefs.K_ROAM_SPLASH_FORCE_FULL,
                summary = "",
                read = { Prefs.bool(Prefs.K_ROAM_SPLASH_FORCE_FULL) },
                write = { Prefs.putLocal(Prefs.K_ROAM_SPLASH_FORCE_FULL, it) },
            ),
        )
        nodes.add(
            UiNode.Switch(
                title = "开屏页背景色跟随深色模式",
                key = Prefs.K_ROAM_SPLASH_DARK_BG,
                summary = "",
                read = { Prefs.bool(Prefs.K_ROAM_SPLASH_DARK_BG) },
                write = { Prefs.putLocal(Prefs.K_ROAM_SPLASH_DARK_BG, it) },
            ),
        )
        //   标题固定写「当前启动图」，名称与来源放副标题，两者都不会再被空值吃掉。
        val curRaw = Prefs.string(Prefs.K_ROAM_SPLASH_IMAGE_URL)
        if (curRaw.isNotBlank()) {
            val splashDir = (ctx.getExternalFilesDir(null) ?: ctx.filesDir).let {
                java.io.File(it, "splash")
            }
            val stillFile = java.io.File(splashDir, com.bilipnp.app.feature.roam.SplashFeature.STILL_FILE)
            val motionFile = java.io.File(splashDir, com.bilipnp.app.feature.roam.SplashFeature.MOTION_FILE)
            val previewUrl = when {
                curRaw == "local" && stillFile.isFile -> "file://" + stillFile.absolutePath
                else -> curRaw
            }
            // ★ 2026-12-06：当前启动图如果是动图，点缩略图要能看动图。
            val motionNow = Prefs.bool(Prefs.K_ROAM_SPLASH_MOTION) && motionFile.isFile &&
                motionFile.length() > 0L
            val curName = Prefs.string(K_SPLASH_CUR_NAME)
                .ifBlank { splashEntries().firstOrNull { it.url != "local" }?.name.orEmpty() }
            val curSource = Prefs.string(K_SPLASH_CUR_SOURCE)
            val sub = buildString {
                if (curName.isNotBlank()) append(curName)
                if (curSource.isNotBlank()) {
                    if (isNotEmpty()) append(" · ")
                    append(curSource)
                }
                if (motionNow) {
                    if (isNotEmpty()) append(" · ")
                    append("动图")
                }
            }
            nodes.add(
                UiNode.Thumb(
                    title = "当前启动图",
                    key = "beauty:splash_current",
                    summary = sub,
                    url = previewUrl,
                    preview = {
                        previewMedia(
                            ctx,
                            if (curName.isNotBlank()) curName else "当前启动图",
                            previewUrl,
                            if (motionNow) "file://" + motionFile.absolutePath else "",
                        )
                    },
                    items = emptyList(),
                ),
            )
        }
        // ---- 列表放最下面 ----
        val saved = splashEntries()
        if (saved.isEmpty()) {
            nodes.add(UiNode.Note("本地还没有保存的启动图"))
        } else {
            nodes.add(UiNode.Note("本地启动图库（" + saved.size + "）"))
            for (e in saved) {
                // 动图记录给两个应用按钮，静图记录只有一个。
                val applyItems = ArrayList<UiNode.Buttons.Item>(2)
                applyItems.add(
                    UiNode.Buttons.Item(label = if (e.motion) "应用动图" else "应用") {
                        // ★★ 2026-12-06 真机根因：
                        //   这里原来直接把 **http URL** 写进 `roam.splash_image_url`，
                        //   而 `SplashFeature.localSplashBitmap()` 只解 `data:` / `file://`
                        //   / `local` 三种形态 —— 于是启动图恒为空，
                        //   日志实证：`splash: local image src=https://i0.h ok=false`。
                        //   改成走 applyImageAsSplash：先下到 `splash/image.img` 再写 `local`。
                        // 动图记录把签名 mp4 一起带下去；签名过期会自动退回静图并提示。
                        applyImageAsSplash(ctx, e.url, e.name, e.source, e.anim)
                    },
                )
                if (e.motion) {
                    applyItems.add(
                        UiNode.Buttons.Item(label = "应用静图") {
                            applyImageAsSplash(ctx, e.url, e.name, e.source)
                        },
                    )
                }
                applyItems.add(
                    UiNode.Buttons.Item(label = "删除", danger = true) {
                        confirmDelete(ctx, e.name) {
                            saveSplashEntries(splashEntries().filterNot { it.url == e.url })
                            MenuKit.toast(ctx, "已移除")
                            refresh()
                        }
                    },
                )
                nodes.add(
                    UiNode.Thumb(
                        title = e.name,
                        key = "beauty:splash_row:" + e.url.hashCode(),
                        summary = if (e.motion) {
                            if (e.source.isBlank()) "动图" else e.source + " · 动图"
                        } else {
                            e.source
                        },
                        url = e.url,
                        // ★ 2026-12-11：列表里的远程 `anim` 签名约 2 小时过期。
                        //   当前正在用的那条记录，本地 `splash/image.mp4` 就是它的动图，
                        //   预览优先用本地文件，避免签名过期后只剩静图。
                        preview = {
                            val curName = Prefs.string(K_SPLASH_CUR_NAME)
                            val curSource = Prefs.string(K_SPLASH_CUR_SOURCE)
                            val localMotion = if (e.motion && curName.isNotBlank() &&
                                e.name == curName && e.source == curSource
                            ) {
                                com.bilipnp.app.feature.roam.SplashFeature.splashVideo()
                                    ?.let { "file://" + it.absolutePath }
                            } else {
                                null
                            }
                            if (localMotion != null) {
                                previewMedia(ctx, e.name, e.url, localMotion)
                            } else if (e.anim.startsWith("http")) {
                                // 旧记录的远程签名过期后，按 source 回查收藏集拿一条**新签名**再播。
                                MenuKit.toast(ctx, "正在刷新动图签名…")
                                Bg.io {
                                    val fresh = refreshSplashAnim(ctx, e)
                                    previewMedia(ctx, e.name, e.url, fresh ?: e.anim)
                                }
                            } else {
                                previewMedia(ctx, e.name, e.url, e.anim)
                            }
                        },
                        items = applyItems,
                    ),
                )
            }
            // ⇒ 删除该按钮
        }
        return nodes
    }

    // ---- 导入主题 ---------------------------------------------------------


}
