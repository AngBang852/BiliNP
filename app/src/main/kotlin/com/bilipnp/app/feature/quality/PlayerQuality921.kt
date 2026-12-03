package com.bilipnp.app.feature.quality

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.quality.PlayerQuality921Policy.Account
import com.bilipnp.app.feature.quality.PlayerQuality921Policy.Network
import com.bilipnp.app.feature.quality.PlayerQuality921Policy.Stream
import com.bilipnp.app.feature.quality.PlayerQuality921Policy.Surface
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/** Host 9210300: Theseus2 foreground/mini and legacy Theseus auto-start are distinct. */
internal object PlayerQuality921 {
    private const val F = HookRegistry.FEATURE_QUALITY
    private const val QUALITY = "com.bilibili.ship.theseus2.united.page.videoquality.QualityStrategyService"
    private const val MINI = "com.bilibili.ship.theseus2.miniplayer.MiniPlayerPlaybackSession\$resolve\$3\$1"
    private const val MEDIA = "kntr.common.dionysus.vod.ijk.b"
    private const val REPLY = "com.bapis.bilibili.app.playerunite.v1.KPlayViewUniteReply"
    private const val LEGACY = "com.bilibili.player.tangram.playercore.VideoQualityStrategy\$1"
    private const val LOG_INTERVAL_MS = 5_000L
    private val lastDiagnostic = java.util.concurrent.atomic.AtomicLongArray(4)

    private fun enabled() = Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_FEAT_QUALITY)

    private fun diagnostic(lane: Int, reason: String, original: Int? = null, chosen: Int? = null, cap: Int? = null) {
        val previous = lastDiagnostic.get(lane)
        val now = SystemClock.elapsedRealtime()
        if (previous != 0L && now - previous < LOG_INTERVAL_MS) return
        if (!lastDiagnostic.compareAndSet(lane, previous, now)) return
        val path = when (lane) { 0 -> "legacy"; 1 -> "half"; 2 -> "full"; else -> "mini" }
        Logger.i("quality", "9.21 member quality lane=$path reason=$reason start=$original chosen=$chosen cap=$cap")
    }

    fun install(xp: XposedInterface, cl: ClassLoader, context: Context) {
        // A missing/refactored Theseus2 class must not disable legacy playback support.
        installLegacyMember(xp, cl)
        installTheseus2(xp, cl, context)
    }

    private fun installLegacyMember(xp: XposedInterface, cl: ClassLoader) {
        val sig = "$LEGACY#invoke-DkVobPw"
        var resolved = false
        val result = runCatching {
            fun type(name: String) = Class.forName(name, false, cl)
            val args = type("few1")
            val mediaField = args.getField("c")
            val playableField = args.getField("d")
            val videoType = playableField.type.getMethod("getVideoType")
            val bizType = playableField.type.getMethod("getBizType")
            val playerField = args.getField("a")
            val supports = playerField.type.getMethod("supportQuality", Integer.TYPE)
            val media = mediaField.type
            val isDrm = media.getMethod("isDrm")
            val dash = media.getMethod("getDashResource")
            val tracks = dash.returnType.getField("a")
            val dashIndex = type("com.bilibili.lib.media.resource.DashMediaIndex")
            val dashQn = dashIndex.getField("a")
            val dashUrl = dashIndex.getField("c")
            val dashDrm = dashIndex.getField("n")
            val vodIndex = media.getField("mVodIndex")
            val indices = vodIndex.type.getField("mVodList")
            val index = type("com.bilibili.lib.media.resource.PlayIndex")
            val qn = index.getField("mQuality")
            val loginRequired = index.getField("mNeedLogin")
            val vipRequired = index.getField("mNeedVip")
            val watch = index.getField("canWatchReason")
            val limit = index.getField("limitWatchReason")
            val cutscene = index.getField("cutscene")
            val invalid = index.getField("qualityInvalid")
            val drm = index.getField("mDrmType")
            val playable = index.getMethod("isPlayable")
            val expired = index.getMethod("isExpired")
            val loggedIn = type("gh20").getDeclaredMethod("b")
            val accountInfo = type("com.bilibili.lib.accountinfo.BiliAccountInfo")
            val companion = accountInfo.getField("Companion")
            val getAccount = companion.type.getMethod("get")
            val isVip = accountInfo.getMethod("isEffectiveVip")
            val decision = type(LEGACY).getDeclaredMethod("invoke-DkVobPw", args, Integer.TYPE)
                .also { check(it.returnType == Integer.TYPE) }
            resolved = true
            xp.hook(decision).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 185, sig)).intercept { chain ->
                    val original = chain.proceed()
                    if (!enabled() || original !is Int) return@intercept original
                    val input = chain.getArg(0) ?: return@intercept original // constructor's null-media probe
                    val cap = chain.getArg(1) as? Int
                    runCatching {
                        val params = playableField.get(input)
                        val kind = params?.let { (bizType.invoke(it) as? Enum<*>)?.name }
                        if (params == null || (videoType.invoke(params) as? Enum<*>)?.name != "NORMAL" ||
                            (kind != "UGC" && kind != "PGC")) {
                            diagnostic(0, "unsupported_media", original, cap = cap)
                            return@runCatching original
                        }
                        val resource = mediaField.get(input)
                        if (resource == null || isDrm.invoke(resource) != false) {
                            diagnostic(0, "no_clear_media", original, cap = cap)
                            return@runCatching original
                        }
                        val account = Account(loggedIn.invoke(null) == true,
                            isVip.invoke(getAccount.invoke(companion.get(null))) == true)
                        if (!account.loggedIn) {
                            diagnostic(0, "ACCOUNT_INELIGIBLE", original, cap = cap)
                            return@runCatching original
                        }
                        val player = playerField.get(input) ?: return@runCatching original
                        val dashRes = dash.invoke(resource)
                        val dashByQn = (dashRes?.let { tracks.get(it) } as? Iterable<*>)
                            ?.filter { dashIndex.isInstance(it) }?.groupBy {
                                PlayerQuality921Policy.normalizeQn(dashQn.getInt(it))
                            }.orEmpty()
                        val available = mutableSetOf<Int>()
                        val streams = (vodIndex.get(resource)?.let { indices.get(it) } as? Iterable<*>)?.mapNotNull { item ->
                            if (!index.isInstance(item) || expired.invoke(item) != false ||
                                (drm.get(item) as? Enum<*>)?.name != "No") return@mapNotNull null
                            val quality = PlayerQuality921Policy.normalizeQn(qn.getInt(item))
                            val matching = dashByQn[quality].orEmpty()
                            // Match the host's DASH video list, never the audio list or a panel-only descriptor.
                            val hasDash = matching.isNotEmpty() && matching.all {
                                (dashDrm.get(it) as? Enum<*>)?.name == "No"
                            } && matching.any { (dashUrl.get(it) as? String)?.isNotBlank() == true }
                            val hasStream = if (matching.isEmpty()) playable.invoke(item) == true else hasDash
                            if (hasStream && supports.invoke(player, quality) == true) available += quality
                            PlayerQuality921Policy.fromHostMetadata(quality, loginRequired.getBoolean(item),
                                vipRequired.getBoolean(item), if (invalid.getBoolean(item)) 1 else 0,
                                (watch.get(item) as? Enum<*>)?.name,
                                (limit.get(item) as? Enum<*>)?.name == "LIMIT_WATCH_QN_REASON_DEFAULT",
                                (cutscene.get(item) as? String)?.isNotBlank() == true)
                        }
                        // `l.b` contributes the range supremum to PCSPlayableImpl.T's auto branch.
                        val choice = PlayerQuality921Policy.preferMember(
                            original, available, streams, account, cap)
                        diagnostic(0, choice.reason.name, original, choice.qn, cap)
                        choice.qn
                    }.getOrElse {
                        diagnostic(0, "reflection_fallback", original, cap = cap)
                        original
                    }
                }
        }
        HookRegistry.register(F, 185, sig, resolved, result.isSuccess,
            result.exceptionOrNull()?.javaClass?.simpleName ?: "legacy auto-start; present authorized streams only")
    }

    private fun installTheseus2(xp: XposedInterface, cl: ClassLoader, context: Context) {
        fun klass(name: String) = Class.forName(name, false, cl)
        val media = klass("$MEDIA\$b")
        val resource = media.getField("a")
        val quality = media.getField("c")
        val copy = media.getDeclaredMethod("b", media, klass("qnr0"), Integer.TYPE,
            klass("kotlin.ranges.ClosedRange"),
            klass("kntr.common.dionysus.vod.common.data.IJKPlayingMediaParserKt\$dashResourceUpdaterFromPlayView\$1"),
            Map::class.java, Integer.TYPE)
        val dash = klass("mlz1")
        val dashTracks = dash.getField("c")
        val dashDrm = dash.getField("e")
        val dashTrack = klass("hp50")
        val dashUrl = dashTrack.getField("a")
        val dashQn = dashTrack.getField("b")
        val progressive = klass("plz1")
        val progressiveGroups = progressive.getField("a")
        val progressiveTracks = klass("ype2").getField("a")
        val progressiveTrack = klass("upe2")
        val progressiveUrl = progressiveTrack.getField("d")
        val progressiveQn = progressiveTrack.getField("f")
        val replyType = klass(REPLY)
        val vod = replyType.getMethod("getVodInfo")
        val streamList = vod.returnType.getMethod("getStreamList")
        val streamInfo = klass("com.bapis.bilibili.playershared.a1").getMethod("getStreamInfo")
        val infoType = streamInfo.returnType
        val streamQn = infoType.getMethod("getQuality")
        val loginRequired = infoType.getMethod("getNeedLogin")
        val vipRequired = infoType.getMethod("getNeedVip")
        val error = infoType.getMethod("getErrCode")
        val errorCode = error.returnType.getMethod("getValue")
        val watch = infoType.getMethod("getCanWatchQnReason")
        val watchName = watch.returnType.getMethod("getName")
        val limit = infoType.getMethod("getLimitWatchReason")
        val limitValue = limit.returnType.getMethod("getValue")
        val cutscene = infoType.getMethod("getCutscene")
        val accountStore = klass("kntr.base.account.KAccountStoreKt").getMethod("getAccountHolder")
        val accountState = accountStore.returnType.getMethod("getCurrentState")
        val logged = klass("kntr.base.account.AccountState\$Logged")
        val userInfo = logged.getMethod("getUserInfo")
        val vipInfo = userInfo.returnType.getMethod("getVip")
        val vipStatus = vipInfo.returnType.getMethod("getStatus")
        val connectivity = context.getSystemService(ConnectivityManager::class.java)

        fun network(): Network = runCatching {
            val active = connectivity?.activeNetwork ?: return Network.UNKNOWN
            val caps = connectivity.getNetworkCapabilities(active) ?: return Network.UNKNOWN
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Network.WIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Network.MOBILE
                else -> Network.UNKNOWN
            }
        }.getOrDefault(Network.UNKNOWN)

        fun account(): Account {
            val state = accountState.invoke(accountStore.invoke(null))
            if (!logged.isInstance(state)) return Account(false, false)
            val user = userInfo.invoke(state) ?: return Account(true, false)
            val vip = vipInfo.invoke(user) ?: return Account(true, false)
            return Account(true, vipStatus.invoke(vip) == 1)
        }

        fun available(result: Any): List<Int> {
            fun tracks(items: Any?, url: java.lang.reflect.Field, qn: java.lang.reflect.Field) =
                (items as? Iterable<*>)?.mapNotNull {
                    if (it != null && (url.get(it) as? String)?.isNotBlank() == true) qn.getInt(it) else null
                }.orEmpty()
            val source = resource.get(result) ?: return emptyList()
            return when {
                dash.isInstance(source) && dashDrm.get(source) == null -> tracks(dashTracks.get(source), dashUrl, dashQn)
                progressive.isInstance(source) -> (progressiveGroups.get(source) as? Iterable<*>)?.flatMap {
                    if (it != null) tracks(progressiveTracks.get(it), progressiveUrl, progressiveQn) else emptyList()
                }.orEmpty()
                else -> emptyList()
            }
        }

        fun select(result: Any?, reply: Any?, surface: Surface): Any? {
            if (!media.isInstance(result) || result == null) return result
            if (!replyType.isInstance(reply)) return result
            val target = PlayerQuality921Policy.target(surface, network(),
                Prefs.string(Prefs.K_ROAM_QN_HALF), Prefs.string(Prefs.K_ROAM_QN_FULL_WIFI),
                Prefs.string(Prefs.K_ROAM_QN_FULL_MOBILE), Prefs.string(Prefs.K_ROAM_QN_MINI))
                ?: return result
            val video = vod.invoke(reply) ?: return result
            val streams = (streamList.invoke(video) as? Iterable<*>)?.mapNotNull { stream ->
                if (!streamInfo.declaringClass.isInstance(stream)) return@mapNotNull null
                val info = streamInfo.invoke(stream) ?: return@mapNotNull null
                val rawError = error.invoke(info) ?: return@mapNotNull null
                val watchReason = watch.invoke(info)?.let { watchName.invoke(it) as? String }
                val limitReason = limit.invoke(info)?.let { limitValue.invoke(it) as? Int }
                PlayerQuality921Policy.fromHostMetadata(streamQn.invoke(info) as Int,
                    loginRequired.invoke(info) as Boolean, vipRequired.invoke(info) as Boolean,
                    errorCode.invoke(rawError) as Int, watchReason, limitReason == 0,
                    (cutscene.invoke(info) as? String)?.isNotBlank() == true)
            }
            val original = quality.getInt(result)
            val available = available(result)
            val account = account()
            val chosen = PlayerQuality921Policy.select(
                original, available, streams, account, target, preferVip = false, explicit = false)
            if (chosen == original) return result
            // Copy only the start QN, preserving the actual media, updater, ABR range and callbacks.
            val updated = copy.invoke(null, result, null, chosen, null, null, null, 0x3b)
            if (updated != null) Logger.d("quality", "9.21 default qn $surface: $original -> $chosen")
            return updated ?: result
        }

        fun hook(site: Int, sig: String, resolve: () -> Method,
                 apply: (XposedInterface.Chain, Any?) -> Any?) {
            var resolved = false
            val result = runCatching {
                val method = resolve()
                resolved = true
                xp.hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, site, sig)).intercept { chain ->
                        val original = chain.proceed()
                        if (!Prefs.bool(Prefs.K_MASTER) || !Prefs.bool(Prefs.K_FEAT_QUALITY)) original
                        else runCatching { apply(chain, original) }.getOrDefault(original)
                    }
            }
            HookRegistry.register(F, site, sig, resolved, result.isSuccess,
                result.exceptionOrNull()?.javaClass?.simpleName ?: "local default QN; entitlement unchanged")
        }

        hook(183, "$QUALITY#d", {
            klass(QUALITY).getDeclaredMethod("d", media, klass("duy2"), java.lang.Boolean.TYPE)
                .also { check(it.returnType == media) }
        }) { chain, original ->
            if (chain.getArg(2) != false) return@hook original // explicit/manual quality selection
            val service = chain.thisObject ?: return@hook original
            val screenField = service.javaClass.getField("f")
            val repo = screenField.get(service) ?: return@hook original
            val mode = screenField.type.getMethod("f").invoke(repo) ?: return@hook original
            val surface = when ((mode.javaClass.getField("b").get(mode) as? Enum<*>)?.name) {
                "HalfScreen" -> Surface.HALF
                "Fullscreen" -> Surface.FULL
                else -> return@hook original
            }
            select(original, service.javaClass.getField("w").get(service), surface)
        }
        hook(184, "$MINI#resolve", {
            klass(MINI).getDeclaredMethod("invokeSuspend\$lambda\$0", klass("bbn1"), klass("rwz1"), klass(MEDIA))
                .also { check(it.returnType == klass(MEDIA)) }
        }) { chain, original ->
            val params = chain.getArg(1) ?: return@hook original
            if (params.javaClass.getMethod("a").invoke(params) != true) return@hook original
            val strategy = chain.getArg(0) ?: return@hook original
            val holder = strategy.javaClass.getField("b").get(strategy) ?: return@hook original
            if (holder.javaClass.getField("a").getBoolean(holder)) return@hook original
            select(original, holder.javaClass.getMethod("d").invoke(holder), Surface.MINI)
        }
    }
}
