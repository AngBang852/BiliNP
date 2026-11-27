package com.bilipnp.app.ui.nativemenu

import android.content.Context
import android.content.Intent
import android.util.Base64
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HOST_PACKAGE
import com.bilipnp.app.core.framework.HostVersion
import com.bilipnp.app.core.framework.ModuleInfo
import com.bilipnp.app.core.framework.SysInfoFields
import com.bilipnp.app.feature.entry.ModuleMenu
import com.bilipnp.app.ui.nativeui.NativeScreen
import com.bilipnp.app.ui.nativeui.Tabs
import com.bilipnp.app.ui.nativeui.UiNode
import com.bilipnp.app.ui.webui.MenuBridge
import org.json.JSONObject
import java.util.zip.GZIPInputStream

/** Data source shared by the native Compose pages. No WebView is involved. */
internal class MenuRepository(private val ctx: Context) {
    private val logBridge by lazy { MenuBridge(ctx, { emptyList() }) { } }

    fun nodes(page: String): List<UiNode> = when (page) {
        "settings" -> Tabs.settings(ctx) { }
        else -> collectMenu(if (page == "root") null else page)
    }

    private fun collectMenu(featureId: String?): List<UiNode> = synchronized(NativeScreen::class.java) {
        NativeScreen.begin()
        return@synchronized try {
            ModuleMenu.fill(Any(), ctx, ctx.javaClass.classLoader, featureId)
            NativeScreen.end()
        } catch (t: Throwable) {
            NativeScreen.end()
            listOf(UiNode.Note("页面加载失败：${t.javaClass.simpleName}"))
        }
    }

    fun logEntries(kind: String, date: String): JSONObject = logBridge.logEntries(kind, date)

    fun wallpaper(): String? = logBridge.wallpaper()

    fun restoreSnapshot(encoded: String?) {
        if (encoded.isNullOrBlank()) return
        runCatching {
            val text = GZIPInputStream(Base64.decode(encoded, Base64.NO_WRAP).inputStream())
                .bufferedReader().use { it.readText() }
            val json = JSONObject(text)
            val values = LinkedHashMap<String, Any?>()
            for (name in json.keys()) values[name] = json.get(name)
            Prefs.applyBatch(values)
        }
    }

    fun syncSnapshot() {
        runCatching {
            val intent = Intent(Prefs.ACTION_PREFS_UPDATE)
                .setPackage(HOST_PACKAGE)
                .putExtra("type", "snapshot")
                .putExtra("value", JSONObject(Prefs.snapshot()).toString())
            ctx.sendBroadcast(intent)
        }
    }

    fun restartHost() {
        runCatching {
            val launch = ctx.packageManager.getLaunchIntentForPackage(HOST_PACKAGE)
                ?: Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    setPackage(HOST_PACKAGE)
                }
            launch.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED,
            )
            val pending = android.app.PendingIntent.getActivity(
                ctx, 0x4E58, launch,
                android.app.PendingIntent.FLAG_CANCEL_CURRENT or
                    android.app.PendingIntent.FLAG_IMMUTABLE,
            )
            val alarm = ctx.getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager
            val at = android.os.SystemClock.elapsedRealtime() + 800L
            val scheduled = runCatching {
                alarm?.setExact(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending)
                true
            }.getOrElse {
                runCatching {
                    alarm?.set(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending)
                    true
                }.getOrDefault(false)
            }
            if (scheduled) {
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    ctx.sendBroadcast(
                        Intent(Prefs.ACTION_PREFS_UPDATE)
                            .setPackage(HOST_PACKAGE)
                            .putExtra("type", "restart"),
                    )
                }, 700L)
            }
        }
    }

    fun status(): Map<String, String> {
        val host = runCatching {
            val pi = ctx.packageManager.getPackageInfo(HOST_PACKAGE, 0)
            @Suppress("DEPRECATION") pi.versionCode.toLong() to (pi.versionName ?: "")
        }.getOrNull()
        val hostLabel = host?.let { "${it.second} (${it.first})" } ?: "未安装"
        return linkedMapOf(
            "模块版本" to ModuleInfo.VERSION,
            "宿主版本" to hostLabel,
            "构建时间" to SysInfoFields.buildTime(ctx),
            "设备型号" to SysInfoFields.deviceModel(),
            "安卓版本" to SysInfoFields.deviceAndroid(),
            "系统架构" to SysInfoFields.deviceAbi(),
        )
    }

    companion object {
        const val EXTRA_CONFIG_SNAPSHOT = "com.bilipnp.app.extra.CONFIG_SNAPSHOT_GZIP"
        const val EXTRA_OPEN_MENU = "com.bilipnp.app.extra.OPEN_MENU"
    }
}
