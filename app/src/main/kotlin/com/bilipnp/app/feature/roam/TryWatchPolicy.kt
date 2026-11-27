package com.bilipnp.app.feature.roam

/**
 * 「禁用免费试看大会员清晰度」（上游 `disable_try_watch_vip_quality`，版本 7480200+）。
 *
 * ## 上游语义（`biliroaming\C0161h6.java` 的 `n()`，L700-718）
 * 开关打开时，用槽位表取出一个类 + 一个方法名，挂上一个**恒返回 `Boolean.FALSE`** 的替换器
 * （`C0549z0(11)`，见 `biliroaming\C0549z0.java:69-75`）。上游没有第二处实现，也没有任何字符串锚点
 * ——它替换的就是「这次播放算不算高清试看」这一类判定。
 *
 * ## 7.4.0 实证（本模块据此换锚）
 * - 试看数据的载体是 **未混淆的 protobuf**：`com.bapis.bilibili.pgc.gateway.player.v2.HighDefinitionTrialInfo`
 *   （classes13.dex），字段来自 `ViewInfo.HIGH_DEFINITION_TRIAL_INFO_FIELD_NUMBER = 0xa`。
 * - 唯一的业务读取点：`D:\bilinp_tmp\smali15\com\bilibili\bangumi\player\resolver\j$a.smali`
 *   （`a(HighDefinitionTrialInfo)`，171 行）依次读 `getTrialAble()` / `getRemainingTimes()` /
 *   `getStart()` / `getTimeLength()` / `getStartToast()` / `getEndToast()` / `getReport()` /
 *   `getQualityOpenTipBtn()` / `getNoLongerTrialBtn()`；另有 `player\resolver\z$a.smali` 从 ViewInfo 取该对象。
 * - ⇒ **`HighDefinitionTrialInfo#getTrialAble()Z` 就是上游那个判定的 7.4.0 等价物**：
 *   返回 false 时播放器不再把这档清晰度当作「可试看」，于是不会进试看倒计时。
 *
 * ## 与上游的差异（有意偏离）
 * 上游是把「是否试看」整条判定替换成 false；本模块只改 `getTrialAble()` 这一个 getter，
 * 其余字段（时长、提示文案按钮）保持宿主原样 —— 好处是不动播放器其它分支，
 * 坏处是宿主若在某处直接读 ViewInfo 而不经该 getter，本模块拦不到（已在审计文档记为诚实边界）。
 *
 * 纯逻辑层：不依赖 Android，JVM 单测直接跑 [TryWatchPolicy]。
 */
internal object TryWatchPolicy {
    /** 7.4.0 未混淆的 protobuf 类（classes13.dex）。 */
    internal const val HOST_TRIAL_INFO = "com.bapis.bilibili.pgc.gateway.player.v2.HighDefinitionTrialInfo"

    /** 唯一的判定 getter（`j$a.smali` 的第一个读取点）。 */
    internal const val HOST_TRIAL_ABLE_METHOD = "getTrialAble"

    /** 上游该项的开关键（本模块 Prefs 同名：`roam.disable_try_watch_vip`）。 */
    internal const val UPSTREAM_KEY = "disable_try_watch_vip_quality"

    /**
     * 试看是否仍然可用。
     *
     * 开关关 → 原样放行宿主的值；开关开 → 一律 false（这正是上游 `C0549z0(11)` 的行为）。
     * 刻意**不伪造会员身份**：只是让「可试看」变成 false，播放器会走它自己的会员提示分支。
     */
    internal fun trialAble(switchOn: Boolean, hostTrialAble: Boolean): Boolean =
        if (switchOn) false else hostTrialAble

    internal fun describe(switchOn: Boolean, hostTrialAble: Boolean): String =
        "trial switch=${if (switchOn) "on" else "off"} host=$hostTrialAble -> ${trialAble(switchOn, hostTrialAble)}"
}
