package com.bilipnp.app.core.config

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import com.bilipnp.app.core.util.Logger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 宿主侧配置接收器（配置推送的**终点**，§4.1.3）。
 *
 * 注册纪律：
 * - 程序化注册（非清单）：本接收器活在**宿主进程**里，由 [Module.onHostReady]
 *   在 `Prefs.init` 之后调用 [register]。
 * - `AtomicBoolean` CAS 守卫 —— 宿主插件化框架会重复跑 `Application.onCreate`
 *   （参考实现实测 13 次），重复注册 = 同一回调收 N 次。
 * - `registerReceiver(r, f, PERM_SYNC, …)`：**发送方**必须持有 signature 级
 *   PREFS_SYNC 才会被投递 —— 目前只有本模块 App（同证书）持有。
 * - API 33+ 必须显式声明 RECEIVER_EXPORTED（否则注册抛 SecurityException）；
 *   旧平台走四参重载。
 *
 * 失效模式对照（§4.1.3 表）：权限未配对 → 广播在系统投递层被丢弃（`recv` 永不出现）；
 * 第三方伪造 → 因无 PREFS_SYNC 被拒（验收负向用例 #1，必须与正向 #3 配对验证）。
 */
object ConfigReceiver {

    private val registered = AtomicBoolean(false)

    private const val EXTRA_KEY = "key"
    private const val EXTRA_TYPE = "type"
    private const val EXTRA_VALUE = "value"

    fun register(ctx: Context) {
        if (!registered.compareAndSet(false, true)) return

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != Prefs.ACTION_PREFS_UPDATE) return
                val key = intent.getStringExtra(EXTRA_KEY)
                val type = intent.getStringExtra(EXTRA_TYPE)
                if (key.isNullOrEmpty() && type != "snapshot" && type != "restart") {
                    Logger.w("config", "recv drop: missing key")
                    return
                }
                if (type == "restart") {
                    android.os.Process.killProcess(android.os.Process.myPid())
                    return
                }
                if (type == "snapshot") {
                    val result = runCatching {
                        val json = org.json.JSONObject(intent.getStringExtra(EXTRA_VALUE).orEmpty())
                        val values = LinkedHashMap<String, Any?>()
                        for (name in json.keys()) values[name] = json.get(name)
                        Prefs.applyBatch(values)
                    }
                    Logger.i("config", "recv snapshot result=$result")
                    return
                }
                val value: Any? = when (type) {
                    "bool" -> intent.getBooleanExtra(EXTRA_VALUE, false)
                    "int" -> intent.getIntExtra(EXTRA_VALUE, 0)
                    "long" -> intent.getLongExtra(EXTRA_VALUE, 0L)
                    "string" -> intent.getStringExtra(EXTRA_VALUE)
                    else -> null
                }
                val ok = key?.let { Prefs.applyRemote(it, value) } == true
                Logger.i("config", "recv key=$key type=${value?.javaClass?.simpleName} ok=$ok")
            }
        }

        val filter = IntentFilter(Prefs.ACTION_PREFS_UPDATE)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(receiver, filter, Prefs.PERM_SYNC, null, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                ctx.registerReceiver(receiver, filter, Prefs.PERM_SYNC, null)
            }
            Logger.i("config", "receiver registered (permission-protected)")
        }.onFailure {
            registered.set(false) // 允许下一次 onCreate 重试
            Logger.e("config", "receiver register failed", it)
        }
    }
}
