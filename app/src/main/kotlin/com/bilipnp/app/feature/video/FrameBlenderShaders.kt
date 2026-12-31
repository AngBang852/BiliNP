package com.bilipnp.app.feature.video

/**
 * FrameBlender 的 GLSL 着色器源码 + GL 常量（2026-12-31 拆分：从 FrameBlender 的 private companion object 搬出）。
 *
 * 纯数据、无逻辑：改 shader / 调搜索半径只动这个文件；FrameBlender 只管编排（快照 → 中间帧 → 真帧）。
 * 声明与注释原样搬自 FrameBlender 的 companion object（拆分前 1000..1248 行）。
 */
internal object FrameBlenderShaders {

        /** `GLES20` 未导出；GLES 规范里 GL_VIEWPORT = 0x0BA2。 */
        const val GL_VIEWPORT = 0x0BA2

        /**
         * 运动搜索总范围（**全分辨率像素**）。2026-12-21 两级金字塔：
         * 粗搜索 1/8 分辨率 ±[COARSE_RADIUS]（步长 [COARSE_STEP]）→ 精修 1/4 分辨率在粗 MV 基础上
         * 再搜 ±8px（步长 4px），总范围 ±32px。warp 用同一范围解码（64px / 255 级 ≈ 0.25px 精度，
         * 平滑 pass 会再平均掉量化噪声）。
         */
        const val SEARCH_RADIUS = 32f

        /** 粗搜索范围（全分辨率像素），步长 = COARSE_RADIUS/2 = 12px。 */
        const val COARSE_RADIUS = 24f

        /** 粗搜索块 SAD 的采样间距（全分辨率像素）。 */
        const val COARSE_BLOCK = 8f

        /** 帧差均值放大倍数（R 通道编码）；阈值与分类在 [FxMemcPolicy.classifyFrameDiff]。 */
        const val DIFF_MEAN_SCALE = 4f

        /** 帧耗时统计窗口（帧）。 */
        const val COST_WINDOW = 120

        /** GL_RGBA16F / GL_HALF_FLOAT（GLES3；`GLES20` 未导出这两个枚举）。 */
        const val GL_RGBA16F = 0x881A
        const val GL_HALF_FLOAT = 0x140B

        /** 时域 EMA 权重（与上一帧平滑 MV 混合的比例）。 */
        const val TEMPORAL_WEIGHT = 0.35f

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
         * 精修 pass（1/4 分辨率，2026-12-21 两级金字塔）：以粗搜索 MV（uCoarse，RG 编码）为基准，
         * 在 ±8px 内以 4px 步长做 5×5 候选 + 5 点十字块 SAD；输出总位移（基准 + 局部），
         * 按总范围 [SEARCH_RADIUS]=32 编码（64px / 255 级 ≈ 0.25px，平滑 pass 会再平均掉量化噪声）。
         */
        const val MV_FRAGMENT = """
precision mediump float;
varying vec2 vUv;
uniform sampler2D uPrev;
uniform sampler2D uCur;
uniform sampler2D uCoarse;
uniform vec2 uTexel;
uniform float uSearch;
uniform float uBlock;

float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }

void main() {
    // 粗 MV：coarse 用 uSearch=COARSE_RADIUS(24) 编码 ⇒ 像素位移 = (rg - 0.5) * 2 * 24
    vec2 base = (texture2D(uCoarse, vUv).rg - 0.5) * 48.0;
    vec2 best = base;
    float bestSad = 1.0e9;
    vec2 bs = vec2(uBlock) * uTexel;
    for (int j = -2; j <= 2; j++) {
        for (int i = -2; i <= 2; i++) {
            vec2 delta = base + vec2(float(i), float(j)) * 4.0;
            vec2 step = delta * uTexel;
            // 5 点十字块 SAD（中心 + 上下左右各 1 个 MV 纹素 = 4 全分辨率像素）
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
         * 粗搜索 pass（1/8 分辨率）：5×5 候选、步长 uSearch/2（=12px）、范围 ±uSearch（=24px），
         * 5 点十字块 SAD（uBlock=8px）。输出 RG 按 uSearch 编码、B 置信度。
         */
        const val COARSE_FRAGMENT = """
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
uniform sampler2D uPrevMv;
uniform vec2 uTexel;
uniform float uTemporal;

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
    vec2 spatial = sum / max(wsum, 0.0001);
    float conf = confSum / 9.0;
    // 时域 EMA：和上一帧的平滑结果混合，压制逐帧跳动的错误 MV（uTemporal=0 时等价于纯空域平滑）
    vec2 prev = texture2D(uPrevMv, vUv).rg;
    gl_FragColor = vec4(mix(spatial, prev, uTemporal), conf, 1.0);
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
    vec3 cur = texture2D(uCur, vUv).rgb;

    float t = 1.0 - uAlpha;
    vec3 p = texture2D(uPrev, vUv - mv * (t * conf)).rgb;
    vec3 c = texture2D(uCur, vUv + mv * ((1.0 - t) * conf)).rgb;
    vec3 warped = mix(p, c, t);

    // ★ 2026-12-22 遮挡处理（前后向一致性）：把 prev/cur 各自按 MV 采样到的颜色相比，
    //   一致 ⇒ 两边看到的是同一个运动物体，放心用 warp 结果；
    //   不一致 ⇒ 多半有一侧被遮挡（采样落到了背景），按不一致程度向「当前真实帧」回退，
    //   压掉快速运动/前景越过背景时的边缘拖影与鬼影。conf=0 时保持原行为（纯混合）。
    float diff = abs(p.r - c.r) + abs(p.g - c.g) + abs(p.b - c.b);
    float agree = clamp(1.0 - diff * 1.4, 0.0, 1.0);
    float occluded = (1.0 - agree) * conf * 0.6;
    gl_FragColor = vec4(mix(warped, cur, occluded), 1.0);
}
"""
}
