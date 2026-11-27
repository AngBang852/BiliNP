package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/**
 * 「开启会员音频」（杜比 + Hi-Res）—— 与「开启会员画质」同一套思路，作用在**音频**侧。
 *
 * ## 用户诉求（2026-10-30）
 *
 * 「杜比音效启用不了？……如果没有实现的话能不能和会员画质一样加个选项开关实现会员音频」
 * 「会员音频还有 Hi-Res」
 *
 * ## 两种会员音频在 7.4.0 上**判据不同**（dexsql 直读 18 dex 实证）
 *
 * | | 杜比（Dolby） | Hi-Res（LossLess） |
 * |---|---|---|
 * | 音频流本体 | `VideoInfo.getDolby() → DolbyItem{type, audio: List<DashItem>}` | `VideoInfo.getLossLessItem() → LossLessItem{audio: DashItem, isLosslessAudio, needVip}` |
 * | 是否有 needVip | **没有**（`DashItem` 只有 id/baseUrl/backupUrl/bandwidth/codecid/frameRate/md5/size/widevinePssh） | **有**（`setNeedVip(Z)`，与视频流同款） |
 * | 卡在哪 | `PlayArcConf.dolbyConf → ArcConf{isSupport, disabled}` + `PlayAbilityConf.dolbyConf → CloudConf{show}` | `LossLessItem.needVip` |
 * | 本模块做法 | 只放开能力位（**不伪造 URL**） | **直接把 needVip 置 false**（和视频流一样有效） |
 *
 * ⇒ Hi-Res 能真正「标记免费」；杜比只能让客户端**愿意显示并可选**，能不能出声取决于
 * 服务端有没有下发带 URL 的音轨、以及设备是否支持杜比解码（原生 `enableDolbyHDR`）。
 *
 * ## 消费方（dexsql `method_calls`）
 *
 * - `lib/media/resolver/resolve/implment/f#e`：读 `getDolby()` / `getLossLessItem()`
 * - `tv/danmaku/video/resolver/a#c`：读 `hasDolby()` / `getDolby()`
 * - `cheese/playerv2/resolver/PUGVDefaultResolver#fromPlayViewReply`：读 `getDolby()/getAudioList()`
 *
 * ## 已知边界（诚实登记）
 *
 * - 杜比的 `DolbyItem.Type` 枚举值没有语义名字可读（只有 `forNumber`/`values`），
 *   所以**不按 type 过滤**，一律认为「有 audio 列表就是杜比」。
 * - 设备不支持杜比解码时，能力位放开也没声音；本模块不 hook 原生解码器。
 * - Hi-Res 需要 `AudioEffect`/系统采样率支持，本模块只管放开 `needVip`，不管设备侧。
 */
internal object MemberAudioPolicy {

    internal const val TITLE = "开启会员音频"

    internal const val KEY = Prefs.K_ROAM_MEMBER_AUDIO


    internal const val METHOD_GET_DOLBY_CONF = "getDolbyConf"
    internal const val METHOD_SET_IS_SUPPORT = "setIsSupport"
    internal const val METHOD_SET_DISABLED = "setDisabled"


    /**
     * 「需要大会员」提示的真正开关（dexsql 实证）。
     *
     * `com.bilibili.playerbizcommon.features.audio.impl.j#f(MediaResource)V` 的字节码：
     * ```
     * enh = F(resource, I(resource))            // l = type1/2（杜比）, m = type3（Hi-Res）
     * if (enh == null)                → 回调 h（不可用）
     * if (enh.b == null || empty)     → k = false
     * if (enh.c /*needVip*/ && !BiliAccountInfo.getVipInfo().isEffectiveVip())
     *                                 → 回调 i（弹「需要大会员」）   ← 卡在这里
     * else                            → 回调 g(enh)（可用）
     * ```
     *
     * ⇒ 只要把 `AudioEnhancementResource.c` 置 false（或让 `isEffectiveVip()` 读到 true），
     *   那个提示就不会出现，档位直接变成可点。
     */
    internal const val AUDIO_SVC = "com.bilibili.playerbizcommon.features.audio.impl.j"
    internal const val MEDIA_RESOURCE = "com.bilibili.lib.media.resource.MediaResource"
    internal const val AUDIO_ENH_RES = "com.bilibili.lib.media.resource.AudioEnhancementResource"
    internal const val ENH_FIELD_NEED_VIP = "c"

    internal const val SIG_AUDIO_ENH = "roam.member_audio(AudioEnhancementResource.c=false)"
    internal const val SIG_AUDIO_ASSEMBLE = "roam.member_audio(audio.j#f VipWindow)"
    internal const val SIG_CLICK_DIAG = "roam.member_audio(audio.j#V1 read-only click diag)"

    /**
     * 该能力位是否应当被改成「支持且未禁用」。
     *
     * @param switchOn 用户开了「开启会员音频」
     * @param isSupport 服务端/设备给出的原值
     * @param disabled 原值
     */
    internal fun shouldEnable(switchOn: Boolean, isSupport: Boolean, disabled: Boolean): Boolean =
        switchOn && (!isSupport || disabled)

    /** Hi-Res：该条无损音频是否应当被标记成免费（有音频本体 + needVip 为真）。 */
    internal fun shouldFreeHiRes(switchOn: Boolean, hasAudio: Boolean, needVip: Boolean): Boolean =
        switchOn && hasAudio && needVip

    /**
     * 音频增强资源（杜比 / Hi-Res）是否应当被当成「不需要大会员」。
     *
     * 对应 `AudioEnhancementResource.c`（needVip）。置 false 后
     * `audio.impl.j#f` 不会再回调 `i`（弹「需要大会员」），而是直接回调 `g`（可用）。
     */
    internal fun shouldClearEnhNeedVip(switchOn: Boolean, needVip: Boolean): Boolean =
        switchOn && needVip

    /**
     * 这次点击音轨图标是否值得真的执行 `audio.impl.j#V1`。
     *
     * ★ 2026-10-31 真机日志实证：`l={type=2 needVip=false streams=0}` ——
     *   服务端**下发了** `DolbyItem`（所以 `l` 非空、type=2、`w0`=true），
     *   但 `getAudioList()` 是空的（`streams=0`）。此时 `V1` 会：
     *   ① `U(type)` 把 `operating`（字段 `f`）置成 type ⇒ 此后点不动；
     *   ② `d.append(type, true)` 把图标标成「已开启」⇒ 明明没声；
     *   ③ 真正的切流 `u.q0(enh.b.get(0))` 因空列表被跳过。
     *   ⇒ 收益为零、副作用一堆。所以空流时**不执行** `V1`。
     *
     * @param streams `AudioEnhancementResource.b` 的条数；`-1` = 探测失败（保守放行）
     */
    internal fun shouldAttemptSwitch(switchOn: Boolean, streams: Int): Boolean =
        switchOn && streams != 0

    /** 一行摘要（菜单行 / 日志）。 */
    internal fun describe(
        switchOn: Boolean,
        enabledConf: Int,
        dolbyStreams: Int,
        hiResFreed: Int,
    ): String = when {
        !switchOn -> "未启用"
        enabledConf == 0 && hiResFreed == 0 -> "已启用：本次响应没有可放开的会员音频能力位"
        else -> "已启用：放开 $enabledConf 处杜比能力位 / 服务端下发 $dolbyStreams 条杜比音轨 / Hi-Res 放开 $hiResFreed 条"
    }

    /** 版本差异说明（测试守护关键词）。 */
    internal fun versionNote(): String =
        "杜比的 DashItem 没有 needVip（dexsql 实证），只能放开 ArcConf/CloudConf 能力位且不伪造 URL；" +
            "Hi-Res 的 LossLessItem 有 setNeedVip，与视频流一样直接置 false；" +
            "「需要大会员」提示来自 AudioEnhancementResource.c（audio.impl.j#f 里的 isEffectiveVip 判定），" +
            "已一并清掉；设备不支持杜比解码（原生 enableDolbyHDR）时仍播不了。"
}
