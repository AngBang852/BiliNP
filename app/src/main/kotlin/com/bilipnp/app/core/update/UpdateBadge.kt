package com.bilipnp.app.core.update

import android.content.Context

/**
 * 宿主内两个模块入口（「我的」页宫格 + 设置页行）的更新提示（2026-12-17）。
 *
 * 只在**入口构建时**读一次 `UpdateCenter` 的当前结论（宿主进程内存 state / SP 缓存）：
 * - 有未忽略的新版本 → 标题追加 [SUFFIX]；
 * - 无更新 / 已忽略 / 尚未检查 → 原标题。
 *
 * 为什么不在这里发网络请求：入口构建发生在宿主页面渲染路径上（我的页列表 / 设置页），
 * 检查由 `NoticePopupFeature` 在 MainActivity 创建后后台做（6h 节流），入口只读结论。
 * 宿主内检查完成后入口不会自动重绘 —— 用户重新进入页面时标题刷新；这样不会为了刷新
 * 标题去动宿主列表（刷新有风险，也打扰）。
 */
internal object UpdateBadge {

    /** 入口标题后缀：短、能一眼看懂，宫格里也不容易截断。 */
    const val SUFFIX = "（有新版本）"

    /** 有新版时返回带后缀的标题；其它情况返回原标题。 */
    fun entryTitle(ctx: Context?, base: String): String {
        if (ctx == null) return base
        val hasUpdate = runCatching { UpdateCenter.current(ctx).hasUpdate }.getOrDefault(false)
        return if (hasUpdate) base + SUFFIX else base
    }
}