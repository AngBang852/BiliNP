/* Xmark LensFX 原始实现，未修改 */
window.LensFX = (function(){
        const canvas = document.getElementById('lens-canvas');
        if (!canvas) return { refresh(){}, setWallpaper(){} };
        let gl = canvas.getContext('webgl', { premultipliedAlpha:false, alpha:false })
              || canvas.getContext('experimental-webgl');
        if (!gl) {
            // WebGL unavailable → fall back to static bg-layer
            canvas.style.display = 'none';
            document.getElementById('bg-layer').style.zIndex = '-1';
            return { refresh(){}, setWallpaper(){} };
        }

        const MAXR = 24;  // max glass rects per frame

        const VS = `
            attribute vec2 aPos;
            void main(){ gl_Position = vec4(aPos, 0.0, 1.0); }
        `;
        const FS = `
            precision highp float;
            uniform sampler2D uBg;
            uniform vec2  uRes;
            uniform vec2  uTexScale;
            uniform vec2  uTexOffset;
            uniform int   uCount;
            uniform vec4  uRects[${MAXR}];   // x,y,w,h  (physical px, top-left origin)
            uniform float uRadii[${MAXR}];
            uniform float uStrength;
            uniform float uEdge;             // edge band width (px)
            uniform float uRimW;             // rim highlight width (px)
            uniform float uRimBright;        // rim highlight brightness 0-1
            uniform float uTint;             // glass centre tint 0-1

            float sdRound(vec2 p, vec2 b, float r){
                vec2 q = abs(p) - b + r;
                return min(max(q.x,q.y),0.0) + length(max(q,0.0)) - r;
            }

            void main(){
                // top-left origin frag coords
                vec2 frag = vec2(gl_FragCoord.x, uRes.y - gl_FragCoord.y);
                vec2 sampleFrag = frag;
                float rim = 0.0;
                float tint = 0.0;

                for (int i=0; i<${MAXR}; i++){
                    if (i >= uCount) break;
                    vec4 R = uRects[i];
                    vec2 c = R.xy + R.zw*0.5;
                    vec2 hf = R.zw*0.5;
                    vec2 lp = frag - c;
                    float sd = sdRound(lp, hf, uRadii[i]);
                    if (sd < 0.0){
                        float edgeDist = -sd;                       // 0 at border → grows inward
                        float band = 1.0 - smoothstep(0.0, uEdge, edgeDist);
                        // SDF gradient (points outward) via finite diff
                        float e = 1.5;
                        float gx = sdRound(lp+vec2(e,0.0),hf,uRadii[i]) - sdRound(lp-vec2(e,0.0),hf,uRadii[i]);
                        float gy = sdRound(lp+vec2(0.0,e),hf,uRadii[i]) - sdRound(lp-vec2(0.0,e),hf,uRadii[i]);
                        vec2 grad = normalize(vec2(gx,gy)+vec2(1e-5));
                        // sample OUTWARD near edges → refracts surrounding bg inward (liquid-glass look)
                        sampleFrag = frag + grad * band * band * uStrength;
                        // edge specular highlight
                        rim = (1.0 - smoothstep(0.0, uRimW, edgeDist)) * uRimBright;
                        tint = uTint;
                    }
                }

                vec2 uv = (sampleFrag / uRes) * uTexScale + uTexOffset;
                uv = clamp(uv, 0.0, 1.0);
                vec3 col = texture2D(uBg, uv).rgb;
                col = mix(col, vec3(1.0), tint);
                col += rim;
                gl_FragColor = vec4(col, 1.0);
            }
        `;

        function compile(type, src){
            const sh = gl.createShader(type);
            gl.shaderSource(sh, src); gl.compileShader(sh);
            if (!gl.getShaderParameter(sh, gl.COMPILE_STATUS))
                console.warn('shader err', gl.getShaderInfoLog(sh));
            return sh;
        }
        const prog = gl.createProgram();
        gl.attachShader(prog, compile(gl.VERTEX_SHADER, VS));
        gl.attachShader(prog, compile(gl.FRAGMENT_SHADER, FS));
        gl.linkProgram(prog);
        gl.useProgram(prog);

        // full-screen quad
        const buf = gl.createBuffer();
        gl.bindBuffer(gl.ARRAY_BUFFER, buf);
        gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1,-1, 1,-1, -1,1, 1,1]), gl.STATIC_DRAW);
        const aPos = gl.getAttribLocation(prog, 'aPos');
        gl.enableVertexAttribArray(aPos);
        gl.vertexAttribPointer(aPos, 2, gl.FLOAT, false, 0, 0);

        const U = {
            bg:        gl.getUniformLocation(prog,'uBg'),
            res:       gl.getUniformLocation(prog,'uRes'),
            texScale:  gl.getUniformLocation(prog,'uTexScale'),
            texOffset: gl.getUniformLocation(prog,'uTexOffset'),
            count:     gl.getUniformLocation(prog,'uCount'),
            rects:     gl.getUniformLocation(prog,'uRects'),
            radii:     gl.getUniformLocation(prog,'uRadii'),
            strength:  gl.getUniformLocation(prog,'uStrength'),
            edge:      gl.getUniformLocation(prog,'uEdge'),
            rimW:      gl.getUniformLocation(prog,'uRimW'),
            rimBright: gl.getUniformLocation(prog,'uRimBright'),
            tint_u:    gl.getUniformLocation(prog,'uTint'),
        };

        // texture
        const tex = gl.createTexture();
        gl.bindTexture(gl.TEXTURE_2D, tex);
        // 1x1 placeholder until wallpaper loads
        gl.texImage2D(gl.TEXTURE_2D,0,gl.RGBA,1,1,0,gl.RGBA,gl.UNSIGNED_BYTE,new Uint8Array([238,234,240,255]));
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
        gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);

        let imgW = 1, imgH = 1, hasImg = false;
        // tuning knobs (adjustable):
        const DEFAULTS = { strength:26, edge:34, rimW:4, rimB:15, tint:0 };
        let lensConfig = Object.assign({}, DEFAULTS);

        function setWallpaper(url){
            if (!url){ hasImg = false; render(); return; }
            const im = new Image();
            im.crossOrigin = 'anonymous';
            im.onload = function(){
                imgW = im.naturalWidth; imgH = im.naturalHeight;
                gl.bindTexture(gl.TEXTURE_2D, tex);
                try {
                    gl.texImage2D(gl.TEXTURE_2D,0,gl.RGBA,gl.RGBA,gl.UNSIGNED_BYTE,im);
                    hasImg = true;
                } catch(e){ hasImg = false; }
                render();
            };
            im.onerror = function(){ hasImg = false; render(); };
            im.src = url;
        }

        function resize(){
            const dpr = Math.min(window.devicePixelRatio || 1, 2.5);
            const w = Math.floor(window.innerWidth * dpr);
            const h = Math.floor(window.innerHeight * dpr);
            if (canvas.width !== w || canvas.height !== h){
                canvas.width = w; canvas.height = h;
                canvas.style.width = window.innerWidth + 'px';
                canvas.style.height = window.innerHeight + 'px';
            }
        }

        function collectRects(){
            const dpr = Math.min(window.devicePixelRatio || 1, 2.5);
            const out = [];
            const active = document.querySelector('.page.active');
            const els = [];
            if (active) active.querySelectorAll('.card, .st-main, .st-mini').forEach(e=>els.push(e));
            const dock = document.querySelector('.floating-dock');
            if (dock) els.push(dock);
            const vh = window.innerHeight;
            for (const el of els){
                const r = el.getBoundingClientRect();
                if (r.width < 2 || r.height < 2) continue;
                if (r.bottom < -40 || r.top > vh + 40) continue;
                let rad = parseFloat(getComputedStyle(el).borderTopLeftRadius) || 0;
                rad = Math.min(rad, Math.min(r.width, r.height)/2);
                out.push([r.left*dpr, r.top*dpr, r.width*dpr, r.height*dpr, rad*dpr]);
                if (out.length >= MAXR) break;
            }
            return out;
        }

        function render(){
            resize();
            const W = canvas.width, H = canvas.height;
            gl.viewport(0,0,W,H);
            gl.useProgram(prog);

            // cover-fit
            let ts=[1,1], to=[0,0];
            if (hasImg){
                const s = Math.max(W/imgW, H/imgH);
                const dw = imgW*s, dh = imgH*s;
                const ox = (W-dw)/2, oy=(H-dh)/2;
                ts = [ W/dw, H/dh ];
                to = [ -ox/dw, -oy/dh ];
            }

            const rects = collectRects();
            const flat = new Float32Array(MAXR*4);
            const radii = new Float32Array(MAXR);
            for (let i=0;i<rects.length;i++){
                flat[i*4]   = rects[i][0];
                flat[i*4+1] = rects[i][1];
                flat[i*4+2] = rects[i][2];
                flat[i*4+3] = rects[i][3];
                radii[i]    = rects[i][4];
            }

            gl.activeTexture(gl.TEXTURE0);
            gl.bindTexture(gl.TEXTURE_2D, tex);
            gl.uniform1i(U.bg, 0);
            gl.uniform2f(U.res, W, H);
            gl.uniform2f(U.texScale, ts[0], ts[1]);
            gl.uniform2f(U.texOffset, to[0], to[1]);
            gl.uniform1i(U.count, rects.length);
            gl.uniform4fv(U.rects, flat);
            gl.uniform1fv(U.radii, radii);
            const _dpr = Math.min(window.devicePixelRatio||1,2.5);
            const _c   = lensConfig;
            gl.uniform1f(U.strength,  (_c.strength!==undefined?_c.strength:26) * _dpr);
            gl.uniform1f(U.edge,      (_c.edge    !==undefined?_c.edge    :34) * _dpr);
            gl.uniform1f(U.rimW,      (_c.rimW    !==undefined?_c.rimW    : 4) * _dpr);
            gl.uniform1f(U.rimBright, (_c.rimB    !==undefined?_c.rimB    :15) * 0.01);
            gl.uniform1f(U.tint_u,    (_c.tint    !==undefined?_c.tint    : 0) * 0.01);

            gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
        }

        // render scheduler: 活动期间持续重绘(跟手不脱离)，静止后自动停(省电)
        let rafId = null, until = 0;
        function pump(){
            render();
            if (performance.now() < until) rafId = requestAnimationFrame(pump);
            else rafId = null;
        }
        function kick(ms){
            until = Math.max(until, performance.now() + (ms||500));
            if (!rafId) rafId = requestAnimationFrame(pump);
        }

        // triggers: 滚动/触摸惯性 + CSS过渡动画 + 尺寸/可见性
        ['scroll','touchstart','touchmove','touchend','wheel'].forEach(ev=>
            window.addEventListener(ev, ()=>kick(500), { passive:true, capture:true }));
        window.addEventListener('resize', ()=>kick(500));
        window.addEventListener('transitionrun', ()=>kick(700), true);
        window.addEventListener('animationstart', ()=>kick(900), true);
        document.addEventListener('visibilitychange', ()=>{ if(document.visibilityState==='visible') kick(200); });

        function setParams(cfg){
            lensConfig = Object.assign({}, DEFAULTS, cfg);
            render();
        }
        return {
            refresh(dur){ kick(dur||650); },
            setWallpaper,
            render,
            setParams
        };
    })();