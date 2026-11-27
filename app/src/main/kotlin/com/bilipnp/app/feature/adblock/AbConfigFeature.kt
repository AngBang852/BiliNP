package com.bilipnp.app.feature.adblock

import android.os.SystemClock
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * AB 配置面的**装钩层**（纯逻辑在 [AbConfigPolicy]，键表与开关映射都在那边）。
 *
 * ## 上游怎么做的，本模块为什么不照抄
 *
 * 上游 `patches/src/main/kotlin/app/revanced/patches/bilibili/misc/config/patch/ConfigPatch.kt`
 * 走的是**编译期字节码改写**：用 `ABSourceFingerprint`（`<clinit>` 里出现
 * `getMBean()Lcom/bilibili/lib/blconfig/internal/ABBean;`）+ `DDContractImplFingerprint` 找类，
 * 给 `(String,Boolean)Boolean` / `(String,String)String` 方法**克隆一份 `_Origin` 再包一层**
 * 调 integrations 的 `ConfigPatch.getAb/getConfig`。那是 ReVanced 打补丁路线（改字节码），
 * 本模块是 LSPosed 运行期模块，只能**钩**不能**改方法体** —— 对应的运行期等价物是：
 * 钩住宿主 `Contract` 实现类的 `get(String,Object)`，命中覆盖表就返回定值，否则
 * `chain.proceed()` 原样下发。与上游 `AbHook` 的语义一致（上游也是「命中表且开关开 →
 * 忽略 `origin` 返回定值；不在表里 → 返回 `origin`」）。
 *
 * ## 锚点（7.4.0 实测，`_scratch/implof.py` / `_scratch/dxq.py`）
 *
 * ```
 * Lcom/bilibili/lib/blconfig/ConfigManager;
 *   ab()Lcom/bilibili/lib/blconfig/Contract;     0x19 = PUBLIC|STATIC|FINAL（具体方法，可挂）
 *   getAb()Lcom/bilibili/lib/blconfig/Contract;  0x11 = PUBLIC|FINAL（实例 getter）
 * Lcom/bilibili/lib/blconfig/Contract;
 *   get(Ljava/lang/String;Ljava/lang/Object;)Ljava/lang/Object;  0x401 = PUBLIC|ABSTRACT（**不可挂**）
 * 实现 Contract 的类（implof.py 全量枚举，共 3 个）：
 *   Lcom/bilibili/lib/blconfig/c;              接口（Contract 的子接口，无 get 实现）
 *   Lcom/bilibili/lib/blconfig/internal/n;    public get(String,Object)Object 0x1041（合成/委托包装）
 *   Lcom/bilibili/lib/blconfig/internal/y;    public get(String,Object)Object 0x1    code=0x3ec4a4
 * ```
 *
 * ⇒ **不硬编码混淆类名**（`internal/n` / `internal/y` 都是混淆产物，随版本必变）：
 * 装机期先直接向宿主**要一个活的 Contract 实例**（反射调 `ConfigManager.ab()`，
 * 失败再试 `ConfigManager.instance()#getAb()`），拿到 `instance.javaClass` 后沿父类链找
 * **具体**的 `get(String,Object)Object` 再挂。若此刻宿主还没初始化（返回 null 或抛异常），
 * 退化为两个 watcher：挂 `ConfigManager.ab()`（[SITE_WATCH_STATIC]）与 `#getAb()`
 * （[SITE_WATCH_INSTANCE]），在**返回值**处补挂实现类 —— 幂等，且每次返回值都检查，
 * 因为宿主可能中途换实现类（委托链 / 用户维度切换）。
 *
 * ## 布尔定型层（上游 `isAb()` 指纹的**原样**落点）
 *
 * 上面那条 `Contract#get(String,Object)Object` 是**泛型汇聚点**，能兜住「宿主按泛型取值」的
 * 全部路径；但上游 `ConfigPatch` 真正针对的形状是 `(String,Boolean)Boolean`
 * （`isAb() = parameterTypes==[String,Boolean] && returnType==Boolean`）。
 * `dxq.py mtype '(Ljava/lang/String;Ljava/lang/Boolean;)Ljava/lang/Boolean;'` 全量扫描 7.4.0
 * 19 个 dex 得到 8 处命中，其中 **blconfig 家族的 5 处**是本钩子的靶子：
 *
 * ```
 * classes2.dex  Lcom/bilibili/lib/blconfig/internal/ABSource;    h(String,Boolean)Boolean  0x1
 * classes2.dex  Lcom/bilibili/lib/blconfig/internal/m;           j(String,Boolean)Boolean  0x1
 * classes2.dex  Lcom/bilibili/lib/blconfig/internal/o;           b(String,Boolean)Boolean  0x1
 * classes2.dex  Lcom/bilibili/gripper/container/blconfig/b;      getAB(String,Boolean)Boolean 0x1
 * classes2.dex  Lcom/bilibili/lib/blconfig/ConfigManager$UserDelegate;  getAB(…)Boolean  0x401 ⇒ 接口，不可挂
 * ```
 *
 * `internal/o` 与 `internal/m` 实现的是 `Contract` 的**子接口** `Lcom/bilibili/lib/blconfig/c;`
 * （`implof.py` 只列「直接实现某接口」的类，所以第一轮枚举 `Contract` 时把这两个漏了 ——
 * 这也是当初误判「`(String,Boolean)Boolean` 在 7.4.0 打空」的根因）。
 * 两个类的 `a(String,Z)Z` 与 `get(String,Object)Object` 分别是**基本类型重载**与
 * `0x1041` 合成桥，真正的布尔取值逻辑就是 `j` / `b`。
 *
 * 因此本钩子分两层装：泛型汇聚点（[SITE_GET]）保证不漏，布尔定型层保证「与宿主自己的
 * 取值路径同层」。定型层逐个方法挂钩、逐个类登记（[SITE_BOOL_BASE] 起顺序分配 site 号），
 * 命中不了就在报告里**如实记 MISS**，不静默。
 *
 * 剩下 3 处命中（`tv/danmaku/bili/ui/notice/a`、`bililive/playercore/context/{b,d}`）属于
 * **别的配置域**（通知 / 直播播放器上下文），键空间不同，不钩。
 *
 * ## 运行期语义（三条纪律）
 *
 * 1. **只改布尔键**：`chain.args[1]`（`defValue`）不是 `Boolean` 就一律放行。上游是无条件
 *    返回定值；本模块收窄为「只在这种键确实按布尔读取时才改」—— 同一个键若在别处被按
 *    其它类型读，返回 `Boolean` 会把 `ClassCastException` 打进宿主逻辑。宁漏勿误杀。
 * 2. **开关运行期生效**：覆盖表按 [SNAPSHOT_TTL_MS] 做短路缓存（不是装机期快照），
 *    用户在模块菜单改完开关 1 秒内生效，**不需要重启宿主**。
 * 3. **准入条件不是「开关有任一开」**：那是「装机期快照」思路的死结 —— 用户改开关时
 *    钩子还没装上，这次修改永远不生效。所以准入条件是「总闸开 且 (adblock 面或 roam 面开)」，
 *    开关全关时覆盖表为空，`get` 走 `map.isEmpty()` 快路径直接 `proceed()`，行为等同未装钩。
 *
 * ## 覆盖表覆盖范围
 *
 * 上游 `abHooks` 表逐条落地：六个菜单开关（AVIF / 隐私采集 / 旧版收藏 / P2P 上传 /
 * 非官方网页警告 / 频道中心）+ 复用「优选稳定CDN」开关的那半条 (`ijkplayer.p2p_download`)。
 * 上游同文件的 `configHooks`（字符串型 `getConfig`：`8760` 自动切清晰度、`5000` 初始化延迟、
 * `bv.enable_bv` 等）**不在本钩子的覆盖范围**：本模块这些设置各自有已落地的实现层
 * （如「显示AV号」走 [com.bilipnp.app.core.util.BvConverter] 链路），
 * 再叠一层字符串型 AB 覆盖只会打架。
 */
internal object AbConfigFeature {

    private const val F = HookRegistry.FEATURE_ADBLOCK

    /** 覆盖点本体：实现类的 `get(String,Object)`。 */
    private const val SITE_GET = 47

    /** 实现类解析（静态入口 `ConfigManager.ab()`）。 */
    private const val SITE_WATCH_STATIC = 48

    /** 实现类解析（实例入口 `ConfigManager#getAb()`）。 */
    private const val SITE_WATCH_INSTANCE = 49

    /**
     * 布尔定型层（`(String,Boolean)Boolean` 取值器）的 site **基号**。
     *
     * 每个命中类占一个号（顺序分配）：site 号本身不参与唯一性（[HookRegistry.makeId] 的
     * `feature.site.sigHash` 里 sig 带类名），分开只是为了让装钩报告一行一类、便于排查。
     */
    private const val SITE_BOOL_BASE = 50

    private const val SIG_GET = "adblock.ab_config(blconfig Contract#get boolean override)"
    private const val SIG_WATCH_STATIC = "adblock.ab_config(ConfigManager#ab impl resolution)"
    private const val SIG_WATCH_INSTANCE = "adblock.ab_config(ConfigManager#getAb impl resolution)"
    private const val SIG_BOOL_LAYER = "adblock.ab_config(typed boolean getter layer)"

    /** 布尔定型层 × 某个类的登记签名（类名进 sig ⇒ [HookRegistry.makeId] 的哈希天然唯一）。 */
    private fun sigBoolOf(label: String): String = "$SIG_BOOL_LAYER <$label>"

    /**
     * 7.4.0 实测的布尔定型取值器宿主（`dxq.py mtype` / `implof.py`，见类注释）。
     *
     * ⚠️ 全是**混淆名**，只对 7.4.0 成立：升级后逐个 MISS 会在装钩报告里**如实登记**
     * （不是静默失败）。主路径仍是「运行期向宿主要活实例」——本表是补网，因为
     * `Contract#get` 那个委托包装（`internal/n`）的字段里才藏着 `ABSource` / `internal/o`，
     * 光靠 `instance.javaClass` 的父类链**到不了**这一层。
     *
     * 为什么**不列** `ConfigManager$UserDelegate`：它是**接口**（`getAB` 为 `0x401`
     * PUBLIC|ABSTRACT，挂不了），唯一实现类就是下面第四行的 `gripper/…/blconfig/b`。
     * 同理不列 `gripper/laser/c`（最底层，形状是 1 参 `b(String)Boolean`，上游也没钩它）。
     */
    private val TYPED_CANDIDATE_CLASSES = listOf(
        // 9.20.0：反混淆后三个类都在 `internal` 子包下（不是 blconfig 根包）。
        "com.bilibili.lib.blconfig.internal.ABSource",
        "com.bilibili.lib.blconfig.internal.OverrideConfig",
        "com.bilibili.lib.blconfig.internal.OverrideFF",
        // 旧版兜底（7.4.0 混淆名）
        "com.bilibili.lib.blconfig.internal.m",
        "com.bilibili.lib.blconfig.internal.o",
        "com.bilibili.gripper.container.blconfig.b",
    )

    internal const val CLS_CONFIG_MANAGER = "com.bilibili.lib.blconfig.ConfigManager"

    private const val M_AB = "ab"
    private const val M_GET_AB = "getAb"
    private const val M_INSTANCE = "instance"
    private const val M_GET = "get"

    /** 覆盖表缓存的存活时间 = 菜单改开关 → 生效的最坏延迟。 */
    private const val SNAPSHOT_TTL_MS = 1000L

    private const val LOG_LIMIT = 5

    /** 门控关闭时的登记文案（三条 site 共用）。 */
    private const val GATE_OFF_NOTE = "总闸或 adblock/roam 两面全关（未装钩）"

    /** 已挂上 `get` 的实现类（幂等去重）。 */
    private val hookedImpls = ConcurrentHashMap.newKeySet<Class<*>>()

    /**
     * 已挂上覆盖点的**目标方法**（`声明类#方法名`）。
     *
     * [hookedImpls] 去重的是「实现类」，这里再去重一层「目标方法」：不同的实现类
     * （`#ab()` 拿到的 `internal.o`、`#getAb()` 拿到的包装类）沿父类链可能落到**同一个**
     * 声明方法上，而 `xp.hook` 用同一个 id 挂两次是**静默替换**语义（旧 handle 失效）。
     */
    private val hookedTargets = ConcurrentHashMap.newKeySet<String>()

    /**
     * site47 的登记是否已经写过（装机期或运行期补挂，二者只会有一个赢）。
     *
     * 写过之后运行期再挂上同一 site，必须走 `HookRegistry.register(update = true)` 改写，
     * 否则就是同 id 二次注册（fail-loud 的 `DUPLICATE hook id=…`）—— 真机 2026-10-16 实测踩过。
     */
    private val getRegistered = AtomicBoolean(false)

    /**
     * 整个 [install] 只跑一次。
     *
     * 装载点已移到 `Module.onHostReady`（DexKit 之前，见 [install] 的 KDoc）；这里再留一道
     * 守卫是因为 [nextBoolSite] 是按「挂一类吃一个号」分配的 —— 重复装机不光重复登记，还会
     * 让布尔定型层号段白白往后漂，报告里的 site 号就再也对不上文档。
     */
    private val installOnce = AtomicBoolean(false)

    private val getHits = AtomicInteger(0)
    private val typeSkips = AtomicInteger(0)

    /** 布尔定型层已挂钩的方法（`声明类#方法名`，跨类去重：父类那份只准挂一次）。 */
    private val boolHooked = ConcurrentHashMap.newKeySet<String>()

    /** 布尔定型层已处理过的类（含「处理了但没命中」，避免 watcher 每次返回值都重扫）。 */
    private val boolArmedClasses = ConcurrentHashMap.newKeySet<String>()

    /** 布尔定型层 site 号分配游标。 */
    private val boolSiteSeq = AtomicInteger(0)

    @Volatile
    private var snapshotAt = 0L

    @Volatile
    private var snapshot: Map<String, Boolean> = emptyMap()

    // ---- 开关 → 覆盖表（纯逻辑在 AbConfigPolicy）--------------------------------

    /**
     * 从 `Prefs` 读开关。
     *
     * 每个开关都**同时**受自己那一面的 feature 闸（[Prefs.K_FEAT_ADBLOCK] / [Prefs.K_FEAT_ROAM]）
     * 与总闸 [Prefs.K_MASTER] 约束：本钩子一个挂两个 feature 面（adblock 的 AVIF / 隐私采集，
     * roam 的收藏 / 频道 / P2P / 网页警告），不能因为「钩子装了」就绕过某一面的总开关。
     *
     * 最后一项不是新菜单开关：上游把 `ijkplayer.p2p_download` 挂在已有的「优选稳定CDN」上
     * （见 [AbConfigPolicy.KEY_P2P_DOWNLOAD]），本模块同样复用它。
     */
    private fun switches(): AbConfigPolicy.Switches = AbConfigPolicy.Switches(
        disableAvif = gate(Prefs.K_FEAT_ADBLOCK, Prefs.K_ADBLOCK_DISABLE_AVIF),
        disallowPrivacy = gate(Prefs.K_FEAT_ADBLOCK, Prefs.K_ADBLOCK_DISALLOW_PRIVACY),
        forceOldFav = gate(Prefs.K_FEAT_ROAM, Prefs.K_ROAM_FORCE_OLD_FAV),
        disableP2pUpload = gate(Prefs.K_FEAT_ROAM, Prefs.K_ROAM_DISABLE_P2P_UPLOAD),
        disableWebviewAlert = gate(Prefs.K_FEAT_ROAM, Prefs.K_ROAM_DISABLE_WEBVIEW_ALERT),
        preferStableCdn = gate(Prefs.K_FEAT_ROAM, Prefs.K_ROAM_UPOS_STABLE_CDN),
    )

    private fun gate(featureKey: String, key: String): Boolean =
        Prefs.bool(Prefs.K_MASTER) && Prefs.bool(featureKey) && Prefs.bool(key)

    /** 当前覆盖表（带 [SNAPSHOT_TTL_MS] 短路缓存）。 */
    internal fun currentOverrides(): Map<String, Boolean> {
        val now = SystemClock.uptimeMillis()
        val cached = snapshot
        if (now - snapshotAt < SNAPSHOT_TTL_MS) return cached
        val fresh = AbConfigPolicy.overrides(switches())
        snapshot = fresh
        snapshotAt = now
        return fresh
    }

    internal fun enabled(): Boolean =
        Prefs.bool(Prefs.K_MASTER) && (Prefs.bool(Prefs.K_FEAT_ADBLOCK) || Prefs.bool(Prefs.K_FEAT_ROAM))

    // ---- 装钩 --------------------------------------------------------------------

    /**
     * 装 AB 配置面。
     *
     * **装载点：`Module.onHostReady`（在 `DexWarmUp.warmUp` 之前）**，2026-10-16 真机取证
     * 定的：宿主主进程在 `onModuleLoaded` 后约 1.2s 就会出现
     * `com.bilibili.lib.blconfig.internal.h.f(String,String)` 的 monitor contention
     * （blconfig 内部取值 + 加锁缓存），而 feature 循环要等 `DexWarmUp.awaitReady`
     * （实测 +3.2s 才轮到 adblock）⇒ 启动期那次读取全部落在装钩之前，覆盖表形同虚设。
     * 本类只用 `Class.forName` + `Method#invoke`，不依赖 DexKit，所以提前装。
     * 拿不到 Contract 实例也不要紧：两条 watcher 会在返回值处补挂。
     *
     * 幂等：[installOnce] 守卫，同进程重复调用直接短路。
     */
    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!installOnce.compareAndSet(false, true)) {
            Logger.i("adblock", "ab config: install skipped (already ran in this process)")
            return
        }
        if (!enabled()) {
            registerAll(false, false, GATE_OFF_NOTE)
            return
        }
        val manager = runCatching { Class.forName(CLS_CONFIG_MANAGER, false, cl) }.getOrNull()
        if (manager == null) {
            registerAll(false, false, "$CLS_CONFIG_MANAGER not found on host")
            return
        }

        // 1) 先直接向宿主要一个活的 Contract 实例 —— 拿到就一步到位。
        //    note 记录这一次尝试的**真实结局**（挂上了 / 有实例但没 get / hook 失败），
        //    装机期没挂上的话，它会被写进 site47 那条登记里（注册表没有更新接口，这就是取证）。
        var note = "装机期未取到 Contract 实例（$CLS_CONFIG_MANAGER#ab() / #getAb() 都返回空）"
        var resolved = false
        val probed = probeContract(manager)
        if (probed != null) {
            val cls = probed.javaClass
            armBoolLayer(cls, xp, nextBoolSite())
            when (hookImpl(cls, xp)) {
                ImplResult.HOOKED, ImplResult.ALREADY -> {
                    resolved = true
                    note = "armed on ${cls.name}#get(String,Object)"
                }
                ImplResult.NO_TARGET -> {
                    note = "解析到 ${cls.name}，但沿父类链没有具体的 get(String,Object)"
                }
                ImplResult.FAILED -> {
                    note = "解析到 ${cls.name}，但 xp.hook(get) 失败（见日志）；watcher 会重试"
                }
            }
        } else {
            Logger.i("adblock", "ab config: ConfigManager.ab() 暂不可用，转为在返回值处动态解析实现类")
        }

        // 2) 无论 1) 成没成：两个入口都挂一层「实现类解析」——宿主可能中途换实现类，
        //    只靠 1) 会漏掉换类之后的所有读取。
        val staticOk = hookResolver(manager, M_AB, static = true, xp = xp)
        val instanceOk = hookResolver(manager, M_GET_AB, static = false, xp = xp)
        register(
            SITE_WATCH_STATIC, SIG_WATCH_STATIC, staticOk, staticOk,
            if (staticOk) {
                "watched $CLS_CONFIG_MANAGER#ab()"
            } else {
                "$CLS_CONFIG_MANAGER#ab() 不可挂（abstract/missing）"
            },
        )
        register(
            SITE_WATCH_INSTANCE, SIG_WATCH_INSTANCE, instanceOk, instanceOk,
            if (instanceOk) {
                "watched $CLS_CONFIG_MANAGER#getAb()"
            } else {
                "$CLS_CONFIG_MANAGER#getAb() 不可挂（abstract/missing）"
            },
        )
        // 3) 布尔定型层：7.4.0 实测名单逐个扫 `(String,Boolean)Boolean` 取值器。
        //    「类不在宿主里」与「类在但没有该形状」都如实登记（升级后这里会开始 MISS —— 可见）。
        for (name in TYPED_CANDIDATE_CLASSES) {
            val site = nextBoolSite()
            val cand = runCatching { Class.forName(name, false, cl) }.getOrNull()
            if (cand == null) {
                register(
                    site, sigBoolOf(name), false, false,
                    "$name not found on host（7.4.0 混淆名，升级后如实记 MISS）",
                )
                continue
            }
            armBoolLayer(cand, xp, site)
        }

        // 装机期没挂上时 site47 以「待解析」登记（resolved 只表示「实现类是否解析到了」，
        // 对抗审查 E5）；watcher 之后成功挂上会**改写**这一行（见 [hookImpl] 的 update 分支）。
        if (!getRegistered.get()) {
            register(SITE_GET, SIG_GET, resolved, false, "$note；已挂 watcher，运行期解析到会补挂并打日志")
            // 登记过就必须置位：否则运行期补挂会走到 register() 的重复分支，
            // 真机 2026-10-16 的 `DUPLICATE hook id=adblock.47.…` 就是这么来的。
            getRegistered.set(true)
        }
    }

    /**
     * 反射拿一个活的 `Contract` 实例：`ConfigManager.ab()` → `ConfigManager.instance()#getAb()`。
     *
     * 只读访问器，宿主启动期自己就会调；任何异常/空值都当作「还没准备好」，不影响装机。
     * 两级都沿父类链找（`ab()` / `instance()` 可能被声明在父类上，`getDeclaredMethod` 会漏），
     * 并置 `isAccessible`（实现类/管理器可能是包内可见，`invoke` 会抛 IllegalAccessException）。
     */
    private fun probeContract(manager: Class<*>): Any? {
        val direct = runCatching {
            findConcrete(manager, M_AB, 0, static = true)?.apply { isAccessible = true }?.invoke(null)
        }.getOrNull()
        if (direct != null) return direct
        return runCatching {
            val instance = findConcrete(manager, M_INSTANCE, 0, static = true)
                ?.apply { isAccessible = true }
                ?.invoke(null) ?: return null
            findConcrete(instance.javaClass, M_GET_AB, 0, static = false)
                ?.apply { isAccessible = true }
                ?.invoke(instance)
        }.getOrNull()
    }

    /**
     * 挂 [M_AB] / [M_GET_AB]：不改返回值，只在返回值处把实现类补挂上（幂等）。
     */
    private fun hookResolver(
        manager: Class<*>,
        name: String,
        static: Boolean,
        xp: XposedInterface,
    ): Boolean = runCatching resolver@{
        val site = if (static) SITE_WATCH_STATIC else SITE_WATCH_INSTANCE
        val sig = if (static) SIG_WATCH_STATIC else SIG_WATCH_INSTANCE
        val target = findConcrete(manager, name, 0, static) ?: return@resolver false
        xp.hook(target)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, site, sig))
            .intercept { chain ->
                val result = chain.proceed()
                runCatching attempt@{
                    val instance = result ?: return@attempt
                    val cls = instance.javaClass
                    if (cls !in hookedImpls) {
                        Logger.i("adblock", "ab config: impl resolved at runtime -> ${cls.name}")
                        hookImpl(cls, xp)
                        armBoolLayer(cls, xp, nextBoolSite())
                    }
                }
                result
            }
        true
    }.getOrDefault(false)

    /** [hookImpl] 的真实结局 —— 装机期要用它写 site47 的登记文案（不能一律写成「没解析到」）。 */
    private enum class ImplResult {
        /** 这次真的挂上了（含「之前已经挂过」）。 */
        HOOKED,

        /** 之前已挂过同一个类，本次跳过。 */
        ALREADY,

        /** 解析到了实例类，但沿父类链没有具体的 `get(String,Object)`。 */
        NO_TARGET,

        /** `xp.hook()` 抛了（已从去重集合里移除，留给 watcher 重试）。 */
        FAILED,
    }

    /**
     * 把 [impl]（或父类链上第一个**具体**的 `get(String,Object)Object`）挂上覆盖点。
     *
     * 签名匹配精确到 `(String,Object)->Object`，对齐上游的 `isAb()` 指纹
     * （`parameterTypes == [String, Boolean] && returnType == Boolean` 的 7.4.0 运行期等价物）：
     * 只按名字 + 参数个数匹配的话，同一个类里形如 `get(String,String)String` 的
     * 字符串型取值器会被抢先命中 —— 那会把布尔定值塞进字符串读取点。
     */
    private fun hookImpl(impl: Class<*>, xp: XposedInterface): ImplResult {
        if (!hookedImpls.add(impl)) return ImplResult.ALREADY
        val target = findConcrete(
            impl, M_GET, 2, static = false,
            paramTypes = arrayOf(String::class.java, Any::class.java),
            returnType = Any::class.java,
        )
        if (target == null) {
            hookedImpls.remove(impl)
            Logger.w("adblock", "ab config: ${impl.name} 上没有具体的 get(String,Object)")
            return ImplResult.NO_TARGET
        }
        // 去重必须落到「目标方法」上：不同实现类沿父类链会落到同一个声明方法。
        val targetKey = "${target.declaringClass.name}#${target.name}"
        if (!hookedTargets.add(targetKey)) {
            Logger.i("adblock", "ab config: ${impl.name} 落到已挂过的 $targetKey，跳过重复挂载")
            return ImplResult.ALREADY
        }
        val failure = runCatching {
            xp.hook(target)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_GET, SIG_GET))
                .intercept { chain -> interceptBool(chain) }
        }.exceptionOrNull()
        if (failure != null) {
            hookedImpls.remove(impl)
            Logger.w("adblock", "ab config: hook() failed on ${target.declaringClass.name}#get")
            return ImplResult.FAILED
        }
        if (getRegistered.compareAndSet(false, true)) {
            register(
                SITE_GET, SIG_GET, true, true,
                "armed on ${target.declaringClass.name}#get(String,Object) " +
                    "keys=${AbConfigPolicy.ALL_KEYS.size} overrides=${currentOverrides().size}",
            )
        } else {
            // 装机期已经写过 site47（多半是「实现类还没 ready」那条）：这里把结论**改写成真实的 ARMED**。
            // 早前只打一行日志不改登记，结果是面板上明明在用却永远显示 MISSED（真机 2026-10-16 实测）。
            register(
                SITE_GET, SIG_GET, true, true,
                "armed on ${target.declaringClass.name}#get(String,Object) " +
                    "keys=${AbConfigPolicy.ALL_KEYS.size} overrides=${currentOverrides().size}" +
                    "（运行期补挂：实现类在装机期取不到，watcher 解析到后改写本行）",
                update = true,
            )
        }
        return ImplResult.HOOKED
    }

    // ---- 布尔定型层（`(String,Boolean)Boolean` 取值器）----------------------------

    private fun nextBoolSite(): Int = SITE_BOOL_BASE + boolSiteSeq.getAndIncrement()

    /**
     * 覆盖判定的**共享拦截体**：泛型汇聚点（[SITE_GET]）与布尔定型层（[SITE_BOOL_BASE] 起）
     * 走同一套语义，避免两处逻辑漂移。
     *
     * 覆盖表为空时走 `proceed()` 快路径（开关全关 = 行为等同未装钩）。
     *
     * 2026-10-16 的键级取证**曾经**在这里挂过一个临时探针（记录宿主读过的键与 defValue 类型，
     * 用来判定「覆盖表里的键本版本有没有读取点」）。取证完成、结论写进
     * [AbConfigPolicy] 的「读取点实况」与 `docs/评审-AB配置面-2026-10-16.md` §2.4 后已删除 ——
     * 常驻一个把宿主全部 AB 键名打进 logcat 的探针，与本模块 `Logger` 的脱敏纪律相冲。
     * 下次换宿主版本要重做取证时：在本次 `overrides.isEmpty()` 快路径**之前**加
     * `Logger.i("adblock", "ab probe: key=${chain.getArg(0)} def=${chain.getArg(1)?.javaClass?.name}")`
     * 加个去重 Set 与上限即可（探针必须在快路径之前，否则开关一开就再也打不出来）。
     */
    private fun interceptBool(chain: XposedInterface.Chain): Any? {
        val overrides = currentOverrides()
        if (overrides.isEmpty()) return chain.proceed()
        val decided = decideFor(
            key = chain.getArg(0) as? String,
            defValue = chain.getArg(1),
            overrides = overrides,
        ) ?: return chain.proceed()
        if (getHits.getAndIncrement() < LOG_LIMIT) {
            Logger.i("adblock", "ab config: ${chain.getArg(0)} -> $decided (override)")
        }
        return decided
    }

    /**
     * 把 [clazz]（含父类链）上所有 `(String,Boolean)Boolean` 的**具体**取值器挂上覆盖点。
     *
     * 每个类只扫一次（[boolArmedClasses]），且**无论命中与否都登记一行**：
     * 「这个类里没有该形状」与「漏装」在装钩报告里必须能区分开。
     *
     * @param site 调用方分配的 site 号（候选表按表顺序固定；运行期新解析到的类顺序取号）。
     * @return true 表示至少挂上一个方法（含「父类那份之前已挂过」）。
     */
    private fun armBoolLayer(clazz: Class<*>, xp: XposedInterface, site: Int): Boolean {
        if (!boolArmedClasses.add(clazz.name)) return true
        val methods = boolTargets(clazz)
        if (methods.isEmpty()) {
            register(
                site, sigBoolOf(clazz.name), false, false,
                "${clazz.name} 上没有具体的 (String,Boolean)Boolean 取值器",
            )
            return false
        }
        val armed = mutableListOf<String>()
        for (m in methods) {
            val dedupe = "${m.declaringClass.name}#${m.name}"
            if (!boolHooked.add(dedupe)) {
                // 父类那份已经被另一个子类挂过了 —— 对本次调用来说同样是「已武装」。
                armed += "${m.declaringClass.simpleName}#${m.name}(已挂)"
                continue
            }
            val failure = runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, site, sigBoolOf(clazz.name)))
                    .intercept { chain -> interceptBool(chain) }
            }.exceptionOrNull()
            if (failure == null) {
                armed += "${m.declaringClass.simpleName}#${m.name}"
            } else {
                boolHooked.remove(dedupe)
                Logger.w("adblock", "ab config: hook() failed on ${m.declaringClass.name}#${m.name}")
            }
        }
        val ok = armed.isNotEmpty()
        register(
            site, sigBoolOf(clazz.name), true, ok,
            if (ok) {
                "armed ${armed.size}/${methods.size} on ${clazz.name}: ${armed.joinToString(",")}"
            } else {
                "${clazz.name} 上有 ${methods.size} 个布尔取值器，但一个都没挂上（见日志）"
            },
        )
        return ok
    }

    /**
     * [clazz] 及父类链上所有匹配 `(String,Boolean)Boolean` 的**具体、非静态**方法。
     *
     * 形状与上游 `isAb()` 指纹逐位一致（`parameterTypes == [String, Boolean] && returnType == Boolean`，
     * 两侧都是**装箱** `Ljava/lang/Boolean;`；Kotlin 里对应 `Boolean?` 形参/返回值 ——
     * 非空 `Boolean` 会被编译成基本类型 `Z`，不在本层覆盖范围）。
     *
     * 为什么不用「名字 + 参数个数」：同一个类里常有 `get(String,String)String` 这类字符串取值器，
     * 宽松匹配会把布尔定值塞进字符串读取点。
     *
     * 抽成 `internal` 是为了单测能用合成类直接验证形状判定（`AbConfigFeatureTest`）。
     */
    internal fun boolTargets(clazz: Class<*>): List<Method> {
        val out = mutableListOf<Method>()
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            val c = cur
            for (m in c.declaredMethods) {
                if (Modifier.isAbstract(m.modifiers) || Modifier.isStatic(m.modifiers)) continue
                val ps = m.parameterTypes
                if (ps.size != 2) continue
                if (ps[0] != String::class.java) continue
                if (ps[1] != java.lang.Boolean::class.java) continue
                if (m.returnType != java.lang.Boolean::class.java) continue
                out.add(m)
            }
            cur = c.superclass
        }
        return out
    }

    /**
     * 覆盖判定 + 类型闸门：`defValue` 不是 `Boolean` 就不干预（见类注释纪律 1）。
     *
     * 抽成成员函数是为了能被单测直接覆盖（`defValue` 收 `Any?`，测试里传 `Boolean` / `null` / `1L`）。
     * 命中类型不符时最多打 [LOG_LIMIT] 行日志 —— 这是「键同名但类型不同」这类静默不生效的定位手段。
     */
    internal fun decideFor(key: String?, defValue: Any?, overrides: Map<String, Boolean>): Boolean? {
        if (defValue !is Boolean) {
            if (key != null && overrides.containsKey(key) && typeSkips.getAndIncrement() < LOG_LIMIT) {
                Logger.i(
                    "adblock",
                    "ab config: $key 的 defValue 不是 Boolean（${defValue?.javaClass?.name}），放行",
                )
            }
            return null
        }
        return AbConfigPolicy.decide(key, overrides)
    }

    /**
     * 沿父类链找第一个匹配的**具体**（非 abstract）方法。
     *
     * @param paramTypes 非 null 时逐位精确比对形参类型（`null` = 只比个数）。
     * @param returnType 非 null 时精确比对返回类型。
     *
     * 返回 declaringClass 的那份而不是 [clazz] 自己那份：实现类的 `get` 可能继承自父类，
     * 挂父类那份才能覆盖全部子类实例。
     */
    private fun findConcrete(
        clazz: Class<*>,
        name: String,
        paramCount: Int,
        static: Boolean,
        paramTypes: Array<Class<*>>? = null,
        returnType: Class<*>? = null,
    ): Method? {
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            val c = cur
            val hit = c.declaredMethods.firstOrNull { m ->
                m.name == name &&
                    m.parameterTypes.size == paramCount &&
                    (paramTypes == null || m.parameterTypes.contentEquals(paramTypes)) &&
                    (returnType == null || m.returnType == returnType) &&
                    !Modifier.isAbstract(m.modifiers) &&
                    Modifier.isStatic(m.modifiers) == static
            }
            if (hit != null) return hit
            cur = c.superclass
        }
        return null
    }

    private fun register(
        site: Int,
        sig: String,
        resolved: Boolean,
        armed: Boolean,
        reason: String,
        update: Boolean = false,
    ): Boolean = HookRegistry.register(F, site, sig, resolved, armed, reason, update)

    /**
     * 四条 site 一起登记（只用于「整块没装」的两种情形：总闸/两面全关、类不在宿主里）。
     *
     * 门控关闭时也把四行写全（与 [com.bilipnp.app.feature.roam.UposFeature] 一致）：
     * 运行信息面板上「未登记」与「登记了但门控关闭」是两件事，缺行会让排查者以为漏装。
     *
     * 第四行是布尔定型层的**整层**条目（不带类名）：它只在这两条早退路径上出现，
     * 正常装机时这一层是逐类登记（`SIG_BOOL_LAYER <类名>`，见 [armBoolLayer]）。
     */
    private fun registerAll(resolved: Boolean, armed: Boolean, reason: String) {
        register(SITE_GET, SIG_GET, resolved, armed, reason)
        register(SITE_WATCH_STATIC, SIG_WATCH_STATIC, resolved, armed, reason)
        register(SITE_WATCH_INSTANCE, SIG_WATCH_INSTANCE, resolved, armed, reason)
        register(SITE_BOOL_BASE, SIG_BOOL_LAYER, resolved, armed, reason)
    }
}
