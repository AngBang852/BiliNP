package com.bilipnp.app.feature.roam

import android.content.Context
import android.view.HapticFeedbackConstants
import android.view.View
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * 「图片长按保存」（批次7 E 区第 6 项，上游键 `save_comment_image` / 清单行 247）。
 *
 * ## 上游语义（逐行核对哔哩漫游源码）
 * `F2.java` 构造读资源 id 名 `image_view`；`b()` 在开关开时钩 `V0.a()` 的
 * `onViewCreated(View, Bundle)`（after）；`Q0.java` case 1 从 `getArguments()` 取
 * `Bundle.getParcelable("image_item")` 反射拿图片 URL，再由 `hl.java` case0 给 WebView
 * 注入 `addJavascriptInterface(il.c, "hooker")` 与 `onPageFinished`（`Fe(20)`）。
 * ⇒ 上游做的是「H5 图片预览页长按 → 存相册」。
 *
 * ## 7.4.0 等价重建（本文件的核心决策）
 * 上游两个指纹在 7.4.0 都不成立（`image_view` 的 byte 命中其实是深链串
 * `bilibili://image_viewer/media_viewer`，假阳性；评论/笔记图片预览已改走宿主**原生**查看器）。
 * 因此改钩宿主原生查看器，并且**复用宿主自己的保存实现**，不自己写 MediaStore：
 *
 * - site32：`com.bilibili.lib.imageviewer.fragment.ImageFragment#onViewCreated(View, Bundle)`
 *   （7.4.0 smali 3676 行；与上游「钩 onViewCreated」同一姿势）。
 *   proceed 之后：读 `ImageFragment.b`（`PinchImageView`）→ 若该视图的私有字段
 *   `k:View.OnLongClickListener` **为空**（7.4.0 通用查看器长按目前确实是空操作，
 *   smali3 的 imageviewer 包内 0 个 `setOnLongClickListener` 调用点），才装上我们的
 *   `OnLongClickListener`；**非空就原样放走**（动态/画集查看器
 *   `...following.lightBrowser.painting.ImageViewerFragment` 与
 *   `...followinglist.page.browser.painting.ImageViewerFragment` 自己占着长按弹宿主图片菜单
 *   —— `painting.helper.a` 的 `qr_code`/`save_image`/`image_edit`，我们不抢）。
 * - 点击时保存路径优先级：`ImageFragment.Os()`（protected，2592 行；含
 *   `PermissionsChecker.grantPermission(…, STORAGE_PERMISSIONS, 0x10, …)` 与失败 toast）
 *   → 失败降级 `ImageExtentionKt.A0(Context, String)`（45 行起 = `saveImage`：
 *   ProgressDialog + `BiliImageLoader` 下载 + MediaStore 落盘 + toast）。
 *   两条都不可用 → 返回 false（不消费事件，把决定权还给宿主）。
 *
 * ## 诚实边界
 * - H5/uimodule 查看器（`com.bilibili.lib.fasthybrid.uimodule.imageviewer.*`）未覆盖：
 *   它的 `PinchImageView` 同样有 `k` 字段但宿主未接线，且无法稳定拿到 `ImageItem`。
 * - 只治理通用查看器；**不改变**任何宿主既有长按菜单行为（[ImageSavePolicy.route] 的
 *   `hostLongPressOwned` 一票否决）。
 * - 未做真机 logcat 验证（与批次7 其余项同一状态）。
 */
internal object ImageSaveFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    /** 站点号：site26=JsonHookFeature、27..29=CopyGuardFeature、30..31=LinkOpenFeature。 */
    internal const val SITE = 32

    internal const val SIG = "roam.save_image(ImageFragment.onViewCreated)"

    /** 开关（默认关，BLOCKER-3：装上即无行为变化）。 */
    internal fun saveImageOn(): Boolean = Prefs.bool(Prefs.K_ROAM_SAVE_IMAGE)

    /**
     * 「这个视图上的长按是我们装的」自持表（弱键，F3 修正）——
     * 不再靠宿主私有字段名（`k` / `n`）反推，避免换查看器就失效。
     */
    private val armedViews = WeakHashMap<View, SaveLongClickListener>()

    // ------------------------------------------------------------------ 安装

    fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!RoamFeature.enabled() || !saveImageOn()) {
            register(
                // F14 语义统一：开关关闭 = 锚点**已知**（resolved=true）但没有武装（armed=false），
                // 与「类/方法找不到（resolved=false）」区分开，report() 才读得出真话。
                resolved = true, armed = false,
                reason = "roam master/feature off or roam.save_image off (gate)",
            )
            return
        }
        val host = runCatching { Class.forName(ImageSavePolicy.HOST_FRAGMENT, false, cl) }.getOrNull()
        val method = host?.let {
            CompatReflect.findMethod(it, ImageSavePolicy.HOST_FRAGMENT_DIRECTIVE, 2)
        }
        if (method == null) {
            register(
                resolved = false, armed = false,
                reason = "host ${ImageSavePolicy.HOST_FRAGMENT}#onViewCreated(View,Bundle) not resolvable",
            )
            return
        }
        val armed = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val fragment = chain.thisObject
                    val root = chain.args.getOrNull(0) as? View
                    val result = chain.proceed()
                    // 视图树建好之后再装监听器；开关是热读的，关掉即刻回到 PASS。
                    if (saveImageOn()) {
                        runCatching { arm(fragment, root) }.onFailure {
                            Logger.w(
                                "roam",
                                "save_image arm failed: ${it.javaClass.simpleName}: ${it.message}",
                            )
                        }
                    }
                    result
                }
            true
        }.getOrElse {
            Logger.w("roam", "save_image hook failed: ${it.javaClass.simpleName}: ${it.message}")
            false
        }
        register(
            resolved = true, armed = armed,
            reason = if (armed) {
                "long-press → host save (${ImageSavePolicy.HOST_SAVE_METHOD} / ${ImageSavePolicy.HOST_SAVE_HELPER_METHOD})"
            } else {
                "hook() rejected by framework"
            },
        )
        Logger.i("roam", "save_image state on=${saveImageOn()}")
        Logger.i("roam", HookRegistry.report())
    }

    private fun register(resolved: Boolean, armed: Boolean, reason: String) =
        HookRegistry.register(F, SITE, SIG, resolved, armed, reason)

    // ------------------------------------------------------------------ 装监听器

    /** 找到当前图片视图并（仅在宿主未占用长按时）装上我们的长按。 */
    private fun arm(fragment: Any?, root: View?) {
        if (fragment == null) return
        val view = resolveImageView(fragment, root) ?: run {
            Logger.d("roam", "save_image no image view on ${fragment.javaClass.simpleName}")
            return
        }
        val existing = longClickListenerOf(view)
        val mine = armedViews[view]
        if (existing != null && existing === mine) {
            // F17：是我们自己装的，但宿主持有的 fragment 已经被回收（页被销毁/复用）→ 重装一次。
            if (mine.isAlive()) return
            Logger.d("roam", "save_image re-arming (stale fragment on ${view.javaClass.simpleName})")
        } else if (ImageSavePolicy.hostLongPressOwned(existing)) {
            // 动态/画集查看器：宿主自己的长按菜单（含「保存图片」）优先，原样保留。
            Logger.d("roam", "save_image host long-press kept on ${view.javaClass.simpleName}")
            return
        }
        val listener = SaveLongClickListener(WeakReference(fragment))
        runCatching { view.setOnLongClickListener(listener) }
            .onSuccess {
                // 自持表（弱键）：F3 修正 —— 识别「这个长按是我们的」不再依赖宿主字段名 k/n。
                armedViews[view] = listener
                Logger.i("roam", "save_image armed on ${fragment.javaClass.simpleName}")
            }
            .onFailure {
                Logger.w("roam", "save_image setOnLongClickListener failed: ${it.javaClass.simpleName}")
            }
    }

    /** `ImageFragment.b` 优先；退化路径 = 在视图树里找 `*PinchImageView`。 */
    private fun resolveImageView(fragment: Any, root: View?): View? {
        (CompatReflect.getField(fragment, ImageSavePolicy.HOST_VIEW_FIELD) as? View)?.let { return it }
        return root?.let { findPinchImageView(it, 0) }
    }

    private fun findPinchImageView(view: View, depth: Int): View? {
        if (view.javaClass.name.endsWith("PinchImageView")) return view
        if (depth >= MAX_TREE_DEPTH) return null
        val group = view as? android.view.ViewGroup ?: return null
        for (i in 0 until group.childCount) {
            findPinchImageView(group.getChildAt(i), depth + 1)?.let { return it }
        }
        return null
    }

    /**
     * 读宿主图片视图里存的长按监听器（字段名白名单 [ImageSavePolicy.HOST_LISTENER_FIELDS]，
     * 沿继承链找）。
     *
     * 宿主自 7.4.0 起把长按监听器存在私有字段里（`PinchImageView.k` / `PinchBiliImageView.n`）；
     * 读不到 = null = 视为空闲（`PinchImageView$c.onLongPress` 的行为就是为空则什么都不做）。
     */
    private fun longClickListenerOf(view: View): View.OnLongClickListener? {
        var c: Class<*>? = view.javaClass
        while (c != null && c != View::class.java) {
            for (f in c.declaredFields) {
                if (f.name !in ImageSavePolicy.HOST_LISTENER_FIELDS) continue
                if (!View.OnLongClickListener::class.java.isAssignableFrom(f.type)) continue
                f.isAccessible = true
                return runCatching { f.get(view) as? View.OnLongClickListener }.getOrNull()
            }
            c = c.superclass
        }
        return null
    }

    // ------------------------------------------------------------------ 点击 → 保存

    private class SaveLongClickListener(private val fragmentRef: WeakReference<Any>) :
        View.OnLongClickListener {

        /** 宿主持有的 fragment 是否还活着（F17：进程内被回收的长按监听器要能被重装）。 */
        fun isAlive(): Boolean = fragmentRef.get() != null

        override fun onLongClick(v: View): Boolean {
            // 宿主后来换过监听器（例如动态查看器在 super 之后装了自己的菜单）→ 让位。
            if (longClickListenerOf(v) !== this) return false
            val fragment = fragmentRef.get() ?: return false
            val url = itemUrl(fragment)
            val route = ImageSavePolicy.route(
                enabled = saveImageOn(),
                // 走到这里说明长按仍由我们持有（上一行已校验），宿主此刻没有占着长按。
                hostLongPressOwned = false,
                url = url,
                fragmentSaveAvailable = hasSaveMethod(fragment),
            )
            if (route == ImageSaveRoute.PASS) return false
            runCatching { v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
            Logger.d("roam", "save_image ${ImageSavePolicy.describe(route, url)}")
            return when (route) {
                ImageSaveRoute.FRAGMENT_SAVE -> invokeSave(fragment) || invokeHelper(v, url)
                ImageSaveRoute.HELPER_SAVE -> invokeHelper(v, url)
                ImageSaveRoute.PASS -> false
            }
        }
    }

    /** `ImageFragment.Os()`：`protected void`，无参。 */
    private fun hasSaveMethod(fragment: Any): Boolean {
        val m = CompatReflect.findMethod(fragment.javaClass, ImageSavePolicy.HOST_SAVE_METHOD, 0)
        return m != null && m.returnType == Void.TYPE
    }

    /** 调宿主 `Os()`（自带存储权限申请与失败提示）。必须在主线程（长按回调就是主线程）。 */
    private fun invokeSave(fragment: Any): Boolean {
        val ok = CompatReflect.invokeVoid(fragment, ImageSavePolicy.HOST_SAVE_METHOD)
        if (!ok) Logger.w("roam", "save_image host ${ImageSavePolicy.HOST_SAVE_METHOD}() failed")
        return ok
    }

    /** 降级：`ImageExtentionKt.A0(Context, String)`（下载 + MediaStore + toast）。 */
    private fun invokeHelper(v: View, url: String?): Boolean {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return false
        val ctx: Context = v.context
        val helper = runCatching {
            Class.forName(ImageSavePolicy.HOST_SAVE_HELPER, false, ctx.javaClass.classLoader)
        }.getOrNull() ?: return false
        val m = runCatching {
            helper.getDeclaredMethod(
                ImageSavePolicy.HOST_SAVE_HELPER_METHOD,
                Context::class.java,
                String::class.java,
            )
        }.getOrNull() ?: return false
        return runCatching {
            m.isAccessible = true
            m.invoke(null, ctx, raw)
            true
        }.getOrElse {
            Logger.w("roam", "save_image helper failed: ${it.javaClass.simpleName}: ${it.message}")
            false
        }
    }

    /** 当前 `ImageItem` 的主图 URL：字段 `d` → `j()` → `h()`（F2 修正，去掉无差别扫描）。 */
    private fun itemUrl(fragment: Any): String? {
        val item = CompatReflect.getField(fragment, ImageSavePolicy.HOST_ITEM_FIELD) ?: return null
        if (!item.javaClass.name.contains("ImageItem")) return null
        // 1) 直接读字段（最稳：不依赖 getter 名）
        val byField = CompatReflect.getField(item, ImageSavePolicy.HOST_ITEM_URL_FIELD) as? String
        if (ImageSavePolicy.isSaveableUrl(byField)) return byField
        // 2) 退回 getter 名（j 读主图字段 d、h 读缩略图字段 e；旧版本是 a）
        for (name in ImageSavePolicy.ITEM_URL_METHODS) {
            val candidate = CompatReflect.callMethod(item, name) as? String
            if (ImageSavePolicy.isSaveableUrl(candidate)) return candidate
        }
        return null
    }

    /** 视图树查找深度上限（只为兜底路径，正常走 `ImageFragment.b` 字段）。 */
    private const val MAX_TREE_DEPTH = 12
}
