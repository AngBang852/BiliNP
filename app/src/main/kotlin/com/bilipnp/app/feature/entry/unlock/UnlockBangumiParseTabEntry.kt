package com.bilipnp.app.feature.entry.unlock

import android.content.Context
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap

/**
 * 「解析」入口——**番剧详情页**顶部 tab 条的第四页（简介 / 评论 / [活动] / **解析**）。
 *
 * 用户反馈：「普通视频有，番剧反而没有，搞反了。」番剧是主要使用场景，所以本文件
 * 是 [UnlockParseTabEntry]（普通视频版）的番剧对偶实现。两边的**红线完全一致**：
 *
 * 1. **不向宿主返回非宿主原生对象**（不伪造 Fragment / PageInfo / PagerAdapter）；
 * 2. **不替换宿主 `onCreateView` 的返回值**，只往宿主已建好的根布局里 `addView`；
 * 3. 只在本模块**自己 new 的宿主实例**上改字符串/整数返回（标题），宿主自己的实例
 *    一个字节都不动；
 * 4. 全部 hook 包 `runCatching` + `PROTECTIVE`，任何一步失败只掉功能、不抛宿主。
 *
 * # 〇、2026-11-06 口径修正：本文件成为「解析」入口的**唯一安装面**
 *
 * 用户最终口径：「还是普通视频有解析，但是普通视频不需要，番剧和影视都没有。」
 *
 * - **普通视频（UGC）**：[UnlockParseTabEntry] 已停止安装（UnlockParseEntry 里注释掉
 *   install 调用，代码保留备查/备恢复）——普通视频不要「解析」tab。
 * - **番剧**：本文件负责。真机一度没插上，根因用三处日志定位（见下）。
 * - **影视（电影/电视剧，PGC 非番剧）**：dex 实证（dataset-12）与番剧**同一套**——
 *   `blrouter/internal/generated/Bangumi#onRegister` 注册的 `bilibili://pgc/season/{season_id}`
 *   路由族（含 `season/ep/{epid}`、web `bangumi/play/ss{season_id}`）的落地 Activity 就是
 *   `BangumiDetailActivityV3`（生成器 `Bangumi#q0()` 返回的 Class 是它，
 *   `bangumi/router/interceptor/n#intercept` 同样引用它）；影视详情页与番剧共用
 *   `k0.q` + `view.j` + `vm.g` + `vm.b.I`，**本文件的 hook 天然覆盖影视，无需单独实现**。
 * - **新增两处诊断/兜底钩**（不参与「全装上才插页」的门，失败只掉诊断不掉功能）：
 *   1. `k0#k` after（SIG_ASSEMBLE）：打装配日志；列表 ≥2 项时补插一次 —— 兜底
 *      「`Ib` 尾部被 `ChatService.p0()` 为真整段跳过、`q` 永远不来」的页面（真机
 *      排查插入时序的保险，见 §四 未确定项）；
 *   2. `ChatService#p0` after（SIG_CHAT_GATE）：前 5 次打返回值 —— `ya()` 开头和
 *      `Ib()` 尾部都以它为门（smali `if-eqz/if-nez v0`），为真则 adapter 不建 / q 不调。
 *   加上 `k0#q` 每次调用的就地日志，真机 logcat（tag `unlock.parse`）能直接看出
 *   断在哪一环：装配 → 季节数据 → q → 插页 → 盖页。
 *
 * # 一、番剧详情页的 tab 机制（dex 证据：dataset-10 = `_scratch/phone-bili-base-20261026.apk`，
 * classes6.dex，file_id=6）
 *
 * 番剧详情页 = `com.bilibili.bangumi.ui.page.detail.BangumiDetailActivityV3`
 * （extends `BaseToolbarActivity`，192 个方法）。它的 tab 条**不是**普通视频那套
 * `party/tab/b` + `PageAdapter`，而是一套自己的 **TabLayout + ViewPager1 +
 * FragmentPagerAdapter** 组合，控制器在 logic 层：
 *
 * ```
 * k0 = Lcom/bilibili/bangumi/logic/page/detail/service/refactor/k0;   (file_id=6)
 * ```
 *
 * ## 1.1 装配点 `k0.k`（method_idx 38001，221 code units）
 *
 * `k(vm/b, view/j, TabLayout, ViewPager, ChatService, DragProcessor)`：
 * `pager.setOffscreenPageLimit(2)` → `pager.setAdapter(view/j)` →
 * `tabLayout.setupWithViewPager(pager)` → 挂 Tab 选中/翻页监听 →
 * `ViewBindingAdapterKt.T(tabLayout, vm.b.S())` 用列表刷 tab 标题。调用方只有
 * `BangumiDetailActivityV3.ya`（视图初始化）。
 *
 * ## 1.2 刷新点 `k0.q`（method_idx 38007，**全部方法体只有 2 条调用**）
 *
 * ```smali
 * invoke-virtual {v2}, Landroidx/viewpager/widget/PagerAdapter;->notifyDataSetChanged()V   # v2 = 参数 view/j
 * invoke-static {v1, v3}, .../ViewBindingAdapterKt;->T(LTabLayout;Ljava/util/List;)V        # v1 = TabLayout, v3 = 列表
 * return-void
 * ```
 *
 * 签名 `q(TabLayout, view.j, ObservableArrayList)`：**先让 pager 重建页，再让 tab 条
 * 按列表重建**——和普通视频版 `b#j(Z)` 是同一个语义。调用方（method_calls 全量）只有两个：
 *
 * - `BangumiDetailActivityV3.Ib(BangumiUniformSeason)`（method_idx 43807，**季节数据到达**
 *   的绑定方法，q 在方法尾部：先 `vm.b.I(...)` 重建 tab 列表，再 `k0.q(...)` 刷新）——
 *   即「每次番剧数据刷新 / 切集」都会走到；
 * - `view.j.f(view.j)`（method_idx 56166，private static lambda）：先
 *   `list.removeAll(view.i)`（谓词 = `view.j.g`，**只删 CHAT_HALL 类型**）再 `k0.q`——
 *   聊天大厅关闭时的清理路径，与我们的页无关。
 *
 * ## 1.3 页适配器 `view.j`（`com.bilibili.bangumi.ui.page.detail.view.j`）
 *
 * `extends androidx.fragment.app.FragmentPagerAdapter`（**和普通视频版 PageAdapter 同一个基类**），
 * 构造 `(Context, FragmentManager, ObservableArrayList, k0, TabLayout)`：
 *
 * - `getCount()`（56168）**= 列表 size**；
 * - `getItem(I)`（56169）按 `vm/g.b0()` 类型 new 宿主 Fragment：
 *   `INTRO→OGVIntroductionFragment`、`COMMENT→OGVCommentFragment`、
 *   **`WEB_OPERATION→BLRouter(g.Y().d) 解析路由，失败回退
 *   i(url)=OGVDetailPageWebFragment`**、`CHAT→ChatFragment`、`CHAT_HALL→ChatHallFragment`，
 *   **其它任何类型 → `NoWhenBranchMatchedException`（所以绝不能自造类型）**；
 * - `getItemId(I)`（56170）= `h("intro"|"comment"|"WEB_OPERATION"+url|"chat"|"CHAT_HALL"+url)`
 *   ——`h(String)`（56172）是「字符串→递增 long」的映射表，**url 参与 id**，天然与宿主
 *   自己的 web tab 不撞 androidx tag `android:switcher:<pagerId>:<id>`；
 * - `getItemPosition(Object)`（56171）：`OGVIntroductionFragment` / `ChatFragment` /
 *   `OGVCommentFragment` 返回 `POSITION_UNCHANGED`，**其余一律 `POSITION_NONE`**
 *   ——我们的 web 页每次 notify 都会销毁重建（宿主自己的 web tab 同样如此，属宿主原生行为）。
 *
 * ## 1.4 tab 数据项 `vm.g`（`com.bilibili.bangumi.ui.page.detail.vm.g`）
 *
 * - 构造 `<init>(OGVDetailPageType, BangumiUniformSeason$r, I)`（56330，**public**）：
 *   只做字段赋值（类型 / 数据实体 / 序号），其余字段全部给默认值（`OGVDetailPageItemResType.TEXT`、
 *   空串、`BangumiTabShowMode.TEXT`），不读 Context、不依赖服务；
 * - `i0(String)`（56348）= **标题 setter**（写 field `j`，KProperty[0]，与 `getTitle()` 56346 同一属性）；
 * - `N()I`（56331）返回 tab 子项布局 `bangumi_detail_page_tab_item_view`（0x7f0c0123，res/ehH.xml
 *   已读：LinearLayout + TextView(`@{vm.title}` 绑定) + 小红点 + lottie），`T` 用它给每个 tab
 *   inflate 自定义视图——**所有类型的 tab 共用同一布局**，我们的页外观与宿主原生 tab 完全一致；
 * - 宿主自己就是这么建 web tab 的：`vm.b.I`（56249）在第三个 tab 槽位用
 *   `g$a.a(context, WEB_OPERATION, 2, r)`（56322）→ `new g(...)` + `i0(r.a)`；
 *   `I` 只增删**第三个槽位**（CHAT_HALL / WEB_OPERATION），intro / comment 由更早的流程建好、
 *   之后不再动。
 *
 * ## 1.5 可安全复用的宿主页：`OGVDetailPageWebFragment`
 * （`com.bilibili.bangumi.ui.common.OGVDetailPageWebFragment`，无参构造 42272）
 *
 * - `onCreateView`（42293）**纯静态 inflate**（8 code units）：
 *   `inflate(bangumi.o.o4, container, false)`，0x7f0c01b0 =
 *   `layout/bangumi_layout_basic_web_fragment`（res/J4o.xml 已读：根 = **ConstraintLayout**
 *   fill_parent×fill_parent，内含标题栏 + SwipeRefresh + WebView 容器 + 空状态）；
 *   **不读 arguments、不依赖任何数据**；
 * - `onAttach`（42292）从 arguments 解析 `ogv_web_style` / `ogv_web_data`；
 *   这两个 bundle 由 `view.j.i(url)`（56173）在 new 完之后**立即 setArguments**，
 *   即「宿主自己 new 出来的 web 页」参数一定齐全；
 * - `onViewCreated`（42295）只读这两个已解析好的字段（空值安全：字段为 null 时抛
 *   `UninitializedPropertyAccessException` 的分支在 args 齐全时不会走到），设置背景色、
 *   空状态、刷新控件、把 `InnerWebFragment` 挂进去——**没有任何网络/业务前置条件**；
 * - `setUserVisibleHint(Z)` 覆写存在（42297）——FragmentPagerAdapter 的
 *   `setPrimaryItem` 会调用它，这是「用户真的翻到这一页」的宿主原生信号（见 §三懒建）。
 *
 * ⇒ **页对 = 我们自己 new 的 `vm.g(WEB_OPERATION, r(url=OUR_ROUTE), index)` +
 * 宿主 `view.j` 替我们 new 的 `OGVDetailPageWebFragment`。** 不伪造任何对象。
 *
 * ## 1.6 为什么不用别的类型
 *
 * | 类型 | `getItem` 产物 | 结论 |
 * | --- | --- | --- |
 * | INTRO | `OGVIntroductionFragment`（整页简介/剧集列表） | 与宿主第一页重复，不可作占位 |
 * | COMMENT | `OGVCommentFragment`（评论区） | 同上，且 `getItemPosition` 复用不重建 |
 * | CHAT / CHAT_HALL | 聊天室，依赖 ChatService/房间配置 | 无配置时行为未知，风险高 |
 * | **WEB_OPERATION** | **路由失败 → `OGVDetailPageWebFragment(url)`（静态 inflate 的空白 web 页）** | **采用：整块可被遮住、零业务依赖** |
 *
 * 传 `r.d = "bilibili://pnp-unlock-parse/entry"`（我方自造、库里必然匹配不到的路由）：
 * 路由失败 → 走 `i(url)` 回退 → 空白 web 页；url 参与 `getItemId`，与宿主服务器下发的
 * web tab url 天然不同，tag 不撞。**即使**某个通配路由意外命中，产物仍是宿主原生
 * Fragment，被我们的不透明包装整块盖住，功能不受影响。
 *
 * ## 1.7 与宿主第三个 tab（活动/聊天大厅）的相互影响（已推演）
 *
 * `vm.b.I` 用「列表里第一个 WEB_OPERATION 项」作为第三个槽位，比较 url 后决定删/换/加：
 * - 宿主没有活动 tab（`r` 为空/url 空，`label_01bf`）：`I` 会把**我们这一项**当
 *   「已有 web 项」删掉 → 紧随其后的 `q` 触发本 hook 再插回去。表现：每次切集刷新
 *   我们的 tab 被移除又立即重建，位置与 index 不变（我们永远追加在列表末尾）；
 * - 宿主有活动 tab：`I` 找到的第一个 web 项通常是宿主自己的（在我们前面），我们不受影响；
 *   若宿主 url 变了会把宿主项删掉、追加新项 → 我们会短暂排到宿主项前面，随后 `q` 里
 *   再加一次判定（已在列表 → 不重复插）。两种顺序都不产生重复 tab（判据是**引用相等**）。
 *
 * # 二、四个 hook（全部 runCatching + PROTECTIVE）
 *
 * 1. **主锚点 `k0.q` after**：`ensurePage(tabLayout, adapter, list)` ——
 *    列表里已有我们那一份**同一实例** → 什么都不做（幂等）；否则
 *    `new vm.g(WEB_OPERATION, r(OUR_ROUTE), list.size)` → `i0("解析")` → `list.add` →
 *    `adapter.notifyDataSetChanged()` → `ViewBindingAdapterKt.T(tabLayout, list)`
 *    （逐字复刻 `q` 自己的两条语句，顺序一致）。
 * 2. **认亲 `view.j#getItem(I)` after**：`pos = args[0]`，从 adapter 取列表（按类型扫
 *    `ObservableArrayList` 字段），`list[pos] === 我们那一份` 才把返回值 Fragment 记进
 *    弱引用集 —— 宿主自己的 web 页、其它位置的页一概不记。
 * 3. **盖页 `OGVDetailPageWebFragment#onCreateView` after**：**不替换返回值**，只往宿主
 *    返回的根布局（ConstraintLayout）里 addView 一个不透明包装（背景抄宿主根/themed
 *    colorBackground，吃掉点击），包装里**先留空**。
 * 4. **懒建 `OGVDetailPageWebFragment#setUserVisibleHint` after**：`hint==true` 且是
 *    我们记录的 Fragment → 把 `UnlockParsePage.create(ctx)` 填进包装。
 *    （`cover` 结束时若 `getUserVisibleHint()` 已是 true 也立即填一次——覆盖
 *    「先 primary 后 onCreateView」的顺序。）
 *
 * # 三、为什么懒建（而不是 onCreateView 里直接建页面）
 *
 * `k0.k` 调了 `pager.setOffscreenPageLimit(2)`，tab 列表通常是
 * `[简介, 评论, 解析]`（index 2）——**距当前页 2，会被 ViewPager 立刻预加载**。
 * `UnlockParsePage` 的 `onAttach` 会自动触发线路搜索（阻塞网络调用），若在
 * `onCreateView` 直接建页，**每次打开番剧详情页都会白跑一次搜索**（用户可能根本
 * 不点开这个 tab）。`FragmentPagerAdapter.setPrimaryItem` 会对真正翻到的页调
 * `setUserVisibleHint(true)`，用它当「用户真的在看」的闸门，搜索只在点开 tab 时发生。
 * 普通视频版（offscreen=1、我们那页在 index 2 不会被预载）不存在这个问题，故未改动。
 *
 * # 四、降级与失败矩阵
 *
 * 前置类/方法全部解析到才装锚点（任一失败 → 整体 MISSED，**不插页**）：
 *
 * | 失败点 | 表现 |
 * | --- | --- |
 * | `k0` / `view.j` / `vm.g` / `OGVDetailPageType` / `BangumiUniformSeason$r` / `TabLayout` / `ObservableArrayList` / `ViewBindingAdapterKt` / `OGVDetailPageWebFragment` 任一解析不到 | 登记 MISSED（宿主改版），无 tab、无异常 |
 * | `q` / `T` / `getItem` / `onCreateView` / `setUserVisibleHint` 任一取不到 | MISSED（缺任一支撑都会出「标题对但没内容」或「有页没 tab」的半残 UI） |
 * | `WEB_OPERATION` 枚举字段取不到 | 首次 `ensurePage` 记日志并**放弃插入**（下次 q 重试） |
 * | `r` 构造失败（8 参构造被改） | 同上，本次不插 |
 * | `list.get(pos)` 越界 / 列表字段扫不到 | 认亲失败 → 该页不盖（宿主自己的 web 页也会走到这里，必须不认亲） |
 * | `q` 从未被走到（例如某些页面 `ChatService.p0()` 为真导致 `Ib` 尾部整段跳过） | 无 tab；宿主切集/刷新时会再次 `Ib→q`，仍是 ARMED，诊断报告可查 |
 * | 详情页形态不是 `BangumiDetailActivityV3`（如播单页 `PlaylistDetailFragment`） | 播单页用**同一个** `k0.q` + `view.j`，会同样多出一个「解析」tab；解析页读的是 `UnlockSeasonApi` 的 epId 缓存，能取到在播集就正常，取不到显示「先播放一下再回来」 |
 * | 转屏 / 重建 | 列表由宿主重新构建，`q` 再触发 → 重新插入；包装随新 inflate 的根重建（幂等判据 = 根里有没有我们的 id） |
 *
 * ## 未确定项（静态证据不足，只能真机验证）
 *
 * - `Ib` 尾部 `q` 的前置：`ChatService.p0()` 为真时整段跳过（smali `if-nez v0, :label_019b`），
 *   `view.j`（字段 `s`）为 null 时也跳过——「开局第一次 Ib 是否一定在视图初始化之后」只能真机确认；
 *   退一步，切集/刷新必然会再走一次。查询：
 *   `method_calls where callee_class='…/refactor/k0;' and callee_name='q'`。
 * - `T(tabLayout, list)` 重建后 TabLayout 的选中态回到第一页：宿主自己每次 `q` 也这样
 *   （`addTab(tab, select)` 只在第一项传 true），我们只在**首次插入**时额外调一次 `T`，
 *   不引入新的选中态变化。
 */
internal object UnlockBangumiParseTabEntry {

    private const val TAG = "unlock.parse"

    private const val F = HookRegistry.FEATURE_ROAM

    /** 番剧侧的解析入口站点号：151 已被普通视频版占用，这里顺延 152。 */
    internal const val SITE = 152

    /** 主锚点：`k0.q` after —— 宿主刷新 tab 条后补我们的页并再刷一次。 */
    internal const val SIG_ANCHOR = "unlock.parse_tab_bangumi(k0#q after)"

    /** 支撑：`view.j#getItem` after —— 认亲：只记录「我们那一份 vm.g」对应的 Fragment。 */
    internal const val SIG_CAPTURE = "unlock.parse_tab_bangumi(j#getItem after)"

    /** 支撑：`OGVDetailPageWebFragment#onCreateView` after —— 往宿主根布局里 addView 包装。 */
    internal const val SIG_COVER = "unlock.parse_tab_bangumi(WebFragment#onCreateView)"

    /** 支撑：`OGVDetailPageWebFragment#setUserVisibleHint` after —— 翻到本页才建解析页。 */
    internal const val SIG_LAZY = "unlock.parse_tab_bangumi(WebFragment#setUserVisibleHint)"

    /** 诊断/兜底：`k0#k` after —— 装配点日志 + 补一次插页（Ib 尾部被跳过时的第二落点）。 */
    internal const val SIG_ASSEMBLE = "unlock.parse_tab_bangumi(k0#k after)"

    /** 诊断：`ChatService#p0` after —— 前 5 次打返回值，定位 ya/Ib 的聊天开关门。 */
    internal const val SIG_CHAT_GATE = "unlock.parse_tab_bangumi(ChatService#p0 after)"

    private const val TAB_CTRL = "com.bilibili.bangumi.logic.page.detail.service.refactor.k0"
    private const val PAGE_ADAPTER = "com.bilibili.bangumi.ui.page.detail.view.j"
    private const val PAGE_ITEM = "com.bilibili.bangumi.ui.page.detail.vm.g"
    private const val PAGE_TYPE = "com.bilibili.bangumi.ui.page.detail.vm.OGVDetailPageType"
    private const val SEASON_R = "com.bilibili.bangumi.data.page.detail.entity.BangumiUniformSeason\$r"
    private const val SEASON_G0 = "com.bilibili.bangumi.data.page.detail.entity.BangumiUniformSeason\$g0"
    private const val TAB_LAYOUT = "com.google.android.material.tabs.TabLayout"
    private const val OBS_LIST = "androidx.databinding.ObservableArrayList"
    private const val BINDING_KT = "com.bilibili.bangumi.common.databinding.ViewBindingAdapterKt"
    private const val WEB_FRAG = "com.bilibili.bangumi.ui.common.OGVDetailPageWebFragment"
    private const val CHAT_SVC = "com.bilibili.bangumi.logic.page.detail.service.ChatService"

    /** `p0` 诊断日志上限：它被 ya/Ib/vm.b.I 反复调用，前 5 次足够定位。 */
    private const val GATE_LOG_LIMIT = 5

    /**
     * 我们自造的 web 路由：`bilibili` scheme 能被 `Uri.parse` 正常解析；host 段
     * `pnp-unlock-parse` 在宿主路由表里不存在 → `getItem` 必然走 `i(url)` 回退到
     * `OGVDetailPageWebFragment`（空白 web 占位页）。**url 参与 `getItemId`**，
     * 与宿主服务器下发的 web tab url 天然不同，androidx tag 不撞。
     */
    private const val OUR_ROUTE = "bilibili://pnp-unlock-parse/entry"

    /** tab 标题：`T` 走 databinding 自定义 tab 视图（`@{vm.title}`），纯文本即可。 */
    private const val OUR_TITLE = "解析"

    private const val LABEL = "解析"

    /** 每个 tab 适配器（= 一个详情页）→ 我们给它建的那份 `vm.g`（弱键：页面销毁即回收）。 */
    private val ourPages = Collections.synchronizedMap(WeakHashMap<Any, Any>())

    /** 我们那一份 `vm.g` 的实例集合（判「是不是我们的页」用**引用相等**）。 */
    private val ourItems = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())

    /** `view.j#getItem` 交出来的、属于我们的 Fragment（弱键，供 onCreateView 认亲）。 */
    private val ourFragments = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())

    /** 包装层 id：onCreateView / 懒建两处的幂等判据。 */
    private val ourId: Int by lazy { View.generateViewId() }

    /** `k0#q` 调用计数（诊断日志用）。 */
    private val qCalls = java.util.concurrent.atomic.AtomicInteger()

    /** `ChatService#p0` 调用计数（诊断日志用，前 [GATE_LOG_LIMIT] 次打值）。 */
    private val gateLogs = java.util.concurrent.atomic.AtomicInteger()

    // ================================================================== 安装

    /**
     * 解析类 → 取方法 → 装三个支撑钩子 → 全装上才装主锚点（见文件头 §四）。
     * 开关关闭时 [UnlockParseEntry] 调 [skip]，这里不会进。
     */
    fun install(xp: XposedInterface, cl: ClassLoader) {
        val tabCls = findClass(TAB_CTRL, cl)
        val adapterCls = findClass(PAGE_ADAPTER, cl)
        val itemCls = findClass(PAGE_ITEM, cl)
        val typeCls = findClass(PAGE_TYPE, cl)
        val rCls = findClass(SEASON_R, cl)
        val g0Cls = findClass(SEASON_G0, cl)
        val tabLayoutCls = findClass(TAB_LAYOUT, cl)
        val listCls = findClass(OBS_LIST, cl)
        val bindingCls = findClass(BINDING_KT, cl)
        val webFragCls = findClass(WEB_FRAG, cl)
        val missing = when {
            tabCls == null -> TAB_CTRL
            adapterCls == null -> PAGE_ADAPTER
            itemCls == null -> PAGE_ITEM
            typeCls == null -> PAGE_TYPE
            rCls == null -> SEASON_R
            g0Cls == null -> SEASON_G0
            tabLayoutCls == null -> TAB_LAYOUT
            listCls == null -> OBS_LIST
            bindingCls == null -> BINDING_KT
            webFragCls == null -> WEB_FRAG
            else -> null
        }
        if (missing != null) {
            registerAll(
                resolved = false, armed = false,
                reason = "$missing 解析不到（宿主改版？）→ 不插番剧 tab",
            )
            Logger.w(TAG, "bangumi parse tab: $missing missing -> no tab")
            return
        }

        // ---- 方法表（任一取不到都不装：缺支撑会出半残 UI，见 §四）
        val qm = runCatching { tabCls!!.getMethod("q", tabLayoutCls, adapterCls, listCls) }.getOrNull()
        val tm = runCatching {
            bindingCls!!.getMethod("T", tabLayoutCls, java.util.List::class.java)
        }.getOrNull()
        val notifyM = runCatching { adapterCls!!.getMethod("notifyDataSetChanged") }.getOrNull()
        val getItemM = runCatching {
            adapterCls!!.getMethod("getItem", java.lang.Integer.TYPE)
        }.getOrNull()
        val coverM = runCatching {
            webFragCls!!.getMethod(
                "onCreateView",
                android.view.LayoutInflater::class.java,
                ViewGroup::class.java,
                android.os.Bundle::class.java,
            )
        }.getOrNull()
        val hintM = runCatching {
            webFragCls!!.getMethod("setUserVisibleHint", java.lang.Boolean.TYPE)
        }.getOrNull()
        val ctorG = runCatching {
            itemCls!!.getDeclaredConstructor(typeCls, rCls, java.lang.Integer.TYPE)
        }.getOrNull()
        val ctorR = runCatching {
            rCls!!.getDeclaredConstructor(
                String::class.java, String::class.java, String::class.java, String::class.java,
                String::class.java, String::class.java, g0Cls, String::class.java,
            )
        }.getOrNull()
        val titleM = runCatching { itemCls!!.getMethod("i0", String::class.java) }.getOrNull()

        val lacking = buildString {
            if (qm == null) append("k0#q ")
            if (tm == null) append("T ")
            if (notifyM == null) append("notifyDataSetChanged ")
            if (getItemM == null) append("getItem ")
            if (coverM == null) append("onCreateView ")
            if (hintM == null) append("setUserVisibleHint ")
            if (ctorG == null) append("g.<init> ")
            if (ctorR == null) append("r.<init> ")
            if (titleM == null) append("g#i0 ")
        }.trim()
        if (lacking.isNotEmpty()) {
            registerAll(
                resolved = false, armed = false,
                reason = "$lacking 取不到 → 不插番剧 tab（避免只有标题/只有占位）",
            )
            Logger.w(TAG, "bangumi parse tab: methods missing: $lacking")
            return
        }

        // ---- 支撑钩子：先全部装上，任一失败都不插页
        val captureOk = armCapture(xp, getItemM!!, listCls!!)
        val coverOk = armCover(xp, coverM!!)
        val lazyOk = armLazy(xp, hintM!!)
        if (!captureOk || !coverOk || !lazyOk) {
            val why = buildString {
                if (!captureOk) append("getItem ")
                if (!coverOk) append("onCreateView ")
                if (!lazyOk) append("setUserVisibleHint ")
            }.trim() + " 装不上 → 不插番剧 tab"
            registerAll(resolved = false, armed = false, reason = why)
            Logger.w(TAG, "bangumi parse tab: support hooks failed: $why")
            return
        }

        // ---- 主锚点
        val anchorOk = armAnchor(
            xp = xp,
            qMethod = qm!!,
            tMethod = tm!!,
            notifyMethod = notifyM!!,
            adapterCls = adapterCls!!,
            ctorG = ctorG!!,
            ctorR = ctorR!!,
            titleMethod = titleM!!,
            typeCls = typeCls!!,
        )
        registerAll(
            resolved = true, armed = anchorOk,
            reason = if (anchorOk) {
                "k0#q after：列表里没有「$LABEL」页就 new vm.g(WEB_OPERATION) 追加 + notify + T"
            } else {
                "k0#q 钩子装不上 → 不插番剧 tab（支撑钩子已装，但无入口不生效）"
            },
        )

        // ---- 诊断/兜底钩（2026-11-06 新增；不参与「全装上才插页」的门，失败只掉诊断）
        val assembleOk = armAssemble(
            xp = xp,
            tabCls = tabCls!!,
            tMethod = tm,
            notifyMethod = notifyM,
            listCls = listCls!!,
            ctorG = ctorG,
            ctorR = ctorR,
            titleMethod = titleM,
            typeCls = typeCls,
        )
        val gateOk = armChatGate(xp, cl)
        HookRegistry.register(
            F, SITE, SIG_ASSEMBLE, resolved = true, armed = assembleOk,
            reason = if (assembleOk) {
                "k0#k after：装配日志 + 列表≥2 时补插一次（Ib 尾部被 p0 跳过的兜底）"
            } else {
                "k0#k 解析不到（宿主改版），只剩 k0#q 锚点"
            },
        )
        HookRegistry.register(
            F, SITE, SIG_CHAT_GATE, resolved = true, armed = gateOk,
            reason = if (gateOk) {
                "ChatService#p0 after：前 5 次打返回值（true 会整段跳过 ya/Ib 的 tab 流程）"
            } else {
                "ChatService#p0 解析不到，诊断缺失"
            },
        )
        Logger.i(
            TAG,
            "bangumi parse tab armed=$anchorOk (support=3/3, assemble=$assembleOk, gate=$gateOk)",
        )
    }

    /** 开关关闭：登记站点未装（不出任何入口）。 */
    fun skip(reason: String) {
        registerAll(resolved = false, armed = false, reason = reason)
        Logger.w(TAG, "bangumi parse tab skipped: $reason")
    }

    /** 四个登记位一起写（同一结论，逐条可读）。 */
    private fun registerAll(resolved: Boolean, armed: Boolean, reason: String) {
        for (sig in arrayOf(SIG_ANCHOR, SIG_CAPTURE, SIG_COVER, SIG_LAZY)) {
            HookRegistry.register(F, SITE, sig, resolved = resolved, armed = armed, reason = reason)
        }
    }

    // ================================================================== 钩子

    /**
     * 主锚点 `k0.q(TabLayout, view.j, ObservableArrayList)` after（dex 38007）。
     * 宿主刷完 tab 条后补我们的页 —— 逐字复刻宿主自己 `q` 的两条语句（notify → T）。
     */
    private fun armAnchor(
        xp: XposedInterface,
        qMethod: Method,
        tMethod: Method,
        notifyMethod: Method,
        adapterCls: Class<*>,
        ctorG: java.lang.reflect.Constructor<*>,
        ctorR: java.lang.reflect.Constructor<*>,
        titleMethod: Method,
        typeCls: Class<*>,
    ): Boolean = runCatching {
        xp.hook(qMethod)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE, SIG_ANCHOR))
            .intercept { chain ->
                val out = chain.proceed()
                runCatching {
                    // 内层 runCatching 与外层 isSuccess 的 runCatching 标签同名，
                    // 刻意不用 return@runCatching（有二义性告警），用 ?.let 短路。
                    chain.args.getOrNull(0)?.let { tabLayout ->
                        chain.args.getOrNull(1)?.let { adapter ->
                            (chain.args.getOrNull(2) as? MutableList<Any?>)?.let { list ->
                                // 诊断：q 到底来没来 / 来的时候列表里有没有我们那页
                                qCalls.incrementAndGet().let { n ->
                                    val ours = ourPages[adapter]?.let { p ->
                                        list.any { it === p }
                                    } == true
                                    Logger.i(
                                        TAG,
                                        "k0#q #$n list=${list.size} ours=$ours " +
                                            "adapter=${System.identityHashCode(adapter)}",
                                    )
                                }
                                ensurePage(
                                    tabLayout = tabLayout,
                                    adapter = adapter,
                                    list = list,
                                    notifyMethod = notifyMethod,
                                    tMethod = tMethod,
                                    ctorG = ctorG,
                                    ctorR = ctorR,
                                    titleMethod = titleMethod,
                                    typeCls = typeCls,
                                )
                            }
                        }
                    }
                }.onFailure { logOnce("inject", it) }
                out
            }
    }.isSuccess

    /**
     * 幂等插页：列表里已有**同一实例** → 什么都不做；
     * 否则 new 一份宿主 `vm.g` → 设标题 → 追加 → notify → T（顺序与宿主 `q` 一致）。
     */
    private fun ensurePage(
        tabLayout: Any,
        adapter: Any,
        list: MutableList<Any?>,
        notifyMethod: Method,
        tMethod: Method,
        ctorG: java.lang.reflect.Constructor<*>,
        ctorR: java.lang.reflect.Constructor<*>,
        titleMethod: Method,
        typeCls: Class<*>,
    ) {
        val existing = ourPages[adapter]
        if (existing != null) {
            if (list.any { it === existing }) return // 已在列表（宿主没重建过）→ 不动
            list.add(existing) // 宿主重建列表时把我们那份丢了 → 原实例补回去
        } else {
            val item = createItem(list.size, ctorG, ctorR, titleMethod, typeCls) ?: return
            ourPages[adapter] = item
            ourItems[item] = true
            list.add(item)
        }
        notifyMethod.invoke(adapter)
        tMethod.invoke(null, tabLayout, list)
        Logger.i(TAG, "番剧「$LABEL」tab 已插入（第 ${list.size} 页）")
    }

    /** `new vm.g(WEB_OPERATION, r(OUR_ROUTE), index)` + `i0("解析")`（宿主类宿主构造）。 */
    private fun createItem(
        index: Int,
        ctorG: java.lang.reflect.Constructor<*>,
        ctorR: java.lang.reflect.Constructor<*>,
        titleMethod: Method,
        typeCls: Class<*>,
    ): Any? = runCatching {
        val type = typeCls.getField("WEB_OPERATION").get(null)
        // r 的 8 参构造按位置赋值：第 4 参 = 字段 d（web url），其余全 null —— 构造体只做 iput。
        val r = ctorR.newInstance(null, null, null, OUR_ROUTE, null, null, null, null)
        val item = ctorG.newInstance(type, r, index)
        titleMethod.invoke(item, OUR_TITLE)
        item
    }.onFailure { logOnce("create item", it) }.getOrNull()

    /**
     * `view.j#getItem(I)` after（dex 56169）：`list[pos] === 我们那一份` 才认亲。
     * 宿主自己的 web 页 / 其它位置的页一律不记。
     */
    private fun armCapture(
        xp: XposedInterface,
        getItemMethod: Method,
        listCls: Class<*>,
    ): Boolean = runCatching {
        xp.hook(getItemMethod)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE, SIG_CAPTURE))
            .intercept { chain ->
                val out = chain.proceed()
                runCatching {
                    chain.thisObject?.let { adapter ->
                        ourPages[adapter]?.let { item ->
                            (chain.args.getOrNull(0) as? Number)?.toInt()?.let { pos ->
                                listOf(adapter, listCls)?.let { list ->
                                    if (list.getOrNull(pos) === item) {
                                        out?.let { ourFragments[it] = true }
                                    }
                                }
                            }
                        }
                    }
                }.onFailure { logOnce("capture fragment", it) }
                out
            }
    }.isSuccess

    /** 按**类型**扫 adapter 的 `ObservableArrayList` 字段（宿主字段 `b`，按类型更抗改动）。 */
    private fun listOf(adapter: Any, listCls: Class<*>): List<*>? {
        var cls: Class<*>? = adapter.javaClass
        while (cls != null) {
            val c = cls
            for (f in runCatching { c.declaredFields }.getOrDefault(emptyArray())) {
                if (f.type != listCls) continue
                val v = runCatching {
                    f.isAccessible = true
                    f.get(adapter)
                }.getOrNull()
                if (v is List<*>) return v
            }
            cls = c.superclass
        }
        return null
    }

    /**
     * `OGVDetailPageWebFragment#onCreateView` after（dex 42293）：**不替换返回值**，
     * 只往宿主返回的根布局（ConstraintLayout）里 addView 一个不透明包装，包装先留空。
     */
    private fun armCover(xp: XposedInterface, coverMethod: Method): Boolean = runCatching {
        xp.hook(coverMethod)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE, SIG_COVER))
            .intercept { chain ->
                val out = chain.proceed()
                runCatching {
                    chain.thisObject?.let { frag ->
                        if (ourFragments.containsKey(frag)) {
                            cover(out)
                            // 「先 primary 后 onCreateView」的顺序：建完包装再看一眼可见性
                            if (hintOf(frag)) ensureParsePage(frag)
                        }
                    }
                }.onFailure { logOnce("cover", it) }
                out
            }
    }.isSuccess

    /**
     * `setUserVisibleHint(Z)` after（dex 42297）：用户真的翻到本页时才建解析页
     * （见文件头 §三：offscreen=2 会预加载本页，不懒建会白跑一次线路搜索）。
     */
    private fun armLazy(xp: XposedInterface, hintMethod: Method): Boolean = runCatching {
        xp.hook(hintMethod)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE, SIG_LAZY))
            .intercept { chain ->
                val out = chain.proceed()
                runCatching {
                    chain.thisObject?.let { frag ->
                        if (ourFragments.containsKey(frag) &&
                            (chain.args.getOrNull(0) as? Boolean) == true
                        ) {
                            ensureParsePage(frag)
                        }
                    }
                }.onFailure { logOnce("lazy page", it) }
                out
            }
    }.isSuccess

    /** 往宿主根布局里盖一块不透明包装（一次性，幂等）。 */
    private fun cover(returned: Any?) {
        val root = returned as? ViewGroup ?: return
        if (runCatching { root.findViewById<View>(ourId) }.getOrNull() != null) return
        val ctx = runCatching { root.context }.getOrNull() ?: return
        val wrap = FrameLayout(ctx).apply {
            id = ourId
            // 抄宿主这块页自己的背景；抄不到退主题 colorBackground（web 页的底色在
            // onViewCreated 才 setBackgroundColor，这里大概率拿不到，走兜底）
            background = runCatching { root.background }.getOrNull() ?: themedBackground(ctx)
            isClickable = true // 吃掉空白处点击，别让底下的 web 容器抢走手势
            isFocusable = true
        }
        root.addView(
            wrap,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        Logger.i(TAG, "「$LABEL」包装已挂到番剧 tab（${root.javaClass.simpleName}）")
    }

    /** 包装若还空着，就把解析页填进去（懒建的唯一落点，幂等）。 */
    private fun ensureParsePage(frag: Any) {
        val root = runCatching {
            frag.javaClass.getMethod("getView").invoke(frag) as? ViewGroup
        }.getOrNull() ?: return
        val wrap = runCatching { root.findViewById<View>(ourId) as? ViewGroup }.getOrNull() ?: return
        if (wrap.childCount > 0) return
        val ctx = runCatching { wrap.context }.getOrNull() ?: return
        val page = runCatching { UnlockParsePage.create(ctx) }.getOrNull() ?: return
        wrap.addView(
            page,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        Logger.i(TAG, "「$LABEL」页已挂到番剧 tab")
    }

    /** `Fragment#getUserVisibleHint()`（androidx，公开方法）。 */
    private fun hintOf(frag: Any): Boolean = runCatching {
        frag.javaClass.getMethod("getUserVisibleHint").invoke(frag) as? Boolean
    }.getOrNull() == true

    // ================================================================== 诊断/兜底

    /**
     * 诊断/兜底 `k0#k` after（dex 38001，装配点：setAdapter + setupWithViewPager + T，
     * 调用方只有 `BangumiDetailActivityV3#ya`）。
     *
     * - 打一行装配日志（adapter 身份 + 列表大小），定位「装配是否发生过」；
     * - 若此时列表已有 ≥2 项（简介/评论就位）且我们那页还没插，**补插一次** ——
     *   兜底「`Ib` 尾部被 `ChatService.p0()` 为真整段跳过、`q` 永远不来」的页面。
     *   `k` 的参数就是 `(vm.b, view.j, TabLayout, ViewPager, ...)`，adapter/TabLayout
     *   直接取参数，列表按类型扫 adapter 字段（`view.j.b`，dex 实证类型精确为
     *   `ObservableArrayList`）。
     */
    private fun armAssemble(
        xp: XposedInterface,
        tabCls: Class<*>,
        tMethod: Method,
        notifyMethod: Method,
        listCls: Class<*>,
        ctorG: java.lang.reflect.Constructor<*>,
        ctorR: java.lang.reflect.Constructor<*>,
        titleMethod: Method,
        typeCls: Class<*>,
    ): Boolean {
        val kMethod = runCatching {
            tabCls.declaredMethods.singleOrNull { it.name == "k" && it.parameterCount == 6 }
        }.getOrNull()
        if (kMethod == null) {
            Logger.w(TAG, "k0#k not found -> assemble diag/fallback disabled")
            return false
        }
        return runCatching {
            xp.hook(kMethod)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_ASSEMBLE))
                .intercept { chain ->
                    val out = chain.proceed()
                    runCatching {
                        val adapter = chain.args.getOrNull(1)
                        val tabLayout = chain.args.getOrNull(2)
                        val list = adapter?.let { listOf(it, listCls) } as? MutableList<Any?>
                        Logger.i(
                            TAG,
                            "k0#k assembled adapter=${adapter?.let { System.identityHashCode(it) }} " +
                                "list=${list?.size ?: -1}",
                        )
                        if (adapter != null && tabLayout != null && list != null && list.size >= 2) {
                            ensurePage(
                                tabLayout = tabLayout,
                                adapter = adapter,
                                list = list,
                                notifyMethod = notifyMethod,
                                tMethod = tMethod,
                                ctorG = ctorG,
                                ctorR = ctorR,
                                titleMethod = titleMethod,
                                typeCls = typeCls,
                            )
                        }
                    }.onFailure { logOnce("assemble", it) }
                    out
                }
        }.isSuccess
    }

    /**
     * 诊断 `ChatService#p0` after：true = 聊天室模式 —— `ya()` 开头直接 return
     * （adapter 都不建），`Ib()` 尾部整段跳过（`q` 不调）。前 [GATE_LOG_LIMIT] 次
     * 打返回值即可定位这扇门。
     */
    private fun armChatGate(xp: XposedInterface, cl: ClassLoader): Boolean {
        val p0 = runCatching { findClass(CHAT_SVC, cl)?.getDeclaredMethod("p0") }.getOrNull()
        if (p0 == null) {
            Logger.w(TAG, "ChatService#p0 not found -> gate diag disabled")
            return false
        }
        return runCatching {
            xp.hook(p0)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_CHAT_GATE))
                .intercept { chain ->
                    val out = chain.proceed()
                    runCatching {
                        val n = gateLogs.incrementAndGet()
                        if (n <= GATE_LOG_LIMIT) {
                            Logger.i(TAG, "ChatService#p0 #$n -> $out")
                        }
                    }
                    out
                }
        }.isSuccess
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

    /** 每个「哪里」只报一次（同一处失败反复走时不再刷屏，但不同处各自可见）。 */
    private val loggedWheres: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun logOnce(where: String, t: Throwable) {
        if (!loggedWheres.add(where)) return
        Logger.w(TAG, "$where: " + t.javaClass.simpleName + ": " + t.message)
    }
}
