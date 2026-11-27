package com.bilipnp.app.feature.adblock

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy

/**
 * 菜单项「屏蔽开通大会员提示」（键 `adblock.rm_vip_tip`，无上游对应项，2026-11-06 用户提出）。
 *
 * 2026-11-06 扩展：同一个开关同时盖住**番剧页**三处会员 UI（用户原话
 * 「番剧页的会员提示还在啊」，见 `docs/待办-番剧会员提示.md`）：
 * 1. 番剧播放器内「成为大会员」按钮 → PlayViewReply.viewInfo 各子消息；
 * 2. 播放器下方「本片是大会员专享内容 + 成为大会员」卡片 → 同上 + business 试看语义；
 * 3. 简介下方「您的大会员已过期，先领红包再开通」条 → 详情页简介 ViewModel 的
 *    BangumiVipBarVo（见 [installIntroBar] 的 dex 取证）；
 * 4. 视频详情页原有的会员提示（ViewReply#getVipActive 置空，保持不动）。
 *
 * ## hook 点取证（dexsql MCP 打开 `_scratch/phone-bili-base-20261026.apk`，dataset 只读 SQL）
 *
 * ### 视频详情页（原有，site 内 SIG `...getVipActive`）
 *
 * 1. **数据源**：`com.bapis.bilibili.app.view.v1.ViewReply` 的 `vip_active`(String) 字段 ——
 *    `ViewReply` 全部 getter 里唯一的 vip 维度（`getVipActive`，另有 clear/set 对）。
 *    该字段**服务端下发**：dex 字符串与 resources.arsc 里都没有「开通大会员」文案字面量
 *    （只有「大会员专属/购买失败/购买成功」三条无关常量），提示条文本随响应到达。
 * 2. **解析链**：`tv.danmaku.bili.videopage.data.view.helper.f#b()BiliVideoDetail`
 *    （ViewReply → BiliVideoDetail 解析器，即 [AdblockFeature] site4 已钩的同一方法）
 *    调 `ViewReply#getVipActive()` 拷进模型字段 `BiliVideoDetail.vipActive`。
 * 3. **渲染链**：`tv.danmaku.bili.videopage.player.viewmodel.d#F(BiliVideoDetail)`
 *    经 `helper.b#C(detail)`（逐字：`iget-object detail.vipActive; if-null → ""`）把该
 *    String 推进详情页的 `MutableLiveData`（field w），UI 按非空渲染「开通大会员」提示条。
 *
 * ### 番剧播放器（新增，SIG `...pgc playview sanitize`）
 *
 * 数据源是 `com.bapis.bilibili.pgc.gateway.player.v2.PlayViewReply`（v1 是老入口的另一套
 * 同构 protobuf 类，不同入口用不同版本，两个包都要试）：
 * ```
 * ViewInfo.dialog / extDialog / toast / extToast / popWin   ← 各种会员弹窗（含「成为大会员」按钮）
 * ViewInfo.payTip                                            ← 「本片是大会员专享内容 + 成为大会员」卡片
 * ViewInfo.tryWatchPromptBar / highDefinitionTrialInfo / endPage / couponInfo …
 * PlayViewBusinessInfo.isPreview_ / limitActionType_         ← 试看语义（拖进度弹会员）
 * ```
 * （字段清单即 `feature/unlock/UnlockPlayInject.kt#clearVipPrompts/clearTrialFlag` 的 dex 实测
 * 结论，本文件复用同一证据；**不改 UnlockPlayInject 本体**——多条线在用。）
 * 钩 `PlayURLMoss#playView` 的**同步与异步两个重载**（播放器实际走异步，只钩同步会漏）。
 *
 * ### 番剧简介下方的会员条（新增，SIG `...intro vip bar vo`）
 *
 * dex 取证（dataset-6）：
 * 1. `com.bilibili.bangumi.ui.page.detail.introduction.vm.b1`（简介区「会员条」ViewModel，
 *   `<clinit>` 字符串里有 `vipBarVo`/`getVipBarVo()`）；
 * 2. 它的渲染方法 `b1#u1(Context, BangumiVipBarVo, Z)`：开头
 *    `g.l()Z → J0(Z)` 决定 `containerVisible`，随后逐字段把 VO 内容铺进 UI ——
 *    **VO 为 null 时 J0(false)，整条不渲染**（smali 直读）；
 * 3. VO 的内部取值点是私有 `b1#t0()Lcom/bilibili/bangumi/vo/g;`
 *    （`g` 的 `toString()` 引用 `BangumiVipBarVo`，即该混淆类的真身）；
 *    所有调用方（`b1#A0`、`b1#u1` 的 smali）都对 t0 结果做了 `if-eqz` 判空，返回 null 安全；
 * 4. 条上文案（「您的大会员已过期，先领红包再开通」）是服务端字段（dex 里只有
 *    「开通失败/开通成功」两条无关常量），所以必须在 VO 层切断，而不是改文案。
 *
 * ## 排除过的候选（同 APK 取证，避免误钩）
 *
 * - `com.bapis.bilibili.app.view.v1.Vip`/`VipLabel`：只挂在 `OnwerExt`/`Staff` 上，
 *   是 **UP 主名牌**的会员标识，site18（`K_ADBLOCK_RM_UP_VIP_LABEL`）已处理；
 * - `com.bilibili.app.vip.section.VipBannerSection`：唯一调用方是大会员**购买面板**（buypanel），
 *   不在视频详情页；
 * - `com.bilibili.bangumi.module.vip.report.*` 的 `vip-operation-position` 埋点：番剧页运营位
 *   埋点类，不是 UI 数据源；
 * - `SpecialCellSection`（viewTag 接口）的 cellType 只有 activity_scheme/bgm/notes/fluid/new_page，
 *   无 vip；`viewunite` 包整包 0 描述符（架构评审 A5 同结论）。
 *
 * ## 实现与降级
 *
 * - 详情页：钩 `ViewReply#getVipActive()` 返回 `""`（不调 proceed，直接替换）——最早的切口，
 *   无论解析/缓存/渲染走哪条路，拿到的都是空值 → LiveData 收到 "" → 提示条不渲染。
 * - 番剧播放器：钩 `PlayURLMoss#playView`（同步 + 异步、v1/v2 各试一遍），拿到官方 reply 后
 *   `toBuilder()` 清 ViewInfo 会员子消息、关 business 试看语义再返回；失败**原样放行**官方
 *   reply，绝不影响播放。⚠ protobuf Builder 对消息字段有**同名重载**
 *   （`setViewInfo(ViewInfo)` vs `setViewInfo(ViewInfo.Builder)`），按名字取会拿到错的那个 →
 *   `argument type mismatch` → 被 runCatching 吞掉 → 表现为「开关开了没效果」。
 *   因此 [setByType] 一律按 `parameterTypes[0].isInstance(value)` 精确匹配。
 * - 简介会员条：钩 `b1#t0()` 返回 null（容器随之隐藏）。
 * - 任何一步失败（类缺失/方法缺失/hook 抛错）都按未装如实登记 MISSED，不影响宿主与其它功能。
 *   纯展示位，置空/清空无副作用。
 */
internal object VipTipFeature {

    private const val F = HookRegistry.FEATURE_ADBLOCK

    /** adblock 号段 0-22、41-54 已占用（含 AB 配置面 47-54），55 是下一个空位。 */
    private const val SITE = 55

    private const val SIG = "adblock.rm_vip_tip(viewreply getVipActive)"

    /** 番剧播放器 sanitize（playView 同步 + 异步、v1/v2），同一个 site 下另一条签名。 */
    private const val SIG_PGC = "adblock.rm_vip_tip(pgc playview sanitize)"

    /** 番剧简介下方会员条（b1#t0 → null）。 */
    private const val SIG_INTRO = "adblock.rm_vip_tip(intro vip bar vo)"

    private const val VIEW_REPLY = "com.bapis.bilibili.app.view.v1.ViewReply"

    /** v2（番剧主用）与 v1（老入口）两套 PlayURLMoss 都试（与 UnlockPlayInject 同结论）。 */
    private val PGC_MOSS_CLASSES = listOf(
        "com.bapis.bilibili.pgc.gateway.player.v2.PlayURLMoss",
        "com.bapis.bilibili.pgc.gateway.player.v1.PlayURLMoss",
    )

    /** 番剧简介区「会员条」ViewModel 与它的 VO（混淆名，20261026 版 dex 实测；查不到按 MISSED 降级）。 */
    private const val INTRO_VM = "com.bilibili.bangumi.ui.page.detail.introduction.vm.b1"
    private const val INTRO_VO = "com.bilibili.bangumi.vo.g"
    private const val INTRO_VM_GETTER = "t0"

    internal fun enabled(): Boolean =
        Prefs.bool(Prefs.K_MASTER) &&
            Prefs.bool(Prefs.K_FEAT_ADBLOCK) &&
            Prefs.bool(Prefs.K_ADBLOCK_RM_VIP_TIP)

    internal fun summary(): String =
        "屏蔽开通大会员提示（视频详情页 + 番剧播放器弹窗/专享卡片 + 番剧简介会员条）"

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!enabled()) {
            val why = "adblock.rm_vip_tip=false 或总闸关闭（未装钩）"
            register(false, false, why)
            registerPgc(false, false, why)
            registerIntro(false, false, why)
            return
        }
        installDetail(xp, cl)
        installPgc(xp, cl)
        installIntroBar(xp, cl)
    }

    // ------------------------------------------------------------ ① 视频详情页（原有）

    private fun installDetail(xp: XposedInterface, cl: ClassLoader) {
        val reply = runCatching { Class.forName(VIEW_REPLY, false, cl) }.getOrNull()
        if (reply == null) {
            register(false, false, "$VIEW_REPLY not found on host")
            return
        }
        val method = runCatching { reply.getDeclaredMethod("getVipActive") }.getOrNull()
        if (method == null) {
            register(false, false, "$VIEW_REPLY#getVipActive not resolvable")
            return
        }
        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { "" } // 不调 proceed：提示数据源直接置空
        }.exceptionOrNull()
        val armed = failure == null
        register(
            true, armed,
            if (armed) {
                "armed on $VIEW_REPLY#getVipActive -> \"\" " +
                    "(helper.f.b 解析进 BiliVideoDetail.vipActive，viewmodel d.F 渲染)"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
    }

    // ------------------------------------------------------------ ② 番剧播放器（playView sanitize）

    private fun installPgc(xp: XposedInterface, cl: ClassLoader) {
        var resolved = false
        var armed = 0
        for (name in PGC_MOSS_CLASSES) {
            val moss = runCatching { cl.loadClass(name) }.getOrNull() ?: continue
            resolved = true
            armed += hookPgcSync(xp, moss, cl)
            armed += hookPgcAsync(xp, moss, cl)
        }
        registerPgc(
            resolved, armed > 0,
            if (armed > 0) {
                "playView 已挂 $armed 处（同步+异步，v1/v2 都试）：清 ViewInfo 会员子消息 + business 试看语义"
            } else {
                "PlayURLMoss.playView 未找到（v1/v2 都 miss，同步+异步）"
            },
        )
    }

    private fun hookPgcSync(xp: XposedInterface, moss: Class<*>, cl: ClassLoader): Int {
        val m = moss.declaredMethods.firstOrNull {
            it.name == "playView" && it.parameterCount == 1 &&
                it.returnType.simpleName == "PlayViewReply"
        } ?: return 0
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "$SIG_PGC/sync/${moss.simpleName}"))
                .intercept { chain ->
                    val official = runCatching { chain.proceed() }.getOrNull()
                    sanitizeReply(official) ?: official
                }
        }.isSuccess
        return if (ok) 1 else 0
    }

    /**
     * 异步重载：代理 `MossResponseHandler`，成功回调里把 reply 参数换成清完会员提示的副本；
     * 其它回调（失败/取消等）与未知签名一律原样转发。
     */
    private fun hookPgcAsync(xp: XposedInterface, moss: Class<*>, cl: ClassLoader): Int {
        val m = moss.declaredMethods.firstOrNull {
            it.name == "playView" && it.parameterCount == 2 &&
                it.parameterTypes[1].isInterface
        } ?: return 0
        val handlerCls = m.parameterTypes[1]
        val replyType = runCatching {
            cl.loadClass(moss.name.substringBeforeLast('.') + ".PlayViewReply")
        }.getOrNull() ?: return 0
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "$SIG_PGC/async/${moss.simpleName}"))
                .intercept { chain ->
                    val req = chain.getArg(0)
                    val original = chain.getArg(1)
                    val proxy = runCatching {
                        val inv = InvocationHandler { _, method, args ->
                            val n = method.name.lowercase()
                            val isSuccess =
                                n.contains("next") || n.contains("response") || n.contains("success")
                            if (isSuccess && args != null && args.isNotEmpty()) {
                                val idx = args.indexOfFirst { it != null && replyType.isInstance(it) }
                                if (idx >= 0) {
                                    val cleaned = sanitizeReply(args[idx])
                                    if (cleaned != null) {
                                        val copy = args.copyOf()
                                        copy[idx] = cleaned
                                        return@InvocationHandler runCatching {
                                            method.invoke(original, *copy)
                                        }.getOrNull()
                                    }
                                }
                            }
                            runCatching { method.invoke(original, *(args ?: emptyArray())) }.getOrNull()
                        }
                        Proxy.newProxyInstance(handlerCls.classLoader ?: cl, arrayOf(handlerCls), inv)
                    }.getOrNull()
                    if (proxy == null) chain.proceed() else chain.proceed(arrayOf(req, proxy))
                }
        }.isSuccess
        return if (ok) 1 else 0
    }

    // ------------------------------------------------------------ ③ 番剧简介会员条

    private fun installIntroBar(xp: XposedInterface, cl: ClassLoader) {
        val vo = runCatching { cl.loadClass(INTRO_VO) }.getOrNull()
        if (vo == null) {
            registerIntro(false, false, "$INTRO_VO (BangumiVipBarVo) not found on host")
            return
        }
        val vm = runCatching { cl.loadClass(INTRO_VM) }.getOrNull()
        if (vm == null) {
            registerIntro(false, false, "$INTRO_VM not found on host（混淆名随版本漂移，如实 MISSED）")
            return
        }
        val getter = vm.declaredMethods.firstOrNull {
            it.name == INTRO_VM_GETTER && it.parameterCount == 0 && it.returnType == vo
        }
        if (getter == null) {
            registerIntro(
                false, false,
                "$INTRO_VM#$INTRO_VM_GETTER()$INTRO_VO not resolvable（混淆名随版本漂移，如实 MISSED）",
            )
            return
        }
        val failure = runCatching {
            xp.hook(getter)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG_INTRO))
                .intercept { null } // VO 为 null → b1#u1 走 J0(false)，整条不渲染
        }.exceptionOrNull()
        registerIntro(
            true, failure == null,
            if (failure == null) {
                "armed on $INTRO_VM#$INTRO_VM_GETTER -> null（u1 对 VO 判空，null 即隐藏会员条）"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
    }

    // ------------------------------------------------------------ reply 清洗

    /**
     * 把 PlayViewReply 里所有会员提示数据清掉，返回新 reply；任一步失败返回 null
     * （调用方拿 null 时**原样放行官方 reply**，绝不影响播放）。
     */
    private fun sanitizeReply(reply: Any?): Any? {
        if (reply == null) return null
        return runCatching {
            val b = reply.javaClass.getMethod("toBuilder").invoke(reply)
            // ViewInfo：会员弹窗/专享卡片/付费提示等全部子消息
            runCatching {
                val vi = b.javaClass.getMethod("getViewInfo").invoke(b) ?: return@runCatching
                val vib = vi.javaClass.getMethod("toBuilder").invoke(vi)
                for (name in VIP_VIEW_FIELDS) {
                    runCatching { vib.javaClass.getMethod("clear$name").invoke(vib) }
                }
                setByType(b, "setViewInfo", vib.javaClass.getMethod("build").invoke(vib))
            }
            // business：试看语义（isPreview / limitActionType）
            runCatching {
                val biz = b.javaClass.getMethod("getBusiness").invoke(b) ?: return@runCatching
                val bb = biz.javaClass.getMethod("toBuilder").invoke(biz)
                runCatching {
                    bb.javaClass.getMethod("setIsPreview", Boolean::class.javaPrimitiveType)
                        .invoke(bb, false)
                }
                runCatching {
                    bb.javaClass.getMethod("setLimitActionType", Int::class.javaPrimitiveType)
                        .invoke(bb, 0)
                }
                setByType(b, "setBusiness", bb.javaClass.getMethod("build").invoke(bb))
            }
            b.javaClass.getMethod("build").invoke(b)
        }.getOrNull()
    }

    /**
     * **按参数类型挑 setter 重载**（`UnlockPlayInject` 同款，已踩过的坑）：
     * protobuf Builder 上 `setXxx(Message)` 与 `setXxx(Message.Builder)` 同名，
     * 按名字取返回顺序不保证，传错类型抛 `argument type mismatch` 且被 runCatching 吞掉。
     */
    private fun setByType(builder: Any, name: String, value: Any): Boolean {
        for (m in builder.javaClass.methods) {
            if (m.name != name || m.parameterCount != 1) continue
            if (!m.parameterTypes[0].isInstance(value)) continue
            if (runCatching { m.invoke(builder, value) }.isSuccess) return true
        }
        return false
    }

    /** 要清掉的 `ViewInfo` 子消息（名字与 UnlockPlayInject 的 dex 实测清单一致）。 */
    private val VIP_VIEW_FIELDS = listOf(
        "Dialog", "ExtDialog", "Toast", "ExtToast", "PopWin",
        "PayTip", "TryWatchPromptBar", "HighDefinitionTrialInfo",
        "EndPage", "DemandNoPayEpids", "CouponInfo",
    )

    // ------------------------------------------------------------ 登记

    private fun register(resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE, SIG, resolved, armed, reason)
    }

    private fun registerPgc(resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE, SIG_PGC, resolved, armed, reason)
    }

    private fun registerIntro(resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE, SIG_INTRO, resolved, armed, reason)
    }
}
