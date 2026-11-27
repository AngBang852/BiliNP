package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs

/**
 * 不锁定屏幕旋转方向（漫游 `Settings.NotLockOrientation`，菜单「视频详情页 → 不锁定屏幕旋转方向」）。
 *
 * 上游形态（`patches/protobuf/hooks/PlayURLPlayViewUGC.kt:61-80`，逐字）：
 * `if (Utils.isHd() && Settings.NotLockOrientation())` → 从
 * `reply.videoInfo.streamListList` 取第一个 `hasDashVideo()` 的 `DashVideo`，读 `width`/`height`，
 * 在主线程上取 `ApplicationDelegate.getTopActivity()`，若是 `VideoDetailsActivity` 则
 * `height > width ? SCREEN_ORIENTATION_UNSPECIFIED : SCREEN_ORIENTATION_BEHIND` 写 `requestedOrientation`。
 * 这是**运行期响应侧**逻辑（不是 patcher 注入），所以 7.4.0 可以照搬。
 *
 * ## 与上游的差异（如实写明）
 * 1. 上游有 `Utils.isHd()` 前置（HD 版才做）；本模块无版本判定，只按开关与视频宽高决定 ——
 *    7.4.0 本身就是 HD 版，少一层判定不影响结果，但严格说这是**放宽**（半装说明里写明）。
 * 2. 上游用 `ApplicationDelegate.getTopActivity()`（其 patcher 维护的活动栈）；本模块改为
 *    自己 hook `VideoDetailsActivity#onResume` 记一个弱引用 —— 不依赖上游的注入点。
 * 3. 上游只在 `PlayURLPlayViewUGC`（UGC 播放）路径做；本模块钩 `PlayURLMoss#playView` 同步入口，
 *    番剧与 UGC 共用同一个 `PlayViewReq`，覆盖面**更宽**。
 *
 * ## 7.4.0 锚点（`_scratch/dxq.py` 实测，classes12.dex，逐条已验）
 * - `com/bapis/bilibili/app/playurl/v1/PlayURLMoss`：`playView(PlayViewReq)PlayViewReply`（另有异步重载）；
 * - `PlayViewReply`：`hasVideoInfo()Z` / `getVideoInfo()Lcom/bapis/bilibili/app/playurl/v1/VideoInfo;`；
 * - `VideoInfo`：`getStreamListList()Ljava/util/List;`（元素 `com/bapis/bilibili/app/playurl/v1/Stream`）；
 * - `Stream`：`hasDashVideo()Z` / `getDashVideo()Lcom/bapis/bilibili/app/playurl/v1/DashVideo;`；
 * - `DashVideo`：`getWidth()I` / `getHeight()I`；
 * - 宿主活动类 `com/bilibili/video/videodetail/VideoDetailsActivity`（classes6.dex），
 *   `onCreate(Landroid/os/Bundle;)V` / `onPause()V` / `onResume()V` 均为 0x4（protected，可 hook）。
 */
internal object NolockOrientationPolicy {

    /** 响应侧改写（`PlayURLMoss#playView`）。 */
    const val SITE = 107

    /** 活动实例追踪（`VideoDetailsActivity#onResume`）。 */
    const val SITE_ACTIVITY = 108

    const val SIG = "roam.nolock_orientation(PlayURLMoss.playView)"
    const val SIG_ACTIVITY = "roam.nolock_orientation(VideoDetailsActivity.onResume)"

    const val PLAYURL_MOSS = "com.bapis.bilibili.app.playurl.v1.PlayURLMoss"
    const val PLAY_VIEW = "playView"
    const val REPLY_CLASS = "com.bapis.bilibili.app.playurl.v1.PlayViewReply"
    const val HAS_VIDEO_INFO = "hasVideoInfo"
    const val GET_VIDEO_INFO = "getVideoInfo"
    const val GET_STREAM_LIST = "getStreamListList"
    const val HAS_DASH_VIDEO = "hasDashVideo"
    const val GET_DASH_VIDEO = "getDashVideo"
    const val GET_WIDTH = "getWidth"
    const val GET_HEIGHT = "getHeight"

    /**
     * ★ 9.18.0 适配（2026-11-10）：
     * - 7.4.0 的 `com.bilibili.video.videodetail.VideoDetailsActivity`（含 onResume/onPause 0x4）
     *   在 9.18.0 消失（dexsql 精确等值查询 0 命中 + types 表无引用）。
     * - 统一详情页为 `com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity`
     *   （superclass 链 UnitedBizDetailsActivity ← detail.b ← BaseAppCompatActivity）。
     *   dexsql 实测其自有方法表**只有 onCreate(Bundle)V / onBackPressed()V**，
     *   无 onResume/onPause 声明 —— onResume 在父类上，直接 declaredMethods 匹配必落空。
     * - 因此实例追踪改为候选链：优先 onResume（7.4.0 行为），兜底 onCreate（9.18.0 实证在位）。
     */
    const val ACTIVITY_CLASS = "com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity"

    /** 实例追踪方法候选（按序匹配第一个 `declaredMethods` 里存在的方法）。 */
    val ACTIVITY_TRACK_METHODS: List<String> = listOf("onResume", "onCreate")

    /** 7.4.0 语义保留（候选链首项）。 */
    const val ACTIVITY_TRACK_METHOD = "onResume"
    const val SET_REQUESTED_ORIENTATION = "setRequestedOrientation"

    /** `ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED`：竖屏视频 → 交回系统，允许随传感器旋转。 */
    const val ORIENT_UNSPECIFIED = -1

    /** `ActivityInfo.SCREEN_ORIENTATION_BEHIND`：横屏视频 → 沿用后面活动的方向（不强制）。 */
    const val ORIENT_BEHIND = 3

    /** 开关键（纯取值，便于单测断言命名空间）。 */
    val KEY: String = Prefs.K_ROAM_NOLOCK_ORIENTATION

    /**
     * 目标方向（纯逻辑）：
     * - 宽高任一 ≤ 0（脏数据/未取到）→ `null` = 不动；
     * - 竖屏（高 > 宽）→ [ORIENT_UNSPECIFIED]；
     * - 否则 → [ORIENT_BEHIND]。
     */
    fun orientationFor(width: Int, height: Int): Int? = when {
        width <= 0 || height <= 0 -> null
        height > width -> ORIENT_UNSPECIFIED
        else -> ORIENT_BEHIND
    }

    fun describe(enabled: Boolean): String =
        if (enabled) "on（竖屏 → UNSPECIFIED，横屏 → BEHIND）" else "off"

    /** 版本说明（单测守护：锚点与差异必须留在代码里）。 */
    fun versionNote(): String =
        "7.4.0：PlayURLMoss.playView / PlayViewReply.videoInfo.streamListList[].dashVideo.width|height " +
            "与 VideoDetailsActivity(onCreate/onResume/onPause) 实测在位；" +
            "上游的 Utils.isHd() 前置与 ApplicationDelegate.getTopActivity() 在本模块换成" +
            "「钩 onResume 记弱引用」，并对番剧/UGC 共用入口生效（半装：无 HD 判定前置）"
}
