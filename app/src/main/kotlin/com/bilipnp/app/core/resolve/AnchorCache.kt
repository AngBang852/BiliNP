package com.bilipnp.app.core.resolve

import android.content.Context
import com.bilipnp.app.core.util.Logger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 锚点解析结果的磁盘缓存。
 *
 * ## 为什么值得缓存
 *
 * 站点解析是**每进程一次性**的（见 [com.bilipnp.app.core.resolve.DexWarmUp] 注释），
 * 而「哪个候选命中」对同一份宿主 APK 是确定性的。缓存后冷启动直接按
 * `类名 + 候选序号` 取，省掉逐候选 `Class.forName` 的失败查找
 * （宿主 40 万类，失败查找要走 DexFile 的类表，次数多了并不便宜）。
 *
 * ## 失效条件（任一变化即整体丢弃）
 *
 * - 宿主 versionCode
 * - 宿主签名前缀（区分官方包 / 重打包）
 * - [AnchorSpec] 数据版本（`anchors.json` 的 `specVersion`）
 * - 模块 versionCode（改了模块的解析逻辑，旧结论不可信）
 *
 * ## 只缓存「命中」
 *
 * MISSED 不缓存：MISSED 可能是**装钩时机**问题（DexKit 未就绪、类还没加载），
 * 缓存下来会让下一次冷启动直接跳过重试。命中是稳定的，MISSED 不是。
 *
 * ## 文件位置
 *
 * `ctx.filesDir/bilipnp/anchors.json` —— 宿主私有目录，模块注入进程与宿主同 uid，
 * 可读写；不放外置存储（未挂载时读不到，且没必要给 adb 看）。
 * 写入走「临时文件 + rename」，避免多进程并发写出半个 JSON。
 */
object AnchorCache {

    const val FILE_NAME = "anchors.json"

    /** 缓存格式版本：字段增删时 +1，旧文件自然失效。 */
    const val SCHEMA = 1

    data class Entry(
        val className: String,
        val candidateIndex: Int,
        /** 命中途径，仅用于日志排查：`cand0` / `cand1` … */
        val via: String,
    )

    data class Snapshot(
        val hostCode: Long,
        val hostSig: String,
        val specVersion: Int,
        val moduleCode: Int,
        val entries: Map<String, Entry>,
    )

    /** 缓存文件（不保证存在）。 */
    fun file(ctx: Context): File = File(File(ctx.filesDir, "bilipnp"), FILE_NAME)

    /** 纯函数：序列化。JVM 单测直接调。 */
    fun encode(s: Snapshot): String {
        val root = JSONObject()
        root.put("schema", SCHEMA)
        root.put("hostCode", s.hostCode)
        root.put("hostSig", s.hostSig)
        root.put("specVersion", s.specVersion)
        root.put("moduleCode", s.moduleCode)
        val arr = JSONArray()
        for (id in s.entries.keys.sorted()) {
            val e = s.entries.getValue(id)
            arr.put(
                JSONObject()
                    .put("id", id)
                    .put("cls", e.className)
                    .put("idx", e.candidateIndex)
                    .put("via", e.via),
            )
        }
        root.put("entries", arr)
        return root.toString()
    }

    /** 纯函数：反序列化。坏数据一律返回 null（缓存坏了就当没有）。 */
    fun decode(text: String): Snapshot? = runCatching {
        val root = JSONObject(text)
        if (root.optInt("schema", -1) != SCHEMA) return null
        val arr = root.optJSONArray("entries") ?: JSONArray()
        val entries = LinkedHashMap<String, Entry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "")
            val cls = o.optString("cls", "")
            if (id.isEmpty() || cls.isEmpty()) continue
            entries[id] = Entry(cls, o.optInt("idx", 0), o.optString("via", "cache"))
        }
        Snapshot(
            hostCode = root.optLong("hostCode", -1L),
            hostSig = root.optString("hostSig", ""),
            specVersion = root.optInt("specVersion", -1),
            moduleCode = root.optInt("moduleCode", -1),
            entries = entries,
        )
    }.getOrNull()

    /**
     * 读取并校验缓存。任一元信息不匹配 → 返回 null（调用方会重新解析并覆盖写）。
     */
    fun load(
        ctx: Context,
        hostCode: Long,
        hostSig: String,
        specVersion: Int,
        moduleCode: Int,
    ): Snapshot? {
        val f = file(ctx)
        if (!f.isFile) return null
        val text = runCatching { f.readText() }.getOrNull() ?: return null
        val s = decode(text) ?: run {
            Logger.w("anchor", "cache unreadable, ignored")
            return null
        }
        if (s.hostCode != hostCode || s.hostSig != hostSig ||
            s.specVersion != specVersion || s.moduleCode != moduleCode
        ) {
            Logger.i(
                "anchor",
                "cache stale (host=${s.hostCode}->$hostCode sig=${s.hostSig}->$hostSig " +
                    "spec=${s.specVersion}->$specVersion mod=${s.moduleCode}->$moduleCode)",
            )
            return null
        }
        return s
    }

    /** 写入（临时文件 + rename；失败只记日志，不影响装钩）。 */
    fun save(ctx: Context, s: Snapshot) {
        runCatching {
            val f = file(ctx)
            f.parentFile?.mkdirs()
            // 2026-12-21：临时名带线程 id + 纳秒 —— 主进程与 :web 并发写不会互踩同一个 tmp。
            val tmp = File(f.parentFile, "$FILE_NAME.tmp-${Thread.currentThread().id}-${System.nanoTime()}")
            tmp.writeText(encode(s))
            if (!tmp.renameTo(f)) {
                // 某些文件系统上 rename 目标已存在会失败：先删再 rename（仅缓存，可重建）
                f.delete()
                if (!tmp.renameTo(f)) {
                    tmp.delete()
                    Logger.w("anchor", "cache rename failed, dropped")
                }
            }
        }.onFailure {
            Logger.w("anchor", "cache save failed: ${it.javaClass.simpleName}")
        }
    }
}
