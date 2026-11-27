package com.bilipnp.app.feature.roam

/**
 * 推荐封面比例（上游键 `pegasus_cover_ratio`）：首页双列小卡的封面宽高比。
 *
 * ## 上游语义（逐行核对）
 *
 * - 设置项：`jadx-biliroaming\resources\res\xml\_0_resource_name_obfuscated_res_0x23090001.xml:232-238`
 *   —— `<ListPreference android:key="pegasus_cover_ratio" android:defaultValue="0">`，
 *   选项数组在 `resources\res\values\arrays.xml:183-192`：
 *   `默认（使用云控值）` = `0`、`16:9` = `1.777778`、`4:3` = `1.333333`。
 *   中文串在 `resources\res\values\strings.xml`（`推荐封面比例` / `自定义首页推荐小卡（双列显示的）封面比例`）。
 * - 运行时：`biliroaming\Pd.java:200-201` 在读设置时把字符串转 float 存进字段 `B`；
 *   `Pd.java:275-281` 在首页数据到达后**把该 float 写进宿主配置对象**：
 *   `XposedHelpers.setFloatField(objB, "smallCoverWhRatio", f)`（`f != 0.0f` 才写）。
 *   ⇒ 上游是「改宿主配置 bean 的字段」，0 表示「不动」。
 *
 * ## 7.4.0 实测锚点（本模块据此改成钩"应用处"，见 [CoverRatioFeature]）
 *
 * - 字段仍在：`D:\bilinp_tmp\smali4audit\com\bilibili\pegasus\api\modelv2\Config.smali:250`
 *   `.field public smallCoverWhRatio:F`（classes4.dex；`D:\bilinp_tmp\smali4audit` 为本段新反汇编产物）。
 * - 读取点唯一：`...\pegasus\promo\index\IndexFeedFragmentV2.smali:2275`
 *   `iget v2, p1, Lcom/bilibili/pegasus/api/modelv2/Config;->smallCoverWhRatio:F`
 *   （`Config` 为 null 时用宿主兜底 `const v0, 0x3fcccccd` = 1.6f），随后
 *   `:2283 invoke-static {v2}, Lcom/bilibili/pegasus/promo/index/config/PegasusConfigHandleKt;->d(F)V`。
 * - `PegasusConfigHandleKt.d(F)V`（同 dex，`:122-150`）只做两件事：打日志
 *   `handleCoverRatio ratio:` 然后 `c.b(F)` 真正落地比例 ⇒ **这是最小充分钩点**，
 *   不需要碰 `Config` bean（也就不会与云控 JSON 解析、fastjson 钩面互相干扰）。
 *
 * ## 刻意偏离
 *
 * 1. 上游写 bean 字段（有副作用：影响所有持有该 Config 的代码路径）；本模块只改"应用比例"的入参，
 *    作用面更小，且宿主界面刷新时机与上游一致（都是数据到达时）。
 * 2. 上游 0 = 不写字段（保留云控值）；本模块沿用同一语义：`0` 与空串 = 跟随云控。
 * 3. 额外提供 `1.6`（宿主在 `Config == null` 时的兜底值）作为显式选项 —— 上游没有这一档，
 *    它解决的是"想让双列封面回到宿主默认比例、但云控又在推别的值"的场景。
 * 4. 非法/越界值一律按"跟随云控"处理（不写崩溃、不猜测），范围见 [MIN_RATIO]/[MAX_RATIO]。
 */
internal object CoverRatioPolicy {
    /** 宿主配置 bean（仅作审计取证与 KDoc 记录，本模块不直接写它）。 */
    internal const val HOST_CONFIG_CLASS = "com.bilibili.pegasus.api.modelv2.Config"
    internal const val HOST_CONFIG_FIELD = "smallCoverWhRatio"

    /** 真正应用比例的方法（7.4.0 classes4.dex，最小充分钩点）。 */
    internal const val HOST_APPLY_CLASS = "com.bilibili.pegasus.promo.index.config.PegasusConfigHandleKt"
    internal const val HOST_APPLY_METHOD = "d"

    /** 宿主在 Config 缺失时使用的兜底比例（`0x3fcccccd`）。 */
    internal const val HOST_FALLBACK_RATIO = 1.6f

    /** 「跟随云控」的存储值（与上游 `android:defaultValue="0"` 一致）。 */
    internal const val OFF_VALUE = "0"

    internal const val MIN_RATIO = 0.5f
    internal const val MAX_RATIO = 4.0f

    /** 选项与上游数组逐条对齐（顺序也保持一致），末尾多一档宿主兜底值。 */
    internal data class RatioOption(val value: String, val label: String)

    internal val OPTIONS: List<RatioOption> = listOf(
        RatioOption(OFF_VALUE, "跟随云控（默认）"),
        RatioOption("1.777778", "16:9"),
        RatioOption("1.333333", "4:3"),
        RatioOption("1.6", "1.6（宿主兜底值）"),
    )

    internal val ENTRY_LABELS: Array<CharSequence> = OPTIONS.map { it.label }.toTypedArray()
    internal val ENTRY_VALUES: Array<CharSequence> = OPTIONS.map { it.value }.toTypedArray()

    /**
     * 解析存储值：非法、空、越界 → [OFF_VALUE] 对应的 `0f`（即"跟随云控"）。
     * 注意 `0` 本身就是合法语义（跟随云控），所以不能用"0 表示解析失败"来判错。
     */
    internal fun ratioOf(raw: String?): Float {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return 0f
        val value = text.toFloatOrNull() ?: return 0f
        if (value.isNaN()) return 0f
        if (value <= 0f) return 0f
        if (value < MIN_RATIO || value > MAX_RATIO) return 0f
        return value
    }

    /** 是否"不改比例"（跟随云控）。 */
    internal fun isOff(ratio: Float): Boolean = ratio <= 0f

    internal fun label(raw: String?): String {
        val text = raw?.trim().orEmpty()
        OPTIONS.firstOrNull { it.value == text }?.let { return it.label }
        return OPTIONS.first().label
    }

    /** 设置页摘要：当前值 + 是否需要重启（宿主在首页数据到达时才应用，无需重启 App 但需下拉刷新）。 */
    internal fun summary(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text == OFF_VALUE) return "跟随云控值（不修改封面比例）"
        val value = ratioOf(text)
        if (value <= 0f) return "配置值 $text 非法，已按跟随云控处理"
        return "当前：${label(text)}（宽高比 $text）；回到首页下拉刷新后生效"
    }

    /** 只记"开关是否生效 + 用了哪个比例 + 宿主原值"，不记任何 URL/内容。 */
    internal fun describe(enabled: Boolean, want: Float, hostRatio: Float): String {
        val wantText = if (isOff(want)) "keep" else want.toString()
        return "enabled=$enabled want=$wantText host=$hostRatio"
    }
}
