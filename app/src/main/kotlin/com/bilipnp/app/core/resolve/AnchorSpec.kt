package com.bilipnp.app.core.resolve

/**
 * 锚点声明：一个「要 hook 的宿主落点」+ 有序候选链。
 *
 * ## 为什么要把锚点从字面量抽成数据
 *
 * 现状（2026-12-13 统计）：宿主类名字面量 104 处散在 45 个文件，`Class.forName`
 * 461 处散在 113 个文件。R8 每个大版本都会重排/改名，适配时只能全局 grep 手工改，
 * 改漏一处就是一条静默 MISSED。
 *
 * 抽成数据后：
 * 1. **候选链**表达「同一个语义落点在多个版本上的名字」，解析器按顺序试；
 * 2. 锚点可以**离线扫描**（`tools/adapt_scan.py` 读 `anchors/anchors.json`），
 *    新 APK 进来先出「存活 / 消失 / 改名候选」报告，再改代码；
 * 3. 解析结果可**缓存**（[AnchorCache]），冷启动不再逐候选反射。
 *
 * ## 候选顺序约定
 *
 * **新版本在前，旧版本在后**。理由：模块只对当前版本完整适配，旧版本是兜底；
 * 新候选先命中时日志 `via=cand0`，一眼能看出「这是按当前版本走的」。
 *
 * ## 不做什么
 *
 * 这里**不**做「结构指纹打分」。指纹（父类/接口/字符串常量/调用关系）需要
 * DexKit 查询，成本高且 32 位进程并发受限；候选链 + 离线扫描已经能覆盖
 * 「类名改名」这一类主要漂移。指纹留作 [AnchorSpec] 的后续扩展字段。
 */
data class AnchorSpec(
    /** 稳定 id，格式 `feature.语义`，跨版本不变（用于缓存/报告/日志）。 */
    val id: String,
    /** 所属 feature（与 [com.bilipnp.app.core.framework.HookRegistry] 的 feature 常量一致）。 */
    val feature: String,
    /** 该 feature 内的站点号（与 `HookRegistry.register` 的 siteIndex 对应）。 */
    val site: Int,
    /** 落点类型。CLASS = 只要类在；METHOD = 类 + 方法签名都要匹配。 */
    val kind: Kind,
    /** 有序候选（新→旧），至少一条。 */
    val candidates: List<AnchorCandidate>,
    /**
     * 关键锚点（2026-12-13）：该 feature 的核心链路，缺了它就算「装上了一堆边缘站点」
     * 也不该算可用。`FeatureCapability` 用它区分「计数达标但核心残」。
     *
     * 只标真正影响主流程的（开屏选片 / 搜索热搜 / 评论发布 / 暂停页），
     * 不要滥标 —— 标多了等于没标。
     */
    val critical: Boolean = false,
) {
    enum class Kind { CLASS, METHOD, FIELD }

    init {
        require(id.isNotBlank()) { "anchor id must not be blank" }
        require(candidates.isNotEmpty()) { "anchor $id must declare at least one candidate" }
    }

    /** 主候选的类名（日志/报告里当「期望落点」显示）。 */
    val primaryClass: String get() = candidates.first().className
}

/**
 * 单个候选落点。
 *
 * [method] 为 null 表示只校验类存在；非 null 时按「名字 + 参数个数 + 参数类型 +
 * 返回类型 + 静态性」逐项校验（null 字段表示该项不校验）。
 *
 * [returnType] 用 Java 源码名（`boolean` / `int` / `java.util.List` / `byte[]`），
 * 不是 JVM 描述符 —— 手写 anchors.json 时不容易写错，[AnchorMatch.sameType] 负责比对。
 *
 * [paramTypes] 用于**区分同名重载**（例如 `SplashManager.a(boolean, SplashSource)`
 * 与其它 `a(boolean, …)`）。每项可以写全名（`tv.danmaku.bili...SplashSource`）
 * 或简单名（`SplashSource`），比对规则见 [AnchorMatch.sameParamType]：
 * 全名相等，或以 `.简单名` 结尾。基本类型按 Java 名（`boolean` / `int`）写。
 */
data class AnchorCandidate(
    val className: String,
    val method: String? = null,
    val paramCount: Int? = null,
    val paramTypes: List<String>? = null,
    val returnType: String? = null,
    val isStatic: Boolean? = null,
    /** 人读备注：这个候选属于哪个宿主版本、证据在哪。不参与匹配。 */
    val note: String = "",
)
