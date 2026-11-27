package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs

/**
 * 批次29 · 外部视频下载器（`VideoMenu` 里「外部视频下载器」那一项）。
 *
 * ## 上游形态（`patches/CacheRedirectPatch.kt`，逐字要点）
 * patcher 给宿主的菜单点击回调注入 `@Keep onMenuClick(menuView, originListener)`：
 * ```
 * if (!ExternalDownloader() || pkg.isEmpty()) { originListener.onClick_Origin(menuView); return }
 * val itemId = menuView.tag?.callMethod("getItemId")
 * if (itemId == "VIDEO_DOWNLOAD" || itemId == "menu_download") {
 *     val url = VideoInfoHolder.currentVideoUrl() ?: return
 *     dismissDialog(); 用外部下载器包名拉起 Intent(ACTION_VIEW, url)
 * }
 * ```
 *
 * ## 7.4.0 锚点（实测，本文件不重复探测）
 * - `tv.danmaku.bili.ui.video.videodetail.function.MenuFuncSegment#r1(Ljava/lang/String;)V`
 *   与 `#r0()Ljava/util/ArrayList;` 都引用字符串 `VIDEO_DOWNLOAD`；
 *   `r1` 是「按菜单项 id 分发点击」的入口 ⇒ 钩它（`0x12` 非静态）。
 * - `com.bapis.bilibili.app.playurl.v1.PlayURLMoss#playView` 响应里的
 *   `VideoInfo.streamListList[].dashVideo.baseUrl` 就是当前播放地址。
 *
 * ## 与上游的差异（如实写明）
 * 1. 上游是注入宿主回调、能拿到 `menuView.tag`；本模块只能拿到 id 字符串，故判据从
 *    「`itemId == "VIDEO_DOWNLOAD"`」放宽为「id 里含 `VIDEO_DOWNLOAD` / `menu_download`」。
 * 2. 上游的 `VideoInfoHolder` 是它自己的播放地址仓库；本模块在 `playView` 上缓存一份
 *    （[URL_TTL_MS] 内有效），过期即退回宿主自己的下载。
 * 3. 未设置包名 / 拿不到地址 / 拉起失败时**一律退回宿主原行为**，绝不让用户点了没反应。
 */
internal object ExternalDownloaderPolicy {

    /** 菜单项点击分发（`MenuFuncSegment#r1(String)`）。 */
    const val SITE_MENU = 119

    /** 播放地址缓存（`PlayURLMoss#playView`）。 */
    const val SITE_URL = 120

    const val SIG_MENU = "roam.external_downloader(MenuFuncSegment.r1 item click)"
    const val SIG_URL = "roam.external_downloader(PlayURLMoss.playView dash cache)"

    const val KEY_ON = Prefs.K_ROAM_EXTERNAL_DOWNLOADER
    const val KEY_PKG = Prefs.K_ROAM_EXTERNAL_DOWNLOADER_PKG

    const val MENU_CLASS = "tv.danmaku.bili.ui.video.videodetail.function.MenuFuncSegment"
    const val MENU_METHOD = "r1"

    const val PLAYURL_MOSS = "com.bapis.bilibili.app.playurl.v1.PlayURLMoss"
    const val PLAY_VIEW_METHOD = "playView"

    /** 宿主菜单项 id（`MenuFuncSegment` 里的两个形态）。 */
    const val ITEM_DOWNLOAD = "VIDEO_DOWNLOAD"
    const val ITEM_DOWNLOAD_ALT = "menu_download"

    /** 缓存的播放地址有效期：超过就当作「拿不到」，退回宿主下载。 */
    const val URL_TTL_MS = 15 * 60 * 1000L

    const val ACTION_VIEW = "android.intent.action.VIEW"

    val KEYS: List<String> = listOf(KEY_ON, KEY_PKG)

    /** 是否点在「缓存 / 下载」这一项上（子串判定：上游是等值判定，本模块拿不到 tag）。 */
    fun isDownloadItem(itemId: String?): Boolean {
        if (itemId.isNullOrEmpty()) return false
        return itemId.contains(ITEM_DOWNLOAD) || itemId.contains(ITEM_DOWNLOAD_ALT)
    }

    /** 地址候选里取第一个非空（`baseUrl` 优先，`backupUrl` 兜底）。 */
    fun firstUrl(candidates: List<String?>): String? =
        candidates.firstOrNull { !it.isNullOrBlank() }?.trim()

    /** 包名规范化：去空白；空串表示未设置。 */
    fun normalizePackage(raw: String?): String = raw?.trim().orEmpty()

    /**
     * 拉起外部下载器所需的三个要素。任一为空都返回 null ⇒ 调用方退回宿主下载。
     */
    data class LaunchSpec(val action: String, val data: String, val pkg: String, val newTask: Boolean)

    fun launchSpec(pkg: String?, url: String?): LaunchSpec? {
        val p = normalizePackage(pkg)
        val u = url?.trim().orEmpty()
        if (p.isEmpty() || u.isEmpty()) return null
        if (!u.startsWith("http://") && !u.startsWith("https://")) return null
        return LaunchSpec(ACTION_VIEW, u, p, true)
    }

    fun isOn(): Boolean = Prefs.bool(KEY_ON, false)

    fun packageName(): String = normalizePackage(Prefs.string(KEY_PKG, ""))

    fun describe(on: Boolean, pkg: String): String = when {
        !on -> "off"
        pkg.isBlank() -> "on (no package)"
        else -> "on -> $pkg"
    }

    /** 单测守护：把「上游注入 / 本模块运行期」与「半装边界」钉在文案里。 */
    fun versionNote(): String =
        "上游 CacheRedirectPatch 是编译期注入 @Keep onMenuClick；" +
            "7.4.0 改钩 MenuFuncSegment.r1(String) + PlayURLMoss.playView 缓存 baseUrl；" +
            "半装：只拦菜单里的 $ITEM_DOWNLOAD/$ITEM_DOWNLOAD_ALT，离线缓存列表等入口不接管"
}
