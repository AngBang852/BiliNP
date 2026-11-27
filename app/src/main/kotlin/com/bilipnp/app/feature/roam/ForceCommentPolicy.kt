package com.bilipnp.app.feature.roam

/**
 * 「强制开启泰区评论弹幕」的**客户端半边**（清单 A 区第 13 项 / `roam.force_th_comment`）。
 *
 * ## 上游语义与 7.4.0 的落差（判据落到上游判定行）
 * 上游 `C0331p1.java:1030-1041` 只在**泰区合成管线**里把合成 JSON 的 `rights.allow_dm` 置 0、
 * `rights.area_limit` 置 1（`!force_th_comment` 时），`C0527y0.java` case3 给分集格写
 * 「由于泰区番剧评论会串到其他正常视频中……」。三处行为全部绑在那条自建管线上。
 * 7.4.0 里 `allow_comment` 字符串全 18 dex 0 命中（`method_strings` 实测），
 * **等价物只剩分集级 rights bean**：
 *
 * `com.bilibili.bangumi.data.page.detail.entity.e`（`@Bson`，`access_flags=17`，file_id=14）
 * 三个 `@SerializedName` 布尔字段（`fields` 表实测 `a:Z` / `b:Z` / `c:Z`）：
 * `a = allow_dm`、`b = allow_download`、`c = area_limit`
 * —— 字段名与 JSON 键的对应关系见 `docs\评审-锚点审计-7.4.0-A区解锁与地区.md:60`。
 *
 * ## 本模块的做法
 * 该 bean **没有 getter**（`methods` 表里只有两个构造器），字段被各处直接读（例：
 * `com.bilibili.bangumi.ui.page.detail.helper.i` 的 30 个 `…Z` 方法）。
 * 因此唯一的落点是构造器：`entity.e;-><init>(ZZZ)V`（5 opcodes，`access_flags=65537`）。
 * 实测调用链：Bson 反序列化 → `entity.f;->constructWith`（属性表，`createProperties` 里
 * 持有字符串 `allow_dm`）→ `entity.e;-><init>(ZZZ)V`。
 * ⇒ 在构造前把**第 0 个参数**改成 `true`，就是「强制 allow_dm=true」。
 *
 * ## 刻意偏离（必须如实记录）
 * - 上游只改**泰区合成管线**，本模块改的是**所有番剧分集**的 rights bean
 *   —— 客户端拿不到「这条是不是泰区」的信息，只能在 bean 上做，故范围更宽。
 * - 只把 `false` 改 `true`，从不把 `true` 改 `false`（不做反向压制）。
 * - 默认**关闭**；总开关/roam 开关任一关掉即不装钩。
 */
internal object ForceCommentPolicy {

    /** 站点号：批次8 第九段。 */
    const val SITE = 56

    /** 分集级 rights bean（`@Bson`，三个布尔字段 a/b/c）。 */
    const val HOST_CLASS = "com.bilibili.bangumi.data.page.detail.entity.e"

    /** 属性表类：Bson 反序列化经由它的 `constructWith` 造 bean。 */
    const val PROPS_CLASS = "com.bilibili.bangumi.data.page.detail.entity.f"

    /** bean 构造器。 */
    const val METHOD_INIT = "<init>"

    /** 属性表里的 JSON 键（证据串，`method_strings` 全 dex 唯一命中）。 */
    const val JSON_KEY_ALLOW_DM = "allow_dm"

    /** `allow_dm` 在构造器参数里的下标。 */
    const val ARG_INDEX_ALLOW_DM = 0

    /** 构造器参数个数（`<init>(ZZZ)V`）。 */
    const val ARG_COUNT = 3

    const val SIG = "roam.force_th_comment(entity.e.<init>)"

    const val TITLE = "强制开启番剧评论弹幕"
    const val SUMMARY =
        "把番剧分集 rights bean 的 allow_dm 强制为 true（上游只在泰区合成管线上做，本模块覆盖全部分集）"

    /**
     * 需要改写实参吗？`null` = 不动（已是 true / 形状不对）。
     * 纯函数，便于 JVM 单测（不碰 Android / 反射）。
     */
    fun forcedArgs(args: List<Any?>?): Array<Any?>? {
        val current = args ?: return null
        if (current.size != ARG_COUNT) return null
        if (current[ARG_INDEX_ALLOW_DM] != false) return null
        val copy = current.toTypedArray()
        copy[ARG_INDEX_ALLOW_DM] = true
        return copy
    }

    /** 该 bean 的 `allow_dm` 是否被本模块放开（供摘要/日志用）。 */
    fun describe(enabled: Boolean, hostAllowDm: Boolean?): String = when {
        !enabled -> "未启用"
        hostAllowDm == false -> "已启用：把 allow_dm=false 改 true"
        hostAllowDm == true -> "已启用：宿主本就允许评论弹幕，不动"
        else -> "已启用"
    }
}
