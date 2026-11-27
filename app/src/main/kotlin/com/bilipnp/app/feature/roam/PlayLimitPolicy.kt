package com.bilipnp.app.feature.roam

/**
 * 批次8 第八段 · A 区「解除播放限制」的**纯逻辑半边**（site55，装钩见 [PlayLimitFeature]）。
 *
 * ## 上游语义与 7.4.0 的对应关系
 *
 * 上游 BiliRoaming 这一项改的是 **playurl 响应里的 `rights` 位**（后台播放 / 小窗 / 投屏 / 听视频）。
 * 清单里此前把它判成「⬜ 不做（依赖解析服务器）」——**那个理由是错的**：上游的 rights 之所以要服务器，
 * 是因为它整条播放地址都来自自建服务器；而「把宿主自己拿回来的响应里的权限位置位」这件事
 * **完全发生在客户端**，一个网络请求都不用发。
 *
 * ## 7.4.0 锚点（dexsql dataset-2 = apk740 全 18 dex 实证）
 *
 * - `com.bapis.bilibili.app.playurl.v1.PlayViewReply#getPlayConf()` → `PlayAbilityConf`
 *   （PGC / cheese 的同名 `PlayViewReply` 也有 `getPlayConf()`，所以本实现**不绑定具体包名**，
 *   一律走反射按名字取，见 [PlayLimitFeature]）。
 * - `PlayAbilityConf` 有 30 个 `*Conf` 子能力字段，每个都是 `CloudConf`；
 *   本项只动其中四项（上游那一项覆盖的范围）：
 *   `getBackgroundPlayConf()` / `getCastConf()` / `getSmallWindowConf()` / `getLockScreenConf()`
 *   —— 四个 getter 均实测存在（各 5 opcodes，public）。
 * - `CloudConf` 的字段：`show_:Z`、`confType_:I`、`confValue_:ConfValue`、`fieldValue_:FieldValue`；
 *   `getShow()Z` 是 **public**（2 opcodes），但 `setShow(Z)V` 实测是 **private**（access_flags=2）
 *   ⇒ 本实现不调 setter，直接写字段 `show_`（`CompatReflect.setBooleanField`）。
 *
 * ## 划界
 *
 * - 只做「宿主说不给 → 放开」，**不剥夺**宿主已允许的能力（已经是 true 的不动）。
 * - 不伪造会员身份、不碰 `isVip` 类字段：只动 `show_`。
 * - **builder 往返**（`toBuilder()` → 改 → `build()`）而不是原地写字段：javalite 对未设置字段返回
 *   进程级共享默认实例，原地写会跨视频泄漏（对抗审查 E1）。改不动就原样返回，绝不半改。
 */
internal object PlayLimitPolicy {

    const val SITE = 55

    const val TITLE = "解除播放限制"

    const val SUMMARY = "把 playurl 响应里「后台播放 / 投屏 / 小窗 / 锁屏听视频」四项能力的 show 位置为 true（不需要解析服务器）"

    const val SIG_UGC = "roam.unlock_play_limit(PlayURLMoss.playView)"

    const val SIG_PGC = "roam.unlock_play_limit.pgc(PlayURLMoss.playView)"

    /** 响应对象上取子能力容器的 getter 名。 */
    const val METHOD_GET_PLAY_CONF = "getPlayConf"

    /** 响应对象上写回子能力容器的 setter 名（builder 往返用）。 */
    const val METHOD_SET_PLAY_CONF = "setPlayConf"

    /** javalite 的 builder 往返三件套（消息 → builder → 改 → build 出新消息）。 */
    const val METHOD_TO_BUILDER = "toBuilder"
    const val METHOD_BUILD = "build"

    /** `CloudConf` 的布尔字段名（javalite 生成的字段名带下划线）。 */
    const val FIELD_SHOW = "show_"

    /** `CloudConf` 的 public getter 名（用于先读后写，避免无谓写字段）。 */
    const val METHOD_GET_SHOW = "getShow"

    /**
     * 本项覆盖的四项子能力 getter（顺序 = 菜单里展示的顺序）。
     *
     * 只挑上游那一项明确点名的四项；`PlayAbilityConf` 另外 26 个子能力（点赞/投币/清晰度/字幕…）
     * **一律不碰** —— 那些不属于「播放限制」，动了会改变正常 UI 行为。
     */
    val CONF_GETTERS: List<String> = listOf(
        "getBackgroundPlayConf",
        "getCastConf",
        "getSmallWindowConf",
        "getLockScreenConf",
    )

    /** 与 [CONF_GETTERS] 一一对应的中文名（日志/摘要用）。 */
    val CONF_LABELS: List<String> = listOf("后台播放", "投屏", "小窗播放", "锁屏听视频")

    /**
     * 是否要把这一项从「宿主不给」改成「给」。
     *
     * 宿主已经给了（[hostShow] 为 true）就返回 false —— 保持「不剥夺宿主能力」的口径，
     * 也让「值没变就不写字段」这件事在纯逻辑层就能测。
     *
     * 注意：`enabled` 参数在生产路径上由调用点门控（`PlayLimitFeature.enabled()`）后恒传 `true`，
     * 这里保留它只为让「关着时不动任何东西」这条口径可单测（对抗审查 E7 的说明项，不是缺陷）。
     */
    fun shouldUnlock(enabled: Boolean, hostShow: Boolean): Boolean = enabled && !hostShow

    /**
     * `getBackgroundPlayConf` → `setBackgroundPlayConf`。
     *
     * 注意：这里刻意**不用** `sub.setShow(true)` —— dexsql 实测 `CloudConf#setShow(Z)V` 是 private，
     * 且即使可调也只能改到「手上这个实例」，而 javalite 对**未设置**的字段返回的是**进程级共享的
     * 默认实例**（`XxxConf.getDefaultInstance()`）。往共享默认实例上写字段会把状态泄漏给别的视频
     * （对抗审查 E1）⇒ 一律走 builder 往返，改的是新造出来的对象。
     */
    fun setterOf(getter: String): String? =
        if (getter.startsWith("get") && getter.length > 3) "set" + getter.substring(3) else null

    /** 摘要：关着 / 开着（四项全部尝试放开）。 */
    fun describe(enabled: Boolean): String =
        if (enabled) {
            "已开启：命中 playurl 响应后把 ${CONF_LABELS.joinToString(" / ")} 的 show 位置为 true"
        } else {
            "已关闭：playurl 响应里的播放权限位原样返回"
        }

    /** 供菜单/日志引用的一行能力清单。 */
    fun confSummary(): String = CONF_LABELS.joinToString(" / ")
}
