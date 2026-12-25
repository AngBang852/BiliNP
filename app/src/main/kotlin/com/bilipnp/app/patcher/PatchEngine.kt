package com.bilipnp.app.patcher

import android.content.Context
import java.io.File

/**
 * 免 root 打包主流程（模块 App 功能页的后台任务）：
 *   校验官方 APK → 准备模块运行时（dex + 3 个 so）→ 改写 manifest 插 provider →
 *   按原条目顺序重打包（含 1939 组重名条目）→ 本机自签证书 v1+v2+v3 签名。
 *
 * 输出与源 APK 分离（staged 在 cache、未签名；最终签名直接写 outputApk），
 * 避免 250MB+ 文件 in-place 签名时整包进内存。
 */
object PatchEngine {

    data class Step(val message: String, val percent: Int)

    fun patch(
        ctx: Context,
        sourceApk: File,
        outputApk: File,
        target: PatchTarget = PatchTargets.DEFAULT,
        /** 非空 = 构建共存版：用该 15 字符等长包名改名；null = 普通补丁版（官方包名）。 */
        coexistPackage: String? = null,
        /** 替换桌面图标为「纯净图标」（见 [IconPurifier]）；解析不出图标时自动跳过。 */
        cleanIcon: Boolean = false,
        onStep: (Step) -> Unit,
    ): File {
        val base = ctx.applicationContext ?: ctx
        val workDir = File(base.cacheDir, "bilipnp-patch/work-${System.currentTimeMillis()}")
        if (!workDir.isDirectory && !workDir.mkdirs()) {
            throw IllegalStateException("无法创建临时目录: $workDir")
        }
        try {
            onStep(Step("校验官方 APK…", 5))
            val info = ApkProbe.probe(base, sourceApk, target)
            if (!info.ok) throw IllegalStateException(info.errors.joinToString("；"))

            onStep(Step("准备模块运行时（dex + 原生库）…", 12))
            val staged = PatchAssets.stage(base, workDir, target.abi)

            onStep(Step("改写 AndroidManifest（注入启动入口）…", 20))
            val rawManifest = ApkInjector.readEntry(sourceApk, "AndroidManifest.xml")
                ?: throw IllegalStateException("APK 里没有 AndroidManifest.xml")
            val newManifest: ByteArray
            val replacements: Map<String, File>
            if (coexistPackage != null) {
                onStep(Step("共存版：改包名（manifest / dex / 资源 / 原生库）…", 22))
                val prep = CoexistSupport.prepare(sourceApk, workDir, coexistPackage)
                if (prep.skippedRawAssets > 0) {
                    throw IllegalStateException(
                        "共存版有 ${prep.skippedRawAssets} 个二进制 raw/assets 含包名，未安全改写，已中止构建",
                    )
                }
                newManifest = ManifestPatcher.patchManifest(prep.manifest, coexistPackage)
                replacements = prep.replacements
            } else {
                newManifest = ManifestPatcher.patchManifest(rawManifest)
                replacements = emptyMap()
            }

            val repacked = File(workDir, "repacked.apk")
            // 2026-12-25：纯净图标 —— 只换「图标资源文件本身」，不动 resources.arsc。
            val iconEntries: Map<String, File> = if (cleanIcon) {
                onStep(Step("替换桌面图标（纯净图标）…", 26))
                runCatching { IconPurifier.prepare(sourceApk, workDir) }
                    .onFailure {
                        com.bilipnp.app.core.util.Logger.w(
                            "patch", "clean icon skipped: ${it.javaClass.simpleName} ${it.message ?: ""}",
                        )
                    }
                    .getOrDefault(emptyMap())
            } else {
                emptyMap()
            }
            onStep(Step("重打包（复制 ${staged.dexes.size} 个运行时 dex + 原生库）…", 30))
            ApkInjector.inject(
                sourceApk, repacked, newManifest, staged.dexes, staged.libs,
                replacements + iconEntries,
            )

            onStep(Step("读取本机签名证书…", 78))
            val identity = SelfSignedKeystore.obtain(File(base.filesDir, "patcher"))

            onStep(Step("签名（v1+v2+v3）…", 86))
            if (outputApk.exists() && !outputApk.delete()) {
                throw IllegalStateException("无法覆盖旧产物: ${outputApk.absolutePath}")
            }
            outputApk.parentFile?.mkdirs()
            PatchApkSigner.sign(repacked, outputApk, identity)

            onStep(Step("完成", 100))
            return outputApk
        } finally {
            // 只清理本次运行创建的临时工作目录（cache 内的 staged/repacked）。
            runCatching { workDir.deleteRecursively() }
        }
    }
}
