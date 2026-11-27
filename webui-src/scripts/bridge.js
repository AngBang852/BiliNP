/* ==========================================================================
   bridge.js — 与 Android 的通信层
   职责单一：发请求、收回复、超时兜底。不碰 DOM，不碰业务。
   ========================================================================== */

(function (global) {
  'use strict';

  var PENDING = Object.create(null);
  var seq = 0;
  var TIMEOUT = 3000;

  /**
   * 单方法超时覆盖。
   *
   * ★ 2026-10-29 用户：「背景图片怎么没有可选择的图片，内置的图片呢？」
   *   根因：`thumbnails` 要解 8 张内置壁纸（首次还要从模块 APK 里 unzip），
   *   真机冷启动常常超过 3 秒 —— 页面拿到的是超时兜底的 `null`，
   *   于是背景网格显示「暂无可选背景」。给它单独放宽到 20 秒。
   */
  var TIMEOUTS = {
    logEntries: 15000,
    thumbnails: 20000,
    wallpaper: 20000,
    log: 10000,
    crashLog: 10000,
    nodes: 8000,
    // ★ 2026-10-29 用户：「选了深色模式重进又变成浅色模式了，设置项到底能不能持久啊？」
    //   `appearance` 是**首屏第一条请求**，WebView 冷启动时经常 >3 秒；
    //   超时拿不到值，页面就停在初始的浅色 —— 看起来就是「设置没保存」。
    appearance: 15000,
    status: 12000,
    pickItems: 12000,
    pickWrite: 12000,
  };

  /** 浏览器预览没有宿主：直接给演示数据，不要白等 3 秒超时。 */
  function hasHost() {
    var host = global.BiliNP;
    return !!(host && typeof host.postMessage === 'function');
  }

  /**
   * 发一条请求，返回 Promise。
   *
   * ★ 2026-10-29 用户：「首页显示的框架版本不对，到底能不能活取到真实的数据？」
   *   「有时点的进去的页面和点的条目项不对版」——**同一个根因**：
   *   原来只要超时就 `resolve(demo(...))`，而有宿主时 demo 是**写死的假数据**
   *   （假版本号 + 演示的菜单树）。于是慢一拍的请求会把「真实数据」换成「假的」。
   *
   *   有宿主 ⇒ 超时返回 `null` + `timedOut` 标记，绝不拿演示数据冒充真值；
   *   无宿主（浏览器预览）⇒ 演示数据就是唯一数据源，照旧。
   *   页面侧拿到 null 会显示「读取失败，点此重试」，而不是静默显示错内容。
   */
  function call(method, args) {
    return new Promise(function (resolve) {
      var host = global.BiliNP;
      var id = String(++seq);

      if (!hasHost()) {
        resolve(demo(method, args));
        return;
      }

      PENDING[id] = resolve;
      var payload = JSON.stringify({ id: id, method: method, args: args || {} });
      try { host.postMessage(payload); } catch (e) { /* 落到超时分支 */ }

      setTimeout(function () {
        if (PENDING[id]) {
          delete PENDING[id];
          console.warn('[bridge] timeout: ' + method);
          resolve(null);
        }
      }, TIMEOUTS[method] || TIMEOUT);
    });
  }

  /** Android 回调入口。 */
  global.__bilinpReply = function (json) {
    var msg;
    try { msg = typeof json === 'string' ? JSON.parse(json) : json; } catch (e) { return; }
    var fn = PENDING[String(msg.id)];
    if (!fn) return;
    delete PENDING[String(msg.id)];
    fn(msg.data);
  };

  /* ★★ 2026-10-29 根因修复：**回复通道没接上**。
     宿主/App 侧的 WebUiHost 优先用 `WebViewCompat.addWebMessageListener(web, "BiliNP", …)`，
     它注入的 `window.BiliNP` 是一个 **EventTarget** —— Android 端用 `replyProxy.postMessage()`
     回包，页面必须自己监听 `message` 事件才能收到。
     而这份脚本以前只定义了 `window.__bilinpReply`（那是 `addJavascriptInterface` 老通路的回调），
     于是走 WebMessageListener 时**每一条请求都收不到回复** → 全部超时：
       · 首页框架版本显示 "--"、状态恒为「未激活」；
       · 设置项写完读不回来（看起来像「不持久」）；
       · 子页偶发空白（nodes 超时）。
     现在两条通路都接上。 */
  (function connectMessageChannel() {
    var port = global.BiliNP;
    if (!port || typeof port.addEventListener !== 'function') return;
    port.addEventListener('message', function (event) {
      if (event && event.data !== undefined) global.__bilinpReply(event.data);
    });
    port.addEventListener('error', function (event) {
      console.error('[bridge] message channel error', event && event.data);
    });
    if (global.console && console.info) console.info('[bridge] WebMessageListener channel connected');
  })();

  /* ---------------- 浏览器预览用的演示数据 ---------------- */

  var DEMO_STATUS = {
    // mode: 'host' = 宿主内菜单（有日志页/重启按钮）；'app' = 模块 App（只有首页/功能/设置）
    mode: 'host',
    active: true, armed: 58, total: 190,
    moduleVersion: '1.2', hostVersion: '7.4.0 (7040300)',
    frameworkVersion: 'LSPosed 1.9.3 (7000)', frameworkApi: '102',
    buildTime: '2026-10-27 06:12',
    deviceModel: 'Samsung SM-S9180',
    deviceAndroid: 'Android 16 (API 36)',
    deviceAbi: 'arm64-v8a · 64 位'
  };

  /** 浏览器预览的日志样例（结构与 logEntries 一致）。 */
  var DEMO_LOG = {
    title: '运行日志', hint: '5 条',
    dates: ['2026-10-29', '2026-10-28', '2026-10-27'], date: '2026-10-29',
    entries: [
      { level: 'I', tag: 'lifecycle', time: '14:30:22.123', message: 'host ready via entry hook' },
      { level: 'I', tag: 'gate', time: '14:30:22.221', message: 'version code=7040300 name=7.4.0 -> BILI_7_4_0' },
      { level: 'W', tag: 'webui', time: '14:30:22.583', message: 'asset source=module-classloader path=webui/index.html' },
      { level: 'E', tag: 'roam', time: '14:30:23.004',
        message: 'export_video dispatch failed: IllegalStateException\n    at a.b.c(Foo.kt:12)\n    at a.b.d(Bar.kt:34)\n    at a.b.e(Baz.kt:56)\n    at a.b.f(Qux.kt:78)\n    at a.b.g(Corge.kt:90)\n    at a.b.h(Grault.kt:12)' },
      { level: 'D', tag: 'roam', time: '14:30:23.110', message: 'bottom candidates: source=disk n=5 bytes=4550 ageMin=4' }
    ]
  };

  var DEMO_APPEARANCE = {
    theme: 'light', accent: 0, customAccent: '', fontPercent: 100, density: 100, radius: 16,
    motion: true, accentColor: '#007aff',
    blur: 18, background: 1, bgBlur: 0, bgDim: 18, bgZoom: 100, bgSat: 100,
    refraction: 26, edge: 34, rimWidth: 4, rimBrightness: 15, tint: 0,
    // 与 ThemeTokens.ACCENT_CHOICES 一一对应：CIEDE2000 最小色差 19.7
    accents: [
      { name: '晴空', color: '#007aff' }, { name: '鸢紫', color: '#a855f7' },
      { name: '樱粉', color: '#ec4899' }, { name: '朱红', color: '#ef4444' },
      { name: '琥珀', color: '#f97316' }, { name: '赭石', color: '#a16207' },
      { name: '柠黄', color: '#eab308' }, { name: '草绿', color: '#84cc16' },
      { name: '松绿', color: '#10b981' }, { name: '青碧', color: '#06b6d4' },
      { name: '石墨', color: '#78716c' }
    ]
  };

  /* 根菜单四张卡、逐条与 RootMenu.addRootNav() 对应。
     真实内容由 Android 侧 ModuleMenu.fill() 用 NativeScreen 收树后回传，
     这里只是浏览器预览的镜像 —— 改结构时两边一起改。 */
  var DEMO_NODES = {
    'root': [
      { type: 'section', title: '播放与番剧' },
      { type: 'nav', title: '解锁番剧限制', key: 'bilipnp_nav_unlock', pageId: 'main_func_category' },
      { type: 'nav', title: '空降助手', key: 'nav:root.2', pageId: 'sponsor' },
      { type: 'section', title: '页面净化' },
      { type: 'nav', title: '播放器', key: 'bilipnp_nav_player', pageId: 'customize_player' },
      { type: 'nav', title: '首页', key: 'bilipnp_nav_home', pageId: 'customize_home' },
      { type: 'nav', title: '动态页', key: 'bilipnp_nav_dynamic', pageId: 'customize_dynamic' },
      { type: 'nav', title: '我的页', key: 'bilipnp_nav_mine', pageId: 'customize_mine' },
      { type: 'nav', title: '直播间', key: 'bilipnp_nav_live', pageId: 'customize_live_room' },
      { type: 'nav', title: '视频详情页', key: 'bilipnp_nav_video', pageId: 'customize_video_detail' },
      { type: 'nav', title: '用户空间页', key: 'bilipnp_nav_space', pageId: 'space' },
      { type: 'nav', title: '搜索页', key: 'bilipnp_nav_search', pageId: 'search' },
      { type: 'section', title: '通用与工具' },
      { type: 'nav', title: '杂项', key: 'bilipnp_nav_misc', pageId: 'misc' },
      { type: 'nav', title: '工具', key: 'bilipnp_nav_tool', pageId: 'tool' },
    ],
    'customize_home': [
      { type: 'nav', title: '需要隐藏的底栏项目', key: 'nav:pick:bottom', summary: '', pageId: 'pick:bottom' },
      { type: 'nav', title: '需要隐藏的顶部标签', key: 'nav:pick:top', summary: '', pageId: 'pick:top' },
      { type: 'nav', title: '过滤推荐内容', key: 'nav:customize_home.2', pageId: 'filter_home_recommend' },
      { type: 'switch', title: '屏蔽个性化推荐指引', key: 'roam.home.block_recommend_guidance', summary: '当关闭个性化推荐时，屏蔽开启指引弹窗', value: false },
      { type: 'switch', title: '添加其他地区番剧', key: 'roam.add_bangumi', summary: '在顶部标签添加大陆/港澳台番剧分页', value: false },
      { type: 'switch', title: '添加其他地区影视', key: 'roam.add_movie', summary: '在顶部标签添加大陆/港澳台影视分页', value: false },
      { type: 'switch', title: '添加其他地区韩综', key: 'roam.add_korea', summary: '在顶部标签添加港澳台韩综分页', value: false },
      { type: 'switch', title: '隐藏游戏中心', key: 'adblock.purify_game', summary: '移除游戏中心入口的在线数据；首页标签里的游戏入口同样需开启「启用隐藏功能」', value: false },
      { type: 'switch', title: '隐藏右上角热门活动图标', key: 'roam.block_top_activity', summary: '', value: false },
      { type: 'switch', title: '点击头像跳转“我的”页面', key: 'roam.avatar_to_mine', summary: '点击头像跳转至「我的」页面而不是快捷刷短视频', value: false },
    ],
    'filter_home_recommend': [
      { type: 'nav', title: '按类型过滤', key: 'nav:checklist:home_types', summary: '', pageId: 'checklist:home_types' },
      { type: 'nav', title: '按关键词过滤', key: 'nav:filter_home_recommend.1', pageId: 'filter_home_recommend_by_keyword' },
    ],
    'customize_mine': [
      { type: 'section', title: '页面样式' },
      { type: 'section', title: '我的页' },
      { type: 'switch', title: '净化红点', key: 'adblock.purify_reddot', summary: '', value: false },
      { type: 'switch', title: '移除我的大会员横幅', key: 'adblock.rm_my_vip_banner', summary: '', value: false },
      { type: 'switch', title: '屏蔽活动条', key: 'roam.block_tips', summary: '', value: false },
      { type: 'nav', title: '需要隐藏的项目', key: 'nav:pick:mine', summary: '', pageId: 'pick:mine' },
    ],
    'customize_dynamic': [
      { type: 'section', title: '动态页' },
      { type: 'nav', title: '按类型过滤', key: 'nav:checklist:dyn_types', summary: '', pageId: 'checklist:dyn_types' },
      { type: 'nav', title: '按关键词过滤', key: 'nav:customize_dynamic.2', pageId: 'filter_dynamic_by_keyword' },
    ],
    'filter_dynamic_by_keyword': [
      { type: 'section', title: '按关键词过滤' },
      { type: 'text', title: '内容关键词', key: 'roam.dyn.keywords', enabledKey: 'roam.dyn.kw_content_enabled', value: '', enabled: true, lines: 2, hint: '逗号分隔（中英文逗号都行）' },
      { type: 'text', title: 'UP主名关键词', key: 'roam.dyn.up', enabledKey: 'roam.dyn.kw_up_enabled', value: '', enabled: true, lines: 2, hint: '逗号分隔；UP 主名全等匹配' },
      { type: 'text', title: 'UID', key: 'roam.dyn.uid', enabledKey: 'roam.dyn.kw_uid_enabled', value: '', enabled: true, lines: 2, hint: '逗号分隔；填数字 UID' },
      { type: 'text', title: '话题', key: 'roam.dyn.topic', enabledKey: 'roam.dyn.kw_topic_enabled', value: '', enabled: true, lines: 2, hint: '逗号分隔；话题名包含即移除' }
    ],
    'filter_home_keyword': [
      { type: 'nav', title: '屏蔽分区（rname）', key: 'nav:checklist:home_categories', summary: '', pageId: 'checklist:home_categories' },
      { type: 'action', title: '${title} · 上限下限', key: 'preview.filter_home_keyword.3', summary: '' },
    ],
    'checklist:home_types': [
      { type: 'section', title: '按类型过滤' },
      {
        type: 'checklist', title: '按类型过滤', key: 'checklist:home_types', summary: '',
        emptyText: '没有可选类型',
        items: [
          { title: '广告', checked: false }, { title: '游戏', checked: false }, { title: '轮播图', checked: false },
          { title: '通知', checked: false }, { title: '文章', checked: false }, { title: '动态', checked: false },
          { title: '竖屏视频', checked: false }, { title: '直播', checked: false }, { title: '内联视频', checked: false },
          { title: 'PGC 内容', checked: false }, { title: '课堂', checked: false }, { title: '漫画', checked: false },
          { title: '无权查看视频', checked: false }, { title: '大卡', checked: false }, { title: '中卡', checked: false },
          { title: '小卡', checked: false }
        ]
      }
    ],
    'checklist:dyn_types': [
      { type: 'section', title: '按类型过滤' },
      {
        type: 'checklist', title: '按类型过滤', key: 'checklist:dyn_types', summary: '',
        emptyText: '没有可选类型',
        items: [
          { title: '转发', checked: false }, { title: '投稿视频', checked: false }, { title: '番剧、电影等', checked: false },
          { title: '付费内容 1', checked: false }, { title: '付费内容 2', checked: false }, { title: '折叠', checked: false },
          { title: '文字', checked: false }, { title: '图文', checked: false }, { title: '文章', checked: false },
          { title: '音频', checked: false }, { title: '通用 方形', checked: false }, { title: '通用 竖形', checked: false },
          { title: '直播', checked: false }, { title: '播放列表', checked: false }, { title: '广告', checked: false },
          { title: '小程序', checked: false }, { title: '订阅', checked: false }, { title: '新订阅', checked: false },
          { title: '直播推荐', checked: false }, { title: '横幅', checked: false }, { title: '合集', checked: false },
          { title: '故事', checked: false }, { title: '话题推荐', checked: false }, { title: '付费更新', checked: false },
          { title: '话题集合', checked: false }, { title: '通知', checked: false }
        ]
      }
    ],
    'checklist:home_categories': [
      { type: 'section', title: '屏蔽分区（rname）' },
      {
        type: 'checklist', title: '屏蔽分区（rname）', key: 'checklist:home_categories', summary: '',
        emptyText: '分区名单为空：先刷一次首页',
        items: [
          { title: '动画', checked: false }, { title: '番剧', checked: false }, { title: '国创', checked: false },
          { title: '音乐', checked: false }, { title: '舞蹈', checked: false }, { title: '游戏', checked: false },
          { title: '知识', checked: false }, { title: '科技', checked: false }, { title: '运动', checked: false },
          { title: '汽车', checked: false }, { title: '生活', checked: false }, { title: '美食', checked: false },
          { title: '动物圈', checked: false }, { title: '鬼畜', checked: false }, { title: '时尚', checked: false },
          { title: '资讯', checked: false }, { title: '娱乐', checked: false }, { title: '影视', checked: false },
          { title: '纪录片', checked: false }, { title: '电影', checked: false }, { title: '电视剧', checked: false },
          { title: '综艺', checked: false }
        ]
      }
    ],
    'main_func_category': [
      { type: 'section', title: '解锁番剧限制' },
      { type: 'switch', title: '总开关', key: 'roam.main_func', summary: '', value: false },
      { type: 'nav', title: '设置解析服务器', key: 'nav:unlock:servers', summary: '', pageId: 'unlock:servers' },
      { type: 'action', title: '访问密钥', key: 'preview.main_func_category.3', summary: '' },
      { type: 'switch', title: '允许下载版权番剧', key: 'roam.allow_download', summary: '', value: false },
      { type: 'switch', title: '解除版权番剧下载限速', key: 'roam.fix_download', summary: '', value: false },
      { type: 'switch', title: '允许解锁番剧小窗播放', key: 'roam.allow_mini_play', summary: '', value: false },
      { type: 'nav', title: 'UPOS 服务器', key: 'nav:unlock:upos', summary: '', pageId: 'unlock:upos' },
      { type: 'switch', title: '本地保存泰区视频播放进度', key: 'roam.thai_history', summary: '', value: false },
      { type: 'switch', title: '强制开启番剧评论弹幕', key: 'roam.force_th_comment', summary: '', value: false },
    ],
    'unlock:servers': [
      { type: 'section', title: '解析服务器' },
      { type: 'text', title: '大陆', key: 'roam.cn_server', value: '', lines: 1, hint: '该区解析服务器地址（留空 = 不启用该区）', summary: '' },
      { type: 'text', title: '香港', key: 'roam.hk_server', value: '', lines: 1, hint: '该区解析服务器地址（留空 = 不启用该区）', summary: '' },
      { type: 'text', title: '台湾', key: 'roam.tw_server', value: '', lines: 1, hint: '该区解析服务器地址（留空 = 不启用该区）', summary: '' },
      { type: 'text', title: '东南亚', key: 'roam.th_server', value: '', lines: 1, hint: '该区解析服务器地址（留空 = 不启用该区）', summary: '' },
    ],
    'unlock:upos': [
      // 2026-10-31：测速结果内联到每行行尾（不弹窗），顶部测速行无小字
      { type: 'action', title: 'UPOS 服务器测速', key: 'upos_speedtest', summary: '' },
      // 子页里不再顶一个同名标题行（父页已经叫「UPOS 服务器」）
      { type: 'radio', title: '', key: 'roam.upos_host', summary: '', value: '',
        options: [
          { value: '', label: '不替换（用宿主原线路）' },
          { value: 'upos-sz-mirrorali.bilivideo.com', label: 'ali（阿里）' },
          { value: 'upos-sz-mirroralib.bilivideo.com', label: 'alib（阿里）' },
          { value: 'upos-sz-mirroralio1.bilivideo.com', label: 'alio1（阿里）' },
          { value: 'upos-sz-mirrorbos.bilivideo.com', label: 'bos（百度）' },
          { value: 'upos-sz-mirrorcos.bilivideo.com', label: 'cos（腾讯）' },
          { value: 'upos-sz-mirrorcosb.bilivideo.com', label: 'cosb（腾讯）' },
          { value: 'upos-sz-mirrorcoso1.bilivideo.com', label: 'coso1（腾讯）' },
          { value: 'upos-sz-mirrorhw.bilivideo.com', label: 'hw（华为）' },
          { value: 'upos-sz-mirrorhwb.bilivideo.com', label: 'hwb（华为）' },
          { value: 'upos-sz-mirrorhwo1.bilivideo.com', label: 'hwo1（华为）' },
          { value: 'upos-sz-mirror08c.bilivideo.com', label: '08c（华为）' },
          { value: 'upos-sz-mirror08h.bilivideo.com', label: '08h（华为）' },
          { value: 'upos-sz-mirror08ct.bilivideo.com', label: '08ct（华为）' },
          { value: 'upos-tf-all-hw.bilivideo.com', label: 'tf_hw（华为）' },
          { value: 'upos-tf-all-tx.bilivideo.com', label: 'tf_tx（腾讯）' },
          { value: 'upos-hz-mirrorakam.akamaized.net', label: 'akamai（Akamai 海外）' },
          { value: 'upos-sz-mirroraliov.bilivideo.com', label: 'aliov（阿里海外）' },
          { value: 'upos-sz-mirrorcosov.bilivideo.com', label: 'cosov（腾讯海外）' },
          { value: 'upos-sz-mirrorhwov.bilivideo.com', label: 'hwov（华为海外）' },
          { value: 'cn-hk-eq-bcache-01.bilivideo.com', label: 'hk_bcache（Bilibili 海外）' },
        ] },
    ],
    'sponsor': [
      { type: 'section', title: '片段来源与联网' },
      { type: 'switch', title: '空降助手总开关', key: 'feat.sponsor', summary: '', value: false },
      { type: 'switch', title: '允许联网获取片段', key: 'sponsor.net', summary: '', value: false },
      { type: 'section', title: '跳过行为' },
      { type: 'switch', title: '跳过中途进入的片段', key: 'sponsor.skip_on_seek', summary: '关闭后，用进度条直接拖进片段不再自动跳过', value: false },
      { type: 'cycle', title: '最短跳过时长', key: 'sponsor.min_seconds', summary: '', label: '', value: '' },
      { type: 'switch', title: '静音片段', key: 'sponsor.mute', summary: '画面照看、声音压掉（服务端标了 mute 的片段不跳，只静音）', value: false },
      { type: 'switch', title: '跳过时上报', key: 'sponsor.track_view', summary: '每次成功跳过向服务器记一次（匿名计数，只带片段 UUID）', value: false },
      { type: 'switch', title: '弹幕空降', key: 'sponsor.danmaku_skip', summary: '播放开始时跳到弹幕里被提到最多的「空降 03:20」那类时间点（只跳一次）', value: false },
      { type: 'section', title: '分类' },
      { type: 'nav', title: '赞助/恰饭', key: 'nav:radio:sponsor.mode.sponsor', summary: '', pageId: 'radio:sponsor.mode.sponsor' },
      { type: 'nav', title: '无偿/自我推广', key: 'nav:radio:sponsor.mode.selfpromo', summary: '', pageId: 'radio:sponsor.mode.selfpromo' },
      { type: 'nav', title: '三连/互动提醒', key: 'nav:radio:sponsor.mode.interaction', summary: '', pageId: 'radio:sponsor.mode.interaction' },
      { type: 'nav', title: '过场/开场动画', key: 'nav:radio:sponsor.mode.intro', summary: '', pageId: 'radio:sponsor.mode.intro' },
      { type: 'nav', title: '鸣谢/结束画面', key: 'nav:radio:sponsor.mode.outro', summary: '', pageId: 'radio:sponsor.mode.outro' },
      { type: 'nav', title: '回顾/概要', key: 'nav:radio:sponsor.mode.preview', summary: '', pageId: 'radio:sponsor.mode.preview' },
      { type: 'nav', title: '离题闲聊/玩笑', key: 'nav:radio:sponsor.mode.filler', summary: '', pageId: 'radio:sponsor.mode.filler' },
      { type: 'nav', title: '填充内容/前黑/后黑', key: 'nav:radio:sponsor.mode.padding', summary: '', pageId: 'radio:sponsor.mode.padding' },
      { type: 'nav', title: '音乐:非音乐部分', key: 'nav:radio:sponsor.mode.music_offtopic', summary: '', pageId: 'radio:sponsor.mode.music_offtopic' },
      { type: 'nav', title: '惊吓片段', key: 'nav:radio:sponsor.mode.jumpscare', summary: '', pageId: 'radio:sponsor.mode.jumpscare' },
      { type: 'nav', title: '精彩时刻/重点', key: 'nav:radio:sponsor.mode.poi_highlight', summary: '', pageId: 'radio:sponsor.mode.poi_highlight' },
      { type: 'nav', title: '独家访问/抢先体验', key: 'nav:radio:sponsor.mode.exclusive_access', summary: '', pageId: 'radio:sponsor.mode.exclusive_access' },
      { type: 'section', title: '提示' },
      { type: 'switch', title: '跳过后提示', key: 'sponsor.notify.skipped', summary: '自动跳过成功时弹出「已跳过：…」', value: false },
      { type: 'switch', title: '发现片段提示', key: 'sponsor.notify.found', summary: '进入视频检测到片段时弹一次汇总', value: false },
      { type: 'switch', title: '请求失败提示', key: 'sponsor.notify.error', summary: '片段服务器不可达或异常时提示（默认关）', value: false },
      { type: 'section', title: '显示' },
      { type: 'switch', title: '进度条标记', key: 'sponsor.ui.markers', summary: '在播放器进度条上画分类色块（颜色与浏览器插件一致）', value: false },
      { type: 'switch', title: '首页封面标签', key: 'sponsor.thumb_label', summary: '首页推荐流的卡片封面上标出分类角标（走轻量接口，按哈希前缀缓存 1 小时）', value: false },
      { type: 'nav', title: '跳过按钮显示时长', key: 'nav:radio:sponsor.skip_button.duration', summary: '', pageId: 'radio:sponsor.skip_button.duration' },
      { type: 'section', title: '白名单与锁定' },
      { type: 'text', title: 'UP 主白名单', key: 'sponsor.whitelist', value: '', lines: 1, hint: '每行一个 mid（纯数字）；名单里的 UP 主不做空降', summary: '' },
      { type: 'section', title: '账号与统计' },
      { type: 'info', title: '私有用户 ID', key: 'info:私有用户 ID', summary: '' },
      { type: 'text', title: '公开用户名', key: 'sponsor.username', value: '', lines: 1, hint: '3–30 字符；留空 = 清除', summary: '' },
      { type: 'info', title: '公开 ID（派生）', key: 'info:公开 ID（派生）', summary: '' },
      { type: 'info', title: '本地统计', key: 'info:本地统计', summary: '' },
      { type: 'action', title: '清空本地统计', key: 'preview.sponsor.37', summary: '只清本机的跳过次数与节省时长，不影响服务端数据' },
      { type: 'info', title: '贡献数据', key: 'info:贡献数据', summary: '' },
      { type: 'action', title: '刷新贡献数据', key: 'preview.sponsor.39', summary: '重新向服务器拉取一次' },
      { type: 'info', title: '用户资料', key: 'info:用户资料', summary: '' },
      { type: 'action', title: '刷新用户资料', key: 'preview.sponsor.41', summary: '拉取声誉、VIP、警告数与片段统计' },
    ],
    'radio:sponsor.mode.sponsor': [
      // 分类「付费推广、推荐和直接广告」的圆点档位（与 MenuKit.MODE_LABELS 逐字一致）
      { type: 'radio', title: '付费推广、推荐和直接广告', key: 'sponsor.mode.sponsor', summary: '', value: 'AUTO_SKIP',
        options: [
          { value: 'AUTO_SKIP', label: '自动跳过' },
          { value: 'MANUAL_SKIP', label: '手动跳过（标注，点击才跳）' },
          { value: 'SHOW_OVERLAY', label: '仅标注（不跳转）' },
          { value: 'DISABLED', label: '关闭' }
        ] },
    ],
    'radio:sponsor.mode.selfpromo': [
      // 分类「捐赠、会员、周边或无偿推广」的圆点档位（与 MenuKit.MODE_LABELS 逐字一致）
      { type: 'radio', title: '捐赠、会员、周边或无偿推广', key: 'sponsor.mode.selfpromo', summary: '', value: 'MANUAL_SKIP',
        options: [
          { value: 'AUTO_SKIP', label: '自动跳过' },
          { value: 'MANUAL_SKIP', label: '手动跳过（标注，点击才跳）' },
          { value: 'SHOW_OVERLAY', label: '仅标注（不跳转）' },
          { value: 'DISABLED', label: '关闭' }
        ] },
    ],
    'radio:sponsor.mode.interaction': [
      // 分类「点赞、投币、关注等提醒」的圆点档位（与 MenuKit.MODE_LABELS 逐字一致）
      { type: 'radio', title: '点赞、投币、关注等提醒', key: 'sponsor.mode.interaction', summary: '', value: 'MANUAL_SKIP',
        options: [
          { value: 'AUTO_SKIP', label: '自动跳过' },
          { value: 'MANUAL_SKIP', label: '手动跳过（标注，点击才跳）' },
          { value: 'SHOW_OVERLAY', label: '仅标注（不跳转）' },
          { value: 'DISABLED', label: '关闭' }
        ] },
    ],
    'radio:sponsor.mode.intro': [
      // 分类「没有实际内容的过场或开场动画」的圆点档位（与 MenuKit.MODE_LABELS 逐字一致）
      { type: 'radio', title: '没有实际内容的过场或开场动画', key: 'sponsor.mode.intro', summary: '', value: 'MANUAL_SKIP',
        options: [
          { value: 'AUTO_SKIP', label: '自动跳过' },
          { value: 'MANUAL_SKIP', label: '手动跳过（标注，点击才跳）' },
          { value: 'SHOW_OVERLAY', label: '仅标注（不跳转）' },
          { value: 'DISABLED', label: '关闭' }
        ] },
    ],
    'radio:sponsor.mode.outro': [
      // 分类「没有实际内容的致谢或片尾画面」的圆点档位（与 MenuKit.MODE_LABELS 逐字一致）
      { type: 'radio', title: '没有实际内容的致谢或片尾画面', key: 'sponsor.mode.outro', summary: '', value: 'MANUAL_SKIP',
        options: [
          { value: 'AUTO_SKIP', label: '自动跳过' },
          { value: 'MANUAL_SKIP', label: '手动跳过（标注，点击才跳）' },
          { value: 'SHOW_OVERLAY', label: '仅标注（不跳转）' },
          { value: 'DISABLED', label: '关闭' }
        ] },
    ],
    'radio:sponsor.mode.preview': [
      // 分类「回顾、概要或稍后内容的预告」的圆点档位（与 MenuKit.MODE_LABELS 逐字一致）
      { type: 'radio', title: '回顾、概要或稍后内容的预告', key: 'sponsor.mode.preview', summary: '', value: 'SHOW_OVERLAY',
        options: [
          { value: 'AUTO_SKIP', label: '自动跳过' },
          { value: 'MANUAL_SKIP', label: '手动跳过（标注，点击才跳）' },
          { value: 'SHOW_OVERLAY', label: '仅标注（不跳转）' },
          { value: 'DISABLED', label: '关闭' }
        ] },
    ],
    'radio:sponsor.mode.filler': [
      // 分类「对理解主题非必需的离题内容」的圆点档位（与 MenuKit.MODE_LABELS 逐字一致）
      { type: 'radio', title: '对理解主题非必需的离题内容', key: 'sponsor.mode.filler', summary: '', value: 'DISABLED',
        options: [
          { value: 'AUTO_SKIP', label: '自动跳过' },
          { value: 'MANUAL_SKIP', label: '手动跳过（标注，点击才跳）' },
          { value: 'SHOW_OVERLAY', label: '仅标注（不跳转）' },
          { value: 'DISABLED', label: '关闭' }
        ] },
    ],
    'radio:sponsor.mode.padding': [
      // 分类「黑屏或与主体无关的填充画面」的圆点档位（与 MenuKit.MODE_LABELS 逐字一致）
      { type: 'radio', title: '黑屏或与主体无关的填充画面', key: 'sponsor.mode.padding', summary: '', value: 'AUTO_SKIP',
        options: [
          { value: 'AUTO_SKIP', label: '自动跳过' },
          { value: 'MANUAL_SKIP', label: '手动跳过（标注，点击才跳）' },
          { value: 'SHOW_OVERLAY', label: '仅标注（不跳转）' },
          { value: 'DISABLED', label: '关闭' }
        ] },
    ],
    'radio:sponsor.mode.music_offtopic': [
      // 分类「音乐视频中的非音乐部分」的圆点档位（与 MenuKit.MODE_LABELS 逐字一致）
      { type: 'radio', title: '音乐视频中的非音乐部分', key: 'sponsor.mode.music_offtopic', summary: '', value: 'AUTO_SKIP',
        options: [
          { value: 'AUTO_SKIP', label: '自动跳过' },
          { value: 'MANUAL_SKIP', label: '手动跳过（标注，点击才跳）' },
          { value: 'SHOW_OVERLAY', label: '仅标注（不跳转）' },
          { value: 'DISABLED', label: '关闭' }
        ] },
    ],
    'radio:sponsor.mode.jumpscare': [
      // 分类「突然的惊吓画面或音效」的圆点档位（与 MenuKit.MODE_LABELS 逐字一致）
      { type: 'radio', title: '突然的惊吓画面或音效', key: 'sponsor.mode.jumpscare', summary: '', value: 'AUTO_SKIP',
        options: [
          { value: 'AUTO_SKIP', label: '自动跳过' },
          { value: 'MANUAL_SKIP', label: '手动跳过（标注，点击才跳）' },
          { value: 'SHOW_OVERLAY', label: '仅标注（不跳转）' },
          { value: 'DISABLED', label: '关闭' }
        ] },
    ],
    'radio:sponsor.mode.poi_highlight': [
      // 分类「视频的精彩时刻或重点（跳到某个时间点）」的圆点档位（与 MenuKit.MODE_LABELS 逐字一致）
      { type: 'radio', title: '视频的精彩时刻或重点（跳到某个时间点）', key: 'sponsor.mode.poi_highlight', summary: '', value: 'MANUAL_SKIP',
        options: [
          { value: 'AUTO_SKIP', label: '自动跳过' },
          { value: 'MANUAL_SKIP', label: '手动跳过（标注，点击才跳）' },
          { value: 'SHOW_OVERLAY', label: '仅标注（不跳转）' },
          { value: 'DISABLED', label: '关闭' }
        ] },
    ],
    'radio:sponsor.mode.exclusive_access': [
      // 分类「会员或付费专属内容的推广」的圆点档位（与 MenuKit.MODE_LABELS 逐字一致）
      { type: 'radio', title: '会员或付费专属内容的推广', key: 'sponsor.mode.exclusive_access', summary: '', value: 'SHOW_OVERLAY',
        options: [
          { value: 'AUTO_SKIP', label: '自动跳过' },
          { value: 'MANUAL_SKIP', label: '手动跳过（标注，点击才跳）' },
          { value: 'SHOW_OVERLAY', label: '仅标注（不跳转）' },
          { value: 'DISABLED', label: '关闭' }
        ] },
    ],
    'radio:sponsor.skip_button.duration': [
      { type: 'radio', title: '跳过按钮显示时长', key: 'sponsor.skip_button.duration', summary: '', value: 'segment',
        options: [
          { value: 'segment', label: '片段时长（一直显示）' },
          { value: '5s', label: '5 秒' },
          { value: '3s', label: '3 秒' }
        ] },
    ],
    'customize_player': [
      { type: 'section', title: '清晰度' },
      { type: 'nav', title: '半屏清晰度', key: 'nav:radio:roam.qn.half_screen', summary: '', pageId: 'radio:roam.qn.half_screen' },
      { type: 'nav', title: 'Wi-Fi网络视频全屏清晰度', key: 'nav:radio:roam.qn.full_screen_wifi', summary: '', pageId: 'radio:roam.qn.full_screen_wifi' },
      { type: 'nav', title: '移动网络视频全屏清晰度', key: 'nav:radio:roam.qn.full_screen_mobile', summary: '', pageId: 'radio:roam.qn.full_screen_mobile' },
      { type: 'nav', title: '小窗清晰度', key: 'nav:radio:roam.qn.mini_window', summary: '', pageId: 'radio:roam.qn.mini_window' },
      { type: 'switch', title: '开启会员画质', key: 'roam.trial_vip_quality', summary: '', value: false },
      { type: 'switch', title: '开启会员音频', key: 'roam.member_audio', summary: '', value: false },
      { type: 'switch', title: '去除免费试看会员画质提示', key: 'roam.disable_try_watch_vip_quality', summary: '', value: false },
      { type: 'section', title: '字幕' },
      { type: 'switch', title: '生成字幕', key: 'roam.subtitle_generate', summary: '', value: false },
      { type: 'nav', title: '翻译服务提供商', key: 'nav:radio:roam.subtitle.translate', summary: '', pageId: 'radio:roam.subtitle.translate' },
      { type: 'nav', title: '字幕样式', key: 'nav:customize_player.11', pageId: 'customize_subtitle_style' },
      { type: 'switch', title: '自动选择AI中文字幕', key: 'roam.dm.auto_select_ai_subtitle', summary: '', value: false },
      { type: 'switch', title: '强制简中字幕', key: 'roam.subtitle_force_hans', summary: '', value: false },
      { type: 'switch', title: '生成轨带简繁转换参数（需先开强制简中字幕）', key: 'roam.subtitle_inject_t2cn', summary: '', value: false },
      { type: 'switch', title: '强制双语字幕', key: 'roam.subtitle_force_multi', summary: '', value: false },
      { type: 'switch', title: '锁定字幕位置', key: 'roam.subtitle_lock_position', summary: '', value: false },
      { type: 'section', title: '速度' },
      { type: 'nav', title: '长按播放速度', key: 'nav:radio:roam.player.long_press_speed', summary: '', pageId: 'radio:roam.player.long_press_speed' },
      { type: 'switch', title: '禁止长按倍速播放', key: 'roam.player.no_longpress_speed', summary: '', value: false },
      { type: 'switch', title: '记住播放速度变化', key: 'roam.playback_speed', summary: '', value: false },
      { type: 'section', title: '其它' },
      { type: 'switch', title: '全局关闭章节进度条', key: 'roam.dm.disable_segmented_section', summary: '', value: false },
      { type: 'switch', title: '小窗播放时禁止自动连播相关视频', key: 'roam.dm.disable_auto_next_play', summary: '', value: false },
      { type: 'switch', title: '重定义双指缩放手势', key: 'roam.player.pinch_ratio', summary: '', value: false },
      { type: 'switch', title: '禁止直播及视频P2P上传', key: 'roam.disable_p2p_upload', summary: '', value: false },
      { type: 'cycle', title: '解码方式', key: 'decoder_mode', summary: '', label: '', value: '' },
    ],
    'radio:roam.qn.half_screen': [
      { type: 'radio', title: '半屏清晰度', key: 'roam.qn.half_screen', summary: '', value: '0',
        options: [
          { value: '0', label: '默认' },
          { value: '1', label: '跟随全屏清晰度' },
          { value: '127', label: '8K 超高清' },
          { value: '126', label: '杜比视界' },
          { value: '125', label: 'HDR 真彩' },
          { value: '120', label: '4K 超清' },
          { value: '116', label: '1080P 60帧' },
          { value: '112', label: '1080P 高码率' },
          { value: '80', label: '1080P 高清' },
          { value: '74', label: '720P 60帧' },
          { value: '64', label: '720P 高清' },
          { value: '32', label: '480P 清晰' },
          { value: '16', label: '360P 流畅' },
          { value: '6', label: '240P 极速' },
        ] },
    ],
    'radio:roam.qn.full_screen_wifi': [
      { type: 'radio', title: 'Wi-Fi网络视频全屏清晰度', key: 'roam.qn.full_screen_wifi', summary: '', value: '0',
        options: [
          { value: '0', label: '默认' },
          { value: '127', label: '8K 超高清' },
          { value: '126', label: '杜比视界' },
          { value: '125', label: 'HDR 真彩' },
          { value: '120', label: '4K 超清' },
          { value: '116', label: '1080P 60帧' },
          { value: '112', label: '1080P 高码率' },
          { value: '80', label: '1080P 高清' },
          { value: '74', label: '720P 60帧' },
          { value: '64', label: '720P 高清' },
          { value: '32', label: '480P 清晰' },
          { value: '16', label: '360P 流畅' },
          { value: '6', label: '240P 极速' },
        ] },
    ],
    'radio:roam.qn.full_screen_mobile': [
      { type: 'radio', title: '移动网络视频全屏清晰度', key: 'roam.qn.full_screen_mobile', summary: '', value: '0',
        options: [
          { value: '0', label: '默认' },
          { value: '127', label: '8K 超高清' },
          { value: '126', label: '杜比视界' },
          { value: '125', label: 'HDR 真彩' },
          { value: '120', label: '4K 超清' },
          { value: '116', label: '1080P 60帧' },
          { value: '112', label: '1080P 高码率' },
          { value: '80', label: '1080P 高清' },
          { value: '74', label: '720P 60帧' },
          { value: '64', label: '720P 高清' },
          { value: '32', label: '480P 清晰' },
          { value: '16', label: '360P 流畅' },
          { value: '6', label: '240P 极速' },
        ] },
    ],
    'radio:roam.qn.mini_window': [
      { type: 'radio', title: '小窗清晰度', key: 'roam.qn.mini_window', summary: '', value: '0',
        options: [
          { value: '0', label: '默认' },
          { value: '1', label: '跟随全屏清晰度' },
          { value: '127', label: '8K 超高清' },
          { value: '126', label: '杜比视界' },
          { value: '125', label: 'HDR 真彩' },
          { value: '120', label: '4K 超清' },
          { value: '116', label: '1080P 60帧' },
          { value: '112', label: '1080P 高码率' },
          { value: '80', label: '1080P 高清' },
          { value: '74', label: '720P 60帧' },
          { value: '64', label: '720P 高清' },
          { value: '32', label: '480P 清晰' },
          { value: '16', label: '360P 流畅' },
          { value: '6', label: '240P 极速' },
        ] },
    ],
    'radio:roam.subtitle.translate': [
      { type: 'radio', title: '翻译服务提供商', key: 'roam.subtitle.translate', summary: '', value: 'off',
        options: [
          { value: 'off', label: '关闭（用站内翻译）' },
          { value: 'microsoft', label: '微软翻译（免密钥）' },
          { value: 'google', label: '谷歌翻译（免密钥）' },
        ] },
    ],
    'radio:roam.player.long_press_speed': [
      { type: 'radio', title: '长按播放速度', key: 'roam.player.long_press_speed', summary: '', value: '0',
        options: [
          { value: '0', label: '关闭（长按沿用宿主默认）' },
          { value: '1.5', label: '1.5x' },
          { value: '2.0', label: '2.0x' },
          { value: '2.5', label: '2.5x' },
          { value: '3.0', label: '3.0x' },
          { value: '4.0', label: '4.0x' },
        ] },
    ],
    'customize_subtitle_style': [
      { type: 'section', title: '字幕样式' },
      { type: 'switch', title: '自定义字幕样式', key: 'roam.subtitle_style_enabled', summary: '', value: false },
      { type: 'subtitlepreview', title: '字幕预览', key: 'preview:subtitle', summary: '' },
      { type: 'slider', title: '字幕字号（竖屏）', key: 'roam.subtitle_style_font_size', summary: '', unit: 'sp', min: 0, max: 100, step: 1, decimals: 0, value: 0, enabled: true },
      { type: 'slider', title: '字幕字号（横屏）', key: 'roam.subtitle_style_font_size_land', summary: '', unit: 'sp', min: 0, max: 100, step: 1, decimals: 0, value: 0, enabled: true },
      { type: 'slider', title: '字幕描边宽度', key: 'roam.subtitle_style_stroke_width', summary: '', unit: '', min: 0, max: 100, step: 1, decimals: 0, value: 0, enabled: true },
      { type: 'color', title: '字幕填充色', key: 'roam.subtitle_style_fill_color', summary: '', palette: ['#ffffff', '#000000', '#ff3b30', '#ffcc00', '#34c759', '#0a84ff'], value: '#ffffff', enabled: true },
      { type: 'color', title: '字幕描边色', key: 'roam.subtitle_style_stroke_color', summary: '', palette: ['#ffffff', '#000000', '#ff3b30', '#ffcc00', '#34c759', '#0a84ff'], value: '#ffffff', enabled: true },
      { type: 'switch', title: '字幕加粗', key: 'roam.subtitle_style_bold', summary: '字幕文本加粗（走画笔 setFakeBoldText）', value: false },
      { type: 'switch', title: '去掉字幕背景', key: 'roam.subtitle_style_remove_bg', summary: '不再绘制字幕底框（短路画布的 drawPath）', value: false },
      { type: 'slider', title: '字幕位置偏移', key: 'roam.subtitle_style_offset_dp', summary: '', unit: 'dp', min: 0, max: 100, step: 1, decimals: 0, value: 0, enabled: true },
      { type: 'action', title: '字幕字体文件', key: 'roam.subtitle_style_typeface', summary: '' },
      { type: 'switch', title: '字幕阴影效果', key: 'roam.subtitle_style_shadow', summary: '给字幕加一层投影（画笔 setShadowLayer），浅色画面上更清楚', value: false },
      { type: 'slider', title: '阴影半径', key: 'roam.subtitle_style_shadow_radius', summary: '', unit: '', min: 0, max: 100, step: 1, decimals: 0, value: 0, enabled: true },
    ],
    'customize_live_room': [
      { type: 'section', title: '直播间' },
      { type: 'switch', title: '禁止滑动切换直播间', key: 'roam.live.no_switch', summary: '', value: false },
      { type: 'switch', title: '禁用双击点赞', key: 'roam.live.double_pause', summary: '', value: false },
      { type: 'nav', title: '净化直播间浮窗', key: 'nav:checklist:live_purify', summary: '', pageId: 'checklist:live_purify' },
      { type: 'switch', title: '移除马赛克遮罩', key: 'adblock.no_live_mask', summary: '', value: false },
      { type: 'switch', title: '默认原画', key: 'roam.live.max_qn', summary: '', value: false },
      { type: 'switch', title: '禁止自动开启小窗播放', key: 'roam.live_float', summary: '', value: false },
      { type: 'switch', title: '移除水印', key: 'roam.remove_live_watermark', summary: '', value: false },
      { type: 'switch', title: '屏蔽实名认证弹窗', key: 'roam.live_no_block', summary: '', value: false },
    ],
    'checklist:live_purify': [
      { type: 'checklist', title: '', key: 'live_purify_items', pageId: 'checklist:live_purify',
        items: [
          { title: '关注引导卡', checked: false },
          { title: '心愿单卡', checked: false },
          { title: '横幅', checked: false },
          { title: '礼星挂件', checked: false },
          { title: '连击信息', checked: false },
        ], emptyText: '没有可选浮窗项' },
    ],
    'customize_video_detail': [
      { type: 'section', title: '视频详情页' },
      { type: 'switch', title: '自动点赞', key: 'roam.auto_like', summary: '', value: false },
      { type: 'switch', title: '笔记图片长按预览保存', key: 'roam.save_image', summary: '', value: false },
      { type: 'switch', title: '解除播放限制', key: 'roam.unlock_play_limit', summary: '', value: false },
      { type: 'switch', title: '移除视频浮窗', key: 'adblock.rm_cmd_dms', summary: '', value: false },
      { type: 'switch', title: '屏蔽弹幕氛围反馈', key: 'adblock.dm_feedback', summary: '', value: false },
      { type: 'switch', title: '屏蔽关注UP主引导', key: 'roam.video.block_fan_guide', summary: '', value: false },
      { type: 'switch', title: '移除充电按钮', key: 'compat.charge_entry', summary: '', value: false },
      { type: 'switch', title: '屏蔽直播预约横幅', key: 'adblock.liveorder', summary: '', value: false },
      { type: 'switch', title: '隐藏活动标签', key: 'roam.video.hide_activity_tab', summary: '', value: false },
      { type: 'switch', title: '不锁定屏幕旋转方向', key: 'roam.nolock_orientation', summary: '', value: false },
      { type: 'switch', title: '时间点空降', key: 'roam.dm.time_airborne', summary: '', value: false },
      { type: 'switch', title: '移除推广', key: 'adblock.relatepromo', summary: '', value: false },
      { type: 'switch', title: '移除视频下方的分集列表', key: 'adblock.rm_ugc_season', summary: '', value: false },
      { type: 'switch', title: '仅UP主投稿视频', key: 'roam.video.relate_only_av', summary: '', value: false },
      { type: 'switch', title: '移除所有内容', key: 'roam.video.relate_nothing', summary: '', value: false },
      { type: 'info', title: '按关键词过滤（视频下方推荐）', key: 'info:按关键词过滤（视频下方推荐）', summary: '' },
      { type: 'section', title: '评论' },
      { type: 'switch', title: '屏蔽评论引导', key: 'adblock.comment_guide', summary: '', value: false },
      { type: 'switch', title: '屏蔽评论氛围反馈', key: 'adblock.comment.feedback', summary: '', value: false },
      { type: 'switch', title: '屏蔽评论区', key: 'adblock.block_comment', summary: '', value: false },
      { type: 'switch', title: '报告评论审查结果', key: 'roam.comment_check', summary: '', value: false },
      { type: 'switch', title: '允许非会员用户上传GIF动图', key: 'roam.unlock_gif', summary: '', value: false },
      { type: 'switch', title: '屏蔽仅“@xxx”评论', key: 'adblock.comment.onlyat', summary: '', value: false },
      { type: 'switch', title: '屏蔽UP主带货评论', key: 'adblock.comment.goods', summary: '', value: false },
      { type: 'action', title: '评论关键词过滤', key: 'preview.customize_video_detail.25', summary: '' },
      { type: 'switch', title: '评论关键词按正则解释', key: 'adblock.comment.regex', summary: '', value: false },
      { type: 'cycle', title: '按评论等级过滤', key: 'adblock.comment.level', summary: '', label: '', value: '' },
      { type: 'switch', title: '修复图文评论', key: 'compat.comment_image', summary: '', value: false },
      { type: 'section', title: '广告' },
      { type: 'switch', title: '屏蔽番剧页面广告', key: 'adblock.block_bangumi_ads', summary: '', value: false },
      { type: 'switch', title: '移除UP主大会员标识', key: 'adblock.rm_up_vip_label', summary: '', value: false },
      { type: 'switch', title: '移除UP主荣誉/认证标识', key: 'adblock.honor', summary: '', value: false },
      { type: 'section', title: '其它' },
      { type: 'switch', title: '禁止自动订阅合集', key: 'roam.no_auto_subscribe', summary: '', value: false },
      { type: 'switch', title: '过滤渐变色弹幕', key: 'roam.block_colorful_dm', summary: '', value: false },
      { type: 'switch', title: '修复合集分P播放', key: 'compat.ugc_season_multipart', summary: '', value: false },
      { type: 'switch', title: '修复稍后再看', key: 'compat.watch_later', summary: '', value: false },
    ],
    'space': [
      { type: 'section', title: '用户空间页' },
      { type: 'switch', title: '修复UP主空间', key: 'roam.fix_space', summary: '', value: false },
      { type: 'switch', title: '修复小站图文', key: 'compat.small_station', summary: '', value: false },
      { type: 'switch', title: '添加专栏标签', key: 'roam.add_article_tab', summary: '', value: false },
      { type: 'switch', title: '允许查看拉黑你的UP主空间', key: 'roam.space.ignore_blacklist', summary: '', value: false },
      { type: 'switch', title: '复制UID时去掉“UID:”前缀', key: 'roam.uid_copy_no_prefix', summary: '', value: false },
      { type: 'nav', title: '需要屏蔽的元素', key: 'nav:checklist:space_elements', summary: '', pageId: 'checklist:space_elements' },
      { type: 'switch', title: '净化用户空间', key: 'adblock.purify_space', summary: '', value: false },
    ],
    'checklist:space_elements': [
      { type: 'checklist', title: '', key: 'space_elements_items', pageId: 'checklist:space_elements',
        items: [
          { title: '分页：主页', checked: false },
          { title: '分页：动态', checked: false },
          { title: '分页：投稿', checked: false },
          { title: '分页：商品', checked: false },
          { title: '分页：追番', checked: false },
          { title: '分页：课堂', checked: false },
          { title: '直播', checked: false },
          { title: '充电', checked: false },
          { title: '大航海', checked: false },
          { title: '推广橱窗', checked: false },
          { title: '视频', checked: false },
          { title: '专栏', checked: false },
          { title: '音频', checked: false },
          { title: '最近追番', checked: false },
          { title: '最近投币', checked: false },
          { title: '最近点赞', checked: false },
          { title: '最近追漫', checked: false },
          { title: '玩的游戏', checked: false },
          { title: '课堂', checked: false },
          { title: '粉丝装扮', checked: false },
          { title: '收藏夹', checked: false },
          { title: 'comic list', checked: false },
          { title: 'ugc season list', checked: false },
          { title: '数字藏品展现', checked: false },
          { title: 'NFT头像', checked: false },
        ], emptyText: '没有可屏蔽元素' },
    ],
    'search': [
      { type: 'section', title: '搜索页' },
      { type: 'switch', title: '开启其它地区番剧搜索', key: 'roam.search_area_bangumi', summary: '', value: false },
      { type: 'switch', title: '开启其它地区影剧搜索', key: 'roam.search_area_movie', summary: '', value: false },
      { type: 'nav', title: '净化搜索页面', key: 'nav:checklist:search_purify', summary: '', pageId: 'checklist:search_purify' },
      { type: 'nav', title: '按类型净化搜索结果', key: 'nav:checklist:search_types', summary: '', pageId: 'checklist:search_types' },
      { type: 'text', title: '按关键词净化搜索结果', key: 'adblock.search.keywords', enabledKey: 'adblock.search.keywords_on', value: '', enabled: true, lines: 2, hint: '逗号分隔（中英文逗号都行）' },
      { type: 'switch', title: '屏蔽评论关键词搜索', key: 'adblock.word_search', summary: '', value: false },
    ],
    'checklist:search_purify': [
      { type: 'checklist', title: '', key: 'search_purify_items', pageId: 'checklist:search_purify',
        items: [
          { title: '默认关键词', checked: false },
          { title: '热搜', checked: false },
          { title: '发现', checked: false },
        ], emptyText: '没有可净化区块' },
    ],
    'checklist:search_types': [
      { type: 'checklist', title: '', key: 'search_types_items', pageId: 'checklist:search_types',
        items: [
          { title: '热搜横幅', checked: false },
          { title: '投稿视频', checked: false },
          { title: '相关搜索', checked: false },
          { title: '游戏', checked: false },
          { title: 'UP主', checked: false },
          { title: '广告', checked: false },
          { title: '漫画', checked: false },
          { title: '频道', checked: false },
          { title: '番剧', checked: false },
          { title: '话题', checked: false },
          { title: '合集', checked: false },
          { title: '专栏', checked: false },
          { title: '动态', checked: false },
          { title: '直播', checked: false },
          { title: '课堂', checked: false },
        ], emptyText: '没有可屏蔽类型' },
    ],
    'misc': [
      { type: 'cycle', title: '评论最大行数', key: 'roam.text_fold.comment_max_lines', summary: '', label: '', value: '' },
      { type: 'cycle', title: '动态最大行数', key: 'roam.text_fold.dyn_max_lines', summary: '', label: '', value: '' },
      { type: 'cycle', title: '动态展开全文阈值', key: 'roam.text_fold.dyn_lines_to_all', summary: '', label: '', value: '' },
      { type: 'section', title: '杂项' },
      { type: 'switch', title: '关闭青少年模式弹窗', key: 'roam.teenagers_dialog', summary: '仍可从侧滑菜单进入青少年模式', value: false },
      { type: 'switch', title: '隐藏关注按钮', key: 'roam.hide_follow_button', summary: '隐藏评论、动态等右上角的关注按钮', value: false },
      { type: 'info', title: '按需下载组件库', key: 'info:按需下载组件库', summary: '7.4.0 无实现点：`app/resource/v1` 里没有任何方法收 `ListReq`，`LegacyResourceMoss` 只有 `download`' },
      { type: 'switch', title: '原生音乐通知样式', key: 'roam.music_notification', summary: '强制音乐通知为原生样式', value: false },
      { type: 'switch', title: '数量精确展示', key: 'roam.number.exact', summary: '我的页面及个人空间页动态、关注、粉丝、获赞数等展示精确数量；本模块钩宿主 NumberFormat，覆盖面比上游略宽（如实半装）', value: false },
      { type: 'switch', title: '自动领取卡券及经验', key: 'roam.auto_coupon', summary: '大会员自动领取每月B币券、装扮体验卡、每日观看及分享视频经验等；本模块在宿主启动 2s 后自己调一遍接口，用「复制 access_key」抓到的密钥做身份（半装：拿不到宿主 Cookie，未抓过密钥时跳过）', value: false },
      { type: 'cycle', title: '调整显示大小', key: 'roam.display.scale', summary: '', label: '', value: '' },
      { type: 'switch', title: '显示AV号', key: 'roam.enable_av', summary: '视频详情页显示为AV号；同时净化分享启用时，分享链接中的BV号也将被替换为AV号', value: false },
      { type: 'info', title: '允许三方APP访问私有存储', key: 'info:允许三方APP访问私有存储', summary: '结构类功能（Manifest）：需改 `android:manageSpaceActivity`，运行期改不了' },
      { type: 'switch', title: '禁用AVIF图像格式', key: 'adblock.disable_avif', summary: '当遇到保存的图片不能查看时可启用', value: false },
      { type: 'switch', title: '禁止采集隐私信息', key: 'adblock.disallow_privacy_info', summary: '例如已安装应用列表，Wi-Fi ssid，DeviceId等', value: false },
      { type: 'switch', title: '禁用打开非官方网页警告', key: 'roam.disable_webview_alert', summary: '禁用内部浏览器打开非官方网页时底部横条警告', value: false },
      { type: 'switch', title: '对话框背景模糊', key: 'roam.dialog_blur', summary: '宿主弹窗背景加模糊；与上游任何条目都不重叠，纯外观项', value: false },
      { type: 'switch', title: '启动哔哩哔哩时自动打开模块菜单', key: 'maint.auto_open_menu', summary: '', value: false },
      { type: 'section', title: '主题' },
      { type: 'info', title: '怎么用', key: 'info:怎么用', summary: '' },
      { type: 'switch', title: '启用自制主题', key: 'roam.custom_theme_enabled', summary: '按下面配置的主色/强调色改写宿主主题色', value: false },
      { type: 'action', title: '自定义主题色', key: 'preview.misc.21', summary: '' },
      { type: 'section', title: '复制' },
      { type: 'info', title: '三态说明', key: 'info:三态说明', summary: '' },
      { type: 'cycle', title: '长按复制行为', key: 'bilipnp.copy_mode', summary: '', label: '', value: '' },
      { type: 'section', title: '分享' },
      { type: 'switch', title: '净化分享链接', key: 'roam.purify_share', summary: '移除分享链接中的跟踪信息，同时替换 b23.tv 短链为原始链接（短链也包含部分跟踪信息）', value: false },
      { type: 'switch', title: '去你大爷的小程序', key: 'roam.mini_program', summary: '以普通网页，而不是小程序的形式分享到QQ或聊天应用', value: false },
      { type: 'section', title: '启动图' },
      { type: 'action', title: '启动 Logo 图片 URL', key: 'preview.misc.29', summary: '' },
      { type: 'action', title: '启动图 URL', key: 'preview.misc.30', summary: '' },
      { type: 'switch', title: '强制满屏启动图', key: 'roam.splash_force_full', summary: '去两头留中间形式满屏，无论是否自定义启动图', value: false },
      { type: 'info', title: '启动图与启动 Logo', key: 'info:启动图与启动 Logo', summary: '' },
      { type: 'section', title: '更新' },
      { type: 'switch', title: '禁止App检查更新', key: 'adblock.block_update', summary: '', value: false },
      { type: 'info', title: '净化开屏页面', key: 'info:净化开屏页面', summary: '去除启动客户端时的推广 —— 由内置的去广告总闸统一管（默认开），不单列开关' },
      { type: 'section', title: '始终启用功能' },
      { type: 'info', title: '说明', key: 'info:说明', summary: '' },
      { type: 'info', title: '带主题的应用图标', key: 'info:带主题的应用图标', summary: '结构类功能（Manifest + 资源表）：需改 `android:icon` 与 adaptive icon 资源，运行期改不了' },
      { type: 'switch', title: '开屏页背景色跟随深色模式', key: 'roam.splash_dark_background', summary: '启动屏背景按深色模式取色；同时适配 Android 12 SplashScreen 特性', value: false },
      { type: 'info', title: '按应用设定语言', key: 'info:按应用设定语言', summary: '结构类功能（Manifest）：需写 `android:localeConfig` / `resources` 属性，运行期改不了' },
      { type: 'info', title: 'APP卸载时保留数据', key: 'info:APP卸载时保留数据', summary: '结构类功能（Manifest）：需写 android:hasFragileUserData=true，运行期改不了' },
    ],
    'tool': [
      { type: 'section', title: '工具' },
      { type: 'action', title: '应用内打开链接', key: 'preview.tool.1', summary: '' },
      { type: 'action', title: '复制访问密钥', key: 'preview.tool.2', summary: '复制当前账号访问密钥（access_key）到剪贴板' },
      { type: 'action', title: '导出缓存视频', key: 'preview.tool.3', summary: '' },
      { type: 'switch', title: '在外部浏览器打开链接', key: 'roam.force_browser', summary: '所有外部链接交给系统浏览器，而不是宿主内置浏览器', value: false },
      { type: 'switch', title: '自定义同时缓存数', key: 'roam.custom_download_thread', summary: '', value: false },
      { type: 'action', title: '设置同时缓存数', key: 'preview.tool.6', summary: '点击设置并发的缓存任务数' },
    ],
    'backup_category': [
      { type: 'section', title: '备份与恢复' },
      { type: 'action', title: '备份配置', key: 'preview.backup_category.1', summary: '把已修改的配置项写成 ${ConfigFiles.EXPORT_NAME}（当前 ${Prefs.snapshot().size} 项）' },
      { type: 'action', title: '恢复配置', key: 'preview.backup_category.2', summary: '读取 ${ConfigFiles.IMPORT_NAME}（不存在则读 ${ConfigFiles.EXPORT_NAME}）并逐键校验后应用' },
      { type: 'action', title: '恢复默认配置', key: 'preview.backup_category.3', summary: '删除本机全部已修改的配置项，回落代码里的默认值（不可撤销）' },
    ],
    'about': [
      { type: 'section', title: '关于' },
      { type: 'info', title: '版本', key: 'info:版本', summary: '${ModuleInfo.VERSION}（未实现 · 上游的「检查更新」指向集成包自己的发行渠道）' },
      { type: 'info', title: '反馈（不移植 · 作者渠道类）', key: 'info:反馈（不移植 · 作者渠道类）', summary: '上游把反馈指向集成包的发行渠道；本模块没有自建渠道，问题请提到本模块仓库' },
      { type: 'info', title: '项目地址', key: 'info:项目地址', summary: '本模块为整合重写，仓库地址见随包 README' },
      { type: 'info', title: 'TG更新频道（不移植 · 作者渠道类）', key: 'info:TG更新频道（不移植 · 作者渠道类）', summary: '上游指向作者的 Telegram 更新频道；本模块没有自建频道，版本变化见随包 README 的更新说明' },
      { type: 'switch', title: '调试模式（本模块：启动时提示运行信息）', key: 'maint.toast_run_info', summary: '宿主启动后弹一条提示，说明模块是否已加载、当前启用了哪些功能', value: false },
      { type: 'action', title: '分享日志', key: 'preview.about.6', summary: '点一下复制日志获取命令（adb logcat -d -s BiliNP）' },
      { type: 'info', title: '运行状态', key: 'info:运行状态', summary: '' },
      { type: 'action', title: '清除 hook 缓存', key: 'preview.about.8', summary: '清理 native 缓存与装钩登记表；重启哔哩哔哩后重新扫描锚点' },
    ],
    'other': [
      { type: 'section', title: '本模块额外项' },
      { type: 'switch', title: '跳过激励视频广告', key: 'roam.skip_reward_ad', summary: '自动跳过宿主各处的激励视频（看完才给奖励的那种）；上游没有这一项', value: false },
    ],
    'search_type': [
      { type: 'info', title: '按类型净化搜索结果', key: 'info:按类型净化搜索结果', summary: '选择要屏蔽的搜索结果类型；全不选 = 不干预（不会删任何结果）' },
    ],
    'purify_search_types': [
      { type: 'info', title: '净化搜索页面', key: 'info:净化搜索页面', summary: '' },
    ],
  };

  function demo(method, args) {
    if (method === 'status') return DEMO_STATUS;
    if (method === 'appearance') return DEMO_APPEARANCE;
    if (method === 'nodes') {
      var page = (args && args.page) || 'root';
      return { page: page, nodes: DEMO_NODES[page] || DEMO_NODES.root };
    }
    /* 勾选列表的真实候选：有宿主时由 Android 侧 MenuBridge.pickItems 提供；
       浏览器预览走这里的演示数据。 */
    if (method === 'pickItems') {
      var which = (args && args.page) || '';
      return DEMO_NODES['pick:' + which] || { title: '未知列表', items: [] };
    }
    if (method === 'pickWrite') return { ok: true };
    if (method === 'logEntries') return DEMO_LOG;
    if (method === 'fontStack') return { stack: 'sans-serif' };
    if (method === 'backupExport') return { msg: '（浏览器预览）无法落盘' };
    if (method === 'backupImport') return { msg: '（浏览器预览）无法读取' };
    if (method === 'backupReset') return { msg: '（浏览器预览）已重置' };
    if (method === 'systemDark') {
      return { dark: !!(global.matchMedia && global.matchMedia('(prefers-color-scheme: dark)').matches) };
    }
    if (method === 'crashLog') {
      return '（浏览器预览）没有崩溃记录\n\n真机上未捕获异常会写进 crash.log，\n这里显示最近的栈。';
    }
    if (method === 'clearCrashLog') return { ok: true };
    if (method === 'saveLog') return { path: '（浏览器预览）无法落盘' };
    if (method === 'shareLog') return { ok: true };
    if (method === 'write') return { ok: true };
    if (method === 'cycle') return { ok: true };
    if (method === 'thumbnails') return [];
    if (method === 'log') {
      return '（浏览器预览）\n1.2 · 2026-10-27\n────────────────────────\n' +
             '[entry] native glass dialog shown\n[webui] page loaded\n[roam] mine_entry clicked';
    }
    if (method === 'wallpaper') return null;
    // 页头两个按钮：浏览器预览里只留痕，不做真实动作（不杀进程、不关窗）
    if (method === 'restartHost' || method === 'exitMenu') {
      if (global.console && console.info) console.info('[preview] ' + method);
      return { ok: true };
    }
    return null;
  }

  global.BiliNPBridge = {
    call: call,
    /** 换壁纸后由 Android 调用，直接给 data URL 或 http URL。 */
    setWallpaper: function (url) {
      if (!url) return;
      global.__lastWallpaper = url;
      var layer = document.getElementById('bg-layer');
      if (layer) {
        layer.style.backgroundImage = "url('" + url + "')";
        layer.classList.add('has-image');
      } else {
        /* 2026-11-10：子页没有 bg-layer 时退到 body，避免「有时没有背景图」
           （从 assets 版搬回源码树 —— 只改打包产物的话 build 一次就没了）。 */
        document.body.style.backgroundImage = "url('" + url + "')";
        document.body.style.backgroundSize = 'cover';
        document.body.style.backgroundPosition = 'center';
      }
      // WebGL 液态玻璃层也要拿到同一张图（它是可见背景，bg-layer 只做兜底）
      if (global.LensFX && global.LensFX.setWallpaper) global.LensFX.setWallpaper(url);
      // 有壁纸时抬高一档膜强度（见 tokens.css 的 html.has-wallpaper）
      document.documentElement.classList.add('has-wallpaper');
    }
  };

  /* ---------------- Android 侧推送入口 ----------------
     WebUiHost 在 onPageFinished / 参数变化时会 evaluateJavascript 调这三个函数。
     它们只把数据交给业务层（BiliNPApp），自己不做任何决定。 */

  /** 壁纸推送：等价于 setWallpaper，名字对齐 WebUiHost.pushWallpaper。 */
  global.__bilinpSetWallpaper = function (url) {
    global.BiliNPBridge.setWallpaper(url);
    // ★ 2026-11-07：用户从「本地图片」选完图后，设置页那行「当前背景」必须跟着改口。
    //   旧行为是文案停在旧的内置编号（如「内置 8」）——用户会以为「选了没生效」，
    //   而其实 MenuBridge.wallpaper() 已经在读 files/bilipnp/custom_bg.jpg 了。
    if (url) {
      var node = document.getElementById('bgCurrent');
      if (node) node.textContent = '本地图片';
    }
  };

  /** 液态玻璃参数推送（原生侧存的是数值，页面负责落到 CSS 变量）。 */
  global.__bilinpApplyLens = function (cfg) {
    if (!cfg || !global.BiliNPApp || !global.BiliNPApp.applyLens) return;
    global.BiliNPApp.applyLens(cfg);
  };

  /** 主动刷新（切换主题/外观后由原生侧触发）。 */
  global.__bilinpRefresh = function (what) {
    if (global.BiliNPApp && global.BiliNPApp.refresh) global.BiliNPApp.refresh(what);
  };
})(window);
