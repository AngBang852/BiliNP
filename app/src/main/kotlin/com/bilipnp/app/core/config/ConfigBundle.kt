package com.bilipnp.app.core.config

import android.content.Context
import com.bilipnp.app.core.util.Logger
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * **整包备份**（2026-11-24）。
 *
 * 用户要求「换机也能带走装扮」。原来的 `ConfigBackup` 只导出配置项，
 * 本地素材文件（`files/garb-local` 下的全部文件）不在里面，换设备后 `file://` 路径全部失效。
 *
 * 这里把三样打成一个 zip：
 * ```
 * bilipnp-backup.zip
 * ├── config.json           ← ConfigBackup.export(...).json
 * ├── files/…               ← filesDir/garb-local 下的全部素材
 * └── garb-part-index.json  ← 部件索引（本地装扮库筛选用）
 * ```
 * 导入时先把文件解回 `filesDir/garb-local`，再把配置里所有 `/garb-local/…`
 * 路径改写成**本机的新路径**，然后才 applyBatch。
 */
object ConfigBundle {

    const val ZIP_NAME = "bilipnp-backup.zip"
    const val IMPORT_ZIP = "bilipnp-backup.import.zip"

    fun exportFile(ctx: Context): File = File(ConfigFiles.dir(ctx), ZIP_NAME)

    fun importFile(ctx: Context): File? {
        val d = ConfigFiles.dir(ctx)
        val imp = File(d, IMPORT_ZIP)
        if (imp.isFile) return imp
        val exp = File(d, ZIP_NAME)
        return if (exp.isFile) exp else null
    }

    data class ExportResult(val file: File?, val bytes: Long, val files: Int, val error: String?, val publicPath: String? = null)

    fun export(ctx: Context, configJson: String): ExportResult {
        val f = exportFile(ctx)
        return runCatching {
            f.parentFile?.mkdirs()
            var count = 0
            val bos = java.io.ByteArrayOutputStream()
            ZipOutputStream(bos).use { zos ->
                zos.putNextEntry(ZipEntry("config.json"))
                zos.write(configJson.toByteArray(Charsets.UTF_8))
                zos.closeEntry()

                val garbDir = File(ctx.filesDir, "garb-local")
                garbDir.listFiles()?.forEach { src ->
                    if (!src.isFile || src.length() == 0L) return@forEach
                    zos.putNextEntry(ZipEntry("files/" + src.name))
                    src.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                    count++
                }

                val idx = File(ctx.filesDir, "garb-part-index.json")
                if (idx.isFile && idx.length() > 0L) {
                    zos.putNextEntry(ZipEntry("garb-part-index.json"))
                    idx.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
            val bytes = bos.toByteArray()
            // 内部留一份，导入时可回读
            f.writeBytes(bytes)
            // 再写一份到「下载/BiliNP」，用户可见可取走
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                .format(java.util.Date())
            val publicPath = saveToDownloads(ctx, "bilipnp-backup-$stamp.zip", bytes)
            ExportResult(f, bytes.size.toLong(), count, null, publicPath)
        }.getOrElse {
            Logger.w("config", "bundle export failed: ${it.javaClass.simpleName}: ${it.message}")
            ExportResult(f, 0, 0, "${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /** 写到公共「下载/BiliNP」目录（MediaStore，Android 10+ 无需存储权限）。 */
    private fun saveToDownloads(ctx: Context, name: String, bytes: ByteArray): String? = runCatching {
        val resolver = ctx.contentResolver
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                put(
                    android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                    android.os.Environment.DIRECTORY_DOWNLOADS + "/BiliNP",
                )
            }
        }
        val uri = resolver.insert(
            android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values,
        ) ?: return@runCatching null
        resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return@runCatching null
        "Download/BiliNP/$name"
    }.getOrElse {
        Logger.w("config", "saveToDownloads failed: ${it.javaClass.simpleName}")
        null
    }

    data class ImportResult(val configJson: String?, val files: Int, val error: String?)

    /** 解包：素材写回 `filesDir/garb-local`，索引写回 `filesDir`，返回 config.json 文本。 */
    fun readImport(ctx: Context): ImportResult {
        val zip = importFile(ctx) ?: return ImportResult(null, 0, null)
        return runCatching {
            val garbDir = File(ctx.filesDir, "garb-local").apply { mkdirs() }
            var config: String? = null
            var files = 0
            ZipInputStream(zip.inputStream().buffered()).use { zis ->
                while (true) {
                    val e = zis.nextEntry ?: break
                    val name = e.name
                    when {
                        name == "config.json" ->
                            config = zis.readBytes().toString(Charsets.UTF_8)
                        name.startsWith("files/") -> {
                            val base = File(name).name
                            if (base.isNotBlank() && !base.contains("..")) {
                                File(garbDir, base).writeBytes(zis.readBytes())
                                files++
                            }
                        }
                        name == "garb-part-index.json" ->
                            File(ctx.filesDir, "garb-part-index.json").writeBytes(zis.readBytes())
                    }
                    zis.closeEntry()
                }
            }
            ImportResult(config, files, null)
        }.getOrElse {
            Logger.w("config", "bundle import failed: ${it.javaClass.simpleName}: ${it.message}")
            ImportResult(null, 0, "${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /**
     * 把配置值里的旧路径改成本机路径：
     * `…/garb-local/<name>` → `<filesDir>/garb-local/<name>`，其余前缀丢弃。
     */
    fun rewritePaths(values: Map<String, Any?>, ctx: Context): Map<String, Any?> {
        val newDir = File(ctx.filesDir, "garb-local").absolutePath
        val re = Regex("""[^\s|"']*?/garb-local/([^\s|"']+)""")
        return values.mapValues { (_, v) ->
            if (v is String && v.contains("/garb-local/")) {
                re.replace(v) { m -> newDir + "/" + m.groupValues[1] }
            } else v
        }
    }
}
