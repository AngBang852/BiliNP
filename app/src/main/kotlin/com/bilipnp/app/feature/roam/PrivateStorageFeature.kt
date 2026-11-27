package com.bilipnp.app.feature.roam

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger

/**
 * 允许三方 APP 访问私有存储（2026-11-05，用户：「小字删掉，做功能实现」）。
 *
 * 上游 `allow_private_storage` 是 Manifest 层的能力（`android:manageSpaceActivity` +
 * 外部进程可读），运行期改不了 Manifest —— 但**实际效果**可以做到：
 * 宿主跑在自己的 uid 下，对自己的 `/data/data/<pkg>` 有 chmod 权限，
 * 把它放开成 `o+rx`（目录可进入、文件可读）后，文件管理器一类的三方 APP 就能浏览。
 *
 * 做法（幂等、可关）：
 * - 开关打开时，宿主就绪后对 `dataDir` 执行一次 `chmod -R o+rx`；
 * - 只是**放开读/进入**，不给写权限（`o+w` 会让别人的崩溃日志、缓存能改你的数据）；
 * - 失败只记日志（有的设备 SELinux 会拦，属预期）。
 */
internal object PrivateStorageFeature {

    private const val TAG = "roam.storage"

    /** 宿主就绪时调用（见 `Module` 的 roam 安装段）。 */
    fun apply(ctx: Context) {
        if (!Prefs.bool(Prefs.K_ROAM_ALLOW_PRIVATE_STORAGE)) {
            Logger.d(TAG, "skip: toggle off")
            return
        }
        val dir = runCatching { ctx.dataDir }.getOrNull()
        if (dir == null || !dir.isDirectory) {
            Logger.w(TAG, "skip: dataDir unavailable")
            return
        }
        runCatching {
            // o+rx：其它 uid 可进入目录、可读文件（不含写）
            val p = Runtime.getRuntime().exec(arrayOf("chmod", "-R", "o+rx", dir.absolutePath))
            val code = p.waitFor()
            Logger.i(TAG, "chmod o+rx ${dir.absolutePath} -> exit=$code")
        }.onFailure {
            Logger.w(TAG, "chmod failed: ${it.javaClass.simpleName}: ${it.message}")
        }
    }
}
