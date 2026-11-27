package com.bilipnp.app.feature.sponsor

/**
 * **片段锁定分类**的纯逻辑（2026-11-01 第二批，对齐上游 `/api/lockCategories` + `/api/lockReason`）。
 *
 * ## 它是干什么的
 *
 * 服务端可以**锁定**某个视频的某些分类：被锁的分类**不接受标注**（也不返回片段），
 * 通常是因为「这条视频的这类内容有争议/vip 判定过」。
 *
 * 不知道这件事的后果：用户看到「明明有人标过广告，却不跳」，会以为模块坏了。
 * 所以拿到锁之后要**说出来**：「该视频的广告分类被服务端锁定，原因：…」。
 *
 * ## 本模块的处理口径
 *
 * **只展示，不改变行为**：
 * - 不去「绕过」锁定（那是对服务端治理的对抗，且技术上也不可能 —— 服务端根本不下发片段）；
 * - 只在菜单/提示里说明，让用户知道「不是模块的问题」。
 */
internal object LockCategoryPolicy {

    /** 一个分类的锁定状态。 */
    data class Lock(val category: String, val reason: String)

    /**
     * 解析 `GET /api/lockCategories` 的响应。
     *
     * 响应：`{ categories: string[], reason: string, actionTypes: string[] }`
     * 404 = 没有锁定（正常语义，不是失败）。
     *
     * @return 空列表 = 没有锁定
     */
    fun parse(body: String?): List<Lock> {
        val raw = body?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        return runCatching {
            val o = org.json.JSONObject(raw)
            val arr = o.optJSONArray("categories") ?: return emptyList()
            val reason = o.optString("reason", "").trim()
            val out = ArrayList<Lock>(arr.length())
            for (i in 0 until arr.length()) {
                val cat = arr.optString(i, "").trim()
                if (cat.isNotEmpty()) out.add(Lock(cat, reason))
            }
            out
        }.getOrDefault(emptyList())
    }

    /**
     * 人类可读的一句话（菜单摘要用）。
     *
     * @param known 分类 key 是否能映射到中文名（由调用方注入，避免本文件依赖 SponsorCategory）
     */
    fun describe(locks: List<Lock>, labelOf: (String) -> String): String {
        if (locks.isEmpty()) return ""
        val head = locks.joinToString("、") { labelOf(it.category) }
        val reason = locks.firstOrNull { it.reason.isNotEmpty() }?.reason.orEmpty()
        return if (reason.isEmpty()) "$head 已被服务端锁定" else "$head 已被服务端锁定：$reason"
    }
}
