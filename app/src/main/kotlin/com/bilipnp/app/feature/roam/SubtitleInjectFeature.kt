package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 生成简中字幕的装钩层（site49）。
 *
 * 挂 `DMMoss.dmView(DmViewReq)`（`classes13.dex`，public static），**proceed 之后**看返回的
 * `DmViewReply`：若里面「有 `zh-Hant` 且没有 `zh-CN`」，就追加一条伪造的简中轨。
 * 判定行与伪造字段逐字对齐上游 `SubtitleHook.kt:350-363`，见 [SubtitleInjectPolicy] 文件头。
 *
 * ## 两条写入路径（都会自证）
 *
 * 1. **原地追加**（首选）：`reply.getSubtitle().addSubtitles(newItem)` —— 这是宿主自己的实例方法，
 *    内部会做 copy-on-write（`ensureSubtitlesIsMutable`）。写完**回读列表长度**，长度没涨就当失败。
 * 2. **builder 往返**（兜底）：`reply.toBuilder()` → `subtitle.toBuilder().addSubtitles(item).build()`
 *    → `setSubtitle(...)` → `build()`，返回这个新 reply 顶替原对象。
 *
 * 之所以两条都留着：protobuf-javalite 的「实例 setter」在不可变实例上是否可用取决于宿主 codegen
 * 细节，dex 里能看到方法存在、看不到它运行时会不会抛。原地路径一旦没生效（或抛了），
 * builder 路径就是确定能用的那条 —— 而自证（回读长度）让代码不必猜。
 *
 * ## 失败姿态
 *
 * 任何一步拿不到东西都**原样返回宿主结果**（不改、不抛、不重试）。字幕是附属功能，
 * 注入失败最多是「没有简中轨」，绝不该影响弹幕本体。
 */
internal object SubtitleInjectFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = SubtitleInjectPolicy.SITE

    /**
     * 当前这条视频**是否真的有 zh-CN 字幕轨**（宿主的或我们注入的都算）。
     *
     * 这是给 site46（[SubtitleConfigFeature] 的键值半边）用的门控：把
     * `danmaku_subtitle_lan_main` 强改成 `zh-CN` 只在这条视频确实有简中轨时才安全 ——
     * 否则只有英文字幕的视频会被切到一条不存在的轨道上（上游只补轨、从不改设置读值，
     * 所以那边没有这个坑）。
     *
     * 每来一次 `dmView` 就按当前视频重算，不跨视频残留。
     */
    @Volatile
    private var zhCnSeen: Boolean = false

    /** 是否已经观察过至少一条视频的字幕轨（菜单摘要用来区分「还没进视频」与「本条没有」）。 */
    @Volatile
    private var observed: Boolean = false

    /** 见 [zhCnSeen]。 */
    internal fun zhCnSeen(): Boolean = zhCnSeen

    /** 见 [observed]。 */
    internal fun observed(): Boolean = observed

    /**
     * 是否装钩（site49）。
     *
     * ★ 2026-10-30 用户 m00001：「生成字幕加开关」。
     *   「生成字幕」（`roam.subtitle_generate`）与「强制简中字幕」（`roam.subtitle_force_hans`）
     *   **任意一个开**就装钩 —— 用 OR 而不是把老开关替换掉：
     *   ① 老用户的既有配置（只开了强制简中）升级后行为不变；
     *   ② 上游 `auto_generate_subtitle` 的语义本来就是「生成」这一侧（补一条简中轨），
     *      由新开关承担；强制简中只是同一个能力的另一种说法。
     */
    internal fun enabled(): Boolean = SubtitleInjectPolicy.gate(
        generate = Prefs.bool(Prefs.K_ROAM_SUBTITLE_GENERATE),
        forceHans = Prefs.bool(Prefs.K_ROAM_SUBTITLE_FORCE_HANS),
    )

    internal fun summary(): String =
        SubtitleInjectPolicy.describe(enabled(), observed = observed, zhCnSeen = zhCnSeen)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!RoamFeature.enabled() || !enabled()) {
            HookRegistry.register(
                F, SITE, SubtitleInjectPolicy.SIG_DM_VIEW,
                resolved = true, armed = false,
                reason = "roam master/feature off or 生成字幕/强制简中 both off (gate)",
            )
            return
        }

        val moss = runCatching { Class.forName(SubtitleInjectPolicy.DM_MOSS_CLASS, false, cl) }
            .getOrNull()
        if (moss == null) {
            HookRegistry.register(
                F, SITE, SubtitleInjectPolicy.SIG_DM_VIEW,
                resolved = false, armed = false,
                reason = "${SubtitleInjectPolicy.DM_MOSS_CLASS} not found",
            )
            Logger.i("roam", HookRegistry.report())
            return
        }

        // ★ 锚点定性（跨渠道复核 docs\复核-字幕锚点-2026-10-15.md，直读 raw dex 后修正）：
        // 7.4.0 的 `DMMoss#dmView(DmViewReq)` 是 **public final 实例方法**（access=17），
        // 不是 static。早先按 `Modifier.isStatic` 过滤会让这个钩子静默 resolved=false。
        // 两种都接受、实例优先；宿主调用点是
        // `Ltv/danmaku/biliplayerv2/service/resolve/danmaku/a;->d()` / `->e(JJLjava/lang/String;I)`
        // （file_id=9），需要时可在那里加同款后置钩。
        val dmView = moss.declaredMethods
            .filter {
                it.name == SubtitleInjectPolicy.METHOD_DM_VIEW &&
                    it.parameterCount == 1 &&
                    it.returnType != Void.TYPE
            }
            .sortedBy { if (Modifier.isStatic(it.modifiers)) 1 else 0 }
            .firstOrNull()
        if (dmView == null) {
            HookRegistry.register(
                F, SITE, SubtitleInjectPolicy.SIG_DM_VIEW,
                resolved = false, armed = false,
                reason = "DMMoss#dmView(DmViewReq) not found",
            )
            Logger.i("roam", HookRegistry.report())
            return
        }

        val armed = runCatching {
            xp.hook(dmView)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SubtitleInjectPolicy.SIG_DM_VIEW))
                .intercept { chain ->
                    val original = chain.proceed()
                    val replacement = runCatching { inject(cl, original) }
                        .onFailure { Logger.w("roam", "subtitle inject failed: ${it.javaClass.simpleName}") }
                        .getOrNull()
                    replacement ?: original
                }
        }.isSuccess

        HookRegistry.register(
            F, SITE, SubtitleInjectPolicy.SIG_DM_VIEW,
            resolved = true, armed = armed,
            reason = if (armed) "inject 简中轨 when only zh-Hant present" else "hook() rejected by framework",
        )
        Logger.i("roam", "subtitle_inject armed ${if (armed) 1 else 0}/1")
        Logger.i("roam", HookRegistry.report())
    }

    // ---- 注入 -------------------------------------------------------------------

    /**
     * 返回**非 null** = 原地改不了（或不需要原地改），用这个新 reply 顶替宿主结果；
     * 返回 **null** = 不需要改 / 原地已改好 / 拿不到锚点（三种情况调用方都原样返回）。
     */
    private fun inject(cl: ClassLoader, reply: Any?): Any? {
        reply ?: return null
        val subtitle = CompatReflect.callMethod(reply, "getSubtitle") ?: return null
        val items = CompatReflect.callMethod(subtitle, "getSubtitlesList") as? List<*> ?: return null
        if (items.isEmpty()) return null

        observed = true
        val lans = items.map { CompatReflect.callMethod(it, "getLan") as? String ?: "" }
        // 宿主自己就带简中轨：不用注入，但要把「这条视频有简中」记下来给 site46 用。
        if (lans.contains(SubtitleInjectPolicy.LAN_CN)) {
            zhCnSeen = true
            return null
        }
        if (!SubtitleInjectPolicy.needsInjection(lans)) {
            zhCnSeen = false
            return null
        }
        val index = SubtitleInjectPolicy.pickHantIndex(lans)
        if (index < 0) {
            zhCnSeen = false
            return null
        }
        val source = items[index] ?: return null

        val url = CompatReflect.callMethod(source, "getSubtitleUrl") as? String ?: return null
        // 关掉「转换参数」时仍然补轨，只是正文与繁中轨一模一样（菜单摘要里写明了这一点）。
        val converted =
            if (Prefs.bool(Prefs.K_ROAM_SUBTITLE_INJECT_T2CN)) SubtitleInjectPolicy.withConverter(url) else url
        if (converted.isEmpty()) return null
        val id = CompatReflect.callMethod(source, "getId") as? Long ?: 0L

        val itemClass = runCatching { Class.forName(SubtitleInjectPolicy.SUBTITLE_ITEM_CLASS, false, cl) }
            .getOrNull() ?: return null
        val fake = buildItem(itemClass, source, converted, id) ?: return null

        // 路径 1：原地追加（回读长度自证）
        val afterInPlace = appendInPlace(subtitle, itemClass, fake, items.size)
        if (afterInPlace > 0) {
            zhCnSeen = true
            Logger.i("roam", "subtitle track injected in place ($afterInPlace tracks)")
            return null
        }

        // 路径 2：builder 往返，换一个新 reply
        val rebuilt = rebuildReply(cl, reply, subtitle, itemClass, fake)
        if (rebuilt != null) {
            zhCnSeen = true
            Logger.i("roam", "subtitle track injected via builder round trip")
        } else {
            zhCnSeen = false
            Logger.w("roam", "subtitle track injection dropped (no writable path)")
        }
        return rebuilt
    }

    /** 复制宿主那条繁中轨并改成简中（上游 `subtitleItem { … }` 的等价物）。 */
    private fun buildItem(
        itemClass: Class<*>,
        source: Any,
        convertedUrl: String,
        id: Long,
    ): Any? {
        val builder = CompatReflect.callStatic(itemClass, "newBuilder", source) ?: return null
        CompatReflect.invokeVoid(builder, "setLan", SubtitleInjectPolicy.LAN_CN)
        CompatReflect.invokeVoid(builder, "setLanDoc", SubtitleInjectPolicy.DOC_CN)
        CompatReflect.invokeVoid(builder, "setLanDocBrief", SubtitleInjectPolicy.DOC_CN_BRIEF)
        CompatReflect.invokeVoid(builder, "setSubtitleUrl", convertedUrl)
        CompatReflect.invokeVoid(builder, "setId", SubtitleInjectPolicy.nextId(id))
        CompatReflect.invokeVoid(builder, "setIdStr", SubtitleInjectPolicy.nextIdStr(id))
        return CompatReflect.callMethod(builder, "build")
    }

    /** 原地追加并回读长度；返回追加后的轨道数（长度没涨 = 失败，返回 -1 交给 builder 路径）。 */
    private fun appendInPlace(
        subtitle: Any,
        itemClass: Class<*>,
        fake: Any,
        sizeBefore: Int,
    ): Int {
        val add = methodWithParam(subtitle.javaClass, "addSubtitles", itemClass) ?: return -1
        if (!runCatching { add.invoke(subtitle, fake) }.isSuccess) return -1
        val after = CompatReflect.callMethod(subtitle, "getSubtitlesList") as? List<*> ?: return -1
        return if (after.size > sizeBefore) after.size else -1
    }

    /** `reply.toBuilder()` → `subtitle.toBuilder().addSubtitles(fake).build()` → `setSubtitle` → `build()`。 */
    private fun rebuildReply(
        cl: ClassLoader,
        reply: Any,
        subtitle: Any,
        itemClass: Class<*>,
        fake: Any,
    ): Any? {
        val replyBuilder = CompatReflect.callMethod(reply, "toBuilder") ?: return null
        val subtitleBuilder = CompatReflect.callMethod(subtitle, "toBuilder") ?: return null
        val add = methodWithParam(subtitleBuilder.javaClass, "addSubtitles", itemClass) ?: return null
        if (!runCatching { add.invoke(subtitleBuilder, fake) }.isSuccess) return null
        val newSubtitle = CompatReflect.callMethod(subtitleBuilder, "build") ?: return null
        val subtitleClass = runCatching {
            Class.forName(SubtitleInjectPolicy.VIDEO_SUBTITLE_CLASS, false, cl)
        }.getOrNull() ?: newSubtitle.javaClass
        val set = methodWithParam(replyBuilder.javaClass, "setSubtitle", subtitleClass) ?: return null
        if (!runCatching { set.invoke(replyBuilder, newSubtitle) }.isSuccess) return null
        return CompatReflect.callMethod(replyBuilder, "build")
    }

    /**
     * 按**参数类型**精确挑重载。
     *
     * `CompatReflect.findMethod` 只按名字 + 参数个数匹配（`addSubtitles` 有
     * `(SubtitleItem)` 与 `(SubtitleItem$Builder)` 两个单参重载、`setSubtitle` 有
     * `(VideoSubtitle)` 与 `(VideoSubtitle$Builder)` 两个），挑错就会在 invoke 时抛
     * `IllegalArgumentException` —— 所以这里必须比参数类型，不能比个数。
     */
    private fun methodWithParam(clazz: Class<*>, name: String, paramType: Class<*>): Method? =
        CompatReflect.findMethodsByName(clazz, name).firstOrNull {
            it.parameterCount == 1 && it.parameterTypes[0] == paramType
        }
}
