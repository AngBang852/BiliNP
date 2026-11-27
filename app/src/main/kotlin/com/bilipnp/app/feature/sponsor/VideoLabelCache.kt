package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.util.Logger

/**
 * **首页缩略图标签**的本地缓存（2026-11-01，对齐上游 `videoLabelCache`）。
 *
 * ## 为什么必须有这层缓存
 *
 * 上游把这件事做成的关键不是「查询便宜」，而是**按哈希前缀成块缓存**：
 * 查询键是 `sha256(bvid)` 的前 4 位（16 bit = 65536 个桶），
 * 一个前缀块里装着**所有共享该前缀的视频**，一次请求就能覆盖一屏里好几个卡。
 *
 * 上游配置（`backgroundCache.ts`）：`PersistentTTLCache("video_labels", 1 小时, 5000 块, 500KB)`。
 * 本实现等价：LRU 5000 块 + 1 小时 TTL。
 *
 * ## 持久化到磁盘（2026-11-04 加）
 *
 * 上游存 `chrome.storage.local`（1 小时 TTL）。本模块原来只在内存，
 * 代价是**每次进 App 都要重新查一遍**，而单次 `/videoLabels/` 往返约 1 秒
 * —— 用户滚动比网络快，标签回来时卡片已经滚出屏幕
 * ⇒ 体感「后面的视频永远没标记」。
 *
 * 现在按上游做法落盘到 `bilipnp/video-labels.json`（**不走 `Prefs`**，
 * 避免污染配置库）：
 * - 启动时读入内存（O(1)，不阻塞主线程）；
 * - 每写入一个新块，**异步**刷盘（合并 3 秒内的多次写入）；
 * - TTL 仍然是 1 小时，过期的块读入时直接丢弃。
 */
internal object VideoLabelCache {

    /** 一个前缀块：`bvid → category`。 */
    private class Entry(val block: Map<String, String>, val at: Long)

    /** 1 小时，与上游一致。 */
    private const val TTL_MS = 60L * 60L * 1000L

    /** 最多 5000 块，与上游一致。 */
    private const val MAX_BLOCKS = 5000

    /** 落盘文件（在模块自己的目录里，与日志同处）。 */
    private const val DISK_FILE = "video-labels.json"

    /** 是否已经从磁盘读过（只读一次）。 */
    @Volatile
    private var diskLoaded = false

    /** 是否有待刷盘的新写入。 */
    @Volatile
    private var dirty = false

    /** 刷盘任务是否已排队。 */
    @Volatile
    private var flushScheduled = false

    /** 访问序 LRU（`LinkedHashMap` + accessOrder=true，超限删最老的）。 */
    private val blocks = object : LinkedHashMap<String, Entry>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > MAX_BLOCKS
    }

    /** 正在请求的前缀（同一前缀并发只发一次）。 */
    private val inFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * bvid → prefix 的**记忆**（避免每张卡每次都做 SHA-256）。
     *
     * ★ 2026-11-03 性能（用户：「滑动掉帧」）：`hashPrefix` 是 SHA-256，
     * 滚动时一屏 6 张卡 × 每帧都算 ⇒ 明显掉帧。这里缓存住。
     */
    private val prefixMemo = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * 拉取线程池：**6 个线程**。
     *
     * ★ 2026-11-03 性能（用户：「显示标签还是慢」）。
     *
     * 真机实测：单次 `/videoLabels/` 往返约 1s。原来 2 线程处理 20 张卡的前缀，
     * 屏幕可见的第 5 张卡要等 5 轮才轮上 ⇒ 首批标签要 6 秒。
     * 提到 6 线程后首批基本 1 秒内出。
     */
    private val pool = java.util.concurrent.Executors.newFixedThreadPool(6) { r ->
        Thread(r, "bilipnp-video-labels").apply { isDaemon = true }
    }

    /** 取该 bvid 的 prefix（带记忆）。 */
    private fun prefixOf(bvid: String): String? =
        prefixMemo.getOrPut(bvid) {
            runCatching { SponsorClient.hashPrefix(bvid, LABEL_PREFIX_LEN) }.getOrNull() ?: ""
        }.takeIf { it.isNotEmpty() }

    /**
     * **只读缓存**，绝不发起请求。
     *
     * 给「滚动重扫」这种热路径用 —— 滚动时只做 O(1) 的 Map 查，
     * 不发网络、不算哈希。真正的拉取只在**绑定那一刻**（[labelOf]）发生。
     */
    fun cachedOnly(bvid: String): String? {
        if (bvid.isEmpty()) return null
        val prefix = prefixOf(bvid) ?: return null
        return get(prefix)?.get(bvid)
    }

    /**
     * 取某 BVID 的分类标签；命中缓存直接返回，否则返回 null 并**异步**补齐。
     *
     * 这是给 UI 层用的「不阻塞」入口：第一次滚到某个前缀时先不显示标签，
     * 请求回来后在下次绑定时出现（用户滚动时自然就看到了）。
     */
    fun labelOf(bvid: String, onReady: () -> Unit): String? {
        if (bvid.isEmpty()) return null
        val prefix = prefixOf(bvid) ?: return null
        get(prefix)?.let { return it[bvid] }
        if (!inFlight.add(prefix)) return null
        pool.execute {
            try {
                val block = SponsorClient.fetchVideoLabels(prefix)
                // 空块也写：不然「这个前缀下确实没有标注」会每次都重查
                put(prefix, block)
                Logger.d("sponsor", "videoLabels $prefix -> ${block.size}")
                onReady()
            } catch (t: Throwable) {
                Logger.d("sponsor", "videoLabels $prefix failed: ${t.javaClass.simpleName}")
            } finally {
                inFlight.remove(prefix)
            }
        }
        return null
    }

    fun get(prefix: String): Map<String, String>? {
        val e = synchronized(blocks) { blocks[prefix] } ?: return null
        if (System.currentTimeMillis() - e.at > TTL_MS) {
            synchronized(blocks) { blocks.remove(prefix) }
            return null
        }
        return e.block
    }

    fun put(prefix: String, block: Map<String, String>) {
        synchronized(blocks) { blocks[prefix] = Entry(block, System.currentTimeMillis()) }
        dirty = true
        scheduleFlush()
    }

    /** 该前缀是否已经查过（含「查过但没有数据」——空块也要缓存，否则会反复重查）。 */
    fun contains(prefix: String): Boolean = get(prefix) != null

    fun clear() {
        synchronized(blocks) { blocks.clear() }
        inFlight.clear()
        dirty = true
        scheduleFlush()
    }

    /**
     * **首次使用时从磁盘读回缓存**（对齐上游 `chrome.storage.local`）。
     *
     * 只读一次；过期的块（`at` 超过 TTL）直接丢弃。
     * 调用方在 App 启动时调一次即可，读盘在**后台线程**，不阻塞 UI。
     */
    fun loadFromDiskIfNeeded(dir: java.io.File) {
        if (diskLoaded) return
        diskLoaded = true
        Thread({
            runCatching {
                val f = java.io.File(dir, DISK_FILE)
                if (!f.isFile || f.length() <= 0) return@runCatching
                val text = f.readText(Charsets.UTF_8)
                if (text.isBlank()) return@runCatching
                val root = org.json.JSONObject(text)
                val now = System.currentTimeMillis()
                var n = 0
                for (key in root.keys()) {
                    val o = root.optJSONObject(key) ?: continue
                    val at = o.optLong("at", 0L)
                    if (now - at > TTL_MS) continue      // 过期
                    val blk = o.optJSONObject("block") ?: continue
                    val map = HashMap<String, String>(blk.length())
                    for (k in blk.keys()) {
                        val v = blk.optString(k, "")
                        if (v.isNotEmpty()) map[k] = v
                    }
                    if (map.isEmpty()) continue
                    synchronized(blocks) { blocks[key] = Entry(map, at) }
                    n++
                }
                Logger.i("sponsor", "label cache loaded from disk: $n blocks")
            }.onFailure { Logger.d("sponsor", "label cache load: ${it.javaClass.simpleName}") }
        }, "bilipnp-label-cache-load").apply { isDaemon = true }.start()
    }

    /** 落盘目录（由启动方注入；为空则不落盘）。 */
    @Volatile
    private var diskDir: java.io.File? = null

    /** 绑定落盘目录（App 启动时调一次）。 */
    fun bindDiskDir(dir: java.io.File?) {
        diskDir = dir
    }

    /**
     * 启动时调用：绑定目录 + 从磁盘读回缓存。
     *
     * 目录直接复用 `Logger.currentDir`（`<externalFilesDir>/bilipnp/`），
     * 与日志、崩溃日志同处，用户能自己翻到，也便于排查。
     */
    fun install() {
        bindDiskDir(Logger.currentDir)
        Logger.currentDir?.let { loadFromDiskIfNeeded(it) }
    }

    /** 合并 3 秒内的多次写入，只刷一次盘。 */
    private fun scheduleFlush() {
        if (flushScheduled || diskDir == null) return
        flushScheduled = true
        Thread({
            try {
                Thread.sleep(3000L)
                flushNow()
            } catch (t: Throwable) {
                // 忽略
            } finally {
                flushScheduled = false
            }
        }, "bilipnp-label-cache-flush").apply { isDaemon = true }.start()
    }

    /** 真正写盘（只在后台线程调用）。 */
    private fun flushNow() {
        val dir = diskDir ?: return
        if (!dirty) return
        dirty = false
        runCatching {
            val root = org.json.JSONObject()
            val now = System.currentTimeMillis()
            synchronized(blocks) {
                for ((k, e) in blocks) {
                    if (now - e.at > TTL_MS) continue
                    val blk = org.json.JSONObject()
                    for ((bvid, cat) in e.block) blk.put(bvid, cat)
                    root.put(k, org.json.JSONObject().put("at", e.at).put("block", blk))
                }
            }
            if (!dir.isDirectory) dir.mkdirs()
            val f = java.io.File(dir, DISK_FILE)
            // 先写临时文件再改名，避免半截文件
            val tmp = java.io.File(dir, "$DISK_FILE.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (f.exists()) f.delete()
            tmp.renameTo(f)
            Logger.d("sponsor", "label cache flushed: ${root.length()} blocks")
        }.onFailure { Logger.d("sponsor", "label cache flush: ${it.javaClass.simpleName}") }
    }

    /** 上游用 4 位（`slice(0, 4)`）。改大只会让命中率骤降，没有好处。 */
    const val LABEL_PREFIX_LEN = 4
}
