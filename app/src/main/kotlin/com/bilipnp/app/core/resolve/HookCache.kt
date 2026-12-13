package com.bilipnp.app.core.resolve

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import org.luckypray.dexkit.DexKitCacheBridge
import java.io.File

/**
 * 「清除 hook 缓存」（批次6 · E 区）。
 *
 * ★ 先说实话：本模块**没有**持久化的锚点解析缓存。
 * 上游哔哩漫游的 `clear_hook_cache` 清的是它自己那套 hook 信息缓存；本模块每次冷启动
 * 都是重新解析（[DexWarmUp] 起一个常驻 bridge，站点解析每进程一次性），
 * 所以"缓存"在这里只对应三样**真实存在**的东西：
 *
 * 1. **解出来的 native 库** `codeCacheDir/libdexkit-<abi>.so` —— 宿主是 32 位进程，
 *    [DexWarmUp.loadNative] 从模块 APK 里解出对应 ABI 的 `.so` 再 `System.load`。
 *    删掉它 = 下次冷启动重新解包（这是真会发生的磁盘动作，可被 `ls` 验证）。
 * 2. **进程内的装钩登记表** [HookRegistry] —— `armed/missed` 的观测来源。
 * 3. DexKit 自身的 cache bridge（当前**未接入**，见下）。
 *
 * ★ 为什么重扫要靠"下次冷启动"：站点判定是每进程一次性且**不重试**的
 * （技术方案 §7.2；真机日志里 sponsor 的 seek/state 被永久记成 MISSED 就是
 * 因为这个一次性）。同进程内清登记表只能让观测归零，**不能**让钩子重装。
 * 所以本动作的正确语义是：
 *   清缓存 + 置一次性标志 [Prefs.K_MAINT_FORCE_RESCAN] → 用户重启宿主 → 重新扫描。
 * 菜单里的提示文案必须照这个说，不能写成"已重新加载"。
 */
object HookCache {

    /** [DexWarmUp.loadNative] 的产物前缀（`libdexkit-<abi>.so`）。 */
    const val NATIVE_PREFIX = "libdexkit-"

    const val NATIVE_SUFFIX = ".so"

    /** 从目录清单里挑出本模块解出的 native 缓存（纯函数，可单测）。 */
    fun nativeCacheNames(existing: List<String>): List<String> =
        existing.filter { it.startsWith(NATIVE_PREFIX) && it.endsWith(NATIVE_SUFFIX) }.sorted()

    /** 当前进程 codeCacheDir 里的 native 缓存文件。 */
    fun nativeCacheFiles(ctx: Context): List<File> {
        val dir = runCatching { ctx.codeCacheDir }.getOrNull() ?: return emptyList()
        val names = runCatching { dir.list()?.toList().orEmpty() }.getOrDefault(emptyList())
        return nativeCacheNames(names).map { File(dir, it) }
    }

    /** 删除结果（纯 java.io，可对临时目录单测）。 */
    data class PurgeResult(val files: Int, val bytes: Long, val failures: Int)

    /**
     * 删除给定文件。**不存在的文件不计入失败**（不算噪声，也不算成功），
     * 只有"存在但删不掉"才计入 [PurgeResult.failures]。
     */
    fun purge(files: List<File>): PurgeResult {
        var n = 0
        var bytes = 0L
        var fail = 0
        for (f in files) {
            if (!runCatching { f.exists() }.getOrDefault(false)) continue
            val len = runCatching { f.length() }.getOrDefault(0L)
            val ok = runCatching { f.delete() }.getOrDefault(false)
            if (ok) {
                n++
                bytes += len
            } else {
                fail++
            }
        }
        return PurgeResult(n, bytes, fail)
    }

    /** 一次清除的完整结果。 */
    data class Result(
        val purge: PurgeResult,
        val sites: Int,
        val cacheBridgeCleared: Boolean,
        /** 2026-12-13：锚点解析缓存（`anchors.json`）是否被清掉。 */
        val anchorsCleared: Boolean = false,
    )

    /**
     * 执行清除。**不抛异常**：菜单点击路径上失败只体现为提示文案里的失败计数。
     *
     * @param ctx 宿主 Application Context
     */
    fun clear(ctx: Context): Result {
        val purge = purge(nativeCacheFiles(ctx))

        // ★ 2026-12-13：锚点解析结论也是「缓存」的一部分 —— 清完要让下次冷启动
        //   重新走候选链，而不是继续用旧版本宿主留下的类名映射。
        val anchorFile = runCatching { AnchorCache.file(ctx) }.getOrNull()
        val anchorsCleared = anchorFile != null && anchorFile.isFile &&
            runCatching { anchorFile.delete() }.getOrDefault(false)
        runCatching { AnchorResolver.clearMemory() }

        // 装钩登记表复位（观测归零）；条数先取再清，用于提示"复位了多少条"。
        val sites = runCatching { HookRegistry.stats().second }.getOrDefault(0)
        runCatching { HookRegistry.clear() }

        // ★ 向前兼容：DexKit 2.2.0 有 DexKitCacheBridge（可自实现 Cache 接口做磁盘持久化），
        //   本模块当前**没有**接它（接了会把 DexWarmUp.bridgeOrNull() 的类型从
        //   DexKitBridge 换掉，牵动全部 feature 的查询代码）。这里顺带清一次：
        //   将来若接上，本动作自动覆盖；没接时该调用无害（已 runCatching）。
        val bridgeCleared = runCatching {
            DexKitCacheBridge.clearAllCache()
            true
        }.getOrDefault(false)

        // 一次性标志：下次宿主冷启动在装钩之前消费（见 Module.onHostReady）
        runCatching { Prefs.putLocal(Prefs.K_MAINT_FORCE_RESCAN, true) }

        val r = Result(purge, sites, bridgeCleared, anchorsCleared)
        Logger.i(
            "resolve",
            "hook cache cleared: files=${purge.files} bytes=${purge.bytes} " +
                "fail=${purge.failures} sites=$sites dexkitCache=$bridgeCleared anchors=$anchorsCleared",
        )
        return r
    }

    /** 人类可读摘要（Toast / 菜单副标题）。 */
    fun describe(r: Result): String {
        val kb = (r.purge.bytes + 1023) / 1024
        val parts = ArrayList<String>()
        parts += "native 缓存 ${r.purge.files} 个（${kb} KB）"
        if (r.purge.failures > 0) parts += "${r.purge.failures} 个删除失败"
        parts += "装钩登记 ${r.sites} 条已复位"
        if (r.anchorsCleared) parts += "锚点缓存已清"
        if (r.cacheBridgeCleared) parts += "DexKit 查询缓存已清"
        return "已清除：" + parts.joinToString("、") + "。重启哔哩哔哩后重新扫描锚点"
    }
}
