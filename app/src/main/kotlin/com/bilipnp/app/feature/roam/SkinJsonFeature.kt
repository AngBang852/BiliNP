package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.PlayerUniteFix
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject

/**
 * **皮肤 JSON 注入**（2026-11-08）——「重启生效一下又还原」的根因修复。
 *
 * 真机现象：应用主题后重启，皮肤生效一小会儿又被还原。
 * 原因：宿主启动后会重新请求 `/x/resource/show/skin`，拿服务端的 `user_equip` 覆盖本地，
 * 我们写的 `garb.conf` 自然被冲掉。
 *
 * 上游（`hooks/Skin.kt`）的做法就是在 okhttp 响应里**改写这条接口**：
 * 把 `data.user_equip` 换成用户导入的皮肤 JSON，宿主后续所有换肤都基于它。
 * 本文件照此实现，复用模块已有的 [OkHttpJsonRewrite] 机件。
 */
internal object SkinJsonFeature {

    private const val TAG = "roam.skin_json"
    private const val F = "roam.skin_json"
    private const val SITE = 145
    private const val SIG = "roam.skin_json(/x/resource/show/skin rewrite)"

    /** 命中路径：皮肤接口 + 用户装扮接口（两处都会把服务端的 equip 塞回内存）。 */
    private const val PATH_SKIN = "/x/resource/show/skin"
    private const val PATH_GARB = "/x/garb/"

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val skinRaw = Prefs.string(Prefs.K_ROAM_THEME_JSON)
        val skinOn = Prefs.bool(Prefs.K_ROAM_SKIN) && skinRaw.isNotBlank()

        val outcome = OkHttpJsonRewrite.arm(
            xp, cl,
            F, SITE, SIG,
            // ★ 2026-11-10：这里**恒 true**。以前用的是「启动那一刻的开关状态」，
            //   于是本次会话中途打开自制主题 / 导入新主题时钩子根本没装：
            //   宿主继续用服务端 `user_equip` → 皮肤主体生效、部件（头像框/表情/空间背景…）回原版。
            //   真正的开关判断在 rewrite() 里，每次响应现读，关着就直接放过。
            on = true,
            path = PATH_SKIN + " | " + PATH_GARB,
            tag = TAG,
            isTarget = { p -> p != null && (p.contains(PATH_SKIN) || p.contains(PATH_GARB)) },
            rewrite = { text -> rewrite(text) },
        )
        HookRegistry.register(
            F, SITE, SIG,
            resolved = outcome.resolved,
            armed = outcome.armed,
            reason = outcome.reason,
        )
        Logger.i(
            "roam",
            "skin_json: skinOn=$skinOn resolved=${outcome.resolved} armed=${outcome.armed} ${outcome.reason}",
        )
    }

    /**
     * 把响应里的 `data.user_equip` 换成用户导入的皮肤。
     *
     * 每次调用都重读配置：用户在「我的主题」里切换后无需重启即可生效。
     */
    internal fun rewrite(text: String?): String? {
        if (!Prefs.bool(Prefs.K_ROAM_SKIN)) {
            Logger.i(TAG, "skip: skin switch off")
            return null
        }
        val raw = Prefs.string(Prefs.K_ROAM_THEME_JSON)
        if (raw.isBlank()) {
            Logger.i(TAG, "skip: theme json empty")
            return null
        }
        val skin = runCatching { JSONObject(raw) }.getOrNull() ?: run {
            Logger.w(TAG, "skip: theme json invalid")
            return null
        }
        val body = runCatching { JSONObject(text ?: return null) }.getOrNull() ?: run {
            Logger.w(TAG, "skip: response not json")
            return null
        }
        val data = body.optJSONObject("data") ?: run {
            Logger.i(TAG, "skip: no data object")
            return null
        }

        val equip = skin.optJSONObject("user_equip") ?: skin
        runCatching { equip.remove("package_md5") }
        // 2026-11-10：分部件（头像框/表情/空间背景/播放图标…）在「装扮详情」里只写进了
        // theme_garb，而宿主读分部件读的是这里的 user_equip.suit_items。
        // 不合并 = 皮肤主体生效、部件回原版。合并时以 theme_garb 为准。
        runCatching { ThemeApplyFeature.mergeSuitItemsFromGarb(equip) }

        // 形态①：皮肤接口 `data.user_equip`
        if (data.has("user_equip")) {
            data.put("user_equip", equip)
            skin.optJSONObject("load_equip")?.let { data.put("load_equip", it) }
            Logger.i(TAG, "rewritten: data.user_equip")
            return body.toString()
        }
        // 形态②：装扮接口直接把 equip 放在 data 里（有 item_id / properties）
        if (data.has("item_id") || data.has("properties")) {
            body.put("data", equip)
            Logger.i(TAG, "rewritten: data itself")
            return body.toString()
        }
        Logger.i(TAG, "skip: data has neither user_equip nor item_id")
        return null
    }
}
