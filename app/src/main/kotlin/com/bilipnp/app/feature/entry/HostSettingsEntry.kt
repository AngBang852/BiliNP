package com.bilipnp.app.feature.entry

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.bilipnp.app.core.config.MenuContract
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.ui.nativeui.NativeMenuDialog
import com.bilipnp.app.feature.entry.menu.MenuKit
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 宿主内设置入口（§4.3，语义独立重写自 bili-part-fix `SettingsInjection.java`）。
 *
 * 真实形态（架构评审 A7 修正）：**劫持宿主设置子页**，不是"打开模块设置"——
 * 在根设置 Fragment 插一条原生 Preference，其 `setFragment` 指向宿主自己的
 * `PlaySettingPrefFragment` 类，再用一个模块私有 extras 标记该子页实例；
 * 子页 `onCreatePreferences` 里发现标记就**原子换入** [ModuleMenu]。
 *
 * 锚点（7.4.0 已签名级核验在位，见 `docs/阶段记录-2026-10-13.md`）：
 * - `com.bilibili.app.preferences.BiliPreferencesActivity$BiliPreferencesFragment`（根）
 * - `com.bilibili.app.preferences.fragment/PlaySettingPrefFragment`（子页）
 * - 两者都**自己声明**了 `onCreatePreferences(Landroid/os/Bundle;Ljava/lang/String;)V`
 *   （access 0x0001 PUBLIC），所以 `getDeclaredMethod` 不会抛。
 *
 * ★ 2026-10-13 第二轮加固（用户反馈"没有看到入口"）—— 从「一个装钩点」扩成四路：
 * 0. 子页具体方法（菜单换入）
 * 1. 根 Fragment 具体方法（插入口 / 直接开菜单）
 * 2. 根 Fragment `onResume` **安全网**：`onCreatePreferences` 早于本钩安装、
 *    或首轮注入因任何瞬态原因失败时，回到前台再补一次（注入是幂等的）
 * 3. `PreferenceFragmentCompat` **基类兜底**：宿主将来改了设置 Fragment 类名也能接住。
 *    ★ 2026-10-16 真机验收修正：基类上的 `onCreatePreferences(Bundle, String)` 是 **abstract**，
 *    LSPosed 拒挂抽象方法，故这一路改挂具体的 `onCreate(Bundle)`（详见 [findHookablePrefMethod]）。
 *
 * 纪律（对齐上游注释）：
 * 1. **先装子页钩、成功后才暴露根入口** —— 打不开的入口比没有更糟；
 * 2. 模块自建 screen 与宿主原 screen 完全隔离，任何反射步骤失败都不碰宿主偏好；
 * 3. 配置只写**模块自己的**宿主进程内 SP（`Prefs.putLocal`），不再写宿主
 *    `bili_part_fix.xml` —— 避免架构评审 A7 指出的"两套配置权威"。
 */
object HostSettingsEntry {

    private const val ROOT_FRAGMENT =
        "com.bilibili.app.preferences.BiliPreferencesActivity\$BiliPreferencesFragment"
    internal const val SUBPAGE_FRAGMENT =
        "com.bilibili.app.preferences.fragment.PlaySettingPrefFragment"
    private const val BASE_FRAGMENT = "androidx.preference.PreferenceFragmentCompat"

    /**
     * 宿主设置页的入口。
     *
     * ★★ 2026-12-04 修正注释（审核 P1-57 曾按旧注释认为代码与设计冲突）。
     *
     * 历史：2026-10-21 用户说过「把设置里的入口去掉吧，只要外面我的页的入口就行了」，
     * 当时这一段注释就写下了"不再往宿主根设置屏插 bilipnp_entry 行"。
     *
     * 现状（用户 2026-12-04 明确）：「**两个入口同时存在，我的页和设置页**」——
     * 所以 [onRootScreen] 里仍然调用 [addRootEntry]，与这段旧注释并不矛盾，
     * 是注释过期了。
     *
     * 两条入口并存：
     * - **设置页**：`onRootScreen` → `addRootEntry` 往宿主根屏插一条入口行；
     * - **我的页**：`MineEntryFeature` 往「我的」页网格插一条。
     *
     * 两者最终都走 —— `MenuContract.openMenuIntent()`（带 `EXTRA_OPEN_MENU`）→ 宿主设置 Activity
     * → [wantOpenMenu] 命中 → [swapToMenu] 把根屏换成模块菜单。
     * 子页（首页/播放器/我的页…）仍复用宿主 `SUBPAGE_FRAGMENT` 承载，所以 site0/3/4/5 四个钩子全部保留。
     */

    /** 标记「这个子页实例归模块所有」。宿主会把它从 `Preference.getExtras()` 复制进 Fragment arguments。 */
    internal const val ARG_MODULE_SUBPAGE = "com.bilipnp.app.moduleSettings"

    /** 子页要渲染哪个功能（null/缺省 = 模块主菜单总览）。 */
    internal const val ARG_FEATURE = "com.bilipnp.app.feature"

    private const val SITE_SUBPAGE = 0
    private const val SITE_ROOT = 1
    private const val SITE_ROOT_RESUME = 2
    private const val SITE_BASE = 3
    private const val SITE_TREE = 4

    /**
     * ★ 2026-10-17 新增：**模块页面的 `onResume` 重挂点击**。
     *
     * 用户真机复验（m00268）原话：「也就点重启每次都有反应，其他也就首次点能进子页，后面点无反应。」
     * 结合 01:02 版日志（`_scratch\bilipnp.log` 行 18549/18594 各一次
     * `wire: row clicks attached … clickListeners=16/15`，之后 22 行
     * `nav click: … selfNav=false` 无一次 `wire: nav self click`）可以确定：
     * 菜单**首次**填好时挂上了点击，但从子页返回根菜单 / 重进同一个子页时，
     * 宿主复用的是**同一个 Fragment 实例**（`swapToMenu` 走 `re-swap skipped` 分支、
     * 连 `onCreatePreferences` 都不会再调），RecyclerView 却是**新建的 View** ——
     * 新行被适配器绑定时拿到的是宿主自己的 OnClickListener，我们此前的挂接既不发生、
     * 也没人提醒 ⇒ 整页静默。唯一能接住"回到这个页面"的稳定时机就是 `onResume`。
     */
    private const val SITE_RESUME = 5

    private const val F = HookRegistry.FEATURE_ENTRY

    /**
     * 给列表行打的「已挂点击」标记用的 View tag id（自定义值，避开宿主自己的 tag）。
     *
     * ★ 2026-10-17：**tag 的值就是那一行绑定的 Preference 对象本身**（原来存一个 `HOOKED` 哨兵）。
     * 这样重挂时不必再反射 `getChildAdapterPosition` + `getKey` 去反查是哪一行，
     * 直接 `child.getTag(HOST_ROW_TAG)` 拿回来复用 —— 滚屏时的反射开销就是这么降下来的。
     * detach 时清 tag（见 [attachChildAttachHook]），所以复用重绑过的 child 不会被旧值污染。
     */
    private val HOST_ROW_TAG = "bilipnp_hooked".hashCode()

    /** 宿主里 androidx.preference.Preference 的 Class，用于判定 ViewHolder 字段/取值是否为偏好对象。 */
    private val PREFERENCE_CLASS: Class<*>? =
        runCatching {
            // ★ 用**模块自己的 ClassLoader**（LSPosed 给的合并加载器，能看见宿主类）。
            //   原来传 `null`（bootstrap）—— androidx.preference 不在 boot classpath 上，
            //   必然拿到 null，于是 preferenceFromHolder 永远早退、交叉校验形同虚设。
            Class.forName("androidx.preference.Preference", false, HostSettingsEntry::class.java.classLoader)
        }.getOrNull()

    /** [findHookablePrefMethod] 的候选方法名与参数表，按优先级排列。 */
    private val PREF_HOOK_NAMES = arrayOf("onCreatePreferences", "onCreate")
    private val PREF_HOOK_PARAMS = arrayOf(
        arrayOf<Class<*>>(Bundle::class.java, String::class.java),
        arrayOf<Class<*>>(Bundle::class.java),
    )

    /**
     * 已经换入过模块菜单的 **"实例 : 页面"** 键集合。
     *
     * 同一个实例会被多个站点先后命中（site0 子页 `onCreatePreferences`、site3 基类
     * `onCreate`），重复换入等于在适配器绑定之后重建整屏 —— 见 [swapToMenu] 的注释。
     *
     * ★ 2026-10-17：键从「Fragment 实例」改成「实例 identityHashCode + 页面 featureId」。
     * 宿主返回根菜单时复用同一个实例，只用实例做键会把"重进同一个页"误判成重复换入，
     * 于是菜单不重填、点击静默（真机"只有首次能点"的现象）。
     * 集合用普通 HashSet 即可：键是字符串快照，不持有 Fragment 引用，不会泄漏。
     */
    private val swappedKeys: MutableSet<String> = HashSet()

    /**
     * 每个宿主 RecyclerView → 它当前的 `rewire()` 闭包。
     *
     * `wireRowClicks` 每次调用都会重建 `flat` 表并刷新这里的闭包，child-attach 代理
     * 只挂一次但永远调用到最新闭包 —— 这样返回 / 滚动导致的重绑不会再丢监听器。
     * 用 WeakHashMap：RecyclerView 被回收时闭包跟着走，不会攒住已销毁的 Fragment。
     */
    private val attachedRewire: MutableMap<View, () -> Unit> =
        java.util.WeakHashMap()

    /**
     * 展平结果缓存（★ 2026-10-17 流畅度修复）。
     *
     * [PrefKit.flatten] 要把整棵 Preference 树递归走一遍反射（每行 2~3 次方法调用 + 类型判断）。
     * 而 [wireRowClicks] 一次进页会被调好几次（首次挂 + child-attach 去抖后的重挂 + 布局回调），
     * 一屏 37~50 行 ⇒ 同一屏反复展平几十上百次反射，是"反应流畅度不太行"的来源之一。
     *
     * 行内容只在 [swapToMenu] 里增删，所以缓存只在**换成另一屏**时失效（比较 PreferenceScreen 实例）。
     */
    private var flatCacheScreen: Any? = null
    private var flatCache: List<Any?> = emptyList()

    /**
     * 已挂过点击的 RecyclerView → 对应的宿主 Fragment（★ 2026-10-17 流畅度修复）。
     *
     * 同一屏会被 **site0 / site2 / site5 各 schedule 一次** [scheduleRowClickWiring]，真机日志里
     * 每进一页都正好出现 3 条 `wire: row clicks attached` —— 等于整表（21~50 行）重复挂 3 遍，
     * 每遍都要走 adapter position + 反射拿 Preference + `setOnClickListener`。
     * 重绑（宿主复用 itemView 覆盖监听器）本来就由 child-attach 去抖钩子 + 布局回调负责，
     * 所以这里对**同一个 rv + 同一个页面**只做第一次全表首挂。
     * 用 WeakHashMap：rv 被回收时记录跟着走；[swapToMenu] 换页时整表清空（行集合变了，必须重挂）。
     */
    private val wiredRvs: MutableMap<View, Any?> = java.util.WeakHashMap()


    fun install(xp: XposedInterface, cl: ClassLoader, appContext: Context) {
        val rootCls = load(ROOT_FRAGMENT, cl)
        val subCls = load(SUBPAGE_FRAGMENT, cl)
        val baseCls = load(BASE_FRAGMENT, cl)

        // 锚点解析结果先落一条：没有这条日志，"没入口"就无法区分"钩没装"和"没走到"
        Logger.i(
            "entry",
            "anchors root=${rootCls != null} subpage=${subCls != null} base=${baseCls != null} pkg=${appContext.packageName}",
        )

        // ---- site 0：子页（菜单换入） ------------------------------------------
        var subArmed = false
        if (subCls != null) {
            subArmed = hookPref(
                xp, subCls, SITE_SUBPAGE, "$SUBPAGE_FRAGMENT#onCreatePreferences",
            ) { frag -> onAnyFragment(frag, cl, appContext) }
        }
        HookRegistry.register(
            F, SITE_SUBPAGE, "$SUBPAGE_FRAGMENT#onCreatePreferences", subCls != null, subArmed,
            if (subArmed) "module menu swaps in on marked instances" else "subpage hook not armed",
        )

        // ---- site 1：根屏（只做「被点名打开」这一件事） ---------------------------
        // ★ 2026-10-21 用户定案：「把设置里的入口去掉，只要外面我的页的入口」——
        //   这里**不再插入口行**，只在宿主设置页带着 `EXTRA_OPEN_MENU` 打开时把根屏换成模块菜单
        //   （「我的」页入口 / 模块 App 的「打开模块菜单」走的就是这条路）。
        var rootArmed = false
        if (rootCls != null && subArmed) {
            rootArmed = hookPref(
                xp, rootCls, SITE_ROOT, "$ROOT_FRAGMENT#onCreatePreferences",
            ) { frag -> onRootScreen(frag, cl, appContext) }
        }
        HookRegistry.register(
            F, SITE_ROOT, "$ROOT_FRAGMENT#onCreatePreferences", rootCls != null, rootArmed,
            when {
                !subArmed -> "subpage hook failed; root menu swap deliberately NOT exposed"
                rootArmed -> "root screen swapped only when opened via EXTRA_OPEN_MENU (no entry row injected)"
                else -> "root hook not armed"
            },
        )

        // ---- site 2：onResume 安全网（幂等补注入） --------------------------------
        var resumeArmed = false
        if (rootCls != null) {
            resumeArmed = runCatching {
                val m = rootCls.getDeclaredMethod("onResume")
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_ROOT_RESUME, "$ROOT_FRAGMENT#onResume"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching { onRootScreen(chain.thisObject, cl, appContext) }
                            .onFailure { Logger.w("entry", "resume: ${it.javaClass.simpleName}") }
                        r
                    }
                true
            }.getOrElse {
                Logger.w("entry", "resume hook failed: ${it.javaClass.simpleName}")
                false
            }
        }
        HookRegistry.register(
            F, SITE_ROOT_RESUME, "$ROOT_FRAGMENT#onResume", rootCls != null, resumeArmed,
            if (resumeArmed) "entry re-checked on resume (idempotent)" else "onResume safety net not armed",
        )

        // ---- site 3：基类兜底（宿主换类名也能接住） --------------------------------
        var baseArmed = false
        if (baseCls != null) {
            baseArmed = hookPref(
                xp, baseCls, SITE_BASE, "$BASE_FRAGMENT#onCreate",
            ) { frag -> onAnyFragment(frag, cl, appContext) }
        }
        HookRegistry.register(
            F, SITE_BASE, "$BASE_FRAGMENT#onCreate", baseCls != null, baseArmed,
            if (baseArmed) {
                "base-class fallback armed on PreferenceFragmentCompat#onCreate(Bundle) (onCreatePreferences is abstract and cannot be hooked)"
            } else {
                "base-class fallback not armed"
            },
        )

        // ---- site 4：点击兜底（框架级 onPreferenceTreeClick） ----------------------
        // 2026-10-16 用户 m01204/m01308「菜单里的项目怎么都点不进去了」。
        // 真机日志证明：挂在 nav 行上的 OnPreferenceClickListener 一次都没被调用过
        // （没有任何 `nav click:` 行），即点击没有走到 Preference.performClick()。
        // 与其猜宿主拦截在哪一层，这里直接挂框架自己的 `onPreferenceTreeClick(Preference)`
        // —— androidx.preference 的具体方法，宿主子页没有覆写它（`PlaySettingPrefFragment`
        // 反编译只有 5 个方法，见 `_scratch\dxq.py method`），所以它一定会被执行。
        // 命中本模块的 bilipnp_* 行就自己换页并 return true（跳过宿主原有链路），
        // 其余行原样放行。无论点击从哪条路径进来，这里都会留下一条日志。
        var treeArmed = false
        // ★ 2026-10-16 真机日志暴露：site4 上报 MISSED 时**没有任何** `site4 hook failed` 行，
        //   说明失败发生在 runCatching **之前**（`prefCls == null`）。原来只写死一句
        //   "tree-click fallback not armed"，查不出到底是哪个类没解析出来 —— 这里把
        //   baseCls / prefCls 的解析结果与异常原文一起写进 HookRegistry 的 reason。
        var treeNote = ""
        // ★★ 真机根因（2026-10-16，site4 一直 MISSED）：本文件的 `load(name, cl)` 是
        //   `Class.forName(name, …)`，**不做包名补全**（和 `PrefKit.load(simple, cl)` 不同，
        //   后者会补 `androidx.preference.`）。原来写成 `load("Preference", cl)` →
        //   `Class.forName("Preference")` 必然 ClassNotFoundException → prefCls=null →
        //   runCatching **根本没进**（所以连 "site4 hook failed" 都不打），只剩一句
        //   "tree-click fallback not armed"。这里改成全限定名。
        val prefFqcn = "androidx.preference.Preference"
        val prefCls = load(prefFqcn, cl) ?: load(prefFqcn, baseCls?.classLoader ?: cl)
        if (baseCls == null) treeNote = "baseCls=null ($BASE_FRAGMENT not resolvable)"
        if (prefCls == null) {
            treeNote += " prefCls=null ($prefFqcn not resolvable via ${cl.javaClass.simpleName})"
        }
        if (baseCls != null && prefCls != null) {
            treeArmed = runCatching {
                val m = baseCls.getDeclaredMethod("onPreferenceTreeClick", prefCls)
                if (Modifier.isAbstract(m.modifiers)) error("abstract onPreferenceTreeClick")
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_TREE, "$BASE_FRAGMENT#onPreferenceTreeClick"))
                    .intercept { chain ->
                        val pref = chain.args.firstOrNull()
                        val key = pref?.let { PrefKit.call(it, "getKey") as? String }
                        val title = pref?.let { (PrefKit.call(it, "getTitle") as? CharSequence)?.toString() }
                        Logger.i("entry", "tree click: key=$key title=$title")
                        // ★ 2026-11-25 真机日志：点「哔哩NP」入口行只留一条 tree click 就没了 ——
                        //   这行的 OnPreferenceClickListener 没挂上（addRootEntry 早退于
                        //   findPreference != null），默认链路又没有 fragment → 什么都不发生。
                        //   这里直接在框架级 onPreferenceTreeClick 里兜住入口行，点必进模块菜单。
                        if (key == "bilinp_entry") {
                            val owner = PrefKit.call(chain.thisObject, "getActivity") as? android.app.Activity
                            NativeMenuDialog.show(owner ?: pref?.let { PrefKit.call(it, "getContext") as? Context }, cl)
                            return@intercept true
                        }
                        var handled = false
                        if (key != null && key.startsWith("bilipnp_nav")) {
                            val frag = PrefKit.call(pref, "getFragment") as? String
                            val extras = PrefKit.call(pref, "getExtras") as? Bundle
                            val map = LinkedHashMap<String, Any>()
                            if (extras != null) {
                                if (extras.containsKey(ARG_MODULE_SUBPAGE)) {
                                    map[ARG_MODULE_SUBPAGE] = extras.getBoolean(ARG_MODULE_SUBPAGE)
                                }
                                if (extras.containsKey(ARG_FEATURE)) {
                                    map[ARG_FEATURE] = extras.getString(ARG_FEATURE) ?: ""
                                }
                            }
                            handled = frag != null && PrefKit.navigate(chain.thisObject, frag, map)
                        }
                        if (handled) true else chain.proceed()
                    }
                true
            }.getOrElse {
                treeNote = "${it.javaClass.name}: ${it.message}"
                Logger.w("entry", "site$SITE_TREE hook failed: ${it.javaClass.simpleName}: ${it.message}")
                false
            }
        }
        HookRegistry.register(
            F, SITE_TREE, "$BASE_FRAGMENT#onPreferenceTreeClick", baseCls != null && prefCls != null, treeArmed,
            if (treeArmed) {
                "framework tree-click intercepted (every row click logs; bilipnp_nav* rows navigate via module)"
            } else {
                "tree-click fallback not armed: $treeNote"
            },
        )

        // ---- site 5：模块页面 onResume 重挂点击（2026-10-17 新增）------------------
        // 见 `SITE_RESUME` 的 KDoc（用户 m00268 原话「首次点能进子页，后面点无反应」）。
        // 宿主返回/重进时**复用同一个 Fragment 实例**：不走 site0 的 `onCreatePreferences`、
        // 也不走 site3 的 `onCreate(Bundle)`，而 `swapToMenu` 又被 `re-swap skipped` 短路
        // ⇒ 没有任何地方会去重挂点击（旧 RecyclerView 上的 child-attach 代理随旧 View 一起没了），
        // 新页面的行拿到的是宿主自己的 OnClickListener ⇒ 整页静默。
        // `onResume` 是唯一稳定会走到、且每次"回到这个页面"都会走的时机。
        var resumeWireArmed = false
        var resumeWireNote = ""
        if (baseCls == null) {
            resumeWireNote = "baseCls=null ($BASE_FRAGMENT not resolvable)"
        } else {
            resumeWireArmed = runCatching {
                // ★ 首次真机验证（2026-10-17 01:15 版，日志行 20474）：
                //   `site5 hook failed: NoSuchMethodException: androidx.preference.PreferenceFragmentCompat.onResume []`
                //   —— `PreferenceFragmentCompat` **自己不声明** `onResume`（它不覆写），
                //   `getDeclaredMethod` 只在本类里找，所以必然抛 NoSuchMethodException。
                //   必须退到 `getMethod`（沿继承链找到 `androidx.fragment.app.Fragment#onResume`）。
                //   挂框架基类没问题：子类不覆写就一定会走到，回调里我们只对**本模块页面**动手。
                val m = runCatching { baseCls.getDeclaredMethod("onResume") }
                    .getOrElse { baseCls.getMethod("onResume") }
                if (Modifier.isAbstract(m.modifiers)) error("abstract onResume")
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_RESUME, "${m.declaringClass.name}#onResume"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching { onModulePageResume(chain.thisObject) }
                            .onFailure {
                                Logger.w("entry", "resume: re-wire threw ${it.javaClass.simpleName}: ${it.message}")
                            }
                        r
                    }
                true
            }.getOrElse {
                resumeWireNote = "${it.javaClass.name}: ${it.message}"
                Logger.w("entry", "site$SITE_RESUME hook failed: ${it.javaClass.simpleName}: ${it.message}")
                false
            }
        }
        HookRegistry.register(
            F, SITE_RESUME, "$BASE_FRAGMENT#onResume(→Fragment#onResume)", baseCls != null, resumeWireArmed,
            if (resumeWireArmed) {
                "module page onResume -> row clicks re-wired (fixes 'back to menu then nothing responds')"
            } else {
                "resume re-wire not armed: $resumeWireNote"
            },
        )

        Logger.i("entry", HookRegistry.report())
    }

    // ---- 装钩 ------------------------------------------------------------------

    /**
     * 按优先级挑一个**真的能挂**的方法。
     *
     * ★ 2026-10-16 真机验收定位到的 site3 长期 `MISSED` 根因：
     * `getDeclaredMethod("onCreatePreferences", Bundle, String)` 在宿主**具体** Fragment 上拿得到
     * 具体方法，但在基类 `androidx.preference.PreferenceFragmentCompat` 上它是 **abstract**，
     * 交给 LSPosed 会抛 `IllegalArgumentException: Cannot hook abstract methods: public abstract void
     * androidx.preference.PreferenceFragmentCompat.onCreatePreferences(android.os.Bundle,java.lang.String)`。
     * 此前日志只打异常**类名**（没打 message），所以一直只能看到 `site3 hook failed: IllegalArgumentException`。
     *
     * 现在：按「两参 onCreatePreferences → 一参 onCreatePreferences → onCreate(Bundle)」顺序找，
     * **跳过 abstract 方法**。基类上唯一的具体入口就是 `onCreate(Bundle)`，它内部会调用
     * `onCreatePreferences`，因此 `chain.proceed()` 返回时偏好已经建好，与原来挂两参方法的时机等价。
     */
    private fun findHookablePrefMethod(cls: Class<*>): Method? {
        for (name in PREF_HOOK_NAMES) {
            for (params in PREF_HOOK_PARAMS) {
                val m = runCatching { cls.getDeclaredMethod(name, *params) }.getOrNull() ?: continue
                if (Modifier.isAbstract(m.modifiers)) continue
                return m
            }
        }
        return null
    }

    private fun hookPref(
        xp: XposedInterface,
        cls: Class<*>,
        siteIndex: Int,
        sig: String,
        action: (Any) -> Unit,
    ): Boolean = runCatching {
        val m = findHookablePrefMethod(cls)
            ?: error("no concrete onCreatePreferences/onCreate on ${cls.name}")
        xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, siteIndex, sig))
            .intercept { chain ->
                val r = chain.proceed()
                runCatching { action(chain.thisObject) }
                    .onFailure { Logger.w("entry", "site$siteIndex action: ${it.javaClass.simpleName}: ${it.message}") }
                r
            }
        true
    }.getOrElse {
        // 真机日志里只出现 "site3 hook failed: IllegalArgumentException" 时无法定位到具体方法 ——
        // 必须把 message 一起打出来（7.4.0 + Android 16 上 site3 曾因此长期无从排查）。
        Logger.w("entry", "site$siteIndex hook failed: ${it.javaClass.simpleName}: ${it.message}")
        false
    }

    // ---- 分派 ------------------------------------------------------------------

    /**
     * 根设置屏：**只在被点名打开时**整屏换成模块菜单；否则一个字节都不动。
     *
     * ★ 2026-10-21 用户定案：「把设置里的入口去掉吧，只要外面我的页的入口就行了。」
     * 所以这里**不再**走 `addRootEntry()`（往宿主设置页插「哔哩NP」那条行）——
     * 模块菜单的唯一入口是「我的」页（`MineEntryFeature`）与模块 App 的「打开模块菜单」，
     * 两者都经 `MenuContract.openMenuIntent()` → `EXTRA_OPEN_MENU` → [wantOpenMenu]。
     * 宿主设置页本身保持原样，**不留任何模块痕迹**。
     */
    private val addedScreens: MutableSet<Any> = java.util.Collections.synchronizedSet(
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>()),
    )

    private fun addRootEntry(fragment: Any, appContext: Context) {
        val screen = PrefKit.call(fragment, "getPreferenceScreen") ?: return
        if (addedScreens.contains(screen)) return
        if (runCatching {
                screen.javaClass.getMethod("findPreference", CharSequence::class.java)
                    .invoke(screen, "bilinp_entry")
            }.getOrNull() != null
        ) return
        val prefCls = runCatching {
            Class.forName("androidx.preference.Preference", false, fragment.javaClass.classLoader)
        }.getOrNull() ?: return
        val ctx = runCatching {
            fragment.javaClass.getMethod("getContext").invoke(fragment) as? Context
        }.getOrNull() ?: appContext
        val pref = runCatching {
            prefCls.getConstructor(Context::class.java).newInstance(ctx)
        }.getOrNull() ?: return
        runCatching { prefCls.getMethod("setKey", String::class.java).invoke(pref, "bilinp_entry") }
        runCatching { prefCls.getMethod("setTitle", CharSequence::class.java).invoke(pref, "哔哩NP") }
        runCatching { prefCls.getMethod("setOrder", Integer.TYPE).invoke(pref, -1000) }
        runCatching {
            val res = appContext.resources
            val pkg = "tv.danmaku.bili"
            val layout = res.getIdentifier("bili_app_layout_preference", "layout", pkg)
            val widget = res.getIdentifier(
                "bili_app_layout_preference_widget_intent_indicator", "layout", pkg,
            )
            if (layout != 0) prefCls.getMethod("setLayoutResource", Integer.TYPE).invoke(pref, layout)
            if (widget != 0) prefCls.getMethod("setWidgetLayoutResource", Integer.TYPE).invoke(pref, widget)
        }
        runCatching {
            val bytes = android.util.Base64.decode(EntryIcon.PNG_BASE64, android.util.Base64.DEFAULT)
            val raw = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (raw != null) {
                val side = (24 * appContext.resources.displayMetrics.density).toInt().coerceAtLeast(24)
                val bmp = android.graphics.Bitmap.createScaledBitmap(raw, side, side, true)
                if (bmp !== raw) raw.recycle()
                prefCls.getMethod("setIcon", android.graphics.drawable.Drawable::class.java)
                    .invoke(pref, android.graphics.drawable.BitmapDrawable(appContext.resources, bmp))
            }
        }
        runCatching {
            val setter = prefCls.methods.first { it.name == "setOnPreferenceClickListener" &&
                it.parameterTypes.size == 1 && it.parameterTypes[0].isInterface }
            val listener = setter.parameterTypes[0]
            val proxy = java.lang.reflect.Proxy.newProxyInstance(listener.classLoader, arrayOf(listener)) { obj, method, args ->
                when (method.name) {
                    "equals" -> obj === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(obj)
                    "toString" -> "BiliNP web menu entry"
                    else -> {
                        NativeMenuDialog.show((PrefKit.call(fragment, "getActivity") as? Context) ?: ctx, ctx.classLoader)
                        true // Only consume the module's own row.
                    }
                }
            }
            setter.invoke(pref, proxy)
        }
        runCatching {
            // main_preferences.xml：第一个分组是 BLPreferenceCategory（账号资料所在灰卡）
            var target: Any? = screen
            val cc = screen.javaClass.getMethod("getPreferenceCount").invoke(screen) as Int
            for (ii in 0 until cc) {
                val p0 = screen.javaClass.getMethod("getPreference", Int::class.javaPrimitiveType)
                    .invoke(screen, ii) ?: continue
                if (p0.javaClass.name.contains("BLPreferenceCategory")) { target = p0; break }
            }
            target!!.javaClass.getMethod("addPreference", prefCls).invoke(target, pref)
            addedScreens.add(screen)
            Logger.i("entry", "root entry added into " + target!!.javaClass.simpleName)
        }
    }

    private fun onRootScreen(fragment: Any, cl: ClassLoader, appContext: Context) {
        runCatching { addRootEntry(fragment, appContext) }
        if (!wantOpenMenu(fragment)) return
        // Multiple create/resume callbacks reach this point. Consume a legacy explicit request before launch.
        val activity = PrefKit.call(fragment, "getActivity") as? android.app.Activity ?: return
        activity.intent?.removeExtra(MenuContract.EXTRA_OPEN_MENU)
        swapToMenu(fragment, cl, appContext, replaceRoot = true, featureId = null)
    }

    private fun onAnyFragment(fragment: Any, cl: ClassLoader, appContext: Context) {
        when {
            isMarkedSubpage(fragment) -> {
                // 取证：extras 有没有真的送达（历史疑点：nav 行点了没反应，可能是
                // ARG_FEATURE 丢失导致每行都打开 page=root，看起来"页面没变化"）。
                val args = PrefKit.call(fragment, "getArguments") as? Bundle
                Logger.i(
                    "entry",
                    "marked subpage args=${args?.keySet()?.joinToString(",") ?: "<null>"}" +
                        " feature=${args?.getString(ARG_FEATURE) ?: "<null>"}",
                )
                swapToMenu(fragment, cl, appContext, replaceRoot = false, featureId = argFeature(fragment))
            }
            fragment.javaClass.name == ROOT_FRAGMENT -> onRootScreen(fragment, cl, appContext)
            else -> Unit
        }
    }

    /**
     * 递归打印该屏的**渲染顺序**（分组标题 + 其子项 + 摘要），用于确认真机上的真实顺序。
     *
     * ★ 2026-10-16：原实现只打印 PreferenceScreen 的**顶层**条目，
     * `PreferenceCategory` 的子项一行都不打 —— 上一轮真机验收就是因此漏判了
     * 「分组内容到底渲染成什么顺序」（用户 m01075-2 反馈的正是这个问题）。
     */
    private fun dumpScreen(screen: Any) {
        val cl = screen.javaClass.classLoader ?: ClassLoader.getSystemClassLoader()
        fun walk(node: Any, depth: Int, label: String) {
            val key = PrefKit.call(node, "getKey")
            val title = PrefKit.call(node, "getTitle")
            val summary = PrefKit.call(node, "getSummary")
            Logger.i(
                "entry",
                "  ".repeat(depth + 1) + "$label ${node.javaClass.simpleName}" +
                    " key='${key ?: "<null>"}' title='${title ?: "<NULL>"}'" +
                    (if (summary == null) "" else " summary='$summary'"),
            )
            for (i in 0 until PrefKit.childCount(node, cl)) {
                PrefKit.childAt(node, cl, i)?.let { walk(it, depth + 1, "[$i]") }
            }
        }
        val n = (PrefKit.call(screen, "getPreferenceCount") as? Int) ?: return
        Logger.i("entry", "screen dump: top-level=$n")
        for (i in 0 until n) {
            PrefKit.call(screen, "getPreference", i)?.let { walk(it, 0, "[$i]") }
        }
    }

    /**
     * 把模块菜单换进**该 Fragment 实例自己的 PreferenceScreen**。
     *
     * ★ 2026-10-13 真机修正：不再自建 PreferenceScreen（7.4.0 没有
     * `PreferenceManager.createPreferenceScreen`，自建必然失败 → 整屏为空，
     * 用户看到的就是「点了入口没反应」）。改为清空宿主该实例的屏再填充模块条目；
     * 宿主每个页面实例都会重新建屏，所以不影响其它设置页。
     */
    private fun swapToMenu(
        fragment: Any,
        cl: ClassLoader,
        appContext: Context,
        replaceRoot: Boolean,
        featureId: String?,
    ) {
        val context = (PrefKit.call(fragment, "requireContext") as? Context) ?: appContext
        val screen = PrefKit.call(fragment, "getPreferenceScreen")
        if (screen == null) {
            Logger.w("entry", "fragment has no PreferenceScreen; menu not swapped in")
            return
        }
        if (NativeMenuDialog.show(context, cl)) {
            PrefKit.hostRef = fragment
            return
        }
        Logger.e("entry", "original web ui menu failed to open")
        // ★★ 2026-12-04 修（审核 P1-58）：原来这里只打一行 log 就 return ——
        //   宿主设置页的屏没被填充、原生菜单也没起来，用户看到的就是「点了入口没反应」。
        //   现在至少给一句可见反馈，别让失败完全无声。
        runCatching {
            android.widget.Toast.makeText(
                context,
                "模块菜单打开失败，请重试；仍然不行就重启 B 站",
                android.widget.Toast.LENGTH_LONG,
            ).show()
        }

    }



    // ---- 列表点击兜底（2026-10-16 真机「点哪一行都没反应」根治） ------------------

    /**
     * 给宿主列表的每一行**自己挂点击**，点下去直接调该行对应的 `Preference.performClick()`。
     *
     * 为什么需要（2026-10-16 真机取证）：进入模块菜单后，用户的所有点击在日志里**零事件** ——
     * 我们挂在 nav 行上的 `OnPreferenceClickListener` 从未被调用，说明点击根本没走到
     * `Preference.performClick()`。入口行（在**根** Fragment 上）点得通，说明框架导航本身没问题，
     * 差别只在宿主子页这一层自己接管了列表交互。所以不再依赖宿主的点击路由，直接把
     * itemView 的 `OnClickListener` 换成 `item.performClick()`。
     *
     * 换入菜单发生在 Fragment 的 `onCreate` 里，那时 `getView()` 还是 null —— 只能延迟轮询等视图建好。
     */
    private fun scheduleRowClickWiring(fragment: Any, screen: Any?) {
        // ★ 2026-10-17 真机回归根因（"只有首次进菜单能点，之后全没反应"）：
        // 这里原来有一道 `if (!wiredInstances.add(fragment)) return` 的**一次性门闩**。
        // 宿主设置页复用的是**同一个 Fragment 实例**（返回根菜单 / 再进子页都不换对象），
        // 于是第二次调用被门闩挡住直接 return，新换入的 21 行**一个监听器都没挂** ——
        // 表现就是"首次进去能点、退出再进点什么都没反应"。
        //
        // 现在不再用实例做幂等：每次换菜单都重新挂。视图级标记 `child.getTag(HOST_ROW_TAG)`
        // ★ 2026-10-17 修正：那个标记**也不再用来跳过**（宿主 `onBindViewHolder` 会把 itemView 的
        // OnClickListener 覆盖回它自己的实现，标记却留在 View 上 ⇒ 跳过就等于永久失效）。
        // 幂等靠"每次整页重设一遍"实现，代价只是一次 rewire 扫描，可忽略。
        val handler = Handler(Looper.getMainLooper())
        var tries = 0
        val r = object : Runnable {
            override fun run() {
                val view = PrefKit.call(fragment, "getView") as? View
                if (view != null) {
                    wireRowClicks(view, screen, fragment)
                    return
                }
                if (++tries < 25) handler.postDelayed(this, 120)
            }
        }
        handler.postDelayed(r, 120)
    }

    /**
     * site5 的回调：模块页面回到前台时**重挂整页点击**。
     *
     * 只处理本模块的页面（自己换入的子页 = 带 `ARG_MODULE_SUBPAGE` 标记；根页 = 带
     * `EXTRA_OPEN_MENU`），其余宿主页面一律放过，绝不动宿主自己的行为。
     */
    private fun onModulePageResume(fragment: Any) {
        val isRoot = fragment.javaClass.name == ROOT_FRAGMENT && wantOpenMenu(fragment)
        if (!isMarkedSubpage(fragment) && !isRoot) return
        // 顺手把持久宿主引用刷到当前在位实例上（页返回后旧实例可能已经不是"当前"了）。
        PrefKit.hostRef = fragment
        val screen = PrefKit.call(fragment, "getPreferenceScreen")
        Logger.i(
            "entry",
            "resume: module page ${fragment.javaClass.simpleName} — row-click re-wire scheduled " +
                "(screen=${screen?.javaClass?.simpleName ?: "<null>"})",
        )
        scheduleRowClickWiring(fragment, screen)
    }

    /**
     * 行点击的**实际处理**：模块自己决定这行干什么，不走宿主那套点击路由。
     *
     * 两种行：
     * 1. `bilipnp_nav_*` 导航行 —— 自己 `replace` 一个带 [ARG_FEATURE] 标记的
     *    [SUBPAGE_FRAGMENT]，换入对应子菜单。**不读 `pref.getFragment()`**（已被宿主污染）。
     * 2. 其它行（开关 / 循环选择 / 关于 …）—— 落回 `performClick()`，让它们自己的
     *    `OnPreferenceClickListener` 生效（这些行不依赖宿主的 fragment 路由，是安全的）。
     *
     * @return true = 已自行处理，调用方不要再走其它路径。
     */
    /**
 * 记录「这一行最后一次按下落在哪里」，供点击分发时判断「点的是开关还是行其它区域」。
 *
 * ## 演进（每版都是真机否掉后改的）
 *
 * | 版本 | 做法 | 结果 |
 * | --- | --- | --- |
 * | ① | 给行内 `CompoundButton` 挂 `OnClickListener` | 控件被 Decorator 重排 / RecyclerView 复用后监听丢失 ⇒ 失效 |
 * | ② | `itemView` 挂 `OnTouchListener`，DOWN 命中开关就返回 true 吃掉触摸 | **行的按压态/波纹没走完** ⇒ 点过之后整行变灰（用户 2026-10-22） |
 * | ③ **当前** | `OnTouchListener` **只记录坐标、永远返回 false**；由 `OnClickListener` 决定「翻开关」还是「执行行动作」 | 宿主完整处理触摸（波纹/按压/click 都正常），状态只由开关决定 |
 *
 * 这样：
 * - 宿主正常得到 DOWN/UP/CANCEL ⇒ 按压态、水波纹、点击全按原生流程走（不会留下灰底）；
 * - 点击分发时用记下的坐标现算命中区（[tryToggleSwitch]），与视图重建/复用无关。
 */
private fun wireSwitchInside(row: android.view.View, pref: Any?, hasAction: Boolean) {
    if (pref == null) return
    // 不是两态开关的行没有 isChecked —— 不必记录（宁漏勿误杀）。
    PrefKit.call(pref, "isChecked") as? Boolean ?: return
    row.setOnTouchListener { v, ev ->
        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
            lastDownAt[v] = floatArrayOf(ev.rawX, ev.rawY)
        }
        // ★ 永远不消费：宿主自己处理按压/波纹/click（消费掉会留下灰底，见 KDoc 表格 ②）。
        false
    }
}

/** 每行最后一次 DOWN 的屏幕坐标（key = 行的 itemView）。 */
private val lastDownAt =
    java.util.Collections.synchronizedMap(java.util.WeakHashMap<android.view.View, FloatArray>())

/**
 * 若这一行最后一次按下落在开关上 → 翻转开关并返回 true（调用方应停止后续处理）。
 *
 * 翻转走 `Preference.setChecked`（会触发我们注册的 OnPreferenceChangeListener → 写 Prefs），
 * 并同步控件显示。坐标取不到 / 不在开关上 = false（交给行动作）。
 */
private fun tryToggleSwitch(row: android.view.View, pref: Any?): Boolean {
    if (pref == null) return false
    val coords = lastDownAt.remove(row) ?: return false
    val btn = findCompoundButtonAt(row, coords[0], coords[1]) ?: return false
    val now = PrefKit.call(pref, "isChecked") as? Boolean ?: return false
    // ★★ 2026-12-04 修（审核 P1-57）：原来这里只做 `setChecked(next)` —— androidx 的
    //   `TwoStatePreference.setChecked()` **不会**回调 `OnPreferenceChangeListener`，
    //   而落盘正是靠那个监听器 ⇒ 用户**点开关控件本身**时，界面翻了但配置没写。
    //   （当前这条路径被原生菜单接管、实际不可达，但一旦回退到宿主 Preference 菜单就是 P0。）
    //   现在改为触发该行挂的 click 监听器 —— `PrefKit.switchRow` 里它做的就是
    //   「setChecked + applyState（落盘 + 摘要）」，与点行体完全同一条路径。
    val fired = runCatching { PrefKit.fireRowAction(pref) }.getOrDefault(false)
    if (!fired) {
        // 没有 click 监听器的老式行：退回手工翻转（只能改界面，落盘靠 change 监听器，
        // 这类行本来也不接 change，所以行为与改前一致）
        PrefKit.call(pref, "setChecked", !now)
    }
    runCatching { btn.isChecked = !now }
    Logger.i("entry", "switch toggled (hit switch): key=${PrefKit.call(pref, "getKey")} -> ${!now}")
    return true
}

/** 某行是不是「两态开关行」（有 isChecked 存取器）。 */
private fun isSwitchRow(pref: Any?): Boolean =
    pref != null && PrefKit.call(pref, "isChecked") is Boolean

/** 深度优先找行内第一个 `CompoundButton`（Switch / SwitchCompat / CheckBox 都算）。 */
private fun findCompoundButton(root: android.view.View): android.widget.CompoundButton? {
    if (root is android.widget.CompoundButton) return root
    if (root is android.view.ViewGroup) {
        for (i in 0 until root.childCount) {
            val hit = findCompoundButton(root.getChildAt(i))
            if (hit != null) return hit
        }
    }
    return null
}

/** 找屏幕坐标 (rawX, rawY) 落在哪个 `CompoundButton` 上；没有则 null。 */
private fun findCompoundButtonAt(
    root: android.view.View,
    rawX: Float,
    rawY: Float,
): android.widget.CompoundButton? {
    if (root is android.widget.CompoundButton && root.isShown) {
        val loc = IntArray(2)
        root.getLocationOnScreen(loc)
        val slop = SWITCH_HIT_SLOP
        if (rawX >= loc[0] - slop && rawX <= loc[0] + root.width + slop &&
            rawY >= loc[1] - slop && rawY <= loc[1] + root.height + slop
        ) {
            return root
        }
        return null
    }
    if (root is android.view.ViewGroup) {
        for (i in 0 until root.childCount) {
            val hit = findCompoundButtonAt(root.getChildAt(i), rawX, rawY)
            if (hit != null) return hit
        }
    }
    return null
}

/** 开关命中区外扩像素（手指按不准时留余量）。 */
private const val SWITCH_HIT_SLOP = 24

private fun selfNavigate(pref: Any, host: Any? = null): Boolean {
        val key = PrefKit.call(pref, "getKey") as? String
        val title = (PrefKit.call(pref, "getTitle") as? CharSequence)?.toString()
        // host 优先用调用方直接传进来的宿主 Fragment 实例。
        // ⚠ 真机坑（2026-10-16，第三版补丁失败原因）：`PrefKit.navHost` 那时是**瞬时全局**
        // —— `swapToMenu` 填完立刻清成 null，点击时**必然是 null**，于是每次都掉进下面的
        // 回退分支，日志里全是 `-> performClick`。现在那个字段已改成**持久引用**
        // （`PrefKit.hostRef`，换菜单 / 每次 wire / 每次 resume 都刷新、永不清空），
        // 两条路（本函数的 child 回调、`PrefKit.navRow` 自己的监听器）都能拿到活的宿主。
        // 三级兜底（★ 2026-10-17 真机「返回后再点全静默」的正面修法）：
        //   ① 调用方传进来的宿主 Fragment（wire 时抓到的，最忠实）；
        //   ② `PrefKit.hostRef`（持久引用，换菜单 / wire / resume 都会刷新）；
        //   ③ **Preference 自己的 `getContext()`** —— 设置页里它就是那个 Activity，
        //      即使前两者都拿不到（实例 detach / 进程内引用过期），也一定能拿到 FragmentManager。
        val navHostRef = host ?: PrefKit.hostRef ?: PrefKit.call(pref, "getContext")
        if (key == null || !key.startsWith("bilipnp_nav") || navHostRef == null) {
            // 非导航行：交回它自己的监听器。
            // ★ 2026-10-17 诊断补强：`performClick()` 返回 void，`ok=null` 只说明「函数被调到了」，
            //   说明不了「我们的回调跑没跑」。行上到底有没有我们挂的点击监听器必须单独探一次：
            //   `clickL=false` ⇒ 这一行必然点不动，病灶在**安装点**（`listen()` 没挂上）而不是点击分发。
            val hasL = PrefKit.call(pref, "getOnPreferenceClickListener") != null
            val ok = PrefKit.callLogged("entry", pref, "performClick")
            Logger.i("entry", "wire: click key=$key title=$title clickL=$hasL -> performClick ok=$ok")
            return false
        }
        // 导航行：从 nav 行的 extras 里读模块自己的 feature 标记（宿主只覆盖 fragment，
        // extras 是模块 `navRow` 自己写进去的，仍然可信）。
        val extras = PrefKit.call(pref, "getExtras") as? Bundle
        val feature = extras?.getString(ARG_FEATURE)
        val map = LinkedHashMap<String, Any>()
        map[ARG_MODULE_SUBPAGE] = true
        if (feature != null) map[ARG_FEATURE] = feature
        val ok = PrefKit.navigate(navHostRef, SUBPAGE_FRAGMENT, map)
        Logger.i(
            "entry",
            "wire: nav self click key=$key title=$title feature=${feature ?: "<null>"} ok=$ok",
        )
        return ok
    }

    /**
     * 用**动态代理**给 RecyclerView 挂 `OnChildAttachStateChangeListener`。
     *
     * 为什么不用 lambda / 匿名类：编译期没有 `androidx.recyclerview` 依赖，
     * `RecyclerView.OnChildAttachStateChangeListener` 类型在源码里不可见。
     * 动态代理按**运行期取到的接口类型**建（`addOnChildAttachStateChangeListener` 的形参），
     * 因此不怕 R8 改这个接口名 —— 改名只会出现在日志里的 `iface=` 上。
     *
     * 回调语义：
     * - attach：有 child 挂上来 = 某一行刚被绑好 → `rewire()` 立刻接管它的点击；
     * - detach：回收 = 标记随 View 复用一起失效 → 清掉标记，下次 attach 时能重新挂。
     */
    private fun attachChildAttachHook(rv: View) {
        runCatching {
            // ★ 2026-10-17：接口**按方法签名取**（`addOnChildAttachStateChangeListener(接口)`
            // 的形参类型），不再硬编码名字 —— 宿主把 `Preference$OnPreferenceClickListener`
            // 改名导致整张菜单点不动那次已经证明：本宿主上这类嵌套名字不可信
            // （同类修正见 `PrefKit.listenerIface`）。名字只用于日志。
            val add = rv.javaClass.methods.firstOrNull {
                it.name == "addOnChildAttachStateChangeListener" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0].isInterface
            } ?: error("addOnChildAttachStateChangeListener not found on ${rv.javaClass.name}")
            val iface = add.parameterTypes[0]
            val proxy = java.lang.reflect.Proxy.newProxyInstance(
                rv.javaClass.classLoader,
                arrayOf(iface),
            ) { _, method, args ->
                when (method.name) {
                    "onChildViewAttachedToWindow" -> {
                        // ★ 2026-10-17：这里原来有一行 `wire: child attached -> rewire`。
                        //   一屏 20 行、滚动/返回重建时几十次回调 ⇒ 几十行同步写盘 + 全表重挂，
                        //   正是"流畅度不太行"的主因之一。去抖（见 requestRewire）后不再逐次打日志。
                        rewireOnce(rv)
                    }
                    "onChildViewDetachedFromWindow" -> {
                        // ★ 回收 = 这一行即将被绑定到别的 Preference 上 ⇒ 清掉标记，
                        //   下次 attach 时会走完整路径重新解析（tag 现在是 Preference 对象本身）。
                        (args?.firstOrNull() as? View)?.let { v ->
                            if (v.getTag(HOST_ROW_TAG) != null) v.setTag(HOST_ROW_TAG, null)
                        }
                    }
                }
                null
            }
            add.invoke(rv, proxy)
            Logger.i(
                "entry",
                "wire: child-attach hook armed on ${rv.javaClass.name} iface=${iface.name}",
            )
        }.getOrElse {
            Logger.w(
                "entry",
                "wire: child-attach hook failed — ${it.javaClass.simpleName}: ${it.message}",
            )
        }
    }

    /**
     * [wireRowClicks] 的**幂等外壳**：child-attach 回调统一走这里。
     *
     * 每个 RecyclerView 对应一个**活到最后的 rewire 闭包**（每次 `wireRowClicks` 都刷新它，
     * 保证用的是最新的 `flat` 表）。attach 代理只挂一次，但回调永远打到最新闭包上。
     */
    private fun rewireOnce(rv: View) {
        attachedRewire[rv]?.invoke()
    }

    /**
     * 在该视图树里找到 RecyclerView，给它的每个已绑定子项挂上 `performClick()`。
     */
    private fun wireRowClicks(root: View, screen: Any?, hostFragment: Any? = null) {
        val rv = findRecycler(root)
        if (rv == null) {
            Logger.w(
                "entry",
                "wire: no RecyclerView under fragment view; viewRoot=${root.javaClass.name} " +
                    "children=${(root as? ViewGroup)?.childCount ?: -1}",
            )
            return
        }
        // ★ 2026-10-23 根治「上下滑动排序会变 / 同一行出现两次」：
        //   宿主 PreferenceGroupAdapter 开了 setHasStableIds(true) 且列表默认带 ItemAnimator。
        //   只要行的 stable id 与上一帧不完全一致（我们重填/换页/宿主重建都会导致），
        //   RecyclerView 就把整屏当成「全部移动」，逐行播位移动画 —— 用户看到的就是顺序在跳。
        //   这里把该列表的 ItemAnimator 置 null（只影响这个设置列表，不动其它页面）。
        // ★ 2026-10-23 根治「上下滑动排序会变 / 同一行出现两次」：
        //
        //   真机证据链：
        //   ① 偏好树完全正确 —— `orders:` dump 43 项、key 唯一、order 单调；
        //      `rv probe: count=1 items=43 children=13` ⇒ 只有一个列表、没有重复的树。
        //   ② 但滚动之后屏幕上的行内容与树里的 position 对不上（`rv children:` 探针
        //      显示每条 `pos=-1` 时屏幕就已经错位）。
        //   ⇒ 问题出在 RecyclerView 的 **child 复用绑定**：宿主 `PreferenceGroupAdapter`
        //     开了 `setHasStableIds(true)`，用 `Preference.getId()` 当 item id；我们这批行
        //     是运行期 new 出来的，id 与宿主预期不一致，滚动复用后 child 就挂到了错的 position。
        //
        //   三项一起做（缺一不可）：
        //   a. 关掉 adapter 的 stable-id 契约 → 改为按 position 绑定；
        //   b. 关掉 ItemAnimator → 不做「移动」动画（动画会按 id 播，进一步放大错位）；
        //   c. 清空 ViewHolder 缓存 → 不让旧 child 参与复用。
        //   ★ 不能在这里调 `notifyDataSetChanged()`：在布局间隙调用会把所有 child 的
        //     adapter position 打成 NO_POSITION，下一帧错位更严重（上一轮实测踩到）。
        runCatching { PrefKit.hardenPreferenceList(rv) }
        // ★ 2026-10-23 复盘：**不要**在这里动 adapter 的 stable-id 契约，也不要
        //   `notifyDataSetChanged()`。
        //   真机探针（`rv children:` 每条 `pos=-1`）证明：在滚动/布局间隙调用
        //   `notifyDataSetChanged()` 会让 RecyclerView 把所有 child 的 adapter position
        //   置为 NO_POSITION，下一帧按错位的 position 重新绑定 ⇒ 屏幕上顺序乱跳、
        //   同一行出现两次。stable id 本身是稳定的（每行 id 由 [MenuKit.stampUniqueId]
        //   按内容确定性派生），不需要也不应该被关掉。

        val group = rv as? ViewGroup ?: return
        val cl = screen?.javaClass?.classLoader ?: root.javaClass.classLoader
        // androidx 的渲染顺序（含分组标题行）；adapter position 就是它的下标。
        // ★ 2026-10-17 流畅度：同一屏的展平结果**缓存**（见 [flatCacheScreen]）——
        //   `wireRowClicks` 一次进页会被调好几次，每次都重走一遍全树反射很卡。
        val flat = if (screen != null && screen === flatCacheScreen && flatCache.isNotEmpty()) {
            flatCache
        } else {
            PrefKit.flatten(screen, cl).also {
                if (screen != null) {
                    flatCacheScreen = screen
                    flatCache = it
                }
            }
        }
        Logger.i(
            "entry",
            "wire: flat prefs=${flat.size} screen=${screen?.javaClass?.name ?: "<null>"}",
        )
        // ★ 2026-10-17：每次挂点击都顺手记住**容器 id**（Fragment view 的父 ViewGroup 就是宿主
        // 放子页的槽位）。返回后再点时宿主 Fragment 的 `getView()` 可能已经 detach、拿不到 parent，
        // 有这条记录 `PrefKit.navigate` 就能继续靠 `findFragmentById` 发起事务。
        val containerId = PrefKit.rememberContainer(root)
        Logger.i("entry", "wire: container id=$containerId (from ${root.javaClass.simpleName}.parent)")
        // ★ 2026-10-17：每次挂点击都把 hostRef 刷成**当前**宿主 Fragment。
        // 这是 `PrefKit.navRow` 自己那条监听器（宿主 performClick 路由）唯一的导航依据。
        if (hostFragment != null) PrefKit.hostRef = hostFragment
        // ★ 2026-10-17 流畅度：同一屏（同 rv + 同页面）只做第一次全表首挂。
        //   后续的重绑全交给 child-attach 去抖钩子与布局回调，避免每进一页整表挂 3 遍。
        // ★ 2026-10-23 诊断：滚动后是否出现**第二个 RecyclerView**（重复行的唯一可能来源）。
        runCatching {
            val all = ArrayList<View>()
            fun collect(v: View) {
                if (v.javaClass.name.endsWith("RecyclerView")) all.add(v)
                if (v is ViewGroup) for (k in 0 until v.childCount) collect(v.getChildAt(k))
            }
            val rootView = root.rootView ?: root
            collect(rootView)
            val sb = StringBuilder("rv-all: count=").append(all.size)
            for ((i, one) in all.withIndex()) {
                val ad = PrefKit.call(one, "getAdapter")
                val items = (PrefKit.call(ad, "getItemCount") as? Int) ?: -1
                val kids = (one as? ViewGroup)?.childCount ?: -1
                val loc = IntArray(2).also { one.getLocationOnScreen(it) }
                sb.append("\n  #").append(i)
                    .append(" items=").append(items)
                    .append(" children=").append(kids)
                    .append(" y=").append(loc[1])
                    .append(" h=").append(one.height)
                    .append(" vis=").append(one.visibility)
                    .append(" adapter=").append(ad?.javaClass?.simpleName)
            }
            Logger.i("entry", sb.toString())
        }
        if (wiredRvs[rv] === hostFragment && hostFragment != null) {
            Logger.i("entry", "wire: same rv already wired for this page; skip full pass")
            return
        }
        wiredRvs[rv] = hostFragment
        var wired = 0
        // 每行只挂一次；RecyclerView 复用视图，同一 child 会被反复 rewire。
        val hooked = java.util.WeakHashMap<View, Any>()
        // 反射失败只报一次，避免布局回调刷屏（每次滚动都会触发 onLayoutChange）。
        val reported = HashSet<String>()
        // 每行坐标只报一次（按 key 去重，rewire 会被布局回调调很多次）。
        val loggedRects = HashSet<String>()

        // ★ 2026-10-17 流畅度修复：**rewire 去抖**。
        // 一次进页/返回/滚屏，RecyclerView 会连发几十个 `onChildViewAttachedToWindow` 与
        // `onLayoutChange`，原来每个都**立刻**跑一遍整表重挂（每行 `getChildAdapterPosition` +
        // `getChildViewHolder` + 扫字段 + 若干日志）⇒ 主线程被反射和 I/O 占满，
        // 用户看到的就是"反应流畅度不太行、页面切换没有动画"（动画帧都被吃掉了）。
        // 现在 60ms 内的连续请求只执行最后一个（人眼无感，开销从 N 次降到 1 次）。
        // ⚠ `requestRewire` 必须定义在 `rewire()` **之后**（Kotlin 局部函数不能前向引用）。
        val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
        var rewireQueued: Runnable? = null
        // holder 交叉校验（`getChildViewHolder` + 扫字段）只做**首轮**：它纯属诊断，
        // 却在每次 rewire 里对每行都跑一遍反射，是卡顿的另一个来源。
        var crossChecked = false

        fun note(step: String, detail: String) {
            if (reported.add(step)) Logger.w("entry", "wire: $step failed — $detail")
        }

        var firstPass = true
        fun rewire() {
            // ★ 2026-10-17 流畅度（用户 m00807「卡的不行，上下滑动都卡」）：把重挂本身计时。
            //   滚屏时 child attach 连续触发，这个函数在主线程上一秒可能跑十几次 ——
            //   以前每行要 `getChildAdapterPosition` + `getKey` 两三次反射（每次都复制
            //   `Class.getMethods()` 的 200+ 元素数组），一次 pass 就是几百次数组复制。
            //   现在：tag 命中的行直接复用（见循环内的快路径），只在真的换绑过时才解析。
            //   只在 >= 4ms 时留痕，避免刷屏。
            val tRewire = android.os.SystemClock.elapsedRealtime()
            var reused = 0
            // ① 拿 adapter（仅用于打诊断日志确认身份；不再从它取 Preference）
            //    ★ 2026-10-17 流畅度：**只在首轮取**。原来每次 rewire 都反射一次 getAdapter，
            //    而 child attach 在滚屏时会连续触发去抖 rewire，纯属浪费。
            val adapter = if (firstPass) PrefKit.callLogged("entry", rv, "getAdapter") else null
            if (firstPass && adapter == null) {
                note("getAdapter", "rv=${rv.javaClass.name} childCount=${group.childCount}")
            }
            // ★ 2026-10-20 真机崩溃根因（用户「点页面样式就崩」）：
            // ```
            // IllegalStateException: Two different ViewHolders have the same stable ID
            //   ViewHolder 1: position=2 id=0 / ViewHolder 2: position=8 id=0
            // ```
            // 宿主的 adapter 开了 `hasStableIds`，而模块建的行没有 `android:id`（getId() 恒 0）⇒ 撞 id 就崩。
            // `Preference#setId` 在新版 androidx 才有、且宿主这份不一定有；**直接关掉适配器的稳定 ID**
            // 是最稳的止血：RecyclerView 不再要求 id 唯一，动画/换页都不会因此抛异常。
            if (adapter != null) {
                runCatching { PrefKit.call(adapter, "setHasStableIds", false) }
                    .onFailure { Logger.w("entry", "setHasStableIds(false) failed: ${it.javaClass.simpleName}") }
            }
            // 第二道保险：直接关掉条目动画。上面那次崩溃发生在
            // `handleMissingPreInfoForChangeError` —— 那是**动画**路径上的错误处理；
            // 没有动画就没有 change 匹配，也就没有这条崩溃路径。菜单少一点动效，换取不崩。
            runCatching { PrefKit.call(rv, "setItemAnimator", null) }
                .onFailure { Logger.w("entry", "setItemAnimator(null) failed: ${it.javaClass.simpleName}") }
            // ② 逐子项：pos 只当**下标**用，Preference 从自己展平的列表里取。
            //    ★ 2026-10-16 真机根因：原来走 `adapter.getItem(pos)`，真机上该混淆类
            //    （androidx.preference.c）没有可反射到的 getItem(int)，`missed=21`、`wired=0`，
            //    即菜单全渲染出来却一行都点不动。改为按下标查 flat。
            var missPos = 0
            var missFlat = 0
            var byHolder = 0
            for (i in 0 until group.childCount) {
                val child = group.getChildAt(i) ?: continue
                // ★ 2026-10-17 真机根因（"返回后点什么都没反应"）：原来这里有一句
                //   `if (child.getTag(HOST_ROW_TAG) === HOOKED) continue`。
                //   宿主在 `onBindViewHolder` 里会把 itemView 的 OnClickListener **覆盖回它自己的**
                //   实现，而我们的标记留在 View 上 ⇒ "已挂过"的行其实又变回点不动，
                //   而且因为带着标记**永远被跳过**、再也补不上 —— 返回 / 滚动重绑后整页静默。
                //   现在每次都重设一遍（幂等；21 行的开销可忽略），标记只用于计数与复用诊断。
                //
                // ★ 2026-10-17 流畅度（用户 m00807「卡的不行，页面切换、上下滑动都卡」）：
                //   重挂的**唯一**目的就是重设 itemView 的 OnClickListener。没有换绑过的行
                //   （tag 里存的还是上次那个 Preference）不必再走
                //   `getChildAdapterPosition` + `getKey` + 屏幕坐标日志那一串反射 —— 直接复用 tag。
                //   滚屏时这个分支就是绝大多数，主线程开销从「每行 3 次反射」降到「一次 tag 读」。
                val tagged = child.getTag(HOST_ROW_TAG)
                if (tagged != null && hooked[child] === tagged) {
                    child.isClickable = true
                    // 快路径同样要避开 `performClick()`（它会顺手取反开关）：
                    // 「点行只执行动作」的行在这里直接调监听器。
                    val fastKey = PrefKit.call(tagged, "getKey") as? String
                    child.setOnClickListener {
                        // ★ 2026-10-22：先判「这次点击是不是落在开关上」——
                        //   是 ⇒ 只翻开关（不弹窗、不导航）；不是 ⇒ 才走行动作。
                        if (tryToggleSwitch(child, tagged)) return@setOnClickListener
                        if (PrefKit.isRowActionOnly(fastKey)) {
                            PrefKit.fireRowAction(tagged)
                            return@setOnClickListener
                        }
                        // 普通开关行：非开关区域什么都不做（用户：只能点开关才改变状态）。
                        if (isSwitchRow(tagged)) return@setOnClickListener
                        selfNavigate(tagged, hostFragment)
                    }
                    // 快路径也要给行内开关单独接点击（否则复用后又变成「点开关也弹窗」）。
                    // ★ 所有带开关的行都接（不只是弹窗行）：非开关区域不再改变状态。
                    wireSwitchInside(child, tagged, fastKey != null && PrefKit.isRowActionOnly(fastKey))
                    wired++
                    reused++
                    continue
                }

                var preference: Any? = null
                var how = "none"
                var pos = -1

                val posRaw = PrefKit.callLogged("entry", rv, "getChildAdapterPosition", child)
                if (posRaw is Number) pos = posRaw.toInt()
                if (pos < 0) missPos++

                if (pos in flat.indices) {
                    preference = flat[pos]
                    how = "flat"
                } else if (pos >= 0) {
                    missFlat++
                }

                // 交叉校验 + **宿主权威来源**：ViewHolder 里若也能取到 Preference，以它为准。
                // ★ 2026-10-17（用户 m00946「点关于是重启？点重启反而没反应？」）：
                //   行的渲染顺序由宿主适配器决定（分组/隐藏/排序、版本差异都可能让它与我们的
                //   `flatten` 深度优先顺序错位一格），只靠 `flat[pos]` 一旦错位就会
                //   **点 A 行执行 B 行的动作**。ViewHolder 里存的是宿主自己绑定的那一个
                //   Preference，天然免疫错位；`flat[pos]` 降级为找不到时的兜底。
                if (preference != null) {
                    val holder = if (crossChecked) {
                        PrefKit.call(rv, "getChildViewHolder", child)
                    } else {
                        PrefKit.callLogged("entry", rv, "getChildViewHolder", child)
                    }
                    val fromHolder = if (holder != null) preferenceFromHolder(holder) else null
                    if (fromHolder != null) {
                        byHolder++
                        if (fromHolder !== preference) {
                            note(
                                "mismatch@$pos",
                                "wire: MISMATCH pos=$pos flat='${titleOf(preference)}'" +
                                    " holder='${titleOf(fromHolder)}' —— 已改用 holder",
                            )
                        }
                        preference = fromHolder
                        how = "holder"
                    }
                }

                if (preference == null) continue

                val pref = preference
                // 屏幕坐标：没有 uiautomator（本机 `uiautomator dump` 直接 Killed）时，
                // 这是唯一能拿到「某一行在屏幕上的确切位置」的办法 —— 有了它就能
                // `adb shell input tap X Y` 精确驱动真机点击，不再靠用户手点。
                val k = PrefKit.call(pref, "getKey") as? String
                // ★ 2026-10-19：三行「开关 + 上下限输入框」在这里就地改造视图
                //   （时长 / 播放量 / 评论数；用户要求输入框和开关同一行、点一下就弹输入法）。
                if (k != null) {
                    runCatching { RangeRowDecorator.attach(child.context, child, k) }
                        .onFailure { Logger.w("entry", "range decorate: ${it.javaClass.simpleName}") }
                }
                if (loggedRects.add(k ?: "#$pos")) {
                    val loc = IntArray(2)
                    child.getLocationOnScreen(loc)
                    Logger.i(
                        "entry",
                        "wire: rect key=${k ?: "<null>"} pos=$pos src=$how xy=${loc[0]},${loc[1]} " +
                            "wh=${child.width}x${child.height}",
                    )
                }
                child.setTag(HOST_ROW_TAG, pref)
                child.isClickable = true
                // ★ 2026-10-17（用户：「菜单项和实际进的页面不符，好像都是往下移了一位」）：
                //   光知道"我们以为这行是谁"没有用 —— 必须同时记录**这一行屏幕上真正渲染出来的文字**
                //   （直接读 child 里所有 TextView 的 text），才能判定 `flat[pos]` 有没有错位。
                //   每页只打一次（`!crossChecked`）：一屏 20 来行，开销可忽略。
                if (!crossChecked) {
                    Logger.i(
                        "entry",
                        "rowview pos=$pos pref='${titleOf(pref)}' view=[${viewTexts(child).joinToString(" | ")}]",
                    )
                }
                child.setOnClickListener {
                    // ★ 2026-10-22：先判「这次点击是不是落在开关上」（坐标在 DOWN 时记下）。
                    if (tryToggleSwitch(child, pref)) return@setOnClickListener
                    // ★ 2026-10-20 用户：「点按类型过滤弹出菜单时开关也跟着变」——
                    //   这类行的点击**只能执行动作**（弹窗），不能进 `performClick()`（它会顺手取反开关）。
                    if (PrefKit.isRowActionOnly(k)) {
                        PrefKit.fireRowAction(pref)
                        return@setOnClickListener
                    }
                    // 普通开关行：非开关区域什么都不做（用户：只能点开关才改变状态）。
                    if (isSwitchRow(pref)) return@setOnClickListener
                    // ★ 2026-10-16 真机根因（第三段，最终）：**不能靠 `performClick()`**。
                    // 真机取证（pos=5，`bilipnp_nav_player` 那行）：
                    // ```
                    // wire: click pos=5 cls=androidx.preference.Preference key=bilipnp_nav_player
                    //   selectable=true enabled=true hasFragment=com.bilibili.app.preferences.fragment.PlaySettingPrefFragment
                    // wire: row clicked via flat pos=5 ok=null
                    // ```
                    // 宿主把模块 nav 行的 `getFragment()` **覆盖成了它自己的** `PlaySettingPrefFragment`，
                    // 于是 `performClick()` 里 androidx 那条「getFragment() 非空 → 开新 Fragment」的路径
                    // 去开宿主自己的页；而且这条链在宿主 `onPreferenceTreeClick` 恒返回 true 的干扰下
                    // **连我们挂在 nav 行上的 `OnPreferenceClickListener` 都走不到** —— 日志里
                    // 一次 `nav click:` 都没有，用户看到的就是「点哪一行都没反应」。
                    //
                    // 解法：模块**自己导航**，绕开宿主那套被污染的 setFragment。
                    // 这正是 [PrefKit.navigate] 存在的意义（等价于
                    // `PreferenceFragmentCompat.startPreferenceFragment`，但不经过 `onPreferenceTreeClick`）。
                    selfNavigate(pref, hostFragment)
                }
                // ★ 2026-10-22 用户：「加的开关点了弹窗弹出来了，开关没反应，要把两个分开，
                //   点开关就不要弹窗」。宿主的开关控件自己**不消费点击**（点击冒泡到 itemView），
                //   而我们把 itemView 换成了「只弹窗」，于是点开关也弹窗、开关纹丝不动。
                //   这里把行内 `CompoundButton` 单独接出来：自己消费点击并直接翻转 Preference。
                wireSwitchInside(child, pref, PrefKit.isRowActionOnly(k))
                hooked[child] = pref
                wired++
            }
            crossChecked = true
            firstPass = false
            val rewireMs = android.os.SystemClock.elapsedRealtime() - tRewire
            if (rewireMs >= 4) {
                Logger.i(
                    "entry",
                    "perf: rewire ${rewireMs}ms children=${group.childCount} wired=$wired reused=$reused",
                )
            }
            if (missPos > 0) note("getChildAdapterPosition", "missed=$missPos childCount=${group.childCount}")
            if (missFlat > 0) note("flat", "OOR=$missFlat childCount=${group.childCount} flat=${flat.size}")
            if (wired == 0) {
                note(
                    "wired0",
                    "adapter=${adapter?.javaClass?.name} flat=${flat.size} " +
                        "childCount=${group.childCount} rv=${rv.javaClass.name}",
                )
            }
        }
        // 60ms 去抖后的重挂入口（定义在 `rewire()` 之后，局部函数不能前向引用）。
        fun requestRewire() {
            if (rewireQueued != null) return
            val r = Runnable {
                rewireQueued = null
                rewire()
            }
            rewireQueued = r
            uiHandler.postDelayed(r, 60L)
        }
        // RecyclerView 复用行视图，滚一次就换一批 —— 每次布局都重挂，保证任何时候点得动。
        // ★ 2026-10-17：走 `requestRewire`（60ms 去抖），不再每次布局回调都立刻全表重挂。
        rv.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> requestRewire() }
        // ★ 2026-10-17 真机回归根因（"返回后点什么都没反应"）：
        // 宿主（7.4.0）的 preference 列表用的是自定义 `ForegroundConstraintLayout` item，
        // 点击不走 androidx 的 `onPreferenceTreeClick`，而是在 `onBindViewHolder` 里给
        // itemView 自己设 `OnClickListener`。返回 / 滚动导致重绑时，**我们的监听器会被它覆盖掉**，
        // 旧 View 上的 `HOST_ROW_TAG` 标记也随回收一起失效 —— 表现就是"首次进得去、返回后全静默"。
        //
        // 所以不能只在换菜单那一刻挂一次：每次有新 child 挂到 RecyclerView 上都要重挂。
        // `addOnChildAttachStateChangeListener` 在**每次** child attach（含复用后重新 attach、
        // 返回后重建的首屏）都会回调，比 `onLayoutChange` 更贴近"行刚被绑好"这个时刻。
        //
        // ⚠ 编译期没有 androidx.recyclerview 依赖（`RecyclerView` 类型不可见，
        // `findRecycler` 也是按类名字符串匹配的），所以这里用**动态代理**挂匿名监听器，
        // 避免引入新依赖、也避免被 R8 混淆影响。
        // 闭包先注册：child-attach 代理回调时永远打到**最新**的 rewire 上。
        attachedRewire[rv] = { requestRewire() }
        attachChildAttachHook(rv)
        rewire()
        // ★ 2026-10-17：**监听器在位统计**（同类问题不允许再隐形）。
        // 宿主 7.4.0 把 `androidx.preference.Preference` 的嵌套接口用 R8 改了名
        // （`OnPreferenceClickListener` → `Preference$d`、`OnPreferenceChangeListener` → `Preference$c`，
        // 证据 `_scratch/jadx-click/sources/androidx/preference/Preference.java:401/406/940/944`），
        // 老代码按上游名 `Class.forName` 必然 CNFE，而所有安装点都是静默调用 ——
        // 那一轮的日志里**一个字都没有**，只能靠「点了没反应」倒推了好几天。
        // 现在每次挂完点击就把「到底有多少行真的带上了监听器」打出来，一眼可判。
        var clickL = 0
        var changeL = 0
        var selectable = 0
        for (p in flat) {
            if (PrefKit.call(p, "getOnPreferenceClickListener") != null) clickL++
            if (PrefKit.call(p, "getOnPreferenceChangeListener") != null) changeL++
            if ((PrefKit.call(p, "isSelectable") as? Boolean) == true) selectable++
        }
        Logger.i(
            "entry",
            "wire: row clicks attached on ${rv.javaClass.simpleName} children=${group.childCount} " +
                "wired=$wired hookedTotal=${hooked.size} " +
                "clickListeners=$clickL changeListeners=$changeL selectable=$selectable flat=${flat.size}",
        )
    }

    /**
     * 从 RecyclerView.ViewHolder 里取出它绑定的 Preference。
     *
     * androidx 的 `PreferenceViewHolder` 系宿主实现里，`Preference` 实例是 ViewHolder 的字段，
     * 直接反射扫一遍字段比 `adapter.getItem(position)` 可靠 —— 后者依赖宿主 adapter 的类型，
     * 而宿主的 preference 列表用的是自定义 `ForegroundConstraintLayout` item 布局，
     * adapter 未必继承 androidx 的 `PreferenceGroupAdapter`（真机 `wired=0` 的成因之一）。
     */
    private fun preferenceFromHolder(holder: Any): Any? {
        val prefCls = PREFERENCE_CLASS ?: return null
        var cls: Class<*>? = holder.javaClass
        while (cls != null && cls != Any::class.java) {
            val cur: Class<*> = cls
            runCatching {
                for (f in cur.declaredFields) {
                    if (!prefCls.isAssignableFrom(f.type)) continue
                    f.isAccessible = true
                    val v = f.get(holder)
                    if (v != null) return v
                }
            }
            // 也试 getter：getPreference() / getItem()
            for (name in arrayOf("getPreference", "getItem")) {
                val v = PrefKit.call(holder, name)
                if (v != null && prefCls.isInstance(v)) return v
            }
            cls = cur.superclass
        }
        return null
    }

    /** 诊断用：这一行**屏幕上真正渲染的文字**（递归收集 child 内所有非空 TextView 文本）。 */
    private fun viewTexts(v: View): List<String> {
        val out = ArrayList<String>()
        fun walk(x: View) {
            if (x is android.widget.TextView) {
                val t = x.text?.toString()
                if (!t.isNullOrBlank()) out.add(t)
            }
            if (x is ViewGroup) {
                for (i in 0 until x.childCount) walk(x.getChildAt(i))
            }
        }
        walk(v)
        return out
    }

    /** 诊断用：拿一行/一个 Preference 的标题文案（拿不到就给类名简称）。 */
    private fun titleOf(p: Any?): String {
        if (p == null) return "<null>"
        val t = PrefKit.call(p, "getTitle") as? CharSequence
        return t?.toString() ?: "<${p.javaClass.simpleName}>"
    }

    private fun findRecycler(v: View): View? {
        if (v.javaClass.name.endsWith("RecyclerView")) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findRecycler(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    // ---- 判定 ------------------------------------------------------------------

    private fun isMarkedSubpage(fragment: Any): Boolean {
        val args = PrefKit.call(fragment, "getArguments") as? Bundle ?: return false
        return args.getBoolean(ARG_MODULE_SUBPAGE, false)
    }

    /** 子页要渲染的功能 id；缺省 = 模块主菜单总览。 */
    private fun argFeature(fragment: Any): String? =
        (PrefKit.call(fragment, "getArguments") as? Bundle)?.getString(ARG_FEATURE)

    /** 模块 App 点「打开模块菜单」→ 宿主设置 Activity 的 Intent 带 [MenuContract.EXTRA_OPEN_MENU]。 */
    private fun wantOpenMenu(fragment: Any): Boolean {
        val activity = PrefKit.call(fragment, "getActivity") ?: return false
        val intent = PrefKit.call(activity, "getIntent") ?: return false
        return (PrefKit.call(intent, "getBooleanExtra", MenuContract.EXTRA_OPEN_MENU, false) as? Boolean)
            ?: false
    }

    private fun load(name: String, cl: ClassLoader): Class<*>? =
        runCatching { Class.forName(name, false, cl) }.getOrNull()
}
