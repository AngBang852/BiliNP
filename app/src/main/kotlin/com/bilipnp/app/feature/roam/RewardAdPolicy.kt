package com.bilipnp.app.feature.roam

/**
 * 跳过视频激励广告（上游键 `skip_reward_ad`）。
 *
 * ## 上游语义（逐行核对）
 *
 * - `biliroaming\C0161h6.java:564-581`：`skip_reward_ad` 开 → 取槽位 `C0221k1.x1.l1.a()` 的类，
 *   对它的 `onCreate(Bundle)` 挂 `Fe(4)`（**after**）。
 * - `biliroaming\Fe.java:124-161` 的 case4：① 把一个 boolean 字段（名字来自槽位）置 true；
 *   ② 遍历该 Activity 的 `getDeclaredFields()`，凡是 `TextView` 就 `setAccessible(true)` 后 `performClick()`。
 *   ⇒ 上游的做法是**替用户点掉页面上的按钮**，既没 `finish()` 也没改写返回值；
 *   目标是激励视频页（`C0221k1.x1.l1.a()` 解析出的宿主类）。
 *
 * ## 7.4.0 实测（决定性：目标类不在随包 dex 里）
 *
 * - 18 个 dex 全量字节扫描：`rewardvideo` / `GameAdVideoActivity` / `RewardVideoAdListenerService` /
 *   `RewardAdActivity` / `RewardVideoAd` / `IncentiveVideo` / `AdRewardActivity` **全部 0 命中**。
 * - 但真实 manifest（`aapt2 dump xmltree`，583 个 activity 节点）仍声明
 *   `com.bilibili.adcommon.sdk.rewardvideo.view.GameAdVideoActivity` 与
 *   `...rewardvideo.RewardVideoAdListenerService` ⇒ 由**运行时装配**的广告 SDK 提供
 *   （`com.bilibili.adcommon.AdBootstrap` classes14.dex `@0x468f9f`，`installNewSDK @0x468eab`，
 *   走 `biligame.install` 插件队列与 MMA 协议 `com/bilibili/cmp`；APK 内 0 个 .apk/.jar）。
 * - 包内广告页家族实际是 `com.bilibili.ad.adview.*`（classes14 2106 处描述符），例如
 *   `AdIMaxActivity`（`smali14\...\AdIMaxActivity.smali:415` 有 `Activity.finish()`）——那是**广告落地页**，
 *   不是激励视频流，对它无差别 finish 会误伤正常业务（审计明确不建议）。
 *
 * ## 本模块的落法（与上游不同的两条，都写清楚）
 *
 * 1. **钩点**：`Activity#onCreate(Bundle)`（框架锚）**after** → 类名命中即 `finish()`。
 *    上游靠槽位解析拿到宿主类；7.4.0 该类不在 dex 里，槽位无从解析 ⇒ 只能「框架锚 + 类名匹配」，
 *    匹配面收窄到 `GameAdVideoActivity` 后缀 或 包名片段 `.rewardvideo.`（见 [isRewardAdActivity]）。
 * 2. **不做「替用户点按钮」**：上游遍历所有 TextView 逐个 `performClick()`，在不确定页面的情况下
 *    会误触任意按钮（包括「领取奖励」「下载」）；本模块只结束页面，**不代点**，行为可预期。
 *
 * ## 风险（必须让用户看见）
 *
 * 激励视频的奖励通常是**播放完成后的服务端回调**，直接 `finish()` 等于**放弃奖励**；
 * 投放侧也可能按「加载成功未播放」记账。故本项**默认关**，菜单文案里写明「放弃奖励」。
 */
internal object RewardAdPolicy {
    internal const val UPSTREAM_KEY = "skip_reward_ad"

    /** 宿主（运行时插件）里的激励视频页类名后缀。 */
    internal const val AD_CLASS_SUFFIX = "GameAdVideoActivity"

    /** 包名片段：插件的激励视频命名空间。 */
    internal const val AD_PACKAGE_HINT = ".rewardvideo."

    internal const val SIG = "roam.skip_reward_ad(Activity.onCreate rewardvideo)"
    internal const val HOST_METHOD = "onCreate"

    internal const val TITLE = "跳过激励视频"
    internal const val SUMMARY_OFF = "未启用（上游是替用户点掉页面按钮；本模块只结束激励页，默认关闭以免误伤）"
    internal const val SUMMARY_ON = "已启用：命中激励视频页即结束（**放弃该次奖励**），不代点任何按钮"

    /**
     * 类名是否属于激励视频页：`endsWith("GameAdVideoActivity")` 或包含 `.rewardvideo.`。
     * 两条都比上游的「槽位类」更保守（不会命中 `com.bilibili.ad.adview.*` 广告落地页）。
     */
    internal fun isRewardAdActivity(className: String?): Boolean {
        val name = className?.trim().orEmpty()
        if (name.isEmpty()) return false
        if (name.endsWith(AD_CLASS_SUFFIX)) return true
        return name.contains(AD_PACKAGE_HINT)
    }

    /** 是否要结束该页面：开关开 + 类名命中 + 本次实例还没处理过（防重复 finish）。 */
    internal fun shouldFinish(enabled: Boolean, className: String?, alreadyHandled: Boolean): Boolean =
        enabled && !alreadyHandled && isRewardAdActivity(className)

    /** 只记类名尾段与是否命中，不记完整类名之外的运行数据。 */
    internal fun describe(enabled: Boolean, className: String?, finished: Boolean): String {
        val tail = className?.substringAfterLast('.') ?: "none"
        return "reward_ad enabled=$enabled class=$tail finished=$finished"
    }

    internal fun summary(enabled: Boolean): String = if (enabled) SUMMARY_ON else SUMMARY_OFF
}
