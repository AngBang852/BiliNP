package com.bilipnp.app.patcher

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/**
 * 从「模块自己的 APK」里取出要注入宿主的运行时：
 *   · 全部 classes*.dex（等价 LSPosed 模式里框架加载的模块 dex，parent-first 查找语义一致）；
 *   · 3 个 arm64 原生库：liblsplant.so（LSPlant 运行时）、libdexkit.so（结构发现）、
 *     libbilipnp_patch.so（补丁模式 JNI 入口）。
 *
 * 好处：不需要单独的 assets/runtime.dex 构建步骤 —— 模块装的是什么版本，打进去的就是什么版本
 * （「所见即所得」；SBPlus 曾因缓存旧 runtime.dex 踩过「改了代码打出来还是旧行为」的坑）。
 */
object PatchAssets {

    private val REQUIRED_LIBS = listOf("liblsplant.so", "libdexkit.so", "libbilipnp_patch.so")

    data class Staged(val dexes: List<File>, val libs: Map<String, File>)

    fun stage(ctx: Context, workDir: File, abi: String): Staged {
        val moduleApk = File(ctx.applicationInfo.sourceDir)
        if (!moduleApk.isFile) {
            throw IOException("找不到模块自己的 APK: ${moduleApk.absolutePath}")
        }
        val dexDir = File(workDir, "dex").apply { mkdirs() }
        val libDir = File(workDir, "libs").apply { mkdirs() }
        val dexFiles = ArrayList<File>()
        val libs = LinkedHashMap<String, File>()
        ZipFile(moduleApk).use { zip ->
            val dexEntries = zip.entries().asSequence()
                .filter { it.name.matches(Regex("classes\\d*\\.dex")) }
                .sortedBy { dexIndex(it.name) }
                .toList()
            if (dexEntries.isEmpty()) throw IOException("模块 APK 里没有 classes*.dex")
            for (e in dexEntries) {
                val out = File(dexDir, e.name.substringAfterLast('/'))
                zip.getInputStream(e).use { input -> out.outputStream().use { input.copyTo(it) } }
                dexFiles += out
            }
            for (name in REQUIRED_LIBS) {
                val entry = zip.getEntry("lib/$abi/$name")
                    ?: throw IOException(
                        "模块 APK 缺少 lib/$abi/$name（先在电脑上运行 tools/build_patch.ps1 并重新构建模块）"
                    )
                val out = File(libDir, name)
                zip.getInputStream(entry).use { input -> out.outputStream().use { input.copyTo(it) } }
                libs["lib/$abi/$name"] = out
            }
        }
        return Staged(dexFiles, libs)
    }

    private fun dexIndex(name: String): Int =
        if (name == "classes.dex") 1
        else name.removePrefix("classes").removeSuffix(".dex").toIntOrNull() ?: 0
}
