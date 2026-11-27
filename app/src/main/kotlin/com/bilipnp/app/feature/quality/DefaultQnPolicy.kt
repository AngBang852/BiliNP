package com.bilipnp.app.feature.quality

import com.bilipnp.app.core.config.Prefs

/**
 * 批次18 · 「半屏清晰度 / Wi-Fi 网络视频全屏清晰度 / 移动网络视频全屏清晰度」三项的纯决策。
 *
 * 上游出处 `patches\VideoQualityPatch.java`：
 * ```
 * halfScreenQuality()       = Integer.parseInt(Settings.HalfScreenQuality.get())
 * fullScreenQuality()       = Integer.parseInt(Settings.FullScreenQuality.get())
 * mobileFullScreenQuality() = Integer.parseInt(Settings.MobileFullScreenQuality.get())
 * getMatchedHalfScreenQuality() = half == 1 ? defaultQn() : half        // 「1」= 跟随全屏
 * @Keep getMatchedFullScreenQuality() = KtUtils.isWifiConnected() ? fullScreenQuality() : mobileFullScreenQuality()
 * ```
 * 生效处是上游 patcher 塞进宿主起播路径的 `unlockLimit(...)`（按半屏/全屏分别取档）。
 *
 * ## 7.4.0 实测差异（本模块为什么只能做到「半装」）
 * - `dxq.py method 'Lcom/bapis/bilibili/app/playurl/v1/PlayViewReq;'`：只有
 *   `setQn/setFnval/setFnver/setFourk/setDownload/setForceHost/setPreferCodecType/...`，
 *   **没有任何屏幕状态字段** ⇒ 本模块在**请求层无法区分半屏 / 全屏**，上游「宿主按半屏/全屏
 *   分别取值」的编译期注入无可复刻的运行期落点。
 * - `dxq.py str "player_default_qn_metered"` → 1 hit（classes10.dex）：说明宿主自己是按网络
 *   分别管默认清晰度的，但那是宿主私有 SP 键，本模块不改宿主内部存储，只走请求侧。
 * - `str "ijkplayer.quality"` / `"quality_half"` / `"quality_screen"` / `"pref_screen"` 全 0 hit
 *   ⇒ 没有可写的宿主半屏画质键。
 *
 * ## 本模块口径（如实半装，写入 README「半装」清单）
 * 1. **全屏档按当前网络生效**（Wi-Fi 档 / 移动网络档），与上游 `getMatchedFullScreenQuality()` 同义；
 * 2. **半屏档只作为「全屏档关闭时的默认」**；值为 `"1"`（跟随全屏）时按上游语义 = 不额外介入（用全屏档）；
 * 3. **只提升不降低**：仅当请求里的 qn 低于目标档时改写（`shouldRaise`），避免把用户手动降档顶回去；
 * 4. 用户本次会话在画质面板选过档（`QualityFeature.desired >= PREMIUM_MIN`）时走既有的会员档路径，
 *    本策略完全不介入。
 */
internal object DefaultQnPolicy {

    /** 关闭 / 默认（= 不介入，用宿主原值）。上游 label 是「默认」。 */
    const val OFF = "0"

    /** 仅半屏项：跟随全屏档（对齐上游 `half == 1 ? defaultQn() : half`）。 */
    const val FOLLOW_FULL = "1"

    /**
     * 档位值（**全屏列表，13 项**）——逐字对齐上游
     * `_upstream/settings-xml/arrays.xml:18-32` 的 `biliroaming_full_screen_quality_values`。
     *
     * ★ 2026-10-30 用户：「几个清晰度选项里的选项数量不全」。旧列表只有 10 项
     * （0/1/16/32/64/74/80/112/116/120），缺 **127 8K、126 杜比视界、125 HDR、6 240P**，
     * 而且把「跟随全屏」错误地塞进了全屏档（上游只有半屏档有 `1`）。
     */
    val FULL_VALUES: Array<CharSequence> = listOf(
        OFF, "127", "126", "125", "120", "116", "112", "80", "74", "64", "32", "16", "6",
    ).toTypedArray()

    /** 全屏档中文标签（对齐上游 `:3-17` 的 entries，逐字）。 */
    val FULL_LABELS: Array<CharSequence> = listOf(
        "默认", "8K 超高清", "杜比视界", "HDR 真彩", "4K 超清", "1080P 60帧", "1080P 高码率",
        "1080P 高清", "720P 60帧", "720P 高清", "480P 清晰", "360P 流畅", "240P 极速",
    ).toTypedArray()

    /** 半屏档值（**14 项** = 全屏 13 项 + 第 2 位的「跟随全屏清晰度」`1`）。 */
    val HALF_VALUES: Array<CharSequence> = listOf(
        OFF, FOLLOW_FULL,
        "127", "126", "125", "120", "116", "112", "80", "74", "64", "32", "16", "6",
    ).toTypedArray()

    /** 半屏档中文标签（对齐上游 `:33-48`）。 */
    val HALF_LABELS: Array<CharSequence> = listOf(
        "默认", "跟随全屏清晰度", "8K 超高清", "杜比视界", "HDR 真彩", "4K 超清", "1080P 60帧",
        "1080P 高码率", "1080P 高清", "720P 60帧", "720P 高清", "480P 清晰", "360P 流畅", "240P 极速",
    ).toTypedArray()

    /**
     * 小窗档：与半屏同一套（含「跟随全屏清晰度」）。
     *
     * 小窗是本模块额外项（上游没有），用户 2026-10-30 要求它与「跟随全屏」一起存在
     * ⇒ 复用半屏列表；`1` 的语义在 [resolve] 里是「全屏档没配就不介入」。
     */
    val MINI_VALUES: Array<CharSequence> get() = HALF_VALUES
    val MINI_LABELS: Array<CharSequence> get() = HALF_LABELS

    /**
     * 上游 `Constants.MAX_FNVAL = 16|64|128|256|512|1024|2048`。
     *
     * 8K(127)/杜比视界(126)/HDR(125)/4K(120) 这几档**不是只改 qn 就能拿到**：
     * 请求的 `fnval` 必须带对应位（64=HDR、128=4K、256/512=杜比、1024=8K），
     * 上游 `VideoQualityPatch.unlockLimit` 就是在质量不为 0 时把 fnval 拉满 + `fourk=true`。
     * 本模块 7.4.0 上 `getFnval` 不可用，但 `Builder.setFnval` 在（protobuf），走 [fnvalFor] 改写入参。
     */
    const val MAX_FNVAL = 16 or 64 or 128 or 256 or 512 or 1024 or 2048

    /** 需要 fnval 位的档位下限（HDR 125 起；4K 120 另有 `fourk=true`，由 [needsFourk] 管）。 */
    const val FNVAL_MIN = 125

    /** 需要 `fourk=true` 的档位下限（对齐上游 `Constants`/`QualityFeature.FOURK_MIN`）。 */
    const val FOURK_MIN = 120

    /** 该档位是否需要拉满 fnval（HDR / 杜比视界 / 8K）。 */
    fun needsFnval(target: Int?): Boolean = target != null && target >= FNVAL_MIN

    /** 该档位是否需要 `fourk=true`（4K 及以上）。 */
    fun needsFourk(target: Int?): Boolean = target != null && target >= FOURK_MIN

    /** 把已有的 fnval 与 [MAX_FNVAL] 合并（幂等；已有位不丢）。 */
    fun fnvalFor(current: Int, target: Int?): Int =
        if (needsFnval(target)) current or MAX_FNVAL else current

    /** 本策略覆盖的四个键（测试用）。 */
    val KEYS = listOf(
        Prefs.K_ROAM_QN_HALF,
        Prefs.K_ROAM_QN_FULL_WIFI,
        Prefs.K_ROAM_QN_FULL_MOBILE,
        Prefs.K_ROAM_QN_MINI,
    )

    /** 是否是「跟随全屏」。 */
    fun isFollow(raw: String?): Boolean = raw?.trim() == FOLLOW_FULL

    /** 解析出正数档位；关闭 / 跟随 / 非法一律 0。 */
    fun qnOf(raw: String?): Int = raw?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: 0

    /** 四项里是否至少有一项是「开着」的（用于 HookRegistry 的 armed 判定）。 */
    fun isConfigured(half: String?, wifi: String?, mobile: String?, mini: String? = null): Boolean =
        isFollow(half) || qnOf(half) > 0 || qnOf(wifi) > 0 || qnOf(mobile) > 0 || qnOf(mini) > 0

    /**
     * 当前请求应被提升到哪一档；`null` = 不介入。
     *
     * 优先级（2026-10-30 加小窗档后）：
     * 全屏档（按网络）→ 半屏档（跟随全屏时跳过）→ **小窗档（兜底）**。
     *
     * ★ 小窗档的 `1`（跟随全屏清晰度）语义：跟随全屏档 —— 全屏档没配就是「不介入」，
     *   绝不能让 `1` 掉进 [qnOf] 当成 qn=1 去改写请求。
     *
     * @param isWifi `true` Wi-Fi / `false` 移动网络 / `null` 取不到（按移动网络，与上游
     *   `isWifiConnected()` 失败即 false 一致）
     * @param mini 小窗清晰度；只在上面两档都没配时生效（7.4.0 请求层拿不到小窗状态）
     */
    fun resolve(
        half: String?, wifi: String?, mobile: String?, isWifi: Boolean?, mini: String? = null,
    ): Int? {
        // ★ 全屏档若被存成 `1`（旧版把「跟随全屏」塞进过全屏列表，或手工导入配置），
        //   必须当成「没配」而不是 qn=1 —— 否则会去请求 1 这一档，服务端直接拒。
        val fullRaw = if (isWifi == true) wifi else mobile
        val full = if (isFollow(fullRaw)) 0 else qnOf(fullRaw)
        if (full > 0) return full
        if (isFollow(half)) return null
        val h = qnOf(half)
        if (h > 0) return h
        // 小窗的「跟随全屏」= 听全屏档的（上面已经处理过全屏档），此处不介入。
        if (isFollow(mini)) return null
        val m = qnOf(mini)
        return if (m > 0) m else null
    }

    /**
     * 是否应当改写：只提升（`current < target`），且用户本次会话没在画质面板手选过档。
     * `current < 0`（拿不到入参）时不介入。
     */
    fun shouldRaise(currentQn: Int, target: Int?, userPicked: Boolean): Boolean =
        target != null && !userPicked && currentQn >= 0 && currentQn < target

    /**
     * 默认清晰度此刻**还该不该介入**。
     *
     * ★ 2026-10-30 用户：「选择了画质并没有生效」。
     *   批次18 的默认档是「只提升不降低」，但它把 `userPicked` 硬写成 false ——
     *   用户在面板手动降档（1080P→360P）后，下一次请求又被默认档顶回去。
     *   上游 `getMatchedHalfScreenQuality()` 只在**起播**时用默认档，用户手选之后就不再介入；
     *   这里把这个语义收敛成一个纯函数，`QualityFeature` 三处（setQn / setFourk / setFnval）共用。
     *
     * @param switchEnabled 功能总闸（master）
     * @param userPicked 本次会话用户在画质面板选过任何档（含「自动」）
     * @param target [resolve] 算出的默认档（null = 没配）
     */
    fun defaultShouldApply(switchEnabled: Boolean, userPicked: Boolean, target: Int?): Int? =
        if (switchEnabled && !userPicked) target else null

    /** 单值描述（菜单小字用）。`0` = 默认（不介入）。 */
    fun describeRaw(raw: String?): String {
        val v = raw?.trim().orEmpty()
        return when {
            v.isEmpty() || v == OFF -> "默认"
            isFollow(v) -> "跟随全屏清晰度"
            else -> labelOf(v)
        }
    }

    /** 值 → 中文档位名（全屏列表优先，其次半屏；找不到就退回 `qn=值`）。 */
    fun labelOf(value: String): String {
        val i = FULL_VALUES.indexOf(value)
        if (i >= 0) return FULL_LABELS[i].toString()
        val j = HALF_VALUES.indexOf(value)
        if (j >= 0) return HALF_LABELS[j].toString()
        return "qn=$value"
    }

    /** 三项合并描述。 */
    fun describe(half: String?, wifi: String?, mobile: String?): String =
        "半屏=" + describeRaw(half) + " Wi-Fi=" + describeRaw(wifi) + " 移动=" + describeRaw(mobile)

    /** 版本差异说明（测试守护关键词）。 */
    fun versionNote(): String =
        "7.4.0 的 PlayViewReq 没有屏幕状态字段，半屏/全屏在请求层不可分；" +
            "宿主只有 player_default_qn_metered 这个私有默认清晰度键（本模块不写宿主 SP）⇒ " +
            "全屏档按网络生效、半屏档仅作全屏关闭时的默认（只提升不降低），如实记为半装。"
}
