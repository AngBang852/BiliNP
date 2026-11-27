package com.bilipnp.app.feature.adblock

/**
 * AB 配置面（上游 `patches/ConfigPatch.kt` 的 `AbHook(...)` 一族）的**纯逻辑层**。
 *
 * 上游机制：宿主自己的 `getAb(key, defValue, origin)` 在返回前被注入一段判断 ——
 * 命中 `abHooks` 表且对应设置开启时，**直接返回表里的定值，忽略 `origin`**；
 * 不在表里则原样返回。所以本层的职责只有两件事：
 *
 * 1. [overrides]：把「哪几个开关开着」翻译成 `AB 键 -> 期望值` 的覆盖表；
 * 2. [decide]：给定一次 `Contract.get(key, ...)` 调用的 key，回答该不该改值、改成什么。
 *
 * 上游 `abHooks` 表**逐条**都已落地（含「优选稳定CDN」那半条 [KEY_P2P_DOWNLOAD]，
 * 它挂在已有的 `roam.upos_stable_cdn` 开关上而非新菜单项）。
 *
 * 宿主锚点（7.4.0 实测，取证脚本 `_scratch/implof.py`）：
 * `com.bilibili.lib.blconfig.ConfigManager.ab()`（static，返回 `Contract`）→
 * `com.bilibili.lib.blconfig.Contract.get(String,Object)Object`（接口方法）→
 * 具体实现类 `com.bilibili.lib.blconfig.internal.y`（public `get`，code `0x3ec4a4`）。
 * 运行期由 [AbConfigFeature] 从入口方法的返回值**动态取实现类**再挂，不硬编码混淆类名。
 *
 * 纪律：键名一律逐字抄上游（`ff.` / `ijkplayer.` 前缀不要改），
 * 只有开关明确开启的键才进表 —— 表里没有的键一律不干预。
 *
 * ## 7.4.0 的「读取点实况」（2026-10-16 真机键级探针 + dex 原始字节搜索）
 *
 * 覆盖表只在**宿主真的来读这个键**时才有意义。7.4.0 实测（探针在五个挂钩层各记到约 100 个键）：
 *
 * | 键 | 本版本读取点 |
 * | --- | --- |
 * | `ijkplayer.p2p_download` / `ijkplayer.p2p_upload` / `ijkplayer.p2p_hot_push` | **有**（`classes10.dex` / `classes17.dex`；真机启动期命中，日志 `ab config: ijkplayer.p2p_download -> false (override)`） |
 * | `ff_image_avif_disable` | **有**（`classes3.dex`，引用者 `Lcom/bilibili/lib/image2/fresco/format/a;->a()Z`；真机命中 `-> true (override)`） |
 * | `ff_open_collect_app_list` | **有**（`classes4.dex`，引用者 `Lcom/bilibili/privacy/Privacy;` 的 `getInstalledApplications` / `getInstalledPackages`；真机命中） |
 * | `ff.image.avif_degrade`、`ff_noavif_enable`、`ff_player_fav_new`、`ff_channel_redirect_to_search`、`ff_live_room_player_close_p2p`、`ff.webview.controller.switch_tips_whitelist`、上游 10 个 `ff_open_*` 隐私键 | **无**（dex 里连字面量都不存在 ⇒ 宿主不会来读，覆盖表对它们永不生效） |
 *
 * ⇒ 六个菜单开关里，本版本**真能起作用**的是「禁用AVIF图像格式」「禁止采集隐私信息」「禁止直播及视频P2P上传」
 * （外加复用开关「优选稳定CDN」）；「强制旧版收藏逻辑」「添加频道中心」「禁用打开非官方网页警告」在 7.4.0 上
 * 覆盖表不生效 —— 不是钩错了，是宿主不读这些键（上游那三个键在本版本 dex 里同样 0 命中）。
 * 保留它们的理由：① 与上游 `abHooks` 表逐条对齐是本模块硬约束；② 宿主升级后键可能回来；
 * ③ 「[ALL_KEYS] 之外一律不干预」的纪律不因此放松。
 *
 * 「无读取点」的键**照样留在表里**：① 与上游 `abHooks` 逐条对齐是本模块的硬约束；
 * ② 宿主升级后键可能回来，而 `ALL_KEYS` 之外一律不干预的纪律不会因此变松；
 * ③ 菜单项与上游一一对应，不因版本差异删条目 —— 差异写在文档与这里，而不是藏起来。
 */
internal object AbConfigPolicy {

    // ---- AB 键字面量（上游 `patches/ConfigPatch.kt` 逐字）----

    internal const val KEY_AVIF_DEGRADE = "ff.image.avif_degrade"
    internal const val KEY_NO_AVIF = "ff_noavif_enable"

    /**
     * **7.4.0 实际在用的 AVIF 键**（本模块补的，不在上游 `abHooks` 表里）。
     *
     * 三条证据（2026-10-16）：
     * 1. `apk740` 下全部 `classes*.dex` 做**原始字节**搜索：`ff.image.avif_degrade` 与 `ff_noavif_enable`
     *    命中 **0**，而 `ff_image_avif_disable` 命中 `classes3.dex`；
     * 2. `dxq.py owner ff_image_avif_disable` → 引用者是
     *    `Lcom/bilibili/lib/image2/fresco/format/a;->a()Z`（bili 自研图片库的 AVIF 能力判断）；
     * 3. 真机键级探针实测：宿主启动期就以 `def=java.lang.Boolean` 读这个键。
     *
     * ⇒ 在当前版本上「禁用AVIF图像格式」真正起作用靠的是**这个**键。上游那两个键保留，
     * 是为了跟上游逐条对齐（本版本上永远不会被读到，零副作用）。
     */
    internal const val KEY_IMAGE_AVIF_DISABLE = "ff_image_avif_disable"
    internal const val KEY_FAV_NEW = "ff_player_fav_new"
    internal const val KEY_CHANNEL_REDIRECT = "ff_channel_redirect_to_search"
    internal const val KEY_P2P_LIVE_CLOSE = "ff_live_room_player_close_p2p"
    internal const val KEY_P2P_HOT_PUSH = "ijkplayer.p2p_hot_push"
    internal const val KEY_P2P_UPLOAD = "ijkplayer.p2p_upload"

    /**
     * 上游 `AbHook(Settings.PreferStableCdn, false, "ijkplayer.p2p_download")`
     * （`integrations/.../patches/ConfigPatch.kt:63`）。
     *
     * 上游把这条挂在**「优选稳定CDN」**设置上（`Settings.kt:42`
     * `@JvmField val PreferStableCdn = BooleanSetting(key = "prefer_stable_cdn", needReboot = true)`），
     * 与 `PlayUrlPatch.kt:16` 的线路改写是**同一个设置项的两半**：
     * 线路层把稳定线路提为主线路，AB 层把 p2p 下载关掉（避免又从 pcdn 对等端拉流）。
     * 本模块的线路层在 [com.bilipnp.app.feature.roam.UposFeature]（`roam.upos_stable_cdn`），
     * 这里补上缺的那一半 —— 不新增菜单项，同一个开关同时驱动两层。
     */
    internal const val KEY_P2P_DOWNLOAD = "ijkplayer.p2p_download"
    /**
     * **7.4.0 实际在用的隐私采集键**（本模块补的，不在上游 `privacyInfoKeys` 里）。
     *
     * 三条证据（2026-10-16 真机 + dex）：
     * 1. 上游那 10 个 `ff_open_*` 隐私键在 7.4.0 的 dex 里**一个都不存在**（原始字节搜索 0 命中），
     *    整个 `ff_open*` 家族只剩 4 个串，其中与本项语义相关的只有这一个
     *    （另三个是 `ff_open_btrace_msg_tracer` / `ff_open_ogv_back_flow` / `ff_game_user_card_privacy_enable`）；
     * 2. `dxq.py owner ff_open_collect_app_list` → 读取者是 `Lcom/bilibili/privacy/Privacy;` 的
     *    `getInstalledApplications(PackageManager,i)` 与 `getInstalledPackages(PackageManager,i)`
     *    —— 哔哩自己的隐私包装层，`true` = 采集已安装应用/包列表；
     * 3. 真机键级探针实测：宿主启动期就读它，`def=java.lang.Boolean`。
     *
     * ⇒ 覆盖值与上游同向（**false = 不采集**）。上游那 10 个键保留是为了逐条对齐（本版本读不到，零副作用）。
     */
    internal const val KEY_PRIVACY_APP_LIST = "ff_open_collect_app_list"
    internal const val KEY_WEBVIEW_TIPS_WHITELIST = "ff.webview.controller.switch_tips_whitelist"

    /**
     * 上游 `privacyInfoKeys`（10 个，逐字）—— 已安装应用列表 / BSSID / IMEI /
     * 应用列表(全) / 包列表 / MAC / MEID / SSID / DeviceId 等采集开关，全部置 false。
     */
    internal val PRIVACY_KEYS: List<String> = listOf(
        "ff_open_privacy.applist.info",
        "ff_open_bssid",
        "ff_open_imei_all",
        "ff_open_applist.info_all",
        "ff_open_applist.pk_all",
        "ff_open_privacy.pkglist",
        "ff_open_mac",
        "ff_open_meid_all",
        "ff_open_ssid",
        "ff_open_device_id_all",
    )

    /** 本模块可能干预的全部 AB 键（自检 / 日志用）。 */
    internal val ALL_KEYS: Set<String> = linkedSetOf(
        KEY_AVIF_DEGRADE,
        KEY_NO_AVIF,
        KEY_IMAGE_AVIF_DISABLE,
        KEY_FAV_NEW,
        // ★ 2026-10-21：「添加频道中心」整项下线（宿主频道页 7.4.0 加载失败），
        //   `KEY_CHANNEL_REDIRECT` 不再被任何开关写入 ⇒ 从覆盖表里移除
        //   （常量本身保留，用于追溯上游 `ff_channel_redirect_to_search`）。
        KEY_P2P_LIVE_CLOSE,
        KEY_P2P_HOT_PUSH,
        KEY_P2P_UPLOAD,
        KEY_P2P_DOWNLOAD,
        KEY_WEBVIEW_TIPS_WHITELIST,
        KEY_PRIVACY_APP_LIST,
    ) + PRIVACY_KEYS

    /**
     * 开关快照（从 [com.bilipnp.app.core.config.Prefs] 读出来后的纯数据）。
     *
     * 前六个对应六个菜单开关；[preferStableCdn] 是**复用**已有「优选稳定CDN」开关
     * （`roam.upos_stable_cdn`）的那一半 AB 语义，不在菜单上新增条目。
     */
    internal data class Switches(
        val disableAvif: Boolean,
        val disallowPrivacy: Boolean,
        val forceOldFav: Boolean,
        val disableP2pUpload: Boolean,
        val disableWebviewAlert: Boolean,
        val preferStableCdn: Boolean,
    ) {
        internal companion object {
            val ALL_OFF = Switches(false, false, false, false, false, false)
        }
    }

    /**
     * 由开关快照生成覆盖表。**只包含开启项**，未开启的键不出现在表里 ⇒ 不干预。
     *
     * 注意 `disableP2pUpload` 一处对应的三个键里，AB 族与 ijk 族的目标值**相反**
     * （上游逐字）：`ff_live_room_player_close_p2p` = true，而
     * `ijkplayer.p2p_hot_push` / `ijkplayer.p2p_upload` = false。
     */
    internal fun overrides(sw: Switches): Map<String, Boolean> {
        val out = HashMap<String, Boolean>(ALL_KEYS.size * 2)
        if (sw.disableAvif) {
            out[KEY_AVIF_DEGRADE] = true
            out[KEY_NO_AVIF] = true
            // 7.4.0 真正的读取点（见 [KEY_IMAGE_AVIF_DISABLE] 的证据链）
            out[KEY_IMAGE_AVIF_DISABLE] = true
        }
        if (sw.disallowPrivacy) {
            for (k in PRIVACY_KEYS) out[k] = false
            // 7.4.0 真正的读取点（见 [KEY_PRIVACY_APP_LIST] 的证据链）；同向 false = 不采集
            out[KEY_PRIVACY_APP_LIST] = false
        }
        if (sw.forceOldFav) out[KEY_FAV_NEW] = false
        if (sw.disableP2pUpload) {
            out[KEY_P2P_LIVE_CLOSE] = true
            out[KEY_P2P_HOT_PUSH] = false
            out[KEY_P2P_UPLOAD] = false
        }
        if (sw.disableWebviewAlert) out[KEY_WEBVIEW_TIPS_WHITELIST] = false
        if (sw.preferStableCdn) out[KEY_P2P_DOWNLOAD] = false
        return out
    }

    /**
     * 判定一次 `Contract.get(key, defValue)` 的返回值。
     *
     * @return 覆盖表里该键的定值；返回 `null` 表示**不干预**（调用方原样下发宿主的值）。
     */
    internal fun decide(key: String?, overrides: Map<String, Boolean>): Boolean? =
        if (key == null) null else overrides[key]
}
