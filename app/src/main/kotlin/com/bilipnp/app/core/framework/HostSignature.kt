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

    /** 读取宿主签名证书的 SHA-256（小写 hex）。失败返回 null。 */
    @Suppress("DEPRECATION")
    fun digest(ctx: Context): String? = runCatching {
        val pi = ctx.packageManager.getPackageInfo(HOST_PACKAGE, PackageManager.GET_SIGNATURES)
        val raw = pi.signatures?.firstOrNull()?.toByteArray() ?: return null
        MessageDigest.getInstance("SHA-256").digest(raw)
            .joinToString("") { "%02x".format(it) }
    }.getOrNull()

    /**
     * @return true = 允许继续装载业务 Hook。
     *
     * 判定纪律（2026-10-13 修正）：**只有"确实读到了一份不同的签名"才拒绝**。
     * 读不到签名（PackageManager 异常 / 字段为 null）属于"无法判定"，此时放行并留证——
     * 否则一个读取失败就会让整个模块静默死亡，而"读不到"并不等于"被重打包"。
     */
    fun verify(ctx: Context): Boolean {
        // 免 root 打包模式（第三注入方案）：宿主 APK 本身就是本模块注入后重签名的产物，
        // 证书必然与官方不同；真正的来源校验在「选择 APK」打包前做（官方签名 + 9.21.0）。
        if (com.bilipnp.app.patch.PatchRuntime.active) {
            Logger.i("gate", "signature gate skipped: root-free patch mode")
            return true
        }
        val actual = digest(ctx)
        if (actual == null) {
            Logger.w("gate", "signature unreadable -> not enforced (cannot judge != judged bad)")
            return true
        }
        if (EXPECTED_SHA256.isEmpty()) {
            // 显式记录"未启用"，方便验收时一眼看到；不是静默放行
            Logger.w("gate", "signature check NOT ENFORCED digest=${actual.take(16)}")
            return true
        }
        val ok = actual.lowercase() in EXPECTED_SHA256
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
