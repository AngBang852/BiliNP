package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.BvConverter
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
import java.lang.reflect.Method
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/** 9.20: read the UGC identity when the real player accepts a source, not when a prefetch replies. */
internal object UniteSponsorPlayer {
    private const val F = HookRegistry.FEATURE_SPONSOR
    private const val PLAYER = "it02"
    /**
     * 当前宿主的播放器实现类。
     *
     * R8 每个版本都会重排短名：9.21 是 `cc02`，9.24 换成 `je22`，9.25 换成 `iw32`，
     * 9.26 换成 `nf42`（127/128 个方法签名与 9.25 的 iw32 一致，唯一差异仍是
     * `getStartStreamIdSelector` 的返回类型改名）。按 `getMediaResource`
     * 是否存在挑选，避免短名被复用后挂到别的类上。
     */
    private val CURRENT_HOST_PLAYERS = listOf("nf42", "iw32", "je22", "cc02")
    private const val RESOURCE = "com.bilibili.lib.media.resource.MediaResource"
    private const val EXTRA = "com.bilibili.lib.media.resource.ExtraInfo"
    private const val SOURCE = "$EXTRA\$SourceInfo"
    private const val PARAMS = "tv.danmaku.videoplayer.coreV2.transformer.MediaItemParams"
    private const val ITEM = "tv.danmaku.videoplayer.coreV2.MediaItem"

    @Volatile private var armed = false
    @Volatile private var source: ActiveSource? = null
    private val progressPending = AtomicBoolean()
    private var lastCheckAt = 0L // main thread only
    private class PendingSource(player: Any, media: Any) {
        val player = WeakReference(player)
        val media = WeakReference(media)
    }
    @Volatile private var pendingSource: PendingSource? = null
    private var readActiveResource: ((Any, Any?) -> Boolean)? = null

    /** Used only by the foreground details page. The verified source and seek stay on the same player. */
    fun sampleForeground(checkPosition: Boolean) {
        val pending = pendingSource
        if (pending != null) {
            val player = pending.player.get()
            val media = pending.media.get()
            if (player == null || media == null) {
                if (pendingSource === pending) pendingSource = null
            } else if (readActiveResource?.invoke(player, media) == true) {
                if (pendingSource === pending) pendingSource = null
            } else return
        } else {
            source?.takeIf { it.duration <= 0 }?.player?.get()?.let { readActiveResource?.invoke(it, null) }
        }
        val current = source ?: return
        val player = current.player.get() ?: return
        if (!checkPosition) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastCheckAt < 150L) return
        lastCheckAt = now
        val ms = runCatching { (PlayerHook.positionGetter?.invoke(player) as? Number)?.toLong() }.getOrNull() ?: return
        if (ms >= 0L) {
            current.position = ms
            SponsorFeature.onUnitePosition(player, ms)
        }
    }

    private class ActiveSource(player: Any, val bvid: String, val cid: Long, val duration: Long) {
        val player = WeakReference(player)
        @Volatile var position = -1L
    }

    fun install(xp: IHookBridge, cl: ClassLoader, currentHost: Boolean = false): Boolean = runCatching {
        fun host(name: String) = Class.forName(name, false, cl)
        val player = host(
            if (currentHost) {
                CURRENT_HOST_PLAYERS.firstOrNull { name ->
                    runCatching { host(name).getMethod("getMediaResource") }.isSuccess
                } ?: "cc02"
            } else {
                PLAYER
            },
        )
        val resource = host(RESOURCE)
        val params = host(PARAMS)
        val fromResource = resource.getMethod("getExtraInfo")
        val fromExtra = host(EXTRA).getMethod("getSourceInfo")
        val sourceType = host(SOURCE)
        val aidField = sourceType.getDeclaredField("a").apply { isAccessible = true }
        val cidField = sourceType.getDeclaredField("b").apply { isAccessible = true }
        val kindField = sourceType.getDeclaredField("c").apply { isAccessible = true }
        val duration = resource.getMethod("getTimelength")
        val currentResource = player.getMethod("getMediaResource")
        val position = player.getDeclaredMethod("getCurrentPosition")
        val seek = player.getDeclaredMethod("seekTo", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
        val resourceMethods = listOf(
            player.getDeclaredMethod("setMediaResource", resource, Boolean::class.javaPrimitiveType, params),
            player.getDeclaredMethod("setMediaResource", host(ITEM), resource, Boolean::class.javaPrimitiveType, params),
        )
        val remove = player.getDeclaredMethod("removeCurrentSource")
        fun state(name: String) = player.methods.firstOrNull { it.name == name && it.parameterCount == 0 }
        PlayerHook.bindVerifiedPlayer(seek, position, player.getMethod("getDuration"), state("getVolume"),
            player.methods.firstOrNull { it.name == "setVolume" && it.parameterTypes.contentEquals(arrayOf(Float::class.javaPrimitiveType)) })
        fun accept(self: Any, media: Any): Boolean {
            val extra = fromResource.invoke(media) ?: return false
            val info = fromExtra.invoke(extra) ?: return false
            val cid = cidField.getLong(info)
            val bvid = BvConverter.toBvid(aidField.getLong(info))
            if ((kindField.get(info) as? Enum<*>)?.name != "UGC" || cid <= 0L || bvid == null) return false
            val length = (duration.invoke(media) as? Number)?.toLong()?.takeIf { it > 0L }
                ?: (PlayerHook.durationGetter?.invoke(self) as? Number)?.toLong() ?: 0L
            val previous = source
            if (previous?.player?.get() === self && previous.bvid == bvid && previous.cid == cid && length <= previous.duration) return true
            val next = ActiveSource(self, bvid, cid, length)
            source = next
            SponsorFeature.runOnPlaybackMain {
                if (source === next) {
                    PlayerHook.lastPlayer = self
                    SponsorFeature.acceptUniteSource(bvid, cid, length)
                    Logger.i("sponsor", "unite media identity cid=$cid duration=$length")
                }
            }
            return true
        }
        readActiveResource = { self, expected ->
            runCatching {
                val media = currentResource.invoke(self)
                media != null && (expected == null || expected === media) && accept(self, media)
            }.getOrDefault(false)
        }
        for ((index, method) in resourceMethods.withIndex()) {
            hook(xp, method, "unite.source/$index").intercept { chain ->
                val result = chain.proceed()
                if (armed && SponsorFeature.enabled()) runCatching {
                    val self = chain.thisObject ?: return@runCatching
                    val media = chain.getArg(index) ?: return@runCatching
                    val pending = if (currentHost) PendingSource(self, media).also { pendingSource = it } else null
                    if (currentResource.invoke(self) === media && accept(self, media) && pendingSource === pending) pendingSource = null
                }.onFailure { Logger.d("sponsor", "unite source: ${it.javaClass.simpleName}") }
                result
            }
        }
        hook(xp, remove, "unite.source/remove").intercept { chain ->
            val result = chain.proceed()
            val pending = pendingSource
            if (pending?.player?.get() === chain.thisObject && pendingSource === pending) pendingSource = null
            val active = source
            if (armed && active != null && active.player.get() === chain.thisObject) {
                source = null
                SponsorFeature.runOnPlaybackMain {
                    if (source == null) SponsorFeature.clearUniteSource()
                }
            }
            result
        }
        hook(xp, position, "unite.position").intercept { chain ->
            val result = chain.proceed()
            val active = source
            if (armed && active != null && active.player.get() === chain.thisObject && SponsorFeature.hasPlaybackWork()) {
                val ms = (result as? Number)?.toLong() ?: -1L
                if (ms >= 0L && ms != active.position) {
                    active.position = ms
                    if (progressPending.compareAndSet(false, true)) SponsorFeature.postOnPlaybackMain {
                        progressPending.set(false)
                        val now = android.os.SystemClock.uptimeMillis()
                        if (source === active && now - lastCheckAt >= 150L) {
                            lastCheckAt = now
                            active.player.get()?.let { SponsorFeature.onUnitePosition(it, active.position) }
                        }
                    }
                }
            }
            result
        }
        armed = true
        Logger.i("sponsor", "unite media source and clock armed")
        true
    }.getOrElse {
        Logger.d("sponsor", "unite media bridge unavailable: ${it.javaClass.simpleName}")
        false
    }

    fun isCurrent(player: Any, bvid: String, cid: Long): Boolean {
        val current = source ?: return false
        return current.player.get() === player && current.cid == cid && current.bvid == bvid
    }

    private fun hook(xp: IHookBridge, method: Method, key: String) = xp.hook(method)
        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
        .setId(HookRegistry.makeId(F, 7, key))
}
