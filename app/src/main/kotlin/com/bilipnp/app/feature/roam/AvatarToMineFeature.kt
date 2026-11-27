package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface

/**
 * 点击首页头像跳转「我的」页面（漫游 `disable_main_page_story`，批次5 D 区）。
 *
 * ## 上游语义（逐行核对）
 * `He.java` L2551-2555：
 * ```
 * if (optionOn("disable_main_page_story")) {
 *     Class<?> c = findClassIfExists(
 *         "com.bapis.bilibili.app.distribution.setting.experimental.MultipleTusConfig", cl);
 *     D8 d8 = d(new Object[0]); d8.a(new Fe(2));
 *     P(c, "getTopLeft", d8.a.toArray(...));      // 钩 getTopLeft() 无参
 * }
 * ```
 * `Fe.java` case 2（L75-111）在 `getTopLeft()` 的返回值（`TopLeft`）上：
 * ```
 * clearBadge(); clearListenBackgroundImage(); clearListenForegroundImage();
 * clearStoryBackgroundImage(); clearStoryForegroundImage();
 * getUrl().setValue("bilibili://root?tab_name=我的");
 * getUrlV2().setValue("bilibili://root?tab_name=我的");
 * getGoto().setValue("1");
 * getGotoV2().setValue(1);
 * ```
 * 语义：把首页左上角入口（头像/看一看入口）的目标改成「我的」页并清掉角标，
 * 于是点击头像进「我的」而不是快捷刷短视频。
 *
 * ## 7.4.0 实测（classes11，`c11.cls.txt` 成员级）
 * - `com.bapis.bilibili.app.distribution.setting.experimental.MultipleTusConfig`
 *   **存在**，`getTopLeft(): TopLeft` 在位（另有 `getDynamicSelect()`）；
 * - `...setting.experimental.TopLeft` 成员 152 个，上游用到的全部在位：
 *   `clearBadge` / `clearListenBackgroundImage` / `clearListenForegroundImage` /
 *   `clearStoryBackgroundImage` / `clearStoryForegroundImage` / `getUrl` / `getUrlV2` /
 *   `getGoto` / `getGotoV2`（各自 `has*`/`set*` 亦在）；
 * - `com.bapis.bilibili.app.distribution.StringValue.setValue(String)` 与
 *   `Int64Value.setValue(long)` 在位。
 *
 * 注：此前的「MultipleTusConfig 7.4.0 不存在」结论是**搜索 FQCN 漏了 `app` 段**
 * （写成 `com.bapis.bilibili.distribution...`）导致的误判，本轮已用成员级证据推翻。
 */
internal object AvatarToMineFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    /** 站点号（site24 = StoryFullFeature）。 */
    const val SITE = 25

    /** 上游锚（He.java L2551）。 */
    internal const val HOST_CONFIG =
        "com.bapis.bilibili.app.distribution.setting.experimental.MultipleTusConfig"
    internal const val HOST_GETTER = "getTopLeft"

    /** 上游 Fe(2) 写入的目标 URL 与 goto 值。 */
    /**
     * 改写后的目标地址。
     *
     * ★ 2026-10-20 真机：上游那串 `bilibili://root?tab_name=我的` 在本版本**点了没反应**
     * （路由解析不了就静默什么都不做）。改用 7.4.0 dex 字符串表里确实存在的页面地址
     * `bilibili://user_center/mine`（底栏「我的」用的也是这个 uri）。
     */
    internal const val MINE_URL = "bilibili://user_center/mine"

    /** 上游原值，仅作对照取证。 */
    internal const val MINE_URL_UPSTREAM = "bilibili://root?tab_name=我的"
    internal const val GOTO_STRING = "1"
    internal const val GOTO_V2_LONG = 1L

    /** 上游 Fe(2) 逐一清空的字段（TopLeft 上实测全部在位）。 */
    internal val CLEAR_METHODS = listOf(
        "clearBadge",
        "clearListenBackgroundImage",
        "clearListenForegroundImage",
        "clearStoryBackgroundImage",
        "clearStoryForegroundImage",
    )

    /** 上游 Fe(2) 改写的 URL getter（返回 StringValue，再 setValue）。 */
    internal val URL_GETTERS = listOf("getUrl", "getUrlV2")

    /** 上游 Fe(2) 改写的 goto getter（StringValue / Int64Value）。 */
    internal val GOTO_GETTERS = listOf("getGoto", "getGotoV2")

    private const val SIG = "roam.avatar_to_mine(MultipleTusConfig.getTopLeft)"

    /** 总闸 + 漫游 feature + 本项开关三者皆开才改写。 */
    internal fun shouldPatch(masterOn: Boolean, optionOn: Boolean): Boolean = masterOn && optionOn

    /** 早装是否已接管（避免晚装重复挂同一个方法）。 */
    private val earlyArmed = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * **早装版**（2026-10-20）：与底栏/顶部标签同一个理由 —— 首页左上角入口的配置
     * （`MultipleTusConfig.getTopLeft()`）在 `Application.onCreate` 之前就取好了，
     * 晚装的钩子必然错过。真机日志里从来没有 `avatar_to_mine patched=` 就是这个原因。
     *
     * 判定放到**钩子触发时**：`BottomBarFeature.ensureGate()` 负责取 Context、init Prefs 并过签名闸门；
     * 生效条件 = 本项开关 **或** 「移动我的页面到侧边栏」（后者会移除底栏「我的」，
     * 必须留一条能进「我的」的路，否则用户被关在门外）。
     */
    internal fun installEarly(xp: XposedInterface, cl: ClassLoader) {
        val config = runCatching { Class.forName(HOST_CONFIG, false, cl) }.getOrNull() ?: return
        val getter = CompatReflect.findMethod(config, HOST_GETTER, 0) ?: return
        val ok = runCatching {
            xp.hook(getter)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "early:$SIG"))
                .intercept { chain ->
                    val topLeft = chain.proceed()
                    // 「移动我的页面到侧边栏」已于 2026-10-20 整项删除 ⇒ 只看它自己的开关。
                    val on = Prefs.bool(Prefs.K_ROAM_AVATAR_TO_MINE)
                    if (on && BottomBarFeature.ensureGate()) {
                        val patched = applyToTopLeft(topLeft)
                        if (earlyLogged.compareAndSet(false, true)) {
                            Logger.i("roam", "avatar_to_mine early patched=$patched")
                        }
                    }
                    topLeft
                }
            true
        }.getOrElse { false }
        if (ok) earlyArmed.set(true)
        Logger.i("roam", "avatar_to_mine early armed=$ok")
    }

    private val earlyLogged = java.util.concurrent.atomic.AtomicBoolean(false)
    fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!RoamFeature.enabled() || !Prefs.bool(Prefs.K_ROAM_AVATAR_TO_MINE)) {
            HookRegistry.register(
                F, SITE, SIG, resolved = false, armed = false,
                reason = "roam.avatar_to_mine off (master/feature/option gate)",
            )
            return
        }
        val config = runCatching { Class.forName(HOST_CONFIG, false, cl) }.getOrNull()
        if (config == null) {
            HookRegistry.register(
                F, SITE, SIG, resolved = false, armed = false,
                reason = "$HOST_CONFIG not found in host",
            )
            return
        }
        val getter = CompatReflect.findMethod(config, HOST_GETTER, 0)
        if (getter == null) {
            HookRegistry.register(
                F, SITE, SIG, resolved = true, armed = false,
                reason = "$HOST_CONFIG#$HOST_GETTER() missing",
            )
            return
        }

        val armed = runCatching {
            xp.hook(getter)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val topLeft = chain.proceed()
                    if (shouldPatch(RoamFeature.enabled(), Prefs.bool(Prefs.K_ROAM_AVATAR_TO_MINE))) {
                        val patched = applyToTopLeft(topLeft)
                        Logger.d("roam", "avatar_to_mine patched=$patched")
                    }
                    topLeft
                }
            true
        }.getOrElse {
            Logger.w("roam", "avatar_to_mine hook failed: ${it.javaClass.simpleName}")
            false
        }

        HookRegistry.register(
            F, SITE, SIG, resolved = true, armed = armed,
            reason = if (armed) "home top-left entry retargeted to 我的 (upstream disable_main_page_story)"
            else "hook() rejected by framework",
        )
        Logger.i("roam", HookRegistry.report())
    }

    /**
     * 上游 Fe(2) 的动作体，逐条独立守护（上游是单个 try 块，一处失败即整体放弃；
     * 这里逐条 runCatching 更稳，效果等价：缺哪个方法就少改哪个字段）。
     *
     * @return 成功改写的 URL 条数（0..2），仅用于日志/理由串。
     */
    internal fun applyToTopLeft(topLeft: Any?): Int {
        topLeft ?: return 0
        CLEAR_METHODS.forEach { CompatReflect.invokeVoid(topLeft, it) }
        var patched = 0
        URL_GETTERS.forEach { getter ->
            val value = CompatReflect.callMethod(topLeft, getter) ?: return@forEach
            if (CompatReflect.invokeVoid(value, "setValue", MINE_URL)) patched++
        }
        CompatReflect.callMethod(topLeft, "getGoto")
            ?.let { CompatReflect.invokeVoid(it, "setValue", GOTO_STRING) }
        CompatReflect.callMethod(topLeft, "getGotoV2")?.let { value ->
            // Int64Value.setValue(long)：反射不做 Integer→long 扩宽，先 Long 再 Int 兜底
            if (!CompatReflect.invokeVoid(value, "setValue", GOTO_V2_LONG)) {
                CompatReflect.invokeVoid(value, "setValue", 1)
            }
        }
        // 读回值留痕（只记 URL 与 goto）：用来判断「改了但点击没效果」到底是路由不认还是别处覆盖。
        if (logged.compareAndSet(false, true)) {
            val url = CompatReflect.callMethod(topLeft, "getUrl")
                ?.let { CompatReflect.callMethod(it, "getValue") as? String } ?: ""
            val url2 = CompatReflect.callMethod(topLeft, "getUrlV2")
                ?.let { CompatReflect.callMethod(it, "getValue") as? String } ?: ""
            val goto = CompatReflect.callMethod(topLeft, "getGoto")
                ?.let { CompatReflect.callMethod(it, "getValue") as? String } ?: ""
            Logger.i("roam", "avatar_to_mine values url=$url urlV2=$url2 goto=$goto patched=$patched")
        }
        return patched
    }

    private val logged = java.util.concurrent.atomic.AtomicBoolean(false)
}
