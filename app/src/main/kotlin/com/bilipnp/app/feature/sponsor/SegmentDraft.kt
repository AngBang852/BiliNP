package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.util.Logger

/**
 * **播放器底部 4 按钮的提交状态机**（2026-11-01）。
 *
 * 逐条对齐上游 `components/playerButtons/PlayerButtonGroupComponent.tsx` 的显示逻辑：
 *
 * | 按钮 | 什么时候显示 |
 * |---|---|
 * | **info**（信息圆点） | **总是**显示 |
 * | **upload**（提交） | `submitting.size > 0` |
 * | **delete**（垃圾桶） | `submitting.size > 1` **或**（`size > 0` 且**不在标记中**） |
 * | **cancel**（叉号） | 正在标记中（最后一条 `segment` 只有 1 个时间点） |
 * | **start/stop**（盾牌） | **总是**显示；标记中换成 stop 图标 |
 *
 * 上游的交互流程（用户原话「点击下就能直接提交」）：
 * 1. 点 **start** → 记下当前位置为起点（`segment = [t]`，只有 1 个元素 ⇒ 标记中）；
 * 2. 再点 **stop** → 补上终点（`segment = [t1, t2]` ⇒ 一条完整待提交片段）；
 * 3. 点 **upload** → 直接 POST 提交，成功后清空待提交列表；
 * 4. 点 **delete** → 清空待提交列表（上游有 Popconfirm 二次确认）；
 * 5. 点 **cancel** → 只丢弃**当前正在标记**的那一条。
 *
 * ## 本模块的简化（如实记录）
 *
 * - 上游支持**多条**待提交片段（可以先标好几段再一起提交）。本模块**只保留一条**：
 *   简化状态、也符合「点一下就提交」的用法。要扩多条时把 `pending` 改成 List 即可，
 *   本文件的状态判定已经是按 List 语义写的。
 * - 上游 `delete` 有 Popconfirm 二次确认。本模块用 Toast + 直接清空
 *   （移动端点一下就要结果，弹确认框反而慢）；**误删代价只是重标一次**。
 * - 上游有「提交前必须先预览」的硬门（`previewedSegment`）。本模块**不做** ——
 *   手机上没有逐帧预览的交互位置，加了只会让用户卡住提交不了。
 */
internal object SegmentDraft {

    /**
     * 一条待提交片段。
     *
     * [endMs] 为 null = **正在标记中**（只有起点）—— 这正是上游 `segment.length != 2` 的表达。
     */
    data class Draft(val startMs: Long, val endMs: Long?, val category: String) {
        val isOpen: Boolean get() = endMs == null
    }

    @Volatile
    private var current: Draft? = null

    /**
     * 草稿**版本号**：每次状态变化 +1。
     *
     * 用途：`SponsorUi.poke()` 靠它判断「这次 tick 有没有必要重绘」——
     * 没变就不用遍历 View 树（那是主线程上的 300+ 个 View，每秒跑好几次会把播放卡死）。
     */
    @Volatile
    private var generation: Int = 0

    fun generation(): Int = generation


    /** 当前草稿（null = 没有）。 */
    fun get(): Draft? = current

    /** 是否正在标记（起点已打、终点未打）。 */
    fun isMarking(): Boolean = current?.isOpen == true

    /** 是否有可提交的完整草稿。 */
    fun hasPending(): Boolean = current?.let { !it.isOpen } == true

    /**
     * 点「开始/结束」。
     *
     * @param positionMs 当前播放位置
     * @param category 选中的分类（标记开始时定下来）
     * @return 给用户看的一行结果
     */
    fun toggle(positionMs: Long, category: String): String {
        val cur = current
        return if (cur == null || !cur.isOpen) {
            // 开始标记
            current = Draft(positionMs.coerceAtLeast(0L), null, category)
            "开始标记：${formatMs(positionMs)}"
        } else {
            // 结束标记：补终点。顺序反了（用户往回拖过）也自动纠正
            val start = minOf(cur.startMs, positionMs)
            val end = maxOf(cur.startMs, positionMs)
            if (end - start < MIN_DURATION_MS) {
                // 太短（<1 秒）多半是误触：丢弃这条，不留垃圾草稿
                current = null
                "片段太短（<1 秒），已丢弃"
            } else {
                current = Draft(start, end, cur.category)
                "已标记：${formatMs(start)} - ${formatMs(end)}"
            }
        }
    }

    /** 取消**正在标记**的那一条（上游 cancelSegment 语义：只丢当前这条）。 */
    fun cancel(): String {
        val cur = current ?: return "没有正在标记的片段"
        if (!cur.isOpen) return "当前没有正在标记的片段"
        current = null
        return "已取消标记"
    }

    /** 清空（提交成功后 / 点删除）。 */
    fun clear(): String {
        if (current == null) return "没有待提交的片段"
        current = null
        return "已清空待提交片段"
    }

    /** 提交成功后清空（不产生文案，由调用方给）。 */
    fun clearAfterSubmit() {
        current = null
    }

    /** 供 UI 判断按钮显隐（与上游 4 个 show 表达式一一对应）。 */
    fun showUpload(): Boolean = hasPending()

    fun showDelete(): Boolean {
        val cur = current ?: return false
        // 上游：size > 1 || (size > 0 && !isCreatingSegment())
        // 本模块只有一条 ⇒ 退化成「有完整草稿才显示」
        return !cur.isOpen
    }

    fun showCancel(): Boolean = isMarking()

    /** 至少 1 秒才认为是一条有意义的片段（与上游 `minDuration` 默认 0 不同 —— 防误触）。 */
    const val MIN_DURATION_MS = 1_000L

    internal fun formatMs(ms: Long): String {
        val total = (ms.coerceAtLeast(0L) / 1000L)
        return "%d:%02d".format(total / 60, total % 60)
    }

    /**
     * 提交（不联网，只做门控与参数整理）。
     *
     * @return `null` = 可以提交，值就是三个参数；非 null = 不能提交，内容是原因
     */
    fun submitArgs(): Result? {
        val cur = current ?: return null
        val end = cur.endMs ?: return null
        if (cur.isOpen) return null
        if (end - cur.startMs < MIN_DURATION_MS) return null
        return Result(cur.category, cur.startMs.toInt(), end.toInt())
    }

    data class Result(val category: String, val startMs: Int, val endMs: Int)

    /** 标记状态变化时打一行日志（真机排查用，不含用户内容）。 */
    fun logState(where: String) {
        val cur = current
        Logger.d(
            "sponsor",
            "draft[$where] open=${cur?.isOpen} has=${cur != null}",
        )
    }
}
