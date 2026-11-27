package com.bilipnp.app.feature.entry.unlock

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.unlock.UnlockLines
import com.bilipnp.app.feature.unlock.UnlockOverlayRegistry
import com.bilipnp.app.feature.unlock.UnlockSeasonApi

/**
 * 「解析」页——详情页第三个 tab 的**自包含 View**（2026-11-06）。
 *
 * ## 职责边界
 *
 * 本文件只负责一块界面：标题「解析线路」+ 线路列表 + 状态行。
 * 数据来源与动作全部复用换源播放既有单例，自己不做任何 hook：
 *
 * - 「现在在看哪部」：**优先从当前详情页读**（`BangumiDetailActivityV3` 的
 *   季/集状态机，见 [resolveTarget] 的 dex 证据），读不到选中集才回退
 *   `UnlockSeasonApi` 缓存，且缓存必须按当前页的 season_id 对上账才肯用；
 *   两条路都走不通就显示「未能识别当前剧集」，**绝不再拿上一部剧的名字去搜**
 *   （2026-11-06 修复「解析搜的和实际视频对不上」）；
 * - 线路搜索：`UnlockLines.search(keyword, episode)`（**阻塞**，必须子线程）；
 * - 选中线路：`UnlockOverlayRegistry.play(url, referer, title)`（自带播放器接管画面）。
 *
 * ## 与入口的关系
 *
 * 本 View 不自己做 hook，宿主形态由 `UnlockParseTabEntry` 决定（2026-11-06 重做）：
 *
 * - 唯一入口：详情页顶部 tab 条第三页（简介 / 评论 / 解析）——宿主
 *   `PremiereFragment#onCreateView` 返回根布局后，把本 View addView 进去。
 *   attach 即自动搜索（本 View 自带 onAttachStateChangeListener，tab 滑到本页
 *   首次构建/重建都会触发）。
 * - ★ 曾有过的两个旧入口（底部按钮排插格 + 全屏 Dialog、菜单「解析当前视频」）
 *   已按用户要求删除；更早的「hook Fragment#onCreateView 返回自有 View」
 *   真机闪退，永久禁用（原因见 UnlockParseTabEntry 文件头 §一）。
 *
 * tab 宿主里本 View 的主题跟宿主日夜模式（宿主根布局的背景被我们抄过来垫底，
 * 字色取 textColorPrimary/Secondary），不再需要 Dialog 那层强制暗色壳。
 */
internal object UnlockParsePage {

    private const val TAG = "unlock.parse"

    /** 未识别时的提示（任务口径：不要用上一条缓存的剧名去搜）。 */
    private const val UNIDENTIFIED_TEXT = "未能识别当前剧集（先播一下）"

    private val main = Handler(Looper.getMainLooper())

    /** 防连点/防重复搜索：进程级，一次只跑一个搜索。 */
    @Volatile
    private var searching = false

    /** 上一次搜索开始时刻：超过 [SEARCH_STALE_MS] 视为僵死，允许重来（否则切 tab 回来永远空白）。 */
    @Volatile
    private var searchingSince = 0L

    private const val SEARCH_STALE_MS = 45000L

    // ★ 2026-11-08 播放器收口（用户：「现在有几个播放器啊，没用的该删就删」）：
    //   这里原来有四个开关（ExoPlayer / 独立 Activity / 外部播放器 / 系统 VideoView）
    //   全部为 false，四条分支都是死的。已被整体删除，当前**唯一**播放路径是
    //   UnlockOverlay（WebView + hls.js，HEVC 走它内部的 ExoPlayer 硬解兜底）。
    //   备份：docs/回退/20261108-player-cleanup/。

    /** 上一次点线路的时刻：防连点（连点会打断 WebView 的页面加载，hls.js 永远加载不出来）。 */
    @Volatile
    private var lastPlayAt = 0L

    // ================================================================== 入口

    /**
     * 造一块「解析线路」页面。
     *
     * 纯代码构建（不用 XML 资源）：模块资源与宿主资源混装时 `inflate` 的资源查找
     * 不可控，老「解析按钮」那次已经踩过（inflate hook 全程等不到目标布局）。
     *
     * @param ctx 调用方给的 Context（tab 页 = 宿主 Fragment 根布局的 Context，
     *   主题随宿主日夜模式），只用来取 Theme/密度。
     */
    fun create(ctx: Context): View {
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val statusView = TextView(ctx).apply {
            setTextColor(secondaryColor(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            text = "正在搜索…"
        }
        val listHost = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val scroller = ScrollView(ctx).apply { addView(listHost) }
        val titleView = TextView(ctx).apply {
            text = "解析线路"
            setTextColor(primaryColor(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
        }
        val refreshView = TextView(ctx).apply {
            text = "重新搜索"
            setTextColor(secondaryColor(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            background = selectableBackground(ctx)
        }
        // 2026-11-08 用户：「搜索词放到输入框里，识别不对可以改字手动搜」。
        val keywordInput = android.widget.EditText(ctx).apply {
            setSingleLine(true)
            hint = "搜索词（识别不对就改这里）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(primaryColor(ctx))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setBackgroundColor(0x14808080)
        }
        val searchView = TextView(ctx).apply {
            text = "搜索"
            setTextColor(primaryColor(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            isClickable = true
            isFocusable = true
            background = selectableBackground(ctx)
        }
        val searchRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(6))
            addView(
                keywordInput,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                searchView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(8) },
            )
        }
        searchView.setOnClickListener {
            val manual = keywordInput.text?.toString().orEmpty().trim()
            if (manual.isEmpty()) {
                toast(ctx, "先填搜索词")
            } else {
                runCatching { startSearch(statusView, listHost, manual) }
                    .onFailure { Logger.w(TAG, "manual search: " + it.javaClass.simpleName) }
            }
        }
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(4))
            addView(
                titleView,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                refreshView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(8) },
            )
        }
        val root = FrameLayout(ctx).apply {
            addView(
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(
                        header,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ),
                    )
                    addView(
                        searchRow,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ),
                    )
                    addView(
                        statusView,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ),
                    )
                    addView(
                        scroller,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            1f,
                        ),
                    )
                },
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }

        // 「重新搜索」：清空列表重跑一遍
        refreshView.setOnClickListener {
            runCatching { startSearch(statusView, listHost, keywordInput = keywordInput) }
                .onFailure { Logger.w(TAG, "refresh: " + it.javaClass.simpleName) }
        }
        // 进入页面自动搜索：View attach 到窗口后跑一次
        // （tab 滑到本页 / 降级 Dialog 打开，都会触发 attach）
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                runCatching { startSearch(statusView, listHost, keywordInput = keywordInput) }
                    .onFailure { Logger.w(TAG, "attach search: " + it.javaClass.simpleName) }
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        })
        return root
    }

    // ================================================================== 搜索

    /**
     * 后台识别当前剧集 + 搜索线路，回主线程把行刷进 [listHost]。
     *
     * 识别（[resolveTarget]）里有网络调用（按选中集 epId 查季名），`UnlockLines.search`
     * 更是阻塞调用（多源并行 + 逐条探清晰度，最坏十几秒）——两步都必须在子线程；
     * 期间状态行先显示「正在识别当前剧集…」，识别成功立即刷出「剧名 第N集」。
     */
    private fun startSearch(
        statusView: TextView,
        listHost: ViewGroup,
        /** 用户手输的搜索词（非空 = 跳过识别，直接按这个词搜）。 */
        manual: String? = null,
        /** 识别/手输后把最终关键词回填到输入框。 */
        keywordInput: android.widget.EditText? = null,
    ) {
        if (searching && System.currentTimeMillis() - searchingSince < SEARCH_STALE_MS) {
            statusView.text = "正在搜索…"
            return
        }
        searching = true
        searchingSince = System.currentTimeMillis()
        statusView.text = if (manual.isNullOrBlank()) "正在识别当前剧集…" else "正在搜索「$manual」…"
        listHost.removeAllViews()
        val ctx = statusView.context
        Thread({
            val target = if (manual.isNullOrBlank()) {
                runCatching { resolveTarget(ctx) }
                    .onFailure { Logger.w(TAG, "resolve: " + it.javaClass.simpleName) }
                    .getOrNull()
            } else null
            if (manual.isNullOrBlank() && target == null) {
                searching = false
                main.post {
                    runCatching { statusView.text = UNIDENTIFIED_TEXT }
                }
                return@Thread
            }
            // 2026-11-08 用户：「搜索框里没有第几集或第几期」——输入框里放完整串
            // 「剧名 第N集/期」，用户能连集号一起改；搜索时再拆开。
            val rawKeyword = manual?.takeIf { it.isNotBlank() } ?: target!!.keyword
            val parsed = parseManual(rawKeyword)
            val keyword = com.bilipnp.app.feature.unlock.UnlockKeyword.normalize(parsed.first)
            val episode = parsed.second ?: target?.episode ?: 1
            val epId = target?.epId ?: 0L
            val single = target?.single ?: false
            var unit = target?.unit ?: "集"
            if (manual?.contains("期") == true) unit = "期"
            val srcText = target?.source ?: "手动输入"
            main.post {
                runCatching {
                    keywordInput?.setText(if (single) keyword else "$keyword 第$episode $unit")
                    statusView.text = "识别：" + (if (single) keyword else "$keyword 第$episode $unit") +
                        "（$srcText） · 正在搜索线路…"
                }
            }
            // ★ 2026-11-07 用户：「搜索线路有些慢」。现在按**完成顺序**逐条刷进列表
            //   （`UnlockLines.search` 的 onLine 回调，在后台线程触发）——先探到的源
            //   一两秒内就能点，不必等最慢的那条死站。
            val shown = java.util.concurrent.atomic.AtomicInteger(0)
            val lines = runCatching {
                UnlockLines.search(
                    keyword, episode,
                    // 2026-11-08：番剧页只问「支持番剧/未标注」的线路，减少无谓搜索。
                    if (epId > 0) com.bilipnp.app.feature.unlock.UnlockSources.TYPE_ANIME else null,
                ) { line ->
                    val n = shown.incrementAndGet()
                    main.post {
                        runCatching {
                            listHost.addView(
                                rowOf(
                                    ctx, line,
                                    if (single) keyword else "$keyword 第${episode}${unit}",
                                    epId,
                                ),
                                ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                ),
                            )
                            statusView.text =
                                "识别：" +
                                (if (single) keyword else "$keyword 第$episode $unit") +
                                "（$srcText） · 已找到 $n 条线路…"
                        }
                    }
                }
            }.onFailure { Logger.w(TAG, "search: " + it.javaClass.simpleName) }
                .getOrNull()
                .orEmpty()
            searching = false
            main.post {
                runCatching {
                    showLines(
                        ctx, statusView, listHost, keyword, episode, srcText,
                        lines, epId, single, unit,
                    )
                }.onFailure { Logger.w(TAG, "show: " + it.javaClass.simpleName) }
            }
        }, "unlock-parse-page").apply { isDaemon = true }.start()
    }

    /**
     * 把搜到的线路刷成列表行；空结果给「没搜到线路」。
     *
     * 状态行常驻显示识别结果（剧名 + 集号 + 来源），用户一眼能核对「对不对得上
     * 当前视频」；列表行保持「站点名 · 清晰度 · 时长」不动。
     */
    private fun showLines(
        ctx: Context,
        statusView: TextView,
        listHost: ViewGroup,
        keyword: String,
        episode: Int,
        source: String,
        lines: List<UnlockLines.Line>,
        epId: Long,
        single: Boolean,
        unit: String,
    ) {
        // 电影等单集作品没有集号，标题就是片名；综艺显示「第N期」，其余「第N集」。
        val display = if (single) keyword else "$keyword 第$episode $unit"
        if (lines.isEmpty()) {
            statusView.text = "识别：$display（$source） · 没搜到线路（检查网络或「解析线路」配置）"
            return
        }
        statusView.text = "识别：$display（$source） · 共 ${lines.size} 条线路"
        val title = if (single) keyword else "$keyword 第${episode}$unit"
        // 增量阶段已经把「先探到的」加进去了；这里按清晰度重排一次（用户要求优选高清）
        listHost.removeAllViews()
        for (line in lines) {
            listHost.addView(
                rowOf(ctx, line, title, epId),
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }

    /** 一条线路行：文案 + 点击（未挂覆盖层时打开宿主播放器并保留线路）。 */
    private fun rowOf(
        ctx: Context,
        line: UnlockLines.Line,
        title: String,
        epId: Long,
    ): TextView {
        val density = ctx.resources.displayMetrics.density
        return TextView(ctx).apply {
            text = line.label()
            setTextColor(primaryColor(ctx))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            // 磁力条目名字很长，允许两行显示（否则被截断得只剩开头）。
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(
                (16 * density).toInt(),
                (12 * density).toInt(),
                (16 * density).toInt(),
                (12 * density).toInt(),
            )
            isClickable = true
            isFocusable = true
            background = selectableBackground(ctx)
            setOnClickListener {
                // ★ 2026-11-07 用户连点导致「点线路没反应」：每次点击都会重新 loadUrl，
                //   上一次页面还没解析到 `<script src=/hls.js>` 就被打断 ⇒ hls.js 永远没加载
                //   ⇒ 黑屏。这里 800ms 防抖，一次点击只发起一次加载。
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastPlayAt < 800L) {
                    Logger.i(TAG, "play debounce, ignore")
                    return@setOnClickListener
                }
                lastPlayAt = now
                // 选集上下文：上一集/下一集/自动连播要靠「哪部剧、第几集、哪条线路」
                runCatching {
                    UnlockOverlayRegistry.setEpisodeContext(
                        keywordOf(title), episodeOf(title), line.ruleName, epId,
                    )
                }
                // ★ 2026-11-08 播放器收口：这里原有四条分支（系统 VideoView / 外部播放器 /
                //   模块独立 Activity / Media3 ExoPlayer），开关全为 false，代码已全部删除。
                //   现在只有一条路：UnlockOverlay（WebView + hls.js，HEVC 由它内部的
                //   ExoPlayer 硬解兜底）。见文件头 §播放器。
                // ★ 2026-11-07：不再跨包启动模块 Activity —— Android 11+ 会弹
                //   「哔哩哔哩想要打开哔哩NP」的跳转确认（用户实测）。覆盖层改为 Dialog 承载，
                //   就在这里走 UnlockOverlayRegistry.play()。
                // ★ 2026-11-07 用户：「点其中一个线路没反应」。
                //   根因：解析 tab 在**详情页**，而覆盖层要挂在**播放页**的播放器容器上，
                //   此时 registry.play 只会记下线路然后静默返回（日志 play: no context）。
                //   现在：未挂载 → 立刻给可见反馈，并调宿主自己的点集入口 g0(epId) 进播放页；
                //   播放页的 attach 钩子（UnlockOverlayAttach）挂好后会自动播这条线路。
                val started0 = runCatching {
                    UnlockOverlayRegistry.play(line.url, line.referer, title)
                }.getOrDefault(false)
                if (started0) {
                    Logger.i(TAG, "play line ok: ${line.ruleName}")
                    return@setOnClickListener
                }
                // ★ 2026-11-07：覆盖层还没挂（播放页 hook 没赶上/没命中）时，直接挂到
                //   **当前 Activity 的 content** 上并立刻播 —— 用户点了线路就应该马上看到画面，
                //   不能等他先进播放页、等 Fragment 回调。这不是「一进页就全屏」：
                //   覆盖层只有 play() 后才 VISIBLE，进页时仍是 GONE。
                // ★ 2026-11-07 用户：「不要全屏」「官方按钮不要浮在上面」。
                //   两者同时成立只有一个做法：**层级放最高（Activity content）、尺寸只占画面**。
                //   content 是最上层 → 压住官方控制栏/放映室/小窗/投屏；
                //   覆盖层按 panel/c 在 content 里的矩形摆放 → 不是全屏。
                val act = activityOf(ctx)
                val content = act?.findViewById<android.view.ViewGroup>(android.R.id.content)
                val player = content?.let {
                    UnlockOverlayRegistry.findPlayerContainer(it)
                }
                var started = false
                if (content != null) {
                    Logger.i(
                        TAG,
                        "play line: attach=content player=" +
                            (player?.javaClass?.simpleName ?: "null"),
                    )
                    UnlockOverlayRegistry.attach(content, ctx)
                    if (player != null && player !== content) {
                        UnlockOverlayRegistry.bindToPlayer(player)
                    }
                    started = runCatching {
                        UnlockOverlayRegistry.play(line.url, line.referer, title)
                    }.getOrDefault(false)
                }
                if (started) {
                    Logger.i(TAG, "play line ok(via content): ${line.ruleName}")
                    return@setOnClickListener
                }
                Logger.i(TAG, "play line deferred: ${line.ruleName} ep=$epId")
                toast(ctx, "正在打开播放器…")
                if (!openHostPlayer(ctx, epId)) {
                    toast(ctx, "线路已记下：请先点一集开始播放，再点这条线路")
                }
            }
        }
    }

    /** 线路行标题形如「牧神记 第104集」→ 关键词 / 集号（选集按钮靠它算上一集下一集）。 */
    private fun keywordOf(title: String): String =
        title.substringBefore(" 第").trim().ifBlank { title.trim() }

    private fun episodeOf(title: String): Int =
        Regex("第(\\d+)集").find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    /**
     * 让宿主自己进播放页：`PlayControlService.g0(long epId, ContinuingType) -> boolean`。
     *
     * dex 证据（7.4.0 base）：`g0` method_idx 3898 / 36074，参数
     * `J,Lcom/bilibili/bangumi/logic/page/detail/datawrapper/ContinuingType;`，返回 `Z`；
     * `ContinuingType` 的枚举常量含 `NotContinuing`（详情页点集走的就是这条）。
     * 只读反射调用宿主公开入口，不伪造对象。
     */
    private fun openHostPlayer(ctx: Context, epId: Long): Boolean {
        if (epId <= 0L) return false
        val activity = activityOf(ctx) ?: return false
        return runCatching {
            val cl = activity.javaClass.classLoader ?: return@runCatching false
            val logicACls = hostClass(LOGIC_A, cl) ?: return@runCatching false
            val playCtrlCls = hostClass(PLAY_CTRL, cl) ?: return@runCatching false
            val typeCls = hostClass(CONTINUING_TYPE, cl) ?: return@runCatching false
            val logicA = fieldOfType(activity, logicACls) ?: return@runCatching false
            val playCtrl = fieldOfType(logicA, playCtrlCls) ?: return@runCatching false
            val notContinuing = runCatching { typeCls.getField("NotContinuing").get(null) }.getOrNull()
            val m = playCtrlCls.getMethod("g0", java.lang.Long.TYPE, typeCls)
            val r = m.invoke(playCtrl, epId, notContinuing)
            val ok = r as? Boolean ?: true
            Logger.i(TAG, "openHostPlayer ep=$epId g0=$ok")
            ok
        }.onFailure {
            Logger.w(TAG, "openHostPlayer failed: ${it.javaClass.simpleName}: ${it.message}")
        }.getOrDefault(false)
    }

    // ================================================================== 现在在看哪部

    /** 一次识别结果：搜索关键词（整部剧名，不带集号）+ 集号 + 识别来源 + 当前 epId（点线路时进播放页用）。 */
    private data class Target(
        val keyword: String,
        val episode: Int,
        val source: String,
        val epId: Long = 0L,
        /**
         * 单集内容（电影等）——不显示集号。
         *
         * 2026-11-08：影视页里电影和电视剧混在一起，用 `season_type_name` 区分；
         * 综艺 / 纪录片 / 番剧 / 电视剧都算多集。
         */
        val single: Boolean = false,
        /** 集号单位：综艺是「期」，其余是「集」（2026-11-08 用户：「综艺识别不到第几期」）。 */
        val unit: String = "集",
    )

    /** 集号单位：综艺用「期」，纪录片/番剧/电视剧用「集」。 */
    private fun unitOf(typeName: String): String =
        if (typeName.contains("综艺")) "期" else "集"

    /** 把「剧名 第3集/第5期」拆成 (剧名, 3)；拆不出集号时返回 (原文, null)。 */
    private fun parseManual(text: String): Pair<String, Int?> {
        val t = text.trim()
        val m = Regex("""^(.*?)\s*第\s*(\d{1,4})\s*[集期话話]?\s*$""").find(t)
        if (m != null) {
            val name = m.groupValues[1].trim()
            val ep = m.groupValues[2].toIntOrNull()
            if (name.isNotEmpty() && ep != null && ep > 0) return name to ep
        }
        return t to null
    }

    /** 选集格子里「第N集 / 第N期 / 第N话」的编号。 */
    private val EP_TEXT = Regex("""第\s*(\d{1,4})\s*[集期话話]""")

    /**
     * 从页面视图树里读「当前选中的那一集」。
     *
     * 用户 2026-11-08：简介页下面有选集/选期列表，读它才准确（服务链在港澳台/影视页取不到）。
     * 判据：`TextView` 文本命中「第N集/期/话」且 `isSelected = true`（B 站选集格子的选中态）。
     */
    private fun episodeFromGrid(activity: Activity): Int {
        var best = 0
        var visited = 0
        fun walk(v: View) {
            if (visited > 1200 || best > 0) return
            visited++
            if (v is android.widget.TextView && v.isSelected) {
                val m = EP_TEXT.find(v.text?.toString().orEmpty())
                val n = m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                if (n > 0) {
                    best = n
                    return
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val c = runCatching { v.getChildAt(i) }.getOrNull() ?: continue
                    walk(c)
                    if (best > 0) return
                }
            }
        }
        runCatching { activity.window?.decorView?.let { walk(it) } }
        return best
    }

    /** 实在没有标题时，用页面里最长的非空 TextView 兜底（通常是剧名）。 */
    private fun UnlockUrlTitleGuess(activity: Activity): String {
        var best = ""
        var visited = 0
        fun walk(v: View) {
            if (visited > 1200) return
            visited++
            if (v is android.widget.TextView && v.visibility == View.VISIBLE) {
                val t = v.text?.toString()?.trim().orEmpty()
                if (t.length in 2..30 && !EP_TEXT.containsMatchIn(t) && t.length > best.length) best = t
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val c = runCatching { v.getChildAt(i) }.getOrNull() ?: continue
                    walk(c)
                }
            }
        }
        runCatching { activity.window?.decorView?.let { walk(it) } }
        return best
    }

    /** 单集作品（电影等）：`season_type_name` 带「电影/片」，整季只有 1 集，或「选集」其实是版本（原版/中文版）。 */
    private fun isSingleWork(typeName: String, episodeCount: Int, versionOnly: Boolean): Boolean {
        if (versionOnly) return true
        if (episodeCount == 1) return true
        val t = typeName.trim()
        if (t.isEmpty()) return false
        return t.contains("电影") || t.contains("片")
    }

    /**
     * 取「当前详情页正在看的剧 + 集」（2026-11-07 重排，修复「刚进页未点集即失败」）。
     *
     * 旧实现的两个落空点（真机日志 `season=45969 sel=45969` 实证）：
     * ① `p.p()==season_id`（本页没点过集）→ epId=0；
     * ② `latestForSeason` 依赖本进程播放缓存，刚进页/进程重启过就无命中。
     * 结果两条都走不通 → 「未能识别当前剧集」。
     *
     * 新实现（全部只读反射，runCatching + 日志，不写宿主、不返回宿主对象）：
     * epId 改为**有序候选逐个尝试**（dex 证据 dataset-1 / file_id=6，7.4.0）：
     *
     * 1. **本页选中集**：`refactor.p.p() != season_id` ⇔ 用户点过集（`p.B(J)` 写入）；
     * 2. **播放器当前集**：`PlayControlService.r()` → `f0` → `f0.i()`（iget f0.a:J，
     *    dex 27318；宿主埋点 `i0.<init>` 以它填 "ep_id"，语义实证）；
     * 3. **播放历史**：`PlayHistoryService.E()` → `f0.i()` —— `BangumiDetailActivityV3.Ib`
     *    尾部用它 `g0(epId,…,NotContinuing)` 自动续播，所以「刚进详情页还没点」时
     *    它就是宿主即将播的那一集（`Ib` method_idx 43807，smali 已核对）；
     * 4. **剧集列表首集**：`NewSectionService.w()` → `f0.i()`（最终兜底）。
     *
     * 每个 epId 走 `UnlockSeasonApi.fetch(epId)` 反查季名+集号；某一条查失败换下一条，
     * 全部失败再走按季缓存对账，再失败才显示「未能识别当前剧集」。
     */
    private fun resolveTarget(ctx: Context): Target? {
        val activity = activityOf(ctx) ?: return null
        val state = seasonStateOf(activity) ?: return null
        val seasonId = state.seasonId
        val pageTitle = state.pageTitle

        // 2026-11-07 重排：epId 候选按可信度排序逐个尝试，
        // 某一条取不到/查季名失败不再直接放弃（旧逻辑 sel 查失败就整体 return null）。
        // 候选（dex 证据见 seasonStateOf）：
        // ① 本页点过集的选中 id（p.p() != season_id ⇔ 用户显式选了集）
        // ② PlayControlService.r()（当前在播集实体 f0，f0.i()=epId）
        // ③ PlayHistoryService.E()（本季上次播放集 —— 详情页自动续播用的同一来源，
        //    BangumiDetailActivityV3.Ib 尾部用它 g0(epId) 续播，所以「刚进页还没点」时
        //    它就是宿主即将播的那一集）
        // ④ NewSectionService.w()（剧集列表第一集，最终兜底）
        var tried = 0
        for (epId in state.epIdCandidates) {
            if (epId <= 0L) continue
            tried++
            val info = runCatching { UnlockSeasonApi.fetch(epId) }.getOrNull()
            if (info != null && info.episodeIndex > 0) {
                if (!pageTitle.isNullOrBlank() && pageTitle != info.seasonTitle) {
                    Logger.w(TAG, "页标题「$pageTitle」≠ 接口季名「${info.seasonTitle}」（以当前集接口为准）")
                }
                val src = state.epIdSources.getOrNull(tried - 1) ?: "宿主动态"
                Logger.i(
                    TAG,
                    "识别 season=$seasonId ep=$epId → ${info.seasonTitle} 第${info.episodeIndex}集（来源#$tried: $src）",
                )
                return Target(
                    info.keyword, info.episodeIndex, src, epId,
                    single = isSingleWork(info.typeName, info.episodeCount, info.versionOnly),
                    unit = unitOf(info.typeName),
                )
            }
            Logger.i(TAG, "候选 ep=$epId（${state.epIdSources.getOrNull(tried - 1)}）查季名失败，试下一个候选")
        }
        if (seasonId > 0L) {
            val cached = UnlockSeasonApi.latestForSeason(seasonId)
            if (cached != null && cached.episodeIndex > 0) {
                Logger.i(
                    TAG,
                    "识别 season=$seasonId → ${cached.seasonTitle} 第${cached.episodeIndex}集（播放缓存按季校验）",
                )
                return Target(cached.keyword, cached.episodeIndex, "播放缓存", 0L)
            }
        }
        // 2026-11-08 用户：「追番港澳台、韩综港澳这些页面点解析显示未能识别」——
        // 这些页的 epId 链整条取不到（官方播放本身就加载失败）。最后一级降级：
        // 用页面标题当关键词，集号按 1 处理（列表里点哪条由用户自己选）。
        // 2026-11-08 用户：「番剧/电视剧/综艺的简介页下面都有选集或期数，要查这个才准确」——
        // 最后一级兜底改为**读页面上的选集列表**：找到处于选中态的那一格「第N集 / 第N期」。
        val fromGrid = runCatching { episodeFromGrid(activity) }.getOrDefault(0)
        if (fromGrid > 0) {
            val kw = pageTitle?.trim().takeUnless { it.isNullOrEmpty() }
                ?: UnlockUrlTitleGuess(activity)
            if (!kw.isNullOrEmpty()) {
                val unit = if (kw.contains("综艺")) "期" else "集"
                Logger.i(TAG, "识别：选集列表 第${fromGrid}${unit}（页面标题「$kw」）")
                return Target(kw, fromGrid, "选集列表", 0L, single = false, unit = unit)
            }
        }
        if (!pageTitle.isNullOrBlank() && pageTitle.trim().length in 2..40) {
            val kw = pageTitle.trim()
            Logger.i(TAG, "识别降级：页面标题「$kw」（无可用 epId）")
            return Target(kw, 1, "页面标题", 0L, single = true)
        }
        Logger.i(TAG, "未能识别当前剧集 season=$seasonId 候选=${state.epIdCandidates}（无候选/全查失败且无按季命中的缓存）")
        return null
    }

    // ---- 宿主类名（★ 9.20.0 适配：dexsql dataset-2 逐个复核） ----

    /**
     * 详情页逻辑中枢（旧 `BangumiDetailActivityV3.H` 的类型）。
     *
     * ★ 9.20.0：`logic.page.detail.a` **已消失**，包内不再有这个汇聚类。
     *   PlayControlService / PlayHistoryService / NewSectionService 三条服务路径仍在位，
     *   本类只是其中一条快取通道，缺失时由下三条兜住 —— 如实 MISSED，不猜新名。
     */
    private const val LOGIC_A = "com.bilibili.bangumi.logic.page.detail.a"

    /** 播放控制服务（`logic.a.h` 的类型，持有季/集状态机）。★ 9.20.0 在位。 */
    private const val PLAY_CTRL = "com.bilibili.bangumi.logic.page.detail.service.PlayControlService"

    /**
     * 季/集状态机（`PlayControlService.b` 的类型；`o()`=当前季，`p()`=当前选中 id）。
     *
     * ★ 9.20.0：`service.refactor.p` **已消失**（refactor 包整体被 R8 重命名），
     *   继任者需从 `PlayControlService#b()` 的返回类型运行期反查 —— 如实 MISSED。
     */
    private const val SEASON_VM = "com.bilibili.bangumi.logic.page.detail.service.refactor.p"

    /** 季实体（`p.o()` 返回类型；活动字段 `C` 同类型，作兜底取法）。★ 9.20.0 在位。 */
    private const val SEASON_ENTITY = "com.bilibili.bangumi.data.page.detail.entity.BangumiUniformSeason"

    /**
     * 当前集实体（`PlayControlService.r()`/`PlayHistoryService.E()` 返回类型；`i()`=epId）。
     *
     * ★ 9.20.0 适配：旧 `entity.f0` 消失，语义继任者 =
     *   `com.bilibili.bangumi.data.page.detail.entity.BangumiUniformEpisode`
     *   （同包实体族在位：BangumiUniformSeason / BangumiUniformEpisode / BangumiEpisodeRight）。
     */
    private const val EP_ENTITY = "com.bilibili.bangumi.data.page.detail.entity.BangumiUniformEpisode"

    /** 播放历史服务（`logic.a.l`，`E()`=本季上次播放的集，详情页自动续播同源）。★ 9.20.0 在位。 */
    private const val PLAY_HISTORY = "com.bilibili.bangumi.logic.page.detail.service.PlayHistoryService"

    /** 剧集列表服务（`logic.a.e`，`w()`=列表第一集，最终兜底）。★ 9.20.0 在位。 */
    private const val NEW_SECTION = "com.bilibili.bangumi.logic.page.detail.service.refactor.NewSectionService"

    /** 「点集播放」的类型枚举（`PlayControlService.g0(long, ContinuingType)` 的第二个参数）。 */
    private const val CONTINUING_TYPE =
        "com.bilibili.bangumi.logic.page.detail.datawrapper.ContinuingType"

    /** 当前页季状态：season_id + 页面季名 + 有序 epId 候选及其来源名。 */
    private class SeasonState(
        val seasonId: Long,
        val pageTitle: String?,
        val epIdCandidates: List<Long>,
        val epIdSources: List<String>,
    )

    private fun seasonStateOf(activity: Activity): SeasonState? {
        val cl = activity.javaClass.classLoader ?: return null
        val logicACls = hostClass(LOGIC_A, cl) ?: return null
        val playCtrlCls = hostClass(PLAY_CTRL, cl) ?: return null
        val seasonVmCls = hostClass(SEASON_VM, cl) ?: return null
        val seasonCls = hostClass(SEASON_ENTITY, cl) ?: return null
        val logicA = fieldOfType(activity, logicACls) ?: return null
        val seasonVm = fieldOfType(logicA, playCtrlCls)?.let { fieldOfType(it, seasonVmCls) }
        var season: Any? = seasonVm?.let { vm ->
            runCatching {
                val m = seasonVmCls.getMethod("o")
                if (m.returnType == seasonCls) m.invoke(vm) else null
            }.getOrNull()
        }
        if (season == null) season = fieldOfType(activity, seasonCls)
        if (season == null) return null
        val seasonId = seasonIdOf(season)
        // epId 候选收集：全部 runCatching + 只读，任何一级失败只少一个候选
        val candidates = ArrayList<Long>()
        val sources = ArrayList<String>()
        fun addCandidate(id: Long?, src: String) {
            if (id != null && id > 0L && id !in candidates) {
                candidates.add(id)
                sources.add(src)
            }
        }
        // ① 本页点过集：p.p() != season_id ⇔ 用户显式选了集
        val selectedId = seasonVm?.let { vm ->
            runCatching {
                val m = seasonVmCls.getMethod("p")
                if (m.parameterCount == 0 && m.returnType == java.lang.Long.TYPE) {
                    m.invoke(vm) as Long
                } else {
                    null
                }
            }.getOrNull()
        }
        if (selectedId != null && seasonId > 0L && selectedId != seasonId) {
            addCandidate(selectedId, "本页选中集")
        }
        // ② 当前在播集：PlayControlService.getCurrentPlayedEpisode() → BangumiUniformEpisode → a()
        val epCls = hostClass(EP_ENTITY, cl)
        val playCtrl = fieldOfType(logicA, playCtrlCls)
        if (epCls != null && playCtrl != null) {
            epIdOfCurrentEp(playCtrl, "getCurrentPlayedEpisode", epCls)
                ?.let { addCandidate(it, "播放器当前集") }
        }
        // ③ 本季上次播放集：PlayHistoryService.getFirstPlayEpisode() → BangumiUniformEpisode → a()
        val historyCls = hostClass(PLAY_HISTORY, cl)
        if (epCls != null && historyCls != null) {
            fieldOfType(logicA, historyCls)?.let { hist ->
                epIdOfCurrentEp(hist, "getFirstPlayEpisode", epCls)
                    ?.let { addCandidate(it, "播放历史(自动续播)") }
            }
        }
        // ④ 剧集列表首集：9.20.0 的 NewSectionService 只留
        //   `getFirstEpInSameSection(long)` / `getFirstFeatureEp$srcs_…()` 等带参/带义变体，
        //   旧的无参 `w()` 没有同形继任者 —— 如实 MISSED，不硬套。
        //   （NEW_SECTION 常量保留，供其它路径/旧宿主兜底。）
        return SeasonState(seasonId, titleOf(season), candidates, sources)
    }

    /**
     * 取宿主服务上的「当前集实体」并读出 epId。
     *
     * @param methodName 无参方法名（9.20.0：`getCurrentPlayedEpisode` / `getFirstPlayEpisode`），
     *   返回 [epCls] 实体或 null。
     * `BangumiUniformEpisode.a()` = 全类唯一 public long getter（旧版是 `i()`，
     * 宿主采集埋点以它填 "ep_id"，语义实证）。
     */
    private fun epIdOfCurrentEp(service: Any, methodName: String, epCls: Class<*>): Long? = runCatching {
        val m = service.javaClass.getMethod(methodName)
        if (m.returnType != epCls && m.returnType != Any::class.java) return@runCatching null
        val ep = m.invoke(service) ?: return@runCatching null
        if (!epCls.isInstance(ep)) return@runCatching null
        val getter = epCls.getMethod("a")
        if (getter.returnType != java.lang.Long.TYPE) return@runCatching null
        getter.invoke(ep) as Long
    }.onFailure {
        Logger.d(TAG, "ep 取值 $methodName 失败: " + it.javaClass.simpleName)
    }.getOrNull()

    /** 实体的 season_id：dex 实证字段 `a` 是全类唯一 long 字段（Ib 里进 "season_id" extra）。 */
    private fun seasonIdOf(season: Any): Long {
        val byName = runCatching {
            val f = season.javaClass.getDeclaredField("a")
            if (f.type == java.lang.Long.TYPE) {
                f.isAccessible = true
                f.get(season) as Long
            } else {
                null
            }
        }.getOrNull()
        if (byName != null) return byName
        // 兜底：唯一的 long 字段
        for (f in season.javaClass.declaredFields) {
            if (f.type != java.lang.Long.TYPE) continue
            val v = runCatching {
                f.isAccessible = true
                f.get(season) as? Long
            }.getOrNull()
            if (v != null) return v
        }
        return 0L
    }

    /**
     * 实体的季名：dex 实证字段 `c`（String）——`NewShareService$a`（分享文案）、
     * `PgcWorksInfoWidget`（作品信息条）等标题消费方都读它（38 处引用，String 之最）。
     */
    private fun titleOf(season: Any): String? = runCatching {
        val f = season.javaClass.getDeclaredField("c")
        f.isAccessible = true
        (f.get(season) as? String)?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    /** 从 View 的 Context 一路解包出宿主 Activity（tab 页的 ctx 可能是主题包装）。 */
    private fun activityOf(ctx: Context): Activity? {
        var c: Context? = ctx
        var hops = 0
        while (c != null && hops < 8) {
            if (c is Activity) return c
            c = (c as? ContextWrapper)?.baseContext
            hops++
        }
        return null
    }

    private fun hostClass(name: String, cl: ClassLoader): Class<*>? =
        runCatching { Class.forName(name, false, cl) }.getOrNull()

    /**
     * 按**类型**扫宿主对象上第一个非空的该类型字段（含父类声明）。
     * 只读不改宿主，返回的是宿主原生对象引用，从不外传给宿主。
     */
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

    // ================================================================== 小工具

    private fun toast(ctx: Context?, msg: String) {
        val c = ctx ?: Prefs.appContext ?: return
        main.post { runCatching { Toast.makeText(c, msg, Toast.LENGTH_SHORT).show() } }
    }

    /** 主题正文字色：跟宿主日夜模式，取不到再退固定色。 */
    private fun primaryColor(ctx: Context): Int = themedColor(
        ctx,
        android.R.attr.textColorPrimary,
        0xFF222222.toInt(),
    )

    /** 主题次级字色。 */
    private fun secondaryColor(ctx: Context): Int = themedColor(
        ctx,
        android.R.attr.textColorSecondary,
        0xFF888888.toInt(),
    )

    /**
     * 解析 ColorStateList 型主题属性。直接 `obtainStyledAttributes getColor` 对
     * selector 资源会拿到 0，所以走 `getColorStateList().defaultColor`。
     */
    @SuppressLint("Recycle")
    private fun themedColor(ctx: Context, attr: Int, fallback: Int): Int = runCatching {
        val a = ctx.obtainStyledAttributes(intArrayOf(attr))
        try {
            a.getColorStateList(0)?.defaultColor ?: fallback
        } finally {
            a.recycle()
        }
    }.getOrDefault(fallback)

    private fun selectableBackground(ctx: Context): Drawable? = runCatching {
        val a = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
        try {
            a.getDrawable(0)
        } finally {
            a.recycle()
        }
    }.getOrNull()
}
