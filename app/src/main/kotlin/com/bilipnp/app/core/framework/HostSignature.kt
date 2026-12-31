package com.bilipnp.app.core.framework

import android.content.Context
import android.content.pm.PackageManager
import com.bilipnp.app.core.util.Logger
import java.security.MessageDigest

/**
 * 宿主签名校验（技术方案 R17 / §3.3）。
 *
 * 目的：区分「官方 7.4.0」与「重打包 / 被改过的宿主」。两者 versionCode +
 * versionName 可以完全一致（versionName 可被重打包者改回去），因此版本闸门
 * **不足以**排除重打包体。
 *
 * 成本：只读 `PackageManager`，不依赖任何宿主内部实现，代价极低。
 *
 * ✅ 2026-10-13 已填入官方 7.4.0 证书真值（见 [EXPECTED_SHA256] 注释）——
 * 重打包体（versionCode/versionName 伪造一致）在此被拒。
 */
object HostSignature {

    /**
     * 期望的签名证书 SHA-256（小写 hex）。
     *
     * 真值来源（2026-10-13 实测）：`apksigner verify --print-certs` 对
     * 用户提供的官方 7.4.0 安装包（tv.danmaku.bili, 7040300）：
     * `Signer #1 certificate DN: CN=Bbcallen, OU=danmaku.tv, O=danmaku.tv, L=Zhuhai, ST=Guangdong, C=CN`
     * `Signer #1 certificate SHA-256 digest: 93ba270f…faf5910e`
     */
    private val EXPECTED_SHA256: Set<String> = setOf(
        "93ba270f5521139ecafe4bb638ac5b1198bc548f62d9fd8f8580a079faf5910e",
    )

    /**
     * 读取宿主**全部**签名证书的 SHA-256（小写 hex）。失败返回空列表。
     *
     * ★ 2026-12-30 审核修复：原来只取第一个签名者（`firstOrNull`）—— 多签名包里
     *   第一个证书是官方、后面夹带一个非官方证书时仍会放行。现在 [verify] 要求全部在名单内。
     */
    @Suppress("DEPRECATION")
    fun digests(ctx: Context): List<String> = runCatching {
        // 用当前宿主包名，而不是固定 HOST_PACKAGE：Zygisk 改名/共存宿主下固定查
        // 官方包会读到别的包签名（或读不到），让校验结果失真。
        val pm = ctx.packageManager
        // 2026-12-21：Android 9+ 走 GET_SIGNING_CERTIFICATES（GET_SIGNATURES 已弃用，
        // 且对带密钥轮换/多签名者的包语义不完整）；API 27 保留旧接口。
        val sigs: List<ByteArray> = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
            val current = info?.apkContentsSigners
            if (current != null && current.isNotEmpty()) {
                current.map { it.toByteArray() }
            } else {
                // signingCertificateHistory 按「最旧 → 最新」排列，当前签名者在末尾。
                listOfNotNull(info?.signingCertificateHistory?.lastOrNull()?.toByteArray())
            }
        } else {
            pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNATURES)
                .signatures?.map { it.toByteArray() } ?: emptyList()
        }
        sigs.map { raw ->
            MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) }
        }
    }.getOrDefault(emptyList())

    /** 读取宿主签名证书的 SHA-256（小写 hex，取第一个签名者）。失败返回 null。 */
    fun digest(ctx: Context): String? = digests(ctx).firstOrNull()

    /**
     * @return true = 允许继续装载业务 Hook。
     *
     * 判定纪律：读不到签名或期望签名表为空时按 fail-closed 拒绝；
     * 只有当前宿主包名对应的签名确实在 [EXPECTED_SHA256] 中才放行。
     * 免 root 打包模式单独在 [PatchRuntime.active] 分支跳过（其来源校验在打包前完成）。
     */
    fun verify(ctx: Context): Boolean {
        // 免 root 打包模式（第三注入方案）：宿主 APK 本身就是本模块注入后重签名的产物，
        // 证书必然与官方不同；真正的来源校验在「选择 APK」打包前做（官方签名 + 9.21.0）。
        if (com.bilipnp.app.patch.PatchRuntime.active) {
            Logger.i("gate", "signature gate skipped: root-free patch mode")
            return true
        }
        val actuals = digests(ctx)
        if (actuals.isEmpty()) {
            // 安全闸门 fail-closed：读不到当前宿主签名时拒绝装载业务 Hook，
            // 避免“读取失败”成为重打包宿主绕过校验的入口。
            Logger.e("gate", "signature unreadable -> reject (fail-closed)")
            return false
        }
        if (EXPECTED_SHA256.isEmpty()) {
            // 显式记录"未启用"，并按 fail-closed 处理，避免配置遗漏变成静默放行。
            Logger.e("gate", "signature check NOT CONFIGURED -> reject")
            return false
        }
        // 2026-12-30 审核修复：多签名者必须**全部**在期望名单内（原来只比对第一个）。
        val actual = actuals.first()
        val ok = actuals.all { it.lowercase() in EXPECTED_SHA256 }
        if (ok) {
            Logger.i("gate", "signature ok digest=${actual.take(16)}")
        } else {
            // 只打前缀 + 长度：完整 64 位十六进制会被明文通道的 LONG_HEX 规则降级成密文，
            // 反而看不到。前缀足够判断"是不是完全另一个签名"。
            Logger.e(
                "gate",
                "signature MISMATCH actual_prefix=${actual.take(16)} actual_len=${actual.length}",
            )
        }
        return ok
    }
}
