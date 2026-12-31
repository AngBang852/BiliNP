package com.bilipnp.app.feature.entry

import android.content.Context
import android.os.Bundle
import android.view.View
import com.bilipnp.app.core.config.MenuContract
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.ui.nativeui.NativeMenuDialog
import com.bilipnp.app.core.hook.IHookBridge
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 宿主内设置入口（§4.3）。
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
 * ★ 2026-10-13 第二轮加固—— 从「一个装钩点」扩成四路：
 * 0. 子页具体方法（菜单换入）
 * 1. 根 Fragment 具体方法（插入口 / 直接开菜单）
 * 2. 根 Fragment `onResume` **安全网**：`onCreatePreferences` 早于本钩安装、
 *    或首轮注入因任何瞬态原因失败时，回到前台再补一次（注入是幂等的）
 * 3. `PreferenceFragmentCompat` **基类兜底**：宿主将来改了设置 Fragment 类名也能接住。
 *    ★ 2026-10-16 真机验收修正：基类上的 `onCreatePreferences(Bundle, String)` 是 **abstract**，
 *    LSPosed 拒挂抽象方法，故这一路改挂具体的 `onCreate(Bundle)`（详见 [findHookablePrefMethod]）。
 *
 * 纪律：
 * 1. **先装子页钩、成功后才暴露根入口** —— 打不开的入口比没有更糟；
 * 2. 模块自建 screen 与宿主原 screen 完全隔离，任何反射步骤失败都不碰宿主偏好；
 * 3. 配置只写**模块自己的**宿主进程内 SP（`Prefs.putLocal`），不再写宿主
 *    其他配置文件 —— 避免架构评审 A7 指出的"两套配置权威"。
 */
object HostSettingsEntry {

    internal const val ROOT_FRAGMENT =
        "com.bilibili.app.preferences.BiliPreferencesActivity\$BiliPreferencesFragment"
    internal const val SUBPAGE_FRAGMENT =
        "com.bilibili.app.preferences.fragment.PlaySettingPrefFragment"
    private const val BASE_FRAGMENT = "androidx.preference.PreferenceFragmentCompat"

    /**
     * 宿主设置页的入口。
     *
     * ★★ 2026-12-04 修正注释（审核 P1-57 曾按旧注释认为代码与设计冲突）。
     *
     * 历史：说过「把设置里的入口去掉吧，只要外面我的页的入口就行了」，
     * 当时这一段注释就写下了"不再往宿主根设置屏插 bilipnp_entry 行"。
     *
     * 现状（-04 明确）：「**两个入口同时存在，我的页和设置页**」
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
    internal val HOST_ROW_TAG = "bilipnp_hooked".hashCode()

    /** 宿主里 androidx.preference.Preference 的 Class，用于判定 ViewHolder 字段/取值是否为偏好对象。 */
    internal val PREFERENCE_CLASS: Class<*>? =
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

    internal val attachedRewire: MutableMap<View, () -> Unit> =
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
    internal var flatCacheScreen: Any? = null
    internal var flatCache: List<Any?> = emptyList()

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
    internal val wiredRvs: MutableMap<View, Any?> = java.util.WeakHashMap()


    fun install(xp: IHookBridge, cl: ClassLoader, appContext: Context) {
        val rootCls = HostSettingsWire.load(ROOT_FRAGMENT, cl)
        val subCls = HostSettingsWire.load(SUBPAGE_FRAGMENT, cl)
        val baseCls = HostSettingsWire.load(BASE_FRAGMENT, cl)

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
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_ROOT_RESUME, "$ROOT_FRAGMENT#onResume"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching { onRootScreen(chain.thisObject!!, cl, appContext) }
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
        val prefCls = HostSettingsWire.load(prefFqcn, cl) ?: HostSettingsWire.load(prefFqcn, baseCls?.classLoader ?: cl)
        if (baseCls == null) treeNote = "baseCls=null ($BASE_FRAGMENT not resolvable)"
        if (prefCls == null) {
            treeNote += " prefCls=null ($prefFqcn not resolvable via ${cl.javaClass.simpleName})"
        }
        if (baseCls != null && prefCls != null) {
            treeArmed = runCatching {
                val m = baseCls.getDeclaredMethod("onPreferenceTreeClick", prefCls)
                if (Modifier.isAbstract(m.modifiers)) error("abstract onPreferenceTreeClick")
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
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
                            handled = frag != null && PrefKit.navigate(chain.thisObject!!, frag, map)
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
        // 见 `SITE_RESUME` 的 KDoc。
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
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_RESUME, "${m.declaringClass.name}#onResume"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching { HostSettingsWire.onModulePageResume(chain.thisObject!!) }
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
        xp: IHookBridge,
        cls: Class<*>,
        siteIndex: Int,
        sig: String,
        action: (Any) -> Unit,
    ): Boolean = runCatching {
        val m = findHookablePrefMethod(cls)
            ?: error("no concrete onCreatePreferences/onCreate on ${cls.name}")
        xp.hook(m)
            .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, siteIndex, sig))
            .intercept { chain ->
                val r = chain.proceed()
                runCatching { action(chain.thisObject!!) }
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
        runCatching { prefCls.getMethod("setTitle", CharSequence::class.java).invoke(pref, com.bilipnp.app.core.update.UpdateBadge.entryTitle(ctx, "哔哩NP")) }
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
        if (!HostSettingsWire.wantOpenMenu(fragment)) return
        // Multiple create/resume callbacks reach this point. Consume a legacy explicit request before launch.
        val activity = PrefKit.call(fragment, "getActivity") as? android.app.Activity ?: return
        activity.intent?.removeExtra(MenuContract.EXTRA_OPEN_MENU)
        swapToMenu(fragment, cl, appContext, replaceRoot = true, featureId = null)
    }

    private fun onAnyFragment(fragment: Any, cl: ClassLoader, appContext: Context) {
        when {
            HostSettingsWire.isMarkedSubpage(fragment) -> {
                // 取证：extras 有没有真的送达（历史疑点：nav 行点了没反应，可能是
                // ARG_FEATURE 丢失导致每行都打开 page=root，看起来"页面没变化"）。
                val args = PrefKit.call(fragment, "getArguments") as? Bundle
                Logger.i(
                    "entry",
                    "marked subpage args=${args?.keySet()?.joinToString(",") ?: "<null>"}" +
                        " feature=${args?.getString(ARG_FEATURE) ?: "<null>"}",
                )
                swapToMenu(fragment, cl, appContext, replaceRoot = false, featureId = HostSettingsWire.argFeature(fragment))
            }
            fragment.javaClass.name == ROOT_FRAGMENT -> onRootScreen(fragment, cl, appContext)
            else -> Unit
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
    internal fun swapToMenu(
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
}
