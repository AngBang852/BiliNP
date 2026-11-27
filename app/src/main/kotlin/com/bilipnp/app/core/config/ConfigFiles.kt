package com.bilipnp.app.core.config

import android.content.Context
import com.bilipnp.app.core.util.Logger
import java.io.File

/**
 * 配置文件的落盘/读取（批次6）。
 *
 * 目录 = `ctx.getExternalFilesDir(null)/bilipnp/`，与日志同目录：
 * `/sdcard/Android/data/tv.danmaku.bili/files/bilipnp/`。
 *
 * 为什么选**宿主的外部私有目录**而不是模块 App 的目录：
 * 1. 导入动作发生在**宿主进程**里（配置的权威源是宿主的 SharedPreferences，
 *    §4.1.3），写在自己进程能直接 `applyBatch` 的地方，不需要任何跨进程回推；
 * 2. 该目录 Android 11+ 对他应用不可读，但 **adb / 文件管理器可取证** ——
 *    用户要"备份带走"就必须能取到文件，内部 `filesDir` 做不到这一点。
 *
 * 文件名是**编译期常量**，不接受任何外部输入拼路径（安全评审 A3 同类要求）。
 */
object ConfigFiles {

    const val DIR_NAME = "bilipnp"

    /** 导出目标。 */
    const val EXPORT_NAME = "bilipnp-config.json"

    /**
     * 导入优先读这个名字（`bilipnp-config.import.json`）：
     * 用户把备份文件推进来时不覆盖导出件，导入完还能对照两份内容。
     */
    const val IMPORT_NAME = "bilipnp-config.import.json"

    fun dir(ctx: Context): File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, DIR_NAME)

    fun exportFile(ctx: Context): File = File(dir(ctx), EXPORT_NAME)

    /** 导入源：优先 [IMPORT_NAME]，不存在则回落到 [EXPORT_NAME]。 */
    fun importFile(ctx: Context): File {
        val d = dir(ctx)
        val imp = File(d, IMPORT_NAME)
        return if (imp.isFile) imp else File(d, EXPORT_NAME)
    }

    /** 落盘结果；`error` 非空即失败，调用方据此提示（不抛异常给菜单）。 */
    data class WriteResult(val file: File?, val bytes: Int, val error: String?)

    fun writeExport(ctx: Context, json: String): WriteResult {
        val f = exportFile(ctx)
        return runCatching {
            f.parentFile?.mkdirs()
            f.writeText(json, Charsets.UTF_8)
            WriteResult(f, json.toByteArray(Charsets.UTF_8).size, null)
        }.getOrElse {
            Logger.w("config", "export write failed: ${it.javaClass.simpleName}: ${it.message}")
            WriteResult(f, 0, "${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /** 读取结果；`text == null && error == null` = 没有可用文件。 */
    data class ReadResult(val file: File?, val text: String?, val error: String?)

    fun readImport(ctx: Context): ReadResult {
        val f = importFile(ctx)
        if (!f.isFile) return ReadResult(null, null, null)
        return runCatching {
            ReadResult(f, f.readText(Charsets.UTF_8), null)
        }.getOrElse {
            Logger.w("config", "import read failed: ${it.javaClass.simpleName}: ${it.message}")
            ReadResult(f, null, "${it.javaClass.simpleName}: ${it.message}")
        }
    }
}
