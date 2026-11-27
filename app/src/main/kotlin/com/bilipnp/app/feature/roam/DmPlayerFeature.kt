package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/**
 * 「弹幕与播放器 protobuf 面」六项的装钩层（site 67..72），纯逻辑见 [DmPlayerPolicy]。
 *
 * 六个装钩点（全部是 Moss 的**同步重载**：1 个参数 + 非 void 返回）：
 * - site 67 `DMMoss#dmSegMobile(DmSegMobileReq)`：时间点空降（上游 `DmSegMobile.kt:38-50`）；
 * - site 68 `DMMoss#dmView(DmViewReq)`：自动选择 AI 中文字幕（上游 `DmView.kt:165-171`）；
 * - site 72 `DMMoss#dmView(DmViewReq)`：恢复旧版弹幕设置面板（**与 site68 同一个方法**，
 *   两个 site 各自一条 hook，id 由 `HookRegistry.makeId(feature, site, sig)` 区分）；
 * - site 69 `PlayURLMoss#playConf(PlayConfReq)`：记住无损设置开关状态；
 * - site 70 `ViewMoss#continuousPlay(ContinuousPlayReq)`：小窗播放时禁止自动连播；
 * - site 71 `ViewMoss#viewProgress(ViewProgressReq)`：全局关闭章节进度条。
 *
 * 口径同前几批：全程反射 + `ExceptionMode.PROTECTIVE`；任何一步失败都**不改回包**（宁漏勿误杀）；
 * 开关关闭时登记 MISSED 并写明原因；末尾打一行**短状态行**再打 `HookRegistry.report()`
 * （理由同批次13：`HookRegistry.report()` 一万多字符会被 `Logger.MAX_PLAIN_LEN=8192` 降级成
 * `<redacted len=N sha=…>`，那样就看不到本批 site 了）。
 */
internal object DmPlayerFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    private const val GATE_OFF = "master/roam feature off"

    /** 本批六个 site 的**短**结论（真机复验就认这一行）。 */
    private val statuses = linkedMapOf<Int, String>()

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        statuses.clear()
        armTimeAirborne(xp, cl)
        armAiSubtitle(xp, cl)
        armOldPanel(xp, cl)
        armLossless(xp, cl)
        armAutoNext(xp, cl)
        armSegmented(xp, cl)
        Logger.i(
            "roam",
            "dm_player batch15: " +
                statuses.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                "  [site67 DMMoss.dmSegMobile, 68/72 DMMoss.dmView, 69 PlayURLMoss.playConf, " +
                "70 ViewMoss.continuousPlay, 71 ViewMoss.viewProgress]",
        )
        Logger.i("roam", HookRegistry.report())
    }

    // ---- site 67：时间点空降 --------------------------------------------------------

    private fun armTimeAirborne(xp: XposedInterface, cl: ClassLoader) {
        val site = DmPlayerPolicy.SITE_TIME_AIRBORNE
        val sig = DmPlayerPolicy.SIG_TIME_AIRBORNE
        if (!gate(site, sig, Prefs.K_ROAM_DM_TIME_AIRBORNE)) return
        val method = resolveSync(cl, DmPlayerPolicy.DM_MOSS, DmPlayerPolicy.DM_SEG_METHOD)
        if (method == null) {
            register(site, sig, false, false, notFound(DmPlayerPolicy.DM_MOSS, DmPlayerPolicy.DM_SEG_METHOD))
            return
        }
        arm(xp, site, sig, method) { reply -> applyTimeAirborne(reply) }
    }

    /**
     * 上游 `DmSegMobile.kt:41-50`：逐条弹幕，已有 `airborne:` 前缀不动，命中时间点则把 action 写成
     * `airborne:<毫秒>`。改的是**回包里的弹幕对象**，不改请求。
     */
    private fun applyTimeAirborne(reply: Any?) {
        reply ?: return
        val elems = (CompatReflect.callMethod(reply, DmPlayerPolicy.ELEMS_LIST) as? List<*>)
            ?.filterNotNull() ?: return
        for (elem in elems) {
            val action = CompatReflect.callMethod(elem, DmPlayerPolicy.ELEM_GET_ACTION) as? String
            val content = CompatReflect.callMethod(elem, DmPlayerPolicy.ELEM_GET_CONTENT) as? String
            val newAction = DmPlayerPolicy.airborneAction(content, action) ?: continue
            CompatReflect.invokeVoid(elem, DmPlayerPolicy.ELEM_SET_ACTION, newAction)
        }
    }

    // ---- site 68：自动选择 AI 中文字幕 ---------------------------------------------

    private fun armAiSubtitle(xp: XposedInterface, cl: ClassLoader) {
        val site = DmPlayerPolicy.SITE_AI_SUBTITLE
        val sig = DmPlayerPolicy.SIG_AI_SUBTITLE
        if (!gate(site, sig, Prefs.K_ROAM_DM_AI_SUBTITLE)) return
        val method = resolveSync(cl, DmPlayerPolicy.DM_MOSS, DmPlayerPolicy.DM_VIEW_METHOD)
        if (method == null) {
            register(site, sig, false, false, notFound(DmPlayerPolicy.DM_MOSS, DmPlayerPolicy.DM_VIEW_METHOD))
            return
        }
        arm(xp, site, sig, method) { reply -> applyAiSubtitle(reply, cl) }
    }

    /**
     * 上游 `DmView.kt:165-171`：字幕里没有简中（`zh-Hans`/`zh-CN`）且存在 `ai-zh` 时，
     * 把该条改成 `lan="zh-Hans"` + `type=SubtitleType.CC`（让播放器把它当成 CC 简中选中）。
     */
    private fun applyAiSubtitle(reply: Any?, cl: ClassLoader) {
        reply ?: return
        val subtitle = CompatReflect.callMethod(reply, DmPlayerPolicy.DM_GET_SUBTITLE) ?: return
        val items = (CompatReflect.callMethod(subtitle, DmPlayerPolicy.SUBTITLE_LIST) as? List<*>)
            ?.filterNotNull() ?: return
        if (items.isEmpty()) return
        val langs = items.mapNotNull { CompatReflect.callMethod(it, DmPlayerPolicy.SUB_GET_LAN) as? String }
        if (!DmPlayerPolicy.shouldPromoteAiSubtitle(langs)) return
        val cc = runCatching {
            Class.forName(DmPlayerPolicy.SUB_TYPE_CLASS, false, cl)
                .getField(DmPlayerPolicy.SUB_TYPE_CC).get(null)
        }.getOrNull() ?: return
        val target = items.firstOrNull {
            CompatReflect.callMethod(it, DmPlayerPolicy.SUB_GET_LAN) == DmPlayerPolicy.LAN_AI_ZH
        } ?: return
        CompatReflect.invokeVoid(target, DmPlayerPolicy.SUB_SET_LAN, DmPlayerPolicy.LAN_HANS)
        CompatReflect.invokeVoid(target, DmPlayerPolicy.SUB_SET_TYPE, cc)
    }

    // ---- site 72：恢复旧版弹幕设置面板 ---------------------------------------------

    private fun armOldPanel(xp: XposedInterface, cl: ClassLoader) {
        val site = DmPlayerPolicy.SITE_OLD_PANEL
        val sig = DmPlayerPolicy.SIG_OLD_PANEL
        if (!gate(site, sig, Prefs.K_ROAM_DM_OLD_PANEL)) return
        val method = resolveSync(cl, DmPlayerPolicy.DM_MOSS, DmPlayerPolicy.DM_VIEW_METHOD)
        if (method == null) {
            register(site, sig, false, false, notFound(DmPlayerPolicy.DM_MOSS, DmPlayerPolicy.DM_VIEW_METHOD))
            return
        }
        arm(xp, site, sig, method) { reply -> applyOldPanel(reply) }
    }

    /**
     * 上游用 kv 实验位 `dm_config_panel_exp=false`；7.4.0 的 `DmViewReply` 没有 kv 字段，
     * 改为清空 `playerConfig.danmukuPlayerConfigPanel`（不下发新版面板配置）。
     * 这是**另一种手法**，效果待真机确认 —— 差异写在 [DmPlayerPolicy] 的 KDoc 与菜单小字里。
     */
    private fun applyOldPanel(reply: Any?) {
        reply ?: return
        val playerConfig = CompatReflect.callMethod(reply, DmPlayerPolicy.DM_GET_PLAYER_CONFIG) ?: return
        CompatReflect.invokeVoid(playerConfig, DmPlayerPolicy.DM_CLEAR_PANEL)
    }

    // ---- site 69：记住无损设置开关状态 ---------------------------------------------

    private fun armLossless(xp: XposedInterface, cl: ClassLoader) {
        val site = DmPlayerPolicy.SITE_LOSSLESS
        val sig = DmPlayerPolicy.SIG_LOSSLESS
        if (!gate(site, sig, Prefs.K_ROAM_DM_REMEMBER_LOSSLESS)) return
        val method = resolveSync(cl, DmPlayerPolicy.PLAYURL_MOSS, DmPlayerPolicy.PLAY_CONF_METHOD)
        if (method == null) {
            register(
                site, sig, false, false,
                notFound(DmPlayerPolicy.PLAYURL_MOSS, DmPlayerPolicy.PLAY_CONF_METHOD),
            )
            return
        }
        arm(xp, site, sig, method) { reply -> applyLossless(reply) }
    }

    /**
     * 上游 `PlayURLPlayConf.kt:22-23`：`reply.playConf.lossLessConf.confValue.switchVal = 值`。
     * 7.4.0 的链路是 `PlayConfReply.getPlayConf()`（`PlayAbilityConf`）→ `getLossLessConf()`
     * （`CloudConf`）→ `getConfValue()`（`ConfValue`）→ `setSwitchVal(Z)`。
     */
    private fun applyLossless(reply: Any?) {
        reply ?: return
        val value = DmPlayerPolicy.losslessSwitchValue(true) ?: return
        val ability = CompatReflect.callMethod(reply, DmPlayerPolicy.PLAY_CONF_GET) ?: return
        val cloud = CompatReflect.callMethod(ability, DmPlayerPolicy.LOSS_LESS_CONF) ?: return
        val confValue = CompatReflect.callMethod(cloud, DmPlayerPolicy.CONF_VALUE) ?: return
        CompatReflect.invokeVoid(confValue, DmPlayerPolicy.SET_SWITCH_VAL, value)
    }

    // ---- site 70：小窗播放时禁止自动连播相关视频 -----------------------------------

    private fun armAutoNext(xp: XposedInterface, cl: ClassLoader) {
        val site = DmPlayerPolicy.SITE_AUTO_NEXT
        val sig = DmPlayerPolicy.SIG_AUTO_NEXT
        if (!gate(site, sig, Prefs.K_ROAM_DM_NO_AUTO_NEXT)) return
        val method = resolveSync(cl, DmPlayerPolicy.VIEW_MOSS, DmPlayerPolicy.CONTINUOUS_PLAY_METHOD)
        if (method == null) {
            register(
                site, sig, false, false,
                notFound(DmPlayerPolicy.VIEW_MOSS, DmPlayerPolicy.CONTINUOUS_PLAY_METHOD),
            )
            return
        }
        arm(xp, site, sig, method) { reply ->
            // 上游 ViewContinuousPlay.kt:22-23：reply.clearRelates()
            reply?.let { CompatReflect.invokeVoid(it, DmPlayerPolicy.CLEAR_RELATES) }
        }
    }

    // ---- site 71：全局关闭章节进度条 ------------------------------------------------

    private fun armSegmented(xp: XposedInterface, cl: ClassLoader) {
        val site = DmPlayerPolicy.SITE_SEGMENTED
        val sig = DmPlayerPolicy.SIG_SEGMENTED
        if (!gate(site, sig, Prefs.K_ROAM_DM_NO_SEGMENTED)) return
        val method = resolveSync(cl, DmPlayerPolicy.VIEW_MOSS, DmPlayerPolicy.VIEW_PROGRESS_METHOD)
        if (method == null) {
            register(
                site, sig, false, false,
                notFound(DmPlayerPolicy.VIEW_MOSS, DmPlayerPolicy.VIEW_PROGRESS_METHOD),
            )
            return
        }
        arm(xp, site, sig, method) { reply -> applySegmented(reply) }
    }

    /** 上游 `ViewProgress.kt:49-50`：`reply.pointPermanent = false`（关掉拖动条上的章节点）。 */
    private fun applySegmented(reply: Any?) {
        reply ?: return
        val value = DmPlayerPolicy.pointPermanentValue(true) ?: return
        CompatReflect.invokeVoid(reply, DmPlayerPolicy.SET_POINT_PERMANENT, value)
    }

    // ---- 公共 ---------------------------------------------------------------------

    /**
     * 三层前置判定：master 开关 → 本项开关 → 登记 MISSED。
     * 返回 true = 可以继续装钩。
     */
    private fun gate(site: Int, sig: String, key: String): Boolean {
        if (!RoamFeature.enabled()) {
            register(site, sig, false, false, GATE_OFF)
            return false
        }
        if (!Prefs.bool(key)) {
            register(site, sig, false, false, "$key=false（开关关闭，未装钩）")
            return false
        }
        return true
    }

    private fun notFound(cls: String, method: String): String = "$cls#$method(1 参同步重载) not found"

    /** 只认「1 个参数 + 返回非 void」的同步重载；异步那条是 2 参 `(Req, MossResponseHandler)`。 */
    private fun resolveSync(cl: ClassLoader, mossName: String, methodName: String): Method? {
        val cls = runCatching { Class.forName(mossName, false, cl) }.getOrNull() ?: return null
        // ★ 2026-11-25 9.20：Moss 同步方法统一改名 `xxx` → `executeXxx`（playView 同源）。
        //   先找原名，再找 executeXxx；旧宿主原名仍在，9.20 走新名。
        val candidates = listOf(
            methodName,
            "execute" + methodName.replaceFirstChar { it.uppercaseChar() },
        )
        for (name in candidates) {
            val m = cls.methods.firstOrNull {
                it.name == name && it.parameterCount == 1 && !it.returnType.isPrimitive
            }
            if (m != null) return m
        }
        return null
    }

    /** 后置改写：先 `proceed()`，再动回包（不阻止原实现执行）。 */
    private fun arm(xp: XposedInterface, site: Int, sig: String, method: Method, body: (Any?) -> Unit) {
        method.isAccessible = true
        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, site, sig))
                .intercept { chain ->
                    val reply = chain.proceed()
                    // 任何一步反射失败都保持原样（宁漏勿误杀）
                    runCatching { body(reply) }
                    reply
                }
        }.exceptionOrNull()
        reportArm(site, sig, method, failure)
    }

    private fun reportArm(site: Int, sig: String, method: Method, failure: Throwable?) {
        val armed = failure == null
        register(
            site, sig, true, armed,
            if (armed) {
                "armed on ${method.declaringClass.name}#${method.name}"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}: ${failure?.message}"
            },
        )
    }

    private fun register(site: Int, sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        val ok = HookRegistry.register(F, site, sig, resolved, armed, reason)
        statuses[site] = when {
            !ok -> "DUP"
            armed -> "ARMED"
            else -> "MISSED"
        }
    }
}
