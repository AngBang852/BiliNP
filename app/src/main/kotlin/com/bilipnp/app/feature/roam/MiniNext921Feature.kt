package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.framework.HostVersion
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 9.21.0 only: let the host fetch, display and manually play its suggestions. Intercept only the
 * mini player's automatic dispatch to an item actually produced by its recommendation mapper.
 */
internal object MiniNext921Feature {
    private const val SITE = 178
    private const val FEATURE = HookRegistry.FEATURE_ROAM
    private const val SESSION = "com.bilibili.ship.theseus2.miniplayer.MiniPlayerPlaybackSession"
    private const val PROVIDER = "kntr.common.dionysus.vod.common.BiliVodStateProvider"
    private const val FLOW = "kotlinx.coroutines.flow.MutableStateFlow"
    private const val MANAGER = "com.bilibili.mini.player.biz.a"
    private const val CARD_CONTEXT = "tv.danmaku.video.bilicardplayer.ICardPlayerContext"
    private const val PLAYABLE = "tv.danmaku.biliplayerv2.service.Video\$PlayableParams"
    private const val RELATED_PROTO = "com.bapis.bilibili.app.view.v1.Relate"
    private const val GEMINI_PARAMS = "com.bilibili.app.gemini.base.player.GeminiCommonPlayableParams"
    private val legacyMappers = listOf(
        "com.bilibili.ship.theseus.miniplayer.ai.a",
        "com.bilibili.app.comm.ugc.miniplayer.common.a",
    )
    private val modernItems = MiniNextRelatedItems()
    private val legacyItems = MiniNextRelatedItems()
    private val completingLegacyManager = ThreadLocal<Any>()

    fun install(xp: XposedInterface, cl: ClassLoader, version: HostVersion) {
        if (!MiniNext921Policy.supports(version)) return
        installTheseus2(xp, cl)
        installLegacy(xp, cl)
    }

    private fun enabled() = RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_DM_NO_AUTO_NEXT)

    private fun installTheseus2(xp: XposedInterface, cl: ClassLoader) {
        arm(xp, "theseus2.related-mapper", {
            cl.type("l7n1").method("a", cl.type("w7q2"), true, cl.type("com.bapis.bilibili.app.view.v1.x2"), cl.type("w7q2"))
        }) { chain -> chain.proceed()?.also(modernItems::record) }

        // classes18.dex: playNext passes $auto; completion/replay use the same dispatch. Only
        // an explicitly automatic call targeting a tagged queue entry may be stopped.
        var target: (Any, Int) -> Any? = { _, _ -> null }
        var pause: (Any) -> Unit = {}
        arm(xp, "theseus2.dispatch", {
            val session = cl.type(SESSION)
            val provider = cl.type(PROVIDER)
            val flow = cl.type(FLOW)
            val queue = session.field("X", flow)
            val currentIndex = session.field("Y", flow)
            val listenMode = session.field("f", Boolean::class.javaPrimitiveType!!)
            val providerField = session.field("g", provider)
            val getValue = flow.getMethod("getValue").also { check(it.returnType == Any::class.java) }
            val pauseMethod = provider.method("r", Void.TYPE, false)
            target = { owner, index ->
                val current = getValue.invoke(currentIndex.get(owner)) as? Int
                if (listenMode.getBoolean(owner) || !MiniNext921Policy.changesItem(current, index)) null
                else (getValue.invoke(queue.get(owner)) as? List<*>)?.getOrNull(index)
            }
            pause = { owner -> pauseMethod.invoke(providerField.get(owner)) }
            session.method(
                "n", Void.TYPE, true, session, Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!,
                Long::class.javaPrimitiveType!!, Boolean::class.javaObjectType, Int::class.javaPrimitiveType!!,
            )
        }) { chain ->
            val blocked = runCatching {
                val automatic = MiniNext921Policy.theseus2Automatic(chain.getArg(4) as? Boolean, chain.getArg(5) as Int)
                val owner = chain.getArg(0) ?: return@runCatching false
                val index = chain.getArg(1) as Int
                if (!(enabled() && automatic)) return@runCatching false
                val related = target(owner, index) in modernItems
                if (!MiniNext921Policy.shouldSuppress(true, automatic, related)) return@runCatching false
                pause(owner) // Same pause operation as the host's mini-player completion branch.
                true
            }.getOrDefault(false)
            if (blocked) null else chain.proceed()
        }
    }

    private fun installLegacy(xp: XposedInterface, cl: ClassLoader) {
        for (owner in legacyMappers) {
            arm(xp, "$owner.related-mapper", {
                cl.type(owner).method("b", cl.type(GEMINI_PARAMS), true, cl.type(RELATED_PROTO), cl.type(PLAYABLE))
            }) { chain -> chain.proceed()?.also(legacyItems::record) }
        }

        // classes15.dex: only the mini manager's completion callback opens this synchronous scope.
        // UI/media next calls p() directly, and use the same queue without this scope.
        var managerOf: (Any) -> Any? = { null }
        arm(xp, "legacy.completion", {
            val listener = cl.type("$MANAGER\$c")
            val managerField = listener.field("a", cl.type(MANAGER))
            managerOf = { managerField.get(it) }
            listener.method("onCompleted", Void.TYPE, false, cl.type(CARD_CONTEXT))
        }) { chain ->
            val manager = runCatching { chain.thisObject?.let(managerOf) }.getOrNull()
            if (manager == null) chain.proceed() else {
                val previous = completingLegacyManager.get()
                completingLegacyManager.set(manager)
                try {
                    chain.proceed()
                } finally {
                    if (previous == null) completingLegacyManager.remove() else completingLegacyManager.set(previous)
                }
            }
        }

        var target: (Any, Int) -> Any? = { _, _ -> null }
        var fromAutoPlay: (Any) -> Int? = { null }
        arm(xp, "legacy.dispatch", {
            val manager = cl.type(MANAGER)
            val queue = manager.field("a", List::class.java)
            val sessionType = cl.type("ebn1")
            val activeSession = manager.field("l", sessionType)
            val intType = Int::class.javaPrimitiveType!!
            val boolType = Boolean::class.javaPrimitiveType!!
            val listenMode = sessionType.field("h", boolType)
            val currentIndex = manager.method("m", intType, false)
            val getFromAutoPlay = cl.type(PLAYABLE).getMethod("getFromAutoPlay").also { check(it.returnType == intType) }
            target = { owner, index ->
                val session = activeSession.get(owner)
                if (session == null || listenMode.getBoolean(session) ||
                    !MiniNext921Policy.changesItem(currentIndex.invoke(owner) as? Int, index)) null
                else (queue.get(owner) as? List<*>)?.getOrNull(index)
            }
            fromAutoPlay = { getFromAutoPlay.invoke(it) as? Int }
            manager.method("d", Void.TYPE, false, intType, intType, intType, boolType, boolType, boolType, boolType)
        }) { chain ->
            val blocked = runCatching {
                val owner = chain.thisObject ?: return@runCatching false
                val inCompletion = owner === completingLegacyManager.get()
                if (!(enabled() && inCompletion)) return@runCatching false
                val item = target(owner, chain.getArg(2) as Int) ?: return@runCatching false
                val automatic = MiniNext921Policy.legacyAutomatic(inCompletion, fromAutoPlay(item))
                MiniNext921Policy.shouldSuppress(true, automatic, item in legacyItems)
            }.getOrDefault(false)
            if (blocked) null else chain.proceed()
        }
    }

    private fun arm(
        xp: XposedInterface,
        label: String,
        resolve: () -> Method,
        intercept: (XposedInterface.Chain) -> Any?,
    ) {
        val method = runCatching(resolve)
        val hook = method.mapCatching {
            xp.hook(it).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(FEATURE, SITE, label)).intercept { chain -> intercept(chain) }
        }
        val reason = if (hook.isSuccess) "$label on ${method.getOrThrow().declaringClass.name}#${method.getOrThrow().name}"
        else "$label: ${hook.exceptionOrNull()?.javaClass?.simpleName}"
        HookRegistry.register(FEATURE, SITE, label, method.isSuccess, hook.isSuccess, reason)
        Logger.i("roam", "mini_next_921 ${if (hook.isSuccess) "ARMED" else "MISSED"} $reason")
    }

    private fun ClassLoader.type(name: String): Class<*> = Class.forName(name, false, this)

    private fun Class<*>.method(name: String, result: Class<*>, static: Boolean, vararg params: Class<*>): Method =
        getDeclaredMethod(name, *params).apply {
            check(returnType == result && Modifier.isStatic(modifiers) == static)
            isAccessible = true
        }

    private fun Class<*>.field(name: String, exactType: Class<*>) = getDeclaredField(name).apply {
        check(type == exactType && !Modifier.isStatic(modifiers))
        isAccessible = true
    }
}
