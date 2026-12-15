package com.bilipnp.app.patcher

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * 待打包 APK 的校验（打包前闸门）。
 *
 * 以功能页下拉菜单当前选中的 [PatchTarget] 为准，校验：包名、versionName/versionCode、
 * 官方签名证书 SHA-256、目标 ABI 原生库、且未被注入过。
 * 运行期免 root 打包模式会跳过 HostSignature（重签名必然换证书），
 * 所以这里就是「来源可信 + 版本匹配」的唯一闸门。
 */
object ApkProbe {

    const val HOST_PACKAGE = "tv.danmaku.bili"
    private const val PATCH_LIB_ENTRY = "lib/arm64-v8a/libbilipnp_patch.so"

    data class Info(
        val file: File,
        val target: PatchTarget,
        val packageName: String,
        val versionName: String,
        val versionCode: Long,
        val signatureDigest: String?,
        val signatureMatches: Boolean,
        val sizeBytes: Long,
        val hasTargetAbi: Boolean,
        val alreadyPatched: Boolean,
    ) {
        /** 给界面显示的错误清单（不写死任何版本号）。 */
        val errors: List<String>
            get() {
                val out = ArrayList<String>()
                if (packageName != HOST_PACKAGE) {
                    out += "包名不是哔哩哔哩"
                }
                if (versionCode != target.versionCode || versionName != target.versionName) {
                    out += "与下拉选择的适配目标不一致"
                }
                if (signatureDigest == null) {
                    out += "读不到签名证书"
                } else if (!signatureMatches) {
                    out += "签名不是官方哔哩哔哩（${signatureDigest.take(12)}…）"
                }
                if (!hasTargetAbi) out += "APK 缺少 ${target.abi} 原生库"
                if (alreadyPatched) out += "这个 APK 已经注入过哔哩NP，请选择官方原版"
                return out
            }

        val ok: Boolean get() = errors.isEmpty()
    }

    fun probe(ctx: Context, apk: File, target: PatchTarget = PatchTargets.DEFAULT): Info {
        val pm = ctx.packageManager
        @Suppress("DEPRECATION")
        val flags = if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        @Suppress("DEPRECATION")
        val pi: PackageInfo? = runCatching { pm.getPackageArchiveInfo(apk.absolutePath, flags) }.getOrNull()
        val pkg = pi?.packageName ?: ""
        val versionName = pi?.versionName ?: ""
        @Suppress("DEPRECATION")
        val versionCode = if (Build.VERSION.SDK_INT >= 28) {
            pi?.longVersionCode ?: -1L
        } else {
            pi?.versionCode?.toLong() ?: -1L
        }
        val sig = signerDigest(pi)

        val abiPrefix = "lib/${target.abi}/"
        var hasAbi = false
        var libPatched = false
        runCatching {
            ZipFile(apk).use { z ->
                val en = z.entries()
                while (en.hasMoreElements()) {
                    val n = en.nextElement().name
                    if (n.startsWith(abiPrefix)) hasAbi = true
                    if (n == PATCH_LIB_ENTRY) libPatched = true
                }
            }
        }
        val manifestPatched = runCatching { ManifestPatcher.hasProviderInApk(apk) }.getOrDefault(false)
        return Info(
            file = apk,
            target = target,
            packageName = pkg,
            versionName = versionName,
            versionCode = versionCode,
            signatureDigest = sig,
            signatureMatches = sig != null && sig == target.signerSha256,
            sizeBytes = apk.length(),
            hasTargetAbi = hasAbi,
            alreadyPatched = libPatched || manifestPatched,
        )
    }

    private fun signerDigest(pi: PackageInfo?): String? {
        if (pi == null) return null
        val bytes: ByteArray? = if (Build.VERSION.SDK_INT >= 28 && pi.signingInfo != null) {
            val si = pi.signingInfo
            if (si != null && si.hasMultipleSigners()) {
                si.apkContentsSigners?.firstOrNull()?.toByteArray()
            } else {
                si?.signingCertificateHistory?.lastOrNull()?.toByteArray()
                    ?: si?.apkContentsSigners?.firstOrNull()?.toByteArray()
            }
        } else {
            @Suppress("DEPRECATION")
            pi.signatures?.firstOrNull()?.toByteArray()
        }
        if (bytes == null || bytes.isEmpty()) return null
        return MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
    }
}
