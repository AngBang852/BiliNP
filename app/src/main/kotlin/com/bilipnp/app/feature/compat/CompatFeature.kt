package com.bilipnp.app.feature.compat

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import io.github.libxposed.api.XposedInterface

/**
 * 兼容修复（源自 上游 语义，独立重写）。
 *
 * 已落地：
 * - [DecodePolicy] Smart Auto 解码策略**纯决策引擎**（27 个 JVM 单测全绿，
 *   语义逐条对齐上游 `DecoderPolicyTest.java` 的 20 个用例）；
 * - site9 resume 中枢（上游 ActivityResumeCoordinator+RetryScheduler 合并移植）；
 * - site1 新式动态详情页评论修复（上游 DynamicCommentFix 语义；7.4.0 锚点
 *   classes18 全量实测 2026-10-14）。
 *
 * 批次2 全部 8 项已落地（site1 动态评论/site2 图文评论/site3 EVA3(:web)/
 * site4 小站图文/site5 合集分P/site6 稍后再看/site7 升级错误兜底/site8 充电入口横幅）。
 * site9 为 resume 中枢；site0 解码模式的运行期半边已落地
 * （`IjkMediaPlayerItem#setItemOptions()V` **前置**改写 `mEnableHwCodec`，零参 private，
 * 锚点 2026-10-15 实证并经第七段对抗审查 D1/D2 修正；`AUTO` 档要接管必须等流元数据提取，
 * 见 [DecodeModePolicy]）。
 *
 * 解码模式存在**本模块自己的** SP（`Prefs.SP_NAME = "bilipnp"`）key `decoder_mode`
 * （auto / v3_hw / software，非法值回退 auto）。上游那份 `bili_part_fix.xml` 不会被读取，
 * 所以从上游迁移来的设置不会继承 —— 刻意为之，理由见 [DecodeModePolicy] 文件头。
 */
object CompatFeature {

    private const val F = HookRegistry.FEATURE_COMPAT

    fun enabled(): Boolean = Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_FEAT_COMPAT)

    /** 仅由 9.21.0 主进程调用，不连带安装其他兼容修复。 */
    fun installDecoder921(xp: XposedInterface, cl: ClassLoader) = DecodeMode921.install(xp, cl)

    // 2026-12-13：完整路径的 `install(proc)` 已随「只适配 9.21」删除。
    // 它调用的 DecodeModeFeature / PartFixResumeHub / DynamicCommentFix / PlayerUniteFix /
    // PreviewNotice / Eva3ArticleFix 在 9.21 entryOnly 面都不装；源码仍在，
    // 以后放开对应功能时从这些类重新接线。原件见 docs/回退/20261213-只适配9.21/。
}
