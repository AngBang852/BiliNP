package com.bilipnp.app.core.framework

import com.bilipnp.app.patcher.PatchTargets

/**
 * 「版本支持」页的数据源（2026-12-15）。
 *
 * 三种注入方式各自的适配目标：
 * - LSPosed / Zygisk：走 [HostVersion.V1_SUPPORTED]（业务 Hook 的版本闸门）；
 * - 免 root 打包：走 [PatchTargets.ALL]（打包器的目标清单，含 ABI / 签名）。
 *
 * 每个版本条目带一个下载链接（优先指向 APKMirror 的对应版本页，可再选 arm64-v8a 变体）；
 * 页面底部另列「全版本收录站点」：APKMirror / APKCombo / APKPure / 7723 历史版本 / 官方下载中心。
 * 以后新增适配版本时，只要在 HostVersion / PatchTargets 里加一行，这里自动跟上；
 * 如果该版本没有专门的 APKMirror 页面，链接回退到 APKMirror 的 releases 列表。
 */
object SupportedVersions {

    data class Entry(
        val versionName: String,
        val versionCode: Long,
        val abi: String,
        /** 行标题（如 `9.21.0（64位）`）。 */
        val label: String,
        /** 行副标题（如 `versionCode 9210300 · arm64-v8a`）。 */
        val detail: String,
        val downloadUrl: String,
    )

    data class Group(
        val key: String,
        val title: String,
        val summary: String,
        val entries: List<Entry>,
    )

    data class Site(val name: String, val url: String, val note: String)

    private const val APKMIRROR_RELEASES =
        "https://www.apkmirror.com/apk/bilibili-inc/bilibili-%E5%93%94%E5%93%A9%E5%93%94%E5%93%A9/"
    private const val APKMIRROR_9_21_0 =
        "https://www.apkmirror.com/apk/bilibili-inc/bilibili-%E5%93%94%E5%93%A9%E5%93%94%E5%93%A9/" +
            "bilibili-all-your-fav-videos-%E5%93%94%E5%93%A9%E5%93%94%E5%93%A9-" +
            "%E5%BC%B9%E5%B9%95%E5%8A%A8%E7%94%BB%E7%9B%B4%E6%92%AD%E9%AB%98%E6%B8%85%E8%A7%86%E9%A2%91-9-21-0-release/"

    private fun downloadUrl(versionName: String): String = when (versionName) {
        "9.21.0" -> APKMIRROR_9_21_0
        // 9.24.0 / 9.25.0 / 9.26.0 的 APKMirror 归档页未做逐页实测，回退到 releases 列表（可在页面内选 arm64-v8a 变体）。
        "9.26.0", "9.25.0", "9.24.0" -> APKMIRROR_RELEASES
        else -> APKMIRROR_RELEASES
    }

    fun groups(): List<Group> {
        val hostEntries = HostVersion.V1_SUPPORTED
            .filter { it.versionCode > 0 }
            .sortedByDescending { it.versionCode }
            .map { v ->
                Entry(
                    versionName = v.versionName,
                    versionCode = v.versionCode,
                    abi = "arm64-v8a",
                    label = "${v.versionName}（${v.versionCode}）",
                    detail = "官方原版 · arm64-v8a",
                    downloadUrl = downloadUrl(v.versionName),
                )
            }
        val patchEntries = PatchTargets.ALL
            .sortedByDescending { it.versionCode }
            .map { t ->
                Entry(
                    versionName = t.versionName,
                    versionCode = t.versionCode,
                    abi = t.abi,
                    label = t.label,
                    detail = "versionCode ${t.versionCode} · ${t.abi}",
                    downloadUrl = downloadUrl(t.versionName),
                )
            }
        return listOf(
            Group(
                key = "lsposed",
                title = "LSPosed 注入",
                summary = "模块 APK + LSPosed 框架：启用模块并勾选 B 站作用域。",
                entries = hostEntries,
            ),
            Group(
                key = "zygisk",
                title = "Zygisk 注入",
                summary = "刷入 Zygisk 模块 zip；与 LSPosed 二选一，不要同时启用。",
                entries = hostEntries,
            ),
            Group(
                key = "patch",
                title = "免 root 打包",
                summary = "在模块 App「功能」页选择官方 APK 打包并重签名，无需 root。",
                entries = patchEntries,
            ),
        )
    }

    /** 收录历史版本的下载站（2026-12-15 实测可访问；第三方站点，下载后请核对包名与官方签名）。 */
    val sites: List<Site> = listOf(
        Site(
            "APKMirror",
            APKMIRROR_RELEASES,
            "按版本归档、含 arm64-v8a 变体，可查看签名",
        ),
        Site(
            "APKCombo 旧版本",
            "https://apkcombo.com/zh/bilibili/tv.danmaku.bili/old-versions/",
            "旧版本列表，按版本号进入下载页",
        ),
        Site(
            "APKPure 版本历史",
            "https://apkpure.com/zh/bilibili/tv.danmaku.bili/versions",
            "版本历史列表",
        ),
        Site(
            "7723 历史版本",
            "https://www.7723.cn/en/apps/52863/history-2367512",
            "哔哩哔哩 9.21.0 历史版本页",
        ),
        Site(
            "哔哩哔哩下载中心",
            "https://app.bilibili.com/",
            "官方下载中心（只提供当前最新版）",
        ),
    )
}
