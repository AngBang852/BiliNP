package com.bilipnp.app.core.resolve

import android.content.Context
import com.bilipnp.app.core.util.Logger
import java.util.concurrent.ConcurrentHashMap

/**
 * 锚点解析器：按 [AnchorSpec] 的候选链找到宿主落点，并缓存结论。
 *
 * ## 与 [HookRegistry] 的分工
 *
 * - [HookRegistry] 回答「这条 hook 装上了没有」（ARMED / MISSED，逐站点）。
 * - 本对象回答「这个落点是怎么找到的」（exact / cand1 / cache / miss）。
 *
 * 两者都进日志：装钩失败时先看 registry 的 reason，再看 anchor 的 `via`，
 * 就能区分「锚点没找到」和「锚点找到了但 hook 抛异常」。
 *
 * ## 调用时机
 *
 * `bind()` 必须在 `onHostReady` 的三道门之后、`registerFeatures` 之前调用
 * （需要 Context 读签名、需要 versionCode 做缓存键）。早装路径（onPackageLoaded）
 * 不经过 bind，此时 `resolve` 只走内存候选、不读写磁盘缓存 —— 这是有意的：
 * 早装阶段 Prefs 还没 init，也不该在主线程上碰磁盘。
 */
object AnchorResolver {

    /** 单次解析结论。 */
    data class Result(
        val id: String,
        val clazz: Class<*>?,
        /** 命中的方法；CLASS 型锚点或未命中时为 null。 */
        val method: java.lang.reflect.Method?,
        /** 命中的候选序号；-1 = 未命中。 */
        val candidateIndex: Int,
        /** `cand0` / `cand1` / `cache` / `miss`。 */
        val via: String,
        val reason: String,
        val costMs: Long,
    ) {
        val resolved: Boolean get() = clazz != null
    }

    private val results = ConcurrentHashMap<String, Result>()

    @Volatile private var cache: AnchorCache.Snapshot? = null

    @Volatile private var boundCtx: Context? = null

    @Volatile private var hostCode: Long = -1L

    @Volatile private var hostSig: String = ""

    @Volatile private var moduleCode: Int = -1

    /** bind 时的 specVersion：写缓存必须与读缓存同一口径。 */
    @Volatile private var specVersion: Int = GeneratedAnchors.SPEC_VERSION

    /**
     * 绑定宿主元信息并加载缓存。幂等：重复调用只在元信息变化时重新加载。
     *
     * @param hostSig 宿主签名摘要前缀（[com.bilipnp.app.core.framework.HostSignature.digest] 取前 16 位）。
     *   读不到签名时传 `"nosig"` —— 此时缓存仍可用，只是换签名后不会自动失效。
     */
    fun bind(ctx: Context, hostCode: Long, hostSig: String, moduleCode: Int, specVersion: Int) {
        if (boundCtx === ctx && this.hostCode == hostCode &&
            this.hostSig == hostSig && this.moduleCode == moduleCode
        ) {
            return
        }
        synchronized(this) {
            boundCtx = ctx
            this.hostCode = hostCode
            this.hostSig = hostSig
            this.moduleCode = moduleCode
            this.specVersion = specVersion
            cache = AnchorCache.load(ctx, hostCode, hostSig, specVersion, moduleCode)
            val n = cache?.entries?.size ?: 0

            // ★ 2026-12-13 真机实测修正：早装（onPackageLoaded）阶段解析的锚点结论
            //   只进内存；如果宿主是 entryOnly（9.21）或该 feature 被 allowed 过滤，
            //   registerFeatures 不会再调一次 resolve，于是缓存**永远不落盘**。
            //   这里在 bind 拿到 Context 后补写一次 —— 缓存服务的是「下次冷启动」，
            //   早装那一次仍会走候选链（没有 Context 读不到文件）。
            val pending = results.values.filter { it.resolved && it.clazz != null }
            if (pending.isNotEmpty()) {
                val entries = LinkedHashMap<String, AnchorCache.Entry>()
                cache?.entries?.let { entries.putAll(it) }
                var changed = false
                for (r in pending) {
                    val c = r.clazz ?: continue
                    val e = AnchorCache.Entry(c.name, r.candidateIndex, r.via)
                    if (entries[r.id] != e) {
                        entries[r.id] = e
                        changed = true
                    }
                }
                if (changed) {
                    val snap = AnchorCache.Snapshot(hostCode, hostSig, specVersion, moduleCode, entries)
                    cache = snap
                    AnchorCache.save(ctx, snap)
                }
            }
            Logger.i(
                "anchor",
                "bind host=$hostCode sig=$hostSig spec=$specVersion cached=$n " +
                    "pending=${pending.size}",
            )
        }
    }

    /**
     * 解析一个锚点。
     *
     * 顺序：内存结论 → 磁盘缓存（仍校验形状）→ 候选链。
     * 任一环节命中即返回；全 miss 返回 `resolved=false`，**不抛异常**。
     */
    fun resolve(spec: AnchorSpec, cl: ClassLoader): Result {
        results[spec.id]?.let { r ->
            // 早装（onPackageLoaded）时 bind 还没执行，结论只进内存；等 onHostReady
            // 之后的再次解析把这份结论补写进磁盘缓存（remember 内部去重，不会反复写）。
            if (r.resolved) remember(spec, r)
            return r
        }
        val t0 = android.os.SystemClock.elapsedRealtime()

        // 1) 磁盘缓存：只省「找哪个类」，形状仍要校验（宿主可能同名改方法）
        val cached = cache?.entries?.get(spec.id)
        if (cached != null) {
            val cand = spec.candidates.getOrNull(cached.candidateIndex.coerceIn(0, spec.candidates.lastIndex))
            val c = forName(cached.className, cl)
            val m = if (c != null && cand != null) AnchorMatch.methodFor(c, cand) else null
            if (c != null && cand != null && (cand.method == null || m != null)) {
                val r = Result(
                    spec.id, c, m, cached.candidateIndex, "cache",
                    "cached from ${cached.className}", elapsed(t0),
                )
                results[spec.id] = r
                Logger.d("anchor", "id=${spec.id} via=cache cls=${c.name} cost=${r.costMs}ms")
                return r
            }
            Logger.w("anchor", "id=${spec.id} cache stale (cls=${cached.className}), re-resolving")
        }

        // 2) 候选链
        spec.candidates.forEachIndexed { i, cand ->
            val c = forName(cand.className, cl)
            val m = if (c != null) AnchorMatch.methodFor(c, cand) else null
            if (c != null && (cand.method == null || m != null)) {
                val via = "cand$i"
                val r = Result(
                    spec.id, c, m, i, via,
                    "matched ${cand.className}${cand.note.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: ""}",
                    elapsed(t0),
                )
                results[spec.id] = r
                remember(spec, r)
                Logger.i("anchor", "id=${spec.id} via=$via cls=${c.name} cost=${r.costMs}ms")
                return r
            }
        }

        // 3) 全 miss
        val tried = spec.candidates.joinToString { it.className }
        val r = Result(spec.id, null, null, -1, "miss", "no candidate matched: $tried", elapsed(t0))
        results[spec.id] = r
        Logger.w("anchor", "id=${spec.id} via=miss tried=${spec.candidates.size} cost=${r.costMs}ms")
        return r
    }

    /**
     * 便捷入口：按 id 从 [GeneratedAnchors] 取 spec 再解析。
     *
     * id 不存在时返回 null 并 warn —— 生成代码与调用点不一致是编程错误，
     * 但不该把整条 feature 拖垮。
     */
    fun resolveResult(id: String, cl: ClassLoader): Result? {
        val spec = GeneratedAnchors.get(id)
        if (spec == null) {
            Logger.e("anchor", "unknown anchor id=$id (generated table has ${GeneratedAnchors.ALL.size})")
            return null
        }
        return resolve(spec, cl)
    }

    /** 只要类（CLASS 型锚点，或 METHOD 型只要宿主类）。 */
    fun resolveClass(id: String, cl: ClassLoader): Class<*>? = resolveResult(id, cl)?.clazz

    /** 只要方法（METHOD 型锚点；CLASS 型返回 null）。 */
    fun resolveMethod(id: String, cl: ClassLoader): java.lang.reflect.Method? =
        resolveResult(id, cl)?.method

    /** 已解析结论（只读）。 */
    fun resultOf(id: String): Result? = results[id]

    /** 解析摘要：一行一个锚点，供「适配体检」页/日志导出使用。 */
    fun report(): String = buildString {
        append("anchor report: resolved=")
        append(results.values.count { it.resolved })
        append('/').append(results.size)
        for (r in results.values.sortedBy { it.id }) {
            append("\n  ").append(if (r.resolved) "OK   " else "MISS ")
            append(r.id).append(" via=").append(r.via)
            if (r.resolved) {
                append(" cls=").append(r.clazz?.name)
                r.method?.let { append("#").append(it.name) }
            }
            append(" (").append(r.costMs).append("ms)")
        }
    }

    /** 进程级复位（维护动作「清除 hook 缓存」调用）。 */
    fun clearMemory() {
        results.clear()
        cache = null
        boundCtx = null
    }

    // ---- 内部 ----------------------------------------------------------------

    /**
     * 写缓存：只在有新命中时落盘。
     *
     * 不缓存 MISSED —— 见 [AnchorCache] 类注释：MISS 可能是装钩时机问题，
     * 缓存下来会让下一次冷启动直接跳过重试。
     */
    private fun remember(spec: AnchorSpec, r: Result) {
        val ctx = boundCtx ?: return
        val c = r.clazz ?: return
        synchronized(this) {
            val cur = cache
            val entry = AnchorCache.Entry(c.name, r.candidateIndex, r.via)
            if (cur?.entries?.get(spec.id) == entry) return
            val entries = LinkedHashMap<String, AnchorCache.Entry>()
            cur?.entries?.let { entries.putAll(it) }
            entries[spec.id] = entry
            val snap = AnchorCache.Snapshot(hostCode, hostSig, specVersion, moduleCode, entries)
            cache = snap
            AnchorCache.save(ctx, snap)
        }
    }

    private fun forName(name: String, cl: ClassLoader): Class<*>? = runCatching {
        Class.forName(name, false, cl)
    }.getOrNull()

    private fun elapsed(t0: Long): Long =
        (android.os.SystemClock.elapsedRealtime() - t0).coerceAtLeast(0L)
}
