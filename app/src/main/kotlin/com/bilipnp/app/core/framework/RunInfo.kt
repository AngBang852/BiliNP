package com.bilipnp.app.core.framework

/**
 * 「提示模块运行信息」（批次6 · E 区，上游哔哩漫游 `toast_running_info` 语义）。
 *
 * 纯文本拼装，**不碰 Android 运行时** —— 这样它可以被 JVM 单测完整覆盖，
 * 包括"总开关关掉时该说什么"这类容易写成谎话的分支。
 *
 * ★ 为什么这里**不**列装钩点（armed/missed）：这条提示在入口装钩完成后立刻弹，
 * 此刻依赖 DexKit 的 feature 还在后台线程解析，登记表里根本没有它们的结论。
 * 在这里报"已生效 N 项"就是编造。装钩明细的权威出口只有两个：
 * 模块 App 的激活状态卡（框架侧事实）与 `adb logcat -s BiliNP`（`HookRegistry.report()`）。
 */
internal object RunInfo {

    /** 功能开关 → 用户可读标签（顺序 = 菜单里的顺序）。 */
    fun enabledLabels(
        adblock: Boolean,
        quality: Boolean,
        sponsor: Boolean,
        compat: Boolean,
        roam: Boolean,
    ): List<String> {
        val out = ArrayList<String>(5)
        if (adblock) out += "去广告"
        if (quality) out += "画质增强"
        if (sponsor) out += "空降助手"
        if (compat) out += "兼容修复"
        if (roam) out += "漫游"
        return out
    }

    /**
     * 提示正文。
     *
     * @param master 总开关；false 时**不**逐个列举功能（列举会让人以为它们在生效）
     */
    fun text(
        hostVersionName: String,
        hostVersionCode: Long,
        master: Boolean,
        enabled: List<String>,
    ): String {
        val head = "哔哩NP 已加载 · 宿主 $hostVersionName（$hostVersionCode）"
        val body = when {
            !master -> "总开关已关闭，所有功能停用"
            enabled.isEmpty() -> "各功能开关都关着"
            else -> "已启用：" + enabled.joinToString("、")
        }
        return "$head · $body\n装钩明细：adb logcat -s BiliNP"
    }
}
