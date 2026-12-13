package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.view.View

/**
 * 自有界面的**声明式模型**（唯一数据源）。
 *
 * ## 为什么要有这一层
 *
 * 2026-10-23 用户定案：「直接重写UI，按照这个模块的界面设计自有模块界面，完全不要依赖宿主了。」
 *
 * 旧界面把内容塞进宿主的 `androidx.preference.PreferenceScreen`，代价是：
 * - 行顺序/稳定 id 全受宿主 `PreferenceGroupAdapter` 的复用契约摆布（滚动错位反复出现）；
 * - 每行 8~10 次反射（`setTitle`/`setSummary`/`setChecked`…），换页 90~160ms；
 * - 宿主升级改了 preference 实现就整页崩。
 *
 * 现在改成：**页面只产出 [UiNode] 列表**，由 [UiRenderer] 用纯 `android.view` 画出来。
 * 页面定义是纯数据，可以单测；渲染是纯函数，与宿主无关。
 *
 * ## 节点种类
 *
 * | 节点 | 用途 | 交互 |
 * |---|---|---|
 * | [UiNode.Section] | 分组标题 | 无 |
 * | [UiNode.Switch] | 开关行 | 点击整行切换 |
 * | [UiNode.Nav] | 跳转行 | 点击进入子页 |
 * | [UiNode.Action] | 动作行 | 点击执行 |
 * | [UiNode.Info] | 只读说明行 | 无（不可点，视觉更弱） |
 * | [UiNode.Cycle] | 多态行 | 点击循环切换 |
 * | [UiNode.Note] | 页脚说明 | 无 |
 */
internal sealed class UiNode {

    /** 行标题（分组标题、页脚也用这个字段）。 */
    abstract val title: String

    /** 稳定键：用于状态保持与点击路由（同页内唯一）。 */
    abstract val key: String

    /** 分组标题。 */
    data class Section(
        override val title: String,
        override val key: String = "section:$title",
    ) : UiNode()

    /**
     * 开关行。
     *
     * @param read 读取当前值（每次渲染都现读，避免界面与配置脱节）
     * @param write 写入新值
     */
    data class Switch(
        override val title: String,
        override val key: String,
        val summary: String = "",
        val read: () -> Boolean,
        val write: (Boolean) -> Unit,
    ) : UiNode()

    /**
     * **开关 + 输入框**行（按关键词过滤专用）。
     *
     * 2026-10-28 用户反馈：「按关键词过滤里项目只有开关没有输入框」。
     * 根因：这些行原本用 `switchRowAction`（开关 + 点行弹 AlertDialog 输入框）实现，
     * 而 WebUI 的节点模型里只有 `switch`（纯开关），没有承载「文本值 + 开关」的节点，
     * 于是页面上只剩一个开关 —— 输入入口整块丢失。
     *
     * 本节点把两件事放进一行：右侧开关管「这组是否参与过滤」（[enabledKey]），
     * 行内输入框直接编辑值（[key]），失焦即写。
     *
     * @param key 值键（逗号分隔的文本）
     * @param enabledKey 开关键（null = 该行没有独立开关）
     */
    data class Text(
        override val title: String,
        override val key: String,
        val summary: String = "",
        val hint: String = "",
        val enabledKey: String? = null,
        /** 输入框最少显示几行（默认 2：一行装不下长内容时要能上下滚动）。 */
        val lines: Int = 2,
        val read: () -> String,
        val readEnabled: () -> Boolean = { true },
        val write: (String) -> Unit,
        val writeEnabled: (Boolean) -> Unit = {},
    ) : UiNode()

    /**
     * **可拖动高度的多行输入框**（2026-12-05 用户：「美化页的导入主题的输入框重写优化下，要可以拖动高度」）。
     *
     * 与 [Text] 的区别：[Text] 的高度由 `lines` 固定，长内容只能在框内滚动；
     * 本节点渲染成 [com.bilipnp.app.ui.nativeui.ResizableTextArea] —— 底部带一条拖拽手柄，
     * 手指上下拖动即可改变框高（约束在 [minLines] ~ [maxLines] 之间），高度按行数记在
     * UI-only 存储里，换页/重渲染/重启后恢复。用于粘贴整份 JSON 这类「内容长短不定、
     * 需要一眼看全」的场景。
     *
     * @param minLines 最小行数（默认 3，避免拖成一条线没法用）
     * @param maxLines 最大行数（默认 24，防止把整页拖没）
     * @param initialLines 初始行数（默认取 [lines]）
     */
    data class TextArea(
        override val title: String,
        override val key: String,
        val summary: String = "",
        val hint: String = "",
        val enabledKey: String? = null,
        /** 初始/缺省行数。 */
        val lines: Int = 6,
        val minLines: Int = 3,
        val maxLines: Int = 24,
        val initialLines: Int = 0,
        val read: () -> String,
        val readEnabled: () -> Boolean = { true },
        val write: (String) -> Unit,
        val writeEnabled: (Boolean) -> Unit = {},
    ) : UiNode()

    /**
     * **开关 + 下限/上限两个输入框**（按时长 / 播放量 / 评论数 / 点赞数过滤）。
     *
     * 2026-10-28 用户两轮修正：
     * ① 「过滤推荐内容里的按时长过滤、按播放量过滤、按评论数过滤、按点赞数过滤的输入框呢？」
     *    —— 这几行原本靠 `RangeRowDecorator` 在宿主视图里插输入框，WebUI 插不上；
     * ② 「这些只有一个输入框？」—— 原生版是**下限 ～ 上限两个框**，一个框表达不了区间。
     *
     * 写回时由 [write] 拼成 `1-500` 这样的区间串
     * （口径见 [com.bilipnp.app.feature.roam.HomeRangeFilter]）。
     */
    data class Range(
        override val title: String,
        override val key: String,
        val summary: String = "",
        val hint: String = "",
        val unit: String = "",
        val enabledKey: String,
        val readMin: () -> String,
        val readMax: () -> String,
        val readEnabled: () -> Boolean = { true },
        val write: (String, String) -> Unit,
        val writeEnabled: (Boolean) -> Unit = {},
    ) : UiNode()

    /**
     * **勾选列表子页入口**：页面上只有一行（带勾选数摘要），点进去才是勾选项。
     *
     * 2026-10-28 用户两轮定案：
     * ① 「屏蔽分区不是输入框，应该是固定条目勾选」「动态页里的按类型过滤的勾选项呢？
     *    不要开关勾选上就生效」→ 勾上即生效，没有开关、没有「保存」；
     * ② 「按类型过滤点开才是勾选项啊，屏蔽分区也是」「动态页的按类型过滤也是点开才是勾选项」
     *    → **不许摊在页内**，必须做成一行入口，点进子页再勾。
     *
     * 所以 [pageId] 是子页路由（WebUI 走 `checklist:<id>`，原生走 `MenuKit.PAGE_CHECKLIST_*`）。
     */
    data class CheckList(
        override val title: String,
        override val key: String,
        val summary: String = "",
        val pageId: String = "",
        val emptyText: String = "暂无可选项",
        /** 项数少时并排成一行（2026-11-08 用户：「三个勾选不能并成一排么」）。 */
        val compact: Boolean = false,
        /**
         * 只显示、不可勾选的条目（2026-11-28 用户：「设置为不可勾选就行，只显示」）。
         * 渲染为灰色行、点击无效；write 时由调用方过滤（disabled 的值绝不入库）。
         */
        val disabled: Set<String> = emptySet(),
        val read: () -> List<Pair<String, Boolean>>,
        val write: (List<String>) -> Unit,
    ) : UiNode()

    /**
     * **单选列表**（圆点选择，一页只能选一个）。
     *
     * 2026-10-29 用户：「我的页页面样式选择不要开关改成圆点选择」——
     * 三个样式（默认 / 按钮 / 列表）是**互斥取值**，用开关表达会被误读成「可以同时开」。
     * 圆点 = 单选语义，点一下立刻生效，与勾选列表一样不需要「保存」。
     *
     * @param options 候选（value + 标题），顺序即显示顺序
     * @param read 当前选中的 value
     * @param write 收到新选中的 value
     */
    data class Radio(
        override val title: String,
        override val key: String,
        val summary: String = "",
        /** true = 网页端渲染成下拉框（select），而不是逐项圆点列表。 */
        val dropdown: Boolean = false,
        val options: List<Pair<String, String>>,
        /**
         * 每项**尾随按钮**（2026-11-10 用户：「删除按钮放在和皮肤名一行在名字后面」）。
         *
         * 返回 null = 该项没有按钮；点按钮只执行按钮动作，**不改变选中态**
         * （选中由整行点击负责，圆点仍是唯一的选择入口）。
         */
        val optionAction: ((String) -> Buttons.Item?)? = null,
        val read: () -> String,
        val write: (String) -> Unit,
    ) : UiNode()

    /**
     * **开关 + 拖动条**行（2026-10-31 用户：字幕字号 / 描边宽度 / 位置偏移）。
     *
     * 用户原话：「字幕字号竖屏和横屏修改改成拖动条选择吧、然后里面加个开关不要那个不覆盖选项」。
     * ⇒ 整数值由 [write] 落地，开关由 [writeEnabled] 落地：**开关管要不要覆盖，
     * 拖动条只管取值**（不再有「不覆盖」档）。
     *
     * 用整数值表达是为了两端一致：WebUI 的 `input[type=range]` 与原生 `SeekBar` 都是整数步进；
     * 需要小数的项（描边宽度 0.1 步、阴影半径 0.5 步）在调用方做十分位/半整数换算。
     */
    data class Slider(
        override val title: String,
        override val key: String,
        val summary: String = "",
        val unit: String = "",
        val min: Int = 0,
        val max: Int = 100,
        val step: Int = 1,
        val decimals: Int = 0,
        val enabledKey: String? = null,
        val read: () -> Int,
        val readEnabled: () -> Boolean = { true },
        val write: (Int) -> Unit,
        val writeEnabled: (Boolean) -> Unit = {},
    ) : UiNode() {
        /** 显示用文案（`decimals` 决定小数点位数）。 */
        fun display(v: Int): String {
            val scaled = v.toFloat() / pow10(decimals)
            val text = if (decimals <= 0) scaled.toInt().toString() else String.format("%.${decimals}f", scaled)
            return if (unit.isEmpty()) text else "$text $unit"
        }

        private fun pow10(n: Int): Float {
            var r = 1f
            repeat(n.coerceIn(0, 3)) { r *= 10f }
            return r
        }
    }

    /**
     * **开关 + 颜色**行（2026-10-31 用户：「字幕描边和填充颜色里面改成预制几种颜色和色盘选择」）。
     *
     * [palette] 是预置色块；页面另外提供一个「色盘」入口（原生是 HSV 圆盘对话框，
     * WebUI 用 `input[type=color]`）。
     */
    data class Color(
        override val title: String,
        override val key: String,
        val summary: String = "",
        val palette: List<String>,
        val enabledKey: String? = null,
        val read: () -> String,
        val readEnabled: () -> Boolean = { true },
        val write: (String) -> Unit,
        val writeEnabled: (Boolean) -> Unit = {},
    ) : UiNode()

    /**
     * **字幕预览**行（2026-10-31 用户：「字幕样式里加上字幕预览」）。
     *
     * 用当前样式参数把一行示例字幕画出来，改任何一项都能立刻看到效果 ——
     * 否则用户只能「改完 → 退出 → 进视频 → 看字幕」才能验证。
     *
     * [read] 返回纯数据 [PreviewSpec]（不引用 feature 层的 `Style`），
     * 这样本文件不需要依赖任何业务包。
     */
    data class SubtitlePreview(
        override val title: String,
        override val key: String,
        val summary: String = "",
        /** 示例文本（空则用默认那句）。 */
        val sample: String = "",
        val read: () -> PreviewSpec,
    ) : UiNode()

    /**
     * 字幕预览用的样式快照（纯数据）。
     *
     * `null` 颜色 = 用该主题下的默认值（白字黑边）。
     * 字段与 `SubtitleStylePolicy.Style` 一一对应，但故意不复用它 ——
     * `UiNode` 属于渲染层，不该依赖 roam 业务包。
     */
    data class PreviewSpec(
        val fontSizeSp: Int = 0,
        val strokeWidth: Float = 0f,
        val bold: Boolean = false,
        val fillColorArgb: Int? = null,
        val strokeColorArgb: Int? = null,
        val removeBackground: Boolean = false,
        val offsetDp: Int = 0,
        val shadow: Boolean = false,
        val shadowRadius: Float = 0f,
        val fontPath: String = "",
    )

    /** 跳转行：点击进入 [pageId]。 */
    data class Nav(        override val title: String,
        override val key: String,
        val summary: String = "",
        val pageId: String,
    ) : UiNode()

    /** 动作行：点击执行 [run]。 */
    /**
     * **开关 + 入口「一行」**（2026-11-10 用户：「每一项一个开关一个入口分开干嘛，做成一条！」）。
     *
     * 左边标题、右边开关 + 箭头；点行本身进 [pageId]，开关只管自己那一项。
     */
    data class Link(
        override val title: String,
        override val key: String,
        val summary: String = "",
        val pageId: String,
        val enabledKey: String,
        val readEnabled: () -> Boolean,
        val writeEnabled: (Boolean) -> Unit,
    ) : UiNode()
    data class Action(
        override val title: String,
        override val key: String,
        val summary: String = "",
        val danger: Boolean = false,
        val run: () -> Unit,
    ) : UiNode()

    /** 只读说明行（无控件）。 */
    /**
     * **一行多个按钮**（2026-11-06 用户）。
     *
     * 用户原话：「保存和删除怎么是一个条目？要分成两个按钮啊，搞的我删了一个，添加也要做成按钮」。
     *
     * 之前的「保存 / 删除」是一个 `Action` 行 —— 点整行只会执行一个动作，看着像两个功能、
     * 实际只有一个入口，极易误删。本节点把 N 个按钮并排渲染，点哪个执行哪个。
     */
    data class Buttons(
        override val title: String,
        override val key: String,
        val summary: String = "",
        val items: List<Item>,
        /** 2026-11-10：这一行上方不要分隔线（导入主题的输入框与按钮之间）。 */
        val noDividerTop: Boolean = false,
    ) : UiNode() {

        /** 单个按钮：文案 + 动作；[danger] 用于删除这类不可逆操作（红色）。 */
        data class Item(
            val label: String,
            val danger: Boolean = false,
            val run: () -> Unit,
        )
    }

    /**
     * **一行「标题 / 正文 + 右侧动作按钮」**（2026-12-13）。
     *
     * 与 [Buttons] 的区别：Buttons 是**独立一行**的按钮条（标题在上、按钮在下），
     * 用户 2026-12-13：「按钮还是单独的一行啊，不是说了放一起么」——
     * 本节点把按钮放在**同一行右侧**，左边是标题与正文（如「本地统计 + 累计跳过 12 次」），
     * 右边一颗按钮（如「清空」）。
     */
    data class ActionRow(
        override val title: String,
        override val key: String,
        val summary: String = "",
        val actionLabel: String,
        val danger: Boolean = false,
        val run: () -> Unit,
    ) : UiNode()

    /**
     * **缩略图 + 标题 + 按钮**行（2026-11-10）。
     *
     * 用户：「装扮库里点开皮肤……点进去再显示有几个并显示缩略图和应用和保存按钮」。
     * 装扮部件的每一张图都要能看见样子，纯文字列表分不清「第 3 张」是哪张。
     *
     * [url] 支持 http(s) 与 data:（`data:image/...;base64,...`）；
     * 拿不到图时渲染成灰色占位块，不占位错乱。
     */
    data class Thumb(
        override val title: String,
        override val key: String,
        val summary: String = "",
        val url: String,
        /** 横条素材（评论背景 / 卡片背景）：页面用宽扁框显示，别把横图压成一点。 */
        val wide: Boolean = false,
        val items: List<Buttons.Item> = emptyList(),
        /**
         * 点缩略图时的动作（2026-12-05 用户：「缩略图可点开显示全图」）。
         * null = 不响应点击。
         */
        val preview: (() -> Unit)? = null,
    ) : UiNode()

    data class Info(
        override val title: String,
        override val key: String,
        val summary: String = "",
    ) : UiNode()

    /**
     * 多态行：点击在 [values] 里循环，显示对应 [labels]。
     *
     * @param read 当前值（应与 [values] 中的某一项相等）
     */
    data class Cycle(
        override val title: String,
        override val key: String,
        val summary: String = "",
        val labels: List<String>,
        val values: List<String>,
        val read: () -> String,
        val write: (String) -> Unit,
    ) : UiNode() {
        init {
            // ★★ 2026-12-04 修（审核 P1-55）：原来是
            //   `require(labels.size == values.size) { … }` —— **构造期**直接抛
            //   IllegalArgumentException，一个页面把两个列表写错长度就整页崩
            //   （`ShellView` 只兜 `Exception` 后显示一条 Note，用户看到的是"页面加载失败"）。
            //   改成不抛：`currentLabel()` 本来就用 `i in labels.indices` 防越界，
            //   这里只留一行 warn 方便定位。
            if (labels.size != values.size) {
                android.util.Log.w(
                    "BiliNP-NativeUI",
                    "UiNode.Cycle 尺寸不一致 key=$key labels=${labels.size} values=${values.size}",
                )
            }
        }

        /** 当前应显示的文案。 */
        fun currentLabel(): String {
            val cur = read()
            val i = values.indexOf(cur)
            return if (i in labels.indices) labels[i] else labels.firstOrNull().orEmpty()
        }

        /** 下一个值（循环）。 */
        fun nextValue(): String {
            val cur = read()
            val i = values.indexOf(cur)
            val next = if (i < 0) 0 else (i + 1) % values.size
            return values[next]
        }
    }

    /** 页脚说明（小字、居中、无交互）。 */
    /** 搜索框 + 紧挨着的「搜索」按钮（2026-11-24）。 */
    data class SearchBox(
        override val title: String,
        override val key: String,
        val hint: String = "",
        val read: () -> String,
        val write: (String) -> Unit,
        val onSearch: () -> Unit,
    ) : UiNode()

    /**
     * **并排下拉按钮**（2026-11-24）。
     *
     * 一行放多个胶囊按钮，点某个按钮在其下方弹出**卡片风格**的下拉面板。
     * 用于「本地装扮库」的排序 / 筛选：既要并排，又要下拉。
     */
    data class MenuButtons(
        override val title: String,
        override val key: String,
        val items: List<Item>,
    ) : UiNode() {
        data class Item(
            val label: String,
            val current: String,
            val options: List<Pair<String, String>>,
            val onPick: (String) -> Unit,
            /**
             * true = 按钮上**只显示当前值**，不显示 `label`。
             *
             * 2026-12-04 用户：「排序、筛选按钮不要显示排序、筛选两个字，直接显示当前什么
             * 排序和什么筛选」。装扮库三页的按钮文案本来就是值本身（「名称 A→Z」「全部」），
             * 前缀两个字纯属重复；其它页面（如首页过滤）仍需要「分组名 · 当前值」的写法，
             * 所以做成按项开关而不是全局改。
             */
            val onlyValue: Boolean = false,
        )
    }

    /**
     * 小字说明。
     *
     * @param inCard true = 留在当前卡片内（不切卡）。2026-12-04 用户：「搜索框、列表不要分成
     *   几张卡片了，合成一张卡」—— 三个装扮类页面里的统计/提示行必须留在卡里，
     *   否则 `UiRenderer.flush()` 会在 Note 处把卡切开。默认 false 保持其它页面现状。
     */
    data class Note(
        override val title: String,
        override val key: String = "note:$title",
        val inCard: Boolean = false,
    ) : UiNode()

    /**
     * 固定头分界（2026-12-04 用户：「输入框和按钮上面一块保持不动，只列表上下滑动」）。
     *
     * 插在**最后一个要固定的节点之后**：它之前的节点渲染到页面顶部固定区，
     * 之后的节点进 `ScrollView`。翻页条、搜索框、刷新/排序/筛选、统计行都放在它前面。
     *
     * 不渲染成任何行。
     */
    /**
     * 自定义整块内容（2026-12-12）。
     *
     * 底栏项目管理需要「每行三个控件 + 长按拖动排序」，声明式节点（标题/摘要/一个开关）
     * 表达不了；这里直接给一个 View 构建器，由渲染层原样塞进页面卡片里。
     * 块内自己是完整状态机（增删改后自行重建），不依赖外层重绘。
     */
    data class Custom(
        override val key: String,
        override val title: String = "",
        val build: (Context) -> View,
    ) : UiNode()

    data class Pinned(
        override val title: String = "",
        override val key: String = "pin",
    ) : UiNode()

    /**
     * 翻页条（2026-12-04 重做）。
     *
     * 原来是 `UiNode.Buttons` 里硬塞五个等宽胶囊（`⏮ ◀ 1/205 ▶ ⏭`），问题：
     * - 页码按钮和箭头一样宽，一行被平均切成五块，滚动列表时显得又重又吵；
     * - `⏮ ◀ ▶ ⏭` 是 emoji 区字符，各家 ROM 渲染粗细不一，和模块的线性图标风格冲突；
     * - 在首页/末页时箭头**看起来仍可点**（其实点了没反应），用户会以为卡了；
     * - 页码只弹一句「共 N 个」，想跳到第 87 页得点八十多次。
     *
     * 现在渲染成 `⏮ ◀        12 / 205        ▶ ⏭`：四个自绘箭头 + 一个可点的页码，
     * 边界自动禁用（变淡 + 不响应点击），点页码直接输数字跳页。
     */
    data class Pager(
        override val title: String = "",
        override val key: String,
        /** 当前页（0 起）。 */
        val page: Int,
        val pages: Int,
        /** 跳到目标页（0 起）。 */
        val onJump: (Int) -> Unit,
        /** 点中间页码（调用方负责弹输入框跳页）。 */
        val onPick: () -> Unit = {},
    ) : UiNode()

    /**
     * 下拉刷新（2026-12-04 用户：「历史主题仓库的重新拉取列表改成下拉拉取」）。
     *
     * 不渲染成任何行：`UiRenderer` 见到它就把整页的 `ScrollView` 换成
     * 支持下拉触发的实现，然后把它从节点列表里剔掉。
     */
    data class PullRefresh(
        override val title: String,
        override val key: String = "pull:$title",
        val onRefresh: () -> Unit,
    ) : UiNode()
}
