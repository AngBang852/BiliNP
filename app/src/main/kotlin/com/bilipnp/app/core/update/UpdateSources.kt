package com.bilipnp.app.core.update

/**
 * 更新清单的**地址表**（唯一需要改的地方）。
 *
 * ## 1 主 2 备，三个仓库互不依赖
 *
 * | 顺序 | 仓库 | 地址 |
 * | --- | --- | --- |
 * | 主 | GitHub `AngBang852/BiliNP` | `raw.githubusercontent.com/…/main/update/update.json` |
 * | 备 1 | GitLab `1657914/BiliNP` | `gitlab.com/…/-/raw/main/update/update.json` |
 * | 备 2 | Codeberg `1657914/BiliNP` | `codeberg.org/…/raw/branch/main/update/update.json` |
 *
 * 三个仓库 2026-12-17 已从私有改为公开并实测匿名可读（三份清单内容一致，同一提交推送）。
 * 任何一条返回 200 JSON 即可；全挂只是「这次没查到」，不影响功能。
 *
 * `UpdateCenter` 的取法：按顺序问，**一旦发现比本机新且未被忽略的版本就停**（省流量）；
 * 一路都是旧版本时继续问其余源，取 versionCode 最大的那份 —— 防止某个仓库同步慢
 * 导致漏提示。三仓库同步靠发版时 `git push origin main gitlab main codeberg main`。
 *
 * ## 发布一侧要做的（一次配置，之后每次发版只改 JSON）
 *
 * 1. 仓库根 `update/update.json`（模板见项目同名文件）；
 * 2. 每次发版：改 `versionName` / `versionCode` / `publishedAt` / `changes` / `download.url`；
 * 3. 提交到 `main` 并推送到三个远端（三个仓库同一提交，主备内容一致）。
 */
internal object UpdateSources {

    /** 没有下载直链时的兜底入口（也是「前往下载」的最终落点）。 */
    const val HOME = "https://t.me/BiliNP_APP"

    /** 本机渠道：发测试版时改成 [UpdateFeed.CHANNEL_BETA]。 */
    const val CHANNEL = UpdateFeed.CHANNEL_STABLE

    private val FEEDS = listOf(
        // 主：GitHub raw（origin）
        "https://raw.githubusercontent.com/AngBang852/BiliNP/main/update/update.json",
        // 备 1：GitLab raw
        "https://gitlab.com/1657914/BiliNP/-/raw/main/update/update.json",
        // 备 2：Codeberg raw
        "https://codeberg.org/1657914/BiliNP/raw/branch/main/update/update.json",
    )

    private val ANNOUNCEMENT_FEEDS = listOf(
        // 与更新清单同一组三仓库（主 GitHub，备 GitLab / Codeberg），文件在 update/announcement.json。
        "https://raw.githubusercontent.com/AngBang852/BiliNP/main/update/announcement.json",
        "https://gitlab.com/1657914/BiliNP/-/raw/main/update/announcement.json",
        "https://codeberg.org/1657914/BiliNP/raw/branch/main/update/announcement.json",
    )

    /** 候选清单地址（副本，调用方不可改内部表）。 */
    fun feeds(): List<String> = FEEDS

    /** 公告清单地址（1 主 2 备，与 [FEEDS] 同仓库同分支）。 */
    fun announcementFeeds(): List<String> = ANNOUNCEMENT_FEEDS

    /** 下载页（清单里没给 `download.url` 时用它）。 */
    fun home(): String = HOME
}