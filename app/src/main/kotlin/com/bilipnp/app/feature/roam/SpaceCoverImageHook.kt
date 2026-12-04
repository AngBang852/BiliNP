package com.bilipnp.app.feature.roam

import android.view.View
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field

/**
 * **空间头图替换**（2026-11-13 第六版 —— 锚点定死在 `SpaceHeaderFragment2#qv(BiliSpace)`）。
 *
 * ## 锚点（反编译实证，`_scratch/pendant/spacehdr2/`）
 *
 * ```java
 * // SpaceHeaderFragment2.java:3457
 * public void qv(BiliSpace biliSpace) {
 *     ...
 *     String bgHeader = ...;                       // 头图地址（来自 BiliSpaceHeader.imageUrl / night）
 *     ...
 *     if (!ObjectUtils.equals(this.f21080q.getTag(), bgHeader)) {
 *         this.f21080q.setTag(bgHeader);
 *         BiliImageLoader.INSTANCE.with(this.f21080q.getContext())
 *             .url(bgHeader).overrideWidth(0).overrideHeight(0)
 *             .imageLoadingListener(new s()).into(this.f21080q);
 *     }
 * }
 * ```
 *
 * - `qv(BiliSpace)` = 空间头信息渲染入口（首屏 + 每次刷新都走）
 * - `f21080q` = `ScalableImageView2`（头图 View）
 * - 头图地址直接取自 `BiliSpaceHeader.imageUrl`
 *
 * ## 做法
 *
 * hook `qv(BiliSpace)`：**在方法执行前**把入参模型里 `header.imageUrl / nightImageUrl`
 * 改成 `file://…/space/space_bg.img`，方法内部自然就用本地图。
 * 只动这两个字段，头像 / 挂件 / 封面一概不碰（不再有 builder 复用的坑）。
 *
 * 前面五条路（moss JSON / fastjson parseObject / BiliApiDataCallback / ImageRequestBuilder
 * 的 url 与 into / su 回调）全部实测无效，原因就是头图只从 `qv()` 里这一处出图。
 */
internal object SpaceCoverImageHook {

    private const val TAG = "roam"
    private const val FEATURE = "roam.space_cover_img"
    private const val SITE = 152
    private const val SIG = "roam.space_cover(SpaceHeaderFragment2#qv)"

    private const val FRAGMENT = "com.bilibili.app.authorspace.ui.SpaceHeaderFragment2"
    private const val SPACE_MODEL = "com.bilibili.app.authorspace.api.BiliSpace"

    @Volatile
    private var headerField: Field? = null

    @Volatile
    private var imgField: Field? = null

    @Volatile
    private var nightField: Field? = null

    @Volatile
    private var garbField: Field? = null

    @Volatile
    private var largeField: Field? = null

    /** Fragment 里的字段：`v` 头图大图 URL、`j` 装扮名、`k` 编号、`m` 名称整块容器。 */
    @Volatile
    private var vField: Field? = null

    @Volatile
    private var nameField: Field? = null

    @Volatile
    private var numberField: Field? = null

    @Volatile
    private var nameBoxField: Field? = null

    /**
     * `SpaceHeaderFragment2#Nu()` —— 宿主自己的「恢复普通装扮按钮」方法：
     * 隐藏粉丝名称块（`m`/`l`）并把「更换装扮」按钮的 layout/背景换回普通样式
     * （`authorspace.l.s0`）。关掉粉丝名称编号时直接调它，按钮就跟普通头图一致了。
     */
    @Volatile
    private var nuMethod: java.lang.reflect.Method? = null

    /** `h()` 调用计数（前 12 次打诊断日志）。 */
    @Volatile
    private var probe = 0

    /** Behavior 手势诊断计数。 */
    @Volatile
    private var touchProbe = 0

    /** CoordinatorLayout 分发诊断计数。 */
    @Volatile
    private var coordProbe = 0

    /** 下拉拦截用：按下时的 rawY 与「本次手势已交给 Behavior」标记。 */
    @Volatile
    private var downRawY = 0f

    @Volatile
    private var pullLocked = false

    /** 本次手势的最大下拉距离。 */
    @Volatile
    private var maxPullDy = 0f

    /**
     * 头图 View（`SpaceHeaderFragment2` 字段 `q`），下拉过阈值时用它触发全屏预览。
     *
     * ★★ 2026-12-04：与下面的 Fragment 一样改成弱引用 —— View 的 Context 链同样通到 Activity。
     */
    @Volatile
    private var headerViewRef: java.lang.ref.WeakReference<android.view.View>? = null

    /**
     * 空间页 Fragment 与它的 `BiliSpaceHeader`（下拉过阈值 → 调 `uu()` 打开全屏）。
     *
     * ★★ 2026-12-04 修（审核 P1-36）：原来是 `var fragmentRef: Any?` —— **强引用**。
     * 本类是 `object`（静态存活），字段一旦赋值就永远指向那个 Fragment，
     * 而 Fragment 持有 Activity ⇒ 用户进出空间页 N 次，N 个页面（含整棵 View 树）都回收不掉。
     * `spaceHeaderRef` 同理（header View 的 Context 链同样通到 Activity）。
     * 现在两个都改成弱引用。
     */
    @Volatile
    private var fragmentRef: java.lang.ref.WeakReference<Any>? = null

    @Volatile
    private var spaceHeaderRef: java.lang.ref.WeakReference<Any>? = null

    /**
     * 打开「下拉全屏」页（`AuthorSpaceFansWallDropDownActivity`）。
     *
     * 反编译实证：点击头图走 `SpaceHeaderFragment2#uu(header, …, view)`，
     * 其中 `garb != null && !isEmpty(v)` 时调
     * `AuthorSpaceFansWallDropDownActivity.Z9(activity, mid, v, …)` —— 那个 Activity
     * 名字里就是 **DropDown**，即官方"下拉全屏"页。
     *
     * 这里直接反射调 `uu()`（参数用空串，fansLabel/Number 用不上），
     * 比 `performClick()` 可靠（后者没触发，见 §9.11）。
     */
    private fun openFullScreen() {
        val fr = fragmentRef?.get()
        val hd = spaceHeaderRef?.get()
        val hv = headerViewRef?.get()
        Logger.i(
            TAG,
            "space_cover_img: open fr=" + (fr != null) + " hd=" + (hd != null) + " hv=" + (hv != null),
        )
        if (fr == null || hd == null || hv == null) {
            // 拿不到引用就退化成"点头图"
            hv?.post { runCatching { hv.performClick() } }
            return
        }
        val m = runCatching {
            fr.javaClass.methods.firstOrNull { it.name == "uu" && it.parameterCount == 6 }
        }.getOrNull()
        if (m == null) {
            Logger.w(TAG, "space_cover_img: uu() not found")
            return
        }
        runCatching { m.invoke(fr, hd, "", "", "", "", hv) }
            .onSuccess { Logger.i(TAG, "space_cover_img: full screen opened") }
            .onFailure { Logger.w(TAG, "space_cover_img: open failed " + it.javaClass.simpleName) }
    }

    /** 触发全屏预览的下拉阈值（px）。 */
    private val FULL_SCREEN_DP = 150f

    /** 2026-11-13 新增三项功能的配置键（都在 roam. 前缀下，Prefs 白名单自动放行）。 */
    const val K_PULL = "roam.space_cover_pull_on"
    const val K_NAME_OFF = "roam.space_cover_name_off"
    const val K_NAME_CUSTOM = "roam.space_cover_name_custom"
    const val K_NAME = "roam.space_cover_name"
    const val K_NUMBER = "roam.space_cover_number"

    /**
     * **最近一次应用的头图名称**（2026-11-13 用户：「怎么应用换图片都是一个名字」）。
     *
     * 原来名称只从 `roam.list.space_bg` 的第一条取，而从列表里点「应用」时那条记录
     * 早就在列表里了（`rememberCat` 遇到同 URL 直接 return），列表顺序不变 ⇒
     * 第一条永远是同一张图 ⇒ 名字永远一样。现在应用时把名字单独记在这里。
     */
    const val K_APPLIED_NAME = "roam.space_bg_name"

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val pullHook = installPullHook(xp, cl)
        val probeHook = installBehaviorProbe(xp, cl)
        val cls = runCatching { Class.forName(FRAGMENT, false, cl) }.getOrNull()
        val model = runCatching { Class.forName(SPACE_MODEL, false, cl) }.getOrNull()
        if (cls == null || model == null) {
            HookRegistry.register(FEATURE, SITE, SIG, false, false, "class not found")
            Logger.w(TAG, "space_cover_img: class not found")
            return
        }
        // 解析模型字段：BiliSpace.header -> BiliSpaceHeader.imageUrl / nightImageUrl
        headerField = runCatching {
            model.getField("header").also { it.isAccessible = true }
        }.getOrNull()
        val headerCls = runCatching {
            Class.forName("com.bilibili.app.authorspace.api.BiliSpaceHeader", false, cl)
        }.getOrNull()
        imgField = runCatching {
            headerCls?.getField("imageUrl")?.also { it.isAccessible = true }
        }.getOrNull()
        nightField = runCatching {
            headerCls?.getField("nightImageUrl")?.also { it.isAccessible = true }
        }.getOrNull()
        // Fragment 侧字段（反编译名 = 单字母源名）：v 头图大图、j 装扮名、k 编号、m 名称容器
        vField = runCatching { cls.getDeclaredField("v").apply { isAccessible = true } }.getOrNull()
        nameField = runCatching { cls.getDeclaredField("j").apply { isAccessible = true } }.getOrNull()
        numberField = runCatching { cls.getDeclaredField("k").apply { isAccessible = true } }.getOrNull()
        nameBoxField = runCatching { cls.getDeclaredField("m").apply { isAccessible = true } }.getOrNull()
        nuMethod = runCatching { cls.getMethod("Nu") }.getOrNull()

        val m = runCatching {
            cls.declaredMethods.firstOrNull {
                it.name == "qv" && it.parameterCount == 1 && it.parameterTypes[0] == model
            }?.also { runCatching { it.isAccessible = true } }
        }.getOrNull()
        if (m == null) {
            HookRegistry.register(FEATURE, SITE, SIG, false, false, "method not found: qv(BiliSpace)")
            Logger.w(TAG, "space_cover_img: qv() not found")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(FEATURE, SITE, SIG))
                .intercept { chain ->
                    val frag = chain.getThisObject()
                    val space = chain.getArg(0)
                    runCatching {
                        val hv = (frag?.javaClass?.getDeclaredField("q")
                            ?.apply { isAccessible = true }?.get(frag) as? android.view.View)
                        headerViewRef = hv?.let { java.lang.ref.WeakReference(it) }
                    }
                    fragmentRef = java.lang.ref.WeakReference(frag)
                    spaceHeaderRef = runCatching { headerField?.get(space) }
                        .getOrNull()?.let { java.lang.ref.WeakReference(it) }
                    if (SpaceCoverOverride.enabled()) {
                        runCatching { rewrite(space) }
                            .onFailure { Logger.w(TAG, "space_cover_img: rewrite failed " + it.javaClass.simpleName) }
                    }
                    // garb 必须在 proceed 前塞好：qv 内部按 `header.garb != null` 决定
                    // 是否显示「更换头图装扮」入口。`v`（全屏大图 URL）要在 proceed 后再设 ——
                    // qv 内部会 `this.v = garb.largeImage` 覆盖掉前面的赋值。
                    // ★ 2026-11-13 顺序调整（用户：「更换头图装扮按钮不是默认头图模式下的图标」）：
                    //   garb **不能**在 proceed 前注入 —— qv() 会按 `garb != null` 走粉丝分支，
                    //   把按钮换成粉丝样式、还带出一块空名称。现在 proceed 前只改头图 URL，
                    //   让 qv() 走普通分支（按钮/名称块都是普通样式），proceed 之后再注入
                    //   garb 与 v（只为下拉判定服务），最后再 Nu() 兜一次。
                    // ★★ 复用粉丝装扮的显示：**必须在 qv() 之前**把 garb 准备好，
//    qv() 里 `if (garb != null)` 那一整段才会执行 —— 名称块可见、编号设字体、
//    「换装扮」按钮切粉丝样式、`l` 显示等等，全是宿主自己的代码，等于"完全和粉丝装扮一样"。
                    //    （proceed 之后再注入的话，qv() 已经走了 else 的 Nu()，名称块是隐藏的。）
                    runCatching { prepareGarb(space) }
                    val ret = chain.proceed()
                    if (Prefs.bool(K_PULL)) {
                        val injected = true
                        runCatching { enablePull(frag, space) }
                            .onFailure { Logger.w(TAG, "space_cover_img: pull failed " + it.javaClass.simpleName) }
                        // 直接把这个 helper 的 canPullDown 置 true（`z(true)` → 字段 f20596k），
                        // 让 SpaceAnimationHelper#o()/h() 与 Behavior 的判定一起放行。
                        runCatching { forcePullFlag(frag) }
                            .onFailure { Logger.w(TAG, "space_cover_img: flag failed " + it.javaClass.simpleName) }
                        runCatching { bindHelper(frag) }
                            .onFailure { Logger.w(TAG, "space_cover_img: bind failed " + it.javaClass.simpleName) }
                        if (injected && !Prefs.bool(K_NAME_CUSTOM) && Prefs.bool(K_NAME_OFF)) {
                            runCatching { nuMethod?.invoke(frag) }
                                .onSuccess { Logger.i(TAG, "space_cover_img: Nu restored") }
                        }
                    }
                    runCatching { applyNameAndNumber(frag, space) }
                    ret
                }
        }.isSuccess
        HookRegistry.register(
            FEATURE, SITE, SIG, true, ok,
            if (ok) "armed on $FRAGMENT#qv (header=${headerField?.name ?: "-"})" else "hook() failed",
        )
        Logger.i(
            TAG,
            "space_cover_img: armed=" + ok +
                " pull-hook=" + pullHook +
                " header=" + (headerField?.name ?: "-") +
                " img=" + (imgField?.name ?: "-"),
        )
    }

    /** 把 `BiliSpace.header.imageUrl / nightImageUrl` 换成本地文件。 */
    private fun rewrite(space: Any?) {
        if (space == null) return
        val local = SpaceCoverOverride.localUrl() ?: return
        val hf = headerField ?: return
        if (hf.declaringClass != space.javaClass) return
        val header = runCatching { hf.get(space) }.getOrNull() ?: return

        var changed = false
        for (f in listOfNotNull(imgField, nightField)) {
            val old = runCatching { f.get(header) as? String }.getOrNull()
            if (old.isNullOrBlank()) continue
            if (runCatching { f.set(header, local) }.isSuccess) changed = true
        }
        // 下拉全屏预览用的是另一张图：`header.garb.largeImage`（粉丝牌大图）。
        // 2026-11-13 用户：「下拉头图全屏显示的还是原来的」。
        if (garbField == null) {
            garbField = runCatching { header.javaClass.getField("garb")?.also { it.isAccessible = true } }
                .getOrNull()
            largeField = runCatching {
                garbField?.type?.getField("largeImage")?.also { it.isAccessible = true }
            }.getOrNull()
        }
        val garb = runCatching { garbField?.get(header) }.getOrNull()
        if (garb != null) {
            for (k in listOf("largeImage", "image", "mp4Vertical")) {
                val f = runCatching { garb.javaClass.getField(k)?.also { it.isAccessible = true } }
                    .getOrNull() ?: continue
                if (f.type != String::class.java) continue
                val old = runCatching { f.get(garb) as? String }.getOrNull()
                if (old.isNullOrBlank()) continue
                if (runCatching { f.set(garb, local) }.isSuccess) changed = true
            }
        }
        if (changed) Logger.i(TAG, "space_cover_img: header -> local")
    }

    /**
     * **功能1：普通头图也能下拉全屏**（2026-11-13 用户需求）。
     *
     * 宿主的判定是 `garb != null && !TextUtils.isEmpty(this.v)`（`v` = 头图大图 URL）。
     * 没买粉丝装扮时 `garb == null`，下拉全屏直接不可用。
     *
     * 这里：给 `header.garb` 塞一个空实例，把 Fragment 的 `v` 指向头图地址
     * （已被换成 `file://` 的那张），判定就通过了。
     */
    private fun enablePull(frag: Any?, space: Any?) {
        if (frag == null || space == null) return
        val hf = headerField ?: return
        val header = runCatching { hf.get(space) }.getOrNull() ?: return
        val url = runCatching { imgField?.get(header) as? String }.getOrNull().orEmpty()
        if (url.isNotBlank()) {
            runCatching { vField?.set(frag, url) }
            Logger.i(TAG, "space_cover_img: pull enabled")
        }
    }

    /** qv 执行前：给 `header.garb` 塞一个空实例（判定 `garb != null` 才会启用下拉/入口）。 */
    /**
     * **功能1 的真正开关**：`SpaceAnimationHelper#h()`。
     *
     * 宿主的下拉/展开行为链：
     * ```
     * AuthSpaceHeaderBehavior.canAnimation() → SpaceAnimationHelper.h()
     *   h() = j() != null && f20587b > 0 && f20588c > 0 && o()
     *   o() = f20596k   ← 由 HeaderType.canPullDown 控制（DEFAULT/VIP = false）
     * ```
     * 普通头图是 `HeaderType.DEFAULT`，`canPullDown=false` ⇒ 下拉直接被吃掉。
     * 这里在 `j()`（头图 View）存在且高度已知时，把 `h()` 强制判成 true。
     */
    /**
     * 诊断钩子：`AuthSpaceHeaderBehavior` 的 `onTouchEvent` / `onNestedPreScroll`
     * 到底有没有被调用（用户反馈「下拉拉不下来」，必须确认手势有没有到达 Behavior）。
     */
    /**
     * 诊断钩子：`AuthSpaceHeaderBehavior` 的 `onTouchEvent` / `onNestedPreScroll`
     * 到底有没有被调用（用户反馈「下拉拉不下来」，必须确认手势有没有到达 Behavior）。
     */
    private fun installCoordinatorProbe(xp: XposedInterface, cl: ClassLoader): Int {
        val cls = runCatching {
            Class.forName("androidx.coordinatorlayout.widget.CoordinatorLayout", false, cl)
        }.getOrNull() ?: return 0
        val m = runCatching {
            cls.getDeclaredMethod(
                "onInterceptTouchEvent",
                android.view.MotionEvent::class.java,
            ).also { it.isAccessible = true }
        }.getOrNull() ?: return 0
        return if (runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(FEATURE, SITE, SIG + "#coord"))
                .intercept { chain ->
                    val view = chain.getThisObject() as? android.view.View
                    val ev = chain.getArg(0) as? android.view.MotionEvent
                    val ret = chain.proceed()
                    if (!Prefs.bool(K_PULL) || view == null || ev == null) return@intercept ret
                    // 只在空间页生效
                    val spaceCtx = isSpaceContext(view)
                    if (coordProbe < 25) {
                        coordProbe += 1
                        Logger.i(
                            TAG,
                            "space_cover_img: coord action=" + ev.actionMasked +
                                " space=" + spaceCtx + " y=" + ev.rawY.toInt() +
                                " h=" + view.height + " ret=" + ret,
                        )
                    }
                    if (!spaceCtx) return@intercept ret

                    when (ev.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN -> {
                            downRawY = ev.rawY
                            pullLocked = false
                            maxPullDy = 0f
                        }
                        android.view.MotionEvent.ACTION_MOVE -> {
                            if (downRawY > 0) {
                                val dy = ev.rawY - downRawY
                                if (!pullLocked && dy > 24f) {
                                    // 只要在空间页里向下拖（>24px）就交给 Behavior ——
                                    // 不再限制"起点必须在头图区域内"（真机上用户手指常从
                                    // 头图下沿附近起手，限制太死会完全拦不到）。
                                    pullLocked = true
                                    Logger.i(TAG, "space_cover_img: pull intercepted dy=" + dy.toInt())
                                }
                                // 记录本次手势的最大下拉距离（MOVE 采样少，用累计最大值判定）
                                if (dy > maxPullDy) maxPullDy = dy
                                // 拉过阈值 → 直接打开「下拉全屏」页（等同点击头图）
                                if (pullLocked && maxPullDy > FULL_SCREEN_DP) {
                                    pullLocked = false
                                    Logger.i(TAG, "space_cover_img: pull -> full screen")
                                    openFullScreen()
                                }
                            }
                            if (pullLocked) return@intercept true
                        }
                        android.view.MotionEvent.ACTION_UP,
                        android.view.MotionEvent.ACTION_CANCEL -> {
                            downRawY = 0f
                            pullLocked = false
                        }
                    }
                    ret
                }
        }.isSuccess) 1 else 0
    }

    /** 这个 CoordinatorLayout 是不是空间页的（Context 链里含 AuthorSpaceActivity）。 */
    private fun isSpaceContext(view: android.view.View): Boolean {
        var c: android.content.Context? = view.context
        var depth = 0
        while (c != null && depth < 6) {
            if (c.javaClass.name.contains("AuthorSpaceActivity")) return true
            c = (c as? android.content.ContextWrapper)?.baseContext
            depth++
        }
        return false
    }

    private fun installBehaviorProbe(xp: XposedInterface, cl: ClassLoader): Int {
        var n = installCoordinatorProbe(xp, cl)
        val cls = runCatching {
            Class.forName("com.bilibili.app.authorspace.ui.AuthSpaceHeaderBehavior", false, cl)
        }.getOrNull() ?: return n
        for (m in runCatching { cls.declaredMethods.toList() }.getOrDefault(emptyList())) {
            if (m.name != "onTouchEvent" && m.name != "onNestedPreScroll") continue
            val ok = runCatching {
                m.isAccessible = true
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(FEATURE, SITE, SIG + "#" + m.name))
                    .intercept { chain ->
                        if (m.name == "onTouchEvent") {
                            val ev = chain.getArg(2)
                            val action = runCatching {
                                ev?.javaClass?.getMethod("getAction")?.invoke(ev) as? Int
                            }.getOrNull() ?: -1
                            if (touchProbe++ < 20) {
                                Logger.i(TAG, "space_cover_img: behavior touch action=" + action)
                            }
                        } else if (touchProbe < 40) {
                            touchProbe += 1
                            Logger.i(TAG, "space_cover_img: behavior nestedPreScroll")
                        }
                        chain.proceed()
                    }
            }.isSuccess
            if (ok) n++
        }
        return n
    }

    private fun installPullHook(xp: XposedInterface, cl: ClassLoader): Boolean {
        val cls = runCatching {
            Class.forName("com.bilibili.app.authorspace.helpers.SpaceAnimationHelper", false, cl)
        }.getOrNull() ?: return false
        val m = runCatching {
            cls.getDeclaredMethod("h").also { it.isAccessible = true }
        }.getOrNull() ?: return false
        return runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(FEATURE, SITE, SIG + "#h"))
                .intercept { chain ->
                    val ret = chain.proceed() as? Boolean ?: false
                    if (!Prefs.bool(K_PULL)) return@intercept ret
                    val self = chain.getThisObject() ?: return@intercept ret
                    val hasView = runCatching {
                        self.javaClass.getMethod("j").invoke(self) != null
                    }.getOrDefault(false)
                    val top = runCatching {
                        (self.javaClass.getMethod("l").invoke(self) as? Int) ?: 0
                    }.getOrDefault(0)
                    if (probe++ < 12) {
                        Logger.i(
                            TAG,
                            "space_cover_img: h() ret=" + ret + " view=" + hasView + " top=" + top,
                        )
                    }
                    if (hasView && top > 0) {
                        Logger.i(TAG, "space_cover_img: pull forced")
                        true
                    } else ret
                }
        }.isSuccess
    }

    /** 把 Fragment 里那个 `SpaceAnimationHelper`（字段 `v1`）的 canPullDown 置 true。 */
    private fun forcePullFlag(frag: Any?) {
        val f = frag ?: return
        val helper = helperOf(f) ?: return
        // 1) 把 helper 的头图 View 接上（字段 `q`，宿主平时在渲染时自己调 v(view)）
        runCatching {
            val hv = f.javaClass.getDeclaredField("q").apply { isAccessible = true }.get(f)
            if (hv != null) {
                val m = helper.javaClass.declaredMethods.firstOrNull {
                    it.name == "v" && it.parameterCount == 1
                }?.also { it.isAccessible = true }
                m?.invoke(helper, hv)
            }
        }
        // 2) ★★ 照抄官方的「粉丝头图装扮」：
        //    下拉松手的回调 `SpaceHeaderFragment2$b#b(cur, full)` 里有硬条件
        //    `v1.i() == HeaderType.FAN || FAN_VIDEO` 才会跳
        //    `AuthorSpaceFansWallDropDownActivity`（官方下拉全屏页）。
        //    所以必须把 helper 的类型设成 FAN —— 之前"不改 HeaderType"是错的。
        //    20:34 那次设 FAN 后"拉不动"，是因为当时的 `h()` 强制条件与拦截都还没到位，
        //    不是因为 FAN 本身。
        var uNote = "?"
        val uOk = runCatching {
            val htCls = Class.forName(
                "com.bilibili.app.authorspace.helpers.SpaceAnimationHelper\$HeaderType",
                true,
                f.javaClass.classLoader,
            )
            val fan = htCls.enumConstants?.firstOrNull { (it as Enum<*>).name == "FAN" }
            uNote = "ht=ok fan=" + (fan != null)
            if (fan == null) return@runCatching false
            val m = helper.javaClass.methods.firstOrNull { it.name == "u" && it.parameterCount == 1 }
            uNote += " m=" + (m != null)
            if (m == null) return@runCatching false
            m.invoke(helper, fan)
            true
        }.onFailure { uNote += " err=" + it.javaClass.simpleName }.getOrDefault(false)
        if (!uOk) Logger.w(TAG, "space_cover_img: u(FAN) failed: " + uNote)
        // 3) 展开上限：`f20588c`（`y(int)`），下拉时的高度上限，设成整屏
        runCatching {
            val act = f.javaClass.getMethod("getActivity").invoke(f) as? android.content.Context
            val h = act?.resources?.displayMetrics?.heightPixels ?: 0
            if (h > 0) helper.javaClass.getMethod("y", Int::class.javaPrimitiveType).invoke(helper, h)
        }
        runCatching { helper.javaClass.getMethod("z", Boolean::class.javaPrimitiveType).invoke(helper, true) }
        // 4) `f21065b`（Fragment 字段）：官方在 `b(cur, full)` 里先判它，普通用户为 false
        //    时直接 return true（也就是永远不会跳转）—— 必须打开。
        runCatching {
            f.javaClass.getDeclaredField("b").apply { isAccessible = true }.set(f, true)
        }
        val typeName = runCatching {
            (helper.javaClass.getMethod("i").invoke(helper) as? Enum<*>)?.name ?: "?"
        }.getOrDefault("?")
        val hasView = runCatching { helper.javaClass.getMethod("j").invoke(helper) != null }
            .getOrDefault(false)
        val top = runCatching {
            (helper.javaClass.getMethod("l").invoke(helper) as? Int) ?: 0
        }.getOrDefault(0)
        Logger.i(
            TAG,
            "space_cover_img: pull flag set type=" + typeName + " view=" + hasView + " top=" + top +
                " u=" + uOk,
        )
    }

    private fun helperOf(frag: Any): Any? = runCatching {
        frag.javaClass.getDeclaredField("v1").apply { isAccessible = true }.get(frag)
    }.getOrNull()

    /**
     * **把 helper 绑到 AppBarLayout 的 Behavior 上**（2026-11-13 20:00）。
     *
     * 宿主是在 `AuthorSpaceActivity#dc(BiliSpace)` 里绑的：
     * `((AuthSpaceHeaderBehavior) lp.getBehavior()).setSpaceAnimationHelper(this.Y.qt())`。
     * 如果那条没走到，`AuthSpaceHeaderBehavior.canAnimation()` 恒 false ——
     * 前面把 `h()`/`canPullDown` 放行也没用（真机下拉一次都没调用到 h()）。
     *
     * 这里自己走一遍 Fragment 的 View 树，找到带 `AuthSpaceHeaderBehavior` 的
     * LayoutParams，把同一个 helper 绑上去（幂等，重复绑没有副作用）。
     */
    private fun bindHelper(frag: Any?): Boolean {
        val f = frag ?: return false
        val helper = helperOf(f) ?: return false
        // AppBarLayout 在 **Activity** 的布局里，不在 Fragment 的 rootView 里 ——
        // 所以从 Activity 的 decorView 往下找。
        val act = runCatching { f.javaClass.getMethod("getActivity").invoke(f) }.getOrNull()
            ?: return false
        val window = runCatching { act.javaClass.getMethod("getWindow").invoke(act) }.getOrNull()
            ?: return false
        val decor = runCatching { window.javaClass.getMethod("getDecorView").invoke(window) }
            .getOrNull() as? android.view.View ?: return false
        val queue = ArrayDeque<android.view.View>()
        queue.add(decor)
        var visited = 0
        while (queue.isNotEmpty() && visited < 1200) {
            val v = queue.removeFirst()
            visited++
            val lp = v.layoutParams
            if (lp != null) {
                val behavior = runCatching {
                    lp.javaClass.getMethod("getBehavior").invoke(lp)
                }.getOrNull()
                if (behavior != null &&
                    behavior.javaClass.name == "com.bilibili.app.authorspace.ui.AuthSpaceHeaderBehavior"
                ) {
                    runCatching {
                        behavior.javaClass
                            .getDeclaredMethod("setSpaceAnimationHelper", helper.javaClass)
                            .apply { isAccessible = true }
                            .invoke(behavior, helper)
                    }.onSuccess {
                        Logger.i(TAG, "space_cover_img: helper bound (view=" + v.javaClass.simpleName + ")")
                        return true
                    }
                }
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i))
            }
        }
        return false
    }

    /**
     * `qv()` 之前把 `header.garb` 准备成"粉丝装扮"的样子：
     *
     * - 开了「增加装扮名称编号」→ 造一个 Garb，`fansLabel/fansNumber` 用你填的值
     *   （qv() 会像真粉丝装扮那样把它显示到头图右上角、连同按钮样式一起）；
     * - 开了「关闭装扮名称编号」→ 置 null（qv() 走 `Nu()`，就是"没有粉丝装扮"的样子）；
     * - 两个都没开 → 不动。
     *
     * 这不是"自绘"：显示的每一个像素都是宿主自己的控件与逻辑。
     */
    private fun prepareGarb(space: Any?) {
        if (space == null) return
        val hf = headerField ?: return
        val gf = garbField ?: return
        val header = runCatching { hf.get(space) }.getOrNull() ?: return
        val custom = Prefs.bool(K_NAME_CUSTOM)
        val off = Prefs.bool(K_NAME_OFF)
        val pull = Prefs.bool(K_PULL)
        if (!custom && !off && !pull) return

        val existing = runCatching { gf.get(header) }.getOrNull()
        val garb = existing ?: runCatching {
            gf.type.getDeclaredConstructor().newInstance()
        }.getOrNull() ?: return

        if (off && !custom) {
            runCatching { gf.set(header, null) }
            Logger.i(TAG, "space_cover_img: garb cleared (name off)")
            return
        }
        if (custom) {
            // 名称/编号用输入框的值；**名称留空时回落到当前头图来源名**
            // （收藏集/装扮名 —— 应用头图时记在 `roam.list.space_bg` 第一条里）。
            // ★ 2026-11-13 用户：「应用头图列表的收藏集图片怎么名字还显示本地图片」——
            //   之前选本地图片时把 `roam.space_cover_name` 自动写成了「本地图片」，
            //   之后应用收藏集图也沿用了它。现在「本地图片」当作**未填写**处理，
            //   仍旧回落到记录名（收藏集那张图自己的名字）。
            val typedName = Prefs.string(K_NAME)
                .takeIf { it.isNotBlank() && it != "本地图片" }
                ?: Prefs.string(K_APPLIED_NAME)
                    .ifBlank { runCatching {
                        val arr = org.json.JSONArray(Prefs.string("roam.list.space_bg"))
                        arr.optJSONObject(0)?.optString("name").orEmpty()
                    }.getOrDefault("") }
                    .ifBlank { "装扮名称" }
            // 编号留空 → 随机生成一个并**存回配置**（否则每次进空间页都变一个数）
            val typedNumber = Prefs.string(K_NUMBER).ifBlank {
                val rnd = "NO." + (100000..999999).random()
                runCatching { Prefs.putLocal(K_NUMBER, rnd) }
                rnd
            }
            val number = typedNumber
            runCatching { garb.javaClass.getField("fansLabel").set(garb, typedName) }
            runCatching { garb.javaClass.getField("fansNumber").set(garb, number) }
        }
        if (existing == null) runCatching { gf.set(header, garb) }
        Logger.i(
            TAG,
            "space_cover_img: garb ready custom=" + custom + " off=" + off +
                " name=" + runCatching { Prefs.string(K_NAME) }.getOrDefault("") +
                " num=" + runCatching { Prefs.string(K_NUMBER) }.getOrDefault("") +
                " rec=" + runCatching {
                    val arr = org.json.JSONArray(Prefs.string("roam.list.space_bg"))
                    "n=" + arr.length() + ",first=" + (arr.optJSONObject(0)?.optString("name") ?: "-")
                }.getOrDefault("-"),
        )
    }

    private fun ensureGarb(space: Any?): Boolean {
        if (space == null) return false
        val hf = headerField ?: return false
        val gf = garbField ?: return false
        val header = runCatching { hf.get(space) }.getOrNull() ?: return false
        if (runCatching { gf.get(header) }.getOrNull() != null) return false
        val empty = runCatching { gf.type.getDeclaredConstructor().newInstance() }.getOrNull()
            ?: return false
        runCatching { gf.set(header, empty) }
        Logger.i(TAG, "space_cover_img: garb injected")
        return true
    }

    /** **功能2/3：关闭 或 自定义 装扮名称+编号**（页面 TextView + 模型里的 fansLabel/fansNumber）。 */
    private fun applyNameAndNumber(frag: Any?, space: Any?) {
        if (frag == null) return
        val off = Prefs.bool(K_NAME_OFF)
        val custom = Prefs.bool(K_NAME_CUSTOM)
        if (off || custom) {
            Logger.i(
                TAG,
                "space_cover_img: name pass off=" + off + " custom=" + custom +
                    " j=" + (nameField != null) + " k=" + (numberField != null) +
                    " box=" + (nameBoxField != null),
            )
        }
        val j = runCatching { nameField?.get(frag) }.getOrNull() as? TextView
        val k = runCatching { numberField?.get(frag) }.getOrNull() as? TextView
        val box = runCatching { nameBoxField?.get(frag) }.getOrNull() as? View

        // 全屏预览读的是模型里的 garb.fansLabel / fansNumber，必须一起改，否则
        // 页面隐藏了、下拉全屏还显示（用户实测：「下拉全屏显示的名称编号还在」）。
        val garb = runCatching {
            headerField?.let { hf ->
                val header = hf.get(space)
                garbField?.get(header)
            }
        }.getOrNull()

        if (Prefs.bool(K_NAME_OFF)) {
            // 用户：「粉丝装扮和普通装扮的更换装扮按钮不一样，去掉粉丝装扮名称编号就要
            // 换成普通更换装扮按钮」。直接调宿主的 Nu()：它把名称块隐藏、按钮 layout 与
            // 背景换回普通样式（authorspace.l.s0），和没挂粉丝装扮时完全一致。
            runCatching { nuMethod?.invoke(frag) }
            j?.visibility = View.GONE
            k?.visibility = View.GONE
            box?.visibility = View.GONE
            setGarbText(garb, "", "")
            Logger.i(TAG, "space_cover_img: name hidden")
            return
        }
        if (!Prefs.bool(K_NAME_CUSTOM)) return

        // 自定义名称编号：**显示全部交给宿主**。
        // `prepareGarb()` 已经在 qv() 之前把 `garb.fansLabel / fansNumber` 设成你填的值，
        // qv() 里那段粉丝装扮逻辑会自己把名称块显示出来（字体、位置、按钮样式都是原生的）。
        // 这里不再动 TextView、也不再自绘。
        Logger.i(TAG, "space_cover_img: name custom (by host)")
    }

    /** 自绘的「装扮名 + 编号」浮层。 */
    @Volatile
    private var overlayView: android.widget.TextView? = null

    /**
     * 在头图右上角叠一块「名称 / 编号」（自绘）。
     *
     * 为什么不用宿主那两个 TextView：普通头图下它们的容器按粉丝牌名排布，
     * 真机实测名称只露出半个字、还被「换装扮」按钮压住。
     */
    private fun attachOverlay(frag: Any?, name: String, number: String) {
        runCatching {
            val headerView = headerViewRef?.get() ?: return@runCatching
            val parent = headerView.parent as? android.view.ViewGroup ?: return@runCatching
            overlayView?.let { old -> if (old.parent === parent) parent.removeView(old) }
            val density = parent.resources.displayMetrics.density
            val tv = android.widget.TextView(parent.context).apply {
                text = name + "\n" + number
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 13f
                gravity = android.view.Gravity.END
                setShadowLayer(4f, 0f, 1f, 0xCC000000.toInt())
            }
            val lp = if (parent is android.widget.FrameLayout) {
                val statusBar = runCatching {
                    val id = parent.resources.getIdentifier(
                        "status_bar_height", "dimen", "android",
                    )
                    if (id > 0) parent.resources.getDimensionPixelSize(id) else 0
                }.getOrDefault(0)
                android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    gravity = android.view.Gravity.END or android.view.Gravity.TOP
                    topMargin = statusBar + (8 * density).toInt()
                    rightMargin = (64 * density).toInt()
                }
            } else {
                android.view.ViewGroup.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            parent.addView(tv, lp)
            overlayView = tv
            Logger.i(TAG, "space_cover_img: overlay added to " + parent.javaClass.simpleName)
        }.onFailure { Logger.w(TAG, "space_cover_img: overlay failed " + it.javaClass.simpleName) }
    }

    private fun setGarbText(garb: Any?, label: String, number: String) {        if (garb == null) return
        runCatching {
            garb.javaClass.getField("fansLabel").apply { isAccessible = true }.set(garb, label)
        }
        runCatching {
            garb.javaClass.getField("fansNumber").apply { isAccessible = true }.set(garb, number)
        }
    }
}