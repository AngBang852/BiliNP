package com.bilipnp.app.feature.entry.unlock

import android.content.Context
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.util.Collections
import java.util.WeakHashMap

/**
 * 「解析」入口——详情页**顶部 tab 条**的第三页（简介 / 评论 / **解析**）。
 *
 * **（2026-11-06 起停装）**：用户最终口径「还是普通视频有解析，但是普通视频不需要」
 * —— 本文件的 [install] 已在 [UnlockParseEntry] 里停用（调用被注释，代码保留备查/
 * 备恢复）。番剧与影视的「解析」tab 由 [UnlockBangumiParseTabEntry] 负责（同一套
 * 宿主详情页 tab 机制，见其文件头 §〇）。
 *
 * 用户明确要求：「不是说在简介、评论那一排么？」——就是这条 tab 条
 * （`UGCPagerSlidingTabStrip` + `ViewPager1`），**不是**底部按钮排
 * （评论/点赞/投币/收藏/分享那一行，已按要求删干净）。
 *
 * # 一、永久禁止的做法（真机闪退实证，2026-11-06）
 *
 * 上一版 hook `party/tab/b#e(PageInfo)` 往 pager 插页，用 `java.lang.reflect.Proxy`
 * 实现宿主 `PageAdapter$PageInfo/$Page` 接口、`getFragment()` 返回宿主基类
 * `androidx.fragment.app.Fragment` 的空白实例，再 hook 基类 `Fragment#onCreateView`
 * 在该实例上**替换返回值**为模块自建 View。真机结果：**普通视频点进去直接闪退**；
 * 关掉 hook 即恢复 —— 崩溃源就是这条实现。两条根因：
 *
 * 1. **宿主生命周期假设**：Fragment 的 View 归宿主 FragmentManager 状态机管 ——
 *    何时建、挂哪个 container、转屏/返回/切 tab 时怎么销毁重建，宿主按自己的节奏走。
 *    模块 View 从 onCreateView 换回去后，宿主会在它认为合适的时候 detach/destroy
 *    这棵树；模块 View 的 attach/detach 时机不受控，页面一重建（ViewPager 预加载、
 *    Fragment 重建）就留下悬空引用 / 二次 attach，直接砸崩宿主页。
 * 2. **类身份问题**：Proxy 实现接口「看似」身份一致，但空白 Fragment 没走宿主
 *    FragmentFactory 的构造流程（无 args、无注入），FragmentManager 在
 *    add/attach/recreate 的任一步假设被打破（state 检查、tag 冲突、动画容器）都会崩；
 *    「hook 基类 onCreateView 按实例换返回值」更是把宿主**所有** Fragment 的公共
 *    路径变成模块分支，风险面覆盖全 App。
 *
 * ⇒ **硬规则（沿用）：不向宿主返回非宿主原生对象；不替换宿主 Fragment 的
 * onCreateView 返回值。** 模块只做两件事：往宿主已建好的容器里 `addView` 模块
 * 自己的 View；以及在本页自己的宿主对象上改**字符串/整数**返回值（标题、页 id）。
 *
 * # 二、dex 证据链（dataset-9 = `_scratch/phone-bili-base-20261026.apk`，classes1.dex file_id=1）
 *
 * 1. `party/tab/b` 是 tab 条控制器：字段 `g:PageAdapter`（mPagerAdapter）、
 *    `f:UGCPagerSlidingTabStrip`（mTabs）；`b#e(PageInfo)V` 的**全部方法体**就是
 *    `mPagerAdapter.add(pageInfo)`（method_idx 17359，public final，14 code units）；
 *    `b#j(Z)V`（17363）= `mPagerAdapter.notifyDataSetChanged(); mTabs.A(Z)`。
 *    `b#i()`（17362）= `j(false)`；`b#j` 的调用方只有 `party/b.a(BiliVideoDetail)`
 *    与 `b#i()` —— 即「详情数据到达 / 初始化」两个刷新点。
 * 2. `PageAdapter`（31275/31276/31279/31280）extends `androidx.fragment.app.FragmentPagerAdapter`：
 *    `add(I,PageInfo)` 只做 `list.add`（**不 notify**，靠 b#j 刷新）；
 *    `getItem(I)` = `getPage(pos).getPage().getFragment()`；
 *    `getItemId(I)` = `getPage(pos).getId()`（→ androidx tag =
 *    `android:switcher:<pagerId>:<getId()>`）。
 * 3. `PageAdapter$Page` 接口**完整方法表只有两条**（class_methods 31270 起）：
 *    `canScrollUp()Z` 与 `getFragment()Landroidx/fragment/app/Fragment;` ——
 *    **没有任何返回 View 的方法**（getView/createView/getContentView 全无）。
 *    ⇒ 「Page 直接给 View」的方案 1 不存在，只能走宿主 Fragment。
 * 4. `PageAdapter$PageInfo`（3 个抽象方法）：`getId()I`、`getPage()Page`、
 *    `getTitle(Context)CharSequence`。
 * 5. **宿主自己就这么插页**：`party/tab/premiere/d.a()V`（17742）在预告状态下
 *    `new premiere/c()` → `c.b(d$a)` → `b#e(c)`，状态消失再 `b#o(c)` 移除。
 *    我们复刻的正是这条宿主原生调用链。
 * 6. `party/tab/premiere/c`（PageInfo，**无参构造** 17735 起）：
 *    `getId()` 常量 `0x107`=263；`getTitle(ctx)` = `"0&" + ctx.getString(P7)`；
 *    `getPage()`（17736）懒建 `new PremiereFragment()` + `Pr(b)`（`Pr` 仅 `iput`
 *    回调字段，传 null 安全）——**宿主自己 new 这个 Fragment，我们不多做一步**。
 * 7. `PremiereFragment`（Page 实现，`BaseFragment` 子类，无参构造 17709）：
 *    `onCreateView`（17724）**纯静态 inflate** `layout/bili_app_fragment_video_page_premiere`
 *    （0x7f0c05b2，根 = 竖向 LinearLayout，`res/idq.xml` 已读）+ findViewById +
 *    给内层 LinearLayout 挂点击回调，**不读 arguments、不依赖任何数据**；
 *    `onViewCreated`（17726）先 `Lr()`（mVideoModel = `ui/video/data/a$a.b(requireActivity())`，
 *    同一详情 Activity 内可用）再 observe 预告 LiveData，观察者链路
 *    `b.onChanged → Ir → Mr → Qr`，`Qr` 首行 `if (playerService == null) return` —— **空值安全**；
 *    `onDestroyView`（17725）removeObserver 同样空值安全。
 *    ⇒ 无参 new 出来的 PremiereFragment 生命周期完整可跑，只是内容是一块
 *    「预告占位」——正好给我们**整块遮住**。
 * 8. tab 条标题格式（`UGCPagerSlidingTabStrip.A(Z)` 18408 / `t(...)` 18458 /
 *    `v(...)` 18461）：标题按 `"&"` split，**parts[0] 必须能 parseInt**，否则
 *    NumberFormatException 被 catch → 该 tab **静默不渲染**；类型 0 走 `v()`：
 *    显示 parts[1]、主题色、点击切页。宿主自己的标题就是 `"0&预告"`。
 *    ⇒ 我们的标题必须是 `"0&解析"`，不能是裸的 `"解析"`。
 *
 * # 三、实现（全部 runCatching + PROTECTIVE，任何一步失败只掉功能不抛宿主）
 *
 * 选型：**宿主原生页对 `premiere/c` + `PremiereFragment`**（方案 2）。
 *
 * - `b#j(Z)` **after**：宿主刷新 tab 条后，若 adapter 里还没有我们这一页，就
 *   `new premiere/c()`（宿主类、宿主无参构造）→ `b#e(pi)` 追加 → 再 `b#j(true)`
 *   让 strip 重建。幂等判据 = `PageAdapter.getAllPages()` 里有没有**同一个实例**
 *   （按引用比较）；嵌套的第二次 `j` 会看到已插入而直接返回，不会递归。
 *   每个 tab 控制器实例（= 每个详情页）各建一份 PageInfo（WeakHashMap 键控），
 *   避免同一个 PremiereFragment 被两个 FragmentManager 抢。
 * - `premiere/c#getId()` after：**只对我们自己那一份实例**返回 8001，宿主实例
 *   仍是 263。目的是避开 androidx fragment tag（`:263`）在「真预告视频」里与我们
 *   撞车（宿主自己的预告页也在用 263）。
 * - `premiere/c#getTitle(Context)` after：只对我们实例返回 `"0&解析"`。
 * - `premiere/c#getPage()` after：只对我们实例，把返回的 Fragment 记进弱引用集合，
 *   供下一步认亲。
 * - `PremiereFragment#onCreateView(...)` after：**不替换返回值**；若 thisObject
 *   是我们记录过的 Fragment，就往它返回的根布局（LinearLayout，MATCH_PARENT）
 *   里 `addView` 一个不透明包装（包装里是 `UnlockParsePage.create(ctx)`）。
 *   转屏/重挂载会重建 View，每次都是新 inflate 的根，add 一次；幂等判据 = 根里
 *   有没有我们的 id。Fragment 本身的生命周期 100% 由宿主驱动。
 *
 * # 四、降级与失败矩阵
 *
 * 前置条件全有才装锚点（任一解析不到 → 整体 MISSED，**不插页**，宁可没有 tab
 * 也不出错误 UI）：
 *
 * | 失败点 | 表现 |
 * | --- | --- |
 * | `party/tab/b` / `PageAdapter` / `PageAdapter$PageInfo` 解析不到 | 登记 MISSED（宿主改版），无 tab、无异常 |
 * | `premiere/c` / `PremiereFragment` 解析不到 | 同上 |
 * | 四个支撑钩子（getId/getTitle/getPage/onCreateView）任一装不上 | 不装 `b#j` 锚点 → 不插页（避免「标题错/页 id 撞车/只有占位」的半残 UI） |
 * | `b#j` 钩子被框架拒绝 | MISSED，无 tab |
 * | `getAllPages` 反射失败 / `b#e` 调用抛异常 | 记日志，本次不插；下次宿主再刷新 j 时重试 |
 * | 真机上 `b#j` 从未被走到 | 无 tab；`HookRegistry` 里锚点仍是 ARMED，诊断报告可查 |
 * | 详情页形态不是 UGC 视频页（如 OGV/直播） | 不涉及：那些页面根本不走 `party/tab/b` |
 *
 * ## 未确定项（静态证据不足，只能真机验证）
 *
 * - 「`b#j` 在**每一个**普通视频详情页都会被走到」：dex 侧只证明它挂在
 *   `party/b.a(BiliVideoDetail)` 与 `b.i()` 上，没有真机日志佐证调用频次。
 *   查询：`method_calls where callee_class='…/party/tab/b;' and callee_name='j'`。
 * - 「转屏重建后 androidx 会按 tag 复用旧 Fragment」：走的是
 *   FragmentPagerAdapter 标准 restore 路径，未在真机转屏验证；
 *   复用发生时旧 Fragment 仍在我们的弱引用集合里，遮罩会重新 add 上。
 */
internal object UnlockParseTabEntry {

    private const val TAG = "unlock.parse"

    private const val F = HookRegistry.FEATURE_ROAM

    /**
     * 换源播放这条线上 150 已被 `UnlockPlayInject` 占用，解析入口沿用 151
     * （原 UnlockParseTab.SITE 迁移而来）。
     */
    internal const val SITE = 151

    /** 主锚点：`b#j(Z)` after —— 宿主刷新 tab 条后补我们的页并再刷一次。 */
    internal const val SIG_ANCHOR = "unlock.parse_tab(tab.b#j after)"

    /** 支撑：`premiere/c#getId` —— 只对我们实例换 8001，避开 tag 撞车。 */
    internal const val SIG_PAGE_ID = "unlock.parse_tab(premiere.c#getId)"

    /** 支撑：`premiere/c#getTitle` —— 只对我们实例返回 `0&解析`。 */
    internal const val SIG_PAGE_TITLE = "unlock.parse_tab(premiere.c#getTitle)"

    /** 支撑：`premiere/c#getPage` —— 记录我们那份 PremiereFragment 的身份。 */
    internal const val SIG_PAGE_FRAG = "unlock.parse_tab(premiere.c#getPage)"

    /** 支撑：`PremiereFragment#onCreateView` after —— 往宿主根布局里 addView 我们的页。 */
    internal const val SIG_COVER = "unlock.parse_tab(PremiereFragment#onCreateView)"

    private const val TAB_CTRL = "tv.danmaku.bili.ui.video.videodetail.party.tab.b"
    private const val PREMIERE_INFO = "tv.danmaku.bili.ui.video.videodetail.party.tab.premiere.c"
    private const val PREMIERE_FRAG = "tv.danmaku.bili.ui.video.videodetail.party.tab.premiere.PremiereFragment"
    private const val PAGE_ADAPTER = "tv.danmaku.bili.widget.section.adapter.PageAdapter"
    private const val PAGE_INFO = "tv.danmaku.bili.widget.section.adapter.PageAdapter\$PageInfo"

    /**
     * 我们这一页的 PageInfo id。宿主 `premiere/c.getId()` 固定 263（0x107），
     * 与宿主自己的预告页共用；我们换一个进程内不冲突的值（未占用的小整数），
     * 让 androidx 的 `android:switcher:<pagerId>:8001` tag 与 263 完全分开。
     */
    private const val OUR_PAGE_ID = 8001

    /**
     * tab 条标题：`UGCPagerSlidingTabStrip.t()` 先按 "&" split 再 parseInt(parts[0])，
     * 0 = 纯文本 tab（渲染 parts[1]）。裸「解析」会 NumberFormatException → tab 不渲染。
     */
    private const val OUR_TITLE = "0&解析"

    private const val LABEL = "解析"

    /** 每个 tab 控制器实例 → 我们给它建的那份 PageInfo（弱键：页面销毁即回收）。 */
    private val ourPages = Collections.synchronizedMap(WeakHashMap<Any, Any>())

    // 2026-11-07：补插用的类型/方法引用（install 时保存，onResume 兜底时复用）
    @Volatile private var tabClsRef: Class<*>? = null
    @Volatile private var adapterClsRef: Class<*>? = null
    @Volatile private var infoClsRef: Class<*>? = null
    @Volatile private var pageInfoClsRef: Class<*>? = null

    /** 我们这一份 PageInfo 的实例集合（判「是不是我们的页」用引用相等）。 */
    private val ourPageInfos = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())

    /** `premiere/c#getPage()` 交出去的 Fragment 身份集（弱键，供 onCreateView 认亲）。 */
    private val ourFragments = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())

    /** 我们包装层的 id：onCreateView 幂等判据（根里已有就不再加）。 */
    private val ourId: Int by lazy { View.generateViewId() }

    // ================================================================== 安装

    /**
     * 解析类 → 装四个支撑钩子 → 全装上了才装主锚点（见文件头 §四）。
     * 开关关闭时 [UnlockParseEntry] 调 [skip]，这里不会进。
     */
    fun install(xp: XposedInterface, cl: ClassLoader) {
        val tabCls = findClass(TAB_CTRL, cl)
        val infoCls = findClass(PREMIERE_INFO, cl)
        val fragCls = findClass(PREMIERE_FRAG, cl)
        val adapterCls = findClass(PAGE_ADAPTER, cl)
        val pageInfoCls = findClass(PAGE_INFO, cl)
        val missing = when {
            tabCls == null -> TAB_CTRL
            infoCls == null -> PREMIERE_INFO
            fragCls == null -> PREMIERE_FRAG
            adapterCls == null -> PAGE_ADAPTER
            pageInfoCls == null -> PAGE_INFO
            else -> null
        }
        if (missing != null) {
            registerAll(
                resolved = false, armed = false,
                reason = "$missing 解析不到（宿主改版？）→ 不插 tab",
            )
            Logger.w(TAG, "parse tab: $missing missing -> no tab")
            return
        }

        // ---- 支撑钩子：先全部装上，任一失败则不插页（宁可没有 tab 也不出半残 UI）
        val idOk = armPageId(xp, infoCls!!)
        val titleOk = armPageTitle(xp, infoCls)
        val fragOk = armPageFragment(xp, infoCls)
        val coverOk = armCover(xp, fragCls!!)
        if (!idOk || !titleOk || !fragOk || !coverOk) {
            val why = buildString {
                if (!idOk) append("getId ")
                if (!titleOk) append("getTitle ")
                if (!fragOk) append("getPage ")
                if (!coverOk) append("onCreateView ")
            }.trim() + " 装不上 → 不插 tab（避免标题错/页 id 撞车/只剩占位）"
            registerAll(resolved = false, armed = false, reason = why)
            Logger.w(TAG, "parse tab: support hooks failed: $why")
            return
        }

        // ---- 主锚点
        tabClsRef = tabCls
        adapterClsRef = adapterCls
        infoClsRef = infoCls
        pageInfoClsRef = pageInfoCls
        val anchorOk = armAnchor(xp, tabCls!!, adapterCls!!, pageInfoCls!!, infoCls)
        // 2026-11-07：`b#j` 在某些进入路径下不触发（deeplink/缓存页），
        // 导致「解析」tab 不出现。这里在详情页 onResume 时补插一次（幂等）。
        val ensureOk = armEnsureOnResume(xp, cl)
        registerAll(
            resolved = true, armed = anchorOk,
            reason = if (anchorOk) {
                "b#j after：adapter 里没有「$LABEL」页就 new premiere/c 追加 + 再刷 tab 条"
            } else {
                "b#j 钩子装不上 → 不插 tab（支撑钩子已装，但无入口不生效）"
            },
        )
        Logger.i(TAG, "parse tab armed=$anchorOk (support=4/4)")
    }

    /** 开关关闭：登记站点未装（不出任何入口）。 */
    fun skip(reason: String) {
        registerAll(resolved = false, armed = false, reason = reason)
        Logger.w(TAG, "parse tab skipped: $reason")
    }

    /** 五个登记位一起写（同一结论，逐条可读）。 */
    private fun registerAll(resolved: Boolean, armed: Boolean, reason: String) {
        for (sig in arrayOf(SIG_ANCHOR, SIG_PAGE_ID, SIG_PAGE_TITLE, SIG_PAGE_FRAG, SIG_COVER)) {
            HookRegistry.register(F, SITE, sig, resolved = resolved, armed = armed, reason = reason)
        }
    }

    // ================================================================== 钩子

    /**
     * 主锚点 `b#j(Z)` after（dex：17363，public final；调用方 `party/b.a(BiliVideoDetail)`）。
     * 宿主刷完 tab 条后补我们的页 —— 复制宿主自己的插页时序（premiere/d.a()V：e→稍后 j）。
     */
    private fun armAnchor(
        xp: XposedInterface,
        tabCls: Class<*>,
        adapterCls: Class<*>,
        pageInfoCls: Class<*>,
        infoCls: Class<*>,
    ): Boolean {
        val j = runCatching { tabCls.getMethod("j", java.lang.Boolean.TYPE) }.getOrNull()
        val e = runCatching { tabCls.getMethod("e", pageInfoCls) }.getOrNull()
        if (j == null || e == null) return false
        return runCatching {
            xp.hook(j)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_ANCHOR))
                .intercept { chain ->
                    val out = chain.proceed()
                    runCatching {
                        // 注：内层 runCatching 与外层 isSuccess 的 runCatching 标签同名，
                        // 这里刻意不用 return@runCatching（会有二义性警告），用 let 短路。
                        chain.thisObject?.let { tab -> ensurePage(tab, adapterCls, infoCls, e, j) }
                    }.onFailure { logOnce("inject", it) }
                    out
                }
        }.isSuccess
    }

    /**
     * 补插：`BangumiDetailActivityV3#onResume` after。
     *
     * 2026-11-07 真机问题：从 deeplink / 缓存页进入详情页时，宿主的 `b#j(Z)` 可能不触发，
     * `ensurePage` 没机会跑 ⇒「解析」tab 不出现。这里在 onResume 兜底补插一次（幂等）。
     */
    private fun armEnsureOnResume(xp: XposedInterface, cl: ClassLoader): Boolean {
        val actCls = findClass("com.bilibili.bangumi.ui.page.detail.BangumiDetailActivityV3", cl)
            ?: return false
        val m = runCatching { actCls.getDeclaredMethod("onResume") }.getOrNull() ?: return false
        return runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val out = chain.proceed()
                    runCatching {
                        val act = chain.thisObject ?: return@runCatching
                        val tabCls = tabClsRef ?: return@runCatching
                        val adapterCls = adapterClsRef ?: return@runCatching
                        val infoCls = infoClsRef ?: return@runCatching
                        val pageInfoCls = pageInfoClsRef ?: return@runCatching
                        val e = tabCls.getMethod("e", pageInfoCls)
                        val j = tabCls.getMethod("j", java.lang.Boolean.TYPE)
                        val tab = fieldOfType(act, tabCls) ?: return@runCatching
                        ensurePage(tab, adapterCls, infoCls, e, j)
                    }.onFailure { logOnce("ensure-on-resume", it) }
                    out
                }
        }.isSuccess
    }

    private fun fieldOfType(host: Any, type: Class<*>): Any? {
        var cls: Class<*>? = host.javaClass
        while (cls != null) {
            val c = cls
            for (f in runCatching { c.declaredFields }.getOrDefault(emptyArray())) {
                if (f.type != type) continue
                val v = runCatching {
                    f.isAccessible = true
                    f.get(host)
                }.getOrNull()
                if (type.isInstance(v)) return v
            }
            cls = c.superclass
        }
        return null
    }

    /**
     * 幂等插页：adapter 的页列表里已有我们那份实例 → 什么都不做（嵌套的第二次 j 走这里）。
     * 否则 `e(pi)` 追加，再 `j(true)` 重建 strip。
     */
    private fun ensurePage(
        tab: Any,
        adapterCls: Class<*>,
        infoCls: Class<*>,
        e: java.lang.reflect.Method,
        j: java.lang.reflect.Method,
    ) {
        val adapter = adapterOf(tab, adapterCls) ?: return
        val pages = pagesOf(adapter) ?: return
        val page = pageFor(tab, infoCls) ?: return
        if (pages.any { it === page }) return
        e.invoke(tab, page)
        Logger.i(TAG, "「$LABEL」tab 已插入（第 ${pages.size + 1} 页）")
        j.invoke(tab, true)
    }

    /** `b` 里的 PageAdapter 字段：按**类型**扫（dex：字段 g，但按类型更抗改动）。 */
    private fun adapterOf(tab: Any, adapterCls: Class<*>): Any? {
        var cls: Class<*>? = tab.javaClass
        while (cls != null) {
            val c = cls
            for (f in runCatching { c.declaredFields }.getOrDefault(emptyArray())) {
                if (f.type != adapterCls) continue
                val v = runCatching {
                    f.isAccessible = true
                    f.get(tab)
                }.getOrNull()
                if (v != null) return v
            }
            cls = c.superclass
        }
        return null
    }

    /** `PageAdapter#getAllPages()`（dex：31277，public）→ 当前页列表（只读）。 */
    private fun pagesOf(adapter: Any): List<*>? = runCatching {
        adapter.javaClass.getMethod("getAllPages").invoke(adapter) as? List<*>
    }.getOrNull()

    /** 每个 tab 控制器一份 PageInfo；`new premiere/c()`（宿主类宿主构造，dex：17735 无参）。 */
    private fun pageFor(tab: Any, infoCls: Class<*>): Any? {
        synchronized(ourPages) {
            ourPages[tab]?.let { return it }
            val ctor = runCatching { infoCls.getDeclaredConstructor() }.getOrNull() ?: return null
            runCatching { ctor.isAccessible = true }.getOrNull()
            val page = runCatching { ctor.newInstance() }.getOrNull() ?: return null
            ourPages[tab] = page
            ourPageInfos[page] = true
            return page
        }
    }

    /**
     * `premiere/c#getId()` after：**只对我们实例**返回 [OUR_PAGE_ID]。
     * 必须换：宿主 263 是常量，真预告视频里宿主自己的预告页也在用同一 tag。
     */
    private fun armPageId(xp: XposedInterface, infoCls: Class<*>): Boolean {
        val m = runCatching { infoCls.getMethod("getId") }.getOrNull() ?: return false
        return runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_PAGE_ID))
                .intercept { chain ->
                    val out = chain.proceed()
                    runCatching {
                        if (chain.thisObject != null && ourPageInfos.containsKey(chain.thisObject)) {
                            return@intercept OUR_PAGE_ID
                        }
                        out
                    }.getOrDefault(out)
                }
        }.isSuccess
    }

    /** `premiere/c#getTitle(Context)` after：只对我们实例返回 `"0&解析"`（strip 格式见文件头 §二.8）。 */
    private fun armPageTitle(xp: XposedInterface, infoCls: Class<*>): Boolean {
        val m = runCatching { infoCls.getMethod("getTitle", Context::class.java) }.getOrNull() ?: return false
        return runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_PAGE_TITLE))
                .intercept { chain ->
                    val out = chain.proceed()
                    runCatching {
                        if (chain.thisObject != null && ourPageInfos.containsKey(chain.thisObject)) {
                            return@intercept OUR_TITLE
                        }
                        out
                    }.getOrDefault(out)
                }
        }.isSuccess
    }

    /** `premiere/c#getPage()` after：只对我们实例，记下它交出的 Fragment（弱引用身份集）。 */
    private fun armPageFragment(xp: XposedInterface, infoCls: Class<*>): Boolean {
        val m = runCatching { infoCls.getMethod("getPage") }.getOrNull() ?: return false
        return runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_PAGE_FRAG))
                .intercept { chain ->
                    val out = chain.proceed()
                    runCatching {
                        if (chain.thisObject != null && ourPageInfos.containsKey(chain.thisObject)) {
                            out?.let { ourFragments[it] = true }
                        }
                    }.onFailure { logOnce("capture fragment", it) }
                    out
                }
        }.isSuccess
    }

    /**
     * `PremiereFragment#onCreateView` after：**不替换返回值**，只往宿主返回的根布局里
     * addView 我们的页（宿主根 = 竖向 LinearLayout，MATCH_PARENT，`res/idq.xml` 已读）。
     */
    private fun armCover(xp: XposedInterface, fragCls: Class<*>): Boolean {
        val m = runCatching {
            fragCls.getMethod(
                "onCreateView",
                android.view.LayoutInflater::class.java,
                ViewGroup::class.java,
                android.os.Bundle::class.java,
            )
        }.getOrNull() ?: return false
        return runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_COVER))
                .intercept { chain ->
                    val out = chain.proceed()
                    runCatching {
                        val frag = chain.thisObject
                        if (frag != null && ourFragments.containsKey(frag)) {
                            cover(frag, out)
                        }
                    }.onFailure { logOnce("cover", it) }
                    out
                }
        }.isSuccess
    }

    /** 把我们那块「解析线路」View 盖到宿主预告占位页上（一次性，幂等）。 */
    private fun cover(frag: Any, returned: Any?) {
        val root = returned as? ViewGroup ?: return
        if (runCatching { root.findViewById<View>(ourId) }.getOrNull() != null) return
        val ctx = runCatching { root.context }.getOrNull() ?: return
        val page = runCatching { UnlockParsePage.create(ctx) }.getOrNull() ?: return
        val wrap = FrameLayout(ctx).apply {
            id = ourId
            // 抄宿主这块页自己的背景（预告占位页的底就是详情页底色）；抄不到退主题 colorBackground
            background = runCatching { root.background }.getOrNull() ?: themedBackground(ctx)
            isClickable = true // 吃掉空白处点击，别让底下的「预告胶囊」抢走点击
            isFocusable = true
            addView(
                page,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        // ★ 2026-11-07 用户：「还是需要到其他页面再回到解析页才有文字」。
        //   宿主这块 root 是**竖向 LinearLayout**（播放器 + tab 条 + 内容区），
        //   给它 addView 一个 MATCH_PARENT 高度的子 View 会被前面的兄弟挤成 0 高，
        //   于是首次进入是空白、切页重排后才拿到空间。这里按容器类型给「占满剩余空间」的参数。
        val lp: ViewGroup.LayoutParams = if (root is android.widget.LinearLayout) {
            android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        } else {
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        // ★ 2026-11-07 用户反复反馈：「解析页总是点进去是空白，左右切换一下页面才显示」。
        //   根因是我们 addView 的时机太早：`PremiereFragment#onCreateView` 刚返回时，
        //   宿主的 ViewPager 还没对这一页做首次 measure，我们这棵子树（尤其带 weight 的）
        //   会被量成 0 高；切 tab 触发 ViewPager 重排才恢复正常。
        //   现在：先 addView（保持原有插入位置），再在宿主完成这一轮布局后强制重排三次
        //   （0ms / 300ms / 800ms）—— 覆盖「首次进页」「宿主延迟加载季数据」两种时序。
        root.addView(wrap, lp)
        val relayout = Runnable {
            runCatching {
                wrap.requestLayout()
                page.requestLayout()
                root.requestLayout()
            }
        }
        root.post(relayout)
        root.postDelayed(relayout, 300)
        root.postDelayed(relayout, 800)
        // ★ 2026-11-07 用户：「解析页开始进是空白，要切一下页面才出现文字」。
        //   宿主这块 root 在 onCreateView 阶段还没完成测量，我们 addView 进去的子树
        //   第一次 layout 可能拿到 0 高度（等切页才重排）。这里 post 一次强制重排。
        runCatching {
            wrap.post {
                runCatching {
                    wrap.requestLayout()
                    page.requestLayout()
                }
            }
        }
        Logger.i(TAG, "「$LABEL」页已挂到宿主 tab（${frag.javaClass.simpleName}）")
    }

    // ================================================================== 小工具

    private fun findClass(name: String, cl: ClassLoader): Class<*>? =
        runCatching { Class.forName(name, false, cl) }.getOrNull()

    private fun themedBackground(ctx: Context): Drawable? = runCatching {
        val a = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.colorBackground))
        try {
            a.getDrawable(0)
        } finally {
            a.recycle()
        }
    }.getOrNull()

    private var logged = false

    private fun logOnce(where: String, t: Throwable) {
        if (logged) return
        logged = true
        Logger.w(TAG, "$where: " + t.javaClass.simpleName + ": " + t.message)
    }
}
