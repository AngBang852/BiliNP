package com.bilipnp.app.feature.roam.sync

import android.content.Context
import com.bilipnp.app.core.util.Logger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 同步任务的**落盘层**（2026-12-05）。
 *
 * 全部文件都在 `filesDir/bilipnp/` 下，不碰 Prefs：
 * - 索引 0.5~1MB，`Prefs` 单值上限 256KB；
 * - journal 需要 append + 断点续传；
 * - 收藏集卡面按活动分文件，单文件可能几十 KB。
 *
 * 写入统一走 [writeAtomic]：`tmp → 备份旧版 → ATOMIC_MOVE`，任何一步失败都保留旧文件。
 */
internal object SyncStore {

    private const val TAG = "roam"

    fun root(ctx: Context): File = File(ctx.filesDir, "bilipnp").apply { if (!isDirectory) mkdirs() }

    fun syncDir(ctx: Context): File = File(root(ctx), "sync").apply { if (!isDirectory) mkdirs() }

    fun file(ctx: Context, name: String): File = File(root(ctx), name)

    fun jobFile(ctx: Context, kind: String): File = File(syncDir(ctx), "$kind.job.json")

    fun journalFile(ctx: Context, kind: String): File = File(syncDir(ctx), "$kind.journal.jsonl")

    fun todoFile(ctx: Context, kind: String): File = File(syncDir(ctx), "$kind.todo.json")

    // ---- 原子写 -------------------------------------------------------------

    /**
     * 原子替换。
     *
     * 顺序很重要：**先**把旧文件复制成 `.bak`，再移动 tmp。
     * 反过来的话，移动成功后复制到的是新文件，`.bak` 就失去「回滚到上一版」的意义。
     */
    fun writeAtomic(target: File, text: String): Boolean = runCatching {
        target.parentFile?.let { if (!it.isDirectory) it.mkdirs() }
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (target.isFile && target.length() > 0L) {
            runCatching {
                Files.copy(
                    target.toPath(),
                    File(target.parentFile, target.name + ".bak").toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }
        try {
            Files.move(
                tmp.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: Exception) {
            // 少数文件系统（部分 F2FS/exFAT 挂载）不支持 ATOMIC_MOVE，退回普通替换。
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        true
    }.onFailure {
        Logger.w(TAG, "sync: write failed ${target.name} ${it.javaClass.simpleName}")
    }.getOrDefault(false)

    fun readText(file: File): String? = runCatching {
        if (!file.isFile || file.length() == 0L) null else file.readText()
    }.getOrNull()

    fun readJson(file: File): JSONObject? = readText(file)?.let {
        runCatching { JSONObject(it) }.getOrNull()
    }

    fun writeJson(file: File, obj: JSONObject): Boolean = writeAtomic(file, obj.toString())

    // ---- 任务快照 -----------------------------------------------------------

    fun writeJob(ctx: Context, kind: String, job: JSONObject): Boolean =
        writeJson(jobFile(ctx, kind), job)

    fun readJob(ctx: Context, kind: String): JSONObject? = readJson(jobFile(ctx, kind))

    fun clearJob(ctx: Context, kind: String) {
        runCatching { jobFile(ctx, kind).delete() }
        runCatching { todoFile(ctx, kind).delete() }
        runCatching { journalFile(ctx, kind).delete() }
    }

    /** 只清 journal（「停止」后保留已完成成果时用）。 */
    fun clearJournal(ctx: Context, kind: String) {
        runCatching { journalFile(ctx, kind).delete() }
    }

    // ---- 候选 id 列表 -------------------------------------------------------

    fun writeTodo(ctx: Context, kind: String, ids: List<Long>): Boolean = runCatching {
        val arr = JSONArray()
        for (id in ids) arr.put(id)
        writeAtomic(todoFile(ctx, kind), arr.toString())
    }.getOrDefault(false)

    fun readTodo(ctx: Context, kind: String): List<Long> = runCatching {
        val text = readText(todoFile(ctx, kind)) ?: return emptyList()
        val arr = JSONArray(text)
        val out = ArrayList<Long>(arr.length())
        for (i in 0 until arr.length()) {
            val id = arr.optLong(i, 0L)
            if (id > 0L) out.add(id)
        }
        out
    }.getOrDefault(emptyList())

    // ---- journal ------------------------------------------------------------

    /**
     * 追加一行核验结果。
     *
     * JSONL 而不是单个 JSON 数组：进程被杀时最后一行可能截断，读的时候
     * **跳过坏行**即可，不会像 JSON 数组那样整份作废。
     */
    @Synchronized
    fun appendJournal(ctx: Context, kind: String, e: JournalEntry): Boolean = runCatching {
        val f = journalFile(ctx, kind)
        f.parentFile?.let { if (!it.isDirectory) it.mkdirs() }
        FileOutputStream(f, true).use { out ->
            OutputStreamWriter(out, Charsets.UTF_8).use { w ->
                w.write(journalLine(e))
                w.write("\n")
                w.flush()
            }
        }
        true
    }.onFailure {
        Logger.w(TAG, "sync: journal append failed ${it.javaClass.simpleName}")
    }.getOrDefault(false)

    private fun journalLine(e: JournalEntry): String = JSONObject()
        .put("id", e.id)
        .put("ok", if (e.ok) 1 else 0)
        .put("name", e.name)
        .put("cover", e.cover)
        .put("parts", e.parts)
        .put("pkg", if (e.hasPkg) 1 else 0)
        .put("kind", e.kind)
        .put("cards", e.cards)
        .put("at", e.at)
        .toString()

    /** 读 journal（坏行跳过；同 id 后写覆盖先写）。 */
    fun readJournal(ctx: Context, kind: String): LinkedHashMap<Long, JournalEntry> {
        val out = LinkedHashMap<Long, JournalEntry>()
        val text = readText(journalFile(ctx, kind)) ?: return out
        for (line in text.lineSequence()) {
            if (line.isBlank()) continue
            val o = runCatching { JSONObject(line) }.getOrNull() ?: continue
            val id = o.optLong("id", 0L)
            if (id <= 0L) continue
            out[id] = JournalEntry(
                id = id,
                ok = o.optInt("ok", 0) != 0,
                name = o.optString("name"),
                cover = o.optString("cover"),
                parts = o.optString("parts"),
                hasPkg = o.optInt("pkg", 0) != 0,
                kind = o.optString("kind"),
                cards = o.optInt("cards", 0),
                at = o.optLong("at", 0L),
            )
        }
        return out
    }

    // ---- 备份 / 回滚 --------------------------------------------------------

    fun backupOf(target: File): File = File(target.parentFile, target.name + ".bak")

    /** 用 `.bak` 覆盖目标（「取消并回滚」用）。 */
    fun rollback(target: File): Boolean = runCatching {
        val bak = backupOf(target)
        if (!bak.isFile || bak.length() == 0L) return false
        Files.copy(bak.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        true
    }.getOrDefault(false)

    /** 删掉 `.bak` / `.tmp` 残留（任务正常完成后清理）。 */
    fun tidy(target: File) {
        runCatching { File(target.parentFile, target.name + ".tmp").delete() }
    }
}
