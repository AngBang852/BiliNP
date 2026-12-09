package com.bilipnp.app.feature.roam

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * **评论 / 私信界面的可拖动表情浮动按钮**（2026-12-08 用户方案）。
 *
 * ## 为什么不用长按原生按钮
 *
 * 9.21 评论区是 **Compose 渲染**，原生表情按钮：
 * - 没有 View 资源 id（`emote_ids.txt` 里 400+ 条 `click id=…` 无一条 emoji 相关）；
 * - 不走 `setOnClickListener` / `ViewGroup#dispatchTouchEvent`；
 * - `CommentInputBar` 的构造器 / `onVisibilityChanged` / `dispatchDraw` 真机全部零触发
 *   （XML inflate 在模块安装前就完成了）。
 *
 * ## 为什么触摸要自己拦
 *
 * 真机实测：`decorView.addView(button)` 能显示，但按钮**收不到任何触摸**
 * （`emote float: touch` 一条都没有）；`PopupWindow` 同样收不到（`popup touch` 零记录）。
 * 所以改成 **`Activity#dispatchTouchEvent` 按坐标拦截**：
 * 按钮只是视觉，触摸在 Activity 分发入口按屏幕坐标判定。
 *
 * ## 行为
 *
 * - 只在「评论页 / 私信页」出现（按 Activity 类名匹配）；
 * - 可拖动（松手后停在原地），短按 = 弹出本地表情面板；
 * - 受「启用表情」开关（`roam.on.emoji`）控制：关着时点击只提示。
 */
internal object EmoteFloatButton {

    private const val TAG = "roam"
    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 143

    /** 需要显示浮动按钮的 Activity（类名关键词，大小写不敏感）。 */
    private val TARGETS = listOf(
        "UnitedBizDetailsActivity",     // 视频详情页（9.21 实测类名）
        "StoryVideoActivity",           // 竖屏视频（播放/详情/评论区都在这个 Activity 里）
        "CommentVideoDetailActivity",   // 旧版视频详情页
        "CommentDetailActivity",        // 评论详情页
        "ConversationActivity",         // 私信对话
        // ★ 2026-12-09 真机实测：9.21 的私信/消息中心是 Compose 容器
        //   `kntr.common.compose.launcher.VertexActivity`（不是 ConversationActivity）。
        "VertexActivity",
        "ContactActivity",              // 私信联系人
        "HomeCommunicationActivity",    // 消息中心
    )

    private var button: View? = null

    /** 拖动后的偏移（相对初始位置）。 */
    private var offsetX = 0f
    private var offsetY = 0f

    /** 按下状态（在按钮区域内）。 */
    private var pressed = false
    private var downX = 0f
    private var downY = 0f
    private var moved = false

    fun install(xp: XposedInterface, cl: ClassLoader): Boolean {
        val activityCls = runCatching {
            Class.forName("android.app.Activity", false, cl)
        }.getOrNull() ?: return false
        var armed = 0
        // ① 界面生命周期：onWindowFocusChanged 最可靠（onResume 在新进程真机零触发）
        val focusM = runCatching {
            activityCls.getDeclaredMethod(
                "onWindowFocusChanged",
                Boolean::class.javaPrimitiveType,
            )
        }.getOrNull()
        if (focusM != null) {
            runCatching {
                xp.hook(focusM)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "activity.focus"))
                    .intercept { chain ->
                        val ret = chain.proceed()
                        runCatching {
                            val act = chain.thisObject as? Activity ?: return@runCatching
                            val hasFocus = chain.getArg(0) as? Boolean ?: false
                            if (hasFocus) {
                                Logger.i(
                                    TAG,
                                    "emote float: focus " + act.javaClass.name +
                                        " target=" + isTarget(act),
                                )
                                if (isTarget(act)) attach(act) else detach()
                            }
                        }
                        ret
                    }
                armed++
            }
        }
        // ② 触摸：Activity 分发入口按坐标拦（按钮自己收不到触摸）
        val touchM = runCatching {
            activityCls.getDeclaredMethod(
                "dispatchTouchEvent",
                MotionEvent::class.java,
            )
        }.getOrNull()
        if (touchM != null) {
            runCatching {
                xp.hook(touchM)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "activity.touch"))
                    .intercept { chain ->
                        val act = chain.thisObject as? Activity
                        val ev = chain.getArg(0) as? MotionEvent
                        if (act != null && ev != null && isTarget(act)) {
                            val b = button
                            // ★ 只在按钮可见时拦截（「简介」tab 里按钮是 GONE，不能吃掉触摸）。
                            if (b != null && b.isAttachedToWindow && b.visibility == View.VISIBLE) {
                                val loc = IntArray(2)
                                b.getLocationOnScreen(loc)
                                val inX = ev.rawX >= loc[0] && ev.rawX <= loc[0] + b.width
                                val inY = ev.rawY >= loc[1] && ev.rawY <= loc[1] + b.height
                                when (ev.actionMasked) {
                                    MotionEvent.ACTION_DOWN -> {
                                        // ★ 2026-12-08：全屏切换 / 评论区开合不会触发
                                        //   `onWindowFocusChanged`，所以每次按下都重算一次可见性。
                                        runCatching { updateVisibility() }
                                        Logger.i(
                                            TAG,
                                            "emote float: down x=" + ev.rawX.toInt() +
                                                " y=" + ev.rawY.toInt() +
                                                " loc=" + loc[0] + "," + loc[1] +
                                                " size=" + b.width + "x" + b.height +
                                                " in=" + (inX && inY),
                                        )
                                        if (inX && inY) {
                                            pressed = true
                                            moved = false
                                            downX = ev.rawX
                                            downY = ev.rawY
                                            return@intercept true
                                        }
                                    }
                                    MotionEvent.ACTION_MOVE -> if (pressed) {
                                        val dx = ev.rawX - downX
                                        val dy = ev.rawY - downY
                                        if (Math.abs(dx) > 8 || Math.abs(dy) > 8) moved = true
                                        if (moved) {
                                            offsetX += dx
                                            offsetY += dy
                                            b.translationX = offsetX
                                            b.translationY = offsetY
                                            downX = ev.rawX
                                            downY = ev.rawY
                                        }
                                        return@intercept true
                                    }
                                    MotionEvent.ACTION_UP -> if (pressed) {
                                        pressed = false
                                        if (!moved) {
                                            val on = runCatching {
                                                Prefs.bool("roam.on.emoji")
                                            }.getOrDefault(false)
                                            if (on) {
                                                LocalEmotePanel.toggle(act.window.decorView)
                                            } else {
                                                android.widget.Toast.makeText(
                                                    act,
                                                    "请先在「我的主题 → 表情」里启用表情",
                                                    android.widget.Toast.LENGTH_SHORT,
                                                ).show()
                                            }
                                        }
                                        return@intercept true
                                    }
                                    MotionEvent.ACTION_CANCEL -> if (pressed) {
                                        pressed = false
                                        return@intercept true
                                    }
                                }
                            }
                        }
                        chain.proceed()
                    }
                armed++
            }
        }
        // ③ tab 切换：详情页「简介 / 评论」切换时更新按钮可见性
        val tabCls = runCatching {
            Class.forName("com.bilibili.ship.theseus.united.widget.UnitedTabLayout", false, cl)
        }.getOrNull()
        if (tabCls != null) {
            val tabItemCls = runCatching {
                Class.forName("com.google.android.material.tabs.TabLayout\$Tab", false, cl)
            }.getOrNull()
            if (tabItemCls != null) {
                val selectM = runCatching {
                    tabCls.getDeclaredMethod("selectTab", tabItemCls)
                }.getOrNull()
                if (selectM != null) {
                    runCatching {
                        xp.hook(selectM)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId(HookRegistry.makeId(F, SITE, "tab.select"))
                            .intercept { chain ->
                                val ret = chain.proceed()
                                runCatching { updateVisibility() }
                                ret
                            }
                        armed++
                    }
                }
            }
        }
        // ④ 评论列表 Fragment：只有它在显示时，详情页的按钮才出现
        //   （`UnitedTabLayout` 在 9.21 详情页是 Compose 渲染，View 树里找不到，
        //    所以改盯评论列表自己的生命周期）。
        val fragCls = runCatching {
            Class.forName(
                "com.bilibili.app.comm.comment2.comments.view.CommentFeedListFragment",
                false,
                cl,
            )
        }.getOrNull()
        if (fragCls != null) {
            for ((name, vis) in listOf("onResume" to true, "onPause" to false)) {
                // ★ `onResume` 通常是继承自 Fragment、没重写 ⇒ 必须用 getMethod（含继承），
                //   用 getDeclaredMethod 会找不到（真机日志：hooked ... = 3，Fragment 两条都没装上）。
                val m = runCatching { fragCls.getMethod(name) }.getOrNull()
                if (m == null) {
                    Logger.w(TAG, "emote float: frag method missing $name")
                    continue
                }
                runCatching {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, SITE, "comment.frag.$name"))
                        .intercept { chain ->
                            val ret = chain.proceed()
                            // ★ getMethod 拿到的是继承的 `Fragment#onResume`，
                            //   会命中**所有** Fragment ⇒ 必须按 this 的类名过滤。
                            val f = chain.thisObject
                            if (f != null &&
                                f.javaClass.name ==
                                "com.bilibili.app.comm.comment2.comments.view.CommentFeedListFragment"
                            ) {
                                commentVisible = vis
                                Logger.i(TAG, "emote float: comment fragment $name")
                                runCatching { updateVisibility() }
                            }
                            ret
                        }
                    armed++
                }
            }
        }
        // ⑤ 竖屏视频（StoryVideoActivity）：`M8(StoryDetail,…,boolean z,…)` 是打开评论区的入口，
        //   评论区是 PopupWindow（不在 decorView 树里，`isShown` 判断不到）。
        val storyCls = runCatching {
            Class.forName("com.bilibili.video.story.StoryVideoActivity", false, cl)
        }.getOrNull()
        if (storyCls != null) {
            val m8 = runCatching {
                storyCls.declaredMethods.firstOrNull { it.name == "M8" && it.parameterCount >= 6 }
            }.getOrNull()
            if (m8 != null) {
                runCatching {
                    xp.hook(m8)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, SITE, "story.comment.open"))
                        .intercept { chain ->
                            val ret = chain.proceed()
                            storyCommentVisible = true
                            Logger.i(TAG, "emote float: story comment open")
                            runCatching { updateVisibility() }
                            ret
                        }
                    armed++
                }
            }
        }
        // ⑥ 配置变化（横竖屏切换 = 进出全屏）时刷新可见性。
        //   ★ 用户实测：退出全屏后按钮不回来 —— `updateVisibility` 只在按下时调用，
        //   而退出全屏后用户还没摸屏幕。这里在配置变化时主动刷一次。
        val cfgM = runCatching {
            activityCls.getDeclaredMethod(
                "onConfigurationChanged",
                android.content.res.Configuration::class.java,
            )
        }.getOrNull()
        if (cfgM != null) {
            runCatching {
                xp.hook(cfgM)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "activity.config"))
                    .intercept { chain ->
                        val ret = chain.proceed()
                        runCatching { updateVisibility() }
                        ret
                    }
                armed++
            }
        }
        // ⑦ 离开界面（回桌面 / 切后台）时摘掉悬浮窗。
        //   ★ 用户实测：「在视频页直接回到桌面，悬浮按钮还在」——`onWindowFocusChanged(false)`
        //   不能用来 detach（PopupWindow 抢焦点会误判），改用 `onPause` / `onStop`。
        for (name in listOf("onPause", "onStop")) {
            val m = runCatching { activityCls.getDeclaredMethod(name) }.getOrNull() ?: continue
            runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "activity.$name"))
                    .intercept { chain ->
                        val ret = chain.proceed()
                        runCatching {
                            val act = chain.thisObject as? Activity ?: return@runCatching
                            // ★ 只摘**自己这个 Activity** 的按钮：
                            //   旧 Activity 的 onPause 晚于新 Activity 的 focus 时，
                            //   无差别 detach 会把新页面的按钮也删掉（真机：进视频页闪一下就没了）。
                            if (act === hostAct) {
                                Logger.i(TAG, "emote float: $name " + act.javaClass.name)
                                detach()
                            }
                        }
                        ret
                    }
                armed++
            }
        }
        Logger.i(TAG, "emote float: hooked focus+touch+tab+frag+story+config+pause = $armed")
        return armed > 0
    }

    /** 竖屏视频评论区是否打开（`StoryVideoActivity#M8` 触发）。 */
    @Volatile
    private var storyCommentVisible = false

    /**
     * 评论列表 Fragment 是否在前台。
     *
     * ★ 2026-12-08：**默认 true** —— 真机上 `CommentFeedListFragment#onResume`
     *   没有触发（它可能不是 ViewPager 的页面、或评论 tab 用的是别的 Fragment），
     *   默认 false 会导致评论区根本没有按钮。宁可简介页多显示一个，也不能让评论区没入口。
     */
    @Volatile
    private var commentVisible = true

    /** 当前承载按钮的 Activity（tab 切换时用它重新判断）。 */
    private var hostAct: Activity? = null

    /** 悬浮窗（`TYPE_APPLICATION_OVERLAY`，层级在评论区 PopupWindow 之上）。 */
    private var windowManager: android.view.WindowManager? = null
    private var windowParams: android.view.WindowManager.LayoutParams? = null

    /** 悬浮窗位置（-1 = 用默认位置：右侧居中）。 */
    private var posX = -1
    private var posY = -1

    /** 按钮的真实屏幕坐标（挂上后读一次，面板定位用）。 */
    @Volatile
    private var screenX = -1
    @Volatile
    private var screenY = -1

    /**
     * 按钮可见性：**只有「评论」tab 才显示**。
     *
     * 用户 2026-12-08 要求：「播放页不要出现按钮，简介页不要出现按钮，只在评论区出现按钮」。
     * 详情页用 `UnitedTabLayout`（`com.bilibili.ship.theseus.united.widget`），
     * 读 `getSelectedTab().getText()` 判断。
     */
    private fun updateVisibility() {
        val act = hostAct ?: return
        val b = button ?: return
        val show = isCommentTab(act)
        b.visibility = if (show) View.VISIBLE else View.GONE
        Logger.i(TAG, "emote float: visibility=" + (if (show) "VISIBLE" else "GONE"))
    }

    private fun isCommentTab(act: Activity): Boolean {
        val cn = act.javaClass.name
        // 私信类页面总是显示（没有「简介/评论」之分）
        if (cn.contains("Conversation", true) ||
            cn.contains("Contact", true) ||
            cn.contains("Communication", true)
        ) {
            return true
        }
        // ★ 全屏播放时不显示（用户：正常视频全屏了按钮还在）
        if (isFullscreen(act)) return false
        // ★ 竖屏视频（StoryVideoActivity）：评论区入口优先 —— `M8` 真机不触发，
        //   `story_comment` View 也判断不到（PopupWindow 不在 decorView 树里），
        //   所以**总是显示**（播放页也显示，按钮可拖动）。
        if (cn.contains("StoryVideoActivity", true)) {
            return true
        }
        // 详情页：默认显示（9.21 的 tab 是 Compose，View 树里拿不到，
        //   `CommentFeedListFragment#onResume` 真机也不触发 ⇒ 无法精确区分简介/评论）
        return commentVisible
    }

    /** 是否处于全屏（正常视频全屏播放时按钮要消失）。 */
    private fun isFullscreen(act: Activity): Boolean {
        // ★ 2026-12-08：B 站全屏**不设** FLAG_FULLSCREEN / SYSTEM_UI_FLAG_FULLSCREEN
        //   （真机实测两个都读不到），全屏时最可靠的特征是**横屏**。
        val orientation = runCatching {
            act.resources.configuration.orientation
        }.getOrDefault(android.content.res.Configuration.ORIENTATION_PORTRAIT)
        if (orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
            return true
        }
        val flags = runCatching { act.window?.attributes?.flags }.getOrNull() ?: 0
        if ((flags and android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN) != 0) {
            return true
        }
        val v = runCatching { act.window?.decorView?.systemUiVisibility }.getOrNull() ?: 0
        val immersive = android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
            android.view.View.SYSTEM_UI_FLAG_IMMERSIVE or
            android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        return (v and immersive) != 0
    }

    /** 竖屏视频的评论区是否在显示。 */
    private fun isStoryCommentShown(act: Activity): Boolean {
        val root = act.window?.decorView ?: return false
        for (name in listOf("story_comment", "story_landscape_comment")) {
            val id = runCatching {
                act.resources.getIdentifier(name, "id", act.packageName)
            }.getOrDefault(0)
            if (id == 0) continue
            val v = runCatching { root.findViewById<View>(id) }.getOrNull() ?: continue
            if (v.isShown) return true
        }
        return false
    }

    /**
     * 是否是需要挂按钮的界面。
     *
     * ★ 这里**不查** `roam.on.emoji` —— `onWindowFocusChanged` 可能早于 `Prefs.init`，
     *   查到 false 会导致按钮永远不出现。开关改在**点击时**查。
     */
    private fun isTarget(act: Activity): Boolean {
        val cn = act.javaClass.name
        return TARGETS.any { cn.contains(it, ignoreCase = true) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attach(act: Activity) {
        // ★ 2026-12-08：**改用系统悬浮窗**（`TYPE_APPLICATION_OVERLAY`）。
        //   原因：竖屏视频的评论区是 PopupWindow，`decorView.addView` 的按钮会被压在下面。
        //   B 站已授予 `SYSTEM_ALERT_WINDOW`（appops allow），悬浮窗层级在所有应用窗口之上。
        val canOverlay = runCatching {
            android.provider.Settings.canDrawOverlays(act)
        }.getOrDefault(false)
        if (!canOverlay) {
            Logger.w(TAG, "emote float: no overlay permission")
            return
        }
        if (button != null) return
        val wm = runCatching {
            act.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager
        }.getOrNull() ?: return
        val dm = act.resources.displayMetrics
        val size = (44 * dm.density).toInt()
        // ★ 2026-12-09 用户：「按钮样式要和菜单样式一样，不然怎么做到一体」——
        //   按钮底色改成**菜单同一个深色**（`0xF21C1C1E`）+ 同样的圆角风格，
        //   笑脸用主题色（`UiTheme.accent()`），和菜单里的强调色一致。
        val tv: View = object : View(act) {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: android.graphics.Canvas) {
                val cx = width / 2f
                val cy = height / 2f
                val r = width / 2f
                paint.style = android.graphics.Paint.Style.FILL
                paint.color = com.bilipnp.app.ui.nativeui.UiTheme.accent()
                val eyeR = r * 0.085f
                canvas.drawCircle(cx - r * 0.30f, cy - r * 0.16f, eyeR, paint)
                canvas.drawCircle(cx + r * 0.30f, cy - r * 0.16f, eyeR, paint)
                paint.style = android.graphics.Paint.Style.STROKE
                paint.strokeWidth = r * 0.085f
                paint.strokeCap = android.graphics.Paint.Cap.ROUND
                val rect = android.graphics.RectF(
                    cx - r * 0.40f, cy - r * 0.06f, cx + r * 0.40f, cy + r * 0.52f,
                )
                canvas.drawArc(rect, 22f, 136f, false, paint)
            }
        }.apply {
            isClickable = true
            isFocusable = true
            background = GradientDrawable().apply {
                setColor(0xF21C1C1E.toInt())
                cornerRadius = size * 0.30f
            }
        }
        val type = if (android.os.Build.VERSION.SDK_INT >= 26) {
            android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            android.view.WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = android.view.WindowManager.LayoutParams(
            size,
            size,
            type,
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (posX >= 0) posX else dm.widthPixels - size - (10 * dm.density).toInt()
            y = if (posY >= 0) posY else dm.heightPixels / 2 - size / 2
        }
        var downX = 0f
        var downY = 0f
        var moved = false
        tv.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (Math.abs(dx) > 8 || Math.abs(dy) > 8) moved = true
                    if (moved) {
                        params.x = (params.x + dx).toInt()
                            .coerceIn(0, (dm.widthPixels - size).coerceAtLeast(0))
                        params.y = (params.y + dy).toInt()
                            .coerceIn(0, (dm.heightPixels - size).coerceAtLeast(0))
                        posX = params.x
                        posY = params.y
                        runCatching { wm.updateViewLayout(v, params) }
                        downX = ev.rawX
                        downY = ev.rawY
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        val on = runCatching { Prefs.bool("roam.on.emoji") }
                            .getOrDefault(false)
                        if (on) {
                            // ★ 用按钮的真实屏幕坐标（`params.x/y` 与渲染位置不一致）
                            LocalEmotePanel.toggle(
                                act.window?.decorView ?: v,
                                if (screenX >= 0) screenX else (windowParams?.x ?: -1),
                                if (screenY >= 0) screenY else (windowParams?.y ?: -1),
                                size,
                                act,
                            )
                        } else {
                            android.widget.Toast.makeText(
                                act,
                                "请先在「我的主题 → 表情」里启用表情",
                                android.widget.Toast.LENGTH_SHORT,
                            ).show()
                        }
                    } else {
                        // ★ 2026-12-08 用户：「悬浮图标要加自动贴边」——
                        //   松手后吸附到最近的左右边缘。
                        val edge = (4 * dm.density).toInt()
                        val targetX = if (params.x + size / 2 < dm.widthPixels / 2) {
                            edge
                        } else {
                            (dm.widthPixels - size - edge).coerceAtLeast(edge)
                        }
                        params.x = targetX
                        posX = targetX
                        runCatching { wm.updateViewLayout(v, params) }
                    }
                    true
                }
                else -> false
            }
        }
        runCatching { wm.addView(tv, params) }
            .onFailure {
                Logger.w(TAG, "emote float: addView failed " + it.javaClass.simpleName)
                return
            }
        windowManager = wm
        windowParams = params
        button = tv
        hostAct = act
        updateVisibility()
        // ★ 2026-12-09：`params.x/y` 和实际渲染位置不一致（模块的
        //   「调整显示大小」会改 `displayMetrics`，`dm.heightPixels` 是虚拟值）。
        //   按钮挂上后读一次**真实屏幕坐标**，面板定位用这个。
        tv.post {
            val loc = IntArray(2)
            runCatching { tv.getLocationOnScreen(loc) }
            if (loc[0] != 0 || loc[1] != 0) {
                screenX = loc[0]
                screenY = loc[1]
                Logger.i(TAG, "emote float: screen pos=" + screenX + "," + screenY)
            }
        }
        Logger.i(TAG, "emote float: attached on " + act.javaClass.simpleName)
    }

    private fun detach() {
        val b = button ?: return
        // ★ 悬浮窗用 WindowManager 移除（不是父容器 removeView）
        runCatching { windowManager?.removeView(b) }
        button = null
        windowManager = null
        windowParams = null
        // ★ 2026-12-09 用户：「弹出菜单时返回，其他界面后菜单还在」——
        //   面板也是独立悬浮窗，切界面时必须一起收掉。
        runCatching { LocalEmotePanel.dismiss() }
    }
}
