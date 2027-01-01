package com.bilipnp.app.feature.roam

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * 「长按封面保存封面」。
 *
 * ## 宿主结构（9.21 真机取证）
 *
 * 首页长按卡片弹出的「更多」菜单是 **原生** `BottomSheetDialogFragment`：
 * `com.bilibili.pegasus.feedbackdialog.FeedbackDialogFragmentV5`，菜单项为
 * 「添加至稍后再看 / 不感兴趣：当前视频 / UP / 我的世界」。
 * 它的内容虽然是 `ComposeView`（构造里 `setContent`），但**外层容器是原生 View**，
 * 所以我们不碰 Compose：在弹窗的 decor 上叠一颗自己的按钮即可。
 *
 * 封面地址来自 fragment 的两个 `String` 字段（构造参数 `(String, String, Z)` 直接赋值），
 * 运行时挑出 `http` 开头的那一个；拿不到就静默不显示按钮。
 *
 * ## 行为
 *
 * 开关打开后，长按首页封面 → 弹窗底部出现「保存封面」→ 点击下载并写进系统「下载」目录
 * （API 29+ 走 MediaStore.Downloads，旧系统写公共 Downloads 目录）。
 *
 * 红线：开关默认关；任何反射/网络失败都只 toast，不影响宿主菜单本身。
 */
internal object CoverSaveFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 254
    private const val SIG = "pegasus.feedbackdialog#onViewCreated"
    private const val SITE_LONG = 255
    private const val SIG_LONG = "framework.view#performLongClick"
    private const val FRAGMENT = "com.bilibili.pegasus.feedbackdialog.FeedbackDialogFragmentV5"
    private const val TAG = "cover_save"

    /** 保存目录：下载/BiliNP（模块自己的专属文件夹，和别的功能共用同一处）。 */
    private const val FOLDER = "BiliNP"

    fun enabled(): Boolean = Prefs.bool(Prefs.K_ROAM_SAVE_COVER)

    fun install(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching { Class.forName(FRAGMENT, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "$FRAGMENT not in host classloader")
            return
        }
        val method = pickLifecycle(cls)
        if (method == null) {
            HookRegistry.register(F, SITE, SIG, true, false, "no onViewCreated/onStart on $FRAGMENT")
            return
        }
        val ok = runCatching {
            xp.hook(method)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val result = chain.proceed()
                    runCatching { attach(chain.thisObject, chain.args.getOrNull(0)) }
                    result
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, SITE, SIG, true, ok,
            reason = if (ok) "${method.name} -> 保存封面 pill on feedback sheet" else "hook() rejected",
        )
        Logger.i("roam", "cover_save arm=${method.name} armed=$ok")
        installLongPress(xp)
        installPopupDialog(xp, cl)
    }

    /**
     * 长按菜单的弹窗钩子（`Dialog.show()`）。
     *
     * 9.25 实测：单列首页普通视频卡长按弹出的是 KShare 的 Compose 分享面板 `lgk2`
     * （extends ComponentDialog，不是 FeedbackDialogFragmentV5，也不是旧的
     * `com.bilibili.app.comm.supermenu.core.a`）；旧 SuperMenu（core.a 及其子类）仍保留兼容。
     * 钩子在 `proceed()` 之后按实际对话框类分流到 [attachSharePanel] / [injectRow] / [injectSuperMenu]。
     */
    private fun installPopupDialog(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching {
            Class.forName("com.bilibili.app.screen.adjust.widget.InternalScreenAdjustPopupDialog", false, cl)
        }.getOrNull()
        if (cls == null) { Logger.w("roam", "cover_save popup class missing"); return }
        val m = runCatching { android.app.Dialog::class.java.getDeclaredMethod("show") }.getOrNull()
        if (m == null) { Logger.w("roam", "cover_save popup Dialog.show missing"); return }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 256, "dialog#show"))
                .intercept { chain ->
                    val d = chain.thisObject as? android.app.Dialog
                    val result = chain.proceed()
                    if (d != null) {
                        // 宿主弹窗混淆名每个版本都在漂（core.a → lgk2 → n1l2 / ppz），不能写死类名：
                        // 长按后的短窗口内对任何弹窗都做一次结构化分流（attachDialog 内按视图结构判定）。
                        val fresh = lastCover?.let { System.currentTimeMillis() - it.first < 8_000 } == true
                        if (enabled() && fresh) {
                            if (com.bilipnp.app.core.util.DebugMode.on) {
                                Logger.i("roam", "cover_save dialog shown cls=${d.javaClass.name} super=${d.javaClass.superclass?.name}")
                            }
                            runCatching { attachDialog(d) }
                        }
                    }
                    result
                }
            true
        }.getOrElse { false }
        Logger.i("roam", "cover_save popup arm=Dialog.show armed=$ok")
    }

    /** 是否宿主 SuperMenu（`com.bilibili.app.comm.supermenu.core.a` 或其子类）。 */
    private fun isSuperMenuDialog(d: android.app.Dialog): Boolean {
        var c: Class<*>? = d.javaClass
        while (c != null) {
            if (c.name == "com.bilibili.app.comm.supermenu.core.a") return true
            c = c.superclass
        }
        return false
    }

    /** 9.26：首页长按菜单是 Material BottomSheetDialog（真机混淆名 ppz）→ 同样走 attachDialog 分流。 */
    private fun isBottomSheetDialog(d: android.app.Dialog): Boolean {
        var c: Class<*>? = d.javaClass
        while (c != null) {
            if (c.name == "com.google.android.material.bottomsheet.BottomSheetDialog") return true
            c = c.superclass
        }
        return false
    }

    private fun attachDialog(dialog: android.app.Dialog?) {
        if (dialog == null || !enabled()) return
        val decor = runCatching { dialog.window?.decorView }.getOrNull() ?: return
        val ctx = decor.context ?: return
        val cover = lastCover?.takeIf { System.currentTimeMillis() - it.first < 15_000 }?.second ?: return
        decor.post {
            runCatching {
                val compose = findComposeView(decor)
                if (com.bilipnp.app.core.util.DebugMode.on) {
                    Logger.i("roam", "cover_save dialog decor=${decor.javaClass.name} compose=${compose?.javaClass?.name} cover=${cover.width}x${cover.height}")
                }
                when {
                    // 9.26 单列：KShare 分享面板（ComponentDialog n1l2，9.25 的 lgk2 同构）——
                    // 底部 sheet 是直挂 ComposeView 的纵向 LinearLayout → 在网格下方追加「保存封面」整行。
                    findShareSheet(decor) != null -> attachSharePanel(decor, cover)
                    // 9.26 双列：ppz BottomSheetDialog；9.25：SuperMenu（core.a 及其子类）
                    isSuperMenuDialog(dialog) || isBottomSheetDialog(dialog) -> injectSuperMenu(decor, ctx, cover, dialog)
                    // 9.21 旧版 FeedbackDialogFragmentV5：ComposeView 外层是普通容器 → 追加一行
                    compose != null -> injectRow(ctx, compose, cover)
                    else -> injectSuperMenu(decor, ctx, cover, dialog)
                }
            }
        }
    }

    /**
     * 9.26 单列首页长按弹出的 KShare 分享面板（真机混淆名 `n1l2`，extends ComponentDialog；9.25 的 `lgk2` 同构）：
     * DecorView → CoordinatorLayout → 底部 sheet = 纵向 LinearLayout（BottomSheetBehavior，wrap_content）
     *   → ComposeView（两行图标网格：分享 5 项 / 操作 5 项，整块是 Compose，没有原生条目可改）。
     * 9.25 时操作行只有 5 项、旧实现把「保存封面」按第 6 格叠在 ComposeView 上；9.26 面板改为 5 列、
     * 第二行 5 项占满 → 没有空槽可叠。改为在 sheet 的纵向 LinearLayout 末尾追加一条「保存封面」整行
     * （与双列「添加至稍后再看」条目同款），sheet 是 wrap_content，会自动长高、整行落在图标网格下方。
     */
    private fun attachSharePanel(decor: View, cover: android.graphics.Bitmap) {
        if (decor.findViewWithTag<View>(TAG) != null) return
        var lastTop = Int.MIN_VALUE
        var lastH = -1
        var stable = 0
        var tries = 0
        fun attempt() {
            if (decor.findViewWithTag<View>(TAG) != null) return
            val panel = findSharePanel(decor)
            val compose = panel?.first
            val sheet = panel?.second
            if (sheet == null || compose == null || compose.height <= 0 || tries >= 60) {
                if (tries >= 60) {
                    Logger.w("roam", "cover_save sharepanel give up sheet=${sheet?.javaClass?.name} composeH=${compose?.height}")
                } else {
                    tries++
                    decor.postDelayed({ runCatching { attempt() } }, 80L)
                }
                return
            }
            val loc = IntArray(2); compose.getLocationInWindow(loc)
            val dloc = IntArray(2); decor.getLocationInWindow(dloc)
            val relTop = loc[1] - dloc[1]
            if (relTop == lastTop && compose.height == lastH) stable++ else stable = 0
            lastTop = relTop
            lastH = compose.height
            if (stable < 2) {
                tries++
                decor.postDelayed({ runCatching { attempt() } }, 80L)
                return
            }
            runCatching {
                val ctx = sheet.context
                val row = buildCoverRowView(ctx, cover, null, null)
                row.tag = TAG
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Math.round(44.5f * ctx.resources.displayMetrics.density),
                ).apply {
                    leftMargin = dp(ctx, 16)
                    rightMargin = dp(ctx, 16)
                    bottomMargin = dp(ctx, 16)
                }
                sheet.addView(row, lp)
                row.alpha = 0f
                row.animate().alpha(1f).setDuration(140L).start()
                Logger.i("roam", "cover_save sharepanel row added sheet=${sheet.javaClass.simpleName} composeH=${compose.height} composeTop=$relTop")
            }.onFailure { Logger.w("roam", "cover_save sharepanel inject failed ${it.javaClass.simpleName}: ${it.message}") }
        }
        decor.post { runCatching { attempt() } }
    }

    /**
     * 分享面板的底部 sheet：直挂可见 ComposeView 的纵向 LinearLayout。
     * 9.26 视图树：DecorView → CoordinatorLayout → LinearLayout(sheet) → ComposeView（主内容）。
     * 用「可见 ComposeView 的父节点是纵向 LinearLayout」做结构判据（不依赖随版本漂移的混淆类名）：
     * n1l2（9.26）/ lgk2（9.25）命中；9.21 FeedbackDialogFragmentV5 的 ComposeView 父节点是 FrameLayout，
     * 不会误判到这里（它走旧的 injectRow）。
     */
    private fun findSharePanel(root: View): Pair<View, ViewGroup>? {
        if (root.javaClass.name.contains("ComposeView") && root.visibility == View.VISIBLE) {
            val p = root.parent
            if (p is LinearLayout && p.orientation == LinearLayout.VERTICAL) return root to p
        }
        if (root is ViewGroup) for (i in 0 until root.childCount) findSharePanel(root.getChildAt(i))?.let { return it }
        return null
    }

    private fun findShareSheet(decor: View): ViewGroup? = findSharePanel(decor)?.second

    /**
     * 宿主的 SuperMenu 底栏（9.25 反编译实证）：
     * - 内容布局 `bili_app_dialog_super_new_menu`：底部 sheet 里一个 LinearLayout(`recycler`) 纵向装若干「分组」；
     * - 每个分组 `bili_app_list_item_super_menu_dialog_group` = 标题 + 横向 RecyclerView（左右 padding 11dp）；
     * - 每个操作项 `bili_app_list_item_super_menu_dialog_menu` = 66dp 宽、图标区 44dp、下方 12sp 文案（Ga5）；
     * - 操作行只有 5 项（我不想看/稍后再看/收藏/倍速播放/自动播放），第 6 格天然空着；
     * - 新版样式里底部「取消」TextView 被宿主自己设为 GONE，只留右上角 X ——
     *   所以**不能**再拿「取消可见」当注入前提（旧实现因此空转 40 次后静默放弃）。
     *
     * 2026-12-29 按用户要求：「保存封面」做成操作图标行「自动播放」后面的第 6 个图标项；
     * 不缩宿主 RecyclerView，直接在 DecorView 上按第 6 格的位置叠一个同风格自绘项。
     */
    private fun injectSuperMenu(decor: View, ctx: Context, cover: android.graphics.Bitmap, dialog: android.app.Dialog?) {
        if (decor.findViewWithTag<View>(TAG) != null) return
        val decorRoot = decor as? FrameLayout ?: run {
            Logger.w("roam", "cover_save supermenu decor is not FrameLayout: ${decor.javaClass.name}")
            return
        }
        fun attempt(tries: Int) {
            if (decor.findViewWithTag<View>(TAG) != null) return
            // 9.26 ppz 列表弹窗：优先在「添加至稍后再看」正下方插同款整行（改写宿主 item 视图，不动 adapter）。
            if (tryInsertRow(decor, ctx, cover, dialog)) return
            if (findText(decor, "添加至稍后再看") != null) {
                // 行式菜单只走行插入：没成功就继续等，绝不退回坐标叠层（坐标叠层在 5 列面板上会跑到屏幕外）。
                if (tries >= 40) {
                    Logger.w("roam", "cover_save row give up anchor found but rv not ready")
                    return
                }
                decor.postDelayed({ runCatching { attempt(tries + 1) } }, 60L)
                return
            }
            val rv = findActionRecycler(decor)
            if (rv == null || rv.width <= 0 || rv.height <= 0 || rv.childCount < 2) {
                if (tries >= 40) {
                    Logger.w("roam", "cover_save supermenu give up rv=${rv?.javaClass?.name} w=${rv?.width} h=${rv?.height} n=${rv?.childCount}")
                    return
                }
                decor.postDelayed({ runCatching { attempt(tries + 1) } }, 60L)
                return
            }
            runCatching {
                // ① 旧版底栏（底部「取消」可见）才隐藏并收回它的高度；新版宿主已自己 GONE，不动布局。
                val cancel = findText(decor, "取消")
                if (cancel != null && cancel.visibility == View.VISIBLE && cancel.height > 0) {
                    val cancelH = cancel.height
                    val content = cancel.parent as? ViewGroup
                    val sheet = content?.parent as? ViewGroup
                    cancel.visibility = View.GONE
                    if (content != null && sheet != null) {
                        val lp = sheet.layoutParams
                        val newSheetH = (if (lp.height > 0) lp.height else sheet.height) - cancelH
                        if (newSheetH > rv.height) {
                            lp.height = newSheetH
                            sheet.layoutParams = lp
                            val clp = content.layoutParams
                            if (clp != null && clp.height > 0) {
                                clp.height = (clp.height - cancelH).coerceAtLeast(rv.height)
                                content.layoutParams = clp
                            }
                            sheet.requestLayout()
                        }
                    }
                }
                // ② 第 6 格 = 操作行最后一个子项右沿之后，同宽同高；叠在 DecorView 上，不改宿主 RecyclerView。
                val first = rv.getChildAt(0)
                val last = rv.getChildAt(rv.childCount - 1)
                val slotW = first.width
                if (slotW <= 0) return
                val slotLeft = last.right
                val loc = IntArray(2); rv.getLocationInWindow(loc)
                val dloc = IntArray(2); decor.getLocationInWindow(dloc)
                val left = loc[0] - dloc[0] + slotLeft
                val top = loc[1] - dloc[1]
                if (left + slotW > decor.width) return // 5 列面板放不下第 6 格 → 不叠（9.26 走 tryInsertRow）
                val item = buildActionItem(ctx, cover, rv.height)
                item.tag = TAG
                decorRoot.addView(item, FrameLayout.LayoutParams(slotW, rv.height).apply {
                    leftMargin = left; topMargin = top
                })
                item.alpha = 0f
                item.animate().alpha(1f).setDuration(140L).start()
                Logger.i("roam", "cover_save supermenu item added left=$left top=$top w=$slotW h=${rv.height} rvW=${rv.width} rvN=${rv.childCount} slotLeft=$slotLeft")
            }.onFailure { Logger.w("roam", "cover_save supermenu inject failed ${it.javaClass.simpleName}: ${it.message}") }
        }
        decor.post { runCatching { attempt(0) } }
    }

    /** 找到操作图标行：优先取包含「自动播放/我不想看/稍后再看」文案的 RecyclerView；找不到再退回最靠下、子项≥4 的。 */
    private fun findActionRecycler(root: View): ViewGroup? {
        var best: ViewGroup? = null
        var bestTop = -1
        fun containsAction(v: View): Boolean {
            if (v is TextView) {
                val t = v.text?.toString()
                if (t == "自动播放" || t == "我不想看" || t == "稍后再看") return true
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) if (containsAction(v.getChildAt(i))) return true
            return false
        }
        fun walk(v: View, top: Int, byText: Boolean) {
            val isRv = v.javaClass.name.contains("RecyclerView") && v is ViewGroup && v.width > 0
            val ok = isRv && if (byText) v.childCount >= 2 && containsAction(v) else v.childCount >= 4
            if (ok) {
                val absTop = top + v.top
                if (absTop > bestTop) { bestTop = absTop; best = v }
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), top + v.top, byText)
        }
        walk(root, 0, true)
        if (best == null) walk(root, 0, false)
        return best
    }

    /** 宿主操作项的文字/图标色（Ga5，跟随深浅主题）；取不到时退回宿主深色主题实测值。 */
    private fun hostMenuTextColor(ctx: Context): Int {
        val id = runCatching { ctx.resources.getIdentifier("Ga5", "color", "tv.danmaku.bili") }.getOrDefault(0)
        if (id != 0) runCatching { ctx.getColor(id) }.getOrNull()?.let { return it }
        return 0xFF9499A0.toInt()
    }

    /** 与宿主操作图标同风格的第 6 项：66dp 宽槽位内 44dp 图标区 + 6dp 间距 + 12sp 文案（Ga5），居中。 */
    private fun buildActionItem(ctx: Context, cover: android.graphics.Bitmap, itemH: Int): View {
        val color = hostMenuTextColor(ctx)
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(ctx, 3), 0, dp(ctx, 3), 0)
            clipChildren = false
        }
        val iconBox = FrameLayout(ctx)
        val glyph: View = hostIcon(ctx)?.let { d ->
            android.widget.ImageView(ctx).apply {
                setImageDrawable(d); scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            }
        } ?: DownloadGlyph(ctx, color)
        iconBox.addView(glyph, FrameLayout.LayoutParams(dp(ctx, 22), dp(ctx, 22), Gravity.CENTER))
        col.addView(iconBox, LinearLayout.LayoutParams(dp(ctx, 44), dp(ctx, 44)))
        val label = TextView(ctx).apply {
            text = "保存封面"; textSize = 12f; setTextColor(color); includeFontPadding = false
            gravity = Gravity.CENTER; maxLines = 1
        }
        col.addView(label, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(ctx, 6) })
        col.minimumHeight = itemH
        col.isClickable = true
        col.setOnClickListener { saveBitmap(ctx, cover, label) }
        return col
    }


    /**
     * 9.26 双列长按菜单（ppz BottomSheetDialog）是「纵向 RecyclerView，每项 = 一个整行 / 一组反馈」：
     * 第 0 项就是「添加至稍后再看」整行（宿主 TintLinearLayout：wrap_content 高、圆角底、12dp 内边距、
     * 图标 20dp + 8dp + 14sp 文案）。宿主 adapter（混淆名每版不同）在模块 ClassLoader 里继承不到同型
     * Adapter（模块自带一份 androidx.recyclerview，与宿主的不是同一个类），所以不动 adapter：
     * 直接把这一个 item 视图改成纵向容器 —— 原内容包进同款内层行，下面追加同款「保存封面」整行。
     * 外层高度是 wrap_content，会自动变成两行高，RV 顺次下推后面各项、底部 sheet 跟着长高。
     */
    private fun tryInsertRow(decor: View, ctx: Context, cover: android.graphics.Bitmap, dialog: android.app.Dialog?): Boolean {
        if (decor.findViewWithTag<View>(TAG) != null) return true
        val anchor = findText(decor, "添加至稍后再看") as? TextView ?: return false
        val row = anchor.parent as? LinearLayout ?: return false
        if (row.orientation != LinearLayout.HORIZONTAL || row.childCount < 2) return false
        var p = row.parent as? View
        var depth = 0
        while (p != null && depth < 4 && !p.javaClass.name.contains("RecyclerView")) { p = p.parent as? View; depth++ }
        if (p == null) return false
        return runCatching {
            // ① 趁宿主行还没动，按它的实测值造好「保存封面」行（底色 / 行高 / 图标位置 / 文案样式全克隆）
            val saveRow = buildCoverRowView(ctx, cover, row, anchor)
            saveRow.tag = TAG
            // ② 原内容挪进内层横向行，原底色 / 内边距 / 重力一并迁过去
            val padL = row.paddingLeft
            val padT = row.paddingTop
            val padR = row.paddingRight
            val padB = row.paddingBottom
            val bg = row.background
            val gravity = row.gravity
            val kids = ArrayList<View>(row.childCount)
            val lps = ArrayList<ViewGroup.LayoutParams?>(row.childCount)
            for (i in 0 until row.childCount) { kids.add(row.getChildAt(i)); lps.add(row.getChildAt(i).layoutParams) }
            row.removeAllViews()
            val inner = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                this.gravity = gravity
                setPadding(padL, padT, padR, padB)
                background = bg
            }
            row.background = null
            row.setPadding(0, 0, 0, 0)
            row.orientation = LinearLayout.VERTICAL
            row.gravity = Gravity.TOP
            for (i in kids.indices) {
                val kid = kids[i]
                (kid.parent as? ViewGroup)?.removeView(kid)
                inner.addView(kid, lps[i] ?: LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            row.addView(inner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            // ③ 正下方：同款「保存封面」整行，两行之间 8dp
            row.addView(saveRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(ctx, 8)
            })
            row.requestLayout()
            Logger.i("roam", "cover_save row restructured rowH=${row.height} kids=${row.childCount}")
            // ④ 9.26 ppz 的 BottomSheet 窗口高度被宿主按原内容锁死（WindowManager.LayoutParams.height=1698，
            //    sheet 又横跨整个 CoordinatorLayout）→ 窗口不加高的话，多出的一行只会把底部两项顶出可视区。
            //    这里把窗口高度加上「新增的一行」，让 sheet 真正长高（窗口底边贴屏幕底，向上长）。
            val extra = saveRow.minimumHeight + dp(ctx, 8)
            if (dialog != null) {
                val win = runCatching { dialog.window }.getOrNull()
                val attrs = win?.attributes
                val baseH = attrs?.height ?: decor.height
                val loc = IntArray(2); decor.getLocationOnScreen(loc)
                if (baseH > 0 && loc[1] - extra >= 0) {
                    runCatching { win?.setLayout(android.view.WindowManager.LayoutParams.MATCH_PARENT, baseH + extra) }
                        .onSuccess { Logger.i("roam", "cover_save window grown base=$baseH new=${baseH + extra} extra=$extra") }
                        .onFailure { Logger.w("roam", "cover_save window grow failed ${it.javaClass.simpleName}: ${it.message}") }
                } else {
                    Logger.i("roam", "cover_save window not grown base=$baseH top=${loc[1]} extra=$extra")
                }
            }
            true
        }.getOrElse {
            Logger.w("roam", "cover_save row restructure failed ${it.javaClass.simpleName}: ${it.message}")
            false
        }
    }

/**
     * 「保存封面」整行（与「添加至稍后再看」同款：圆角底 + 左图标 + 文案）。
     *
     * template/anchor = 宿主「添加至稍后再看」行及其标题 TextView：逐项沿用它的实测值
     * （行高 / 底色 drawable / 图标位置与尺寸 / 文案字号、颜色、字体）；单列分享面板里没有现成行，
     * 走 template = null 的默认值——同一套真机实测 dp：44.5dp 行高、12dp 左边距、20dp 图标、
     * 8dp 间距、14sp 文案、6dp 圆角 #232527（深色面板 #17181A 上的一档抬升底色）。
     */
    private fun buildCoverRowView(
        ctx: Context,
        cover: android.graphics.Bitmap,
        template: View?,
        anchor: TextView?,
    ): LinearLayout {
        val dm = ctx.resources.displayMetrics
        val rowH = if (template != null && template.height > 0) template.height else Math.round(44.5f * dm.density)
        var iconLeft = dp(ctx, 12)
        var iconW = dp(ctx, 20)
        var iconH = dp(ctx, 20)
        var gap = dp(ctx, 8)
        var textSizePx = 14f * dm.scaledDensity
        var textColor = 0xFFE7E9EB.toInt()
        var textFace: android.graphics.Typeface? = null
        var spacing = 0f
        var includePadding = false
        var bg: android.graphics.drawable.Drawable? = null
        if (template != null) {
            val iconView = findImageView(template)?.takeIf { it.parent === template }
            if (iconView != null && iconView.width > 0 && iconView.height > 0) {
                iconLeft = iconView.left.coerceAtLeast(0)
                iconW = iconView.width
                iconH = iconView.height
            }
            if (anchor != null) {
                textSizePx = anchor.textSize
                textColor = anchor.currentTextColor
                textFace = anchor.typeface
                includePadding = anchor.includeFontPadding
                if (Build.VERSION.SDK_INT >= 21) spacing = anchor.letterSpacing
                if (iconView != null) gap = (anchor.left - iconView.right).takeIf { it in 0..dp(ctx, 24) } ?: gap
            }
            bg = runCatching { template.background?.constantState?.newDrawable(ctx.resources)?.mutate() }.getOrNull()
        }
        if (bg == null) {
            bg = GradientDrawable().apply {
                cornerRadius = 6f * dm.density
                setColor(0xFF232527.toInt())
            }
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg
            clipChildren = false
            isClickable = true
            minimumHeight = rowH
        }
        val glyph: View = hostIcon(ctx)?.let { d ->
            android.widget.ImageView(ctx).apply {
                setImageDrawable(d); scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            }
        } ?: DownloadGlyph(ctx, textColor)
        row.addView(glyph, LinearLayout.LayoutParams(iconW, iconH).apply { leftMargin = iconLeft })
        val label = TextView(ctx).apply {
            text = "保存封面"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, textSizePx)
            setTextColor(textColor)
            includeFontPadding = includePadding
            if (textFace != null) typeface = textFace
            if (Build.VERSION.SDK_INT >= 21) letterSpacing = spacing
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        row.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = gap })
        row.setOnClickListener { saveBitmap(ctx, cover, label) }
        return row
    }

    private fun findImageView(root: View): android.widget.ImageView? {
        if (root is android.widget.ImageView) return root
        if (root is ViewGroup) for (i in 0 until root.childCount) findImageView(root.getChildAt(i))?.let { return it }
        return null
    }

    private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    private fun findText(v: View, label: String): View? {
        if (v is TextView && v.text?.toString() == label) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findText(v.getChildAt(i), label)?.let { return it }
        return null
    }

    private fun findComposeView(v: View): View? {
        if (v.javaClass.name.contains("ComposeView")) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findComposeView(v.getChildAt(i))?.let { return it }
        return null
    }

    /** 长按那一刻把卡片上的封面抓成位图（弹窗自己不带封面地址）。 */
    private fun installLongPress(xp: IHookBridge) {
        val m = runCatching { View::class.java.getDeclaredMethod("performLongClick") }.getOrNull()
        if (m == null) {
            HookRegistry.register(F, SITE_LONG, SIG_LONG, false, false, "View#performLongClick not resolvable")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_LONG, SIG_LONG))
                .intercept { chain ->
                    val view = chain.thisObject as? View
                    if (view != null && enabled()) runCatching { captureCover(view) }
                    chain.proceed()
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, SITE_LONG, SIG_LONG, true, ok,
            reason = if (ok) "View#performLongClick -> snapshot cover bitmap" else "hook() rejected",
        )
        Logger.i("roam", "cover_save arm=longpress armed=$ok")
    }

    private fun pickLifecycle(cls: Class<*>): java.lang.reflect.Method? {
        val viewBundle = runCatching {
            cls.getDeclaredMethod("onViewCreated", View::class.java, android.os.Bundle::class.java)
        }.getOrNull()
        if (viewBundle != null) return viewBundle
        return runCatching { cls.getDeclaredMethod("onStart") }.getOrNull()
    }

    /** 弹窗出现后：读出封面地址，在 decor 上叠一颗「保存封面」按钮。 */
    private fun attach(fragment: Any?, firstArg: Any?) {
        if (fragment == null) return
        if (com.bilipnp.app.core.util.DebugMode.on) {
            Logger.i("roam", "cover_save attach enabled=${enabled()} arg=${firstArg?.javaClass?.simpleName}")
        }
        if (!enabled()) return
        val view = (firstArg as? View) ?: runCatching {
            fragment.javaClass.getMethod("getView").invoke(fragment) as? View
        }.getOrNull() ?: return
        val ctx = view.context ?: return
        if (com.bilipnp.app.core.util.DebugMode.on) {
            val chain = StringBuilder()
            var node: View? = view
            var depth = 0
            while (node != null && depth < 10) {
                val lp = node.layoutParams
                chain.append(node.javaClass.simpleName)
                    .append('#').append(runCatching { node.id }.getOrDefault(0))
                    .append(' ').append(node.width).append('x').append(node.height)
                    .append(" lp=").append(lp?.width).append('x').append(lp?.height)
                    .append(" | ")
                node = node.parent as? View
                depth++
            }
            Logger.i("roam", "cover_save chain $chain")
        }
        // 弹窗自身不带封面地址（构造参数与 map 里都没有），改用长按时抓到的封面位图。
        val cover = lastCover?.takeIf { System.currentTimeMillis() - it.first < 15_000 }?.second ?: return
        view.post {
            runCatching { injectRow(ctx, view, cover) }
        }
    }

    /** 长按时抓到的那张封面（位图 + 时间戳）。 */
    @Volatile private var lastCover: Pair<Long, android.graphics.Bitmap>? = null

    /**
     * 首页卡片长按：把被按的那张卡片里的封面图抓成位图。
     *
     * 宿主的更多菜单不带封面地址（`FeedbackDialogFragmentV5` 的构造参数与 map 里都没有），
     * 但封面此刻已经画在 ImageView 上，直接抓图最省事，也不依赖图片库的内部实现。
     */
    private fun captureCover(root: View) {
        // 单列首页长按根往往只是卡片上的「播放容器」：CardFragmentWithScrollContainer（1310x735，
        // 自身无背景、无子 View，draw 出来是空白黑图）；真正的封面 ImageView 在它的祖先（整张卡片）里。
        // 所以先在 root 子树里找，找不到就逐级往父容器找（最多 4 层，且父容器宽度不能明显超出卡片）。
        var anchor: View = root
        var steps = 0
        var image = largestImage(root)
        if (image == null) {
            var p = root.parent as? ViewGroup
            while (p != null && steps < 4) {
                // 父容器若比卡片宽出太多（说明已经爬到整页/列表），停止。
                if (root.width > 0 && p.width > root.width * 1.25f) break
                val found = largestImage(p)
                steps++
                if (found != null) { image = found; anchor = p; break }
                p = p.parent as? ViewGroup
            }
        }
        // 仍然找不到：退回把长按根自己画进位图（旧行为，能画出来的卡照旧可用）。
        val target = image ?: root.takeIf {
            val area = it.width * it.height
            val ratio = if (it.height > 0) it.width.toFloat() / it.height else 0f
            area > 200 * 120 && (it.javaClass.name.contains("CardFragment") || it.javaClass.name.contains("Cover", true) || ratio in 1.2f..2.2f)
        }
        if (com.bilipnp.app.core.util.DebugMode.on) {
            Logger.i("roam", "cover_save capture cls=${root.javaClass.simpleName} up=$steps anchor=${anchor.javaClass.simpleName} image=${target?.javaClass?.simpleName} ${target?.width}x${target?.height}")
        }
        if (target == null) return
        if (target.width <= 0 || target.height <= 0) return
        runCatching {
            val bitmap = android.graphics.Bitmap.createBitmap(
                target.width, target.height, android.graphics.Bitmap.Config.ARGB_8888,
            )
            target.draw(android.graphics.Canvas(bitmap))
            lastCover = System.currentTimeMillis() to bitmap
        }
    }

    private fun largestImage(view: View): View? {
        var best: View? = null
        var bestArea = 0
        val debug = com.bilipnp.app.core.util.DebugMode.on
        val tree = if (debug) StringBuilder() else null
        fun walk(v: View, depth: Int) {
            val area = v.width * v.height
            val isImage = v is android.widget.ImageView && v.drawable != null
            val cls = v.javaClass.name
            // 2026-12-29：单列首页的长按根是 CardFragmentWithScrollContainer，封面不再是带 drawable 的 ImageView
            // （实测 largestImage 返回 null → 弹窗里没有「保存封面」）。这里同时接受自定义封面 View
            // （类名含 Cover/Image）或带图片背景的 View；只要能在 Canvas 上 draw 出来就能抓图。
            val looksCover = cls.contains("Cover", true) || cls.contains("Image", true)
            val hasImageBg = v.background != null && v.background !is android.graphics.drawable.ColorDrawable
            if (area > bestArea && (isImage || (v !== view && (looksCover || hasImageBg) && area > 100 * 100))) {
                bestArea = area; best = v
            }
            val dumpTree = debug && (cls.contains("CardFragmentWithScrollContainer") || (best == null && tree != null && depth == 0))
            if (tree != null && (dumpTree || best == null) && depth <= 9 && area > 40 * 40) {
                val extra = when (v) {
                    is android.widget.ImageView -> " imgDrawable=${v.drawable?.javaClass?.simpleName}"
                    else -> " bg=${v.background?.javaClass?.simpleName}"
                }
                tree.append("  ".repeat(depth)).append(v.javaClass.simpleName)
                    .append(' ').append(v.width).append('x').append(v.height).append(extra).append('\n')
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(view, 0)
        if (tree != null && (best == null || view.javaClass.name.contains("CardFragmentWithScrollContainer"))) {
            Logger.i("roam", "cover_save tree ${view.javaClass.simpleName} best=${best?.javaClass?.simpleName}:\n$tree")
        }
        return best
    }

    /** 封面地址：构造参数里两个 String，挑 http 开头的那一个；找不到就扫全部 String 字段。 */
    private fun coverUrl(fragment: Any): String? {
        val names = arrayOf("J", "K")
        for (name in names) {
            val value = stringField(fragment, name)
            if (value != null && value.startsWith("http", true)) return value
        }
        for (field in fragment.javaClass.declaredFields) {
            if (field.type != String::class.java) continue
            val value = runCatching {
                field.isAccessible = true
                field.get(fragment) as? String
            }.getOrNull()
            if (value != null && value.startsWith("http", true)) return value
        }
        if (com.bilipnp.app.core.util.DebugMode.on) {
            val dump = names.joinToString(" ") { name ->
                "$name=${stringField(fragment, name)?.take(40).orEmpty()}"
            }
            val fields = fragment.javaClass.declaredFields.joinToString(", ") { field ->
                runCatching {
                    field.isAccessible = true
                    val value = field.get(fragment)
                    val text = when (value) {
                        null -> "null"
                        is String -> value.take(40)
                        else -> value.javaClass.simpleName
                    }
                    "${field.name}:${field.type.simpleName}=$text"
                }.getOrDefault("${field.name}:?")
            }
            val args = runCatching {
                (fragment.javaClass.getMethod("getArguments").invoke(fragment) as? android.os.Bundle)
                    ?.keySet()?.joinToString(",")
            }.getOrNull()
            val map = runCatching {
                fragment.javaClass.getDeclaredField("I").apply { isAccessible = true }
                    .get(fragment) as? Map<*, *>
            }.getOrNull()
            val mapDump = map?.entries?.joinToString(", ") { (k, v) ->
                "$k=${(v as? String)?.take(50) ?: v?.javaClass?.simpleName}"
            }
            val list = runCatching {
                fragment.javaClass.getDeclaredField("H").apply { isAccessible = true }
                    .get(fragment) as? List<*>
            }.getOrNull()
            val listDump = list?.joinToString(", ") { it?.javaClass?.simpleName ?: "null" }
            Logger.i("roam", "cover_save no-url $dump | map=$mapDump | list=$listDump | args=$args")
        }
        return null
    }

    private fun stringField(target: Any, name: String): String? = runCatching {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target) as? String
    }.getOrNull()

    /**
     * 把「保存封面」做成**和宿主菜单项一样的一行**：同样的圆角卡片底、同样的行高、
     * 左侧线性图标 + 16sp 文字。
     *
     * 宿主菜单内容是 `ComposeView`，插不进去；所以把 ComposeView 连同我们的行一起放进
     * 一个纵向容器里，整行就长在菜单的卡片内部，视觉上和原生项一致。
     */
    private fun injectRow(ctx: Context, anchor: View, cover: android.graphics.Bitmap) {
        val parent = anchor.parent as? ViewGroup ?: return
        if (parent.findViewWithTag<View>(TAG) != null) return
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val row = LinearLayout(ctx).apply {
            tag = TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(dp(16), 0, dp(16), 0)
            // 宿主分组卡片实测底色 #242628；这一行是「最后一组」的追加行，只圆下面两角。
            background = GradientDrawable().apply {
                cornerRadii = floatArrayOf(
                    0f, 0f, 0f, 0f,
                    dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat(),
                )
                setColor(0xFF242628.toInt())
            }
            isClickable = true
            isFocusable = true
        }
        val icon = hostIcon(ctx)
        if (icon != null) {
            row.addView(android.widget.ImageView(ctx).apply {
                setImageDrawable(icon)
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(14) })
        } else {
            row.addView(DownloadGlyph(ctx), LinearLayout.LayoutParams(dp(15), dp(15)).apply {
                marginEnd = dp(14)
            })
        }
        val label = TextView(ctx).apply {
            text = "保存封面"
            textSize = 14f
            setTextColor(0xFFF2F2F5.toInt())
            includeFontPadding = false
        }
        row.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.setOnClickListener { saveBitmap(ctx, cover, label) }

        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(8))
            // 分组内行与行之间那条细线（左侧留白），让这一行读起来是同一张卡的下一行。
            addView(View(ctx).apply { setBackgroundColor(0xFF2E3033.toInt()) },
                LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { marginStart = dp(16) })
            addView(row, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        // 视图链：ComposeView → FrameLayout(wrap) → CoordinatorLayout → …
        // 那个 FrameLayout 就是弹窗内容容器（圆角底色画在它上面）。做法：
        // 把 ComposeView 的高度加高一行（内容仍顶对齐，底部多出空白），
        // 再把我们这一行放进容器的**底部**——于是行落在菜单底色内部、紧贴最后一项。
        val container = anchor.parent as? ViewGroup ?: return
        val baseHeight = if (anchor.height > 0) anchor.height else anchor.measuredHeight
        if (baseHeight <= 0) return
        val rowHeight = dp(52)
        // Compose 内容底部自带约 32dp 留白；把它抵掉，这一行才真正贴住最后一项。
        val bottomPad = dp(32)
        anchor.layoutParams = (anchor.layoutParams ?: FrameLayout.LayoutParams(-1, baseHeight)).apply {
            height = baseHeight + rowHeight - bottomPad
        }
        container.addView(
            wrap,
            FrameLayout.LayoutParams(-1, rowHeight, Gravity.BOTTOM),
        )
        row.alpha = 0f
        row.animate().alpha(1f).setDuration(120L).start()
    }

    /**
     * 直接复用宿主的图标资源：按常见名字去宿主包里找 drawable，找到就用它自己的图，
     * 线宽/圆角/视觉重量和菜单里其它项天然一致；找不到才退回自绘图标。
     */
    private fun hostIcon(ctx: Context): android.graphics.drawable.Drawable? {
        val pkg = "tv.danmaku.bili"
        for (name in ICON_CANDIDATES) {
            val id = runCatching { ctx.resources.getIdentifier(name, "drawable", pkg) }.getOrDefault(0)
            if (id == 0) continue
            val drawable = runCatching { ctx.getDrawable(id) }.getOrNull() ?: continue
            runCatching { drawable.setTint(hostMenuTextColor(ctx)) }
            if (com.bilipnp.app.core.util.DebugMode.on) {
                Logger.i("roam", "cover_save host icon=$name")
            }
            return drawable
        }
        return null
    }

    private val ICON_CANDIDATES = listOf(
        "ic_download", "ic_file_download", "ic_action_download", "icon_download",
        "bili_ic_download", "ic_download_line", "ic_download_white", "ic_video_download",
        "ic_save", "ic_save_line", "ic_save_white", "ic_cover_save", "ic_download_cover",
        "ic_pic_download", "ic_image_download",
    )

    /** 和宿主菜单同风格的线性下载图标（托盘 + 下箭头）。 */
    private class DownloadGlyph(ctx: Context, color: Int = 0xFFE6E6EA.toInt()) : View(ctx) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = resources.displayMetrics.density * 1.8f
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
            this.color = color
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w / 2f
            canvas.drawLine(cx, h * 0.12f, cx, h * 0.62f, paint)
            val path = android.graphics.Path().apply {
                moveTo(cx - w * 0.18f, h * 0.42f)
                lineTo(cx, h * 0.64f)
                lineTo(cx + w * 0.18f, h * 0.42f)
            }
            canvas.drawPath(path, paint)
            val tray = android.graphics.Path().apply {
                moveTo(w * 0.16f, h * 0.70f)
                lineTo(w * 0.16f, h * 0.88f)
                lineTo(w * 0.84f, h * 0.88f)
                lineTo(w * 0.84f, h * 0.70f)
            }
            canvas.drawPath(tray, paint)
        }
    }

    private fun saveBitmap(ctx: Context, bitmap: android.graphics.Bitmap, pill: TextView) {
        pill.isEnabled = false
        pill.text = "保存中…"
        Thread {
            val result = runCatching { writeBitmap(ctx, bitmap) }
            val activity = com.bilipnp.app.core.util.HostActivity.unwrap(ctx)
            activity?.runOnUiThread {
                val message = result.getOrElse { "保存失败：${it.javaClass.simpleName}" }
                Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
                pill.text = "保存封面"
                pill.isEnabled = true
            }
        }.apply { name = "bilinp-cover-save" }.start()
    }

    private fun writeBitmap(ctx: Context, bitmap: android.graphics.Bitmap): String {
        val name = "bilinp_cover_${System.currentTimeMillis()}.jpg"
        val bytes = java.io.ByteArrayOutputStream().use { out ->
            bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, out)
            out.toByteArray()
        }
        return write(ctx, name, bytes)
    }

    private fun write(ctx: Context, name: String, bytes: ByteArray): String {
        val mime = when (name.substringAfterLast('.')) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "image/jpeg"
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return "保存失败：无法创建文件"
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            ctx.contentResolver.update(uri, values, null, null)
            return "已保存到下载：$name"
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER)
        dir.mkdirs()
        File(dir, name).writeBytes(bytes)
        return "已保存到下载：$name"
    }

    private fun register(resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE, SIG, resolved, armed, reason)
    }
}
