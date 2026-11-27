package com.bilipnp.app.feature.roam

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface

/**
 * 「外部视频下载器」装钩层（批次29，site 119 + 120）。
 *
 * 两个钩：
 * 1. site 119 `MenuFuncSegment#r1(String)` —— 菜单项点击分发；命中缓存/下载项时吞掉宿主点击，
 *    改拉起用户配置的外部下载器（拿不到包名/地址/拉起失败都退回宿主原行为）。
 * 2. site 120 `PlayURLMoss#playView` —— 响应侧缓存 `dashVideo.baseUrl`（[ExternalDownloaderPolicy.URL_TTL_MS]
 *    内有效），供点击时取用。
 *
 * 为什么不用「hook 宿主的 dialog / 菜单 View」：那需要拿到 `menuView.tag` 与宿主 dialog 实例，
 * 上游靠 patcher 注入才能做到；本模块只认点击入口的 id 字符串，最坏情况是「点了还是宿主下载」。
 */
internal object ExternalDownloaderFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val TAG = "external_downloader"
    private const val GATE_OFF = "开关关闭或总闸关闭（未装钩）"
    private const val MSG_NO_PKG = "还没设置外部下载器包名，先到「视频详情页 › 外部视频下载器」里填一个"
    private const val MSG_NO_URL = "还没拿到当前播放地址，先播几秒再点缓存"
    private const val MSG_NO_TARGET = "没有找到能打开这个链接的 App，请检查包名是否安装"

    /** 站点号 → ARMED/MISSED/DUP，装完打一行短状态（`HookRegistry.report()` 太长会被 Logger 脱敏）。 */
    private val statuses = linkedMapOf<Int, String>()

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var cachedUrl: String? = null

    @Volatile
    private var cachedAt = 0L

    @Volatile
    private var handoffs = 0

    /** 装钩时算好的闸门；点击时再判一次，避免装钩后关开关仍然生效。 */
    @Volatile
    private var gate = false

    internal fun enabled(): Boolean = RoamFeature.enabled() && ExternalDownloaderPolicy.isOn()

    fun install(xp: XposedInterface, cl: ClassLoader, ctx: Context) {
        statuses.clear()
        gate = enabled()
        armMenu(xp, cl, ctx)
        armUrlCache(xp, cl)
        Logger.i(
            "roam",
            "$TAG batch29: " + statuses.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                "  [site119 MenuFuncSegment.r1, 120 PlayURLMoss.playView] pkg=${describePkg()} handed=$handoffs",
        )
        Logger.i("roam", HookRegistry.report())
    }

    private fun armMenu(xp: XposedInterface, cl: ClassLoader, ctx: Context) {
        val site = ExternalDownloaderPolicy.SITE_MENU
        val sig = ExternalDownloaderPolicy.SIG_MENU
        if (!gate) {
            register(site, sig, resolved = true, armed = false, reason = GATE_OFF)
            return
        }
        val cls = runCatching {
            Class.forName(ExternalDownloaderPolicy.MENU_CLASS, false, cl)
        }.getOrNull()
        if (cls == null) {
            register(site, sig, resolved = false, armed = false, reason = "MenuFuncSegment not found")
            return
        }
        val m = cls.declaredMethods.firstOrNull {
            it.name == ExternalDownloaderPolicy.MENU_METHOD &&
                it.parameterCount == 1 && it.parameterTypes[0] == String::class.java
        }
        if (m == null) {
            register(site, sig, resolved = true, armed = false, reason = "r1(String) not found")
            return
        }
        val ok = runCatching {
            val id = HookRegistry.makeId(F, site, sig)
            xp.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val itemId = chain.args.getOrNull(0) as? String
                    if (handleClick(ctx, itemId)) null else chain.proceed()
                }
            true
        }.getOrDefault(false)
        register(
            site, sig, resolved = true, armed = ok,
            reason = if (ok) "hooked r1(String); download item hands off" else "hook failed",
        )
    }

    private fun armUrlCache(xp: XposedInterface, cl: ClassLoader) {
        val site = ExternalDownloaderPolicy.SITE_URL
        val sig = ExternalDownloaderPolicy.SIG_URL
        val moss = runCatching {
            Class.forName(ExternalDownloaderPolicy.PLAYURL_MOSS, false, cl)
        }.getOrNull()
        if (moss == null) {
            register(site, sig, resolved = false, armed = false, reason = "PlayURLMoss not found")
            return
        }
        val m = moss.declaredMethods.firstOrNull {
            it.name == ExternalDownloaderPolicy.PLAY_VIEW_METHOD &&
                it.parameterCount == 1 && !it.returnType.isPrimitive
        }
        if (m == null) {
            register(site, sig, resolved = true, armed = false, reason = "playView(Req) not found")
            return
        }
        val ok = runCatching {
            val id = HookRegistry.makeId(F, site, sig)
            xp.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val reply = chain.proceed()
                    runCatching { cacheFrom(reply) }
                    reply
                }
            true
        }.getOrDefault(false)
        register(
            site, sig, resolved = true, armed = ok,
            reason = if (ok) "hooked playView; dash baseUrl cached" else "hook failed",
        )
    }

    /**
     * 菜单项点击处理。返回 true = 已接管（调用方吞掉宿主原动作）。
     *
     * 三条前置任一不满足就返回 false（宿主照旧下载）：开关关 / 不是下载项 / 没有包名或地址。
     */
    internal fun handleClick(ctx: Context, itemId: String?): Boolean {
        if (!gate) return false
        if (!ExternalDownloaderPolicy.isDownloadItem(itemId)) return false
        val pkg = ExternalDownloaderPolicy.packageName()
        if (pkg.isEmpty()) {
            toast(ctx, MSG_NO_PKG)
            return false
        }
        val url = liveUrl()
        if (url == null) {
            toast(ctx, MSG_NO_URL)
            return false
        }
        val spec = ExternalDownloaderPolicy.launchSpec(pkg, url)
        if (spec == null) {
            toast(ctx, MSG_NO_URL)
            return false
        }
        handoffs++
        main.post { launch(ctx, spec) }
        return true
    }

    private fun launch(ctx: Context, spec: ExternalDownloaderPolicy.LaunchSpec) {
        runCatching {
            val intent = Intent(spec.action)
                .setData(Uri.parse(spec.data))
                .setPackage(spec.pkg)
            if (spec.newTask) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            Logger.i("roam", "$TAG: handed off to ${spec.pkg}")
        }.onFailure {
            Logger.w("roam", "$TAG: launch failed (${it.javaClass.simpleName})")
            toast(ctx, "$MSG_NO_TARGET（${spec.pkg}）")
        }
    }

    /** 从 `PlayViewReply` 取第一个 `dashVideo` 的 `baseUrl` / `backupUrl`。 */
    internal fun cacheFrom(reply: Any?) {
        if (reply == null) return
        val info = CompatReflect.callMethod(reply, NolockOrientationPolicy.GET_VIDEO_INFO) ?: return
        val streams = CompatReflect.callMethod(info, NolockOrientationPolicy.GET_STREAM_LIST) as? List<*> ?: return
        val candidates = ArrayList<String?>()
        for (s in streams) {
            if (s == null) continue
            if (CompatReflect.callMethod(s, NolockOrientationPolicy.HAS_DASH_VIDEO) as? Boolean != true) continue
            val dash = CompatReflect.callMethod(s, NolockOrientationPolicy.GET_DASH_VIDEO) ?: continue
            candidates.add(CompatReflect.callMethod(dash, GET_BASE_URL) as? String)
            val backups = CompatReflect.callMethod(dash, GET_BACKUP_URL_LIST) as? List<*> ?: emptyList<Any?>()
            for (b in backups) candidates.add(b as? String)
            break
        }
        cacheUrl(candidates)
    }

    internal fun cacheUrl(candidates: List<String?>) {
        val u = ExternalDownloaderPolicy.firstUrl(candidates) ?: return
        cachedUrl = u
        cachedAt = System.currentTimeMillis()
    }

    private fun liveUrl(): String? {
        val u = cachedUrl ?: return null
        if (System.currentTimeMillis() - cachedAt > ExternalDownloaderPolicy.URL_TTL_MS) return null
        return u
    }

    private fun describePkg(): String = ExternalDownloaderPolicy.describe(true, ExternalDownloaderPolicy.packageName())

    private fun toast(ctx: Context, msg: String) {
        main.post {
            runCatching { Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show() }
        }
    }

    private fun register(site: Int, sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        val ok = HookRegistry.register(F, site, sig, resolved, armed, reason)
        statuses[site] = when {
            !ok -> "DUP"
            armed -> "ARMED"
            else -> "MISSED"
        }
    }

    /** 宿主 `DashVideo` 的取地址方法名（与 `NolockOrientationPolicy` 里的宽高方法同族）。 */
    private const val GET_BASE_URL = "getBaseUrl"
    private const val GET_BACKUP_URL_LIST = "getBackupUrlList"
}
