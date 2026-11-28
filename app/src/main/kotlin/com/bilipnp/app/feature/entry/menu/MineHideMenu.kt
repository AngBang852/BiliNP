package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.feature.roam.MineHideAction
import com.bilipnp.app.feature.adblock.JsonHookFeature

/** Native checkbox body for 「我的页 → 需要隐藏的项目」. */
internal object MineHideMenu {

    /**
     * 「我的」页的真实展示顺序（2026-11-28 用户定案：「勾选项按实际我的页顺序排序」）。
     *
     * 渲染序 = 页面上从上到下、每个分区里从左到右（宫格 4 列一行行排）。分两层写：
     * 1. [PAGE_ORDER]：分区/单行大块从上到下；
     * 2. [GRID_ORDER]：宫格分区内部从左到右、再下一行。
     * 清单里其余条目（服务端临时活动位等）按快照顺序排在最后，不打乱已知顺序。
     */
    private val PAGE_ORDER = listOf(
        "离线缓存", "历史记录", "我的收藏", "稍后再看",
        "创作中心",
        "我的服务",
        "更多服务",
        "推荐服务",
        "其他设置",
    )

    /**
     * 宫格分区内部：从左到右逐行（4 列宫格的阅读顺序）。
     * 顺序实测自真机清单（2026-11-28 用户校正：设置后面是我的预约、下载管理）。
     */
    private val GRID_ORDER = listOf(
        // 创作中心（moduleType=4 宫格）
        "稿件管理", "数据中心", "有奖活动",
        // 我的服务
        "在用小程序", "个性装扮", "会员购订单", "我的游戏",
        // 更多服务
        "找游戏", "游戏排行榜", "游戏礼包", "我的课程", "我的直播", "漫画",
        "必火推广", "社区中心", "哔哩哔哩公益", "工房", "能量加油站", "充电",
        "英雄联盟S16", "听视频", "未成年人守护", "有奖发布", "查看更多",
        "设置", "我的预约", "下载管理", "游戏中心",
        // 推荐服务
        "直播中心", "免流量服务", "会员购中心", "我的钱包",
        // 其他设置
        "联系客服",
    )

    /** 禁用条目：只显示、不可勾（2026-11-28 用户定案）。 */
    private val LOCKED = setOf(JsonHookFeature.PROTECTED_MINE_TITLES.first(), JsonHookFeature.PROTECTED_MINE_TITLES.last())

    private fun rank(label: String): Pair<Int, Int> {
        // 分区块优先（PAGE_ORDER 序），宫格内条目按 GRID_ORDER 紧随其后，未知条目殿后
        val p = PAGE_ORDER.indexOf(label)
        if (p >= 0) return 0 to p
        val g = GRID_ORDER.indexOf(label)
        if (g >= 0) return 1 to g
        return 2 to 0
    }

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        val selected = MineHideAction.selected()
        MenuKit.add(
            screen,
            MenuKit.checkListBody(
                MenuKit.PAGE_PICK_MINE,
                items = {
                    // 按真实页面顺序排：已知条目按 PAGE_ORDER/GRID_ORDER，未知条目保持快照序殿后
                    MineHideAction.candidates()
                        .map { it.label to (it.label in selected) }
                        .sortedWith(
                            compareBy({ rank(it.first).first }, { rank(it.first).second }, { Int.MAX_VALUE }),
                        )
                },
                emptyText = MineHideAction.MSG_NO_CANDIDATES,
                // 禁用条目不参与勾选集：save 前剔除（它们本来就不该入库）
                onSave = { picked -> MenuKit.toast(ctx, MineHideAction.save(picked.filter { it !in LOCKED }.toSet())) },
                disabled = LOCKED,
            ),
        )
        // ★ 2026-11-28 用户定案：「全部取消隐藏」这一行去掉 —— 取消勾选再保存即可清空，
        //   专门的清空行反而让「误全选保护」类逻辑有了借口，也多占一行。
    }
}
