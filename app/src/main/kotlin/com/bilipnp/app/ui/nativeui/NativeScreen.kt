package com.bilipnp.app.ui.nativeui

import java.util.concurrent.atomic.AtomicReference

/**
 * 原生模式下的「屏」—— 收集 [UiNode]，不建任何宿主 Preference。
 *
 * ## 为什么用「模式开关」而不是重写 15 个页面
 *
 * 各页（`RootMenu` / `VideoMenu` / `PlayerMenu` …）都是这个形状：
 *
 * ```kotlin
 * MenuKit.section(screen, ctx, cl, "分组") {
 *     it(MenuKit.switchRow(ctx, cl, key, "标题", "摘要"))
 *     it(MenuKit.nav(ctx, cl, key2, "标题2", "", PAGE_X))
 * }
 * ```
 *
 * 行构造器本来就返回 `Any?`，[MenuKit] 在原生模式下改返回 [UiNode] 即可 ——
 * **页面文件一个字都不用改**，渲染层换成 [UiRenderer]。
 *
 * ## 生命周期
 *
 * [MenuKit.beginNative] 开一次收集 → 页面 fill 往这里塞节点 → [MenuKit.endNative] 收尾。
 * 用 [AtomicReference] 而非普通变量：宿主可能在后台线程触发 fill（历史上出现过）。
 */
internal class NativeScreen {

    val nodes: MutableList<UiNode> = ArrayList()

    fun add(node: UiNode?) {
        if (node != null) nodes.add(node)
    }

    companion object {
        /** 当前正在收集的屏（null = 非原生模式，走宿主 Preference）。 */
        val current = AtomicReference<NativeScreen?>(null)

        /** 是否处于原生模式。 */
        fun active(): Boolean = current.get() != null

        /** 开一次收集。 */
        fun begin(): NativeScreen {
            val s = NativeScreen()
            current.set(s)
            return s
        }

        /** 结束收集并返回节点列表。 */
        fun end(): List<UiNode> {
            val s = current.getAndSet(null)
            return s?.nodes ?: emptyList()
        }
    }
}
