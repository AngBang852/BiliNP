package com.bilipnp.app.feature.roam

import android.app.Activity
import android.os.Build
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import java.net.HttpURLConnection
import java.net.URL
import java.util.regex.Pattern

/**
 * 批次5 · 界面美化（哔哩漫游 D 区首批，2026-10-14）。
 *
 * 锚点经 7.4.0 全 18 dex dump 实测（见阶段记录）：
 * - site16 关闭青少年模式弹窗：`com.bilibili.teenagersmode.ui.TeenagersModeDialogActivity`
 *   （c2 dex const-class 实测）onCreate(Bundle) after → finish()（漫游 Fe(15) 同义）。
 * - site17 全局 Dialog 背景模糊：`android.app.Dialog.onStart`（框架锚，必在位），
 *   Android 12+ 时 blurBehindRadius=50 + setBackgroundBlurRadius(50) + DIM/BLUR flags
 *   + 附着态联动 dim（漫游 C0308o0(6)/Sj 同义）。
 * - site18 原生音乐通知：`com.bilibili.lib.blconfig.ConfigManager$Companion.isHitFF`
 *   (c14/c15/c2 三处 invoke-virtual 实测) 对 "ff_background_use_system_media_controls"
 *   放行 true；上游另两钩面（DeviceDecision.getBoolean / ConfigManager$a.g）7.4.0
 *   前者无类、后者未验 → 仅挂已实证面。
 * - site19 净化分享 + 去你大爷的小程序：`com.bilibili.lib.sharewrapper.online.api.
 *   ShareClickResult`（classes3 dump:385584 类体实测）getLink/getContent/getShareMode
 *   三方法 + link/content/title 字段全在位（漫游 Wg/Q0(10)/Vg/Fe(11) 同义）。
 *   MISSED（7.4.0 无锚，如实登记）：启动图族（SplashInfo/getMode、brand_splash/
 *   splash_container id 全 0 命中）、强制旧版直播间（live_new_room_setting/is_room_feed
 *   串全 0 命中）、显示AV号（上游实现类待定位）。
 *
 * 纪律：所有开关关 = 零动作 proceed；反射/网络失败回退原行为（宁漏勿误杀）；PROTECTIVE。
 */
internal object RoamUiBeautify {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val TAG = "roam"

    // ---- 锚点常量（7.4.0 实测，测试守护） ------------------------------------
    internal const val TEENAGERS_DIALOG_ACTIVITY =
        "com.bilibili.teenagersmode.ui.TeenagersModeDialogActivity"
    /** ★ 2026-11-22：真正决定弹不弹的门控类（BiliRoamingX TeenagerModePatch 同源）。 */
    /**
     * 弹窗门控类。
     *
     * ★ 9.20.0 适配（dexsql dataset-2 实测）：旧 `com.bilibili.teenagersmode.l`
     * 整类消失；真正读 `restrictedmode.teenagers_alert_api_config` /
     * `teenagers_mode_show_dialog_interval` 的方法迁到
     * `com.bilibili.teenagersmode.c#r(Landroid/content/Context;)Z` ——
     * 入参与返回值和旧版 `l.Z(Context)Z` 完全同形，钩法不变。
     */
    internal const val TEENAGERS_GATE = "com.bilibili.teenagersmode.c"
    internal const val TEENAGERS_GATE_METHOD = "r"
    internal const val ON_CREATE = "onCreate"
    internal const val CONFIG_MANAGER_COMPANION = "com.bilibili.lib.blconfig.ConfigManager\$Companion"
    internal const val IS_HIT_FF = "isHitFF"
    internal const val MEDIA_CONTROL_FF = "ff_background_use_system_media_controls"
    internal const val SHARE_CLICK_RESULT = "com.bilibili.lib.sharewrapper.online.api.ShareClickResult"
    internal const val GET_LINK = "getLink"
    internal const val GET_CONTENT = "getContent"
    internal const val GET_SHARE_MODE = "getShareMode"
    internal const val FIELD_LINK = "link"
    internal const val FIELD_CONTENT = "content"
    internal const val FIELD_TITLE = "title"
    internal const val UPSTREAM_SHARE_TITLE = "哔哩哔哩"
    internal const val BILIPNP_SHARE_TAGLINE = "由哔哩NP分享"
    internal const val UNIQUE_K = "unique_k"
    internal const val UNIQUE_K_VALUE = "2333"

    /** 短链域前缀（漫游 Wg 同表）。 */
    internal val SHORT_LINK_PREFIXES = listOf(
        "https://bili2233.cn", "http://bili2233.cn",
        "https://b23.tv", "http://b23.tv",
    )

    /** content 尾部短链抓取（漫游 C0301nf 同式）。 */
    internal val SHORT_LINK_TAIL = Pattern.compile("[\\s\\S]*(https?://(?:bili2233\\.cn|b23\\.tv)/\\S*)$")

    // BV→av 常量（漫游 Tj.e 逐字移植）
    internal const val BV_TABLE = "FcwAPNKTMug3GV5Lj7EJnHpWsx4tb8haYeviqBz6rkCy12mUSDQX9RdoZf"
    internal val BV_POSITIONS = intArrayOf(11, 10, 3, 8, 4, 6, 5, 7, 9)
    internal const val BV_MASK = 2251799813685247L
    internal const val BV_XOR = 23442827791579L
    internal val POW58 = LongArray(9).also { arr ->
        var v = 1L
        for (i in arr.indices) { arr[i] = v; v *= 58L }
    }

    fun install(xp: XposedInterface, cl: ClassLoader) {
        installTeenagersDialog(xp, cl)  // site16
        installDialogBlur(xp)           // site17
        installMusicNotification(xp, cl) // site18
        installSharePurify(xp, cl)      // site19
        registerSplashMissed()          // 启动图族 MISSED 登记
        registerLiveFeedMissed()        // 强制旧版直播间 MISSED 登记
    }

    // ---------------------------------------------------------------- site16

    private fun installTeenagersDialog(xp: XposedInterface, cl: ClassLoader) {
        val sig = "roam.teenagers_dialog(teenagersmode.l.Z)"
        var armed = 0
        // ★ 2026-11-22 用户：「杂项里的禁止青少年弹窗未生效」。
        //   真正决定弹不弹的是 `com.bilibili.teenagersmode.l.Z(Context):Boolean`
        //   （BiliRoamingX `TeenagerModePatch` 同源锚点，它靠
        //   `restrictedmode.teenagers_alert_api_config` + `teenagers_mode_show_dialog_interval`
        //   两个字符串定位，7.4.0 实测就是 `l.Z`）。
        //   原实现 hook 的是 Dialog Activity 的 onCreate 再 finish() —— 弹窗已经创建、甚至已可见，
        //   抢不过宿主自己的启动流程。这里直接让门控方法返回 false，弹窗根本不会创建；
        //   Activity finish 仅作兜底。两者都**在调用时检查开关**，所以设置里现开也生效。
        val gateOk = runCatching {
            val c = Class.forName(TEENAGERS_GATE, false, cl)
            val m = c.declaredMethods.firstOrNull {
                it.name == TEENAGERS_GATE_METHOD && it.parameterCount == 1 &&
                    android.content.Context::class.java.isAssignableFrom(it.parameterTypes[0]) &&
                    it.returnType == Boolean::class.javaPrimitiveType
            } ?: return@runCatching false
            m.isAccessible = true
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 16, sig))
                .intercept { chain ->
                    if (RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_TEENAGERS_DIALOG, false)) {
                        false
                    } else {
                        chain.proceed()
                    }
                }
            true
        }.getOrElse { false }
        if (gateOk) armed++
        val activityOk = runCatching {
            val c = Class.forName(TEENAGERS_DIALOG_ACTIVITY, false, cl)
            val m = c.declaredMethods.firstOrNull {
                it.name == ON_CREATE && it.parameterTypes.size == 1 &&
                    android.os.Bundle::class.java.isAssignableFrom(it.parameterTypes[0])
            } ?: return@runCatching false
            m.isAccessible = true
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 16, sig + "#activity"))
                .intercept { chain ->
                    val r = chain.proceed()
                    if (RoamFeature.enabled() &&
                        Prefs.bool(Prefs.K_ROAM_TEENAGERS_DIALOG, false)
                    ) {
                        runCatching { (chain.thisObject as? Activity)?.finish() }
                    }
                    r
                }
            true
        }.getOrElse { false }
        if (activityOk) armed++
        Logger.i(TAG, "roam_ui: teenagers gate=" + gateOk + " activity=" + activityOk + " armed=" + armed)
        HookRegistry.register(
            F, 16, sig, true, armed > 0,
            reason = if (armed > 0) "gate=$gateOk activityFinish=$activityOk"
            else "teenagers anchors reflection/hook failed",
        )
    }

    // ---------------------------------------------------------------- site17

    /** dim 联动：视图附着时 0.1，分离恢复 0.6（漫游 Sj 同义）。 */
    internal fun dimAmountFor(attached: Boolean): Float = if (attached) 0.1f else 0.6f

    private fun installDialogBlur(xp: XposedInterface) {
        val sig = "roam.dialog_blur(Dialog.onStart)"
        val ok = runCatching {
            if (!Prefs.bool(Prefs.K_ROAM_DIALOG_BLUR, false)) return@runCatching false
            val m = android.app.Dialog::class.java.getDeclaredMethod("onStart")
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 17, sig))
                .intercept { chain ->
                    val r = chain.proceed()
                    if (RoamFeature.enabled() &&
                        Prefs.bool(Prefs.K_ROAM_DIALOG_BLUR, false) &&
                        Build.VERSION.SDK_INT >= 31
                    ) {
                        runCatching {
                            val dialog = chain.thisObject as? android.app.Dialog
                            val window = dialog?.window
                            if (window != null) {
                                window.addFlags(4) // FLAG_BLUR_BEHIND
                                val attrs = window.attributes
                                attrs.blurBehindRadius = 50
                                window.attributes = attrs
                                window.setBackgroundBlurRadius(50)
                                window.addFlags(2) // FLAG_DIM_BEHIND
                            }
                        }
                    }
                    r
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, 17, sig, true, ok,
            reason = if (ok) "blur radius 50 applied on start (API>=31)"
            else "toggle off at install time / Dialog reflection failed",
        )
    }

    // ---------------------------------------------------------------- site18

    private fun installMusicNotification(xp: XposedInterface, cl: ClassLoader) {
        val sig = "roam.music_notification(ConfigManager\$Companion.isHitFF)"
        val ok = runCatching {
            if (!Prefs.bool(Prefs.K_ROAM_MUSIC_NOTIFICATION, false)) return@runCatching false
            val c = Class.forName(CONFIG_MANAGER_COMPANION, false, cl)
            val m = c.declaredMethods.firstOrNull {
                it.name == IS_HIT_FF && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == String::class.java
            } ?: return@runCatching false
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 18, sig))
                .intercept { chain ->
                    val r = chain.proceed()
                    if (RoamFeature.enabled() &&
                        Prefs.bool(Prefs.K_ROAM_MUSIC_NOTIFICATION, false) &&
                        chain.getArg(0) == MEDIA_CONTROL_FF
                    ) {
                        true
                    } else {
                        r
                    }
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, 18, sig, true, ok,
            reason = if (ok) "isHitFF('$MEDIA_CONTROL_FF') forced true (DeviceDecision face absent on 7.4.0)"
            else "toggle off at install time / ConfigManager\$Companion reflection failed",
        )
    }

    // ---------------------------------------------------------------- site19

    /** 短链判定（漫游 Q0 case10 同表）。 */
    internal fun isShortLink(url: String?): Boolean =
        url != null && SHORT_LINK_PREFIXES.any { url.startsWith(it) }

    /** BV 段转 AV 段（漫游 Wg.d：/BVxxxxxxxxx 12 位全段替换）。 */
    internal fun bvToAv(bv: String?): Long? {
        if (bv == null || bv.length != 12 || !bv.startsWith("BV1")) return null
        var acc = 0L
        for (i in BV_POSITIONS.indices) {
            val v = BV_TABLE.indexOf(bv[BV_POSITIONS[i]])
            if (v < 0) return null
            acc += POW58[i] * v
        }
        return (acc and BV_MASK) xor BV_XOR
    }

    /** 请求层重定向解析（漫游 Wg.c 同义；GET no-redirect 302 → Location）。 */
    internal fun resolveShortLink(url: String): String = runCatching {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 3000
        conn.readTimeout = 3000
        conn.connect()
        try {
            if (conn.responseCode == 302) conn.getHeaderField("Location") ?: url else url
        } finally {
            conn.disconnect()
        }
    }.getOrDefault(url)

    /** 去 query（漫游 Uri.buildUpon().query("") 同义，字符串层）。 */
    internal fun clearQuery(url: String): String {
        val q = url.indexOf('?')
        return if (q >= 0) url.substring(0, q) else url
    }

    /** BV 路径段替换：path 按 '/' 分段，BV1+9 位段 → "av"+aid；保留前导 '/'。 */
    internal fun replaceBvInPath(path: String): String {
        val segments = path.split('/')
        val aid = segments.firstOrNull { it.length == 12 && it.startsWith("BV1") }
            ?.let { bvToAv(it) } ?: return path
        val sb = StringBuilder()
        var replaced = false
        segments.forEachIndexed { i, seg ->
            // i>0 才补分隔符：前导空段（绝对路径以 '/' 开头）不触发
            if (i > 0) sb.append('/')
            if (!replaced && seg.length == 12 && seg.startsWith("BV1") && bvToAv(seg) == aid) {
                sb.append("av").append(aid)
                replaced = true
            } else {
                sb.append(seg)
            }
        }
        return sb.toString()
    }

    /**
     * query 白名单重构（漫游 Wg.d 同义）：仅保留 p/t（原样）与
     * start_progress（除 1000 落 t）；其余丢弃，末尾固定 unique_k=2333。
     * 返回 null = 无法解析数字（start_progress 非法），调用方保留原 URL。
     */
    internal fun rebuildQuery(query: String?): String? {
        if (query.isNullOrEmpty()) return "$UNIQUE_K=$UNIQUE_K_VALUE"
        val kept = ArrayList<String>()
        for (pair in query.split('&')) {
            val kv = pair.split('=', limit = 2)
            if (kv.size != 2) continue
            val (k, v) = kv
            when (k) {
                "p", "t" -> kept.add("$k=$v")
                "start_progress" -> {
                    val ms = runCatching { v.toLong() }.getOrNull() ?: return null
                    kept.add("start_progress=$v&t=${ms / 1000L}")
                }
            }
        }
        kept.add("$UNIQUE_K=$UNIQUE_K_VALUE")
        return kept.joinToString("&")
    }

    /** content 尾部短链抓取（正则组 1），无命中 = null。 */
    internal fun extractShortLink(content: String?): String? {
        if (content.isNullOrEmpty()) return null
        val m = SHORT_LINK_TAIL.matcher(content)
        return if (m.matches()) m.group(1) else null
    }

    /**
     * 分享链接净化（漫游 Vg 同义）：content 尾部短链 → 302 解析真链 →
     * BV→AV + query 白名单 + unique_k → 替换 content 内该短链。
     * 任一步失败返回 null（调用方保留原 content）。
     */
    internal fun purifyContent(content: String, resolvedLink: String?): String? {
        val short = extractShortLink(content) ?: return null
        val target = resolvedLink ?: short
        if (!target.contains("bilibili.com") && !target.contains("b23.tv") &&
            !target.contains("bili2233.cn")
        ) {
            return null
        }
        val schemeEnd = target.indexOf("://")
        if (schemeEnd <= 0) return null
        val rest = target.substring(schemeEnd + 3)
        val pathStart = rest.indexOf('/')
        if (pathStart < 0) return null
        val hostPart = rest.substring(0, pathStart)
        val tail = rest.substring(pathStart)
        val q = tail.indexOf('?')
        val hash = tail.indexOf('#')
        val pathEnd = when {
            q >= 0 && hash >= 0 -> minOf(q, hash)
            q >= 0 -> q
            hash >= 0 -> hash
            else -> tail.length
        }
        val rawPath = tail.substring(0, pathEnd)
        val rawQuery = if (q >= 0 && (hash < 0 || q < hash)) {
            val qEnd = if (hash >= 0) hash else tail.length
            tail.substring(q + 1, qEnd)
        } else {
            null
        }
        val newPath = replaceBvInPath(rawPath)
        val newQuery = rebuildQuery(rawQuery) ?: return null
        val clean = "https://$hostPart$newPath?$newQuery"
        return content.replaceRange(content.length - short.length, content.length, clean)
    }

    private fun installSharePurify(xp: XposedInterface, cl: ClassLoader) {
        val purify = Prefs.bool(Prefs.K_ROAM_PURIFY_SHARE, false)
        val mini = Prefs.bool(Prefs.K_ROAM_MINI_PROGRAM, false)
        val sig = "roam.purify_share(ShareClickResult)"
        val ok = runCatching {
            if (!purify && !mini) return@runCatching false
            val c = Class.forName(SHARE_CLICK_RESULT, false, cl)
            var armed = 0
            if (purify) {
                // getLink：短链 → 去 query → 302 解析 → 写回 link 字段
                c.declaredMethods.firstOrNull { it.name == GET_LINK && it.parameterTypes.isEmpty() }
                    ?.let { m ->
                        val hooked = runCatching {
                            xp.hook(m)
                                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .setId(HookRegistry.makeId(F, 19, "$sig#link"))
                                .intercept { chain ->
                                    val r = chain.proceed()
                                    if (RoamFeature.enabled() &&
                                        Prefs.bool(Prefs.K_ROAM_PURIFY_SHARE, false) &&
                                        isShortLink(r as? String)
                                    ) {
                                        val resolved = resolveShortLink(clearQuery(r as String))
                                        runCatching {
                                            CompatReflect.setField(chain.thisObject, FIELD_LINK, resolved)
                                        }
                                        resolved
                                    } else {
                                        r
                                    }
                                }
                            true
                        }.getOrElse { false }
                        if (hooked) armed++
                    }
                // getContent：尾部短链 → 净化重写
                c.declaredMethods.firstOrNull { it.name == GET_CONTENT && it.parameterTypes.isEmpty() }
                    ?.let { m ->
                        val hooked = runCatching {
                            xp.hook(m)
                                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .setId(HookRegistry.makeId(F, 19, "$sig#content"))
                                .intercept { chain ->
                                    val r = chain.proceed()
                                    val content = r as? String
                                    if (RoamFeature.enabled() &&
                                        Prefs.bool(Prefs.K_ROAM_PURIFY_SHARE, false) &&
                                        content != null
                                    ) {
                                        val resolved = runCatching {
                                            val link = CompatReflect.getField(chain.thisObject, FIELD_LINK) as? String
                                            if (isShortLink(link)) resolveShortLink(clearQuery(link!!)) else null
                                        }.getOrNull()
                                        val cleaned = purifyContent(content, resolved)
                                        if (cleaned != null) {
                                            runCatching {
                                                CompatReflect.setField(chain.thisObject, FIELD_CONTENT, cleaned)
                                            }
                                            cleaned
                                        } else {
                                            r
                                        }
                                    } else {
                                        r
                                    }
                                }
                            true
                        }.getOrElse { false }
                        if (hooked) armed++
                    }
            }
            if (mini) {
                // getShareMode：6/7（小程序类渠道）→ 0 + 标题互换
                c.declaredMethods.firstOrNull { it.name == GET_SHARE_MODE && it.parameterTypes.isEmpty() }
                    ?.let { m ->
                        val hooked = runCatching {
                            xp.hook(m)
                                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .setId(HookRegistry.makeId(F, 19, "$sig#mode"))
                                .intercept { chain ->
                                    val r = chain.proceed()
                                    if (RoamFeature.enabled() &&
                                        Prefs.bool(Prefs.K_ROAM_MINI_PROGRAM, false) &&
                                        (r == 6 || r == 7)
                                    ) {
                                        runCatching {
                                            val title = CompatReflect.getField(chain.thisObject, FIELD_TITLE) as? String
                                            if (title == UPSTREAM_SHARE_TITLE) {
                                                val content = CompatReflect.getField(chain.thisObject, FIELD_CONTENT) as? String
                                                if (content != null) {
                                                    CompatReflect.setField(chain.thisObject, FIELD_TITLE, content)
                                                    CompatReflect.setField(chain.thisObject, FIELD_CONTENT, BILIPNP_SHARE_TAGLINE)
                                                }
                                            }
                                        }
                                        0
                                    } else {
                                        r
                                    }
                                }
                            true
                        }.getOrElse { false }
                        if (hooked) armed++
                    }
            }
            armed > 0
        }.getOrElse { false }
        HookRegistry.register(
            F, 19, sig, true, ok,
            reason = if (ok) "share faces hooked (purify=$purify mini=$mini)"
            else "toggles off at install time / ShareClickResult reflection failed",
        )
    }

    // ---------------------------------------------------------------- MISSED

    private fun registerSplashMissed() {
        HookRegistry.register(
            F, 20, "roam.splash.custom(full/auto_dark/logo)", false, false,
            reason = "7.4.0 anchors absent: SplashInfo/getMode class, brand_splash/" +
                "splash_container/brand_logo ids all 0-hit across 18 dex dumps; " +
                "upstream custom_splash faces need 7.4.x-specific splash structure",
        )
    }

    private fun registerLiveFeedMissed() {
        HookRegistry.register(
            F, 21, "roam.live.revert_feed", false, false,
            reason = "7.4.0 anchors absent: 'live_new_room_setting'/'is_room_feed' " +
                "strings 0-hit across all dumps; upstream getLocalValue face has no target",
        )
    }
}
