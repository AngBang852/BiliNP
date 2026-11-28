package com.bilipnp.app.feature.entry.menu

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.entry.PrefKit

/**
 * 主菜单。结构**逐条照抄 BiliRoamingX（哔哩漫游X 整合包）的 `biliroaming_settings.xml`**。
 *
 * 用户 2026-10-16（m00605）定案：
 * 「你就完全按照哔哩漫游x的菜单结构包括菜单项目名称都按他的来，功能不能少只能多。
 *   另外空降助手哔哩漫游x是通过搜索硬长字出来的，我们直接放在解锁番剧限制下面就行，
 *   其他没有对应的项目放搜索页项目下面。」
 *
 * 用户 2026-10-16（m01075）追加三条：
 * 1. 「入口和主菜单和漫游X要一样不需要说明小字。有说明小字的也按照漫游X来」
 *    → 本页**所有行一律不写摘要**（上游根菜单 14 条全部没有 `android:summary`，
 *      见 `_scratch_brx/biliroaming_settings.xml`）；子页摘要由 [MenuKit.alignToUpstream] 统一对齐。
 * 2. 「最上面的总开关不需要」→ 已从本页移除；用户 m01185 进一步取消了整个「功能总闸」组的 UI。
 * 3. 顺序问题 → 见 [MenuKit.section] 里的显式 order 说明。
 *
 * ## BiliRoamingX 根菜单原样（14 条 / 5 组，无任何摘要）
 *
 * ```
 * ①  解锁番剧限制                     → UnlockAreaLimitFragment
 * ②  播放器 首页 动态页 我的页 直播间 视频详情页 用户空间页 搜索页
 * ③  杂项 工具
 * ④  备份与恢复
 * ⑤  重启 关于
 * ```
 *
 * 本模块的对应关系：
 * - 上游 14 条**一条不少**，标题与顺序照抄；
 * - 「空降助手」是本模块独有，按用户指令插在「解锁番剧限制」**正下方**；
 * - 「其他（漫游X 无对应项）」是本模块独有，按用户指令挂在「搜索页」**正下方**；
 * - 「重启」在本模块是真动作（结束宿主进程，由用户自己重进），不是跳转。
 *
 * 与 10-13 版「一列平铺」和 10-16 版「6 个动作型一级入口」都不同：这一版**唯一**的
 * 一级维度是 BiliRoamingX 的「归属页面」。
 */
internal object RootMenu {

    private const val TITLE = "哔哩NP"

    fun setTitle(screen: Any) {
        PrefKit.set(screen, "setTitle", TITLE)
    }

    /**
     * 根菜单本体。
     *
     * ★ 2026-10-28 用户重定位（m01812 / m01911）：
     * 「原来的功能菜单加的不对删了」「先把菜单设计好，全部功能做好，我看浏览器就行」
     * 「建一个文档记录原有设置项以便后面加回来」→ 已生成 `docs/菜单-设置项总账.md`
     * （185 项 / 42 组 / 20 页，脚本 `tools/_gen_menu_inventory.py` 可重跑）。
     *
     * 本页按**用户要做的事**分 4 张卡片，而不是照抄上游的「归属页面」平铺：
     *
     * | 卡片 | 放什么 | 为什么 |
     * |---|---|---|
     * | 播放与番剧 | 解锁番剧限制、空降助手 | 这是装上模块最先要开的两项，放最上面 |
     * | 页面净化 | 播放器 / 首页 / 动态页 / 我的页 / 直播间 / 视频详情页 / 用户空间页 / 搜索页 | 都是「按页面去掉不要的东西」，同一类动作归一张卡 |
     * | 通用与工具 | 杂项、工具 | 跨页面的零散项与一次性动作 |
     * | 数据与关于 | 备份与恢复、重启、关于 | 运维类 |
     *
     * 顺序即优先级：越靠上越常用。新增项时按「它属于哪张卡」落位，不再新增一级卡片。
     */
    fun addRootNav(screen: Any, ctx: Context, cl: ClassLoader) {
        setTitle(screen)

        MenuKit.section(screen, ctx, cl, "播放与番剧") {
            it(navPage(ctx, cl, "bilipnp_nav_unlock", "解析播放", MenuKit.PAGE_UNLOCK))
            it(MenuKit.nav(ctx, cl, "bilipnp_nav_sponsor", "空降助手", "", MenuKit.PAGE_SPONSOR))
            it(navPage(ctx, cl, "bilipnp_nav_player", "播放器", MenuKit.PAGE_PLAYER))
        }

        MenuKit.section(screen, ctx, cl, "页面净化") {
            it(navPage(ctx, cl, "bilipnp_nav_beauty", "美化", MenuKit.PAGE_BEAUTY))
            it(navPage(ctx, cl, "bilipnp_nav_bottom_items", "底栏", MenuKit.PAGE_BOTTOM_ITEMS))
            it(navPage(ctx, cl, "bilipnp_nav_home", "首页", MenuKit.PAGE_HOME))
            it(navPage(ctx, cl, "bilipnp_nav_dynamic", "动态页", MenuKit.PAGE_DYNAMIC))
            it(navPage(ctx, cl, "bilipnp_nav_mine", "我的页", MenuKit.PAGE_MINE))
            it(navPage(ctx, cl, "bilipnp_nav_live", "直播间", MenuKit.PAGE_LIVE))
            it(navPage(ctx, cl, "bilipnp_nav_video", "视频详情页", MenuKit.PAGE_VIDEO))
            it(navPage(ctx, cl, "bilipnp_nav_space", "用户空间页", MenuKit.PAGE_SPACE))
            it(navPage(ctx, cl, "bilipnp_nav_search", "搜索页", MenuKit.PAGE_SEARCH))
        }

        MenuKit.section(screen, ctx, cl, "通用与工具") {
            it(navPage(ctx, cl, "bilipnp_nav_misc", "杂项", MenuKit.PAGE_MISC))
            it(navPage(ctx, cl, "bilipnp_nav_tool", "工具", MenuKit.PAGE_TOOL))
        }

        // ★ 2026-10-29 用户：「功能页关于项目删掉，备份与恢复移到设置页做成可展开的面板」。
        //   「数据与关于」这一组原本只有这两条，两条都搬走后整组删除。
        //   备份动作要读写**宿主进程内**的 SharedPreferences，所以仍留在宿主菜单里，
        //   只是改挂在「设置」页（`Tabs.settings`）的一张可展开卡里。
        //   「关于」页整体下线（版本/框架信息已经在首页系统信息卡上）。
    }

    private fun navPage(
        ctx: Context, cl: ClassLoader,
        key: String, title: String, pageId: String,
    ): Any? = MenuKit.nav(ctx, cl, key, title, "", pageId)

    /**
     * 「重启」：`Process.killProcess(myPid())` 把宿主进程干掉。
     *
     * 上游 BiliRoamingX 的 `reboot` 也是这个语义（游X 里它同样是一个动作行，不是跳转）。
     * 先弹一句提示再延迟 700ms 执行，否则用户看不到任何反馈、会以为菜单点坏了。
     * 不做二次确认 —— 上游没有，而且重进客户端本来就是零成本操作。
     */
    private fun reboot(ctx: Context) {
        MenuKit.toast(ctx, "正在重启哔哩哔哩…")
        Handler(Looper.getMainLooper()).postDelayed({
            runCatching { Process.killProcess(Process.myPid()) }
                .onFailure { Logger.w("entry", "reboot failed: ${it.javaClass.simpleName}") }
        }, 700L)
    }
}
