package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.util.Logger
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Shared video-label blocks; downloads and disk work have bounded concurrency and queue size. */
internal object VideoLabelCache {
    private class Entry(val block: Map<String, String>, val at: Long)
    private class Pending {
        val listeners = ArrayList<() -> Unit>(2)
    }

    const val LABEL_PREFIX_LEN = 4
    private const val TTL_MS = 60L * 60L * 1000L
    private const val MAX_BLOCKS = 5000
    private const val MAX_PREFIX_MEMO = 4096
    private const val MAX_QUEUED = 48
    private const val MAX_LISTENERS = 16
    private const val MAX_DISK_BYTES = 512 * 1024L
    private const val DISK_FILE = "video-labels.json"

    private val lock = Any()
    private val blocks = object : LinkedHashMap<String, Entry>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?) = size > MAX_BLOCKS
    }
    private val prefixes = object : LinkedHashMap<String, String>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > MAX_PREFIX_MEMO
    }
    private val pending = HashMap<String, Pending>()
    private val diskStarted = AtomicBoolean()
    private val dirty = AtomicBoolean()
    private val flushScheduled = AtomicBoolean()
    @Volatile private var diskDir: File? = null
    @Volatile var onLabelsChanged: (() -> Unit)? = null

    private val pool by lazy {
        val workers = if (android.os.Process.is64Bit()) 6 else 3
        ThreadPoolExecutor(workers, workers, 15L, TimeUnit.SECONDS, ArrayBlockingQueue(MAX_QUEUED)) { task ->
            Thread(task, "bilipnp-video-labels").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
    }
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    private fun trySubmit(task: () -> Unit): Boolean = try {
        pool.execute { task() }
        true
    } catch (_: RejectedExecutionException) {
        false
    } catch (_: OutOfMemoryError) {
        false // The host must still dispatch its original callback if a worker stack cannot be mapped.
    }

    /** No hashing or network on scroll-only cache reads. */
    fun cachedOnly(bvid: String): String? = synchronized(lock) {
        val prefix = prefixes[bvid] ?: return null
        getLocked(prefix)?.get(bvid)
    }

    internal fun debugHasLabel(bvid: String): Boolean = synchronized(lock) {
        val prefix = prefixes[bvid] ?: return@synchronized false
        getLocked(prefix)?.containsKey(bvid) == true
    }

    fun labelOf(bvid: String, onReady: (() -> Unit)? = null): String? {
        if (bvid.isEmpty()) return null
        val prefix = synchronized(lock) { prefixes[bvid] } ?: runCatching {
            SponsorClient.hashPrefix(bvid, LABEL_PREFIX_LEN)
        }.getOrNull()?.also { synchronized(lock) { prefixes[bvid] = it } } ?: return null
        val request = synchronized(lock) {
            getLocked(prefix)?.let { return it[bvid] }
            pending[prefix]?.let {
                if (onReady != null && it.listeners.size < MAX_LISTENERS) it.listeners.add(onReady)
                return null
            }
            Pending().also {
                if (onReady != null) it.listeners.add(onReady)
                pending[prefix] = it
            }
        }
        if (!trySubmit { fetch(prefix, request) }) synchronized(lock) { pending.remove(prefix, request) }
        return null
    }

    private fun fetch(prefix: String, request: Pending) {
        val block = if (HomeFeedLabels.enabled()) runCatching { SponsorClient.fetchVideoLabels(prefix) }.getOrNull() else null
        // ★ 2026-12-13 诊断：
        //   这条日志回答三个问题 —— 请求成没成、拉回来几条、拿到的是什么分类。
        //   分类名是固定英文枚举，不含 bvid / 标题，可以走明文通道。
        if (block == null) {
            com.bilipnp.app.core.util.Logger.d("sponsor", "labels fetch FAILED prefix=$prefix")
        } else {
            com.bilipnp.app.core.util.Logger.d(
                "sponsor",
                "labels fetch ok prefix=$prefix n=${block.size} cats=" +
                    block.values.distinct().take(6).joinToString(","),
            )
        }
        synchronized(lock) {
            if (!pending.remove(prefix, request)) return
            if (block != null) blocks[prefix] = Entry(block, System.currentTimeMillis())
        }
        if (block != null) {
            dirty.set(true)
            scheduleFlush()
            if (block.isNotEmpty()) runCatching { onLabelsChanged?.invoke() }
        }
        for (listener in request.listeners) runCatching { listener() }
    }

    private fun getLocked(prefix: String): Map<String, String>? {
        val entry = blocks[prefix] ?: return null
        if (System.currentTimeMillis() - entry.at > TTL_MS) {
            blocks.remove(prefix)
            return null
        }
        return entry.block
    }

    fun get(prefix: String): Map<String, String>? = synchronized(lock) { getLocked(prefix) }

    fun put(prefix: String, block: Map<String, String>) {
        synchronized(lock) {
            blocks[prefix] = Entry(block, System.currentTimeMillis())
            for (bvid in block.keys) prefixes[bvid] = prefix
        }
        dirty.set(true)
        scheduleFlush()
    }

    fun contains(prefix: String): Boolean = get(prefix) != null

    fun clear() {
        synchronized(lock) {
            blocks.clear()
            prefixes.clear()
            pending.clear()
        }
        dirty.set(true)
        scheduleFlush()
    }

    fun snapshot(): Map<String, String> = synchronized(lock) {
        val now = System.currentTimeMillis()
        val result = HashMap<String, String>(128)
        for (e in blocks.values) if (now - e.at <= TTL_MS) result.putAll(e.block)
        result
    }

    fun loadFromDiskIfNeeded(dir: File) {
        if (!diskStarted.compareAndSet(false, true)) return
        if (!trySubmit { loadFromDisk(dir) }) diskStarted.set(false)
    }

    private fun loadFromDisk(dir: File) = runCatching {
        val file = File(dir, DISK_FILE)
        if (!file.isFile || file.length() !in 1L..MAX_DISK_BYTES) return@runCatching
        val root = JSONObject(file.readText(Charsets.UTF_8))
        val now = System.currentTimeMillis()
        var changed = false
        for (prefix in root.keys()) {
            if (prefix.length != LABEL_PREFIX_LEN) continue
            val item = root.optJSONObject(prefix) ?: continue
            val at = item.optLong("at", 0L)
            if (now - at !in 0L..TTL_MS) continue
            val stored = item.optJSONObject("block") ?: continue
            val block = HashMap<String, String>(stored.length())
            for (bvid in stored.keys()) {
                val cat = stored.optString(bvid, "")
                if (cat.isNotEmpty()) block[bvid] = cat
            }
            synchronized(lock) {
                if (blocks[prefix]?.at?.let { it > at } != true) {
                    blocks[prefix] = Entry(block, at)
                    for (bvid in block.keys) prefixes[bvid] = prefix
                    changed = changed || block.isNotEmpty()
                }
            }
        }
        if (changed) onLabelsChanged?.invoke()
    }.onFailure { Logger.d("sponsor", "label cache load: ${it.javaClass.simpleName}") }

    fun bindDiskDir(dir: File?) { diskDir = dir }

    fun install() { bindDiskDir(Logger.currentDir) }
    fun warmDisk() { diskDir?.let(::loadFromDiskIfNeeded) }

    private fun scheduleFlush() {
        if (diskDir == null || !flushScheduled.compareAndSet(false, true)) return
        main.postDelayed({
            if (!trySubmit {
                try {
                    flushNow()
                } finally {
                    flushScheduled.set(false)
                    if (dirty.get()) scheduleFlush()
                }
            }) flushScheduled.set(false)
        }, 3000L)
    }

    private fun flushNow() {
        val dir = diskDir ?: return
        if (!dirty.getAndSet(false)) return
        runCatching {
            val now = System.currentTimeMillis()
            val entries = synchronized(lock) { blocks.map { it.key to it.value } }
            val root = JSONObject()
            var estimatedBytes = 2L
            // Keep the most recently used blocks and stop well within the disk-read limit.
            for ((prefix, entry) in entries.asReversed()) {
                if (now - entry.at > TTL_MS) continue
                val block = JSONObject(entry.block)
                val serialized = block.toString()
                estimatedBytes += 64L + serialized.toByteArray(Charsets.UTF_8).size
                if (estimatedBytes > MAX_DISK_BYTES) break
                root.put(prefix, JSONObject().put("at", entry.at).put("block", block))
            }
            if (!dir.isDirectory) dir.mkdirs()
            val file = File(dir, DISK_FILE)
            val tmp = File(dir, "$DISK_FILE.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { Logger.d("sponsor", "label cache flush: ${it.javaClass.simpleName}") }
    }
}
