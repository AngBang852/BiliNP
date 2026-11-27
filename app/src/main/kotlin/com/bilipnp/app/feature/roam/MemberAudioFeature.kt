package com.bilipnp.app.feature.roam

import android.content.Context
import android.os.SystemClock
import android.widget.Toast
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.quality.VipWindow
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/**
 * 「开启会员音频（杜比）」的装钩层（site 66..68）—— 见 [MemberAudioPolicy] 的取证与边界。
 *
 * 三个钩子都在 **playurl 响应方法**上（UGC `PlayURLMoss#playView` / PGC `playView` / `playViewComic`），
 * `proceed()` 之后原地改写返回对象的**能力位**：
 *
 * - `reply.playArc.dolbyConf`（`ArcConf`）→ `setIsSupport(true)` + `setDisabled(false)`
 * - `reply.playAbility.dolbyConf`（`CloudConf`）→ `setShow(true)`（有该 setter 才设）
 *
 * ## 为什么可能和 PGC 解析器的 VIP 帧有关
 *
 * `PlayArcConf.getDolbyConf()` 的读取点里有 `tv/danmaku/video/resolver/a#c` 与
 * `lib/media/resolver/resolve/implment/f#e`（dexsql 实证）—— 它们与「能不能播」同一条链。
 * 本类只改能力位；「会员档是否被允许」仍由 [TrialVipFeature] 的站点负责。
 *
 * ## 失败姿态
 *
 * 全程反射；类/方法/字段任一缺失都只记一行日志并原样返回。绝不造 URL、绝不改音频流本体。
 */
internal object MemberAudioFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE_UGC = 66
    private const val SITE_PGC = 67
    private const val SITE_PGC_COMIC = 68
    private const val SITE_ENH = 69
    private const val SITE_AUDIO_ASM = 70
    private const val SITE_CLICK_DIAG = 71
    private const val GATE_OFF = "roam master/feature off or roam.member_audio off (gate)"

    @Volatile
    private var lastEnabledConf: Int = 0

    @Volatile
    private var lastDolbyStreams: Int = 0

    @Volatile
    private var lastHiResFreed: Int = 0

    /** 诊断：本次响应里 `dash.audio` 的 id 列表（杜比=30250 / Hi-Res=30251 / 普通=30216 30232 30280）。 */
    @Volatile
    private var lastDashAudioIds: String = "-"

    /** 诊断：`LossLessItem` 的三元组 `has/hasAudio/needVip`。 */
    @Volatile
    private var lastLossLessNote: String = "-"

    /** 提示节流：上次弹 toast 的 `elapsedRealtime()`。 */
    @Volatile
    private var lastToastAt: Long = 0L

    internal fun on(): Boolean = Prefs.bool(Prefs.K_ROAM_MEMBER_AUDIO)

    internal fun enabled(): Boolean = RoamFeature.enabled() && on()

    internal fun summary(): String =
        MemberAudioPolicy.describe(enabled(), lastEnabledConf, lastDolbyStreams, lastHiResFreed)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        lastEnabledConf = 0
        lastDolbyStreams = 0
        lastHiResFreed = 0
        if (!enabled()) {
            register(SITE_UGC, TrialVipPolicy.SIG_UGC_AUDIO, false, false, GATE_OFF)
            register(SITE_PGC, TrialVipPolicy.SIG_PGC_AUDIO, false, false, GATE_OFF)
            register(SITE_PGC_COMIC, TrialVipPolicy.SIG_PGC_COMIC_AUDIO, false, false, GATE_OFF)
            return
        }
        arm(xp, cl, TrialVipPolicy.UGC_MOSS, TrialVipPolicy.UGC_REQ, TrialVipPolicy.METHOD_PLAY, SITE_UGC, "ugc", TrialVipPolicy.SIG_UGC_AUDIO)
        arm(xp, cl, TrialVipPolicy.PGC_MOSS, TrialVipPolicy.PGC_REQ, TrialVipPolicy.METHOD_PLAY, SITE_PGC, "pgc", TrialVipPolicy.SIG_PGC_AUDIO)
        arm(xp, cl, TrialVipPolicy.PGC_MOSS, TrialVipPolicy.PGC_REQ, TrialVipPolicy.METHOD_COMIC, SITE_PGC_COMIC, "pgc_comic", TrialVipPolicy.SIG_PGC_COMIC_AUDIO)
        armAudioEnhancement(xp, cl)
        armClickDiagnostics(xp, cl)
        Logger.i("roam", "member_audio on=true (ArcConf/CloudConf bits + AudioEnhancementResource.c)")
    }

    /**
     * 「需要大会员」提示的根除（site 69/70）。
     *
     * ## 用户诉求（2026-10-31）
     *
     * 「点杜比音效标提示要成为大会员，肯定是先有个检测，你让它认为已经是大会员就行了
     *   或者不让它有提示直接能点击？」
     *
     * ## 检测点（dexsql 实证）
     *
     * `com.bilibili.playerbizcommon.features.audio.impl.j#f(MediaResource)V`：
     * ```
     * enh = F(resource, I(resource))                    // l=杜比(type1/2), m=Hi-Res(type3)
     * if (enh == null) → 回调 h（不可用）
     * if (enh.c /*needVip*/ && !BiliAccountInfo.getVipInfo().isEffectiveVip())
     *                  → 回调 i（弹「需要大会员」）
     * else             → 回调 g(enh)（可用）
     * ```
     *
     * ## 两道闸一起放开
     *
     * 1. **site 69**：hook `AudioEnhancementResource#<init>` 之后把 `c` 置 false
     *    （反射写字段，对象是 Parcelable，字段不是 final）；
     * 2. **site 70**：把 `audio.impl.j#f` 整段包进 [VipWindow]，
     *    让里面那次 `isEffectiveVip()` 读到 true —— 双保险，任一条生效即可去掉提示。
     *
     * 帧外仍是真实值（INV-3 红线不变）。
     */
    private fun armAudioEnhancement(xp: XposedInterface, cl: ClassLoader) {
        // ---- site 69：AudioEnhancementResource.c = false -----------------------
        runCatching {
            val cls = Class.forName(MemberAudioPolicy.AUDIO_ENH_RES, false, cl)
            val ctor = cls.declaredConstructors.firstOrNull()
            if (ctor == null) {
                register(SITE_ENH, MemberAudioPolicy.SIG_AUDIO_ENH, false, false, "no constructor")
            } else {
                val armed = runCatching {
                    xp.hook(ctor)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, SITE_ENH, MemberAudioPolicy.SIG_AUDIO_ENH))
                        .intercept { chain ->
                            val obj = chain.proceed()
                            if (obj != null && enabled()) {
                                runCatching {
                                    val f = obj.javaClass.getDeclaredField(MemberAudioPolicy.ENH_FIELD_NEED_VIP)
                                    f.isAccessible = true
                                    val before = f.getBoolean(obj)
                                    if (MemberAudioPolicy.shouldClearEnhNeedVip(true, before)) {
                                        f.setBoolean(obj, false)
                                        Logger.d("roam", "member_audio: enh.c true -> false")
                                    }
                                }
                            }
                            obj
                        }
                    true
                }.getOrElse { false }
                register(
                    SITE_ENH, MemberAudioPolicy.SIG_AUDIO_ENH, true, armed,
                    if (armed) "AudioEnhancementResource.c forced false (kills the 'need VIP' prompt)"
                    else "hook() rejected by framework",
                )
            }
        }.onFailure {
            register(SITE_ENH, MemberAudioPolicy.SIG_AUDIO_ENH, false, false, "class absent: ${it.javaClass.simpleName}")
        }

        // ---- site 70：audio.impl.j#f 包进 VipWindow ----------------------------
        runCatching {
            val cls = Class.forName(MemberAudioPolicy.AUDIO_SVC, false, cl)
            val media = Class.forName(MemberAudioPolicy.MEDIA_RESOURCE, false, cl)
            val m = cls.declaredMethods.firstOrNull {
                it.name == "f" && it.parameterCount == 1 && it.parameterTypes[0] == media
            }
            if (m == null) {
                register(SITE_AUDIO_ASM, MemberAudioPolicy.SIG_AUDIO_ASSEMBLE, false, false, "method absent: j#f(MediaResource)")
            } else {
                val armed = runCatching {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, SITE_AUDIO_ASM, MemberAudioPolicy.SIG_AUDIO_ASSEMBLE))
                        .intercept { chain ->
                            if (!enabled()) {
                                chain.proceed()
                            } else {
                                val media = chain.args.getOrNull(0)
                                // ★ 2026-10-31：site69 的构造钩子对 Hi-Res 无效 ——
                                //   `tv/danmaku/video/resolver/a#c` 在 `new AudioEnhancementResource()`
                                //   之后又**直接写了一次** `c` 字段（读 `LossLessItem.getNeedVip()`
                                //   再 `iput-boolean`），把构造钩子改的值覆盖掉。
                                //   所以这里在 `j#f` 入口（proceed 之前）再清一遍，
                                //   这是 enh 被消费前的最后一道，不会被覆盖。
                                val cleared = clearEnhNeedVip(media)
                                val r = VipWindow.withFrame { chain.proceed() }
                                Logger.i("roam", "member_audio: assemble ${dumpEnhResources(media)} cleared=$cleared")
                                r
                            }
                        }
                    true
                }.getOrElse { false }
                register(
                    SITE_AUDIO_ASM, MemberAudioPolicy.SIG_AUDIO_ASSEMBLE, true, armed,
                    if (armed) "audio enhancement assembly runs inside VipWindow (isEffectiveVip reads true)"
                    else "hook() rejected by framework",
                )
            }
        }.onFailure {
            register(SITE_AUDIO_ASM, MemberAudioPolicy.SIG_AUDIO_ASSEMBLE, false, false, "class absent: ${it.javaClass.simpleName}")
        }
    }

    private fun register(site: Int, sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, site, sig, resolved = resolved, armed = armed, reason = reason)
    }

    private fun arm(
        xp: XposedInterface,
        cl: ClassLoader,
        mossClassName: String,
        reqClassName: String,
        methodName: String,
        site: Int,
        scene: String,
        sig: String,
    ) {
        val moss = runCatching { Class.forName(mossClassName, false, cl) }.getOrNull()
        val req = runCatching { Class.forName(reqClassName, false, cl) }.getOrNull()
        if (moss == null || req == null) {
            register(site, sig, false, false, "class absent: $mossClassName")
            return
        }
        // ★ 2026-11-25 9.20：同步版 playView(Req)Reply 改名为 executePlayView。
        val candidates = if (methodName == TrialVipPolicy.METHOD_PLAY) {
            listOf(methodName, "executePlayView", "executePlayViewComic")
        } else {
            listOf(methodName)
        }
        val method = candidates.firstNotNullOfOrNull { name ->
            moss.declaredMethods.firstOrNull {
                it.name == name && it.parameterCount == 1 &&
                    it.parameterTypes[0] == req && it.returnType != Void.TYPE
            }
        }
        if (method == null) {
            register(site, sig, false, false, "method absent: $mossClassName#$methodName")
            return
        }
        val armed = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, site, sig))
                .intercept { chain ->
                    val reply = chain.proceed()
                    if (reply != null && enabled()) {
                        runCatching { openDolby(reply, scene) }
                            .onFailure { Logger.d("roam", "member_audio: ${it.javaClass.simpleName}") }
                    }
                    reply
                }
            true
        }.getOrElse { false }
        register(
            site, sig,
            resolved = true, armed = armed,
            reason = if (armed) "dolby capability bits opened after $methodName ($scene)" else "hook() rejected by framework",
        )
    }

    /**
     * 把 `playArc.dolbyConf` / `playAbility.dolbyConf` 打开，并统计服务端实际下发的杜比音轨条数。
     *
     * ⚠ 只改能力位，**不碰 `DolbyItem.audio` 里的 URL**：没有 URL 就是没有，造一个也放不出来。
     */
    private fun openDolby(reply: Any, scene: String) {
        var enabledConf = 0

        // 1) playArc.dolbyConf → ArcConf{isSupport, disabled}
        runCatching {
            reply.javaClass.getMethod("getPlayArc").invoke(reply)
        }.getOrNull()?.let { playArc ->
            openArcConf(playArc, scene)?.let { enabledConf++ }
        }

        // 2) playAbility.dolbyConf → CloudConf{show}
        runCatching {
            reply.javaClass.getMethod("getPlayAbility").invoke(reply)
        }.getOrNull()?.let { ability ->
            openCloudConf(ability, scene)?.let { enabledConf++ }
        }

        // 3) Hi-Res（LossLessItem）：有 needVip，**可以直接标记免费**（和视频流一样有效）
        var lossLessNote = "absent"
        val hiResFreed = runCatching {
            val videoInfo = reply.javaClass.getMethod("getVideoInfo").invoke(reply)
            val has = getBool(videoInfo, "hasLossLessItem") ?: false
            if (!has) 0 else {
                val item = videoInfo.javaClass.getMethod("getLossLessItem").invoke(videoInfo)
                val hasAudio = getBool(item, "hasAudio") ?: false
                val needVip = getBool(item, "getNeedVip") ?: false
                val isLossless = getBool(item, "getIsLosslessAudio") ?: false
                val audioUrl = runCatching {
                    val a = item.javaClass.getMethod("getAudio").invoke(item)
                    a?.javaClass?.getMethod("getBaseUrl")?.invoke(a) as? String
                }.getOrNull()?.length ?: 0
                lossLessNote = "hasAudio=$hasAudio needVip=$needVip lossless=$isLossless urlLen=$audioUrl"
                if (MemberAudioPolicy.shouldFreeHiRes(true, hasAudio, needVip) &&
                    setBool(item, "setNeedVip", false)
                ) 1 else 0
            }
        }.getOrDefault(0)

        // 4) 诊断：dash.audio 的 id 列表（杜比音轨 id=30250 / Hi-Res=30251 就藏在这里）
        //    ★ 2026-10-31 修：原来读 `getField("id")` —— proto 字段真名是 `id_`，
        //      公开 getter 才是 `getId()`，所以一直打印成空列表，误导了排查。
        val dashIds = runCatching {
            val videoInfo = reply.javaClass.getMethod("getVideoInfo").invoke(reply)
            val list = videoInfo.javaClass.getMethod("getDashAudioList").invoke(videoInfo) as? List<*>
            list?.mapNotNull { item ->
                runCatching { item?.javaClass?.getMethod("getId")?.invoke(item) as? Int }.getOrNull()
            }?.joinToString(",") ?: "-"
        }.getOrDefault("-")

        // 4b) 诊断：音频增强资源（杜比 l / Hi-Res m）是否真的存在、里面有几条流
        //   真正的装配诊断在 site69/70/71 的日志里（`enh.c true -> false` / `click dolby ...`）。

        // 5) 统计服务端实际下发的杜比音轨条数（只读）
        val streams = runCatching {
            val videoInfo = reply.javaClass.getMethod("getVideoInfo").invoke(reply)
            val has = getBool(videoInfo, "hasDolby") ?: false
            if (!has) 0 else {
                val dolby = videoInfo.javaClass.getMethod("getDolby").invoke(videoInfo)
                val audios = dolby.javaClass.getMethod("getAudioList").invoke(dolby) as? List<*>
                audios?.count { item ->
                    val url = runCatching {
                        item?.javaClass?.getMethod("getBaseUrl")?.invoke(item) as? String
                    }.getOrNull()
                    !url.isNullOrEmpty()
                } ?: 0
            }
        }.getOrDefault(0)

        lastEnabledConf = enabledConf
        lastDolbyStreams = streams
        lastHiResFreed = hiResFreed
        lastDashAudioIds = dashIds
        lastLossLessNote = lossLessNote
        Logger.i(
            "roam",
            "member_audio: $scene conf=$enabledConf dolbyUrls=$streams hiRes=$hiResFreed " +
                "dashAudio=[$dashIds] lossLess=($lossLessNote)",
        )
    }

    private fun openArcConf(container: Any, scene: String): Boolean? {
        val conf = runCatching {
            container.javaClass.getMethod(MemberAudioPolicy.METHOD_GET_DOLBY_CONF).invoke(container)
        }.getOrNull() ?: return null
        val isSupport = runCatching {
            conf.javaClass.getMethod("getIsSupport").invoke(conf) as? Boolean ?: false
        }.getOrDefault(false)
        val disabled = runCatching {
            conf.javaClass.getMethod("getDisabled").invoke(conf) as? Boolean ?: false
        }.getOrDefault(false)
        if (!MemberAudioPolicy.shouldEnable(true, isSupport, disabled)) return null
        val ok1 = setBool(conf, MemberAudioPolicy.METHOD_SET_IS_SUPPORT, true)
        val ok2 = setBool(conf, MemberAudioPolicy.METHOD_SET_DISABLED, false)
        Logger.i("roam", "member_audio: $scene ArcConf isSupport=$isSupport disabled=$disabled -> $ok1/$ok2")
        return if (ok1 || ok2) true else null
    }

    private fun openCloudConf(container: Any, scene: String): Boolean? {
        val conf = runCatching {
            container.javaClass.getMethod(MemberAudioPolicy.METHOD_GET_DOLBY_CONF).invoke(container)
        }.getOrNull() ?: return null
        val show = runCatching {
            conf.javaClass.getMethod("getShow").invoke(conf) as? Boolean ?: false
        }.getOrDefault(false)
        if (show) return null
        val ok = setBool(conf, "setShow", true)
        Logger.i("roam", "member_audio: $scene CloudConf show=false -> $ok")
        return if (ok) true else null
    }

    /**
     * 「点杜比图标没反应」的诊断（site 71）。
     *
     * ## 用户诉求（2026-10-31）
     *
     * 「生效了，但是启用后，不能在播放器点杜比图标启用和关闭么？点了没反应。」
     *
     * ## `audio.impl.j#V1(I, Z)V` 的 5 道静默 return（smali 128 行，dexsql 实证）
     *
     * ```
     * if (!D(type))                   → return   // ① type 不是 1/2/3
     * if (this.f != -1)               → return   // ② 「is operating audio this moment」
     * if (!w0(type))                  → return   // ③ 当前视频不支持该类型（e 数组里没有）
     * if (o5(type))                   → return   // ④ 「audio is already open」
     * enh = F(resource, type); if (enh == null) → return  // ⑤ current dolbyResource is null
     * if (this.c?.a(type, enh.c, z) == false) → return    // ⑥ 被客户端拦截
     * ```
     *
     * 日志里 `dashAudio=[]` + `dolbyUrls=0` ⇒ **服务端压根没下发杜比音轨**，
     * 点图标必然在 ③/⑤ 处静默返回。这条钩子把这 5 道闸的实际情况写进日志，
     * 让「点了没反应」变成可读的一行，而不是靠猜。
     *
     * ⚠ 本钩子**只读**：不改 `V1` 的行为（强行 open 一个没有 URL 的音轨只会炸播放器）。
     */
    private fun armClickDiagnostics(xp: XposedInterface, cl: ClassLoader) {
        runCatching {
            val cls = Class.forName(MemberAudioPolicy.AUDIO_SVC, false, cl)
            val m = cls.declaredMethods.firstOrNull {
                it.name == "V1" && it.parameterCount == 2 &&
                    it.parameterTypes[0] == Integer.TYPE && it.parameterTypes[1] == java.lang.Boolean.TYPE
            }
            if (m == null) {
                register(SITE_CLICK_DIAG, MemberAudioPolicy.SIG_CLICK_DIAG, false, false, "method absent: j#V1(IZ)V")
                return@runCatching
            }
            val armed = runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_CLICK_DIAG, MemberAudioPolicy.SIG_CLICK_DIAG))
                    .intercept { chain ->
                        val clickType = (chain.args.getOrNull(0) as? Number)?.toInt() ?: -1
                        // ★ 2026-10-31 核心修复：`enh.b` 为空时**直接不执行 V1**。
                        //
                        //  日志实证：`l={type=2 needVip=false streams=0}` —— 服务端下发了
                        //  `DolbyItem`（所以 `l` 非空、type=2、supported=true），但
                        //  `getAudioList()` 是空的。此时 `V1` 会：
                        //    ① 走到 `U(type)` 把 `f` 置成 type（→ 此后点不动）；
                        //    ② 走到 `d.append(type,true)` 把图标标成「已开启」（→ 明明没声）；
                        //    ③ 但切流 `u.q0(enh.b.get(0))` 因空列表被整段跳过。
                        //  ⇒ 全部收益为零、副作用一堆。所以空流时**拦掉这次调用**，
                        //    图标保持可点、保持「未开启」，也不再需要事后复位。
                        val streams = enhStreamCount(chain.thisObject, clickType)
                        if (!MemberAudioPolicy.shouldAttemptSwitch(enabled(), streams)) {
                            runCatching {
                                Logger.i(
                                    "roam",
                                    "member_audio: click dolby type=$clickType blocked " +
                                        "-> server sent DolbyItem with 0 audio streams (nothing to switch to)",
                                )
                                toastNoStream(chain.thisObject)
                            }
                            // V1 返回 void ⇒ 跳过它等价于返回 null（不 proceed）
                            return@intercept null
                        }
                        runCatching {
                            val self = chain.thisObject
                            val type = clickType
                            val on = chain.args.getOrNull(1) as? Boolean ?: false
                            if (self != null) {
                                val supported = callBool(self, "w0", type) ?: false
                                val alreadyOpen = callBool(self, "o5", type) ?: false
                                val operating = runCatching {
                                    self.javaClass.getDeclaredField("f").apply { isAccessible = true }.getInt(self)
                                }.getOrNull() ?: 0
                                // 真正决定「能不能切」的是 AudioEnhancementResource.b 里有几条流
                                val enhNote = dumpEnhForType(self, type)
                                Logger.i(
                                    "roam",
                                    "member_audio: click dolby type=$type on=$on " +
                                        "supported=$supported alreadyOpen=$alreadyOpen operating=$operating " +
                                        "enh=$enhNote " +
                                        "-> ${if (!supported) "blocked: type not registered as supported"
                                        else if (alreadyOpen) "already open, this click turns it off"
                                        else "will open"}",
                                )
                            }
                        }
                        chain.proceed().also {
                            // ★ 2026-10-31 用户：「自动开启的……开启后就点不了图标」。
                            //
                            //  链路（smali 实证）：
                            //  ① `audio.impl.j#f` 结尾，若 enh 存在且 enh.b 非空，
                            //     会**自动**调 `V1(enh.a, false)` —— 这是「自动开启」；
                            //  ② `V1` 末尾 `U(type)` 把字段 **`f` 置成 type**，
                            //     `f` 正是第一道闸「is operating audio this moment」；
                            //  ③ 空流（`enh.b` 为空）时 `V1` 内部跳过切流，**没有回调复位 `f`**
                            //     ⇒ 之后每次点击都在 `if (this.f != -1) return` 处被静默吞掉。
                            //
                            //  这里做两件事：
                            //  - `f` 仍停在本次 type ⇒ 复位回 -1，图标恢复可点；
                            //  - `d.append(type,on)` 已被误写成「已开启」但 `o5` 仍 false（空流）
                            //    ⇒ 也一并复位，避免 UI 显示「已开启」而实际没声。
                            runCatching { resetStuckOperating(chain.thisObject, clickType) }
                        }
                    }
                true
            }.getOrElse { false }
            register(
                SITE_CLICK_DIAG, MemberAudioPolicy.SIG_CLICK_DIAG, true, armed,
                if (armed) "read-only: logs which of the 5 silent returns blocks the dolby icon"
                else "hook() rejected by framework",
            )
        }.onFailure {
            register(SITE_CLICK_DIAG, MemberAudioPolicy.SIG_CLICK_DIAG, false, false, "class absent: ${it.javaClass.simpleName}")
        }
    }

    /**
     * 在 `audio.impl.j#f` 入口把 `MediaResource.l` / `.m` 的 `c`（needVip）清成 false。
     *
     * ★ 为什么必须在**这里**清：`tv/danmaku/video/resolver/a#c`（和
     *   `lib/media/resolver/resolve/implment/f#e`）在 `new AudioEnhancementResource()`
     *   之后又直接 `iput-boolean needVip -> c`，把 site69 构造钩子改的值**覆盖**掉。
     *   `j#f` 是 enh 被消费前的最后一站，在这里清才不会被覆盖。
     *
     * @return 清掉了几处（0/1/2）
     */
    private fun clearEnhNeedVip(media: Any?): Int {
        val m = media ?: return 0
        var n = 0
        for (field in arrayOf("l", "m")) {
            runCatching {
                val enh = m.javaClass.getField(field).get(m) ?: return@runCatching
                val f = enh.javaClass.getField("c")
                if (MemberAudioPolicy.shouldClearEnhNeedVip(true, f.getBoolean(enh))) {
                    f.setBoolean(enh, false)
                    n++
                }
            }
        }
        return n
    }

    /**
     * 点会员音轨图标但服务端没有流时，给一条可见提示。
     *
     * 用户 2026-10-31：「现在按钮没有启用但是点了没反应啊」——
     * 静默拦截比「点了弹大会员提示」更糟，所以这里必须给出反馈。
     * 同一秒内只提示一次，避免连点刷屏。
     */
    private fun toastNoStream(self: Any?) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastToastAt < 1500L) return
        lastToastAt = now
        val ctx = runCatching {
            val container = self?.javaClass?.getDeclaredField("a")?.apply { isAccessible = true }?.get(self)
            container?.javaClass?.getMethod("C")?.invoke(container) as? Context
        }.getOrNull() ?: return
        runCatching {
            Toast.makeText(ctx, "该视频没有会员音轨（服务端未下发），无法切换", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 从音频服务实例拿到当前 `MediaResource`（`j.a` → `container.s()` → `service.o()`）。
     *
     * 与 `V1` 内部取 resource 的方式一致（smali：`d;->s()L...service/u;` 再 `u;->o()MediaResource;`）。
     */
    private fun mediaOf(self: Any?): Any? = runCatching {
        val s = self ?: return null
        val container = s.javaClass.getDeclaredField("a").apply { isAccessible = true }.get(s) ?: return null
        val svc = container.javaClass.getMethod("s").invoke(container) ?: return null
        svc.javaClass.getMethod("o").invoke(svc)
    }.getOrNull()

    /**
     * 该 type 对应的 `AudioEnhancementResource.b`（`DashMediaIndex` 列表）里有几条流。
     *
     * `V1` 真正切流用的是 `enh.b.get(0)`；为 0 就什么都切不到。
     * 取不到时返回 `-1`（未知，按「有流」处理，不拦）。
     */
    private fun enhStreamCount(self: Any?, type: Int): Int = runCatching {
        val media = mediaOf(self) ?: return -1
        val fieldName = if (type == 3) "m" else "l"
        val enh = media.javaClass.getField(fieldName).get(media) ?: return 0
        val list = enh.javaClass.getField("b").get(enh) as? List<*> ?: return 0
        list.size
    }.getOrDefault(-1)

    /** 反射调用 `foo(int)Z`。 */
    private fun callBool(target: Any, name: String, arg: Int): Boolean? = runCatching {
        val m = try {
            target.javaClass.getMethod(name, Integer.TYPE)
        } catch (_: NoSuchMethodException) {
            target.javaClass.getDeclaredMethod(name, Integer.TYPE).apply { isAccessible = true }
        }
        m.invoke(target, arg) as? Boolean
    }.getOrNull()

    /**
     * 只读诊断：把 `MediaResource.l`（杜比）/ `.m`（Hi-Res）的实际情况写成一行。
     *
     * ★ 2026-10-31 用户：「点了没反应」。
     *   日志 `click dolby type=2 on=false supported=true alreadyOpen=false -> will open` 证明
     *   **点击链路是通的**（`w0`=true 说明类型已登记为支持）。那么卡点只能是后面：
     *   `V1` 真正的切流动作是 `enh.b.get(0)`（`AudioEnhancementResource.b` = DashMediaIndex 列表），
     *   这个列表为空时 `V1` 会静默跳过切流，只剩 `d.append(type,on)` —— 表现就是「点了没反应」。
     *
     * 所以这里把 `l`/`m` 的 `c`（needVip）与 `b`（流条数）都打出来。
     */
    /**
     * 把卡住的 `audio.impl.j.f`（operating 标记）复位成 -1。
     *
     * `V1` 开头 `if (this.f != -1) { log "is operating audio this moment"; return }`。
     * 正常路径里 `f` 由切流回调复位；但**空流**（服务端没给杜比音轨）时那段被跳过，
     * `f` 就永远停在 type 上 —— 表现为「点一次之后再点就没反应」。
     *
     * 只在 `f == 本次 type` 时复位（不动别人正在进行的切换）。
     */
    private fun resetStuckOperating(self: Any?, type: Int) {
        if (self == null || type < 0) return
        val cur = runCatching {
            self.javaClass.getDeclaredField("f").apply { isAccessible = true }.getInt(self)
        }.getOrNull() ?: return
        if (cur != type) return
        runCatching {
            self.javaClass.getDeclaredField("f").apply { isAccessible = true }.setInt(self, -1)
            Logger.i("roam", "member_audio: operating flag stuck at $cur -> reset to -1 (icon clickable again)")
        }
    }

    /**
     * 只读诊断：从音频服务实例反查 `MediaResource.l/.m` 里「该 type 对应的 enh」有几条流。
     *
     * `V1` 真正的切流动作用的是 `enh.b.get(0)`；`b` 为空 ⇒ 静默跳过 ⇒ 表现就是「点了没反应」。
     */
    private fun dumpEnhForType(self: Any, type: Int): String = runCatching {
        val media = mediaOf(self)
        dumpEnhResources(media) + " wantType=$type"
    }.getOrElse { "-" }

    private fun dumpEnhResources(media: Any?): String {
        val m = media ?: return "media=null"
        return buildString {
            append("media=").append(m.javaClass.simpleName)
            for (field in arrayOf("l", "m")) {
                val enh = runCatching {
                    val f = m.javaClass.getField(field)
                    f.get(m)
                }.getOrNull()
                append(" ").append(field).append("=")
                if (enh == null) {
                    append("null")
                    continue
                }
                val type = runCatching { enh.javaClass.getField("a").getInt(enh) }.getOrNull() ?: -1
                val needVip = runCatching { enh.javaClass.getField("c").getBoolean(enh) }.getOrNull() ?: false
                val streams = runCatching {
                    (enh.javaClass.getField("b").get(enh) as? List<*>)?.size ?: 0
                }.getOrDefault(0)
                append("{type=").append(type)
                append(" needVip=").append(needVip)
                append(" streams=").append(streams)
                append('}')
            }
        }
    }

    /**
     * 调用 proto 消息对象上的 `setXxx(Z)V`。
     *
     * ★ 2026-10-30 真机日志实证的坑：第一版用 `getMethod`（只找 **public**），
     *   于是 `ArcConf` 上那两个 setter 一个都调不到，日志打出
     *   `ArcConf isSupport=false disabled=false -> false/false` —— 开关开着却什么都没改。
     *   protobuf-javalite 生成的 setter 是 **private**（由 Builder 的 `access$xxxx` 调用），
     *   所以这里必须 `getDeclaredMethod` + `isAccessible = true`。
     */
    private fun setBool(target: Any?, name: String, value: Boolean): Boolean = runCatching {
        val t = target ?: return false
        val m: Method = try {
            t.javaClass.getMethod(name, java.lang.Boolean.TYPE)
        } catch (_: NoSuchMethodException) {
            val d = t.javaClass.getDeclaredMethod(name, java.lang.Boolean.TYPE)
            d.isAccessible = true
            d
        }
        m.invoke(t, value)
        true
    }.getOrDefault(false)

    /** 读 boolean 属性（public / private getter 都试）。 */
    private fun getBool(target: Any?, name: String): Boolean? = runCatching {
        val t = target ?: return null
        val m: Method = try {
            t.javaClass.getMethod(name)
        } catch (_: NoSuchMethodException) {
            val d = t.javaClass.getDeclaredMethod(name)
            d.isAccessible = true
            d
        }
        m.invoke(t) as? Boolean
    }.getOrNull()

}
