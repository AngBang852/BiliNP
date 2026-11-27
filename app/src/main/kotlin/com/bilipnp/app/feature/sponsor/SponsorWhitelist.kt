package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.config.Prefs

/**
 * **UP 主白名单**（2026-11-01 第二批，对齐上游 `whitelistedChannels`）。
 *
 * 上游语义：名单里的 UP 主，其视频**完全不做空降**（连片段都不画标记）。
 * 为什么需要：有些 UP 主的「广告段」本身就是内容（带货/VLOG 试吃），跳掉反而看不懂。
 *
 * ## 存储口径
 *
 * 单键 `sponsor.whitelist`，换行分隔的 `mid`（纯数字）。
 * 用 mid 而不是名字：UP 主可以改名，mid 不会变。
 *
 * ## 与上游的差异（如实记录）
 *
 * 上游的名单里带 `name`（`WhitelistedChannel(id, name)`），是为了在设置页显示可读名字。
 * 本模块**当前只存 mid** —— 名字要额外一次网络请求（`/x/space/acc/info`）才能拿到，
 * 而那个接口不在本模块的白名单主机内（设计红线：只访问 bsbsb.top）。
 * ⇒ 设置页里显示的就是 mid 本身。这是刻意的，不是漏做。
 */
internal object SponsorWhitelist {

    const val KEY = Prefs.K_SPONSOR_WHITELIST

    /** 单个 mid 的解析：只收纯数字、长度合理。 */
    fun parseMid(raw: String?): Long? {
        val v = raw?.trim().orEmpty()
        if (v.isEmpty() || v.length > 12) return null
        if (!v.all { it.isDigit() }) return null
        return v.toLongOrNull()?.takeIf { it > 0L }
    }

    /** 当前名单（去重、保序、过滤非法项）。 */
    fun current(): List<Long> =
        Prefs.string(KEY)
            .split('\n', ',', '，', ' ')
            .mapNotNull { parseMid(it) }
            .distinct()

    /** 是否命中白名单（`mid <= 0` 一律 false —— 拿不到 mid 时不能误判成「已拉黑」）。 */
    fun contains(mid: Long): Boolean {
        if (mid <= 0L) return false
        return mid in current()
    }

    /** 整体覆盖写回（设置页的文本行用）。 */
    fun replace(raw: String): Boolean {
        val normalized = raw.split('\n', ',', '，', ' ')
            .mapNotNull { parseMid(it) }
            .distinct()
            .joinToString("\n")
        return Prefs.putLocal(KEY, normalized)
    }

    fun summary(): String {
        val list = current()
        return if (list.isEmpty()) "未设置" else "${list.size} 个 UP 主"
    }
}
