package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs

/**
 * 批次18 · 「数量精确展示」的纯决策（site 106）。
 *
 * 上游 `patches\NumberFormatPatch.kt` 是 `@Keep` 的宿主回调注入：
 * ```
 * @JvmStatic fun onMineBindAccountState(fragment: Fragment, accountMine: AccountMine?)   // following_count/attention_count/fans_count
 * @JvmStatic fun onSpaceBindAccountState(fragment: Fragment, memberCard: BiliMemberCard?) // fans/attentions/likes
 * ```
 * 两处都先判 `Settings.NumberFormat()`；**只覆盖「我的页」与「空间页」的账号数字**。
 *
 * ## 7.4.0 实测差异
 * - 上游那对回调是 patcher 塞进宿主的（宿主自己不存在 `onMineBindAccountState` 调用点）⇒ 本模块
 *   运行期拿不到「账号数字刚绑定」这个时机。
 * - `dxq.py class NumberFormat` → `Lcom/bilibili/base/util/NumberFormat;`（classes16.dex），方法实测：
 *   `arabic2Chinese(I)` / `format(I)` / `format(ILjava/lang/String;)` / `format(J)` /
 *   `format(JLjava/lang/String;)` / `format(Ljava/lang/String;)` / `formatByEng(ILjava/lang/String;)` /
 *   `formatDanmakuCount(J)` / `formatLong(JLjava/lang/String;)` / `formatOnePoint(D)` /
 *   `formatPegasusPlayTime(J)` / `formatPlayCount(J)` / `formatPlayTime(J)` / `formatTitle(J)` 等（均为 static）。
 *   ⇒ 本模块改钩**宿主自己的格式化工具**里「首参是 int/long 且返回 String」的那几个数量口径方法，
 *   直接返回原样数字。
 *
 * ## 与上游的**刻意差异（如实半装）**
 * 覆盖面比上游**宽**：上游只改「我的页 / 空间页」的账号数字，本模块改的是「所有走
 * `NumberFormat` 数量口径的展示」（例如播放量、粉丝数等）。标题/时长类方法（`formatTitle`、
 * `formatPlayTime*`、`formatPegasusPlayTime`、`formatOnePoint`、`arabic2Chinese`）**不动**，
 * 避免把时间与标题也改成裸数字。
 */
internal object NumberFormatPolicy {

    /** 站点号（漫游命名空间，批次18；上一批占用到 105）。 */
    const val SITE = 106

    /** 观测用签名（一个 site 一条汇总登记，各方法 hook 用各自的 id）。 */
    const val SIG = "roam.number_exact(NumberFormat count methods)"

    /** 宿主格式化工具。 */
    const val HOST_CLASS = "com.bilibili.base.util.NumberFormat"

    /** 开关键。 */
    val KEY = Prefs.K_ROAM_NUMBER_EXACT

    /** 只钩「数量」口径的方法名（白名单，避免动时间/标题格式化）。 */
    val METHOD_NAMES = listOf("format", "formatStr", "formatLong", "formatByEng", "formatSponsor")

    /** 是否该钩这个方法：在白名单内 + 返回 `String` + 首参是 int/long。 */
    fun isCountTarget(methodName: String, firstParam: Class<*>?, returnType: Class<*>?): Boolean =
        methodName in METHOD_NAMES &&
            returnType == String::class.java &&
            (firstParam == java.lang.Integer.TYPE || firstParam == java.lang.Long.TYPE)

    /** 精确数字文本；参数不是数字时返回 null（调用方放行原实现）。 */
    fun exact(arg: Any?): String? = when (arg) {
        is Long -> arg.toString()
        is Int -> arg.toString()
        is Short -> arg.toString()
        is Byte -> arg.toString()
        else -> null
    }

    fun isOn(): Boolean = Prefs.bool(KEY)

    fun describe(enabled: Boolean): String = if (enabled) "数量精确展示（on）" else "数量精确展示（off）"

    /** 版本差异说明（测试守护关键词）。 */
    fun versionNote(): String =
        "7.4.0 无上游 onMineBindAccountState/onSpaceBindAccountState 调用点 ⇒ 改钩宿主 " +
            "com.bilibili.base.util.NumberFormat 的 int/long→String 数量方法；" +
            "覆盖面比上游宽（不只我的页/空间页），如实记为半装。"
}
