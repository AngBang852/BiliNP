package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface

/**
 * 批次8 · A 区：**下载权限 + 小窗**（上游 `allow_download` / `fix_download` / `allow_mini_play`）。
 *
 * ## 上游语义（逐行核对）
 * - `biliroaming\D0.java:31-38`（case 0/1/2）：在番剧/UGC/Unite 三处 playurl 请求上，
 *   读请求对象的 `getDownload()`，`allow_download` 开且 `>=1` 时把 `setDownload(0)` + `setFnval(4048)`
 *   + `setFourk(true)` —— 即「把下载权限位改成允许，并顺手抬清晰度」。
 * - `biliroaming\E0.java:31-33`：另一处（`getVod()`）同义。
 * - `biliroaming\C0161h6.java:1032`：`main_func && allow_mini_play` 时，
 *   钩 `PlayConfig$PlayMenuConfig` 的两个构造（`(Z, PlayConfigType)` / `(Z, PlayConfigType, List)`），
 *   若构造的类型就是 `MINIPLAYER` 就把「可用」位（`args[0]`）改成 `true`。
 *
 * ## 7.4.0 为什么不照抄「改 protobuf 请求」
 * 上游改的是请求对象（`getDownload/getFnval/setDownload`）。7.4.0 上：
 * - `getFnval` **全 18 dex 0 命中**（`fnval` 只剩 protobuf 请求 `Builder.setFnval` 与 media resolver 内部参数），
 *   ⇒ 无法在「请求已构造好的对象」上复现上游那套读写；
 * - `download` 权限在 7.4.0 落到**实体层**：番剧季 `BangumiUniformSeason$b0.d`（gson `allow_download`）
 *   与 UGC `BiliVideoDetail$Rights.mCanDownload`（来自 protobuf `app.archive.v1.Rights`）。
 *
 * 所以本模块改钩**判定入口**（只放行、不夺权，比改反序列化稳定）：
 * - 番剧：`com.bilibili.bangumi.ui.page.detail.helper.i#G(BangumiUniformSeason)Z`
 *   （`smali15\...\helper\i.smali:166`，真实消费点 `DetailDownloadService.smali:984`）
 * - UGC：`tv.danmaku.bili.videopage.data.view.model.BiliVideoDetail#canDownload()Z`
 *   （`smali10\...\BiliVideoDetail.smali:507`，消费点 `ui\videodownload\download\e.smali:296`）
 *
 * ## 诚实边界
 * - `fix_download`（解除版权番剧下载**限速**）在 7.4.0 **无对应字段**：T2 审计证明离线下载没有
 *   独立的限速/分片字段（`download_speed`/`segment_size` 命中的全是 ijkplayer P2P 播放器键），
 *   真实吞吐控制点只有并发数（见 `DownloadThreadFeature`）。故本键**只登记、不装钩**。
 * - `only_vip_download`（`BangumiUniformSeason$b0.e`）仍由宿主决定：本模块不碰，免得把
 *   「充会员才能下」变成误导。
 */
internal object DownloadRightsFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    internal const val SITE_BANGUMI = 37
    internal const val SITE_UGC = 38
    internal const val SITE_MINI_PLAY = 39

    internal const val SIG_BANGUMI = "roam.allow_download(bangumi helper.i.G)"
    internal const val SIG_UGC = "roam.allow_download(BiliVideoDetail.canDownload)"
    internal const val SIG_MINI_PLAY = "roam.allow_mini_play(PlayMenuConfig ctor)"

    /** 宿主小窗菜单配置类（7.4.0 未混淆，见 `smali3\com\bilibili\lib\media\resource\PlayConfig$PlayMenuConfig.smali`）。 */
    internal const val HOST_MENU_CONFIG = "com.bilibili.lib.media.resource.PlayConfig\$PlayMenuConfig"

    /** 宿主菜单类型枚举类。 */
    internal const val HOST_MENU_TYPE = "com.bilibili.lib.media.resource.PlayConfig\$PlayConfigType"

    internal fun allowDownloadOn(): Boolean = Prefs.bool(Prefs.K_ROAM_ALLOW_DOWNLOAD)
    internal fun allowMiniPlayOn(): Boolean = Prefs.bool(Prefs.K_ROAM_ALLOW_MINI_PLAY)
    internal fun mainFuncOn(): Boolean = Prefs.bool(Prefs.K_ROAM_MAIN_FUNC)

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val roamOn = RoamFeature.enabled()
        if (!roamOn || !(allowDownloadOn() || allowMiniPlayOn())) {
            registerBoth(
                resolved = true,
                armed = false,
                reason = "roam master/feature off or both allow_download/allow_mini_play off (gate)",
            )
            return
        }

        installBangumiRights(xp, cl)
        installUgcRights(xp, cl)
        installMiniPlay(xp, cl)

        Logger.i("roam", "download_rights state allow_download=${allowDownloadOn()} " +
            "allow_mini_play=${allowMiniPlayOn()} main_func=${mainFuncOn()}")
        Logger.i("roam", HookRegistry.report())
    }

    private fun registerBoth(resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE_BANGUMI, SIG_BANGUMI, resolved, armed, reason)
        HookRegistry.register(F, SITE_UGC, SIG_UGC, resolved, armed, reason)
        HookRegistry.register(F, SITE_MINI_PLAY, SIG_MINI_PLAY, resolved, armed, reason)
    }

    /** 番剧季详情的「是否可下载」判定：宿主说不行为假时，开关开着才翻成真。 */
    private fun installBangumiRights(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(UnlockPolicy.BANGUMI_RIGHTS_HELPER, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(
                F, SITE_BANGUMI, SIG_BANGUMI, resolved = false, armed = false,
                reason = "host class ${UnlockPolicy.BANGUMI_RIGHTS_HELPER} not found",
            )
            return
        }
        val method = CompatReflect.findMethod(cls, UnlockPolicy.BANGUMI_RIGHTS_METHOD, 1)
        if (method == null) {
            HookRegistry.register(
                F, SITE_BANGUMI, SIG_BANGUMI, resolved = false, armed = false,
                reason = "method ${UnlockPolicy.BANGUMI_RIGHTS_METHOD}(1-arg) not found on host class",
            )
            return
        }
        runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_BANGUMI, SIG_BANGUMI))
                .intercept { chain ->
                    val host = chain.proceed() as? Boolean ?: false
                    if (UnlockPolicy.downloadAllowed(on = allowDownloadOn(), hostAllows = host)) {
                        Logger.d("roam", "allow_download: bangumi rights forced true")
                        true
                    } else {
                        host
                    }
                }
        }.onSuccess {
            HookRegistry.register(
                F, SITE_BANGUMI, SIG_BANGUMI, resolved = true, armed = true,
                reason = "download rights allow-listed (host remains authoritative when the switch is off)",
            )
        }.onFailure {
            HookRegistry.register(
                F, SITE_BANGUMI, SIG_BANGUMI, resolved = true, armed = false,
                reason = "hook() rejected by framework: ${it.javaClass.simpleName}",
            )
        }
    }

    /** UGC 视频详情：`canDownload()` 恒真（开关开时）。 */
    private fun installUgcRights(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(UnlockPolicy.UGC_DETAIL_CLASS, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(
                F, SITE_UGC, SIG_UGC, resolved = false, armed = false,
                reason = "host class ${UnlockPolicy.UGC_DETAIL_CLASS} not found",
            )
            return
        }
        val method = CompatReflect.findMethod(cls, UnlockPolicy.UGC_CAN_DOWNLOAD_METHOD, 0)
        if (method == null) {
            HookRegistry.register(
                F, SITE_UGC, SIG_UGC, resolved = false, armed = false,
                reason = "method ${UnlockPolicy.UGC_CAN_DOWNLOAD_METHOD}() not found on host class",
            )
            return
        }
        runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_UGC, SIG_UGC))
                .intercept { chain ->
                    val host = chain.proceed() as? Boolean ?: false
                    if (UnlockPolicy.downloadAllowed(on = allowDownloadOn(), hostAllows = host)) {
                        Logger.d("roam", "allow_download: ugc canDownload forced true")
                        true
                    } else {
                        host
                    }
                }
        }.onSuccess {
            HookRegistry.register(
                F, SITE_UGC, SIG_UGC, resolved = true, armed = true,
                reason = "ugc detail download flag allow-listed",
            )
        }.onFailure {
            HookRegistry.register(
                F, SITE_UGC, SIG_UGC, resolved = true, armed = false,
                reason = "hook() rejected by framework: ${it.javaClass.simpleName}",
            )
        }
    }

    /** 小窗：`PlayConfig$PlayMenuConfig` 构造时，若类型是 MINIPLAYER 就把可用位改真。 */
    private fun installMiniPlay(xp: XposedInterface, cl: ClassLoader) {
        val typeCls = runCatching { Class.forName(HOST_MENU_TYPE, false, cl) }.getOrNull()
        val configCls = runCatching { Class.forName(HOST_MENU_CONFIG, false, cl) }.getOrNull()
        if (typeCls == null || configCls == null) {
            HookRegistry.register(
                F, SITE_MINI_PLAY, SIG_MINI_PLAY, resolved = false, armed = false,
                reason = "host menu config classes not found ($HOST_MENU_CONFIG / $HOST_MENU_TYPE)",
            )
            return
        }
        val ctors = configCls.declaredConstructors.filter { ctor ->
            ctor.parameterCount >= 2 &&
                ctor.parameterTypes[0] == Boolean::class.javaPrimitiveType &&
                ctor.parameterTypes[1] == typeCls
        }
        if (ctors.isEmpty()) {
            HookRegistry.register(
                F, SITE_MINI_PLAY, SIG_MINI_PLAY, resolved = false, armed = false,
                reason = "no (boolean, $HOST_MENU_TYPE[, List]) constructor found",
            )
            return
        }
        var armed = 0
        for (ctor in ctors) {
            val tag = "$SIG_MINI_PLAY/${ctor.parameterCount}"
            runCatching {
                xp.hook(ctor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_MINI_PLAY, tag))
                    .intercept { chain ->
                        val args = chain.args
                        val typeName = (args.getOrNull(1) as? Enum<*>)?.name
                            ?: args.getOrNull(1)?.javaClass?.simpleName
                        if (UnlockPolicy.miniPlayForced(mainFuncOn(), allowMiniPlayOn(), typeName)) {
                            val patched = args.toMutableList()
                            patched[0] = true
                            Logger.d("roam", "allow_mini_play: ${ctor.parameterCount}-arg ctor enabled")
                            chain.proceed(patched.toTypedArray())
                        } else {
                            chain.proceed()
                        }
                    }
                armed++
                HookRegistry.register(
                    F, SITE_MINI_PLAY, tag, resolved = true, armed = true,
                    reason = "MINIPLAYER menu entry allow-listed (${ctor.parameterCount}-arg ctor)",
                )
            }.onFailure {
                HookRegistry.register(
                    F, SITE_MINI_PLAY, tag, resolved = true, armed = false,
                    reason = "hook() rejected by framework: ${it.javaClass.simpleName}",
                )
            }
        }
        Logger.i("roam", "allow_mini_play: $armed/${ctors.size} constructor(s) armed")
    }
}
