package com.bilipnp.app.feature.video

import android.opengl.EGL14
import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * 一帧的**双倍刷新插帧器**（必须跑在宿主的 GL 渲染线程上）。
 *
 * 每来一帧 N，向窗口 Surface 提交**两次**：
 *
 * ```
 * ① 快照：glCopyTexSubImage2D 把宿主刚画好的帧 N 复制到 texCur
 * ② 中间帧：用「上一帧 texPrev + 本帧 texCur」生成时间轴中点画面，画进窗口 → eglSwapBuffers()
 * ③ 真帧：把 texPrev（内容 = 帧 N）不透明重画进窗口 → 交给宿主的 swapBuffers
 * ④ 交换 texPrev / texCur
 * ```
 *
 * 显示器上依次看到 `… 中间帧(N-1,N) → 帧N → 中间帧(N,N+1) → 帧N+1 …`，顺序正确。
 *
 * ## 两种中间帧生成方式（设置页可选）
 *
 * | 模式 | 做法 | 拖影 | 成本 |
 * |---|---|---|---|
 * | `blend` | `alpha*prev + (1-alpha)*cur` 直接线性混合 | 快速运动有重影 | 1 个全屏 pass |
 * | `flow`  | 1/4 分辨率块匹配估运动向量 → 全分辨率双向 warp | 基本消除 | 1/4 屏 25 采样 + 1 个全屏 pass |
 *
 * `flow` 的运动估计：把画面缩到 1/4（1440x2910 → 360x727），每个像素在 5×5 候选位移里
 * 找 SAD 最小者，输出 RG = 编码后的运动向量、B = 置信度。全分辨率 pass 再按
 * 「prev 向后 warp、cur 向前 warp、按时间权重混合」合成中间帧。
 *
 * ★ 为什么不在全分辨率估运动：1440x2910 每像素 25 次双纹理采样 = 每帧 2 亿次取样，
 *   移动 GPU 直接跪。1/4 分辨率是 1/16 的面积，成本降到 1/16，再靠双线性上采样
 *   把运动场平滑开 —— 这是业界移动端 MEMC 的常规折中。
 *
 * ## 失败面
 *
 * 1. 驱动不支持从窗口 FBO `glCopyTexSubImage2D` → `glGetError` 非 0 → 标 broken、
 *    把真帧重画回去、释放 GL 对象，**整个 Surface 生命周期内不再尝试**；
 * 2. `flow` 的 shader 编译/链结失败 → `flowBroken = true`，**自动退回 blend**，
 *    不整条功能下线；
 * 3. 额外 `eglSwapBuffers` 失败 → 把真帧画回去 + broken；
 * 4. 前 3 帧查错误码，且查之前先排空宿主残留的 GL 错误，避免误判。
 */
internal class FrameBlender {

    // ---- blend 模式（单纹理）----------------------------------------------
    private var program = 0
    private var aPos = -1
    private var aUv = -1
    private var uTex = -1
    private var uAlpha = -1

    // ---- flow 模式（双纹理 + 运动场）--------------------------------------
    private var mvProgram = 0
    private var mvAPos = -1
    private var mvAUv = -1
    private var mvUPrev = -1
    private var mvUCur = -1
    private var mvUTexel = -1
    private var mvUSearch = -1
    private var mvUBlock = -1

    // 运动场平滑 pass（2026-12-21）：3×3 置信度加权平均，去孤点、稳 MV
    private var smoothProgram = 0
    private var smAPos = -1
    private var smAUv = -1
    private var smUMv = -1
    private var smUTexel = -1
    private var mvSmoothTex = 0
    private var mvSmoothFbo = 0

    private var warpProgram = 0
    private var wAPos = -1
    private var wAUv = -1
    private var wUPrev = -1
    private var wUCur = -1
    private var wUMv = -1
    private var wUTexel = -1
    private var wUSearch = -1
    private var wUAlpha = -1

    private var mvTex = 0
    private var mvFbo = 0
    private var mvW = 0
    private var mvH = 0

    /** flow 的 shader 不可用时为 true —— 自动退回 blend，不整条功能下线。 */
    var flowBroken = false
        private set

    /** 本帧实际走的路径（诊断用）：`blend` / `flow` / `flow-fallback`。 */
    var lastPath: String = "none"
        private set

    // ---- 帧缓存 -----------------------------------------------------------
    private var texPrev = 0
    private var texCur = 0
    private var texW = 0
    private var texH = 0

    private var primed = false

    var broken = false
        private set

    var insertedFrames = 0L
        private set

    var realFrames = 0L
        private set

    var failReason: String = ""
        private set

    private var checksLeft = 3

    private var fps = 0f
    private var lastPtsUs = 0L

    /** 上一帧的 PTS（用于给中间帧算 midpoint presentation time）。 */
    private var prevFramePtsUs = 0L

    // ---- 场景切换 / 静态帧检测（2026-12-21）----------------------------------
    private var diffProgram = 0
    private var diffAPos = -1
    private var diffAUv = -1
    private var diffUPrev = -1
    private var diffUCur = -1
    private var diffFbo = 0
    private var diffTex = 0
    private var diffBroken = false
    private val diffPixel: ByteBuffer = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())

    /** 最近一次帧差（luma 均值 × [DIFF_MEAN_SCALE]，0..1）；-1 = 没测。 */
    var lastDiff = -1f
        private set
    var lastMaxDiff = 0f
        private set
    /** 帧差测量失败原因（诊断用，明文）：空 = 正常；`link` / `fbo` / `gl:0x..`。 */
    var diffNote = ""
        private set

    /** 最近一次跳过插帧的原因：`static` / `cut` / 空。 */
    var lastSkip = ""
        private set
    var skippedStatic = 0L
        private set
    var skippedCut = 0L
        private set

    private val quad: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD)
            position(0)
        }

    fun updateFps(ptsUs: Long): Float {
        fps = FxMemcPolicy.nextFps(fps, lastPtsUs, ptsUs)
        if (ptsUs > 0L) lastPtsUs = ptsUs
        return fps
    }

    /**
     * 处理一帧：快照 → 中间帧 + swap → 真帧。
     *
     * @param useFlow true = 走光流 warp；false = 纯帧混合
     * @return true = 本帧真的插了一帧
     */
    fun blend(alpha: Float, targetW: Int, targetH: Int, useFlow: Boolean, ptsUs: Long = 0L): Boolean {
        if (broken) { failReason = "broken"; return false }
        if (alpha <= 0f) { failReason = "alpha<=0"; return false }
        var width = targetW
        var height = targetH
        if (width <= 0 || height <= 0) {
            width = viewportWidth()
            height = viewportHeight()
        }
        if (width <= 0 || height <= 0) { failReason = "size=" + width + "x" + height; return false }
        if (!ensureTargets(width, height)) { failReason = "targets"; return false }

        // ★ 先排空宿主可能残留的 GL 错误，避免把宿主的错误误判成我们的。
        runCatching { repeat(4) { if (GLES20.glGetError() == GLES20.GL_NO_ERROR) return@repeat } }

        val savedFb = IntArray(1)
        val savedVp = IntArray(4)
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, savedFb, 0)
        GLES20.glGetIntegerv(GL_VIEWPORT, savedVp, 0)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)

        // ① 快照本帧（在覆盖绘制之前 ⇒ 存的是干净帧）
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texCur)
        GLES20.glCopyTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, 0, 0, width, height)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)

        var applied = false
        if (primed) {
            // 2026-12-21：先测帧差。
            //   · 静态帧（几乎没变化）→ 跳过插帧：省电、避免重复帧带来的轻微抖动；
            //   · 场景切换（硬切）→ 跳过插帧：否则两段无关画面被 warp/blend 混成一帧鬼影。
            //   检测不可用（diffBroken）时返回 -1，不拦截，走原逻辑。
            val diff = if (diffBroken) -1f else measureFrameDiff()
            lastDiff = diff
            // 帧差 pass 把 FBO/viewport 切到了 1×1，这里恢复回窗口，后面 blend/flow 才画对地方。
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, width, height)
            val kind = if (diff >= 0f) FxMemcPolicy.classifyFrameDiff(diff, lastMaxDiff) else FxMemcPolicy.FrameDiff.NORMAL
            if (kind != FxMemcPolicy.FrameDiff.NORMAL) {
                val isStatic = kind == FxMemcPolicy.FrameDiff.STATIC
                // 窗口里仍是宿主画好的真帧（我们只做了快照，没覆盖），不额外 swap；
                // 交换快照指针，让本帧成为下一帧的 prev。
                swapTargets()
                lastPath = if (isStatic) "static-skip" else "cut-skip"
                lastSkip = if (isStatic) "static" else "cut"
                if (isStatic) skippedStatic++ else skippedCut++
                prevFramePtsUs = ptsUs
                realFrames++
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, savedFb[0])
                GLES20.glViewport(savedVp[0], savedVp[1], savedVp[2], savedVp[3])
                failReason = ""
                return false
            }
            lastSkip = ""
            var path = "blend"
            if (useFlow) {
                path = if (drawFlow(width, height, alpha)) "flow" else "flow-fallback"
            }
            if (path != "flow") drawQuad(texPrev, alpha)
            lastPath = path

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, width, height)
            // 中间帧的呈现时间取 prev/cur 的中点（纳秒）；PTS 异常（seek/不连续）时不打时间戳。
            val midNs = if (prevFramePtsUs > 0L && ptsUs > prevFramePtsUs && ptsUs - prevFramePtsUs < 1_000_000L) {
                (prevFramePtsUs + (ptsUs - prevFramePtsUs) / 2L) * 1000L
            } else 0L
            val swapped = runCatching { swapNow(midNs) }.getOrDefault(false)
            if (!swapped) {
                restore(texCur)
                fail()
                return false
            }
            // 角色互换：本帧快照成为下一帧的「上一帧」
            val t = texPrev
            texPrev = texCur
            texCur = t
            // ② 真帧：不透明重画
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, width, height)
            restore(texPrev)
            insertedFrames++
            applied = true
            prevFramePtsUs = ptsUs
            failReason = ""
        } else {
            primed = true
            swapTargets()
            lastPath = "prime"
            prevFramePtsUs = ptsUs
        }
        realFrames++

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, savedFb[0])
        GLES20.glViewport(savedVp[0], savedVp[1], savedVp[2], savedVp[3])

        if (checksLeft > 0) {
            checksLeft--
            val err = GLES20.glGetError()
            if (err != GLES20.GL_NO_ERROR) {
                FxMemcFeature.noteGlError(err)
                fail()
                return false
            }
        }
        return applied
    }

    /** 最近一次 flow 初始化失败的原因（诊断用）。 */
    var flowNote: String = ""
        private set

    fun diag(): String =
        // ★ 2026-12-21：用 "via=" 而不是 "path=" —— Logger.ID_FIELD 会把 path=... 整条脱敏。
        "fail=" + failReason.ifEmpty { "none" } + " via=" + lastPath +
            " primed=" + primed + " tex=" + texW + "x" + texH +
            " prog=" + program + "/" + mvProgram + "/" + warpProgram +
            " diff=" + lastDiff + " skip=" + lastSkip.ifEmpty { "-" } +
            " (static=" + skippedStatic + " cut=" + skippedCut + ")" +
            (if (diffNote.isNotEmpty()) " diffNote=" + diffNote else "") +
            (if (flowBroken) " flowBroken(" + flowNote + ")" else "")

    fun release() {
        if (program != 0) { runCatching { GLES20.glDeleteProgram(program) }; program = 0 }
        if (mvProgram != 0) { runCatching { GLES20.glDeleteProgram(mvProgram) }; mvProgram = 0 }
        if (warpProgram != 0) { runCatching { GLES20.glDeleteProgram(warpProgram) }; warpProgram = 0 }
        if (smoothProgram != 0) { runCatching { GLES20.glDeleteProgram(smoothProgram) }; smoothProgram = 0 }
        if (diffProgram != 0) { runCatching { GLES20.glDeleteProgram(diffProgram) }; diffProgram = 0 }
        for (t in intArrayOf(texPrev, texCur, mvTex, mvSmoothTex, diffTex)) {
            if (t != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(t), 0) }
        }
        if (mvFbo != 0) runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(mvFbo), 0) }
        if (mvSmoothFbo != 0) runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(mvSmoothFbo), 0) }
        if (diffFbo != 0) runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(diffFbo), 0) }
        mvFbo = 0
        mvTex = 0
        mvSmoothFbo = 0
        mvSmoothTex = 0
        diffFbo = 0
        diffTex = 0
        texPrev = 0
        texCur = 0
        texW = 0
        texH = 0
        mvW = 0
        mvH = 0
        primed = false
        prevFramePtsUs = 0L
    }

    // ---- 内部 ----------------------------------------------------------------

    private fun fail() {
        broken = true
        release()
    }

    private fun swapTargets() {
        val t = texPrev
        texPrev = texCur
        texCur = t
    }

    private fun restore(tex: Int) = drawQuad(tex, 1f)

    private fun drawQuad(tex: Int, alpha: Float) {
        if (!ensureBlendProgram()) return
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(program)
        GLES20.glUniform1f(uAlpha, alpha)
        GLES20.glUniform1i(uTex, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        bindQuad(aPos, aUv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aUv)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glUseProgram(0)
    }

    /**
     * 光流路径：先在 1/4 分辨率算运动场，再全分辨率双向 warp 出中间帧。
     *
     * @return true = 真的画了；false = flow 不可用，调用方退回 blend
     */
    private fun drawFlow(width: Int, height: Int, alpha: Float): Boolean {
        if (flowBroken) return false
        if (!ensureFlowPrograms()) return false
        if (!ensureMvTarget(width, height)) { flowNote = "mvTarget"; return false }

        val texelX = 1f / width
        val texelY = 1f / height

        // ---- pass 1：1/4 分辨率块匹配 ----
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mvFbo)
        GLES20.glViewport(0, 0, mvW, mvH)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glUseProgram(mvProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texPrev)
        GLES20.glUniform1i(mvUPrev, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texCur)
        GLES20.glUniform1i(mvUCur, 1)
        GLES20.glUniform2f(mvUTexel, texelX, texelY)
        GLES20.glUniform1f(mvUSearch, SEARCH_RADIUS)
        // 块 SAD 的采样间距：1 个 MV 纹素 = 4 个全分辨率像素
        GLES20.glUniform1f(mvUBlock, 4.0f)
        bindQuad(mvAPos, mvAUv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(mvAPos)
        GLES20.glDisableVertexAttribArray(mvAUv)
        GLES20.glUseProgram(0)

        // ---- pass 1b：3×3 置信度加权平滑（去孤点，避免单像素噪声带偏 warp）----
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mvSmoothFbo)
        GLES20.glViewport(0, 0, mvW, mvH)
        GLES20.glUseProgram(smoothProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mvTex)
        GLES20.glUniform1i(smUMv, 0)
        GLES20.glUniform2f(smUTexel, 1f / mvW, 1f / mvH)
        bindQuad(smAPos, smAUv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(smAPos)
        GLES20.glDisableVertexAttribArray(smAUv)
        GLES20.glUseProgram(0)

        // ---- pass 2：全分辨率双向 warp ----
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(warpProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texPrev)
        GLES20.glUniform1i(wUPrev, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texCur)
        GLES20.glUniform1i(wUCur, 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mvSmoothTex)
        GLES20.glUniform1i(wUMv, 2)
        GLES20.glUniform2f(wUTexel, texelX, texelY)
        GLES20.glUniform1f(wUSearch, SEARCH_RADIUS)
        GLES20.glUniform1f(wUAlpha, alpha)
        bindQuad(wAPos, wAUv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(wAPos)
        GLES20.glDisableVertexAttribArray(wAUv)
        GLES20.glUseProgram(0)

        for (unit in 0..2) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        return true
    }

    private fun bindQuad(posAttr: Int, uvAttr: Int) {
        quad.position(0)
        GLES20.glVertexAttribPointer(posAttr, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(posAttr)
        quad.position(2)
        GLES20.glVertexAttribPointer(uvAttr, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(uvAttr)
    }

    private fun swapNow(presentationTimeNs: Long = 0L): Boolean {
        val display = EGL14.eglGetCurrentDisplay()
        val surface = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        if (display == EGL14.EGL_NO_DISPLAY || surface == EGL14.EGL_NO_SURFACE) return false
        // ★ 2026-12-21：给中间帧打 midpoint 呈现时间。不设的话两次 eglSwapBuffers 挤在同一个
        //   vsync 周期里，SurfaceFlinger 可能直接丢掉中间帧（插了但没上屏）。
        if (presentationTimeNs > 0L) {
            runCatching {
                android.opengl.EGLExt.eglPresentationTimeANDROID(display, surface, presentationTimeNs)
            }
        }
        return EGL14.eglSwapBuffers(display, surface)
    }

    /**
     * `GL_VIEWPORT` 在 `android.opengl.GLES20` 里没有以常量形式暴露
     * （它是 GLES 的状态枚举 `0x0BA2`），所以直接写数值。
     */
    private fun viewportWidth(): Int = query(GL_VIEWPORT, 0)

    private fun viewportHeight(): Int = query(GL_VIEWPORT, 1)

    private fun query(pname: Int, index: Int): Int {
        val v = IntArray(4)
        return runCatching {
            GLES20.glGetIntegerv(pname, v, 0)
            v[index]
        }.getOrDefault(0)
    }

    private fun ensureBlendProgram(): Boolean {
        if (program != 0) return true
        return runCatching {
            val p = link(VERTEX_SHADER, BLEND_FRAGMENT)
            if (p == 0) { broken = true; return@runCatching false }
            program = p
            aPos = GLES20.glGetAttribLocation(p, "aPos")
            aUv = GLES20.glGetAttribLocation(p, "aUv")
            uTex = GLES20.glGetUniformLocation(p, "uTex")
            uAlpha = GLES20.glGetUniformLocation(p, "uAlpha")
            aPos >= 0 && aUv >= 0 && uTex >= 0 && uAlpha >= 0
        }.getOrElse {
            broken = true
            false
        }
    }

    private fun ensureFlowPrograms(): Boolean {
        if (mvProgram != 0 && warpProgram != 0 && smoothProgram != 0) return true
        return runCatching {
            val mv = link(VERTEX_SHADER, MV_FRAGMENT)
            val wp = link(VERTEX_SHADER, WARP_FRAGMENT)
            val sm = link(VERTEX_SHADER, SMOOTH_FRAGMENT)
            if (mv == 0 || wp == 0 || sm == 0) {
                if (mv != 0) GLES20.glDeleteProgram(mv)
                if (wp != 0) GLES20.glDeleteProgram(wp)
                if (sm != 0) GLES20.glDeleteProgram(sm)
                flowBroken = true
                flowNote = when {
                    mv == 0 && wp == 0 -> "link-both"
                    mv == 0 -> "link-mv"
                    wp == 0 -> "link-warp"
                    else -> "link-smooth"
                }
                FxMemcFeature.noteFlowFailure(flowNote)
                return@runCatching false
            }
            mvProgram = mv
            mvAPos = GLES20.glGetAttribLocation(mv, "aPos")
            mvAUv = GLES20.glGetAttribLocation(mv, "aUv")
            mvUPrev = GLES20.glGetUniformLocation(mv, "uPrev")
            mvUCur = GLES20.glGetUniformLocation(mv, "uCur")
            mvUTexel = GLES20.glGetUniformLocation(mv, "uTexel")
            mvUSearch = GLES20.glGetUniformLocation(mv, "uSearch")
            mvUBlock = GLES20.glGetUniformLocation(mv, "uBlock")

            warpProgram = wp
            wAPos = GLES20.glGetAttribLocation(wp, "aPos")
            wAUv = GLES20.glGetAttribLocation(wp, "aUv")
            wUPrev = GLES20.glGetUniformLocation(wp, "uPrev")
            wUCur = GLES20.glGetUniformLocation(wp, "uCur")
            wUMv = GLES20.glGetUniformLocation(wp, "uMv")
            wUTexel = GLES20.glGetUniformLocation(wp, "uTexel")
            wUSearch = GLES20.glGetUniformLocation(wp, "uSearch")
            wUAlpha = GLES20.glGetUniformLocation(wp, "uAlpha")

            smoothProgram = sm
            smAPos = GLES20.glGetAttribLocation(sm, "aPos")
            smAUv = GLES20.glGetAttribLocation(sm, "aUv")
            smUMv = GLES20.glGetUniformLocation(sm, "uMv")
            smUTexel = GLES20.glGetUniformLocation(sm, "uTexel")

            val ok = mvAPos >= 0 && mvAUv >= 0 && mvUPrev >= 0 && mvUCur >= 0 &&
                mvUTexel >= 0 && mvUSearch >= 0 && mvUBlock >= 0 && wAPos >= 0 && wAUv >= 0 &&
                wUPrev >= 0 && wUCur >= 0 && wUMv >= 0 && wUTexel >= 0 &&
                wUSearch >= 0 && wUAlpha >= 0 &&
                smAPos >= 0 && smAUv >= 0 && smUMv >= 0 && smUTexel >= 0
            if (!ok) {
                flowBroken = true
                flowNote = "uniform(a=" + mvAPos + "," + mvAUv + "," + mvUPrev + "," + mvUCur +
                    "," + mvUTexel + "," + mvUSearch + "," + mvUBlock + " b=" + wAPos + "," + wAUv +
                    "," + wUPrev + "," + wUCur + "," + wUMv + "," + wUTexel + "," + wUSearch + "," +
                    wUAlpha + " s=" + smAPos + "," + smAUv + "," + smUMv + "," + smUTexel + ")"
                FxMemcFeature.noteFlowFailure(flowNote)
            }
            ok
        }.getOrElse {
            flowBroken = true
            false
        }
    }

    private fun link(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compile(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        if (vs == 0 || fs == 0) {
            if (vs != 0) GLES20.glDeleteShader(vs)
            if (fs != 0) GLES20.glDeleteShader(fs)
            return 0
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs)
        GLES20.glAttachShader(p, fs)
        GLES20.glLinkProgram(p)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        val status = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            GLES20.glDeleteProgram(p)
            return 0
        }
        return p
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        if (s == 0) return 0
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] != GLES20.GL_TRUE) {
            GLES20.glDeleteShader(s)
            return 0
        }
        return s
    }

    /**
     * 帧差测量（2026-12-21）：把 prev/cur 在 8×8 个均匀采样点上比较亮度，均值/最大值写进
     * 1×1 FBO 后读回 4 字节。R = 均值×4（低帧差分辨更细），G = 原始均值，B = 最大单点差。
     * 只在小 FBO 上做，代价很小；返回 R/255（放大后的均值），失败返回 -1。
     */
    private fun measureFrameDiff(): Float {
        if (!ensureDiffProgram()) return -1f
        if (!ensureDiffTarget()) return -1f
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, diffFbo)
        GLES20.glViewport(0, 0, 1, 1)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glUseProgram(diffProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texPrev)
        GLES20.glUniform1i(diffUPrev, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texCur)
        GLES20.glUniform1i(diffUCur, 1)
        // aUv 可能被链接器优化掉（location = -1）——只绑 aPos，aUv 有效时才绑
        quad.position(0)
        GLES20.glVertexAttribPointer(diffAPos, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(diffAPos)
        if (diffAUv >= 0) {
            quad.position(2)
            GLES20.glVertexAttribPointer(diffAUv, 2, GLES20.GL_FLOAT, false, 16, quad)
            GLES20.glEnableVertexAttribArray(diffAUv)
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(diffAPos)
        if (diffAUv >= 0) GLES20.glDisableVertexAttribArray(diffAUv)
        GLES20.glUseProgram(0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        diffPixel.position(0)
        GLES20.glReadPixels(0, 0, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, diffPixel)
        val r = diffPixel.get(0).toInt() and 0xFF
        val b = diffPixel.get(2).toInt() and 0xFF
        lastMaxDiff = b / 255f
        val err = GLES20.glGetError()
        if (err != GLES20.GL_NO_ERROR) {
            diffNote = "gl:0x" + Integer.toHexString(err)
            return -1f
        }
        diffNote = ""
        return r / 255f
    }

    private fun ensureDiffProgram(): Boolean {
        if (diffProgram != 0) return true
        if (diffBroken) return false
        return runCatching {
            val p = link(VERTEX_SHADER, DIFF_FRAGMENT)
            if (p == 0) { diffBroken = true; diffNote = "link"; return@runCatching false }
            diffProgram = p
            diffAPos = GLES20.glGetAttribLocation(p, "aPos")
            diffAUv = GLES20.glGetAttribLocation(p, "aUv")
            diffUPrev = GLES20.glGetUniformLocation(p, "uPrev")
            diffUCur = GLES20.glGetUniformLocation(p, "uCur")
            // 2026-12-21：DIFF_FRAGMENT 用循环变量自己算 uv，不消费 vUv ⇒ 链接器会把 aUv 优化掉
            //   （location = -1）。aUv 是可选的，别把它算进 ok 判定，否则帧差闸整个失效。
            val ok = diffAPos >= 0 && diffUPrev >= 0 && diffUCur >= 0
            if (!ok) { diffBroken = true; diffNote = "uniform:" + diffAPos + "," + diffAUv + "," + diffUPrev + "," + diffUCur }
            ok
        }.getOrElse { diffBroken = true; false }
    }

    private fun ensureDiffTarget(): Boolean {
        if (diffFbo != 0 && diffTex != 0) return true
        return runCatching {
            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
            )
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val fbo = IntArray(1)
            GLES20.glGenFramebuffers(1, fbo, 0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, tex[0], 0,
            )
            val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                GLES20.glDeleteFramebuffers(1, fbo, 0)
                GLES20.glDeleteTextures(1, tex, 0)
                diffBroken = true
                diffNote = "fbo"
                return@runCatching false
            }
            diffTex = tex[0]
            diffFbo = fbo[0]
            true
        }.getOrElse { diffBroken = true; diffNote = "target"; false }
    }

    private fun ensureTargets(width: Int, height: Int): Boolean {
        if (texPrev != 0 && texCur != 0 && texW == width && texH == height) return true
        for (t in intArrayOf(texPrev, texCur)) {
            if (t != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(t), 0) }
        }
        texPrev = 0
        texCur = 0
        return runCatching {
            val ids = IntArray(2)
            GLES20.glGenTextures(2, ids, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            for (id in ids) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
                GLES20.glTexImage2D(
                    GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
                )
                GLES20.glTexParameteri(
                    GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR,
                )
                GLES20.glTexParameteri(
                    GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR,
                )
                GLES20.glTexParameteri(
                    GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE,
                )
                GLES20.glTexParameteri(
                    GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE,
                )
            }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            texPrev = ids[0]
            texCur = ids[1]
            texW = width
            texH = height
            primed = false
            true
        }.getOrElse {
            broken = true
            false
        }
    }

    /** 运动场纹理 + FBO（1/4 分辨率）；另有平滑后的 MV 目标（同尺寸）。 */
    private fun ensureMvTarget(width: Int, height: Int): Boolean {
        val w = (width / 4).coerceAtLeast(1)
        val h = (height / 4).coerceAtLeast(1)
        if (mvTex != 0 && mvFbo != 0 && mvSmoothTex != 0 && mvSmoothFbo != 0 && mvW == w && mvH == h) return true
        if (mvTex != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(mvTex), 0) }
        if (mvFbo != 0) runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(mvFbo), 0) }
        if (mvSmoothTex != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(mvSmoothTex), 0) }
        if (mvSmoothFbo != 0) runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(mvSmoothFbo), 0) }
        mvTex = 0
        mvFbo = 0
        mvSmoothTex = 0
        mvSmoothFbo = 0
        return runCatching {
            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
            )
            GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR,
            )
            GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR,
            )
            GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE,
            )
            GLES20.glTexParameteri(
                GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE,
            )
            val fbo = IntArray(1)
            GLES20.glGenFramebuffers(1, fbo, 0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, tex[0], 0,
            )
            val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                GLES20.glDeleteFramebuffers(1, fbo, 0)
                GLES20.glDeleteTextures(1, tex, 0)
                flowBroken = true
                return@runCatching false
            }
            mvTex = tex[0]
            mvFbo = fbo[0]
            mvW = w
            mvH = h
            // 平滑后的 MV 目标（同尺寸）
            val tex2 = IntArray(1)
            GLES20.glGenTextures(1, tex2, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex2[0])
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
            )
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val fbo2 = IntArray(1)
            GLES20.glGenFramebuffers(1, fbo2, 0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo2[0])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, tex2[0], 0,
            )
            val status2 = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            if (status2 != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                GLES20.glDeleteFramebuffers(1, fbo2, 0)
                GLES20.glDeleteTextures(1, tex2, 0)
                flowBroken = true
                return@runCatching false
            }
            mvSmoothTex = tex2[0]
            mvSmoothFbo = fbo2[0]
            true
        }.getOrElse {
            flowBroken = true
            false
        }
    }

    private companion object {

        /** `GLES20` 未导出；GLES 规范里 GL_VIEWPORT = 0x0BA2。 */
        const val GL_VIEWPORT = 0x0BA2

        /** 运动搜索半径（**全分辨率像素**，1/4 分辨率下即 ±2 采样点）。 */
        const val SEARCH_RADIUS = 8f

        /** 帧差均值放大倍数（R 通道编码）；阈值与分类在 [FxMemcPolicy.classifyFrameDiff]。 */
        const val DIFF_MEAN_SCALE = 4f

        /**
         * 帧差 shader：8×8 = 64 个均匀采样点，比较 prev/cur 的亮度差。
         * R = clamp(mean×4)，G = mean，B = max，A = 1。
         */
        const val DIFF_FRAGMENT = """
precision mediump float;
varying vec2 vUv;
uniform sampler2D uPrev;
uniform sampler2D uCur;
float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }
void main() {
    float sum = 0.0;
    float mx = 0.0;
    for (int j = 0; j < 8; j++) {
        for (int i = 0; i < 8; i++) {
            vec2 uv = (vec2(float(i), float(j)) + 0.5) / 8.0;
            float d = abs(luma(texture2D(uPrev, uv).rgb) - luma(texture2D(uCur, uv).rgb));
            sum += d;
            mx = max(mx, d);
        }
    }
    float mean = sum / 64.0;
    gl_FragColor = vec4(clamp(mean * 4.0, 0.0, 1.0), clamp(mean, 0.0, 1.0), clamp(mx, 0.0, 1.0), 1.0);
}
"""

        val QUAD = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f,
        )

        const val VERTEX_SHADER = """
attribute vec2 aPos;
attribute vec2 aUv;
varying vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        const val BLEND_FRAGMENT = """
precision mediump float;
varying vec2 vUv;
uniform sampler2D uTex;
uniform float uAlpha;
void main() {
    gl_FragColor = vec4(texture2D(uTex, vUv).rgb, uAlpha);
}
"""

        /**
         * 1/4 分辨率块匹配。
         *
         * 对每个输出像素（对应原图 4×4 区域）在 5×5 候选位移里找 prev/cur 的 SAD 最小者：
         * 候选位移步长 = `uSearch / 2`（全分辨率像素），覆盖 ±`uSearch`。
         *
         * 输出 `RG` = 运动向量编码（`v / (2*uSearch) + 0.5`），`B` = 置信度（SAD 越小越高）。
         * 编码进 8bit 纹理是有损的：`2*8px = 16px` 范围映射到 256 级 ⇒ 每级约 0.06px，
         * 对 ±8px 的搜索窗足够（误差远小于 1 像素）。
         */
        const val MV_FRAGMENT = """
precision mediump float;
varying vec2 vUv;
uniform sampler2D uPrev;
uniform sampler2D uCur;
uniform vec2 uTexel;
uniform float uSearch;
uniform float uBlock;

float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }

void main() {
    vec2 best = vec2(0.0);
    float bestSad = 1.0e9;
    vec2 bs = vec2(uBlock) * uTexel;
    for (int j = -2; j <= 2; j++) {
        for (int i = -2; i <= 2; i++) {
            vec2 delta = vec2(float(i), float(j)) * (uSearch * 0.5);
            vec2 step = delta * uTexel;
            // ★ 2026-12-21：5 点十字块 SAD（中心 + 上下左右各 1 个 MV 纹素 = 4 全分辨率像素），
            //   替代单像素 SAD —— 抗压缩噪声、减少孔径歧义。
            float sad = 0.0;
            sad += abs(luma(texture2D(uPrev, vUv + step).rgb) - luma(texture2D(uCur, vUv).rgb));
            sad += abs(luma(texture2D(uPrev, vUv + step + vec2(bs.x, 0.0)).rgb) - luma(texture2D(uCur, vUv + vec2(bs.x, 0.0)).rgb));
            sad += abs(luma(texture2D(uPrev, vUv + step - vec2(bs.x, 0.0)).rgb) - luma(texture2D(uCur, vUv - vec2(bs.x, 0.0)).rgb));
            sad += abs(luma(texture2D(uPrev, vUv + step + vec2(0.0, bs.y)).rgb) - luma(texture2D(uCur, vUv + vec2(0.0, bs.y)).rgb));
            sad += abs(luma(texture2D(uPrev, vUv + step - vec2(0.0, bs.y)).rgb) - luma(texture2D(uCur, vUv - vec2(0.0, bs.y)).rgb));
            sad *= 0.2;
            if (sad < bestSad) {
                bestSad = sad;
                best = delta;
            }
        }
    }
    float conf = clamp(1.0 - bestSad * 1.5, 0.0, 1.0);
    gl_FragColor = vec4(best / (2.0 * uSearch) + 0.5, conf, 1.0);
}
"""

        /**
         * 运动场平滑（2026-12-21）：3×3 置信度加权平均，把孤立错误 MV 拉回邻域主流方向。
         * 输入/输出均为 1/4 分辨率 RGBA：RG = MV 编码、B = 置信度。
         */
        const val SMOOTH_FRAGMENT = """
precision mediump float;
varying vec2 vUv;
uniform sampler2D uMv;
uniform vec2 uTexel;

void main() {
    vec2 sum = vec2(0.0);
    float wsum = 0.0;
    float confSum = 0.0;
    for (int j = -1; j <= 1; j++) {
        for (int i = -1; i <= 1; i++) {
            vec4 m = texture2D(uMv, vUv + vec2(float(i), float(j)) * uTexel);
            float w = 0.05 + m.b * m.b;
            sum += m.rg * w;
            wsum += w;
            confSum += m.b;
        }
    }
    gl_FragColor = vec4(sum / max(wsum, 0.0001), confSum / 9.0, 1.0);
}
"""

        /**
         * 全分辨率双向 warp。
         *
         * `uAlpha` = prev 的权重（与 blend 模式同义）。
         * 运动向量 `mv` 从 prev 指向 cur（内容从 prev 位置挪到 cur 位置）：
         * - 取 prev 在 `uv - mv*t`（t = 1 - alpha，向 cur 推进的时间）
         * - 取 cur 在 `uv + mv*(1-t)`
         * - 按 `t` 混合
         *
         * 置信度低（SAD 大，多半是遮挡/新物体）⇒ 收缩 warp 强度，退回直接采样，
         * 避免把错误运动向量放大成「画面撕裂」。
         */
        const val WARP_FRAGMENT = """
precision mediump float;
varying vec2 vUv;
uniform sampler2D uPrev;
uniform sampler2D uCur;
uniform sampler2D uMv;
uniform vec2 uTexel;
uniform float uSearch;
uniform float uAlpha;

void main() {
    vec4 m = texture2D(uMv, vUv);
    vec2 mv = (m.rg - 0.5) * (2.0 * uSearch) * uTexel;
    float conf = m.b;

    float t = 1.0 - uAlpha;
    vec3 p = texture2D(uPrev, vUv - mv * (t * conf)).rgb;
    vec3 c = texture2D(uCur, vUv + mv * ((1.0 - t) * conf)).rgb;
    gl_FragColor = vec4(mix(p, c, t), 1.0);
}
"""
    }
}
