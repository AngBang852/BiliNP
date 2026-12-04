package com.bilipnp.app.feature.home

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 菜单项「移除搜索框内文字」（键 `home.rm_search_text`，无上游对应项，2026-11-06 用户提出）。
 *
 * ## hook 点取证（dexsql MCP 打开 `_scratch/phone-bili-base-20261026.apk`，dataset-8 只读 SQL）
 *
 * 完整数据链（file_id 17 为主）：
 *
 * 1. **数据源**：`com.bilibili.app.comm.list.common.api.c`（接口）——首页搜索胶囊的词模型，
 *    携带 `getShow()`（**胶囊显示文本**）、`getWord()`、`isShowFront()` 等。
 * 2. **落地 setText**：`MainFragment#gp(c)` → 父类
 *    `tv.danmaku.bili.ui.main2.basic.BaseMainFrameFragment#eu(c)`：
 *    `isShowFront()` 为真取 `c.getShow()`，否则取 `""`，统一传给
 *    **`BaseMainFrameFragment#du(Ljava/lang/CharSequence;)V`**（protected）；
 *    `du` 把参数写进字段 `n`（`tv.danmaku.bili.widget.SwitchTextView`：
 *    文本不同且 `HomeTabServiceImplKt.b()` 为真走 `setTextWithAnimation`，否则 `setText`）。
 *
 * ★ 唯一文本写入通道复核（2026-11-06 首屏失效排查）：`method_calls` 里
 * `callee_class = SwitchTextView` 的调用**只有** `du` 与 `SwitchTextView` 自身 `<init>`；
 * `BaseMainFrameFragment`/`MainFragment` 全类 `setText`/`setTextWithAnimation` 调用点
 * 只有 `du` 与 `et`（`et` 写的是标题 TextView，不碰字段 `n`——`method_field_accesses`
 * 证实触碰字段 `n` 的只有 `Js/du/el/fg/ct`，均无文本写入）。字段 `n` 全 dex 也只有
 * `BaseMainFrameFragment` 一处持有。⇒ **`du` 就是唯一的文本写入口**。
 *
 * ## ★ 首屏失效根因（2026-11-06 用户反馈「首次进首页文字还在，进一次搜索页再退出才变空」）
 *
 * 不是「首屏不走 du」（上节已证伪），而是**装钩竞态**：本 feature 原先在
 * `registerFeatures` 里装，而那里要等 `DexWarmUp.awaitReady`（真机日志实测 +0.4~3.2s，
 * 还要排在 DexKit 重的 sponsor/quality/adblock 之后）；首页搜索词的**第一轮**下发
 * （HomeTabServiceImpl 轮播 → gp → eu → du）发生在这之前 ⇒ 首次写入落在**未装钩窗口**。
 * 进一次搜索页再退出会触发下一轮轮播，此刻钩子已装 ⇒ 文本变空 —— 与反馈完全吻合。
 *
 * 修法（对齐 MineStyle/MinePurify/installSplash 的早装先例）：
 * 1. **早装**：[installEarly] 由 `Module.onPackageLoaded` 调用（此刻在 Application.onCreate
 *    之前，任何 UI/网络请求都还没跑）。只用 `Class.forName` + `getDeclaredMethod`，
 *    **零 DexKit 依赖**。
 * 2. **开关在拦截器里现查**：早装时 `Prefs` 还没 init，装钩阶段不读开关（读也只会拿到
 *    默认值 false）；三条 hook 一律先装，`intercept` 内现查 [enabled]，关 = 原样透传。
 * 3. **双保险通道**：除 `du`（site56）外，再挂
 *    - site57：`SwitchTextView#setTextWithAnimation(CharSequence)`（SwitchTextView 自有方法，
 *      全 dex 调用方只有 `du` —— 覆盖"现在没有、将来版本可能加"的其它调用方）；
 *    - site58：`android.widget.TextView#setText(CharSequence)`（**final**，全 app 单一实现；
 *      `SwitchTextView` 未覆写 `setText`，直接 `n.setText(cs)` 的调用方会编译成该方法引用，
 *      site56/57 覆盖不到）—— 拦截器里 `thisObject is SwitchTextView` 才置空，其余 TextView
 *      零感知、一次 instanceof 直通。
 *    三个开关全关时（默认）：三个钩子都只是透传，无任何行为变化（BLOCKER-3）。
 *
 * ## 降级
 *
 * 任何一步失败（类缺失/方法缺失/hook 抛错）都按未装如实登记 MISSED，不影响宿主与其它功能；
 * 早装失败时 [installEarly] 会放开幂等闸，允许 `registerFeatures` 的晚装兜底重试。
 * 纯展示位置空无副作用：搜索框可见性、图标与点击跳转一律不动（点胶囊仍按 `field q`
 * 模型跳搜索页）。
 *
 * 登记面沿用净化类（`FEATURE_ADBLOCK`）：本项与 `adblock.rm_vip_tip` 同型
 * （置空一段宿主下发的展示文本），进程闸门一致（主进程才有首页 UI）。
 */
internal object HomeSearchTextFeature {

    private const val F = HookRegistry.FEATURE_ADBLOCK

    /** adblock 号段占用：0-22、41-46、55（VipTip）；56=du，57/58 为本 feature 新增空位。 */
    private const val SITE_DU = 56
    private const val SITE_ANIM = 57
    private const val SITE_SETTEXT = 58

    private const val SIG_DU = "home.rm_search_text(basemainframe du)"
    private const val SIG_ANIM = "home.rm_search_text(SwitchTextView.setTextWithAnimation)"
    private const val SIG_SETTEXT = "home.rm_search_text(TextView.setText filtered by SwitchTextView)"

    // ★ 9.20.0 适配（dexsql dataset-2 实测）：
    //   两个类都还在，但方法没了 ——
    //   · BaseMainFrameFragment 没有 `du`（只剩 da()V / Dg(...) / Eg(...)）
    //   · SwitchTextView 没有 `setTextWithAnimation`（只剩构造器 + 三个 onAnimation*）
    //   ⇒ site 56/57 如实 MISSED，不猜新名；site 58 的 TextView.setText(final) 兜底仍有效。
    private const val BASE_MAIN = "tv.danmaku.bili.ui.main2.basic.BaseMainFrameFragment"
    private const val SWITCH_TV = "tv.danmaku.bili.widget.SwitchTextView"
    private const val TEXT_VIEW = "android.widget.TextView"

    /**
     * 幂等闸：早装成功（或已尝试且 du 装上）后，晚装兜底直接跳过，
     * 避免 HookRegistry 同 id fail-loud 与重复挂钩。
     */
    private val armed = AtomicBoolean(false)

    internal fun enabled(): Boolean =
        // 最便宜且最常为假的放最前：开关关闭（默认）时热路径只读一个 SP 键。
        Prefs.bool(Prefs.K_HOME_RM_SEARCH_TEXT) &&
            Prefs.bool(Prefs.K_FEAT_ADBLOCK) &&
            Prefs.bool(Prefs.K_MASTER)

    internal fun summary(): String = "移除首页顶部搜索框内的轮播文字（保留搜索图标与点击跳转）"

    /**
     * 早装入口（`Module.onPackageLoaded` 调用）。不读任何开关/上下文 ——
     * 装上三条钩，开关判定全部推迟到 intercept 内（[enabled] 现查）。
     */
    internal fun installEarly(xp: XposedInterface, cl: ClassLoader) {
        if (!armed.compareAndSet(false, true)) return
        if (!armAll(xp, cl, "early")) {
            // 一条都没装上（典型：宿主类还没进 classloader）——放开闸，让晚装兜底重试。
            armed.set(false)
        }
    }

    /**
     * 晚装兜底（`registerFeatures` 调用）：早装已成功则只补登记缺失的通道；
     * 早装没跑过/失败则按老语义装（此刻 Prefs 已 init，可以先判开关）。
     */
    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (armed.get()) {
            // 早装已把三条通道处理完（无论 armed 还是如实 MISSED），补钩会撞同 id。
            Logger.i("hook", "home.rm_search_text already handled by early install; skip")
            return
        }
        if (!enabled()) {
            register(SITE_DU, SIG_DU, false, false, "home.rm_search_text=false 或总闸关闭（未装钩）")
            register(SITE_ANIM, SIG_ANIM, false, false, "home.rm_search_text=false 或总闸关闭（未装钩）")
            register(SITE_SETTEXT, SIG_SETTEXT, false, false, "home.rm_search_text=false 或总闸关闭（未装钩）")
            return
        }
        armed.set(true)
        armAll(xp, cl, "deferred")
    }

    /**
     * 装三条通道。返回 true = 至少 site56（du，唯一已证实的写入口）装上。
     * 每条独立 runCatching + PROTECTIVE，逐条如实登记。
     */
    private fun armAll(xp: XposedInterface, cl: ClassLoader, phase: String): Boolean {
        var anyArmed = false

        // ---- site 56：du 入参置空（唯一已证实的文本写入口） --------------------------------
        runCatching {
            val base = Class.forName(BASE_MAIN, false, cl)
            val method = base.getDeclaredMethod("du", CharSequence::class.java)
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_DU, SIG_DU))
                .intercept { chain ->
                    // 入参统一置空后照常 proceed：宿主动画/判重照常跑，只是文本恒为空；
                    // 不隐藏 View（用户仍可点搜索框）。开关现查：关 = 原样透传。
                    if (enabled()) chain.proceed(arrayOf<Any?>("")) else chain.proceed()
                }
            anyArmed = true
            register(
                SITE_DU, SIG_DU, true, true,
                "[$phase] armed on $BASE_MAIN#du(CharSequence) -> \"\" " +
                    "(SwitchTextView 唯一 setText 通道；文本源 api.c#getShow，MainFragment.gp → eu)",
            )
        }.onFailure {
            register(SITE_DU, SIG_DU, false, false, "[$phase] ${it.message ?: it.javaClass.simpleName}")
        }

        // ---- site 57：SwitchTextView#setTextWithAnimation 入参置空（双保险） ----------------
        runCatching {
            val switch = Class.forName(SWITCH_TV, false, cl)
            val method = switch.getDeclaredMethod("setTextWithAnimation", CharSequence::class.java)
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_ANIM, SIG_ANIM))
                .intercept { chain ->
                    if (enabled()) chain.proceed(arrayOf<Any?>("")) else chain.proceed()
                }
            register(
                SITE_ANIM, SIG_ANIM, true, true,
                "[$phase] armed on $SWITCH_TV#setTextWithAnimation -> \"\" " +
                    "(自有方法；现知调用方仅 du，此处兜住将来的其它调用方)",
            )
            anyArmed = true
        }.onFailure {
            register(SITE_ANIM, SIG_ANIM, false, false, "[$phase] ${it.message ?: it.javaClass.simpleName}")
        }

        // ---- site 58：TextView#setText(CharSequence) 按 receiver 过滤置空（兜底） -----------
        // TextView.setText(CharSequence) 是 final：全 app 共享同一 ArtMethod，SwitchTextView
        // 未覆写它 ⇒ 直接 n.setText(cs) 的调用方只有这里能拦到。拦截器先 instanceof 过滤，
        // 非 SwitchTextView 一次判断直通，宿主其余文本渲染零感知。
        runCatching {
            val textView = Class.forName(TEXT_VIEW, false, cl)
            val switch = Class.forName(SWITCH_TV, false, cl)
            val method = textView.getDeclaredMethod("setText", CharSequence::class.java)
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_SETTEXT, SIG_SETTEXT))
                .intercept { chain ->
                    val isCapsule = chain.thisObject?.let { switch.isInstance(it) } == true
                    if (isCapsule && enabled()) {
                        chain.proceed(arrayOf<Any?>(""))
                    } else {
                        chain.proceed()
                    }
                }
            register(
                SITE_SETTEXT, SIG_SETTEXT, true, true,
                "[$phase] armed on $TEXT_VIEW#setText(CharSequence)（final 单实现；仅 SwitchTextView " +
                    "receiver 且开关开启时置空，其余 TextView 直通）",
            )
            anyArmed = true
        }.onFailure {
            register(SITE_SETTEXT, SIG_SETTEXT, false, false, "[$phase] ${it.message ?: it.javaClass.simpleName}")
        }

        // ★ 2026-12-04 修：原来这里 `return duArmed`（只认 site56）。
        //   9.20 起宿主已无 `du` 方法 ⇒ 恒 false ⇒ `installEarly` 把闸复位 ⇒ `install`
        //   再跑一遍 `armAll` ⇒ site57/58 用**同一个 hook id** 二次挂载，触发
        //   `DUPLICATE hook id`（真机每次启动 3 条），且这批登记被丢弃。
        //   现在「任意一条装上」就算成功：57/58 本身是有意义的兜底通道，
        //   只有三条全失败才放开闸让晚装重试。
        return anyArmed
    }

    private fun register(site: Int, sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, site, sig, resolved, armed, reason)
    }
}
