package com.bilipnp.app.feature.roam

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.resolve.DexWarmUp
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.ProtoListFilter
import com.bilipnp.app.core.hook.IHookBridge
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.util.concurrent.atomic.AtomicBoolean

// ---- 2026-12-30 审核修复（P1-1）：动态过滤热路径的反射缓存 ----------------------------
// 动态过滤对每张卡片都要取字段，原实现每张卡多次 `Class#getMethod`（每次复制一份方法表）
// 与 `Class#methods.filter{…}`。这里按 Class 缓存查找结果（`ClassValue` 不持有 ClassLoader 引用；
// ConcurrentHashMap 不吃 null，未命中用 [NO_PUB_METHOD] 哨兵负缓存）。

/** 负缓存哨兵。 */
internal val NO_PUB_METHOD = Any()

/** (Class) → (方法名 → Method | NO_PUB_METHOD)，对应 `Class#getMethod(name)`（含继承的 public 方法）。 */
internal val PUB_METHOD_CACHE = object : ClassValue<java.util.concurrent.ConcurrentHashMap<String, Any>>() {
    override fun computeValue(type: Class<*>): java.util.concurrent.ConcurrentHashMap<String, Any> =
        java.util.concurrent.ConcurrentHashMap()
}

internal fun pubMethod(cls: Class<*>, name: String): java.lang.reflect.Method? {
    val cache = PUB_METHOD_CACHE.get(cls)
    val hit = cache[name]
    if (hit != null) return hit as? java.lang.reflect.Method
    val m = runCatching { cls.getMethod(name) }.getOrNull()
    cache[name] = m ?: NO_PUB_METHOD
    return m
}

/** (Class) → 无参 getter 列表（[RoamFeature] 的 collectProtoStrings 用，原来每个节点都 filter 一次）。 */
internal val ZERO_ARG_GETTERS = object : ClassValue<List<java.lang.reflect.Method>>() {
    override fun computeValue(type: Class<*>): List<java.lang.reflect.Method> =
        runCatching {
            type.methods.filter { it.parameterCount == 0 && it.name.startsWith("get") }
        }.getOrDefault(emptyList())
}

/** (Class) → 返回类型名含 `ModuleAdditional` 的无参 getter（hasGoodsModule 用；未命中为 [NO_PUB_METHOD]）。 */
internal val ADDITIONAL_GETTER = object : ClassValue<Any>() {
    override fun computeValue(type: Class<*>): Any =
        runCatching {
            type.methods.firstOrNull {
                it.parameterCount == 0 && it.name.startsWith("get") &&
                    it.returnType.name.contains("ModuleAdditional", true)
            }
        }.getOrNull() ?: NO_PUB_METHOD
}

internal fun additionalGetter(cls: Class<*>): java.lang.reflect.Method? =
    ADDITIONAL_GETTER.get(cls) as? java.lang.reflect.Method

/**
 * 漫游功能装配…
 *
 * ⚠️ 2026-12-12 编码事故留痕：本文件部分 KDoc 曾在非 UTF-8 编辑中被破坏，
 * 损坏字节已按字节清理成「…」标记（原文**不可恢复**，勿按省略号处补写技术结论）。
 * 代码逻辑不受影响；实现语义以 `docs/技术方案.md` 与各 feature 自身的 KDoc 为准。
 *
 * 已落地：
 * 设置层：[RoamSettings] 8 开关（默认关）+ 红线回归测试…
 * 行为…site1…*抑制直播间自动小…* —…DexKit 字符串锚…
 *   `"live_float_window_is_open"` + `"bundle_key_player_params_controller_enable_live_window_play"`
 *   （ `LiveRoomSetFloatWindowFingerprint` 语义；两串已实测存在…
 *   7.4.0 …classes.dex / classes16 / classes17），命中 `(Z)V` 设定方法后，
 *   开关开启时把入参强制改…false（等价于"跳过调用"）…
 *
 * 批次7（2026-10-15，2026-12-03 合并）：`roam.comment_copy_enhance`（长按自由复制）
 * 落地为 [CopyGuardFeature]（site27..29）——锚点在 7.4.0 全不可用，故等价重建为
 * 框架级剪贴板汇聚点 + 调用栈分类；开关开启时吞掉原写入并弹自由复制框。
 *
 * 批次8…026-10-15）：`playback_speed` …*应用半边**落地…[PlaybackSpeedFeature]
 * （site7）—… `DefaultPlaybackSpeedPatch` 的插桩点…onPrepared 里那…`(F)V`
 * 调用….4.0 对应 `r0.u8`（onPrepared）与 `r0.b(F)V`（更新倍速），用一次性标志把
 * 语义收敛到同一条路径；取证…[PlaybackSpeedPolicy]…
 *
 * 其余 2 个开关（subtitle_save / live_qoe）如实登…MISSED（每个都写明缺什么，不得伪装）…
 * …2026-10-16 评审后：…2 个键在菜单里**已不再出现可点的开关行** —…它们是未实装项，
 *   点开只会写一个没人读的键（僵尸开关）。键、默认值与下面…MISSED 登记都保留，
 *   供「哔哩漫…完整功能清单」对照追溯；等锚点审计完成再一起把行加回菜单…
 * 法律红线永不实现，键空间…[RoamSettingsTest] 回归测试守护…
 */
object RoamFeature {


    // 2026-12-31 审核修复（P2-2）：关注页动态过滤子系统整体搬到 RoamDynFilter.kt，下面为入边名字的薄委托 / 别名。
    private const val F = RoamDynFilter.F

    internal fun installDynFilterOnly(xp: IHookBridge, cl: ClassLoader) = RoamDynFilter.installDynFilterOnly(xp, cl)


    private const val POPULAR_MOSS = "com.bapis.bilibili.app.show.popular.v1.PopularMoss"
    private const val POPULAR_PKG = "com.bapis.bilibili.app.show.popular.v1"

    private val installGuard = AtomicBoolean(false)

    fun enabled(): Boolean = Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_FEAT_ROAM)

    /** 单个漫游开关的生效值（宿主侧读 SP；未存储回落默认）…?*/
    fun toggleEnabled(toggle: RoamToggle): Boolean =
        RoamSettings.effective(
            toggle,
            master = Prefs.bool(Prefs.K_MASTER),
            featureOn = Prefs.bool(Prefs.K_FEAT_ROAM),
            stored = runCatching { Prefs.bool(toggle.key, toggle.default) }.getOrNull(),
        )


    /**
     * 关注页过滤（2026-10-22 重写：**只留两项** —…按类型、按关键词）…
     *
     * 依据（`patches/protobuf/hooks/DynListBase.kt#getToRemoveIdxList`）：
     * ```kotlin
     * val cardType = item.cardTypeValue
     * if (typeArray.isNotEmpty() && typeArray.contains(cardType)) { idxList.add(idx); continue }
     * ...
     * val text = item.modulesList.firstNotNullOfOrNull { if (it.hasModuleDesc()) it.moduleDesc.text else null }
     * if (text.shouldBlock(...)) { idxList.add(idx); continue }
     * val orig = extend.origDescList.joinToString("") { it.origText }
     * if (orig.shouldBlock(...)) { idxList.add(idx); continue }
     * ```
     *
     * 本模块：
     * 判定值域…[DynFilterPolicy]（类…= `cardTypeValue` 数字；关键词 = 正文/转发说明文本）；
     * 落点 **两条回包**：`DynamicMoss.dynAll(DynAllReq)` …`DynamicMoss.dynVideo(DynVideoReq)`
     *   （上…`DynAll.kt` / `DynVideo.kt` 正是分别挂这两处）；
     * 红线：新建列表（[ProtoListFilter]）；判定失败不过滤；两项配置全空 = 零动作…
     */
    /**
     * 入口先行模式只装「杂项」保留项：关闭青少年模式弹窗 + 长按自由复制。
     *
     * 9.21 entryOnly 分支原先只调 [installDynFilterOnly]，`RoamUiBeautify` /
     * `CopyGuardFeature` 都没有安装点 —— 菜单里开关能点，但钩子从未装上。
     *
     * ## 2026-12-04 下线功能清理
     *
     * `install()` 里多处「只有注释、没有 install 调用」的位置不是漏接线，是功能已删除。
     * 完整清单与回退见 `docs/回退/20261204-清理下线功能/`（47 个文件）。
     * 2026-12-13 起 `install()` 本身也已随「只适配 9.21」删除，本段只解释历史空位。
     *
     * **函数体已删、常量保留**：`PlayerExperience.installNoLongPressSpeed`（site13）、
     * `DmPlayerFeature.armAiSubtitle` / `armSegmented` —— 常量仍被 `PlayerExperienceTest` /
     * `DmPlayerPolicyTest` 守护，删了会连带删掉锚点值证据。
     *
     * **刻意保留的"看似字幕相关"文件**：
     * `SubtitleStylePolicy.kt` —— 它的 `parseColor` / `formatColor` / `hsvToHex`
     *   被 `AppearanceScreen` / `ColorWheelDialog` / `UiRenderer` 复用（外观系统的色盘），
     *   不是字幕专用；
     * `DynFilterPolicy.kt` —— 仍被 `RangeRowDecorator` 与 `shouldDropDyn` 引用。
     *
     * 回退：`docs/回退/20261204-清理下线功能/`（47 个文件，`main__` / `test__` 前缀）。
     */
    internal fun installMiscOnly(xp: IHookBridge, cl: ClassLoader) {
        RoamUiBeautify.install(xp, cl)
        CopyGuardFeature.install(xp, cl)
        // 2026-12-11：链接可直接点击（View 面 + Compose 面），钩子内部每次现查开关。
        runCatching { LinkClickableFeature.install(xp, cl) }
            .onFailure { Logger.e("roam", "link_clickable install failed", it) }
        // 2026-12-11：长按封面保存封面（首页更多菜单）。
        runCatching { CoverSaveFeature.install(xp, cl) }
            .onFailure { Logger.e("roam", "cover_save install failed", it) }
        // 2026-12-29：移除视频满意度调查弹窗（退出播放回到首页卡片上的「您对该视频的内容满意吗？」）。
        runCatching { HomeSatisfactionFeature.install(xp, cl) }
            .onFailure { Logger.e("roam", "satisfaction install failed", it) }
        // 2026-12-04：禁用节日主题 = 删空间接口里的 data.common_equip。
        // entryOnly 模式下主 install() 不跑，空间 JSON 通道也就没人装 ——
        // 这里补上 okretro 出口（它的拦截器每次现查开关，改完免重启）。
        runCatching { SpaceOkRetroHook.install(xp, cl) }
        // 2026-12-13：FestivalThemeFeature 已随「只适配 9.21」下线（该类零调用，
        // 9.21 entryOnly 也不跑主 install）。节日主题的字段剥离仍由
        // SpaceJsonPolicy 里的 FestivalThemePolicy 生效。
    }

    /** Card$ItemCase 枚举名是否命中配置集；失败一律不过滤…?*/
    private fun hotCaseIn(item: Any, cases: Set<String>): Boolean = runCatching {
        val t = pubMethod(item.javaClass, "getItemCase")?.invoke(item)
        val name = (t as? Enum<*>)?.name
        name != null && name in cases
    }.getOrDefault(false)

    private fun resolvePlaybackSpeedAsync(xp: IHookBridge, cl: ClassLoader) {
        val anchors = listOf(
            "player.player.choose-speed.0.player",
            "player.player.option-more.speed.player",
            "player.player.full-more.speed.player",
        )
        Thread({
            DexWarmUp.awaitReady(8000L)
            val bridge = DexWarmUp.bridgeOrNull()
            if (bridge == null) {
                anchors.forEach { a ->
                    HookRegistry.register(F, 2, a, false, false, "dexkit bridge unavailable")
                }
                HookRegistry.register(F, 2, "MenuService\$createSpeed\$1", false, false,
                    "anchor strings absent on 7.4.0 (verified)")
                return@Thread
            }
            for (anchor in anchors) {
                val m = runCatching {
                    bridge.findMethod(
                        FindMethod.create().matcher(
                            MethodMatcher.create().usingStrings(anchor)
                        )
                    ).firstOrNull()?.getMethodInstance(cl)
                }.getOrNull()
                if (m == null) {
                    HookRegistry.register(F, 2, anchor, false, false, "no method carries this string")
                    continue
                }
                if (m.parameterTypes.size != 1 || m.parameterTypes[0] != Float::class.javaPrimitiveType) {
                    HookRegistry.register(F, 2, anchor, false, false,
                        "signature mismatch: $m")
                    continue
                }
                val armed = runCatching {
                    xp.hook(m)
                        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, 2, anchor))
                        .intercept { chain ->
                            val speed = (chain.getArg(0) as? Float) ?: 0f
                            val r = chain.proceed()
                            if (enabled() && toggleEnabled(RoamToggle.PLAYBACK_SPEED) && speed > 0f) {
                                runCatching {
                                    Prefs.applyRemote(
                                        Prefs.K_ROAM_PLAYBACK_SPEED_VALUE,
                                        java.lang.Float.floatToRawIntBits(speed).toLong(),
                                    )
                                }
                            }
                            r
                        }
                    true
                }.getOrElse { false }
                HookRegistry.register(F, 2, anchor, true, armed,
                    reason = if (armed) "speed selection remembered (raw-bits Long in SP)"
                    else "hook() rejected by framework")
            }
            // MenuService 路径：锚点串…7.4.0 缺失（实…NOT FOUND…
            HookRegistry.register(F, 2, "MenuService\$createSpeed\$1", false, false,
                reason = "anchor strings absent on 7.4.0 (verified)")
            Logger.i("roam", HookRegistry.report())
        }, "bilipnp-roam-speed").apply { isDaemon = true }.start()
    }
}
