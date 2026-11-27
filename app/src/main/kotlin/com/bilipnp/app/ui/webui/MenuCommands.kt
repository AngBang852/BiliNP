package com.bilipnp.app.ui.webui

import android.os.Handler
import android.os.Looper
import org.json.JSONObject

/** Existing BiliNP page protocol. No discovery, reflection, intents, or arbitrary method calls. */
internal object MenuCommands {
    private val main = Handler(Looper.getMainLooper())

    /** The transport also checks its caller, origin and (for remote UI) its own scope. */
    fun accepts(method: String): Boolean = when (method) {
        "status", "nodes", "pickItems", "pickWrite", "log", "logEntries", "crashLog", "systemDark",
        "backupExport", "backupImport", "backupReset", "fontStack", "clearLog", "clearCrashLog",
        "saveLog", "shareLog", "write", "cycle", "appearance", "resetAppearance", "wallpaper",
        "thumbnails", "lensParam", "lensParamReset", "restartHost", "exitMenu" -> true
        else -> false
    }

    private fun ok() = JSONObject().put("ok", true)

    /** Only these two existing Activity operations are main-thread operations in the wire protocol. */
    private fun finishOnMain(action: () -> Unit): JSONObject {
        if (Looper.myLooper() === Looper.getMainLooper()) action()
        else check(main.post { runCatching(action) }) { "Menu UI thread not available" }
        return ok()
    }

    fun call(b: WebUiHost.Bridge, method: String, args: JSONObject): Any? = when (method) {
        "status" -> b.status()
        "nodes" -> b.nodes(args.optString("page", "root"))
        "pickItems" -> b.pickItems(args.optString("page", ""))
        "pickWrite" -> {
            val arr = args.optJSONArray("values")
            val values = ArrayList<String>()
            if (arr != null) for (i in 0 until arr.length()) {
                arr.optString(i, "").takeIf { it.isNotEmpty() }?.let(values::add)
            }
            b.pickWrite(args.optString("page", ""), values)
            ok()
        }
        "log" -> b.log()
        "logEntries" -> b.logEntries(args.optString("kind", "run"), args.optString("date", ""))
        "crashLog" -> b.crashLog()
        "systemDark" -> JSONObject().put("dark", b.systemDark())
        "backupExport" -> JSONObject().put("msg", b.backupExport())
        "backupImport" -> JSONObject().put("msg", b.backupImport())
        "backupReset" -> JSONObject().put("msg", b.backupReset())
        "fontStack" -> JSONObject().put("stack", b.fontStack())
        "clearLog" -> { b.clearLog(); ok() }
        "clearCrashLog" -> { b.clearCrashLog(); ok() }
        "saveLog" -> JSONObject().put("path", b.saveLog(args.optString("kind", "run")))
        "shareLog" -> { b.shareLog(args.optString("kind", "run")); ok() }
        "write" -> {
            b.write(args.optString("key"), args.optString("type"),
                if (args.has("value")) args.get("value") else null)
            ok()
        }
        "cycle" -> b.cycle(args.optString("key"))
        "appearance" -> b.appearance()
        "resetAppearance" -> { b.resetAppearance(); ok() }
        "wallpaper" -> b.wallpaper()
        "thumbnails" -> b.thumbnails()
        "lensParam" -> { b.lensParam(args.optString("param"), args.optInt("value")); ok() }
        "lensParamReset" -> { b.lensParamReset(); ok() }
        "restartHost" -> finishOnMain { b.restartHost() }
        "exitMenu" -> finishOnMain { b.exitMenu() }
        else -> null
    }
}
