package com.bilipnp.app.feature.adblock

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.feature.sponsor.Sponsor921SpaceView
import com.bilipnp.app.core.hook.IHookBridge
import java.lang.ref.WeakReference
import java.lang.reflect.Method

/** 9.21 presentation adapters. Do not alter playback, author navigation, or the source feed. */
internal object VideoSpaceControls921 {
    private const val F = HookRegistry.FEATURE_ADBLOCK
    private const val SITE = 177
    private const val DETAIL = "com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity"
    private const val INTRO = "com.bilibili.ship.theseus2.united.page.intro.module"
    private const val PROTO = "com.bapis.bilibili.app.viewunite"
    private const val SPACE = "com.bilibili.app.authorspace.local.LocalAuthorSpaceActivity"
    private const val SPACE_DIALOG = "com.bilibili.app.authorspace.ui.reservation.UpReservationWebDialogActivity"
    private var foreground: WeakReference<Activity>? = null

    private fun enabled(feature: String, key: String) =
        Prefs.bool(Prefs.K_MASTER) && Prefs.bool(feature) && Prefs.bool(key)
    private fun cleanList() = enabled(Prefs.K_FEAT_ADBLOCK, Prefs.K_ADBLOCK_VIDEO_RELATE_CLEAN)
    private fun hideBanner() = enabled(Prefs.K_FEAT_ADBLOCK, Prefs.K_ADBLOCK_VIDEO_RESERVATION)
    private fun hideCharge() = enabled(Prefs.K_FEAT_COMPAT, Prefs.K_COMPAT_CHARGE_ENTRY)
    internal fun hideSpaceReservation() = enabled(Prefs.K_FEAT_ROAM, Prefs.K_ROAM_SPACE_HIDE_RESERVATION)

    fun install(xp: IHookBridge, cl: ClassLoader, context: Context) {
        fun type(name: String) = Class.forName(name, false, cl)
        fun arm(name: String, resolve: () -> Method, intercept: (IHookBridge.Chain) -> Any?) {
            val result = runCatching {
                xp.hook(resolve()).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, name)).intercept { intercept(it) }
            }
            HookRegistry.register(F, SITE, name, result.isSuccess, result.isSuccess,
                result.exceptionOrNull()?.javaClass?.simpleName ?: "9.21 presentation")
            Logger.i("adblock", "$name armed=${result.isSuccess}")
        }
        // Filter before creating recommendation rows, preserving normal cards and pagination.
        arm("video921.relate.render", {
            type("$INTRO.relate.DetailRelateService").getDeclaredMethod("d", List::class.java, type("kotlinx.coroutines.CoroutineScope"))
        }) { chain ->
            val original = chain.getArg(0) as? List<*>
            val filtered = if (cleanList()) filter(original, ::dropModelCard) else null
            if (filtered == null) chain.proceed() else chain.proceed(arrayOf(filtered, chain.getArg(1)))
        }
        for ((owner, getter) in listOf("$PROTO.common.Relates" to "getCardsList", "$PROTO.v1.RelatesFeedReply" to "getRelatesList")) {
            arm("video921.relate.$getter", { type(owner).getDeclaredMethod(getter) }) { chain ->
                val result = chain.proceed()
                if (cleanList() && foreground?.get()?.javaClass?.name == DETAIL) filter(result as? List<*>, ::dropProtoCard) ?: result else result
            }
        }
        // Theseus2 dispatcher adds one Compose block for this specific reservation module.
        val reserveData = "$INTRO.liveorder.DetailReserveData"
        arm("video921.reservation.compose", { type("biu2").getDeclaredMethod("a", type("t0o1")) }) { chain ->
            // The older live switch remains separate. Read the actual module discriminator below for the older layout.
            if (!hideBanner()) chain.proceed() else {
                val service = chain.thisObject?.let { self ->
                    self.javaClass.declaredFields.firstOrNull { it.type.name == "$INTRO.liveorder.DetailReserveService" }
                        ?.apply { isAccessible = true }?.get(self)
                }
                if (service == null) chain.proceed() else {
                    val gate = reservationRender.get()
                    reservationRender.set(true)
                    try { chain.proceed() } finally { if (gate == null) reservationRender.remove() else reservationRender.set(gate) }
                }
            }
        }
        // Capture data without altering other callers; use a no-content lambda rather than a null result.
        // ★ 9.24：`biu2.a(t0o1)` / `tiu2.a(s0o1)` / `gju2.a(s0o1)` 三个 Compose/legacy 落点都被 R8
        //   改掉了（类名仍在但方法签名全变）。`DetailReserveService#a(DetailReserveData)` 是
        //   **未被混淆**的稳定入口（9.21/9.24 签名一致，返回 ComposableLambda），
        //   直接在这里按数据判定并返回空 Composable 即可，不再依赖那三个已失效的门。
        arm("video921.reservation.leaf", {
            type("$INTRO.liveorder.DetailReserveService").getDeclaredMethod("a", type(reserveData))
        }) { chain ->
            val data = chain.getArg(0)
            val business = CompatReflect.getField(data, "b") as? String
            val title = CompatReflect.getField(data, "c") as? String
            val original = chain.proceed()
            val hit = hideBanner() && VideoSpaceControlsPolicy.isVideoReservation(business, title)
            if (hit) {
                android.util.Log.e("BiliNP-DIAG", "reservation suppress business=$business title=$title")
            }
            if (hit) emptyComposable(cl) ?: original else original
        }
        arm("video921.reservation.legacy", { type("tiu2").getDeclaredMethod("a", type("s0o1")) }) { chain ->
            if (!hideBanner()) chain.proceed() else {
                val module = CompatReflect.getField(chain.getArg(0), "a")
                val order = CompatReflect.callMethod(module, "getLiveOrder")
                if (VideoSpaceControlsPolicy.isVideoReservation(
                        CompatReflect.callMethod(order, "getBusiness") as? String,
                        CompatReflect.callMethod(order, "getText") as? String,
                    )) null else chain.proceed()
            }
        }
        arm("video921.reservation.activity", { type("gju2").getDeclaredMethod("a", type("s0o1")) }) { chain ->
            if (!hideBanner()) chain.proceed() else {
                val data = CompatReflect.callMethod(CompatReflect.getField(chain.getArg(0), "a"), "getActivityReserve")
                val button = CompatReflect.callMethod(data, "getButton")
                val reserve = CompatReflect.callMethod(button, "getReserve")
                val text = listOf("getPreTitle", "getTitle").joinToString(" ") {
                    (CompatReflect.callMethod(data, it) as? String).orEmpty()
                }.trim()
                if (VideoSpaceControlsPolicy.isVideoReservation(CompatReflect.callMethod(reserve, "getType") as? String, text)) null
                else chain.proceed()
            }
        }
        val app = context.applicationContext as? Application ?: return
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var decor: View? = null
            private var tree: ViewTreeObserver? = null
            private val original = java.util.WeakHashMap<View, Int>()
            private val draw = ViewTreeObserver.OnPreDrawListener { renderCharge(); true }
            private val preference = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key in setOf(Prefs.K_MASTER, Prefs.K_FEAT_COMPAT, Prefs.K_COMPAT_CHARGE_ENTRY)) {
                    decor?.invalidate()
                }
                if (key == null || key in setOf(Prefs.K_MASTER, Prefs.K_FEAT_ROAM, Prefs.K_ROAM_SPACE_HIDE_RESERVATION)) {
                    foreground?.get()?.takeIf { it.javaClass.name == SPACE }?.let(Sponsor921SpaceView::refreshActivity)
                }
            }
            init { Prefs.checkedBackupStore().registerOnSharedPreferenceChangeListener(preference) }
            // ★ 2026-12-16 性能第五轮：`renderCharge()` 挂在视频详情页的 pre-draw 上，
            //   每帧 2 次 `getIdentifier`（字符串查表）+ 2 次整棵 decor 的 findViewById。
            //   资源 id 只查一次、视图用弱引用缓存（detach 了才重新 find）。
            private var chargeIdsResolved = false
            private var chargeIds: IntArray = IntArray(0)
            private var chargeRefs: Array<java.lang.ref.WeakReference<View>?> = emptyArray()

            private fun resolveChargeIds(root: View) {
                if (chargeIdsResolved) return
                chargeIdsResolved = true
                val names = arrayOf("charge_container", "bbplayer_fullscreen_edit_charge")
                chargeIds = IntArray(names.size) { root.resources.getIdentifier(names[it], "id", "tv.danmaku.bili") }
                chargeRefs = arrayOfNulls(names.size)
            }

            private fun renderCharge() {
                if (!hideCharge()) { restoreCharge(); return }
                val root = decor ?: return
                resolveChargeIds(root)
                for (i in chargeIds.indices) {
                    val id = chargeIds[i]
                    if (id == 0) continue
                    val cached = chargeRefs[i]?.get()?.takeIf { it.isAttachedToWindow }
                    val view = cached ?: root.findViewById<View>(id)?.also { chargeRefs[i] = java.lang.ref.WeakReference(it) }
                    if (view == null) continue
                    if (view.visibility == View.VISIBLE) {
                        original.putIfAbsent(view, view.visibility)
                        view.visibility = View.GONE
                        Logger.i("adblock", "video921 charge hidden id=${i}")
                    }
                }
            }
            private fun restoreCharge() {
                for ((view, visibility) in original) if (view.visibility == View.GONE) view.visibility = visibility
                original.clear()
            }
            override fun onActivityResumed(activity: Activity) {
                val origin = foreground?.get()
                if (activity.javaClass.name == SPACE_DIALOG && origin?.javaClass?.name == SPACE && hideSpaceReservation()) {
                    activity.finish()
                    return
                }
                foreground = WeakReference(activity)
                when (activity.javaClass.name) {
                    SPACE -> Sponsor921SpaceView.refreshActivity(activity)
                    DETAIL -> {
                        decor = activity.window.decorView
                        tree = decor?.viewTreeObserver?.also { it.addOnPreDrawListener(draw) }
                        renderCharge()
                    }
                }
            }
            override fun onActivityPaused(activity: Activity) {
                if (decor !== activity.window.peekDecorView()) return
                tree?.takeIf { it.isAlive }?.removeOnPreDrawListener(draw)
                tree = null
                decor = null
                restoreCharge()
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        })
    }

    /**
     * 构造一个「什么都不画」的 ComposableLambda（`composableLambdaInstance(key, tracked, Function2)`）。
     *
     * 9.21 原来内联在 `video921.reservation.leaf` 里；9.24 的 Compose 落点改名后，
     * 这里是唯一还能拿到 `DetailReserveData` 的稳定入口，抽出来复用。
     */
    private fun emptyComposable(cl: ClassLoader): Any? = runCatching {
        val factory = Class.forName("androidx.compose.runtime.internal.ComposableLambdaKt", false, cl)
            .getDeclaredMethod(
                "composableLambdaInstance",
                Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Any::class.java,
            )
        val callback = Class.forName("kotlin.jvm.functions.Function2", false, cl)
        val hostUnit = Class.forName("kotlin.Unit", false, cl).getField("INSTANCE").get(null)
        val empty = java.lang.reflect.Proxy.newProxyInstance(cl, arrayOf(callback)) { self, m, args ->
            when (m.name) {
                "invoke" -> hostUnit
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args?.firstOrNull()
                "toString" -> "BiliNP hidden reservation"
                else -> null
            }
        }
        factory.invoke(null, 0x66bc177, false, empty)
    }.getOrNull()

    private val reservationRender = ThreadLocal<Boolean>()
    private fun filter(list: List<*>?, drop: (Any) -> Boolean): List<*>? {
        if (list.isNullOrEmpty()) return null
        val retained = list.filterNot { it != null && runCatching { drop(it) }.getOrDefault(false) }
        if (retained.size == list.size) return null
        Logger.d("adblock", "video921 recommendations filtered=${list.size - retained.size}")
        return retained
    }

    private fun dropProtoCard(card: Any): Boolean {
        if (CompatReflect.callMethod(card, "hasCm") == true || CompatReflect.callMethod(card, "hasGame") == true) return true
        val basic = CompatReflect.callMethod(card, "getBasicInfo")
        val av = CompatReflect.callMethod(card, "getAv")
        val reason = CompatReflect.callMethod(av, "getRcmdReason")
        return VideoSpaceControlsPolicy.dropRecommendation(
            (CompatReflect.callMethod(card, "getCardCase") as? Enum<*>)?.name,
            (CompatReflect.callMethod(basic, "getUri") as? String)?.takeIf { it.isNotBlank() }
                ?: CompatReflect.callMethod(av, "getJumpUrl") as? String,
            CompatReflect.callMethod(reason, "getText") as? String,
        )
    }

    private fun dropModelCard(card: Any): Boolean {
        if (card.javaClass.name != "$INTRO.relate.RelateCard") return false
        val model = CompatReflect.getField(card, "g")
        val basic = CompatReflect.callMethod(model, "getBasicInfo")
        val metadata = CompatReflect.callMethod(basic, "getReportFlowData") as? String
        val badge = if (!metadata.isNullOrBlank() && metadata.length <= 16_384) runCatching {
            val json = org.json.JSONObject(metadata)
            sequenceOf("label", "badge", "rcmd_reason", "reason", "ad_type").map { json.optString(it) }
                .firstOrNull { VideoSpaceControlsPolicy.dropRecommendation(it, null, it) }
        }.getOrNull() else null
        return VideoSpaceControlsPolicy.dropRecommendation(
            (CompatReflect.getField(card, "a") as? Enum<*>)?.name,
            CompatReflect.callMethod(basic, "getUri") as? String,
            badge,
        ) || VideoSpaceControlsPolicy.dropRecommendation(CompatReflect.callMethod(card, "i") as? String, null, null)
    }
}
