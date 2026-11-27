package com.bilipnp.app.feature.roam

/**
 * 「自定义同时缓存数」纯逻辑层（批次7 E 区第 8 项，上游键 `custom_download_thread`，清单行 251）。
 *
 * ## 上游语义（哔哩漫游，逐行核对）
 * - `biliroaming\C0161h6.java` case 7（行 1137-1167）：
 *   `cls8 = C0221k1.b.x().a()` → `AbstractC0550z1.M(cls8, …)`（构造钩）+ `P(cls8, "onClick", View.class, new C0162h7(i5, cls8))`；
 *   `cls9 = C0221k1.b.z().a()` → 取方法名 `K(o1().A().x())`，对 `(Context,int)` 方法挂 `C0549z0(1)`。
 * - `biliroaming\C0162h7.java` case 0：点击下载设置那一行 → 弹**数字选择器**（1..64，不循环）取代宿主固定档位，
 *   确定后把选中的数字**写进宿主那个行的 TextView 的 tag**，再走原方法让宿主自己落盘。
 * - `biliroaming\C0549z0.java` case 1 / `DialogInterfaceOnClickListenerC0140g7.java`：读 tag → 应用数值。
 * - 上游**没有独立的漫游配置键**落到自己的 prefs（数值存在宿主行里），故本模块也不新增"业务键对宿主可见"的耦合。
 *
 * ## 7.4.0 实况（jadx 单类反编译 + smali 实读，全部可复核）
 * - `com.bilibili.videodownloader.utils.n`（classes6.dex，**未混淆**）：
 *   `private static int a = 1;`
 *   `public static int b()`：`BiliContext.application()==null || !BiliAccountInfo.get().isEffectiveVip() || a()==null` → **return 1**；
 *   否则 `BiliAccountInfo` 有效会员才读 prefs `"video_download_<mid>"`（BLKV）的 `"task_count"`（默认 1）。
 *   `public static void d(int i)`：写静态字段 + 同一个 prefs 键 `"task_count"`。
 *   ⇒ **非大会员被硬卡在 1 个并发**：这是本项真正要治的点（也是"为何值得做"的答案）。
 * - `tv.danmaku.bili.ui.offline.DownloadingActivity`（classes9.dex）：
 *   `private J9(I)Z` = 档位是否需要大会员（≥2 为真），`private D9(I)V` = 应用档位，
 *   `private aa(I)V` = 点行后的处理；UI 侧只给 1..3 三档（宿主自己的选择器上限 `HOST_MAX = 3`）。
 *   `DownloadingActivity.smali:1663` 确有 `invoke-static {}, Lcom/bilibili/videodownloader/utils/n;->b()I` 调用点（数值来源坐实）。
 *
 * ## 本模块的落法（四层，互不依赖对方存在）
 * 1. 拦 `n.b()`：开关开且有自定义值（≥2）时直接用我们自己的值 → 并发数真正生效（非会员也拿到）。
 * 2. 拦 `DownloadingActivity.J9(I)Z`：开关开时返回 false → 去掉宿主 UI 层的"大会员专享"提示门槛。
 * 3. 拦 `manager.i#h(int)`：宿主自己的档位选择器（IPC 0x411）把池子改小时，改成不小于我们的值
 *    → 否则用户一碰宿主选择器就把并发数缩回 1..3（只钩 `n.b()` 会漏掉这条路径）。
 * 4. 自己的动作行：弹 1..64 的数字选择器 → 写本模块配置 + 调宿主 `n.d(int)` 落盘（两边一致，不出现两份状态）。
 *
 * ## 已知取舍（刻意偏离，均有单测锁定）
 * - 上游是"取代宿主选择器"（把 1..3 换成 1..64）；本模块不动宿主 UI，改为**自己的菜单动作行**，
 *   宿主原选择器保持可用（改它等于改宿主布局，7.4.0 是 Compose/自定义 View，成本与风险都不划算）。
 * - 数值上限取 64（与上游一致），宿主档位上限 3 保留为 `HOST_MAX` 只用于文案提示。
 * - 开关默认关、数值默认 1（BLOCKER-3：装上即无行为变化）。
 * - `n.b()` 只读不截图：我们**不**在关闭时改写宿主返回值（避免"关了还在生效"的鬼故事）。
 */
internal object DownloadThreadPolicy {

    // ---- 7.4.0 宿主锚点 ----
    /** 宿主数值类：`com.bilibili.videodownloader.utils.n`（classes6.dex，未混淆）。 */
    internal const val HOST_CLASS = "com.bilibili.videodownloader.utils.n"

    /** 宿主读方法：`public static int b()`。 */
    internal const val HOST_GETTER = "b"

    /** 宿主写方法：`public static void d(int)`。 */
    internal const val HOST_SETTER = "d"

    /** 宿主下载设置页：`tv.danmaku.bili.ui.offline.DownloadingActivity`（classes9.dex）。 */
    internal const val HOST_ACTIVITY = "tv.danmaku.bili.ui.offline.DownloadingActivity"

    /** 宿主 UI 的会员门槛方法：`private boolean J9(int)`（≥2 档需大会员）。 */
    internal const val HOST_VIP_GATE = "J9"

    /** 宿主下载调度器：`com.bilibili.videodownloader.manager.i`（classes6.dex，未混淆；持有线程池字段 `f`）。 */
    internal const val HOST_MANAGER_CLASS = "com.bilibili.videodownloader.manager.i"

    /**
     * 宿主改线程池大小的方法：`public final h(I)V`（`manager/i.smali:2910`）。
     *
     * 全部调用点只有两处（子代理对 18 个 dex 全量扫描 + smali 取证）：
     * - `com.bilibili.videodownloader.service.VideoDownloadService` 客户端注册分支用 `n.b()` 的结果调它；
     * - IPC `0x411`（宿主下载页那个 BottomSheet 选完档位）经 `VideoDownloadService$d` 分发调它。
     *
     * ⇒ **只拦 `n.b()` 是不够的**：用户一碰宿主选择器，池子就被 `h(1/2/3)` 缩回去。这一处是
     * 「只钩 getter」唯一会漏的真实运行期路径。
     */
    internal const val HOST_MANAGER_SET = "h"

    /** 宿主 BLKV prefs 名前缀：`video_download_<mid>`。 */
    internal const val HOST_PREFS_NAME_PREFIX = "video_download_"

    /** 宿主 prefs 键名。 */
    internal const val HOST_PREFS_KEY = "task_count"

    /** 宿主自己的档位范围（文案用）。 */
    internal const val HOST_MAX = 3

    /** 本模块允许的并发数范围（与上游数字选择器一致）。 */
    internal const val MIN_COUNT = 1
    internal const val MAX_COUNT = 64

    /** 默认值 = 宿主未开会员时的原值。 */
    internal const val DEFAULT_COUNT = 1

    // ---- 文案 ----
    internal const val DIALOG_TITLE = "自定义同时缓存数"
    internal const val BUTTON_OK = "确定"
    internal const val BUTTON_CANCEL = "取消"
    internal const val LABEL_PREFIX = "同时缓存 "
    internal const val LABEL_SUFFIX = " 个"
    internal const val MSG_APPLIED = "已设置同时缓存数"
    internal const val MSG_FAILED = "设置失败：宿主下载组件不支持"
    internal const val SUMMARY_OFF = "关闭（沿用宿主档位 1-$HOST_MAX，2 及以上需大会员）"

    // ---- 纯逻辑 ----

    /** 收敛到 [MIN_COUNT]..[MAX_COUNT]。 */
    fun clamp(count: Int): Int = count.coerceIn(MIN_COUNT, MAX_COUNT)

    /** 是否落在合法区间。 */
    fun isValid(count: Int): Boolean = count in MIN_COUNT..MAX_COUNT

    /** 读配置得到可用值：非法/未设（`Prefs` 未命中会给 `Int.MIN_VALUE`）一律回落默认 1。 */
    fun storedCount(raw: Int): Int = if (isValid(raw)) raw else DEFAULT_COUNT

    /** 展示用标签，如 `同时缓存 4 个`。 */
    fun label(count: Int): String = "$LABEL_PREFIX${clamp(count)}$LABEL_SUFFIX"

    /** 是否超出宿主自带档位（文案提示用）。 */
    fun beyondHostRange(count: Int): Boolean = clamp(count) > HOST_MAX

    /** 是否应该用我们的值覆盖宿主 `n.b()`（关闭时就别掺和）。 */
    fun shouldOverrideHost(enabled: Boolean, stored: Int): Boolean =
        enabled && storedCount(stored) > DEFAULT_COUNT

    /** 是否应该拆掉宿主 UI 的会员门槛（`J9(I)Z` 返回 false）。 */
    fun shouldBypassVipGate(enabled: Boolean, stored: Int): Boolean =
        enabled && storedCount(stored) >= MIN_COUNT

    /**
     * 宿主改线程池大小时的守卫值（钩 `manager.i#h(int)`）：
     * 开启且自定义值**大于**宿主本次传入值时返回我们的值；否则 `null`（原样放行）。
     *
     * 只往大处改的两条理由：
     * - 宿主自己把池子调大（后续版本给出更高档位）时不去跟宿主对抗，宁可让宿主赢；
     * - 关闭时恒 `null` —— 装上即无行为变化（BLOCKER-3）。
     */
    fun guardPoolSize(enabled: Boolean, stored: Int, incoming: Int): Int? {
        if (!enabled) return null
        val want = storedCount(stored)
        return if (want > incoming) want else null
    }

    /** 设置页摘要。 */
    fun summary(enabled: Boolean, stored: Int): String {
        if (!enabled) return SUMMARY_OFF
        val extra = if (beyondHostRange(stored)) "（超出宿主 1-$HOST_MAX 档位）" else ""
        return "已开启：${label(stored)}$extra"
    }

    /** 日志用描述：只记判定与数值，不记用户 mid / prefs 内容。 */
    fun describe(enabled: Boolean, stored: Int, hostValue: Int, requested: Int): String =
        "enabled=$enabled stored=${storedCount(stored)} host=$hostValue requested=${clamp(requested)} " +
            "override=${shouldOverrideHost(enabled, stored)} beyondHostRange=${beyondHostRange(requested)}"
}
