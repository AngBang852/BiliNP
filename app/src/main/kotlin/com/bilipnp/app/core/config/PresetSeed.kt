package com.bilipnp.app.core.config

import android.content.Context
import com.bilipnp.app.core.util.Bg
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.ui.nativeui.ModuleAssets
import java.io.File

/**
 * 预置索引数据落盘（2026-12-31）。
 *
 * 背景：装扮索引（3282 套）与收藏集索引（1701 个）原来只靠 PC 侧 `npdata.py push` 推到宿主
 * external files dir；普通用户没跑过 push 时页面就是空的（`skin_index: file missing`）。
 * 现在三份索引随模块 APK 的 assets 打包（`np-skin-index.json` 8.1MB、`np-mall-index.json` 0.2MB、
 * `dcard-index.json` 0.4MB），首次启动由本对象自动复制到各 Store 读取的位置 —— 用户无需 adb、无需联网。
 *
 * 只做「缺失才补」：已有文件（用户 push 的更新版本 / 拉取数据写出的库）一律不动。
 * 目标位置：
 *  - `ctx.getExternalFilesDir(null)/np-skin-index.json`、`np-mall-index.json`（SkinIndex / SkinMall 读这里）
 *  - `ctx.filesDir/bilipnp/dcard-index.json`（DCardLibraryStore 读这里，已是其原生格式）
 */
internal object PresetSeed {

    private const val TAG = "lifecycle"
    private const val DEST_INTERNAL = "dcard-index.json"
    private val EXT_FILES = arrayOf("np-skin-index.json", "np-mall-index.json")

    /** 后台线程落盘（8MB 复制不能放主线程）。 */
    fun seedAsync(ctx: Context) {
        val app = ctx.applicationContext ?: ctx
        Bg.io { seed(app) }
    }

    private fun seed(ctx: Context) {
        val extDir = runCatching { ctx.getExternalFilesDir(null) }.getOrNull()
        if (extDir != null) {
            for (name in EXT_FILES) {
                val out = File(extDir, name)
                if (out.isFile && out.length() > 0) continue
                if (copyAsset(ctx, name, out)) Logger.i(TAG, "preset seed: $name -> external (${out.length()}B)")
            }
        }
        val internal = File(File(ctx.filesDir, "bilipnp").apply { mkdirs() }, DEST_INTERNAL)
        if (!(internal.isFile && internal.length() > 0)) {
            if (copyAsset(ctx, DEST_INTERNAL, internal)) {
                Logger.i(TAG, "preset seed: $DEST_INTERNAL -> internal (${internal.length()}B)")
            }
        }
    }

    /** 从模块 assets 复制到 [out]（临时文件 + rename，避免半截文件被读到）。 */
    private fun copyAsset(ctx: Context, name: String, out: File): Boolean = runCatching {
        val dir = out.parentFile ?: return false
        if (!dir.isDirectory) dir.mkdirs()
        val tmp = File(dir, out.name + ".seedtmp")
        ModuleAssets.open(ctx, name).use { input ->
            tmp.outputStream().use { fos -> input.copyTo(fos) }
        }
        if (tmp.length() <= 0L) { tmp.delete(); return false }
        if (out.exists()) out.delete()
        if (!tmp.renameTo(out)) { tmp.delete(); return false }
        true
    }.getOrElse {
        Logger.w(TAG, "preset seed $name failed: ${it.javaClass.simpleName}")
        false
    }
}
