package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect

/**
 * 空间页「适配器 → fragment → 累积列表」同步簇（2026-12-31 审核修复 P2-2：从 SponsorFeature.kt
 * 原 410-571 / 579-581 行整体搬出，7 个成员 / 约 150 行）。
 *
 * 内容：`syncSpaceListFromAdapter`、`findSpaceFragment`（两个重载）、`isAdapterLike`、`spaceListOf`、
 * `lastSpaceListSize`、`fragProbe`。只引用 `SponsorFeature.dumpObjFields`（诊断转储薄委托）与同包工具。
 * SponsorFeature 保留 `syncSpaceListFromAdapter` 薄委托，调用方不变。
 */
internal object SponsorSpaceList {

    /**
     * 从空间页**适配器 → fragment → 字段 `s`（ArrayList）** 同步完整视频列表。
     *
     * ★★★ 2026-11-04 决定性修复。
     *
     * 真机 + dexsql 实证：
     * ```
     * tv.danmaku.bili.widget.section.adapter.b      (RecyclerView 用的)
     *   └─ a : AuthorVideosFragmentV2$j             (数据适配器)
     *        ├─ a : AuthorVideosFragmentV2          ← fragment 实例
     *        └─ b : AuthorVideosFragmentV2
     * AuthorVideosFragmentV2
     *   └─ s : Ljava/util/ArrayList;                ← **累积的视频列表（跨页）**
     * ```
     * 之前只靠 `Ps`/`Cs` 钩子拿第一页（20 条），第二页起 `Ps` 不再触发
     * ⇒ 后面滚进来的卡片查不到 bvid ⇒ 永远没标签。
     *
     * ⇒ 这里直接读 fragment 的 `s` 列表：**它随翻页持续增长**，一次读全。
     * 只在长度变化时才重建索引（其余时刻 O(1) 返回）。
     */
    internal fun syncSpaceListFromAdapter(adapter: Any?) {
        adapter ?: return
        if (fragProbe < 4) {
            fragProbe++
            // dump adapter 的 List 字段 → 元素 → 元素自己的字段（找 190 条数据在哪）
            for (name in listOf("b", "c")) {
                val list = runCatching { CompatReflect.getField(adapter, name) as? List<*> }
                    .getOrNull() ?: continue
                Logger.i("sponsor", "adapter.$name: List(${list.size})")
                list.firstOrNull()?.let { e0 ->
                    runCatching { SponsorFeature.dumpObjFields("adapter.$name[0]", e0, 2) }
                    // 再往下一层：元素里的 List 字段
                    var c: Class<*>? = e0.javaClass
                    var g = 0
                    while (c != null && g < 4) {
                        for (f in c.declaredFields) {
                            val v = runCatching {
                                f.isAccessible = true
                                f.get(e0)
                            }.getOrNull()
                            if (v is List<*> && v.isNotEmpty()) {
                                Logger.i(
                                    "sponsor",
                                    "  ${c.simpleName}.${f.name}: List(${v.size}) " +
                                        "first=${v.firstOrNull()?.javaClass?.simpleName} " +
                                        "bvid=${SponsorUtil.digBvid(v.firstOrNull(), 0)}",
                                )
                            }
                        }
                        c = c.superclass
                        g++
                    }
                }
            }
        }
        val frag = findSpaceFragment(adapter) ?: return
        val list = spaceListOf(frag) ?: return
        if (list.isEmpty()) return
        // 长度没变就跳过（避免每次 bind 都重建）
        if (list.size == lastSpaceListSize) return
        lastSpaceListSize = list.size
        val cards = ArrayList<HomeFeedLabels.FeedCard>(list.size)
        for (e in list) {
            cards.add(
                HomeFeedLabels.FeedCard(
                    SponsorUtil.digBvid(e, 0).orEmpty(),
                    SponsorUtil.digTitle(e).orEmpty(),
                ),
            )
        }
        val hit = cards.count { it.bvid.isNotEmpty() }
        Logger.i("sponsor", "space fragment.list n=${list.size} bvidHit=$hit")
        if (hit > 0) {
            HomeFeedLabels.updateSpace(cards)
            SponsorFeedIngest.prefetchLabels(cards)
        }
    }

    /**
     * 从适配器找到 fragment 实例。
     *
     * dexsql 实证的继承链：
     * ```
     * AuthorVideosFragmentV2$j  extends  BaseAuthorVideosFragmentV2$a
     *                                    └─ a : BaseAuthorVideosFragmentV2   ← fragment
     * ```
     * ⇒ 字段名是 `a`，但**类型是基类**，所以判据用 `contains("AuthorVideosFragmentV2")`。
     */
    private fun findSpaceFragment(adapter: Any): Any? {
        return findSpaceFragment(adapter, 0)
    }

    private fun findSpaceFragment(o: Any?, depth: Int): Any? {
        o ?: return null
        if (depth > 3) return null
        var c: Class<*>? = o.javaClass
        var guard = 0
        while (c != null && guard < 6) {
            for (f in c.declaredFields) {
                val v = runCatching { f.isAccessible = true; f.get(o) }.getOrNull() ?: continue
                if (v.javaClass.name.contains("AuthorVideosFragmentV2")) return v
            }
            c = c.superclass
            guard++
        }
        // 递归一层：外层 section adapter 的字段 `a` 是**内层数据 adapter**
        for (f in o.javaClass.declaredFields) {
            val v = runCatching { f.isAccessible = true; f.get(o) }.getOrNull() ?: continue
            if (isAdapterLike(v)) {
                findSpaceFragment(v, depth + 1)?.let { return it }
            }
        }
        return null
    }

    /** 宽松判据：类名含 Adapter 或父类是 `RecyclerView$Adapter`。 */
    private fun isAdapterLike(o: Any): Boolean {
        if (o.javaClass.name.contains("Adapter")) return true
        var c: Class<*>? = o.javaClass
        var guard = 0
        while (c != null && guard < 8) {
            if (c.name == "androidx.recyclerview.widget.RecyclerView\$Adapter") return true
            c = c.superclass
            guard++
        }
        return false
    }

    /**
     * 取 fragment 里**累积的视频列表**。
     *
     * dexsql 实证：基类 `BaseAuthorVideosFragmentV2` 有 `i : ArrayList`，
     * 子类 `AuthorVideosFragmentV2` 有 `s : ArrayList`。
     * ⇒ 两个名字都试，再兜底扫所有 `ArrayList` 字段（挑元素能挖出 bvid 的）。
     */
    private fun spaceListOf(frag: Any): List<*>? {
        for (name in listOf("s", "i")) {
            val v = runCatching { CompatReflect.getField(frag, name) as? List<*> }.getOrNull()
            if (v != null && v.isNotEmpty()) return v
        }
        // 兜底：扫所有 ArrayList 字段
        var c: Class<*>? = frag.javaClass
        var guard = 0
        while (c != null && guard < 6) {
            for (f in c.declaredFields) {
                if (f.type != java.util.ArrayList::class.java) continue
                val v = runCatching {
                    f.isAccessible = true
                    f.get(frag) as? List<*>
                }.getOrNull() ?: continue
                if (v.isNotEmpty() && SponsorUtil.digBvid(v.firstOrNull(), 0) != null) return v
            }
            c = c.superclass
            guard++
        }
        return null
    }

    /** 上次读到的 fragment 列表长度。 */
    @Volatile
    private var lastSpaceListSize = -1


    /** fragment 探测计数。 */
    @Volatile
    private var fragProbe = 0

}
