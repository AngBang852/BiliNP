package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger

/**
 * 「屏蔽分区」的候选名单 —— **从宿主自己的卡片里攒出来**，不硬编码一张会过期的分区表。
 *
 * 用户 2026-10-20 定案：
 *
 * > 屏蔽分区和屏蔽频道做成弹出式窗口选择吧，分区和频道都是固定的，直接列表勾选。
 * > （随后）分区列表勾选吧。频道有点太多了还是输入框填吧。
 *
 * ⇒ 分区 = 勾选列表；频道 = 逗号分隔输入框（候选太多，见 [HomeFilterKeywordMenu]）。
 *
 * ## 名单怎么来
 *
 * 每张 pegasus 卡片都带 `args.rname`（上游 `PegasusPatch` 就按它过滤）。过滤钩子在遍历卡片时
 * 顺手把 rname 累积进 [HomeFilterConfig.KEY_SEEN_RNAMES]（逗号分隔、去重、排序、上限 64）。
 * 好处：**只出现用户自己首页真实存在的分区**，不会列出一堆他用不到的选项，也不怕官方改名。
 *
 * 首次安装时名单为空 —— 弹窗给一句「先刷一次首页」，不假装有数据。
 */
internal object HomeTaxonomy {

    /** 名单上限（与 `TextListAction.MAX_LINES` 同量级，防脏数据把配置撑爆）。 */
    internal const val MAX_ENTRIES = 64

    /**
     * 内存缓存：过滤钩子**每张卡都会调** [observeRname]，每次都读一遍 SP + split 太浪费；
     * 这里缓存已知名单，命中就早退（热路径只剩一次 HashSet.contains）。
     */
    @Volatile
    private var cache: MutableSet<String>? = null

    private fun known(): MutableSet<String> {
        cache?.let { return it }
        val set = list().toMutableSet()
        cache = set
        return set
    }

    /** 累积见过的分区名；返回是否新增了条目（用于只读日志）。 */
    internal fun observeRname(rname: String?): Boolean {
        val name = rname?.trim().orEmpty()
        if (name.isEmpty() || name.length > 32) return false
        val set = known()
        if (!set.add(name)) return false
        val next = set.sorted().take(MAX_ENTRIES)
        val ok = Prefs.putLocal(HomeFilterConfig.KEY_SEEN_RNAMES, next.joinToString(","))
        if (ok) Logger.i("roam", "home_rname observed total=${next.size}")
        return ok
    }

    /**
     * 固定分区名单（B 站一级分区，`rname` 的常见取值）。
     *
     * 用户 2026-10-20：「屏蔽分区直接列表列出来啊，就固定的那些。」
     * ⇒ 弹窗永远有这份基线可选；运行期攒到的额外名字（[KEY_SEEN_RNAMES]）并集追加在后面，
     * 两者都列出来，既"直接能勾"又不丢新分区。
     */
    private val FIXED_RNAMES: List<String> = listOf(
        // 旧版一级分区
        "动画", "番剧", "国创", "音乐", "舞蹈", "游戏", "知识", "科技",
        "运动", "汽车", "生活", "美食", "动物圈", "鬼畜", "时尚", "资讯",
        "娱乐", "影视", "纪录片", "电影", "电视剧", "综艺",
        // 2026-11-29 按当前 B 站常见分区补充（运行期仍会继续累积真实 rname）
        "篮球", "足球", "健身", "手工", "绘画", "出行", "三农", "亲子",
        "家居", "情感", "健康", "科学科普", "人文历史", "财经商业",
        "校园学习", "职业职场", "设计创意", "人工智能", "AI",
    )

    /** 弹窗候选 = 固定分区 ∪ 运行期见过的分区（去重、排序）。 */
    internal fun candidates(): List<String> =
        (FIXED_RNAMES + list()).distinct().sorted().take(MAX_ENTRIES)
    /** 已见过的分区名（排序后）。 */
    internal fun list(): List<String> =
        Prefs.string(HomeFilterConfig.KEY_SEEN_RNAMES)
            .split(',', '，', '、', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
            .take(MAX_ENTRIES)

    /** 当前已勾选（= 屏蔽）的分区。 */
    internal fun selected(): Set<String> =
        Prefs.string(HomeFilterConfig.KEY_CATEGORIES)
            .split(',', '，', '、', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    /** 保存勾选结果（逗号分隔写回 `roam.home.categories`）。 */
    internal fun saveSelected(values: Collection<String>): Boolean {
        val text = values.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_ENTRIES)
            .joinToString(",")
        return Prefs.putLocal(HomeFilterConfig.KEY_CATEGORIES, text)
    }

    /** 菜单摘要：已屏蔽 n 个（名单里 m 个可选）。 */
    internal fun summary(): String {
        val sel = selected()
        val all = candidates()
        if (sel.isEmpty()) {
            return if (all.isEmpty()) "还没攒到分区名单（先刷一次首页）" else "未屏蔽（${all.size} 个可选）"
        }
        return "已屏蔽 ${sel.size} 个" + if (all.isEmpty()) "" else "（${all.size} 个可选）"
    }
}
