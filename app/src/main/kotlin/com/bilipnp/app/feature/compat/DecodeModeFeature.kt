package com.bilipnp.app.feature.compat

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 解码模式（site0）运行期半边：在 IJK 参数对象下发前改写 `mEnableHwCodec`。
 *
 * 锚点证据与"为什么 AUTO 档一个字段都不动"的完整理由见 [DecodeModePolicy] 的文件头。
 * 这里只说四条工程口径：
 * 1. 钩的是 `IjkMediaPlayerItem;->setItemOptions()V`（**零参 private**，973 opcodes），
 *    在 `chain.proceed()` **之前**改写字段 —— 该方法体内会读 `mEnableHwCodec` 把选项交给 IJK，
 *    放在之后改就来不及了（批次8 第七段对抗审查 D1 纠正：早前按 `(IjkMediaConfigParams)V`
 *    找方法，7.4.0 根本没有那个签名，钩子从未 armed）；
 * 2. 钩非 public 成员前先 `isAccessible = true`（项目既有先例：`DownloadThreadFeature`、
 *    `ImageSaveFeature`、`PlayerHook`），否则框架可能直接拒绝，而 `runCatching` 会把
 *    "框架拒绝"与"功能没开"记成同一副样子（对抗审查 D3）；
 * 3. 任何一步读不到（字段不存在、类型不符、写被拒）都只记日志、**不改宿主行为**；
 * 4. 只有 `V3_HW` / `SOFTWARE` 两个显式档位会动手，`AUTO` 一律放行。
 */
internal object DecodeModeFeature {

    private const val F = HookRegistry.FEATURE_COMPAT

    private const val GATE_OFF = "compat feature off (master/compat switch)"
    private const val CLASS_MISSING = "IjkMediaPlayerItem not found in host"
    private const val METHOD_MISSING = "neither setItemOptions()V nor setConfigParams()V found"

    fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!CompatFeature.enabled()) {
            register(DecodeModePolicy.SIG, resolved = false, armed = false, reason = GATE_OFF)
            register(DecodeModePolicy.SIG_FALLBACK, resolved = false, armed = false, reason = GATE_OFF)
            return
        }
        val itemClass = runCatching { Class.forName(DecodeModePolicy.MEDIA_ITEM_CLASS, false, cl) }.getOrNull()
        if (itemClass == null) {
            register(DecodeModePolicy.SIG, resolved = false, armed = false, reason = CLASS_MISSING)
            register(DecodeModePolicy.SIG_FALLBACK, resolved = false, armed = false, reason = CLASS_MISSING)
            return
        }
        val primary = findZeroArgVoid(itemClass, DecodeModePolicy.METHOD_SET_ITEM_OPTIONS)
        // ★ 2026-11-26 9.20：兜底方法由 `setConfigParams` 改名为 `adjustConfigParams`
        //   （dexsql 实测两者都在位；两参兜底都试，找不到就只保留主锚点登记）。
        val fallback = findZeroArgVoid(itemClass, DecodeModePolicy.METHOD_SET_CONFIG_PARAMS)
            ?: findZeroArgVoid(itemClass, "adjustConfigParams")
        if (primary == null && fallback == null) {
            register(DecodeModePolicy.SIG, resolved = false, armed = false, reason = METHOD_MISSING)
            register(DecodeModePolicy.SIG_FALLBACK, resolved = false, armed = false, reason = METHOD_MISSING)
            return
        }
        arm(xp, primary, DecodeModePolicy.SIG)
        // 主锚点命中时不再把兜底登记成一条 MISSED（那是「备用没用上」，不是能力缺失）。
        if (primary == null) arm(xp, fallback, DecodeModePolicy.SIG_FALLBACK)
        Logger.i("compat", HookRegistry.report())
    }

    /**
     * 零参 void 实例方法查找。
     *
     * 7.4.0 里 `setItemOptions` 是 `()V` 且 private（对抗审查 D1 的实测结论），
     * 所以这里既不按参数类型筛，也不要求 public，只排除 static。
     */
    private fun findZeroArgVoid(clazz: Class<*>, name: String): java.lang.reflect.Method? =
        clazz.declaredMethods.firstOrNull { m ->
            m.name == name &&
                m.parameterCount == 0 &&
                m.returnType == Void.TYPE &&
                !java.lang.reflect.Modifier.isStatic(m.modifiers)
        }

    private fun arm(xp: XposedInterface, method: java.lang.reflect.Method?, sig: String) {
        if (method == null) {
            register(sig, resolved = false, armed = false, reason = "method not found")
            return
        }
        method.isAccessible = true
        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, DecodeModePolicy.SITE, sig))
                .intercept { chain -> applyOverride(chain) }
        }.exceptionOrNull()
        val armed = failure == null
        register(
            sig,
            resolved = true,
            armed = armed,
            reason = if (armed) {
                "armed on ${DecodeModePolicy.MEDIA_ITEM_CLASS}#${method.name}()V (pre-proceed write of ${DecodeModePolicy.FIELD_ENABLE_HW_CODEC})"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
    }

    private fun register(sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, DecodeModePolicy.SITE, sig, resolved, armed, reason)
    }

    /**
     * 前置改写。返回值必须是宿主原来的返回值（`()V`，恒 null）。
     *
     * 注意这里**不吞异常**：`runCatching` 只包住我们自己的读取/写入，
     * `chain.proceed()` 的异常照旧上抛，交给 PROTECTIVE 模式与宿主处理。
     */
    private fun applyOverride(chain: XposedInterface.Chain): Any? {
        var restore: Pair<Any, Boolean>? = null
        runCatching {
            val item = chain.thisObject ?: return@runCatching
            val params = CompatReflect.getField(item, DecodeModePolicy.FIELD_CONFIG_PARAMS)
                ?: return@runCatching
            val desired = DecodeModePolicy.desiredHardware(DecodeModePolicy.currentMode())
                ?: return@runCatching
            val host = CompatReflect.getField(params, DecodeModePolicy.FIELD_ENABLE_HW_CODEC) as? Boolean
                ?: return@runCatching
            if (host == desired) return@runCatching
            if (CompatReflect.setBooleanField(params, DecodeModePolicy.FIELD_ENABLE_HW_CODEC, desired)) {
                // 记下原值，proceed 之后还原（见函数末尾的 finally）
                restore = params to host
                Logger.i(
                    "compat",
                    "decode mode ${DecodeModePolicy.currentMode()}: " +
                        "${DecodeModePolicy.FIELD_ENABLE_HW_CODEC} $host -> $desired",
                )
            } else {
                Logger.w("compat", "decode mode: ${DecodeModePolicy.FIELD_ENABLE_HW_CODEC} write rejected")
            }
        }
        return try {
            chain.proceed()
        } finally {
            // ★★ 2026-12-04 修（审核 P1-44）：原来改写完**不还原**。
            //   `params` 是 item 持有的对象，会被后续播放/直播复用 ——
            //   软解档的副作用会溢出到本次播放之外（下一个视频、甚至直播间仍按软解跑）。
            //   `DecodeMode921` 那边早就做了 try/finally 还原，这里与它对齐。
            restore?.let { (params, original) ->
                runCatching {
                    CompatReflect.setBooleanField(
                        params, DecodeModePolicy.FIELD_ENABLE_HW_CODEC, original,
                    )
                }
            }
        }
    }

    /** 设置页动态说明行的标题（正文来自 [summary]，不要写成静态常量）。 */
    const val TITLE_HINT = "解码模式状态"

    /** 设置页摘要用：把档位与"本条策略是否真的会动手"一起说清楚。 */
    fun summary(): String = DecodeModePolicy.describe(DecodeModePolicy.currentMode())

    /** 菜单行/单测用的当前档位（避免两处各写一遍读取逻辑）。 */
    fun currentMode(): DecodePolicy.CodecMode = DecodeModePolicy.currentMode()

    /** 仅用于单测与日志：当前配置下是否会改写宿主。 */
    fun willOverride(): Boolean =
        CompatFeature.enabled() && DecodeModePolicy.desiredHardware(DecodeModePolicy.currentMode()) != null

    /** 保留：Prefs 键常量引用，避免"键只在别处出现"的漂移。 */
    internal const val MODE_KEY: String = Prefs.K_DECODER_MODE
}
