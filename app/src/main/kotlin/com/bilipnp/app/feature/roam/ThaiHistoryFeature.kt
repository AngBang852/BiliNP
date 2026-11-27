package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface

/**
 * 「本地保存泰区视频播放进度」（批次27，site 117）。
 *
 * 钩 okhttp 上的 `POST /x/v2/history/report`：**只看不改**（[OkHttpJsonRewrite.armObserve]），
 * 从请求表单里取 `sid` / `epid` / `progress`，宿主上报成功（`code==0`）时把进度合并进本地记录
 * `roam.th.history.<sid>`。记录落在 `roam.` 命名空间内，因此 `Prefs.snapshot()` 会带上它，
 * 配置备份/还原天然覆盖（对应上游 `BackupHelper` 单独导出 `vhPrefs` 的那段）。
 *
 * 半装说明见 [ThaiHistoryPolicy.versionNote]：7.4.0 无 `viewunite` 整族，回填通道不存在。
 */
internal object ThaiHistoryFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val TAG = "thai_history"
    private const val GATE_OFF = "master/roam feature off"

    private val statuses = linkedMapOf<Int, String>()

    @Volatile
    private var note: String = ""

    @Volatile
    private var savedCount: Int = 0

    /** 装钩时算一次开关，钩子内部不再回查偏好（每条上报都会走这里）。 */
    @Volatile
    private var gate: Boolean = false

    fun enabled(): Boolean = RoamFeature.enabled() && Prefs.bool(ThaiHistoryPolicy.KEY)

    fun install(xp: XposedInterface, cl: ClassLoader) {
        statuses.clear()
        gate = enabled()
        if (!gate) {
            register(resolved = true, armed = false, reason = if (!RoamFeature.enabled()) GATE_OFF else "开关关闭，未装钩")
            logLine()
            return
        }
        val outcome = OkHttpJsonRewrite.armObserve(
            xp = xp,
            cl = cl,
            feature = F,
            site = ThaiHistoryPolicy.SITE,
            sig = ThaiHistoryPolicy.SIG,
            on = true,
            path = ThaiHistoryPolicy.PATH_REPORT,
            tag = TAG,
            isTarget = { path -> ThaiHistoryPolicy.isReport(path) },
            observe = { request, text -> onReport(cl, request, text) },
        )
        statuses[ThaiHistoryPolicy.SITE] = if (outcome.armed) "ARMED" else "MISSED"
        note = outcome.reason
        logLine()
    }

    private fun logLine() {
        Logger.i(
            "roam",
            "thai_history batch27: 117=${statuses[ThaiHistoryPolicy.SITE] ?: "MISSED"}" +
                "  [site117 /x/v2/history/report -> local prefs] saved=$savedCount",
        )
        if (note.isNotEmpty()) Logger.i("roam", "$TAG: $note")
        Logger.i("roam", HookRegistry.report())
    }

    private fun onReport(cl: ClassLoader, request: Any?, text: String?) {
        runCatching {
            if (!gate) return
            if (!ThaiHistoryPolicy.isOk(text)) return
            val form = requestBodyText(request, cl) ?: return
            val sid = ThaiHistoryPolicy.longField(form, "sid") ?: return
            val epId = ThaiHistoryPolicy.longField(form, "epid") ?: return
            val progress = ThaiHistoryPolicy.longField(form, "progress") ?: return
            if (!ThaiHistoryPolicy.shouldSave(progress)) return
            val key = ThaiHistoryPolicy.localKey(sid)
            val merged = ThaiHistoryPolicy.mergeRecord(Prefs.string(key), epId, progress)
            if (Prefs.putLocal(key, merged)) {
                savedCount++
                Logger.i("roam", "$TAG: sid=$sid ep=$epId progress=$progress (${ThaiHistoryPolicy.count(merged)} eps)")
            }
        }.onFailure { Logger.w("roam", "$TAG: observe failed: ${it.javaClass.simpleName}") }
    }

    /** 请求体文本：`request.body().writeTo(okio.Buffer())` 再 `readUtf8()`（与 site110 同一做法）。 */
    private fun requestBodyText(request: Any?, cl: ClassLoader): String? = runCatching {
        val body = CompatReflect.callMethod(request ?: return null, "body") ?: return null
        val bufferCls = Class.forName("okio.Buffer", false, cl)
        val buffer = bufferCls.getDeclaredConstructor().also { it.isAccessible = true }.newInstance()
        if (!CompatReflect.invokeVoid(body, "writeTo", buffer)) return null
        CompatReflect.callMethod(buffer, "readUtf8") as? String
    }.getOrNull()

    private fun register(resolved: Boolean, armed: Boolean, reason: String) {
        val ok = HookRegistry.register(
            F,
            ThaiHistoryPolicy.SITE,
            ThaiHistoryPolicy.SIG,
            resolved = resolved,
            armed = armed,
            reason = reason,
        )
        statuses[ThaiHistoryPolicy.SITE] = when {
            !ok -> "DUP"
            armed -> "ARMED"
            else -> "MISSED"
        }
        note = reason
    }

    /** 记录条数（菜单小字用）。 */
    fun savedCount(): Int = savedCount
}
