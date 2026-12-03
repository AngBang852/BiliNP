package com.bilipnp.app.feature.compat

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 9.21.0 (9210300), classes31.dex: setItemOptions()V builds and sends the IJK option bundle
 * synchronously. With mEnableDecodeSwitch enabled it emits decoder-type=0 and enables the
 * decoder race regardless of mEnableHwCodec; otherwise the hardware flag selects 0 (HW)
 * or 1 (SW) for clear SDR. fillMediaCodecOptions reads the same flag for codec options.
 * Unlike the legacy hook, both flags are scoped to this call and then restored.
 */
internal object DecodeMode921 {
    private const val FEATURE = HookRegistry.FEATURE_COMPAT
    private const val SIG = "DecodeMode921(IjkMediaPlayerItem.setItemOptions)"
    private const val ASSET_CLASS = "tv.danmaku.ijk.media.player.IjkMediaAsset"
    // IjkDrmUtils$DrmType.DRM_DEFAULT.getValue() in the verified 9210300 APK.
    private const val CLEAR_DRM_TYPE = 0

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val site = DecodeModePolicy.SITE
        val resolution = runCatching {
            fun type(name: String) = Class.forName(name, false, cl)
            Bindings.resolve(
                type(DecodeModePolicy.MEDIA_ITEM_CLASS),
                type(DecodeModePolicy.PARAMS_CLASS),
                type(ASSET_CLASS),
            )
        }
        val bindings = resolution.getOrNull()
        if (bindings == null) {
            HookRegistry.register(FEATURE, site, SIG, false, false,
                "9.21 decoder anchor not resolved: ${resolution.exceptionOrNull()?.message}")
            return
        }
        val hook = runCatching {
            xp.hook(bindings.setItemOptions)
                .setId(HookRegistry.makeId(FEATURE, site, SIG))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    if (!CompatFeature.enabled()) chain.proceed()
                    else bindings.withOptions(chain.thisObject, DecodeModePolicy.currentMode()) { chain.proceed() }
                }
        }
        HookRegistry.register(FEATURE, site, SIG, true, hook.isSuccess,
            hook.exceptionOrNull()?.let { "9.21 decoder hook failed: ${it.javaClass.simpleName}" }
                ?: "9.21 IjkMediaPlayerItem#setItemOptions()V (scoped decoder options)")
    }

    internal class Bindings private constructor(
        val setItemOptions: Method,
        private val paramsField: Field,
        private val assetField: Field,
        private val isLive: Method,
        private val getDrmType: Method,
        private val getStreamList: Method,
        private val hdrType: Field,
        private val specialModes: List<Field>,
        private val hardware: Field,
        private val race: Field,
    ) {
        private fun canOverride(item: Any, params: Any): Boolean {
            if (isLive.invoke(item) != false || hdrType.getInt(params) != 0 ||
                specialModes.any { it.getBoolean(params) }
            ) return false
            val asset = assetField.get(item) ?: return false
            // getDrmType() alone also returns DEFAULT when the stream list is absent.
            val streams = getStreamList.invoke(asset) as? List<*> ?: return false
            return streams.isNotEmpty() && streams.none { it == null } &&
                getDrmType.invoke(asset) == CLEAR_DRM_TYPE
        }

        fun <T> withOptions(item: Any?, mode: DecodePolicy.CodecMode, proceed: () -> T): T {
            val target = DecodeModePolicy.desiredHardware(mode)
            if (item == null || target == null) return proceed()
            val params = runCatching { paramsField.get(item) }.getOrNull() ?: return proceed()
            return synchronized(params) {
                val original = runCatching {
                    if (canOverride(item, params)) hardware.getBoolean(params) to race.getBoolean(params) else null
                }.getOrNull() ?: return@synchronized proceed()
                val (hostHardware, hostRace) = original
                var wroteHardware = false
                var wroteRace = false
                fun restore() {
                    if (wroteRace) restoreFlag(race, params, hostRace)
                    if (wroteHardware) restoreFlag(hardware, params, hostHardware)
                }
                val applied = runCatching {
                    if (hostHardware != target) {
                        hardware.setBoolean(params, target)
                        wroteHardware = true
                    }
                    if (hostRace) {
                        race.setBoolean(params, false)
                        wroteRace = true
                    }
                }.isSuccess
                if (!applied) {
                    restore()
                    return@synchronized proceed()
                }
                try {
                    proceed()
                } finally {
                    restore()
                }
            }
        }

        private fun restoreFlag(field: Field, params: Any, value: Boolean) {
            runCatching { field.setBoolean(params, value) }
                .onFailure { runCatching { Logger.w(FEATURE, "9.21 decoder: failed to restore ${field.name}") } }
        }

        companion object {
            fun resolve(item: Class<*>, params: Class<*>, asset: Class<*>): Bindings {
                fun field(owner: Class<*>, name: String, type: Class<*>, writable: Boolean = false): Field =
                    owner.getDeclaredField(name).apply {
                        require(this.type == type && !Modifier.isStatic(modifiers) &&
                            (!writable || !Modifier.isFinal(modifiers))) { "unexpected field: $this" }
                        isAccessible = true
                    }
                fun method(owner: Class<*>, name: String, returns: Class<*>): Method =
                    owner.getDeclaredMethod(name).apply {
                        require(returnType == returns && !Modifier.isStatic(modifiers)) { "unexpected method: $this" }
                        isAccessible = true
                    }
                val boolean = java.lang.Boolean.TYPE
                val int = java.lang.Integer.TYPE
                val anchor = method(item, DecodeModePolicy.METHOD_SET_ITEM_OPTIONS, Void.TYPE)
                require(Modifier.isPrivate(anchor.modifiers)) { "unexpected decoder anchor: $anchor" }
                return Bindings(
                    anchor, field(item, DecodeModePolicy.FIELD_CONFIG_PARAMS, params), field(item, "mMediaAsset", asset),
                    method(item, "isLive", boolean), method(asset, "getDrmType", int),
                    method(asset, "getStreamList", List::class.java), field(params, "mHdrVideoType", int),
                    listOf("mEnableAlphaLayer", "mGetFrameMode", "mEnableRawData", "mAudioOnlyPreload")
                        .map { field(params, it, boolean) },
                    field(params, DecodeModePolicy.FIELD_ENABLE_HW_CODEC, boolean, writable = true),
                    field(params, "mEnableDecodeSwitch", boolean, writable = true),
                )
            }
        }
    }
}
