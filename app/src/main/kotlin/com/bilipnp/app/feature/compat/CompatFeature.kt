package com.bilipnp.app.feature.compat

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.framework.ProcessPolicy
import io.github.libxposed.api.XposedInterface

/**
 * 兼容修复（源自 bili-part-fix 语义，独立重写）。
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

    fun install(xp: XposedInterface, cl: ClassLoader, proc: ProcessPolicy.Proc) {
        when (proc) {
            ProcessPolicy.Proc.MAIN -> {
                // site 0：解码模式运行期半边 —— 在 IjkMediaPlayerItem#setItemOptions()V 之前
                // 改写 mEnableHwCodec（零参 private，973 opcodes；有 12 个宿主方法访问过该字段，
                // 所以理由不是"唯一写点"，而是"下发前最后一站"，见 DecodeModePolicy 文件头）。
                // AUTO 档一个字段都不动。
                DecodeModeFeature.install(xp, cl)
                // site 9：resume 中枢（一次钩 onResume，各修复按 activity 类名注册消费者）。
                PartFixResumeHub.install(xp, cl)
                // site 1：新式动态详情页评论修复（锚点 classes18 全量实测，2026-10-14）。
                DynamicCommentFix.install(xp, cl)
                // site 2：图文评论+图片查看器（锚点 c13/classes3/classes14 全量实测，2026-10-14）。
                CommentImageFix.install(xp, cl)
                // site 4：小站图文/Opus 帖子恢复（resume 驱动，i2 锚 c18:728742 实测）。
                SmallStationPostFix.install(xp, cl)
                // site 5：UGC 合集多 P 路由修复（w1 锚 dex10_dump:121919/113175 实测）。
                UgcSeasonMultipartFix.install(xp, cl)
                // site 6：稍后再看（BiliCall.n/m 锚 dex4_dump:325/667 实测）。
                WatchLaterFix.install(xp, cl)
                // site 7：普通/充电 UGC 升级错误兜底（PlayURLMoss 锚 dex12_dump:25397，
                // gRPC 头链 MethodDescriptor$i/$b + lite/b.b + HeadersKt d/i/n/j 全实测）。
                PlayerUniteFix.install(xp, cl)
                // site 8：试看/充电说明横幅（site9 中枢消费者，VideoDetailsActivity 独占）。
                PreviewNotice.install(xp, cl)
                // site 3：EVA3/Opus 专栏渲染修复 —— 9.20.0 的专栏详情不再固定跑在 :web，
                // 主进程也装一份（幂等；:web 分支保留）。
                Eva3ArticleFix.install(xp, cl)
            }

            ProcessPolicy.Proc.WEB ->
                // site 3：EVA3/Opus 专栏渲染修复（上游同样只装 :web；锚点 classes2/13 实测）。
                Eva3ArticleFix.install(xp, cl)

            ProcessPolicy.Proc.OTHER -> Unit // allowedFeatures 已排除，不可达
        }
    }
}
