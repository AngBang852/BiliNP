package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.BvConverter
import com.bilipnp.app.core.util.HttpText
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.feature.roam.OkHttpJsonRewrite
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * **手动跳段 UI**（2026-12-13 从 `SponsorFeature` 拆出，第五刀）。
 *
 * 两条路径：
 * - 老宿主：`handleManualNotice` —— 弹「要跳到 XX 吗？」的 PlayerToast，到点自动撤；
 * - 9.21：`update921Manual` —— 底栏内联按钮，靠 `SponsorUi.showManualButton` 显示。
 *
 * 拆这一块的关键决定：**状态留在 `SponsorFeature`**（`currentHost921` 等 6 个字段还被
 * tick / onIdentity / 扫描侧读写），本对象只搬逻辑，因此跨对象引用统一加 `SponsorFeature.` 前缀。
 *
 * 依赖 `SponsorFeature` 的私有成员（`controller` / `playbackMain` / `unitePlayer` / `onSkipped` /
 * `currentPosition` / `MANUAL_MIN_VISIBLE_MS`）已提升为 `internal`。
 */
internal object SponsorManualSkip {

    /** MANUAL_SKIP 提示：进入片段弹「跳过」动作，到点自动 dismiss（上游语义）。 */
    internal fun handleManualNotice(player: Any?, pos: Long) {
        val now = android.os.SystemClock.elapsedRealtime()

        // ★★★ 2026-11-02 用户：「片段结束了，跳过按钮还在」。
        //
        // 真机日志暴露了设计缺陷：
        // ```
        // manual state shown=true cand=intro@0-6533 pos=0 held=23945
        // ```
        // 按钮撤除依赖「当前位置离开片段」，但**位置读取会失败**（控制栏隐藏 /
        // 视频暂停 / 各来源都拿不到），此时 `pos` 恒 0 ⇒ 永远还在片段内 ⇒ 永不撤除。
        //
        // ⇒ 改成**墙钟截止时刻**：弹出时就算好「什么时候该消失」，
        //   之后每轮只比较 `now >= deadline`，**完全不依赖位置**。
        //   - segment 档：deadline = now + (片段结束 - 当前播放位置)
        //   - 5s / 3s ：deadline = now + 固定时长
        if (SponsorFeature.manualShownKey != null && now >= SponsorFeature.manualHideAt) {
            val dismissed = SponsorFeature.manualShownKey
            SponsorFeature.manualShownKey = null
            SponsorNotice.dismiss()
            runCatching { SponsorUi.showManualButton(false) }
            // ★★ 2026-11-02 用户：「片段结束了，跳过按钮还在」→ 修好后变成「撤了又立刻弹回来」。
            //   真机日志：
            //   ```
            //   manual button dismissed (deadline reached)
            //   manual notice cat=intro pos=0 remain=6533 hideIn=6533ms   ← 同一片段立刻又弹
            //   ```
            //   因为 `pos` 恒 0（位置读不到），同一片段每轮都还是「候选」。
            //   ⇒ 记住**已撤除的片段 key**，同一片段不再重弹。
            if (dismissed != null) SponsorFeature.manualDismissed.add(dismissed)
            Logger.i("sponsor", "manual button dismissed (deadline reached)")
        }

        val cand = SponsorFeature.controller.manualCandidate(pos) ?: return
        val key = "${cand.uuid}:${cand.startMs}"
        if (key == SponsorFeature.manualShownKey) return
        // 已经撤过的不再重弹（换视频时清空，见 onIdentity）
        if (key in SponsorFeature.manualDismissed) return

        // 换了一个新片段 ⇒ 重新计算截止时刻
        SponsorFeature.manualShownKey = key
        SponsorFeature.manualHideAt = when (Prefs.string(Prefs.K_SPONSOR_SKIP_BTN_DURATION, "segment")) {
            "5s" -> now + 5_000L
            "3s" -> now + 3_000L
            // segment：片段剩余时长（位置无效时退回 5 秒，避免永远不撤）
            else -> {
                val remain = cand.endMs - pos
                now + if (remain in 1_000L..600_000L) remain else SponsorFeature.MANUAL_MIN_VISIBLE_MS
            }
        }
        Logger.i(
            "sponsor",
            "manual notice cat=${cand.category} pos=$pos remain=${cand.endMs - pos} " +
                "hideIn=${SponsorFeature.manualHideAt - now}ms",
        )
        val label = SponsorCategory.of(cand.category)?.shortLabel ?: cand.category
        val playerRef = java.lang.ref.WeakReference(player)
        val bvid = SponsorFeature.lastBvid
        val cid = SponsorFeature.lastCid
        fun stillCurrent(p: Any) = SponsorFeature.lastBvid == bvid && SponsorFeature.lastCid == cid && SponsorFeature.enabled() &&
            !SponsorFeature.whitelisted() &&
            (!SponsorFeature.unitePlayer || UniteSponsorPlayer.isCurrent(p, bvid, cid))
        SponsorFeature.playbackMain.postDelayed({
            if (SponsorFeature.lastBvid == bvid && SponsorFeature.lastCid == cid && SponsorFeature.manualShownKey == key &&
                android.os.SystemClock.elapsedRealtime() >= SponsorFeature.manualHideAt) {
                SponsorFeature.manualShownKey = null
                SponsorFeature.manualDismissed.add(key)
                SponsorNotice.dismiss()
                SponsorUi.showManualButton(false)
            }
        }, (SponsorFeature.manualHideAt - now).coerceAtLeast(0L))
        // ★ 2026-11-01 用户：「跳过时的提示按照浏览器插件来吧」。
        //   上游文案（`_locales/zh_CN`）：
        //   - 手动跳过询问：`skip_to_category = 要跳到 {0} 吗?`，按钮 `skip = 跳过`
        //   - 自动跳过完成：`skipped_to_category = 已跳至 {0}`
        val shown = SponsorNotice.showAction(
            message = "要跳到${label}吗？",
            actionText = "跳过",
            durationMs = SponsorNotice.PERSISTENT_NOTICE_DURATION_MS,
            onAction = {
                val p = playerRef.get() ?: PlayerHook.lastPlayer ?: return@showAction
                if (stillCurrent(p)) skipManual(p, cand)
            },
            onDismiss = {},
        )
        if (!shown) {
            // ★ 2026-11-01 后备路径：宿主 PlayerToast 不可用（`ToastService` 没捕获到）
            //   ⇒ 用自绘按钮，保证「跳过」按钮一定能看到、能点。
            Logger.i("sponsor", "playerToast unavailable, falling back to in-row manual button")
            runCatching {
                SponsorUi.showManualButton(true, label) {
                    val p = playerRef.get() ?: PlayerHook.lastPlayer ?: return@showManualButton
                    if (stillCurrent(p)) skipManual(p, cand)
                    runCatching { SponsorUi.showManualButton(false) }
                }
            }
        }
    }

    internal fun sample921Playback() {
        if (!SponsorFeature.currentHost921 || !SponsorFeature.enabled()) { clear921Manual(); return }
        UniteSponsorPlayer.sampleForeground(SponsorFeature.playbackWork)
    }

    internal fun clear921Manual() {
        if (SponsorFeature.manualSegment921 == null) return
        SponsorFeature.manualSegment921 = null
        SponsorFeature.manualDisplayVersion++
        SponsorUi.showManualButton(false)
    }

    internal fun update921Manual(player: Any, position: Long) {
        val next = SponsorFeature.controller.manualCandidate(position, includeSeekInside = true)
        if (SponsorFeature.manualSegment921 == next) return
        clear921Manual()
        if (next == null || !SponsorUi.hasForegroundPlayer()) return
        SponsorFeature.manualSegment921 = next
        val version = ++SponsorFeature.manualDisplayVersion
        val label = SponsorCategory.of(next.category)?.shortLabel ?: next.category
        val bvid = SponsorFeature.lastBvid
        val cid = SponsorFeature.lastCid
        SponsorUi.showManualButton(true, label) {
            val pos = SponsorFeature.currentPosition(player) ?: return@showManualButton
            if (SponsorFeature.submissionAllowed() && UniteSponsorPlayer.isCurrent(player, bvid, cid) && pos in next.startMs until next.endMs) {
                skipManual(player, next)
                SponsorUi.showManualButton(false)
            }
        }
        val timeout = when (Prefs.string(Prefs.K_SPONSOR_SKIP_BTN_DURATION, "segment")) {
            "3s" -> 3_000L
            "5s" -> 5_000L
            else -> 0L
        }
        if (timeout > 0L) SponsorFeature.playbackMain.postDelayed({
            if (SponsorFeature.manualDisplayVersion == version) SponsorUi.showManualButton(false)
        }, timeout)
        Logger.i("sponsor", "9.21 manual skip shown pos=$position")
    }

    internal fun skipManual(player: Any, segment: SkipSegment) {
        val seek = PlayerHook.seekMethod ?: return
        val pos = runCatching { SponsorUtil.toLongSafe(PlayerHook.positionGetter?.invoke(player)) }.getOrNull() ?: 0L
        val ok = runCatching { SponsorUtil.invokeSeek(seek, player, segment.endMs) }.isSuccess
        if (ok) SponsorFeature.onSkipped(segment, (segment.endMs - pos).coerceAtLeast(0L))
    }
}

