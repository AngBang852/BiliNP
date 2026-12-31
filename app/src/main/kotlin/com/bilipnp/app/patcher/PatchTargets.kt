package com.bilipnp.app.patcher

/**
 * 免 root 打包的「适配目标」清单 —— 功能页下拉菜单的数据源。
 *
 * 每个目标绑定：官方包名（固定 tv.danmaku.bili）、官方 versionName + versionCode、
 * ABI、官方签名证书 SHA-256、界面显示名。当前支持 9.26.0 / 9.25.0 / 9.24.0 / 9.21.0 的 64 位包；
 * 以后增加适配新版本/架构时，在 [ALL] 追加一行并在打包器里补对应 ABI 的运行时库即可，
 * 界面文案与按钮无需改动。
 */
data class PatchTarget(
    val id: String,
    val versionName: String,
    val versionCode: Long,
    val abi: String,
    val signerSha256: String,
    /** 下拉菜单里显示的标签（允许含版本与位数）。 */
    val label: String,
)

object PatchTargets {

    val ALL: List<PatchTarget> = listOf(
        PatchTarget(
            id = "bili-9.26.0-arm64",
            versionName = "9.26.0",
            versionCode = 9260300L,
            abi = "arm64-v8a",
            signerSha256 = "93ba270f5521139ecafe4bb638ac5b1198bc548f62d9fd8f8580a079faf5910e",
            label = "9.26.0（64位）",
        ),
        PatchTarget(
            id = "bili-9.25.0-arm64",
            versionName = "9.25.0",
            versionCode = 9250300L,
            abi = "arm64-v8a",
            signerSha256 = "93ba270f5521139ecafe4bb638ac5b1198bc548f62d9fd8f8580a079faf5910e",
            label = "9.25.0（64位）",
        ),
        PatchTarget(
            id = "bili-9.24.0-arm64",
            versionName = "9.24.0",
            versionCode = 9240300L,
            abi = "arm64-v8a",
            signerSha256 = "93ba270f5521139ecafe4bb638ac5b1198bc548f62d9fd8f8580a079faf5910e",
            label = "9.24.0（64位）",
        ),
        PatchTarget(
            id = "bili-9.21.0-arm64",
            versionName = "9.21.0",
            versionCode = 9210300L,
            abi = "arm64-v8a",
            signerSha256 = "93ba270f5521139ecafe4bb638ac5b1198bc548f62d9fd8f8580a079faf5910e",
            label = "9.21.0（64位）",
        ),
    )

    val DEFAULT: PatchTarget = ALL.first()

    fun byId(id: String?): PatchTarget = ALL.firstOrNull { it.id == id } ?: DEFAULT
}
