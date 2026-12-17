package com.bilipnp.app.feature.entry.menu

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.entry.PrefKit

/**
 * 主菜单。根菜单按归属页面划分为一级入口，无任何摘要。
 *
 * 一级入口：解锁番剧限制 / 播放器 / 首页 / 动态页 / 我的页 / 直播间 / 视频详情页 /
 * 用户空间页 / 搜索页 / 杂项 / 备份与恢复 / 关于；另有「空降助手」与「重启」。
 * 所有行一律不写摘要，子页摘要由 [MenuKit.applyEntrySummaries] 统一对齐。
 * 「重启」是动作行（结束宿主进程，由用户自己重进），不是跳转。
 */
internal object RootMenu {

    private const val TITLE = "哔哩NP"

    fun setTitle(screen: Any) {
        PrefKit.set(screen, "setTitle", TITLE)
    }

    /**
     * 根菜单本体。
     *
     * 2026-12-03 起根菜单只剩一张卡，不再分「播放与番剧 / 页面净化 / 通用与工具」。
     * `MenuKit.section(..., "")` 的空标题表示不画分组头。
     */
    fun addRootNav(screen: Any, ctx: Context, cl: ClassLoader) {
        setTitle(screen)

        // 2026-12-03 根菜单不再分「播放与番剧 / 页面净化 / 通用与工具」，
        // 合并成一张卡（空标题 = 原生渲染器不画分组标题，只画一个卡片）。
        MenuKit.section(screen, ctx, cl, "") {
            it(MenuKit.nav(ctx, cl, "bilipnp_nav_sponsor", "空降助手", "", MenuKit.PAGE_SPONSOR))
            it(navPage(ctx, cl, "bilipnp_nav_player", "播放器", MenuKit.PAGE_PLAYER))
            it(navPage(ctx, cl, "bilipnp_nav_beauty", "美化", MenuKit.PAGE_BEAUTY))
            it(navPage(ctx, cl, "bilipnp_nav_bottom_items", "底栏", MenuKit.PAGE_BOTTOM_ITEMS))
            it(navPage(ctx, cl, "bilipnp_nav_home", "首页", MenuKit.PAGE_HOME))
            it(navPage(ctx, cl, "bilipnp_nav_dynamic", "动态页", MenuKit.PAGE_DYNAMIC))
            it(navPage(ctx, cl, "bilipnp_nav_mine", "我的页", MenuKit.PAGE_MINE))
            it(navPage(ctx, cl, "bilipnp_nav_live", "直播间", MenuKit.PAGE_LIVE))
            it(navPage(ctx, cl, "bilipnp_nav_video", "视频详情页", MenuKit.PAGE_VIDEO))
            it(navPage(ctx, cl, "bilipnp_nav_space", "用户空间页", MenuKit.PAGE_SPACE))
            it(navPage(ctx, cl, "bilipnp_nav_search", "搜索页", MenuKit.PAGE_SEARCH))
            it(navPage(ctx, cl, "bilipnp_nav_misc", "杂项", MenuKit.PAGE_MISC))
            // 2026-12-17：更新检查只在模块 App 进程里跑（不在这里联网），这一行只负责把人送过去。
            it(MenuKit.actionRow(ctx, cl, "bilipnp_nav_update", "检查更新", "") { openUpdatePage(ctx) })
        }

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
     * 「检查更新」：拉起模块 App 的设置页（那一页才有更新内容与下载入口）。
     *
     * 用**显式 ComponentName**（Manifest 注释里的安全约定：宿主内不得用隐式 action 跳转，
     * 否则任何应用声明同一 action 都能顶包）。
     * 补丁版用户桌面没有模块 App 图标：启动失败就直接开频道下载页，不让这一行点下去毫无反应。
     */
    private fun openUpdatePage(ctx: Context) {
        val app = ctx.applicationContext ?: ctx
        val page = android.content.Intent()
            .setClassName("com.bilipnp.app", "com.bilipnp.app.ui.SettingsActivity")
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        val opened = runCatching { app.startActivity(page); true }.getOrDefault(false)
        Logger.i("update", "host check-update entry opened=$opened")
        if (opened) return
        val home = android.content.Intent(
            android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse(com.bilipnp.app.core.update.UpdateSources.home()),
        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { app.startActivity(home) }.onFailure {
            MenuKit.toast(app, "未安装模块应用，请到频道查看最新版")
        }
    }

    /**
     * 「重启」：`Process.killProcess(myPid())` 把宿主进程干掉。
     *
     * 这是一个动作行，不跳转。
     * 先弹一句提示再延迟 700ms 执行，否则用户看不到任何反馈、会以为菜单点坏了。
     * 不做二次确认 —— 重进客户端本来就是零成本操作。
     */
    private fun reboot(ctx: Context) {
        com.bilipnp.app.ui.nativeui.HostRestart.restart(ctx, ctx as? android.app.Activity)
    }
}
