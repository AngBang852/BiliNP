package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.json.JSONObject

/**
 * 批次17「用户空间页」okhttp JSON 改写项的纯逻辑：「允许查看拉黑你的UP主空间」。
 *
 * 上游出处（`_scratch_brx\brx_src\integrations\app\src\main\java\app\revanced\bilibili\patches\okhttp\hooks\Space.kt`）：
 * ```
 * shouldHook = (FixSpace() || SkinJson().isNotEmpty() || IgnoreBlacklist())
 *              && url.contains("/x/v2/space?") && status.isOk
 * hook: if (respOk && IgnoreBlacklist()) response.toJSONObject()
 *              .apply { optJSONObject("data")?.remove("hidden_attribute") }.toString()
 * ```
 * 同一钩子里的另两个分支（`!respOk && FixSpace()` 用签名 API 重取空间数据、`SkinJson` 换空间头图）
 * 不在本键范围内：前者需要 appkey/appsec 签名（本模块没有签名器），后者属图片替换面。
 *
 * 7.4.0 宿主实测（dxq.py，18 个 classes*.dex，2026-10-17）：
 * - `str "/x/v2/space?"` → 0 hit；`str "/x/v2/space"` → 34 hit（classes14=29 / classes2=4 / classes9=1）
 *   ⇒ 7.4.0 的路径判定不能照抄上游的带 `?` 写法，本模块改用路径前缀判定；
 * - `str "hidden_attribute"` → 1 hit（classes14.dex，仅字符串表条目）。
 *
 * 与上游的后果差异（如实写明）：上游只把 `data.hidden_attribute` 去掉，让客户端认为对方没拉黑你；
 * 若服务端本身对响应做了裁剪（例如 `data` 为空），本项无法补回内容 —— 与上游一致，不做额外编造。
 */
internal object SpaceJsonPolicy {

    /** 装钩站点号（本模块 roam 命名空间内互异）。 */
    internal const val SITE = 105

    internal const val SIG = "roam.space_ignore_blacklist(moss okhttp intercept json rewrite)"

    /** 用户空间接口路径前缀（7.4.0 实测存在，见类 KDoc）。 */
    internal const val PATH_SPACE = "/x/v2/space"

    /**
     * 2026-11-13：7.4.0 自己的空间页也可能走 wbi 新版接口，两族都接。
     * （`/x/space/wbi/acc/info` 同时用于看别人的空间 —— 那时也会换成本地头图，
     *   这是本机替换的已知副作用，见交接文档。）
     */
    private val SPACE_PATHS = arrayOf(
        "/x/v2/space",
        "/x/space/wbi/acc/info",
        "/x/space/acc/info",
        // 2026-11-13 实测：`/x/web-interface/card` 返回 `data.space.s_img / l_img`
        //（空间头图本身就是这两个字段），且免登录可拿。
        "/x/web-interface/card",
    )

    internal const val FIELD_DATA = "data"
    internal const val FIELD_HIDDEN = "hidden_attribute"

    /** 本策略涉及的开关（供单测守护白名单与默认值）。 */
    internal val KEYS = listOf(Prefs.K_ROAM_SPACE_IGNORE_BLACKLIST)

    internal fun isSpace(path: String?): Boolean =
        path != null && SPACE_PATHS.any { path == it }

    /**
     * 去掉 `data.hidden_attribute`；不需要改动（body 不是 JSON、没有 `data`、
     * `data` 不是对象、本来没有该键）返回 null，调用方下原文。
     */
    internal fun rewrite(body: String?, ignoreBlacklist: Boolean = Prefs.bool(Prefs.K_ROAM_SPACE_IGNORE_BLACKLIST)): String? = runCatching {
        val json = JSONObject(body ?: return null)
        val data = json.optJSONObject(FIELD_DATA) ?: return null
        var changed = false
        // ★ 2026-11-13：本钩子现在也会为「本地空间头图」单独挂上（见 SpaceJsonFeature），
        //   所以「忽略拉黑」必须在这里按它自己的开关判定 —— 否则只为头图装钩的用户
        //   会连带把拉黑内容解锁。
        if (ignoreBlacklist && data.has(FIELD_HIDDEN)) {
            data.remove(FIELD_HIDDEN)
            changed = true
        }
        // 2026-12-04：禁用节日主题（对齐漫游X `disable_comm_skin`：删 data.common_equip）。
        // 公共装扮就是 B站 在节日给所有人套的那套主题；删掉后按用户自己的装扮渲染。
        if (FestivalThemePolicy.enabled() && FestivalThemePolicy.stripCommonEquip(data)) {
            changed = true
        }
        if (SpaceCleanPolicy.enabled() && SpaceCleanPolicy.apply(data)) changed = true
        // 2026-11-12：**本地空间头图**（只自己可见）。
        //   空间页头图来自这条响应的 URL 字段 —— 把本机渲染用的那些 URL 换成本地文件，
        //   就只影响这台设备；别人拉到的还是原图。服务端字段一个都不动。
        if (SpaceCoverOverride.apply(data)) changed = true
        // ★ 2026-12-07：9.21 的 H5 空间页走同一条 okhttp（真机实证 `space json: hit`），
        //   把 `header.imageUrl / archive.imageUrl` 换成哨兵 URL，页面请求它时由
        //   `WebViewClient#shouldInterceptRequest` 回本地字节 —— H5 里 `file://` 进不去。
        if (SpaceCoverOverride.applyForWeb(data)) changed = true
        // ★ 2026-12-07：H5 的「装扮名称 / 编号」在
        //   `images.collection_top_simple...title` 与 `fans_dress.item[].garb_title`，
        //   两个开关（关闭 / 自定义）都在这里生效。
        if (SpaceCoverOverride.applyNameForWeb(data)) changed = true
        // ★ 2026-12-07：空间页头像挂件层（`PENDENT_LAYER`）换成哨兵 URL，
        //   由 `shouldInterceptRequest` 回配置的挂件图 —— 让挂件在空间页也生效。
        if (SpaceCoverOverride.applyPendantForWeb(data)) changed = true
        return if (changed) json.toString() else null
    }.getOrNull()

    /** 状态行里的一句话描述。 */
    internal fun describe(on: Boolean): String = if (on) "ignore_blacklist" else "off"

    /**
     * 版本说明（单测守护：这里的宿主事实必须与 dxq 取证一致，改代码时不许静默漂移）。
     */
    internal fun versionNote(): String =
        "7.4.0: $PATH_SPACE 在宿主 dex 中有 34 处引用（上游的 \"/x/v2/space?\" 写法 0 hit），" +
            "字段 $FIELD_HIDDEN 亦在宿主字符串表内；改写点是 okhttp ResponseBody 重建"
}
