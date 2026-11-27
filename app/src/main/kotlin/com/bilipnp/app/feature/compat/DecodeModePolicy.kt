package com.bilipnp.app.feature.compat

import com.bilipnp.app.core.config.Prefs

/**
 * 解码模式（上游 bili-part-fix 的 `decoder_mode` 三档）在 7.4.0 的**运行期应用半边**。
 *
 * ## 锚点：为什么不能照抄上游 profile
 *
 * 上游 `DecoderProfile.V7040300` 给的名字在本包 7.4.0 里**逐名核对不上**：
 * 它的 `protectedContentMethod = "E"` 在本包是 `transformer/d;->E(J)V`（void setter，不是判定），
 * 它的字段名 `f110922b` / `f110847i` 在本包 `transformer/d` 的字段表里不存在，
 * 它的 `playIndexGetter = "o"` 在本包是 `transformer/d;->o()P2PParams`。
 * 结论：那份 profile 来自**另一个构建**（上游作者的 7.4.0 与本包不是同一份），
 * 名字级移植会静默钩错东西 —— 本项因此改用**行为锚点**（dexsql dataset-2 = apk740 全 18 dex
 * 实证，2026-10-15，并经批次8 第七段对抗审查 D1/D2 复核修正）：
 *
 * - `Ltv/danmaku/ijk/media/player/IjkMediaPlayerItem;->setItemOptions()V`
 *   （file_id=9 = classes10.dex，`access_flags=2`（private）、973 opcodes、**零参**）——
 *   全 dex 同名方法**只有这一个**（没有上游以为的 `(IjkMediaConfigParams)V` 版本），
 *   它内部会读 `mIjkMediaConfigParams` 上的 `mEnableHwCodec` 并把手上的选项交给 IJK
 *   （`method_field_accesses` 里该字段有它 4 条访问记录）；唯一调用点是同类内的
 *   `IjkMediaPlayerItem;->access$2000`（内部类合成访问器）。
 * - `Ltv/danmaku/ijk/media/player/IjkMediaPlayerItem;->mIjkMediaConfigParams:Ltv/danmaku/ijk/media/player/IjkMediaConfigParams;`
 *   —— 该类**唯一**一个 `IjkMediaConfigParams` 类型的字段，参数对象就挂在这里。
 * - 兜底锚点 `IjkMediaPlayerItem;->setConfigParams()V`（private、22 opcodes、唯一调用点 `IjkMediaPlayerItem;->init`），
 *   在 `setItemOptions` 找不到时顶上。
 *
 * ⚠️ 一处必须纠正的旧说法：`mEnableHwCodec` **不是**"全 dex 唯一写点"。
 * `method_field_accesses` 实测它有 12 个不同宿主方法访问过
 * （`IjkMediaConfigParams.<init>`、`IjkMediaPlayerItemBuilder.<init>` ×4、`IjkUtils;->createItemParmas`、
 * `videoplayer/coreV2/transformer/b;->a`、`gifplayer/b;->d`、`playerbizcommon/features/gif/c;->i/:m`、
 * `gif/f;->s0`、`upper/module/bcut/ijk/a;->c`、`bililive/blps/core/utils/PlayerItemUtil;->a/:b`），
 * 而且那张表**不区分读与写**，本来就不能用来证明"唯一写点"。
 * 选 `setItemOptions` 的理由不是"唯一写点"，而是：它是**下发前最后一站**里能读到该字段的方法。
 *
 * ## 与 [DecodePolicy] 的分工（如实划界）
 *
 * `DecodePolicy` 是 Smart Auto 的**完整决策引擎**（27 个 JVM 单测），但它每条分支都要流元数据
 * （codec / 尺寸 / 帧率 / DRM / HDR）。7.4.0 的 `transformer.d` 字段名与上游对不上、
 * 元数据提取**尚未移植**，所以本 Policy 只做能证明的那部分：
 *
 * - `AUTO`：**一个字段都不动**。引擎在缺元数据时本来就回宿主（`STREAM_UNKNOWN`），
 *   所以"Auto = 让宿主自己决定"不是偷懒，而是与引擎一致的 fail-open。
 * - `V3_HW` / `SOFTWARE`：用户在设置里**显式**选的档位，只改写 `mEnableHwCodec` 这一个布尔。
 *   软解档会在保护流（Widevine）上强制走软解 —— 这是用户显式选择的结果，KDoc 如实写明。
 *
 * 本项**不**碰 `mDoblyCheckMediaCodec`：实测它唯一的读取者是
 * `IjkMediaPlayerItem;->isEac3HwRender`，是 **EAC3/Dolby 音频硬渲染检查**，
 * 不是"特殊内容总闸门"，把它当闸门用属于过度解读。
 *
 * ## 存储契约（与上游不同，必须说清楚）
 *
 * 档位存在**本模块自己的** SP 里（`Prefs.SP_NAME = "bilipnp"`，key `decoder_mode`）。
 * 上游那份 `bili_part_fix.xml` / `decoder_mode` **不会被读取**，因此从上游迁移过来的用户
 * 设置不会自动继承 —— 这是刻意的：本模块不去读别的模块的私有 SP。
 */
object DecodeModePolicy {

    /** CompatFeature 的站点号 0（原先是"仅登记不装钩"的占位，本项把它变成真钩子）。 */
    const val SITE = 0

    const val MEDIA_ITEM_CLASS = "tv.danmaku.ijk.media.player.IjkMediaPlayerItem"
    const val PARAMS_CLASS = "tv.danmaku.ijk.media.player.IjkMediaConfigParams"

    /** 主锚点：零参、private、973 opcodes（见文件头）。 */
    const val METHOD_SET_ITEM_OPTIONS = "setItemOptions"

    /** 兜底锚点：零参、private、22 opcodes，唯一调用点 `IjkMediaPlayerItem;->init`。 */
    const val METHOD_SET_CONFIG_PARAMS = "setConfigParams"

    /** 参数对象在 item 上的挂点：该类唯一一个 `IjkMediaConfigParams` 字段。 */
    const val FIELD_CONFIG_PARAMS = "mIjkMediaConfigParams"

    /** 硬解总开关。注意：有 12 个宿主方法访问过它，不构成"唯一写点"。 */
    const val FIELD_ENABLE_HW_CODEC = "mEnableHwCodec"

    const val SIG = "DecodeMode(IjkMediaPlayerItem.setItemOptions)"
    const val SIG_FALLBACK = "DecodeMode(IjkMediaPlayerItem.setConfigParams)"

    const val DEFAULT_MODE = "auto"

    const val TITLE = "解码模式"

    const val SUMMARY =
        "Auto 完全跟随宿主（一个字段都不动）；V3 硬解 / 软解按档位改写 IJK 的 mEnableHwCodec"

    /** 从本模块自己的 SP 读当前档位（JVM 单测里 sp 为空 → 回 [DEFAULT_MODE]）。 */
    fun currentMode(): DecodePolicy.CodecMode =
        DecodePolicy.CodecMode.fromStoredValue(Prefs.string(Prefs.K_DECODER_MODE, DEFAULT_MODE))

    /**
     * 是否需要在 [FIELD_ENABLE_HW_CODEC] 上做决定。
     *
     * - `AUTO` → null（一个字段都不动）
     * - `V3_HW` → true（显式硬解）
     * - `SOFTWARE` → false（显式软解）
     */
    fun desiredHardware(mode: DecodePolicy.CodecMode): Boolean? = when (mode) {
        DecodePolicy.CodecMode.AUTO -> null
        DecodePolicy.CodecMode.V3_HW -> true
        DecodePolicy.CodecMode.SOFTWARE -> false
    }

    /** 同一个值的可读写法（日志用）：true→"on"、false→"off"、null→"不动"。 */
    fun describeTarget(target: Boolean?): String = when (target) {
        true -> "on"
        false -> "off"
        null -> "不动"
    }

    /** AUTO 档要真正生效必须等流元数据提取移植；单测与日志用这个口径说话。 */
    fun requiresStreamMetadata(mode: DecodePolicy.CodecMode): Boolean =
        mode == DecodePolicy.CodecMode.AUTO

    /** 设置页摘要用的一行话。 */
    fun describe(mode: DecodePolicy.CodecMode): String = when (desiredHardware(mode)) {
        true -> "当前：强制硬解（V3）"
        false -> "当前：强制软解"
        null -> "当前：Auto 跟随宿主（一个字段都不动）"
    }
}
