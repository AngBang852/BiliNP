package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject

/**
 * **进装扮详情页就自动抓取**（2026-11-08 用户：「装扮页没有获取按钮」）。
 *
 * 之前想靠钩 `MWebActivity#onCreate` + 解析 URL 弹对话框，真机证明那条路走不通
 * （钩子装了但从未命中 —— 装扮页不是带 item_id 的 MWebActivity）。
 *
 * 换成更可靠的做法：**监听装扮详情接口的响应**。
 * 用户点进任意装扮详情页时，宿主必然请求
 * `GET /x/garb/v2/mall/suit/detail?item_id=…`，响应里就带完整的装扮数据
 * （`data.item_id` / `data.name` / `data.suit_items.skin[0].properties`）。
 * 我们在这条响应上「只看不改」：把它规范化后存进主题库，并提示可以去应用。
 *
 * 好处：不依赖页面类型、不依赖 URL 规则、不需要用户手填 item_id。
 */
internal object GarbAutoCapture {

    private const val TAG = "roam"
    private const val F = "roam.garb_capture"
    private const val SITE = 147
    private const val SIG = "roam.garb_capture(/x/garb/v2/mall/suit/detail)"
    private const val PATH = "/x/garb/v2/mall/suit/detail"

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val outcome = OkHttpJsonRewrite.armObserve(
            xp, cl,
            F, SITE, SIG,
            on = true,
            path = PATH,
            tag = "garb_capture",
            // 2026-11-08 实测：App 的 API 请求不走这个拦截器（诊断时全路径零命中），
            // 这里保留挂钩但不指望它；真正生效的是 GarbBridgeCapture / 剪贴板入口。
            isTarget = { p -> p != null && p.contains(PATH) },
            observe = { _, text -> capture(text) },
        )
        HookRegistry.register(
            F, SITE, SIG,
            resolved = outcome.resolved,
            armed = outcome.armed,
            reason = outcome.reason,
        )
        Logger.i(TAG, "garb_capture: armed=${outcome.armed} ${outcome.reason}")
    }

    /** 解析响应并入库（不改响应内容）。 */
    private fun capture(text: String?) {
        runCatching {
            val body = JSONObject(text ?: return)
            if (body.optInt("code", -1) != 0) return
            val data = body.optJSONObject("data") ?: return
            val itemId = data.optLong("item_id", 0L)
            if (itemId <= 0L) return
            // 详情响应把真正的装扮放在 suit_items.skin[0]，顶层 properties 不一定有 package_url
            val skin = data.optJSONObject("suit_items")
                ?.optJSONArray("skin")
                ?.optJSONObject(0)
            val payload = JSONObject()
            payload.put("id", itemId)
            payload.put("item_id", itemId)
            payload.put("name", data.optString("name", ""))
            val props = skin?.optJSONObject("properties") ?: data.optJSONObject("properties")
            if (props != null) {
                payload.put("properties", props)
                payload.put("ver", props.optLong("ver", 0L))
            }
            val saved = ThemeLibrary.save(payload.toString(), "item_$itemId") ?: return
            Logger.i(TAG, "garb_capture: saved nameLen=" + saved.length)
            runCatching {
                android.widget.Toast.makeText(
                    com.bilipnp.app.core.config.Prefs.appContext,
                    "已获取「$saved」，去 美化→本地装扮 应用",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
        }.onFailure { Logger.w(TAG, "garb_capture: " + it.javaClass.simpleName) }
    }
}
