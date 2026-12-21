package com.bilipnp.app.feature.video

import android.opengl.EGL14
import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * 超分 pass 的 GL 实现（**必须跑在宿主的 GL 渲染线程上**）。
 *
 * ## 两步走
 *
 * ```
 * ① 快照：把宿主已经画好的窗口帧缓冲复制到 texSrc（surface 尺寸）
 * ② 重建 + 锐化：Lanczos2 12 抽样重采样 → USM 局部对比增强 → 写回窗口
 *
 * 若目标分辨率 > 屏幕尺寸（4K 档）：
 *   ②a 先放大到中间 FBO（3840 长边），②b 再双线性降回窗口 = 超采样（SSAA）
 * 否则：
 *   ② 直接按屏幕尺寸画一趟（同尺寸重建 + 锐化，抵消宿主双线性的软化）
 * ```
 *
 * ## 为什么是同尺寸也要跑
 *
 * 宿主把 1080p 用 GL_LINEAR 拉到屏幕尺寸，边缘被抹软了。我们再用 Lanczos2
 * （比双线性陡得多的核）重新采样一次，加上 USM，边缘能重新变结实 —— 这是本机
 * 真实能拿到的收益，与「从 1080p 重建 4K」是两件事。
 *
 * ## 失败面
 *
 * shader 编译失败 / FBO 不完整 ⇒ [broken] = true，本 Surface 内不再尝试；
 * 绝不影响宿主出画（失败时窗口里还是宿主画好的原图）。
 */
internal class SrRenderer {

    private var program = 0
    private var aPos = -1
    private var aUv = -1
    private var uTex = -1
    private var uTexel = -1
    private var uSharpen = -1

    private var texSrc = 0
    private var srcW = 0
    private var srcH = 0

    private var midFbo = 0
    private var midTex = 0
    private var midW = 0
    private var midH = 0

    // ---- 源帧抓取（2026-12-21：超分挂点前移）--------------------------------
    private var capProgram = 0
    private var capAPos = -1
    private var capAUv = -1
    private var capUTex = -1
    private var srcFbo = 0
    private var captureBroken = false

    /** 每帧复用的缓冲（避免在渲染路径上分配数组）。 */
    private val dstBuf = IntArray(4)
    private val savedFbBuf = IntArray(1)
    private val savedVpBuf = IntArray(4)

    var broken = false
        private set

    /** 本 Surface 已处理的帧数（状态行用）。 */
    var frames = 0L
        private set

    var failReason: String = ""
        private set

    /** 本帧实际走的路径：`native` / `ssaa`。 */
    var lastPath: String = "none"
        private set

    private val quad: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD)
            position(0)
        }

    /**
     * ★ 2026-12-21：超分挂点前移 —— 在宿主 `drawFrame` 把解码帧双线性放大到窗口**之前**，
     * 把 `drawFrame(int texture, long ptsUS)` 的入参（GL_TEXTURE_EXTERNAL_OES）按源分辨率
     * （`mImageSize`）抓进 [texSrc]。之后 [draw] 用 `fromSource = true` 直接从源帧重采样到窗口，
     * 而不是对宿主放大后的成品做补救。
     *
     * 只在源帧与输出宽高比一致时使用（见 [draw] 的 aspect 检查）；OES 扩展不可用 / 抓取出错
     * 时 [captureBroken] = true，调用方退回原来的「窗口快照」路径。
     */
    fun captureOes(texId: Int, sw: Int, sh: Int): Boolean {
        if (broken || captureBroken) return false
        if (texId <= 0 || sw <= 0 || sh <= 0) return false
        if (!ensureCaptureProgram()) return false
        if (!ensureSrc(sw, sh)) return false
        if (srcFbo == 0) {
            val ids = IntArray(1)
            GLES20.glGenFramebuffers(1, ids, 0)
            srcFbo = ids[0]
        }
        runCatching { repeat(4) { if (GLES20.glGetError() == GLES20.GL_NO_ERROR) return@repeat } }
        // 复用缓冲：captureOes 与 draw 在同一条 GL 线程顺序调用，共用安全
        val savedFb = savedFbBuf
        val savedVp = savedVpBuf
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, savedFb, 0)
        GLES20.glGetIntegerv(GL_VIEWPORT, savedVp, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, srcFbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texSrc, 0,
        )
        if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, savedFb[0])
            captureBroken = true
            return false
        }
        GLES20.glViewport(0, 0, sw, sh)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glUseProgram(capProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniform1i(capUTex, 0)
        quad.position(0)
        GLES20.glVertexAttribPointer(capAPos, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(capAPos)
        quad.position(2)
        GLES20.glVertexAttribPointer(capAUv, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(capAUv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(capAPos)
        GLES20.glDisableVertexAttribArray(capAUv)
        GLES20.glUseProgram(0)
        GLES20.glBindTexture(TEXTURE_EXTERNAL_OES, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, savedFb[0])
        GLES20.glViewport(savedVp[0], savedVp[1], savedVp[2], savedVp[3])
        val err = GLES20.glGetError()
        if (err != GLES20.GL_NO_ERROR) {
            captureBroken = true
            return false
        }
        return true
    }

    /**
     * 跑一帧超分。
     *
     * @param surfaceW/surfaceH 窗口 Surface 尺寸（上屏分辨率）
     * @param target 中间缓冲尺寸（null = 同尺寸重建）
     * @param fromSource true = [texSrc] 里已经是 [captureOes] 抓到的源分辨率帧（不再从窗口快照）
     * @return true = 真的画了
     */
    /** 每帧耗时（ms，含 GPU）：每 [COST_WINDOW] 帧做一次 glFinish 同步测量。纯诊断用。 */
    var costMs = 0f
        private set
    private var costSumNs = 0L
    private var costCount = 0

    fun draw(
        surfaceWIn: Int,
        surfaceHIn: Int,
        target: IntArray?,
        fromSource: Boolean = false,
        destRect: android.graphics.Rect? = null,
    ): Boolean {
        val t0 = System.nanoTime()
        if (costCount == COST_WINDOW - 1) runCatching { GLES20.glFinish() }
        try {
            return drawInner(surfaceWIn, surfaceHIn, target, fromSource, destRect)
        } finally {
            if (costCount == COST_WINDOW - 1) runCatching { GLES20.glFinish() }
            val ns = System.nanoTime() - t0
            costSumNs += ns
            costCount++
            if (costCount >= COST_WINDOW) {
                costMs = (costSumNs.toDouble() / costCount / 1_000_000.0).toFloat()
                costSumNs = 0L
                costCount = 0
            }
        }
    }

    private fun drawInner(
        surfaceWIn: Int,
        surfaceHIn: Int,
        target: IntArray?,
        fromSource: Boolean,
        destRect: android.graphics.Rect?,
    ): Boolean {
        if (broken) { failReason = "broken"; return false }
        // ★ 真尺寸以 EGL 绘制缓冲为准：宿主 mSurfaceSize 报的是**窗口**尺寸
        //   （竖屏 1440x2910），而实际 GL 缓冲只有视频矩形那么大（1440x810）。
        //   绿色探针实测：整窗没变绿、只有视频条变绿 ⇒ 缓冲确实只有视频区。
        //   用错尺寸会让 copyTexSubImage2D 读到缓冲之外（未定义内容）。
        val eglSize = eglSurfaceSize()
        val surfaceW = if (eglSize[0] > 0) eglSize[0] else surfaceWIn
        val surfaceH = if (eglSize[1] > 0) eglSize[1] else surfaceHIn
        if (surfaceW <= 0 || surfaceH <= 0) { failReason = "size"; return false }
        if (!ensureProgram()) { failReason = "program"; return false }
        // 目标 viewport（GL 原点左下）：fromSource 时按宿主 mDisplayRect 只覆盖视频矩形
        // （竖屏 EGL 缓冲是整窗 1440x2910，视频只占顶部 1440x810）；拿不到 rect 就按宽高比居中适配。
        val dst = dstBuf
        if (fromSource) {
            if (texSrc == 0 || srcW <= 0 || srcH <= 0) { failReason = "nosrc"; return false }
            if (destRect != null && destRect.width() > 0 && destRect.height() > 0) {
                val l = destRect.left.coerceIn(0, surfaceW)
                val r = destRect.right.coerceIn(l, surfaceW)
                val t = destRect.top.coerceIn(0, surfaceH)
                val b = destRect.bottom.coerceIn(t, surfaceH)
                dst[0] = l
                dst[1] = surfaceH - b
                dst[2] = (r - l).coerceAtLeast(1)
                dst[3] = (b - t).coerceAtLeast(1)
            } else {
                val sa = srcW.toFloat() / srcH.toFloat()
                val da = surfaceW.toFloat() / surfaceH.toFloat()
                var dw = surfaceW
                var dh = surfaceH
                if (sa > da) dh = (surfaceW / sa).toInt().coerceAtLeast(1) else dw = (surfaceH * sa).toInt().coerceAtLeast(1)
                dst[0] = (surfaceW - dw) / 2
                dst[1] = (surfaceH - dh) / 2
                dst[2] = dw
                dst[3] = dh
            }
        } else {
            dst[0] = 0
            dst[1] = 0
            dst[2] = surfaceW
            dst[3] = surfaceH
            if (!ensureSrc(surfaceW, surfaceH)) { failReason = "src"; return false }
        }
        val srcTexW = if (fromSource) srcW else surfaceW
        val srcTexH = if (fromSource) srcH else surfaceH

        // 排空宿主残留错误，避免误判
        runCatching { repeat(4) { if (GLES20.glGetError() == GLES20.GL_NO_ERROR) return@repeat } }

        // 每帧复用的状态缓冲（原来每帧 new 两个数组）
        val savedFb = savedFbBuf
        val savedVp = savedVpBuf
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, savedFb, 0)
        GLES20.glGetIntegerv(GL_VIEWPORT, savedVp, 0)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)

        // ① 快照（必须在绘制之前，否则会读到自己的输出）；fromSource 时 texSrc 已是源帧
        if (!fromSource) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, surfaceW, surfaceH)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texSrc)
            GLES20.glCopyTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, 0, 0, surfaceW, surfaceH)
        }

        var ok = true
        if (target != null && target[0] > surfaceW && target[1] > surfaceH) {
            // ②a 放大到中间 FBO
            if (ensureMid(target[0], target[1])) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, midFbo)
                GLES20.glViewport(0, 0, midW, midH)
                drawQuad(texSrc, srcTexW, srcTexH)
                // ②b 降回窗口（只覆盖视频矩形 dst）
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glViewport(dst[0], dst[1], dst[2], dst[3])
                drawQuad(midTex, midW, midH)
                lastPath = if (fromSource) "src-ssaa" else "ssaa"
            } else {
                // 中间缓冲建不起来 ⇒ 退回同尺寸重建，不整条功能下线
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glViewport(dst[0], dst[1], dst[2], dst[3])
                drawQuad(texSrc, srcTexW, srcTexH)
                lastPath = if (fromSource) "src-native" else "native"
            }
        } else {
            // ② 同尺寸重建 + 锐化
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(dst[0], dst[1], dst[2], dst[3])
            drawQuad(texSrc, srcTexW, srcTexH)
            lastPath = if (fromSource) "src-native" else "native"
        }

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, savedFb[0])
        GLES20.glViewport(savedVp[0], savedVp[1], savedVp[2], savedVp[3])

        val err = GLES20.glGetError()
        if (err != GLES20.GL_NO_ERROR) {
            FxSrFeature.noteGlError(err)
            failReason = "gl=0x" + Integer.toHexString(err)
            release()
            return false
        }
        frames++
        failReason = ""
        return ok
    }

    fun diag(): String =
        // ★ 2026-12-21：字段名不能写 "path=" —— Logger.ID_FIELD 会把 `path=...` 当标识字段整条脱敏，
        //   diag 在 logcat 里只剩 <redacted len=.. sha=..>，看不到到底走的是 src-native 还是回退路径。
        "srFail=" + failReason.ifEmpty { "none" } + " via=" + lastPath +
            " src=" + srcW + "x" + srcH +
            // ★ 不能写 "mid="：Logger 的 ID_FIELD 正则把 mid= 当作「用户 mid」整条脱敏，
            //   实测 diag 全变成 <redacted len=117 sha=...>，什么问题都看不出来。
            (if (midW > 0) " buf=" + midW + "x" + midH else "") +
            " cost=" + ((costMs * 10).toInt() / 10f) + "ms"

    fun release() {
        if (program != 0) { runCatching { GLES20.glDeleteProgram(program) }; program = 0 }
        if (capProgram != 0) { runCatching { GLES20.glDeleteProgram(capProgram) }; capProgram = 0 }
        for (t in intArrayOf(texSrc, midTex)) {
            if (t != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(t), 0) }
        }
        if (midFbo != 0) runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(midFbo), 0) }
        if (srcFbo != 0) runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(srcFbo), 0) }
        texSrc = 0
        midTex = 0
        midFbo = 0
        srcFbo = 0
        srcW = 0
        srcH = 0
        midW = 0
        midH = 0
    }

    // ---- 内部 ----------------------------------------------------------------

    /** 当前 EGL 绘制缓冲的真实像素尺寸（0,0 = 查不到）。 */
    private fun eglSurfaceSize(): IntArray {
        val dpy = EGL14.eglGetCurrentDisplay()
        val surf = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        if (dpy == EGL14.EGL_NO_DISPLAY || surf == EGL14.EGL_NO_SURFACE) return intArrayOf(0, 0)
        val v = IntArray(1)
        val w = if (EGL14.eglQuerySurface(dpy, surf, EGL14.EGL_WIDTH, v, 0)) v[0] else 0
        val h = if (EGL14.eglQuerySurface(dpy, surf, EGL14.EGL_HEIGHT, v, 0)) v[0] else 0
        return intArrayOf(w, h)
    }

    private fun drawQuad(tex: Int, texW: Int, texH: Int) {
        GLES20.glUseProgram(program)
        GLES20.glUniform1i(uTex, 0)
        GLES20.glUniform2f(uTexel, 1f / texW, 1f / texH)
        GLES20.glUniform1f(uSharpen, SrPolicy.SHARPEN)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        quad.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aPos)
        quad.position(2)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aUv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aUv)
        GLES20.glUseProgram(0)
    }

    private fun ensureProgram(): Boolean {
        if (program != 0) return true
        return runCatching {
            val p = link(VERTEX_SHADER, FRAGMENT_SHADER)
            if (p == 0) { broken = true; return@runCatching false }
            program = p
            aPos = GLES20.glGetAttribLocation(p, "aPos")
            aUv = GLES20.glGetAttribLocation(p, "aUv")
            uTex = GLES20.glGetUniformLocation(p, "uTex")
            uTexel = GLES20.glGetUniformLocation(p, "uTexel")
            uSharpen = GLES20.glGetUniformLocation(p, "uSharpen")
            val ok = aPos >= 0 && aUv >= 0 && uTex >= 0 && uTexel >= 0 && uSharpen >= 0
            if (!ok) broken = true
            ok
        }.getOrElse {
            broken = true
            false
        }
    }

    private fun ensureCaptureProgram(): Boolean {
        if (capProgram != 0) return true
        if (captureBroken) return false
        return runCatching {
            val p = link(VERTEX_SHADER, CAPTURE_FRAGMENT)
            if (p == 0) { captureBroken = true; return@runCatching false }
            capProgram = p
            capAPos = GLES20.glGetAttribLocation(p, "aPos")
            capAUv = GLES20.glGetAttribLocation(p, "aUv")
            capUTex = GLES20.glGetUniformLocation(p, "uTex")
            val ok = capAPos >= 0 && capAUv >= 0 && capUTex >= 0
            if (!ok) captureBroken = true
            ok
        }.getOrElse { captureBroken = true; false }
    }

    private fun ensureSrc(w: Int, h: Int): Boolean {
        if (texSrc != 0 && srcW == w && srcH == h) return true
        for (t in intArrayOf(texSrc)) {
            if (t != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(t), 0) }
        }
        texSrc = 0
        return runCatching {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
            )
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            texSrc = ids[0]
            srcW = w
            srcH = h
            true
        }.getOrElse {
            broken = true
            false
        }
    }

    private fun ensureMid(w: Int, h: Int): Boolean {
        if (midFbo != 0 && midW == w && midH == h) return true
        if (midTex != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(midTex), 0) }
        if (midFbo != 0) runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(midFbo), 0) }
        midTex = 0
        midFbo = 0
        return runCatching {
            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
            )
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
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
                return@runCatching false
            }
            midTex = tex[0]
            midFbo = fbo[0]
            midW = w
            midH = h
            true
        }.getOrElse { false }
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

    private companion object {
        const val GL_VIEWPORT = 0x0BA2

        /** 帧耗时统计窗口（帧）。 */
        const val COST_WINDOW = 120

        /** GL_TEXTURE_EXTERNAL_OES（宿主 drawFrame 的入参纹理目标，见 IJKPlayerExternalRender.onSurfaceCreate）。 */
        const val TEXTURE_EXTERNAL_OES = 0x8D65

        /** 源帧抓取：把 OES 外部纹理按源分辨率读进 texSrc（GLES2 扩展，失败则退回窗口快照路径）。 */
        const val CAPTURE_FRAGMENT = """
#extension GL_OES_EGL_image_external : require
precision highp float;
varying vec2 vUv;
uniform samplerExternalOES uTex;
void main() {
    // ★ 2026-12-21：OES 纹理首行在顶部（SurfaceTexture 约定），直接按 vUv 抓进 FBO 会上下颠倒
    //   （真机实测：画面倒着）。抓取时翻转 Y，让 texSrc 与普通 GL 纹理朝向一致。
    gl_FragColor = vec4(texture2D(uTex, vec2(vUv.x, 1.0 - vUv.y)).rgb, 1.0);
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

        /**
         * Lanczos2 12 抽样 + USM。
         *
         * 抽样位置与宿主 `BiliEnhanceFilter` 同构（3×4 邻域），但**锐化用固定增益**
         * 而不是自适应方差 —— 自适应版在低对比区域会把噪声放大，播放器场景宁可稳一点。
         */
        const val FRAGMENT_SHADER = """
precision highp float;
varying vec2 vUv;
uniform sampler2D uTex;
uniform vec2 uTexel;
uniform float uSharpen;

float lanczos2(float x) {
    x = abs(x);
    if (x >= 2.0) return 0.0;
    float px = 3.14159265 * x;
    float a = sin(px) / px;
    float b = sin(px * 0.5) / (px * 0.5);
    return a * b;
}

void main() {
    vec2 t = uTexel;
    vec3 c = texture2D(uTex, vUv).rgb;

    // 12 抽样：3 行 × 4 列（偏移量按 texel 计）
    vec2 offs[12];
    offs[0]  = vec2(-1.0, -1.0);
    offs[1]  = vec2( 0.0, -1.0);
    offs[2]  = vec2( 1.0, -1.0);
    offs[3]  = vec2( 2.0, -1.0);
    offs[4]  = vec2(-1.0,  0.0);
    offs[5]  = vec2( 0.0,  0.0);
    offs[6]  = vec2( 1.0,  0.0);
    offs[7]  = vec2( 2.0,  0.0);
    offs[8]  = vec2(-1.0,  1.0);
    offs[9]  = vec2( 0.0,  1.0);
    offs[10] = vec2( 1.0,  1.0);
    offs[11] = vec2( 2.0,  1.0);

    vec3 sum = vec3(0.0);
    float wsum = 0.0;
    // 同时统计 12 个抽样点的局部极值，用于抗振铃与 RCAS 限幅
    vec3 mn = c;
    vec3 mx = c;
    for (int i = 0; i < 12; i++) {
        // ★ 2026-12-21：保留 Lanczos2 的负瓣（原来 `if (w < 0.0) w = 0.0` 把它砍成了纯正权重核，
        //   等于放弃 Lanczos 的锐度，只剩模糊）。负瓣是 Lanczos 重建边缘的本质。
        vec3 s = texture2D(uTex, vUv + offs[i] * t).rgb;
        float w = lanczos2(offs[i].x) * lanczos2(offs[i].y);
        sum += s * w;
        wsum += w;
        mn = min(mn, s);
        mx = max(mx, s);
    }
    vec3 recon = wsum > 0.0001 ? sum / wsum : c;

    // ★ 2026-12-21 抗振铃：Lanczos 的负瓣在高对比边缘会产生过冲（白边/黑边），
    //   把重建结果夹回 12 抽样点的局部极值范围（mpv 的 anti-ringing clamp 同一思路）。
    recon = clamp(recon, mn, mx);

    // 3×3 box 作为 unsharp 的低通
    vec3 blur = c * 4.0;
    blur += texture2D(uTex, vUv + vec2(-t.x, 0.0)).rgb;
    blur += texture2D(uTex, vUv + vec2( t.x, 0.0)).rgb;
    blur += texture2D(uTex, vUv + vec2(0.0, -t.y)).rgb;
    blur += texture2D(uTex, vUv + vec2(0.0,  t.y)).rgb;
    blur /= 8.0;

    // ★ 2026-12-21：自适应 USM —— 细节幅度低于 coring 阈值（约 3/255）的当噪声不放大。
    vec3 detail = recon - blur;
    vec3 ad = abs(detail);
    vec3 gate = clamp((ad - 0.012) / max(ad, 1e-5), 0.0, 1.0);
    vec3 boost = detail * gate * uSharpen;
    // ★ 2026-12-21 RCAS 风格限幅：锐化结果限制在局部极值 ±4% 范围内（允许一点点过冲保持脆度），
    //   替代原来固定的 ±0.08 —— 平坦区不会因为固定上限被推爆，高对比边缘也不会出白边。
    vec3 lo = mn - 0.04 * (mx - mn);
    vec3 hi = mx + 0.04 * (mx - mn);
    vec3 sharp = clamp(recon + boost, lo, hi);
    gl_FragColor = vec4(clamp(sharp, 0.0, 1.0), 1.0);
}
"""
    }
}
