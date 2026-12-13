package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.sponsor.SponsorServer
import com.bilipnp.app.feature.sponsor.SponsorServerAction
import com.bilipnp.app.ui.nativeui.UiNode

/**
 * 子页「空降助手 → 服务器连接」（2026-11-04）。
 *
 * ## 与浏览器插件对齐的层次
 *
 * | 行 | 地址 | 控件 |
 * |---|---|---|
 * | 主站 | `https://bsbsb.top` | 只读（不可停用） |
 * | 备用 1 | `https://bsbsb.cc` | **开关** |
 * | 自定义地址 | 手填 | **开关** + 输入框 |
 * | 检测全部节点 | — | 点行执行 |
 * | 重置为官方清单 | — | 点行执行 |
 *
 * ★ 2026-12-04 安全批1：原「备用 2（官方别名）」`http://103.236.70.57:9876` 已移除。
 *   该节点是**明文 http**，而 `vote` / `setUsername` / `userInfo` 会把私有 ID
 *   （服务端鉴权凭据）拼在查询串里发出 —— 落到这个节点就是凭据明文出站。
 *   现在官方清单只剩 https 节点，`SponsorClient.post` 还会再拒一次非 https 写请求。
 *
 * 用户 2026-11-04：「备用地址/自定义地址改成开关启用停用」——所以前几行都是
 * 右侧开关（`MenuKit.switchRow`），点行不再切换状态；只有「检测」「重置」是点行动作。
 *
 * 开关的键由 [SponsorServer.enabledKey] 给出：官方备用按 host 生成，
 * 自定义那格固定一个键（改地址不丢状态）。**没写过 = 启用**。
 */
internal object SponsorServerMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        // ★ 2026-12-13 用户：「子页里的页面小标题删掉，和大标题重复了」—— 与其余
        //   空降助手子页同一口径：顶部已有页面大标题，卡片不再重复写。
        MenuKit.section(screen, ctx, cl, "") { sink ->
            // ---- 主站（只读）----
            sink(
                PrefKit.infoRow(
                    ctx, cl,
                    "主站 ${SponsorServer.hostOf(SponsorServer.OFFICIAL_MAIN)}",
                    SponsorServerAction.currentText(),
                ),
            )

            // ---- 官方备用：开关 ----
            for (base in SponsorServer.OFFICIAL_BACKUPS) {
                sink(
                    MenuKit.switchRow(
                        ctx, cl,
                        SponsorServer.enabledKey(base),
                        "备用地址 ${SponsorServer.hostOf(base)}",
                        SponsorServerAction.rowSummary(base),
                        SponsorServer.isEnabled(base),
                    ),
                )
            }

            // ---- 自定义：开关 + 地址输入框 ----
            sink(
                MenuKit.switchRow(
                    ctx, cl,
                    Prefs.K_SPONSOR_SERVER_ON_CUSTOM,
                    "自定义地址",
                    SponsorServer.custom().ifEmpty { "未填写" },
                    Prefs.bool(Prefs.K_SPONSOR_SERVER_ON_CUSTOM, true),
                ),
            )
            sink(
                MenuKit.textRowPlain(
                    ctx, cl,
                    Prefs.K_SPONSOR_SERVER_CUSTOM,
                    "自定义地址（输入）",
                    hint = "https://example.com（空 = 不用）",
                    summary = "",
                    read = { Prefs.string(Prefs.K_SPONSOR_SERVER_CUSTOM) },
                    write = { raw ->
                        val msg = SponsorServerAction.saveCustom(raw)
                        MenuKit.toast(ctx, msg)
                        SponsorServerMenuRefresh.hook?.invoke()
                        msg
                    },
                ),
            )

            // ---- 两个动作：并排按钮（2026-12-13 用户：「做成单独按钮放在一排」）----
            sink(
                UiNode.Buttons(
                    title = "",
                    key = "sponsor:server_actions",
                    items = listOf(
                        UiNode.Buttons.Item(label = "检测全部节点") {
                            MenuKit.toast(ctx, "正在检测…")
                            SponsorServerAction.probeAll { text ->
                                MenuKit.toast(ctx, text)
                                SponsorServerMenuRefresh.hook?.invoke()
                            }
                        },
                        UiNode.Buttons.Item(label = "重置为官方清单") {
                            val msg = SponsorServerAction.reset()
                            MenuKit.toast(ctx, msg)
                            SponsorServerMenuRefresh.hook?.invoke()
                        },
                    ),
                ),
            )
        }
    }
}

/**
 * 页面重绘钩子（与 `UposRefresh` 同一套路）。
 *
 * 行上的状态文案（「使用中」/「候选」/「已停用」）是在**填充页面时**算出来的，
 * 所以点完按钮必须让页面重建一次，否则看到的还是旧状态。
 */
internal object SponsorServerMenuRefresh {
    @Volatile
    var hook: (() -> Unit)? = null
}