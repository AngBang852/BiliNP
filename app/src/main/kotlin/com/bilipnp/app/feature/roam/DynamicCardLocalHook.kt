package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.io.File

/**
 * **动态卡片的本地替换 + 皮肤编号**（2026-11-23）。
 *
 * ## 7.4.0 真实链路（dexsql 实测，classes18）
 *
 * ```
 * DecorateCard.getCardUrl()
 *   ↓  followinglist.model.j.<init>(DecorateCardOrBuilder)
 * ModuleAuthor.h1()
 *   ↓
 * UserProfile$DecorateCardBean { imageEnhance, cardUrl, fan }
 *   ↓  RecommendDecorateView.x(bean)
 * ImageRequestBuilder.url(bean.getImageEnhance()).into(BiliImageView)
 * ```
 *
 * ## 图片位置（用户 2026-11-23：「和编号重叠，应该在编号右边」）
 *
 * `RecommendDecorateView` 的 `image_decorate` 是 146dp×44dp、靠右；
 * `tv_fans_no` 在左侧（marginRight=81dp）。官方 `card.image` 是 438×132，
 * 图案本来就画在**右半边**。
 *
 * 旧本地文件如果是 360×360 / 150×150 方图，`fitCenter` 会把它放在中间，正好压住编号。
 * 所以这里统一合成 **438×132**：裁出图案 → 等比缩放到高度 ≤ 95% → **贴右边缘**。
 *
 * ## 开关恢复
 *
 * **绝不改写模型里的原始 URL**：
 * - `getImageEnhance()` 按当前开关返回 `file://…/card_fit.img` 或服务端原始 URL；
 * - `fan` 编号也只在 h1 里替换，关闭时恢复原对象。
 */
internal object DynamicCardLocalHook {

    private const val TAG = "roam"
    private const val F = "roam.dynamic_card_local"
    private const val SITE = 156
    private const val SIG = "roam.dynamic_card(DecorateCardBean.imageEnhance)"

    /** 动态卡片页「启用皮肤编号」开关。 */
    const val K_BADGE = "roam.local.card.badge"

    private const val BEAN = "com.bilibili.bplus.followingcard.api.entity.UserProfile\$DecorateCardBean"
    private const val FAN = "com.bilibili.bplus.followingcard.api.entity.UserProfile\$Fan"
    private const val MODULE_AUTHOR = "com.bilibili.bplus.followinglist.model.ModuleAuthor"

    /** 自己那条动态的 bean（弱引用；页面回收后自动消失）。 */
    private val selfBeans: MutableSet<Any> =
        java.util.Collections.synchronizedSet(
            java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>()),
        )

    /** bean → 原始 Fan 对象；关闭编号开关时恢复。 */
    private val originalFans: MutableMap<Any, Any?> =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<Any, Any?>())

    /** bean → 被临时隐藏的原始 Fan（本地图是普通卡时用，恢复不带编号样式）。 */
    private val hiddenFans: MutableMap<Any, Any?> =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<Any, Any?>())

    /** 本地卡图宽高比（>2.5 = 438×132 带编号宽卡；否则是 180×102 徽标）。 */
    @Volatile
    private var cachedAspect = 0f

    @Volatile
    private var cachedAspectPath = ""

    private fun cardAspect(): Float {
        val f = LocalGarbAssets.ensureLocalFile("card") ?: return 0f
        val path = f.absolutePath
        if (path == cachedAspectPath && cachedAspect > 0f) return cachedAspect
        return runCatching {
            val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(path, o)
            if (o.outWidth <= 0 || o.outHeight <= 0) return@runCatching 0f
            val r = o.outWidth.toFloat() / o.outHeight.toFloat()
            cachedAspect = r
            cachedAspectPath = path
            r
        }.getOrDefault(0f)
    }

    /** 普通卡（180×102）：把 fan 置空，让宿主走 60×34dp 的无编号样式。 */
    private fun hideFan(bean: Any) {
        runCatching {
            val fanField = bean.javaClass.getField("fan")
            if (!hiddenFans.containsKey(bean)) hiddenFans[bean] = fanField.get(bean)
            fanField.set(bean, null)
        }
    }

    private fun restoreHiddenFan(bean: Any) {
        val orig = hiddenFans.remove(bean) ?: return
        runCatching { bean.javaClass.getField("fan").set(bean, orig) }
    }

    /** bean → 原始 imageEnhance/cardUrl；关开关时恢复。 */
    private val originalUrls: MutableMap<Any, Pair<String?, String?>> =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<Any, Pair<String?, String?>>())

    private fun rememberOriginal(bean: Any) {
        if (originalUrls.containsKey(bean)) return
        runCatching {
            val f1 = bean.javaClass.getField("imageEnhance")
            val f2 = bean.javaClass.getField("cardUrl")
            originalUrls[bean] = (f1.get(bean) as? String) to (f2.get(bean) as? String)
        }
    }

    private fun restoreBeanUrl(bean: Any) {
        val orig = originalUrls.remove(bean) ?: return
        runCatching { bean.javaClass.getField("imageEnhance").set(bean, orig.first) }
        runCatching { bean.javaClass.getField("cardUrl").set(bean, orig.second) }
    }

    fun install(xp: XposedInterface, cl: ClassLoader) {
        var armed = 0
        // ★ 9.20.0：`com.bilibili.bplus.followinglist.model.ModuleAuthor` 整类消失，
        //   hookModuleAuthor 会以 ClassNotFoundException → false 收尾（如实 MISSED）。
        //   9.20 只剩 `DecorateCard#getCardUrl()` 这条装填路径，靠 hookBeanGetter 兜住。
        if (hookModuleAuthor(xp, cl)) armed++
        if (hookBeanGetter(xp, cl)) armed++
        HookRegistry.register(
            F, SITE, SIG, true, armed > 0,
            reason = if (armed > 0) {
                "armed=$armed (9.20: bean getter only, ModuleAuthor.h1 gone)"
            } else {
                "anchors missed (9.20: ModuleAuthor gone + bean getter missed)"
            },
        )
        Logger.i(TAG, "dynamic_card_local: armed=" + armed)
    }

    /** 1) ModuleAuthor.h1()：标记自己的 bean、应用/恢复编号、无官方卡时补 bean。 */
    private fun hookModuleAuthor(xp: XposedInterface, cl: ClassLoader): Boolean {
        return runCatching {
            val cls = Class.forName(MODULE_AUTHOR, false, cl)
            val m = cls.getMethod("h1") ?: return@runCatching false
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG + "#h1"))
                .intercept { chain ->
                    val bean = chain.proceed()
                    if (!RoamFeature.enabled()) {
                        if (bean != null) {
                            selfBeans.remove(bean)
                            restoreFan(bean)
                        }
                        return@intercept bean
                    }
                    val self = SelfUid.get(cl)
                    val mid = runCatching {
                        val o = chain.getThisObject() ?: return@runCatching null
                        o.javaClass.getMethod("p1").invoke(o).toString()
                    }.getOrNull()
                    val mine = self.isNotBlank() && mid == self
                    if (!mine) {
                        if (bean != null) selfBeans.remove(bean)
                        return@intercept bean
                    }

                    val cardOn = LocalGarbAssets.isOn("card")
                    val badgeOn = Prefs.bool(K_BADGE)

                    if (bean == null) {
                        if (!cardOn) return@intercept bean
                        val nb = runCatching {
                            Class.forName(BEAN, false, cl).getDeclaredConstructor().newInstance()
                        }.getOrNull() ?: return@intercept bean
                        // 没有官方卡：本地是宽卡 + 开编号 → 带编号样式；否则不带编号。
                        if (cardAspect() >= 2.5f && badgeOn) {
                            patchFan(nb, cl)
                        }
                        selfBeans.add(nb)
                        return@intercept nb
                    }

                    if (cardOn) selfBeans.add(bean) else selfBeans.remove(bean)
                    if (cardOn) {
                        // ★ 2026-11-23 诊断结论：h1 拿到的 bean 和渲染时 getImageEnhance()
                        //   的 bean **不是同一个实例**（getter 侧 inSet=false，ret 是另一张官方图）
                        //   ⇒ 只靠 getter 兜底永远改不到真正渲染的那份。
                        //   所以这里直接改字段，并先存下原始 URL 供关开关时恢复。
                        rememberOriginal(bean)
                        cardFileFor(bean)?.let { applyBeanUrl(bean, "file://" + it.absolutePath) }
                        // ★ 样式跟着**本地图**走，不是跟着服务端 fan 走：
                        //   本地是 438×132 宽卡 → 带编号样式；本地是 180×102 徽标 → 不带编号样式。
                        if (cardAspect() >= 2.5f) {
                            restoreHiddenFan(bean)
                            if (badgeOn) patchFan(bean, cl) else restoreFan(bean)
                        } else {
                            hideFan(bean)
                        }
                    } else {
                        restoreBeanUrl(bean)
                        restoreFan(bean)
                        restoreHiddenFan(bean)
                    }
                    bean
                }
            Logger.i(TAG, "dynamic_card_local: hook ModuleAuthor.h1")
            true
        }.getOrElse { false }
    }

    /** 2) DecorateCardBean.getImageEnhance()：按开关返回本地/官方。 */
    private fun hookBeanGetter(xp: XposedInterface, cl: ClassLoader): Boolean {
        return runCatching {
            val cls = Class.forName(BEAN, false, cl)
            val m = cls.getMethod("getImageEnhance") ?: return@runCatching false
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG + "#getter"))
                .intercept { chain ->
                    val ret = chain.proceed() as? String
                    val bean = chain.getThisObject()
                    if (bean == null || !RoamFeature.enabled() || !LocalGarbAssets.isOn("card")) {
                        return@intercept ret
                    }
                    // selfBeans 是弱引用，页面回收/重新绑定后可能丢；再按官方 URL 兜底，
                    // 确保「设置一次后一直维持」，不会过一会儿又变回官方卡。
                    val mine = selfBeans.contains(bean) || LocalGarbAssets.matchesSrc("card", ret)
                    if (!mine) return@intercept ret
                    val f = cardFileFor(bean) ?: return@intercept ret
                    "file://" + f.absolutePath
                }
            Logger.i(TAG, "dynamic_card_local: hook DecorateCardBean.getImageEnhance")
            true
        }.getOrElse { false }
    }

    /**
     * **带编号样式**（146dp×44dp）。
     *
     * 官方做法（`RecommendDecorateView.x(bean)`，smali 已核）：
     * ```
     * BiliImageLoader.with(ctx).url(bean.getImageEnhance()).into(imageDecor)
     * ```
     * **就是原样加载 438×132 那张图**，没有任何裁切 / 拼接 / 额外背景；
     * 编号 `tv_fans_no` 是叠在它上层的 TextView（marginRight=81dp）。
     *
     * 2026-11-23 用户：「官方原版也不需要接啊」——所以这里**直接返回原图**，
     * 不再做渐变延展（之前那些合成反而制造了接缝）。
     */
    private fun fansCardFile(): File? = LocalGarbAssets.ensureLocalFile("card")

    /**
     * **不带编号样式**（60dp×34dp）。
     *
     * 官方同样是原样加载同一张 `getImageEnhance()`，只改 View 尺寸
     * （见 `RecommendDecorateView.x` 里按 `fan.isFan` 设 width/height）。
     * 所以这里也**原样返回**，不再自己裁切。
     */
    private fun plainCardFile(): File? = LocalGarbAssets.ensureLocalFile("card")

    /**
     * 官方两种样式用的是**同一张** `getImageEnhance()`，只是 View 尺寸不同：
     * - 带编号：146dp×44dp；
     * - 不带编号：60dp×34dp。
     * 两种情况都原样返回本地图，不做任何裁切/合成。
     */
    private fun cardFileFor(bean: Any?): File? =
        if (hasFanNumber(bean)) fansCardFile() else plainCardFile()

    /** bean 的**原始** fan 是否是带编号样式（改过编号时看 originalFans）。 */
    private fun hasFanNumber(bean: Any?): Boolean {
        if (bean == null) return false
        return runCatching {
            val fan = originalFans[bean] ?: bean.javaClass.getField("fan").get(bean)
            fanHasNumber(fan)
        }.getOrDefault(false)
    }

    private fun fanHasNumber(fan: Any?): Boolean {
        if (fan == null) return false
        return runCatching {
            val isFan = fan.javaClass.getField("isFan").getInt(fan)
            val number = fan.javaClass.getField("number").getLong(fan)
            isFan == 1 && number >= 0L
        }.getOrDefault(false)
    }

    /** 用配置的编号替换 `UserProfile$Fan`；只处理**官方本来就带编号**的样式。 */
    private fun patchFan(bean: Any, cl: ClassLoader) {
        runCatching {
            val fanField = bean.javaClass.getField("fan")
            val original = originalFans[bean] ?: fanField.get(bean)
            // 不带编号的官方样式：保持原样（不能给它加编号，也不能改成 fans 尺寸）。
            if (!fanHasNumber(original)) return@runCatching
            if (!originalFans.containsKey(bean)) originalFans[bean] = original
            val fanCls = Class.forName(FAN, false, cl)
            val fan = fanCls.getDeclaredConstructor().newInstance()
            if (original != null) {
                for (name in listOf("isFan", "number", "num_desc", "color")) {
                    runCatching {
                        val f = fanCls.getField(name)
                        f.set(fan, f.get(original))
                    }
                }
            }
            val text = numberText()
            runCatching { fanCls.getField("num_desc").set(fan, text) }
            runCatching { fanCls.getField("isFan").setInt(fan, 1) }
            runCatching {
                val digits = text.filter { it.isDigit() }.toLongOrNull() ?: 0L
                fanCls.getField("number").setLong(fan, digits)
            }
            runCatching {
                val color = fanCls.getField("color").get(fan) as? String
                if (color.isNullOrBlank()) fanCls.getField("color").set(fan, "#FFFFFFFF")
            }
            fanField.set(bean, fan)
        }.onFailure { Logger.w(TAG, "dynamic_card_local: fan patch failed " + it.javaClass.simpleName) }
    }

    private fun restoreFan(bean: Any) {
        val original = originalFans.remove(bean) ?: return
        runCatching { bean.javaClass.getField("fan").set(bean, original) }
    }

    /** 编号文本：与空间头图共用 `SpaceCoverImageHook.K_NUMBER`。 */
    private fun numberText(): String {
        val cur = Prefs.string(SpaceCoverImageHook.K_NUMBER).trim()
        if (cur.isNotBlank()) return if (cur.startsWith("NO.", true)) cur else "NO.$cur"
        val rnd = "NO." + (100000..999999).random()
        runCatching { Prefs.putLocal(SpaceCoverImageHook.K_NUMBER, rnd) }
        return rnd
    }

    private fun applyBeanUrl(bean: Any, url: String) {
        runCatching { bean.javaClass.getField("imageEnhance").set(bean, url) }
        runCatching { bean.javaClass.getField("cardUrl").set(bean, url) }
    }

    /** 自己的 mid（同 CommentBgLocalHook 的反射路径；拿不到就空串）。 */
    private object SelfUid {
        @Volatile
        private var cache = ""

        fun get(cl: ClassLoader): String {
            if (cache.isNotBlank()) return cache
            for (name in listOf(
                "com.bilibili.lib.accountinfo.BiliAccountInfo",
                "com.bilibili.lib.account.BiliAccountInfo",
                "tv.danmaku.bili.account.BiliAccountInfo",
            )) {
                runCatching {
                    val cls = Class.forName(name, false, cl)
                    val inst = cls.getMethod("get").invoke(null)
                    val info = cls.getMethod("getAccountInfoFromCache").invoke(inst)
                    val mid = info?.javaClass?.getMethod("getMid")?.invoke(info)
                    if (mid != null) cache = mid.toString()
                }
                if (cache.isNotBlank()) return cache
            }
            return cache
        }
    }
}
