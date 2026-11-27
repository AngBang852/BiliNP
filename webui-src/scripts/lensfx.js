/* ==========================================================================
   lensfx.js — 液态玻璃的真实实现（Xmark LensFX 原版 WebGL 着色器）
   来源：vendor/lensfx.js（上游原样）。本文件只做了三处必要适配，着色器一字未改：

   ① 卡片选择器：上游用 `.floating-dock`，本项目底栏类名是 `.dock`；
   ② 回退标记：WebGL 不可用时除了隐藏画布，还在 <html> 上打 `no-webgl`，
      让 CSS 用近似方案兜底（否则五个滑杆会完全没反应）；
   ③ 对外接口多暴露一个 `active`，供 app.js 判断走 WebGL 还是 CSS 兜底。

   为什么必须用它：五个光学参数在原版里是**逐像素的采样偏移与边缘渐变**
   （见下方 FS 的 uStrength / uEdge / uRimW / uRimBright / uTint），
   CSS 的 box-shadow 表达不了折射，只能做出"像"，做不出"是"。
   ========================================================================== */

window.LensFX = (function () {
  'use strict';

  const canvas = document.getElementById('lens-canvas');
  if (window.__bilinpBoundedGpu === true) return boundedGpu(canvas);
  if (!canvas) return { refresh() {}, setWallpaper() {}, setParams() {}, active: false };

  // Opt-in Android host only. The original module-app renderer below is deliberately unchanged.
  function boundedGpu(surface) {
    const root = document.documentElement, layer = document.getElementById('bg-layer');
    const LIMIT = 400000, SIDE = 960;
    let gl, ready = false, closed = false, texReady = false, lastBlur = 0, renderer = 'unavailable';
    let programs = [], shaders = [], textures = [], buffer = null, image = null, source = '', generation = 0;
    let pending = 0, busyImage = false, observer, resizeObserver, css, pool = [], activePage, seek = true;
    let iw = 1, ih = 1, factor = 1, maxTexture = SIDE, lastWidth = 0, lastHeight = 0;
    const params = { strength: 26, edge: 34, rimW: 4, rimB: 15, tint: 0 };
    const subscriptions = [];
    const clamp = (v, lo, hi) => Math.max(lo, Math.min(hi, v));
    const num = (v, d) => Number.isFinite(parseFloat(v)) ? parseFloat(v) : d;
    const api = {
      get active() { return ready && !closed; }, refresh: ask, render: ask, setWallpaper, setParams, dispose,
      diagnostics() { return { active: ready && !closed, renderer, width: lastWidth, height: lastHeight,
        textureReady: texReady, blur: texReady && ready && !closed ? lastBlur : 0 }; }
    };
    function sub(t, event, fn, opt) { t.addEventListener(event, fn, opt); subscriptions.push([t, event, fn, opt]); }
    function retire() {
      if (closed) return;
      closed = true; ready = texReady = false; generation++;
      if (pending) cancelAnimationFrame(pending);
      if (image) image.onload = image.onerror = null;
      if (observer) observer.disconnect(); if (resizeObserver) resizeObserver.disconnect();
      for (const [t,e,f,o] of subscriptions) t.removeEventListener(e,f,o);
      if (gl && !gl.isContextLost()) {
        textures.forEach(t => gl.deleteTexture(t)); programs.forEach(p => gl.deleteProgram(p));
        shaders.forEach(s => gl.deleteShader(s)); if (buffer) gl.deleteBuffer(buffer);
      }
      source = ''; image = null; textures = []; programs = []; shaders = []; pool = [];
      root.classList.remove('gpu-lens-painted', 'gpu-lens-bounded', 'webgl-lens');
      root.classList.add('no-webgl'); if (surface) surface.style.display = 'none';
    }
    function dispose() { retire(); }
    function ask() {
      if (!closed && ready && !document.hidden && !pending) pending = requestAnimationFrame(draw);
    }
    function setParams(v) {
      if (!v || closed) return;
      for (const k of Object.keys(params)) if (v[k] != null) params[k] = num(v[k], params[k]);
      ask();
    }
    function size() {
      const x = Math.max(1, window.innerWidth), y = Math.max(1, window.innerHeight);
      // CSS geometry is independent from gl.drawingBufferWidth/Height; 100vh may resolve to 0 in Android WebView.
      if (surface.style.width !== x+'px') surface.style.width=x+'px';
      if (surface.style.height !== y+'px') surface.style.height=y+'px';
      factor = Math.min(window.devicePixelRatio || 1, SIDE / Math.max(x,y), Math.sqrt(LIMIT / (x*y)));
      const w = Math.max(1, Math.floor(x * factor)), h = Math.max(1, Math.floor(y * factor));
      if (surface.width !== w) surface.width = w; if (surface.height !== h) surface.height = h;
      lastWidth = gl.drawingBufferWidth; lastHeight = gl.drawingBufferHeight;
      return [x,y];
    }
    function compile(type, src) {
      const h = gl.createShader(type); if (!h) throw Error('shader'); shaders.push(h);
      gl.shaderSource(h, src); gl.compileShader(h);
      if (!gl.getShaderParameter(h, gl.COMPILE_STATUS)) throw Error('compile'); return h;
    }
    function link(vs, fs, extra) {
      const p = gl.createProgram(); if (!p) throw Error('program'); programs.push(p);
      gl.attachShader(p, vs); gl.attachShader(p, compile(gl.FRAGMENT_SHADER, fs));
      gl.bindAttribLocation(p, 0, 'pos'); gl.linkProgram(p);
      if (!gl.getProgramParameter(p, gl.LINK_STATUS)) throw Error('link');
      const u = { p }; for (const k of ['res','box','cover','offset','base','tone','sharp','soft','mixBg'].concat(extra))
        u[k] = gl.getUniformLocation(p, k);
      return u;
    }
    const VS = `attribute vec2 pos; uniform vec2 res; uniform vec4 box;
      void main(){vec2 pixel=box.xy+pos*box.zw;gl_Position=vec4(pixel/res*vec2(2.,-2.)+vec2(-1.,1.),0.,1.);}`;
    const COMMON = `precision highp float;
      uniform vec2 res,cover,offset; uniform vec3 base; uniform vec3 tone;
      uniform sampler2D sharp,soft; uniform float mixBg;
      vec2 uv(vec2 fg){return clamp(fg/res*cover+offset,vec2(0.),vec2(1.));}
      vec3 colors(vec3 rgb){float g=dot(rgb,vec3(.2126,.7152,.0722));return mix(base,clamp(mix(vec3(g),rgb,tone.x)*tone.y,0.,1.),tone.z);}
      vec2 frag(){return vec2(gl_FragCoord.x,res.y-gl_FragCoord.y);}`;
    const BACK = COMMON + `void main(){vec2 uv0=uv(frag());vec3 c=texture2D(sharp,uv0).rgb;
      if(mixBg>.001)c=mix(c,texture2D(soft,uv0).rgb,mixBg);gl_FragColor=vec4(colors(c),1.);}`;
    // A quad per visible pane: the GPU rasterizes just that rectangle (no N-rectangle loop per pixel).
    // The center is a controlled blend of a real prefiltered texture; edges bend outward along an analytic SDF normal.
    const GLASS = COMMON + `uniform vec4 box; uniform vec4 optics; uniform vec4 finish;
      void main(){vec2 f=frag(),h=box.zw*.5,p=f-(box.xy+h);
      float radius=min(optics.x,min(h.x,h.y));vec2 q=abs(p)-h+radius,outer=max(q,0.);
      float l=length(outer),dist=min(max(q.x,q.y),0.)+l-radius;
      if(dist>0.)discard;
      vec2 normal=l>.001 ? sign(p)*outer/max(l,.001) : (q.x>q.y?vec2(sign(p.x),0.):vec2(0.,sign(p.y)));
      float edge=-dist,band=optics.z>.001?1.-smoothstep(0.,max(.001,optics.z),edge):0.;
      vec2 u=uv(f+normal*optics.y*band*band);
      vec3 c=texture2D(sharp,u).rgb;
      float amount=clamp(max(mixBg,finish.x),0.,1.);
      if(amount>.001)c=mix(c,texture2D(soft,u).rgb,amount);
      c=colors(c);
      float rim=optics.w>.001?(1.-smoothstep(0.,max(.001,optics.w),edge))*finish.y:0.;
      c=mix(c,vec3(1.),finish.z)+rim*.65;gl_FragColor=vec4(c,1.);}`;
    let background, glass;
    function texture() {
      const t = gl.createTexture(); if (!t) throw Error('texture'); textures.push(t);
      gl.bindTexture(gl.TEXTURE_2D,t); gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_MIN_FILTER,gl.LINEAR);
      gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_MAG_FILTER,gl.LINEAR);
      gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_WRAP_S,gl.CLAMP_TO_EDGE); gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_WRAP_T,gl.CLAMP_TO_EDGE);
      gl.texImage2D(gl.TEXTURE_2D,0,gl.RGBA,1,1,0,gl.RGBA,gl.UNSIGNED_BYTE,new Uint8Array([238,234,240,255]));
    }
    function setWallpaper(url) {
      if (closed || !url || (url === source && (texReady || busyImage))) return;
      const v = ++generation;
      if (image) image.onload = image.onerror = null;
      source = url; busyImage = true;
      const im = new Image(); image = im; im.decoding = 'async'; im.crossOrigin = 'anonymous';
      im.onload = function () {
        if (closed || v !== generation || gl.isContextLost()) return;
        let upload, low;
        try {
          const ow=im.naturalWidth, oh=im.naturalHeight;
          if (!ow || !oh) throw Error('image');
          const fit=Math.min(1,maxTexture/Math.max(ow,oh),Math.sqrt(LIMIT/(ow*oh)));
          upload=document.createElement('canvas');upload.width=Math.max(1,Math.floor(ow*fit));upload.height=Math.max(1,Math.floor(oh*fit));
          const uc=upload.getContext('2d');uc.imageSmoothingEnabled=true;uc.imageSmoothingQuality='high';uc.drawImage(im,0,0,upload.width,upload.height);
          // One small low-pass plane per wallpaper. Upsampling it linearly in the fragment shader gives true frost,
          // while the undistorted/full-detail plane stays sharp outside each pane. No per-card blur framebuffer.
          low=document.createElement('canvas');low.width=Math.max(1,Math.round(upload.width/20));low.height=Math.max(1,Math.round(upload.height/20));
          const lc=low.getContext('2d');lc.imageSmoothingEnabled=true;lc.imageSmoothingQuality='high';lc.drawImage(upload,0,0,low.width,low.height);
          for(const [i,c] of [upload,low].entries()){
            gl.activeTexture(gl.TEXTURE0+i);gl.bindTexture(gl.TEXTURE_2D,textures[i]);
            gl.texImage2D(gl.TEXTURE_2D,0,gl.RGBA,gl.RGBA,gl.UNSIGNED_BYTE,c);
          }
          if(gl.getError()!==gl.NO_ERROR)throw Error('upload');
          iw=ow;ih=oh;texReady=true;root.classList.add('gpu-lens-painted');
        } catch (_) { texReady=false;source='';root.classList.remove('gpu-lens-painted'); }
        if(upload){upload.width=1;upload.height=1;}if(low){low.width=1;low.height=1;}
        im.onload=im.onerror=null;image=null;busyImage=false;ask();
      };
      im.onerror=function(){if(v===generation&&!closed){im.onload=im.onerror=null;image=null;busyImage=false;source='';ask();}};
      im.src=url;
    }
    function filter(str,name,df){const m=new RegExp(name+'\\(([\\d.]+)(%|px)?\\)').exec(str);return m?(m[2]==='%'?Number(m[1])/100:Number(m[1])):df;}
    function draw() {
      pending=0;if(!ready||closed||document.hidden||gl.isContextLost())return;
      const [vw,vh]=size(), w=lastWidth,h=lastHeight;
      if(!texReady||!w||!h)return;
      const style=getComputedStyle(root), blur=clamp(num(style.getPropertyValue('--blur'),18),0,40);
      const strings=layer?layer.style.filter:'', zoomM=layer&&/scale\(\s*([\d.]+)/.exec(layer.style.transform);
      const zoom=clamp(zoomM?num(zoomM[1],1):1,1,2.5), crop=Math.max(w/iw,h/ih)*zoom;
      const sx=w/(iw*crop),sy=h/(ih*crop),ox=(1-sx)/2,oy=(1-sy)/2;
      const dark=root.getAttribute('data-theme')==='dark', base=dark?[.043,.043,.051]:[.949,.949,.969];
      const bgBlur=clamp(filter(strings,'blur',0),0,40), detailMix=bgBlur/40;
      const sat=clamp(filter(strings,'saturate',1),0,2), bright=clamp(filter(strings,'brightness',1),.1,2);
      const opacity=clamp(num(layer&&layer.style.opacity,1),0,1);
      gl.viewport(0,0,w,h);
      for(const [i,t] of textures.entries()){gl.activeTexture(gl.TEXTURE0+i);gl.bindTexture(gl.TEXTURE_2D,t);}
      function use(u){gl.useProgram(u.p);gl.uniform2f(u.res,w,h);gl.uniform2f(u.cover,sx,sy);gl.uniform2f(u.offset,ox,oy);
        gl.uniform3f(u.base,...base);gl.uniform3f(u.tone,sat,bright,opacity);gl.uniform1i(u.sharp,0);gl.uniform1i(u.soft,1);gl.uniform1f(u.mixBg,detailMix);}
      use(background);gl.uniform4f(background.box,0,0,w,h);gl.drawArrays(gl.TRIANGLE_STRIP,0,4);
      const active=document.querySelector('.page.active');
      if(seek||active!==activePage){activePage=active;pool=active?Array.from(active.querySelectorAll('.glass')):[];seek=false;}
      const boxes=[];
      for(const e of pool){const r=e.getBoundingClientRect();if(r.width>=2&&r.height>=2&&r.right>0&&r.left<vw&&r.bottom>0&&r.top<vh)boxes.push([e,r]);if(boxes.length>=24)break;}
      const dock=document.getElementById('dockBar'),modal=document.querySelector('#bgModal:not(.hidden) .modal-card');
      if(dock)boxes.push([dock,dock.getBoundingClientRect()]);if(modal)boxes.push([modal,modal.getBoundingClientRect()]);
      use(glass);let drawn=0;
      for(const [e,r] of boxes){
        if(r.width<2||r.height<2)continue;
        const rv=getComputedStyle(e).borderTopLeftRadius,raw=num(rv,0);
        const radius=Math.min(Math.min(r.width,r.height)/2,rv.indexOf('%')>=0?Math.min(r.width,r.height)*raw/100:raw);
        gl.uniform4f(glass.box,r.left*factor,r.top*factor,r.width*factor,r.height*factor);
        gl.uniform4f(glass.optics,radius*factor,clamp(params.strength,0,60)*factor,clamp(params.edge,0,80)*factor,clamp(params.rimW,0,20)*factor);
        gl.uniform4f(glass.finish,blur/40,clamp(params.rimB/100,0,1),clamp(params.tint/100,0,1),0);
        gl.drawArrays(gl.TRIANGLE_STRIP,0,4);drawn++;
      }
      lastBlur=drawn?blur:0;
    }
    try {
      if(!surface)throw Error('canvas');
      gl=surface.getContext('webgl',{alpha:false,antialias:false,depth:false,stencil:false,preserveDrawingBuffer:false,
        premultipliedAlpha:false,powerPreference:'low-power',failIfMajorPerformanceCaveat:true});
      if(!gl)throw Error('context');
      renderer=String(gl.getParameter(gl.RENDERER)||'WebGL');
      const ext=gl.getExtension('WEBGL_debug_renderer_info');
      if(ext)renderer=String(gl.getParameter(ext.UNMASKED_RENDERER_WEBGL)||renderer);
      if(/SwiftShader|llvmpipe|softpipe|software rasterizer/i.test(renderer))throw Error('software renderer');
      size();maxTexture=Math.min(SIDE,gl.getParameter(gl.MAX_TEXTURE_SIZE));
      const vs=compile(gl.VERTEX_SHADER,VS);background=link(vs,BACK,[]);glass=link(vs,GLASS,['optics','finish']);
      buffer=gl.createBuffer();if(!buffer)throw Error('buffer');gl.bindBuffer(gl.ARRAY_BUFFER,buffer);
      gl.bufferData(gl.ARRAY_BUFFER,new Float32Array([0,0,1,0,0,1,1,1]),gl.STATIC_DRAW);
      gl.enableVertexAttribArray(0);gl.vertexAttribPointer(0,2,gl.FLOAT,false,0,0);texture();texture();
      // Fixed z-order, one opaque WebGL plane; no per-element/fullscreen filter surfaces in this mode.
      css=document.createElement('style');css.textContent=
        'html.gpu-lens-bounded *,html.gpu-lens-bounded *:before,html.gpu-lens-bounded *:after{-webkit-backdrop-filter:none!important;backdrop-filter:none!important}' +
        'html.gpu-lens-bounded #lens-canvas{display:none!important;z-index:0!important;filter:none!important;transform:none!important;opacity:1!important;transition:none!important}' +
        'html.gpu-lens-bounded.gpu-lens-painted #lens-canvas{display:block!important}' +
        'html.gpu-lens-bounded.gpu-lens-painted #bg-layer{display:none!important}' +
        'html.gpu-lens-bounded .container{position:relative;z-index:1}' +
        'html.gpu-lens-bounded .glass:after,html.gpu-lens-bounded .spring-in,html.gpu-lens-bounded .global-header{animation:none!important}';
      document.head.appendChild(css);root.classList.remove('no-webgl');root.classList.add('webgl-lens','gpu-lens-bounded');
      ready=true;
      sub(window,'scroll',ask,{capture:true,passive:true});sub(window,'resize',ask,{passive:true});
      sub(window,'orientationchange',ask,{passive:true});sub(document,'visibilitychange',ask,false);
      sub(window,'pagehide',dispose,{once:true});sub(surface,'webglcontextlost',retire,false);
      observer=new MutationObserver(function(records){for(const r of records)if(r.type==='childList')seek=true;ask();});
      if(document.body)observer.observe(document.body,{childList:true,subtree:true});
      observer.observe(root,{attributes:true,attributeFilter:['style','data-theme']});
      if(window.ResizeObserver){resizeObserver=new ResizeObserver(ask);const main=document.querySelector('.container');if(main)resizeObserver.observe(main);}
      if(window.__lastWallpaper)setWallpaper(window.__lastWallpaper);ask();
    } catch (_) { retire(); }
    return api;
  }

  let gl = canvas.getContext('webgl', { premultipliedAlpha: false, alpha: false })
        || canvas.getContext('experimental-webgl');
  if (!gl) {
    // WebGL 不可用 → 退回 CSS 近似（html.no-webgl 由 tokens.css 消费）
    canvas.style.display = 'none';
    document.getElementById('bg-layer').style.zIndex = '-1';
    document.documentElement.classList.add('no-webgl');
    return { refresh() {}, setWallpaper() {}, setParams() {}, active: false };
  }
  document.documentElement.classList.add('webgl-lens');

  const MAXR = 24;   // 每帧最多处理 24 个玻璃矩形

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

  function compile(type, src) {
    const sh = gl.createShader(type);
    gl.shaderSource(sh, src);
    gl.compileShader(sh);
    if (!gl.getShaderParameter(sh, gl.COMPILE_STATUS)) console.warn('shader err', gl.getShaderInfoLog(sh));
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
  gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1, -1, 1, -1, -1, 1, 1, 1]), gl.STATIC_DRAW);
  const aPos = gl.getAttribLocation(prog, 'aPos');
  gl.enableVertexAttribArray(aPos);
  gl.vertexAttribPointer(aPos, 2, gl.FLOAT, false, 0, 0);

  const U = {
    bg: gl.getUniformLocation(prog, 'uBg'),
    res: gl.getUniformLocation(prog, 'uRes'),
    texScale: gl.getUniformLocation(prog, 'uTexScale'),
    texOffset: gl.getUniformLocation(prog, 'uTexOffset'),
    count: gl.getUniformLocation(prog, 'uCount'),
    rects: gl.getUniformLocation(prog, 'uRects'),
    radii: gl.getUniformLocation(prog, 'uRadii'),
    strength: gl.getUniformLocation(prog, 'uStrength'),
    edge: gl.getUniformLocation(prog, 'uEdge'),
    rimW: gl.getUniformLocation(prog, 'uRimW'),
    rimBright: gl.getUniformLocation(prog, 'uRimBright'),
    tint_u: gl.getUniformLocation(prog, 'uTint'),
  };

  const tex = gl.createTexture();
  gl.bindTexture(gl.TEXTURE_2D, tex);
  // 1x1 占位，等壁纸加载
  gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, 1, 1, 0, gl.RGBA, gl.UNSIGNED_BYTE,
                new Uint8Array([238, 234, 240, 255]));
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
  gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, gl.LINEAR);

  let imgW = 1, imgH = 1, hasImg = false;
  const DEFAULTS = { strength: 26, edge: 34, rimW: 4, rimB: 15, tint: 0 };
  let lensConfig = Object.assign({}, DEFAULTS);

  function setWallpaper(url) {
    if (!url) { hasImg = false; render(); return; }
    const im = new Image();
    im.crossOrigin = 'anonymous';
    im.onload = function () {
      imgW = im.naturalWidth;
      imgH = im.naturalHeight;
      gl.bindTexture(gl.TEXTURE_2D, tex);
      try {
        gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, im);
        hasImg = true;
      } catch (e) { hasImg = false; }
      render();
    };
    im.onerror = function () { hasImg = false; render(); };
    im.src = url;
  }

  function resize() {
    const dpr = Math.min(window.devicePixelRatio || 1, 2.5);
    const w = Math.floor(window.innerWidth * dpr);
    const h = Math.floor(window.innerHeight * dpr);
    if (canvas.width !== w || canvas.height !== h) {
      canvas.width = w;
      canvas.height = h;
      canvas.style.width = window.innerWidth + 'px';
      canvas.style.height = window.innerHeight + 'px';
    }
  }

  function collectRects() {
    const dpr = Math.min(window.devicePixelRatio || 1, 2.5);
    const out = [];
    const active = document.querySelector('.page.active');
    const els = [];
    if (active) active.querySelectorAll('.card, .st-main, .st-mini').forEach(e => els.push(e));
    const dock = document.querySelector('.dock');
    if (dock) els.push(dock);
    const vh = window.innerHeight;
    for (const el of els) {
      const r = el.getBoundingClientRect();
      if (r.width < 2 || r.height < 2) continue;
      if (r.bottom < -40 || r.top > vh + 40) continue;
      let rad = parseFloat(getComputedStyle(el).borderTopLeftRadius) || 0;
      rad = Math.min(rad, Math.min(r.width, r.height) / 2);
      out.push([r.left * dpr, r.top * dpr, r.width * dpr, r.height * dpr, rad * dpr]);
      if (out.length >= MAXR) break;
    }
    return out;
  }

  function render() {
    resize();
    const W = canvas.width, H = canvas.height;
    gl.viewport(0, 0, W, H);
    gl.useProgram(prog);

    let ts = [1, 1], to = [0, 0];
    if (hasImg) {
      const s = Math.max(W / imgW, H / imgH);
      const dw = imgW * s, dh = imgH * s;
      const ox = (W - dw) / 2, oy = (H - dh) / 2;
      ts = [W / dw, H / dh];
      to = [-ox / dw, -oy / dh];
    }

    const rects = collectRects();
    const flat = new Float32Array(MAXR * 4);
    const radii = new Float32Array(MAXR);
    for (let i = 0; i < rects.length; i++) {
      flat[i * 4] = rects[i][0];
      flat[i * 4 + 1] = rects[i][1];
      flat[i * 4 + 2] = rects[i][2];
      flat[i * 4 + 3] = rects[i][3];
      radii[i] = rects[i][4];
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
    const _dpr = Math.min(window.devicePixelRatio || 1, 2.5);
    const _c = lensConfig;
    gl.uniform1f(U.strength, (_c.strength !== undefined ? _c.strength : 26) * _dpr);
    gl.uniform1f(U.edge, (_c.edge !== undefined ? _c.edge : 34) * _dpr);
    gl.uniform1f(U.rimW, (_c.rimW !== undefined ? _c.rimW : 4) * _dpr);
    gl.uniform1f(U.rimBright, (_c.rimB !== undefined ? _c.rimB : 15) * 0.01);
    gl.uniform1f(U.tint_u, (_c.tint !== undefined ? _c.tint : 0) * 0.01);

    gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
  }

  // 渲染调度：活动期间持续重绘（跟手不脱离），静止后自动停（省电）
  let rafId = null, until = 0;
  function pump() {
    render();
    if (performance.now() < until) rafId = requestAnimationFrame(pump);
    else rafId = null;
  }
  function kick(ms) {
    until = Math.max(until, performance.now() + (ms || 500));
    if (!rafId) rafId = requestAnimationFrame(pump);
  }

  ['scroll', 'touchstart', 'touchmove', 'touchend', 'wheel'].forEach(ev =>
    window.addEventListener(ev, () => kick(500), { passive: true, capture: true }));
  window.addEventListener('resize', () => kick(500));
  window.addEventListener('transitionrun', () => kick(700), true);
  window.addEventListener('animationstart', () => kick(900), true);
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') kick(200);
  });

  function setParams(cfg) {
    lensConfig = Object.assign({}, DEFAULTS, cfg);
    render();
  }

  return {
    refresh(dur) { kick(dur || 650); },
    setWallpaper,
    render,
    setParams,
    active: true,
  };
})();
