/* ==========================================================================
   app.js — 业务编排
   页面切换、药丸跟随、数据加载、控件绑定、外观变量落地。

   外观变量的唯一落地点是本文件：所有滑杆 → CSS 变量 / 内联样式，
   绝不在别的文件里二次覆盖（见交接文档 §8 的约定）。
   ========================================================================== */

(function (global) {
  'use strict';

  var bridge = global.BiliNPBridge;
  var ui = global.BiliNPUi;

  var PAGES = ['home', 'func', 'log', 'settings', 'sub'];
  var current = 'home';
  var subStack = [];

  /** 自定义色盘在 accent 列表里的下标（Android 侧 AppearanceValues 同步这个约定）。 */
  var CUSTOM_ACCENT = 11;

  /* ---------------- 页面切换 ---------------- */

  function pageEl(name) { return document.getElementById('page-' + name); }

  /* ---------------- 卡片入场弹簧 ----------------
     原版 refreshPageCardsAnimation()：先全部清掉 .in 与 --del，
     再给活动页的每张 .card 按顺序写 --del = i*55ms 并加 .in。

     本项目要改成可重放的写法，原因有两条：
     ① 功能页/子页的卡片是异步渲染的（bridge 回来才建 DOM），
        切页那一刻卡片还不存在，所以渲染完要再补一次；
     ② 同一个 class 反复 add 不会重启动画，必须先 remove + 强制回流。 */

  /** 阶梯间隔取自 tokens.css 的 --card-stagger，避免 JS 与 CSS 各写一份数字。 */
  function cardStagger() {
    var raw = getComputedStyle(document.documentElement)
      .getPropertyValue('--card-stagger').trim();
    var ms = parseFloat(raw);
    return isNaN(ms) ? 55 : ms;
  }

  function replayCards(root) {
    if (!root) return;
    // 首页的三块（状态主卡 + 右列两张小卡）不在 .card 里，要一起弹，
    // 顺序按视觉从上到下：主卡 → 右列上 → 右列下 → 信息卡。
    var cards = root.querySelectorAll('.card, .st-main, .st-mini');
    if (!cards.length) return;

    cards.forEach(function (c) {
      c.classList.remove('spring-in');
      c.style.removeProperty('--del');
    });
    // 强制一次样式计算，让 remove 生效；否则同一帧内 add 不会重启动画
    void root.offsetWidth;

    var step = cardStagger();
    cards.forEach(function (c, i) {
      c.style.setProperty('--del', (i * step) + 'ms');
      c.classList.add('spring-in');
    });
  }

  function switchPage(name) {
    if (PAGES.indexOf(name) < 0 || name === current) return;
    // 离开子页流程就清空栈：否则从别处切回功能页时残留的旧层级还在，
    // 下一次「返回上一页」会退到上一个流程的页面（2026-10-28 验收里复现过）。
    if (name !== 'sub') subStack = [];
    var from = pageEl(current);
    var to = pageEl(name);
    if (!to) return;
    if (from) from.classList.remove('active');
    to.classList.add('active');
    current = name;

    document.querySelectorAll('.dock-tab').forEach(function (tab) {
      tab.setAttribute('aria-selected', tab.dataset.page === name ? 'true' : 'false');
    });

    requestAnimationFrame(movePill);
    /* 动画只在**内容就绪后**弹一次。
       func / sub 的卡片是异步渲染的（要等 bridge 回来才建 DOM）：
       切页这一刻 funcRoot 里要么是旧内容、要么是空 —— 在这里弹一次会立刻再被覆盖，
       用户看到的就是「弹了一下又弹了一下」（2026-10-29 反馈）。
       所以这两页交给 loadFunc / renderSub 在渲染完成后自己 replay；
       home / log / settings 是静态骨架，切页即弹。 */
    if (name === 'home' || name === 'log' || name === 'settings') replayCards(to);
    refreshLens();

    if (name === 'home') loadHome();
    if (name === 'func') loadFunc();
    if (name === 'log') loadLog();
    if (name === 'settings') loadSettings();
  }

  /* ---------------- 药丸跟随 ----------------
     位置由选中 tab 的实测矩形决定，任何宽度/字号下都成立。 */

  var dock = document.getElementById('dockBar');
  var pill = document.getElementById('dockPill');

  function movePill() {
    var active = dock.querySelector('.dock-tab[aria-selected="true"]');
    if (!active) return;
    var dr = dock.getBoundingClientRect();
    var tr = active.getBoundingClientRect();
    pill.style.left = (tr.left - dr.left) + 'px';
    pill.style.top = (tr.top - dr.top) + 'px';
    pill.style.width = tr.width + 'px';
    pill.style.height = tr.height + 'px';
  }

  function initPill() {
    pill.style.transition = 'none';
    movePill();
    requestAnimationFrame(function () { pill.style.transition = ''; });

    /* ★ 2026-10-29 用户：「app 首次进入，首页选中态的大小不对，切换一下页面才对」。
       根因：药丸的 left/width 是**按 dock 里文字的实际矩形**量出来的，
       而 `@font-face` 是异步加载的（`font-display: block`）——
       `initPill()` 在字体还没到位时就量了一遍，拿到的是**兜底字体**下的宽度；
       字体换上来后文字变宽/变窄，药丸却不会自己重算，只有切页时 `movePill()` 才被再调一次
       ⇒ 首屏选中态尺寸不对，切一下就正常。

       修法：字体加载完成后、以及窗口尺寸/可见性变化时，都重算一次（不带动画，避免跳动）。 */
    function resync() {
      var prev = pill.style.transition;
      pill.style.transition = 'none';
      movePill();
      // 强制一次样式计算，确保 none 生效后再恢复过渡
      void pill.offsetWidth;
      pill.style.transition = prev;
    }

    if (document.fonts && document.fonts.ready) {
      document.fonts.ready.then(resync).catch(function () {});
    }
    // 兜底：字体 ready 之后可能还有一次布局微调，稍后再补一次
    setTimeout(resync, 120);
    setTimeout(resync, 500);

    if (global.addEventListener) {
      global.addEventListener('load', resync);
      global.addEventListener('pageshow', resync);
      if (global.ResizeObserver && dock) {
        new ResizeObserver(resync).observe(dock);
      }
    }
  }

  /* ---------------- 数据加载 ---------------- */

  function setText(id, value) {
    var node = document.getElementById(id);
    if (node) node.textContent = (value === null || value === undefined || value === '') ? '--' : value;
  }

  function loadHome() {
    bridge.call('status').then(function (st) {
      if (!st) return;
      applyMode(st);
      var active = !!st.active;
      setText('statusText', active ? '已激活' : '未激活');
      // 右上两个小卡
      setText('moduleVer', st.moduleVersion);
      setText('hostVer', st.hostVersion);
      // 系统信息卡：六项，顺序与页面一致
      setText('frameworkVersion', st.frameworkVersion);
      setText('frameworkApi', st.frameworkApi);
      setText('buildTime', st.buildTime);
      setText('devModel', st.deviceModel);
      setText('devAndroid', st.deviceAndroid);
      setText('devAbi', st.deviceAbi);
      var icon = document.querySelector('.st-main-icon');
      if (icon) icon.style.color = active ? 'var(--ok)' : 'var(--er)';
    });
  }

  /**
   * 按宿主 / App 两种模式调整界面。
   *
   * ★ 2026-10-29 用户：「模块 App 界面也改成模块设置界面一样，只需要首页、功能页、设置页」。
   *   `status.mode === 'app'` 时（模块自己的 Activity 跑同一份页面）：
   *   隐藏**日志页签**与**重启按钮** —— 日志写在宿主私有目录，App 进程读不到；
   *   重启宿主在 App 里也没有意义。
   */
  var appliedMode = null;

  function applyMode(st) {
    var mode = (st && st.mode) === 'app' ? 'app' : 'host';
    if (appliedMode === mode) return;
    appliedMode = mode;
    document.documentElement.setAttribute('data-mode', mode);
    if (mode !== 'app') return;
    document.querySelectorAll('.dock-tab[data-page="log"]').forEach(function (t) {
      t.classList.add('hidden');
    });
    document.querySelectorAll('[data-action="restart"]').forEach(function (b) {
      b.classList.add('hidden');
    });
    // 页面里的「保存/分享日志」按钮同理
    document.querySelectorAll('[data-action^="log-"]').forEach(function (b) {
      b.classList.add('hidden');
    });
  }

  /**
   * 写操作后重取当前子页（2026-10-31 用户：「预览也没变化啊」）。
   *
   * 根因：WebUI 的 `write` 只把值送回 Android，**页面自己不会重取节点**，
   * 所以字幕预览这种「读当前配置画出来的东西」永远是进页面那一刻的样子。
   * 原生侧（ShellView / NativeMenuView）在 onChanged 里会重绘，WebUI 这条链路漏了。
   *
   * 防抖 180ms：拖拖动条时会连发 write，合并成一次重取；重取前记住滚动位置，
   * 回来后还原，避免页面「跳回顶部」。
   */
  var subRefreshTimer = null;
  /**
   * 让**当前子页**重取一次（2026-10-31）。
   *
   * 与 [scheduleSubRefresh] 的区别：这个是**宿主主动叫**的（`WebUiHost.pushRefresh`），
   * 用于「后台异步跑完、结果要立刻贴到行尾」—— 目前是 UPOS 测速。
   * 保留滚动位置，避免用户看到页面自己跳一下。
   */
  function refreshSubPage() {
    if (!subStack.length) return;
    var top = subStack[subStack.length - 1];
    if (!top) return;
    var scroller = document.getElementById('subRoot');
    var y = scroller ? scroller.scrollTop : 0;
    var token = ++navToken;
    bridge.call('nodes', { page: top.pageId }).then(function (data) {
      if (token !== navToken) return;
      if (!data) { renderRetry(document.getElementById('subRoot'), function () { refreshSubPage(); }); return; }
      ui.renderNodes(document.getElementById('subRoot'), data.nodes, nodeHandlers, { onBack: goBack });
      // ★ 2026-11-10：**这里不再 replayCards**。刷新时重播卡片弹簧会让整页
      //   一弹一弹地跳（用户：「重新加载和返回上一页还一直跳动」）。
      //   入场动画只在「首次进入这一页」时播一次（renderSub）。
      if (scroller) scroller.scrollTop = y;
    });
  }
  window.__bilinpRefreshSub = refreshSubPage;

  function scheduleSubRefresh() {
    if (!subStack.length) return;
    if (subRefreshTimer) clearTimeout(subRefreshTimer);
    subRefreshTimer = setTimeout(function () {
      subRefreshTimer = null;
      var top = subStack[subStack.length - 1];
      if (!top) return;
      var scroller = document.getElementById('subRoot');
      var y = scroller ? scroller.scrollTop : 0;
      var token = ++navToken;
      bridge.call('nodes', { page: top.pageId }).then(function (data) {
        if (token !== navToken || !data) return;
        ui.renderNodes(document.getElementById('subRoot'), data.nodes, nodeHandlers, { onBack: goBack });
        // 同上：写操作后的重取也不重播入场动画，避免页面"跳"
        if (scroller) scroller.scrollTop = y;
      });
    }, 180);
  }

  var nodeHandlers = {
    write: function (key, type, value) {
      return bridge.call('write', { key: key, type: type, value: value })
        .then(function (r) {
          // 开关 / 拖动条 / 颜色 / 文本：写完都重取一次当前子页，
          // 让预览、胶囊标签这类「由配置算出来的显示」跟上。
          if (type === 'switch' || type === 'slider' || type === 'color' ||
              type === 'text' || type === 'range' || type === 'cycleIndex') {
            scheduleSubRefresh();
          }
          return r;
        });
    },
    cycle: function (key) {
      return bridge.call('cycle', { key: key });
    },
    /** 档位行：进子页选档（2026-10-30 用户：「和之前一样子页选择」）。 */
    cycleSub: function (node) {
      openCycleSub(node);
    },
    action: function (key) {
      return bridge.call('write', { key: key, type: 'action' });
    },
    nav: function (pageId, title) {
      openSub(pageId, title);
    },
    /** 勾选列表入口行：把节点存起来，再进子页（子页直接用它渲染勾选项）。 */
    checklist: function (node) {
      checklists[node.key] = node;
      openSub(node.key, node.title);
    },
  };

  function loadFunc() {
    if (subStack.length) return;
    // 请求序号：只认最后一次（防迟到响应覆盖新页面）
    var token = ++navToken;
    bridge.call('nodes', { page: 'root' }).then(function (data) {
      if (token !== navToken) return;
      var host = document.getElementById('funcRoot');
      if (!data) { renderRetry(host, function () { loadFunc(); }); return; }
      // 一级入口只按 section 分卡，不画「播放与番剧」这类大标题
      ui.renderNodes(host, data.nodes, nodeHandlers, { hideSectionTitles: true });
      // 卡片是异步建出来的：切页那一刻它们还不存在，渲染完补一次弹簧
      replayCards(pageEl('func'));
    });
  }

  /**
   * 导航序号 —— 每次进子页 / 渲染功能页都 +1。
   *
   * ★ 2026-10-29 用户：「有时点的进去的页面和点的条目项不对版，有时还加载不出来」。
   *   根因：连点两个入口会发两条 `nodes` 请求；先发的如果后到，就会把**先点的那页**画到
   *   后点的标题下面（内容与标题不对版）。这里用序号丢弃过期响应。
   */
  var navToken = 0;

  /** 读取失败占位：带一个可点的重试，绝不静默显示错内容。 */
  function renderRetry(host, retry) {
    ui.clear(host);
    var card = ui.el('div', { class: 'card glass' }, [
      ui.el('div', { class: 'section-title', text: '读取失败' }),
      ui.row('点这里重试', '宿主没有在 8 秒内回包', ui.el('span', { class: 'chevron', text: '\u203A' }),
        { onClick: retry }),
    ]);
    host.appendChild(card);
    replayCards(host.parentNode || host);
  }

  /**
   * 只渲染某一层子页，**不动 subStack**。
   *
   * 为什么要拆开：`goBack()` 原先「先 pop 再 openSub(top)」，而 openSub 内部又 push 一次
   * ⇒ 栈长度原地不变 ⇒ 返回一层后再点「返回上一页」永远停在当前页（用户 2026-10-28 反馈
   * 「只能返回一层后再点只会在当前页无限刷新无法返回」）。返回必须走本函数，不能走 openSub。
   *
   * 子页数据来源有两条：
   * ① `pick:*`（底栏 / 顶部标签 / 我的页）→ `pickItems`，真实候选取自 Android；
   * ② 其余（含 `checklist:*` 按类型过滤 / 屏蔽分区）→ `nodes(page)`，与原生同一份节点树。
   */
  function renderSub(pageId, title) {
    setText('subTitle', title || '功能');
    switchPage('sub');
    var token = ++navToken;
    var host = document.getElementById('subRoot');

    // 档位选择子页（2026-10-30 用户：走子页，不弹窗）
    if (pageId.indexOf('cycle:') === 0) {
      var cyc = cycleChoices[pageId];
      if (!cyc) { host.innerHTML = '<p class="empty">数据已失效，请返回重进</p>'; return; }
      var labels = cyc.options || [];
      var values = cyc.values || [];
      var curVal = cyc.value || '';
      var curIdx = values.indexOf(curVal);
      ui.renderChoiceList(host, cyc.title, labels, curIdx, function (i) {
        bridge.call('write', { key: cyc.key, type: 'cycleIndex', value: i });
        cyc.value = values[i] || String(i);
        cyc.label = labels[i];
        goBack();
      }, { onBack: goBack });
      replayCards(pageEl('sub'));
      return;
    }

    // 宿主侧勾选列表（底栏 / 顶部标签 / 我的页）：真实候选取自 Android
    if (pageId.indexOf('pick:') === 0) {
      var which = pageId.slice(5);
      bridge.call('pickItems', { page: which }).then(function (data) {
        if (token !== navToken) return;
        if (!data) { renderRetry(host, function () { renderSub(pageId, title); }); return; }
        var items = (data.items || []).map(function (x) {
          return typeof x === 'string' ? { title: x, checked: false } : x;
        });
        ui.renderCheckList(host, data.title, items, function (i, checked) {
          items[i].checked = checked;
          var picked = items.filter(function (x) { return x.checked; })
                            .map(function (x) { return x.title; });
          bridge.call('pickWrite', { page: which, values: picked });
        }, { onBack: goBack, emptyText: data.hint || '暂无可选项' });
        replayCards(pageEl('sub'));
      });
      return;
    }

    bridge.call('nodes', { page: pageId }).then(function (data) {
      if (token !== navToken) return;
      if (!data) { renderRetry(host, function () { renderSub(pageId, title); }); return; }
      // 子页最上面单独一条「返回上一页」：页头的 ← 是退出菜单回 B 站，
      // 这条是回上一层菜单，两者语义不同，所以各占一处。
      ui.renderNodes(host, data.nodes, nodeHandlers, { onBack: goBack });
      replayCards(pageEl('sub'));
    });
  }

  /** 进下一层：压栈 + 渲染。 */
  function openSub(pageId, title) {
    subStack.push({ pageId: pageId, title: title });
    renderSub(pageId, title);
  }

  /**
   * 返回上一层：**只 pop、不 push**。
   *
   * 旧实现 `openSub(top)` 会再 push 一次，栈长度原地不变 ⇒ 点多少次都停在当前页
   * （用户 2026-10-28：「返回上一页只能返回一层后再点只会在当前页无限刷新无法返回」）。
   */
  function goBack() {
    subStack.pop();
    if (!subStack.length) { switchPage('func'); return; }
    var top = subStack[subStack.length - 1];
    renderSub(top.pageId, top.title);
  }

  // Android/system Back consumes transient UI first; false means the owner may close.
  function back() {
    var modal = document.getElementById('bgModal');
    if (modal && !modal.classList.contains('hidden')) { closeBgModal(); return true; }
    if (current !== 'sub' || !subStack.length) return false;
    goBack();
    return true;
  }

  /** 当前日志页签：`run` = 运行日志，`crash` = 崩溃日志（2026-10-29 用户要求分两项）。 */
  var logKind = 'run';

/**
   * 日志列表渲染（参照 WeKit）：一条一卡。
   *
   * 数据来自 `logEntries`（Kotlin 侧已切好 `{level, tag, time, message}`，
   * 多行消息已折进同一条），这里只负责画：
   * - 顶部一行：级别色块 + tag + 时间（长消息右侧多一个展开箭头）
   * - 下面等宽正文；超过 5 行折叠成「前 5 行 + 展开」
   */
  var LOG_COLLAPSE_LINES = 5;
  var LOG_LEVEL_COLORS = {
    E: '#d32f2f', F: '#d32f2f', A: '#d32f2f',
    W: '#f57c00', I: '#388e3c', D: '#1976d2', V: '#9e9e9e',
    // 2026-11-10：`L` = 老格式/无级别行（以前显示成 `?`）
    L: '#9e9e9e',
  };

  /** 当前选中的日志日期（空 = 最新一天，由宿主决定）。 */
  var logDate = '';
  /**
   * 当前选中的**分类**（空 = 全部）。2026-11-10 用户：「分类能不能改成下拉菜单选择，
   * 和选择日期放一排」。
   *
   * 分类由原生侧 `LogCategory` 算好（`entry.cat` / `entry.catLabel`），页面只负责筛。
   * 只做**前端筛选**，不重新请求 —— 数据已经在 [logEntriesCache] 里。
   */
  var logCat = '';
  /** 全部条目 / 当前筛选后的条目（渲染与「加载更多」都读它）。 */
  var logAllEntries = [];
  /** 分类清单（首次请求时由宿主下发）。 */
  var logCats = [];
  /**
   * 请求令牌（2026-11-10）：
   * 「运行日志 / 崩溃日志」两个页签切换得比回包快时，**旧的响应会盖掉新页面** ——
   * 表现就是用户说的「切换后分类和日志显示不正确，还是另一个页面的」。
   * 每次 loadLog 领一个号，回包时号对不上就整包丢弃。
   */
  var logReqToken = 0;
  /** 已渲染条数 / 每批条数 —— 上千条一次性建 DOM 会卡死，改成分批追加。
   *  2026-11-10：80 → 40，配合 DocumentFragment 一次挂载（详见 appendLogBatch）。 */
  var logRendered = 0;
  var LOG_BATCH = 40;
  var logEntriesCache = [];

  /** 按当前分类过滤（空分类 = 全部）。 */
  function applyLogFilter() {
    logEntriesCache = logCat
      ? logAllEntries.filter(function (e) { return e.cat === logCat; })
      : logAllEntries;
  }

  function loadLog() {
    var list = document.getElementById('logList');
    var dates = document.getElementById('logDates');
    var token = ++logReqToken;
    if (list) {
      ui.clear(list);
      list.appendChild(ui.el('p', { class: 'empty', text: '读取中…' }));
    }
    var kind = logKind;   // 记住本次请求的页签，回包时再核对一次
    bridge.call('logEntries', { kind: kind, date: logDate }).then(function (data) {
      if (token !== logReqToken) return;   // 过期回包：别覆盖新页面
      if (!data) {
        if (list) {
          ui.clear(list);
          list.appendChild(ui.el('p', { class: 'empty', text: '读取失败（宿主未回包），点页头刷新重试' }));
        }
        return;
      }
      // ★ 顺序很重要（2026-11-10 修「分类还是上一个页面的」）：
      //   必须先落地 `logAllEntries` / `logCats`，再渲染筛选条 ——
      //   `renderLogCatPick` 要按当前数据算每个分类的条数。
      logDate = data.date || '';
      logAllEntries = data.entries || [];
      logCats = data.cats || [];
      // 分类可能在切页签后不存在了（例如崩溃日志只有「内核」），那就回到「全部」
      if (logCat && !logAllEntries.some(function (e) { return e.cat === logCat; })) {
        logCat = '';
      }
      applyLogFilter();
      logRendered = 0;
      renderLogFilters(data.dates || [], logDate);
      if (!list) return;
      ui.clear(list);
      if (!logEntriesCache.length) {
        list.appendChild(ui.el('p', {
          class: 'empty',
          text: logCat
            ? ('这个分类下没有日志（共 ' + logAllEntries.length + ' 条）')
            : (data.hint || '这一天没有日志'),
        }));
        return;
      }
      appendLogBatch();
      updateLogFabs();
    });
  }

  /** 日期 + 分类两个下拉，同一排（2026-11-10 用户：「和选择日期放一排，日期按钮太长」）。 */
  function renderLogFilters(dates, current) {
    var host = document.getElementById('logDates');
    if (!host) return;
    ui.clear(host);
    host.appendChild(datePick(dates, current));
    host.appendChild(catPick());
  }

  /**
   * 一个紧凑的下拉按钮（日期 / 分类共用）。
   *
   * 视觉：单行 `值 ▾`，宽度按内容（不再撑满整行）；菜单仍挂 `body` + `fixed`
   * （原因见下面 `renderLogDates` 的历史注释：`.log-card` 有 isolation + overflow，
   *  `absolute` 菜单会被日志行盖住）。
   */
  function dropdown(opts) {
    var btn = ui.el('button', {
      class: 'log-select' + (opts.className ? ' ' + opts.className : ''),
      type: 'button',
      'aria-haspopup': 'listbox',
      'aria-expanded': 'false',
    }, [
      ui.el('span', { class: 'log-select-value', text: opts.text }),
      ui.el('span', { class: 'log-select-caret', text: '\u25be' }),
    ]);

    var menu = null;
    function closeMenu() {
      if (menu && menu.parentNode) menu.parentNode.removeChild(menu);
      menu = null;
      btn.setAttribute('aria-expanded', 'false');
      document.removeEventListener('click', onDocClick, true);
      window.removeEventListener('resize', closeMenu);
      window.removeEventListener('scroll', closeMenu, true);
    }
    function onDocClick(ev) {
      if (menu && !menu.contains(ev.target) && !btn.contains(ev.target)) closeMenu();
    }
    function openMenu() {
      closeMenu();
      var r = btn.getBoundingClientRect();
      menu = ui.el('div', { class: 'log-date-menu', role: 'listbox' });
      menu.style.top = Math.round(r.bottom + 6) + 'px';
      // 靠右的按钮（分类）右对齐弹出，避免超出屏幕
      menu.style.minWidth = Math.round(r.width) + 'px';
      menu.style.left = Math.round(Math.min(r.left,
        Math.max(8, window.innerWidth - 200))) + 'px';
      opts.items().forEach(function (item) {
        var opt = ui.el('button', {
          class: 'log-date-item' + (item.on ? ' on' : ''),
          type: 'button', role: 'option', text: item.label,
          'aria-selected': item.on ? 'true' : 'false',
        });
        opt.addEventListener('click', function () {
          closeMenu();
          item.pick();
        });
        menu.appendChild(opt);
      });
      document.body.appendChild(menu);
      btn.setAttribute('aria-expanded', 'true');
      setTimeout(function () {
        document.addEventListener('click', onDocClick, true);
        window.addEventListener('resize', closeMenu);
        window.addEventListener('scroll', closeMenu, true);
      }, 0);
    }
    btn.addEventListener('click', function (ev) {
      ev.stopPropagation();
      if (menu) closeMenu(); else openMenu();
    });
    return btn;
  }

  /** 日期下拉：只显示日期本身（不再有「选择日期」那行小字，按钮因此短了一半）。 */
  function datePick(dates, current) {
    if (!dates || !dates.length) {
      return ui.el('span', { class: 'log-select log-select-empty', text: '暂无日志' });
    }
    var shown = current || dates[0];
    return dropdown({
      text: shown,
      items: function () {
        return dates.map(function (d) {
          return {
            label: d, on: d === shown,
            pick: function () {
              if (d === logDate) return;
              logDate = d;
              loadLog();
            },
          };
        });
      },
    });
  }

  /** 分类下拉：显示当前分类 + 条数；「全部」永远在第一位。 */
  function catPick() {
    var counts = {};
    logAllEntries.forEach(function (e) {
      var k = e.cat || 'core';
      counts[k] = (counts[k] || 0) + 1;
    });
    var shown = '全部';
    if (logCat) {
      var hit = null;
      logCats.forEach(function (c) { if (c.key === logCat) hit = c; });
      shown = (hit ? hit.label : logCat) + ' ' + (counts[logCat] || 0);
    } else {
      shown = '全部 ' + logAllEntries.length;
    }
    return dropdown({
      text: shown,
      className: 'log-select-cat',
      items: function () {
        var out = [{
          label: '全部（' + logAllEntries.length + '）', on: !logCat,
          pick: function () { pickCat(''); },
        }];
        logCats.forEach(function (c) {
          var n = counts[c.key] || 0;
          if (!n) return;
          out.push({
            label: c.label + '（' + n + '）', on: logCat === c.key,
            pick: function () { pickCat(c.key); },
          });
        });
        return out;
      },
    });
  }

  /** 选分类：只重画列表，不重新请求宿主。 */
  function pickCat(key) {
    if ((logCat || '') === key) return;
    logCat = key;
    applyLogFilter();
    logRendered = 0;
    var list = document.getElementById('logList');
    if (list) {
      ui.clear(list);
      if (!logEntriesCache.length) {
        list.appendChild(ui.el('p', { class: 'empty', text: '这个分类下没有日志' }));
      } else {
        appendLogBatch();
      }
    }
    // 只重画分类按钮（日期不变，不重画能少一次布局）
    var host = document.getElementById('logDates');
    if (host) {
      var catBtn = host.querySelector('.log-select-cat');
      if (catBtn && catBtn.parentNode) {
        var fresh = catPick();
        catBtn.parentNode.replaceChild(fresh, catBtn);
      }
    }
    updateLogFabs();
  }

  /**
   * 日期选择器：**上行「选择日期」文字 + 下行当前日期**，点它弹出下拉菜单
   * （2026-10-31 用户：「上面是选择日期文字下面是日期，点击弹出下拉菜单出现更多完整日期选择」）。
   *
   * ★★ 2026-10-31 第二轮修（用户：「下拉日期选择菜单透明还是会与后面的字重叠看不清」）：
   *   真正的原因**不是背景透明**，而是**绘制顺序**：
   *   `.log-card.glass` 带 `isolation: isolate`（建了栈上下文），
   *   `.log-date-menu` 的 `z-index:30` 被关在这个上下文里，而 `.log-scroll` / `.log-entry`
   *   是它的**兄弟**且排在后面 —— `elementsFromPoint()` 实测栈顶是 `DIV.log-entry`，
   *   也就是说日志行**画在菜单上面**。无论菜单底色多不透明都没用，它被盖住了。
   *
   *   ⇒ 菜单改成 `position: fixed` 并挂到 `document.body`：脱离那个栈上下文与
   *   `.log-card { overflow: hidden }` 的裁剪，按按钮的屏幕坐标定位。窗口尺寸变化/滚动时关闭。
   *
   * ★ 2026-11-10：这里原来的 `renderLogDates` 已被 [dropdown] / [datePick] / [catPick] 取代
   *   （用户：「分类改成下拉菜单，和选择日期放一排，选择日期按钮太长了」）。
   *   上面这两段历史注释保留，说的就是 `dropdown()` 里菜单为什么必须是 fixed + body。
   */

  /**
   * 追加一批日志卡（最新在前，已由宿主倒序）。
   *
   * ★ 2026-10-29 用户：「日志页很卡」—— 真机日志 2000+ 条，一次性建 2000 个 DOM 节点
   *   会卡住主线程好几秒。改成分批：先渲染一批，底部「加载更多」再追加。
   *
   * ★ 2026-11-10 流畅度优化（用户：「日志页加载速度和流畅度」）：
   *   1. 一批 80 → **40**：每张卡是 4~6 个节点，80 条 = 400+ 节点，
   *      在低端机上单帧建完就掉帧；40 条能把单次耗时压到一帧内。
   *   2. 用 **DocumentFragment** 一次性挂载：旧写法每条都 `list.appendChild`，
   *      每次都要重算布局（80 次 layout），现在只在最后 1 次。
   *   3. 宿主侧已按「文件指纹」缓存扫描结果，切回同一日期是零 I/O。
   */
  function appendLogBatch() {
    var list = document.getElementById('logList');
    if (!list) return;
    var more = document.getElementById('logMore');
    if (more) more.remove();
    var end = Math.min(logRendered + LOG_BATCH, logEntriesCache.length);
    var frag = document.createDocumentFragment();
    for (var i = logRendered; i < end; i++) {
      frag.appendChild(logEntryCard(logEntriesCache[i]));
    }
    list.appendChild(frag);   // 一次挂载 = 一次布局
    logRendered = end;
    if (logRendered < logEntriesCache.length) {
      var btn = ui.el('button', {
        class: 'btn log-more', type: 'button', id: 'logMore',
        text: '加载更多（还有 ' + (logEntriesCache.length - logRendered) + ' 条）',
      });
      btn.addEventListener('click', appendLogBatch);
      list.appendChild(btn);
    }
    updateLogFabs();
  }

  /** 一条日志 = 一张小卡。 */
  function logEntryCard(entry) {
    var msg = entry.message || '';
    var lines = msg.split('\n');
    var long = lines.length > LOG_COLLAPSE_LINES;
    var head = long ? lines.slice(0, LOG_COLLAPSE_LINES).join('\n') : msg;
    var rest = long ? lines.slice(LOG_COLLAPSE_LINES).join('\n') : '';

    var toggle = null;
    if (long) {
      toggle = ui.el('button', { class: 'log-toggle', type: 'button', text: '\u203A' });
      toggle.style.transform = 'rotate(90deg)';
    }
    var head_el = ui.el('pre', { class: 'log-msg', text: head });
    var rest_el = long ? ui.el('pre', { class: 'log-msg', text: rest }) : null;
    if (rest_el) rest_el.hidden = true;
    if (toggle) {
      toggle.addEventListener('click', function () {
        var open = rest_el.hidden === false;
        rest_el.hidden = open;
        toggle.classList.toggle('open', !open);
      });
    }

    /* 级别：`L` = 老格式/无级别行（2026-11-10 以前这里显示成 `?`，用户反馈看不懂）。
       显示成「旧」并给灰色，明确表达「这条没有级别信息」。 */
    var level = entry.level || 'L';
    var lvText = level === 'L' ? '旧' : level;
    var lv = ui.el('span', { class: 'log-level', text: lvText });
    lv.style.background = LOG_LEVEL_COLORS[level] || '#9e9e9e';

    /* 分类胶囊（2026-11-10）：让每条日志一眼看出属于哪个功能域。 */
    var cat = null;
    if (entry.catLabel) {
      cat = ui.el('span', { class: 'log-cat-tag', text: entry.catLabel });
    }

    var parts = [head_el];
    if (rest_el) parts.push(rest_el);
    return ui.el('div', { class: 'log-entry' }, [
      ui.el('div', { class: 'log-head' }, [
        lv,
        cat,
        ui.el('span', { class: 'log-tag', text: entry.tag || '' }),
        ui.el('span', { class: 'log-time', text: entry.time || '' }),
        toggle,
      ]),
    ].concat(parts));
  }

  /** 置顶 / 置底按钮的显隐（与 WeKit 一致：能往后滚才显示「回顶部」）。 */
  function updateLogFabs() {
    var top = document.getElementById('logTop');
    var bottom = document.getElementById('logBottom');
    if (!top || !bottom) return;
    // 2026-10-29：滚动容器从 #page-log 换成 #logScroll（页头固定后只有列表滚）
    var sc = document.getElementById('logScroll');
    var y = sc ? sc.scrollTop : 0;
    var max = sc ? sc.scrollHeight - sc.clientHeight : 0;
    top.hidden = y < 400;
    bottom.hidden = max - y < 400;
  }

  /** 切换运行日志 / 崩溃日志（滑块跟手，见 components.css 的 .seg-pill）。 */
  function setLogKind(kind) {
    logKind = kind === 'crash' ? 'crash' : 'run';
    logDate = '';   // 切页签回到最新一天
    var seg = document.getElementById('logSegRow');
    if (seg) seg.setAttribute('data-active', logKind);
    document.querySelectorAll('#logSegRow .seg-btn').forEach(function (btn) {
      btn.setAttribute('aria-pressed', btn.dataset.log === logKind ? 'true' : 'false');
    });
    loadLog();
  }

  /* ---------------- 档位选择（cycle 类）：走子页，不弹窗 ---------------- */
  /** 当前正在选档位的 cycle 节点（子页渲染时要用）。 */
  var cycleChoices = {};

  /**
   * 点 cycle 行 → 进子页选档位。
   *
   * 2026-10-30 用户：「搞弹窗干嘛？和之前一样子页选择啊」——
   * 与「按类型过滤 / 屏蔽分区」同一套交互：子页里每档一行，当前档打勾。
   */
  function openCycleSub(node) {
    var pageId = 'cycle:' + node.key;
    cycleChoices[pageId] = node;
    openSub(pageId, node.title);
  }
  /* ---------------- 功能页搜索 ----------------
     用户 2026-10-29：「功能页标题下面要加一个搜索框，要能直接搜出修改项在下面显示」。
     做法：把全菜单（根页 + 每个子页）的节点抓一遍建索引，输入时过滤，
     命中项直接列在搜索卡里；点一条就跳到它所在的那一页（子页会带上父级面包屑）。 */
  var searchIndex = null;      // [{pageId, path:[{pageId,title}], title, summary, type, node}]
  var searchBuilding = false;
  var searchPending = '';      // 索引还没建完时用户输入的关键词，建完后补渲染
  var SEARCH_LIMIT = 60;

  function buildSearchIndex() {
    if (searchIndex || searchBuilding) return;
    searchBuilding = true;
    var out = [];
    var seen = {};

    function absorb(pageId, path, nodes) {
      (nodes || []).forEach(function (node) {
        if (!node || node.type === 'section' || node.type === 'note') return;
        var title = node.title || '';
        if (!title) return;
        var key = pageId + '|' + title;
        if (seen[key]) return;
        seen[key] = 1;
        out.push({
          pageId: pageId, path: path, title: title,
          summary: node.summary || node.hint || '',
          type: node.type, node: node,
        });
      });
    }

    function walk(pageId, path, depth, done) {
      bridge.call('nodes', { page: pageId }).then(function (data) {
        var nodes = (data && data.nodes) || [];
        absorb(pageId, path, nodes);
        var children = nodes.filter(function (n) { return n.type === 'nav' && n.pageId; });
        if (depth >= 3 || !children.length) { done(); return; }
        var left = children.length;
        children.forEach(function (child) {
          var nextPath = path.concat([{ pageId: pageId, title: child.title }]);
          // 勾选列表 / pick:* 用它们自己的数据源，不在这里展开（它们的行是勾选项，不是设置项）
          if (child.pageId.indexOf('checklist:') === 0 || child.pageId.indexOf('pick:') === 0) {
            if (--left === 0) done();
            return;
          }
          walk(child.pageId, nextPath, depth + 1, function () {
            if (--left === 0) done();
          });
        });
      });
    }

    walk('root', [], 0, function () {
      searchIndex = out;
      searchBuilding = false;
      console.log('[search] indexed ' + out.length + ' items');
      // 索引建完前用户已经输入的关键词，这里补一次渲染
      if (searchPending) {
        var q = searchPending;
        searchPending = '';
        renderSearch(q);
      }
    });
  }

  /** 关键词 → 命中的索引项（标题优先，其次摘要；不区分大小写）。 */
  function matchItems(query) {
    var q = (query || '').trim().toLowerCase();
    if (!q) return [];
    var hits = [];
    (searchIndex || []).forEach(function (item) {
      var t = item.title.toLowerCase();
      var s = (item.summary || '').toLowerCase();
      var rank = -1;
      if (t === q) rank = 0;
      else if (t.indexOf(q) === 0) rank = 1;
      else if (t.indexOf(q) >= 0) rank = 2;
      else if (s.indexOf(q) >= 0) rank = 3;
      if (rank >= 0) hits.push({ item: item, rank: rank });
    });
    hits.sort(function (a, b) {
      if (a.rank !== b.rank) return a.rank - b.rank;
      return a.item.title.length - b.item.title.length;
    });
    return hits.slice(0, SEARCH_LIMIT).map(function (h) { return h.item; });
  }

  /** 把搜索结果显示到 #searchRoot（隐藏 #funcRoot）。 */
  function renderSearch(query) {
    var funcRoot = document.getElementById('funcRoot');
    var root = document.getElementById('searchRoot');
    if (!root) return;
    var q = (query || '').trim();
    if (!q) {
      root.classList.add('hidden');
      if (funcRoot) funcRoot.classList.remove('hidden');
      ui.clear(root);
      return;
    }
    buildSearchIndex();
    if (!searchIndex) {
      // 索引还在建（要逐页问宿主），先把关键词记下，建完补渲染
      searchPending = q;
      root.classList.remove('hidden');
      if (funcRoot) funcRoot.classList.add('hidden');
      ui.clear(root);
      root.appendChild(ui.el('div', { class: 'card glass' }, [
        ui.el('div', { class: 'section-title', text: '正在建立索引…' }),
        ui.el('p', { class: 'empty', text: '首次搜索要遍历全部菜单，稍等一下' }),
      ]));
      return;
    }
    var hits = matchItems(q);
    root.classList.remove('hidden');
    if (funcRoot) funcRoot.classList.add('hidden');
    ui.clear(root);

    var card = ui.el('div', { class: 'card glass' }, [
      ui.el('div', { class: 'section-title', text: hits.length ? '搜索结果 ' + hits.length + ' 项' : '没有匹配项' }),
    ]);
    if (!hits.length) {
      card.appendChild(ui.el('p', { class: 'empty', text: '换个关键词试试，比如「字幕」「广告」「底栏」' }));
    }
    hits.forEach(function (item, i) {
      if (i > 0) card.appendChild(ui.el('div', { class: 'divider' }));
      var trail = item.path.length ? item.path.map(function (p) { return p.title; }).join(' › ') : '';
      card.appendChild(ui.row(item.title, trail || item.summary,
        ui.el('span', { class: 'chevron', text: '\u203A' }), {
          onClick: function () { openSearchHit(item); },
        }));
    });
    root.appendChild(card);
  }

  /**
   * 点搜索结果：把面包屑还原成子页栈，直接渲染命中页。
   *
   * `path` 里存的是**每一层的父页**（pageId + 该页标题），所以：
   * - path 为空 = 命中根页里的项 → 回功能页；
   * - path 非空 = 逐层 push 父页，最后 push 命中页本身。
   */
  function openSearchHit(item) {
    subStack = item.path.map(function (p) {
      return { pageId: p.pageId, title: p.title };
    });
    if (!item.path.length) {
      // 命中根页的行：回功能页并把关键词清掉（用户直接看到那一行）
      switchPage('func');
      clearSearch();
      return;
    }
    // 命中页的标题 = 父级 path 里最后一个 nav 的标题（就是它自己那一层）
    var lastTitle = item.path[item.path.length - 1].title;
    subStack.push({ pageId: item.pageId, title: lastTitle });
    clearSearch();
    renderSub(item.pageId, lastTitle);
  }

  function clearSearch() {
    var input = document.getElementById('funcSearch');
    if (input) input.value = '';
    var bar = document.querySelector('.search-bar');
    if (bar) bar.classList.remove('has-text');
    renderSearch('');
  }

  var root = document.documentElement;

  function setVar(name, value) { root.style.setProperty(name, value); }

  /** 强调色：写 --ac 以及它的两档透明衍生色。 */
  function applyAccent(color) {
    if (!color) return;
    setVar('--ac', color);
    var rgb = hexToRgb(color);
    if (!rgb) return;
    var base = rgb.r + ', ' + rgb.g + ', ' + rgb.b;
    setVar('--ac-soft', 'rgba(' + base + ', .12)');
    setVar('--ac-line', 'rgba(' + base + ', .26)');
  }

  function hexToRgb(hex) {
    var m = /^#?([0-9a-f]{6})$/i.exec(String(hex).trim());
    if (!m) return null;
    var n = parseInt(m[1], 16);
    return { r: (n >> 16) & 255, g: (n >> 8) & 255, b: n & 255 };
  }

  /** 系统是否深色。原生读 Configuration（WebView 的 prefers-color-scheme 跟的是 WebView 自己，不是系统）。 */
  var systemDarkCached = null;

  function isSystemDark() {
    if (systemDarkCached !== null) return systemDarkCached;
    // 同步兜底：先用 matchMedia（浏览器预览靠它），原生回包后覆盖
    systemDarkCached = !!(global.matchMedia && global.matchMedia('(prefers-color-scheme: dark)').matches);
    bridge.call('systemDark').then(function (r) {
      if (r && typeof r.dark === 'boolean') systemDarkCached = r.dark;
    });
    return systemDarkCached;
  }

  function applyTheme(mode) {
    var dark = mode === 'dark';
    if (mode === 'system') dark = isSystemDark();
    root.setAttribute('data-theme', dark ? 'dark' : 'light');
    // ★ 2026-10-29：记住「用户选的是哪种模式」，否则 applyAppearance 回来的
    //   theme 字段一变就会把深色改回浅色（用户：「点深色模式会又跳到浅色模式」）。
    currentThemeMode = mode;
  }

  /** 用户当前选的模式（light / dark / system），由 applyTheme 维护。 */
  var currentThemeMode = 'light';

  /** 字体大小：--fs-scale 乘在 tokens.css 的四个字号上。 */
  function applyFont(percent) {
    setVar('--fs-scale', (percent / 100).toFixed(3));
  }

  /** 列表间距：--dens 乘在间距标尺与行内距上。 */
  function applyDensity(percent) {
    setVar('--dens', (percent / 100).toFixed(3));
  }

  /** 圆角：--r-md 直给，--r-sm 在 tokens.css 里按比例派生。 */
  function applyRadius(dp) {
    setVar('--r-md', dp + 'px');
  }

  /** 界面动效：整页关掉动画与过渡。 */
  function applyMotion(on) {
    root.classList.toggle('motion-off', !on);
  }

  /* ---- 液态玻璃 ----
     五个光学参数在原版里是 WebGL 着色器的 uniform（折射=采样位移、
     高光=沿内缘宽 uRimW 的渐变带）。所以这里**只喂 LensFX**，
     CSS 变量只是 WebGL 不可用时的兜底 —— 见 glass.css 的 html.no-webgl。

     模糊度 → --blur（backdrop-filter 半径，原版也是 CSS 变量，默认 18px） */
  function applyLensBlur(px) { setVar('--blur', px + 'px'); }
  function applyLensStrength(v) { setVar('--lens-strength', (v / 26).toFixed(3)); }
  function applyLensEdge(v) { setVar('--lens-edge', v + 'px'); }
  function applyLensRimW(v) { setVar('--lens-rimw', v + 'px'); }
  function applyLensRimB(v) { setVar('--lens-rimb', (v / 100).toFixed(3)); }
  function applyLensTint(v) { setVar('--lens-tint', (v / 100).toFixed(3)); }
  /** 当前这份液态玻璃参数（原生侧推送与滑杆共用同一份）。 */
  var LENS = { strength: 26, edge: 34, rimW: 4, rimB: 15, tint: 0 };

  function pushLens() {
    if (global.LensFX && global.LensFX.setParams) global.LensFX.setParams(LENS);
  }

  /** 只落液态玻璃参数（原生侧推送时用，不能碰别的外观项）。 */
  /**
   * 应用一整份液态玻璃参数。
   *
   * ★ 2026-10-29 用户：「设置页调整液态玻璃顶部按钮是不是跟着一起变化？」
   *   原来这里只把值存进 `LENS` 对象就 `pushLens()`（那是喂 WebGL 着色器的），
   *   **没有写 `--lens-*` 变量** —— 于是顶部按钮/卡片这些纯 CSS 玻璃的描边高光
   *   永远停在 tokens.css 的初值（4px / .15 / 34px），滑杆怎么拖都不动。
   *   现在每个参数都同时写变量（CSS 兜底）与 LENS（WebGL 通路）。
   */
  function applyLens(cfg) {
    if (!cfg) return;
    if (cfg.blur !== undefined && cfg.blur !== null) {
      applyLensBlur(cfg.blur); setSlider('lsBlur', cfg.blur);
    }
    if (cfg.strength !== undefined) {
      LENS.strength = cfg.strength; applyLensStrength(cfg.strength); setSlider('lsStrength', cfg.strength);
    }
    if (cfg.edge !== undefined) {
      LENS.edge = cfg.edge; applyLensEdge(cfg.edge); setSlider('lsEdge', cfg.edge);
    }
    if (cfg.rimW !== undefined) {
      LENS.rimW = cfg.rimW; applyLensRimW(cfg.rimW); setSlider('lsRimW', cfg.rimW);
    }
    if (cfg.rimB !== undefined) {
      LENS.rimB = cfg.rimB; applyLensRimB(cfg.rimB); setSlider('lsRimB', cfg.rimB);
    }
    if (cfg.tint !== undefined) {
      LENS.tint = cfg.tint; applyLensTint(cfg.tint); setSlider('lsTint', cfg.tint);
    }
    pushLens();
    refreshLens();
  }

  function refreshLens() {
    if (global.LensFX && global.LensFX.refresh) global.LensFX.refresh(400);
  }

  /* ---- 背景图 ----
     模糊/饱和 → filter，淡化 → opacity，缩放 → transform: scale()
     两个层同时写：WebGL 可用时可见的是画布，不可用时是 bg-layer。 */
  var BG = { blur: 0, dim: 18, zoom: 100, sat: 100, bright: 100 };

  function applyBackground(partial) {
    if (partial) Object.keys(partial).forEach(function (k) { BG[k] = partial[k]; });
    // 亮度用 brightness() 滤镜（只改图本身的明暗，不影响卡片与文字的对比）
    var filter = 'saturate(' + BG.sat + '%)';
    if (BG.bright !== 100) filter += ' brightness(' + BG.bright + '%)';
    if (BG.blur > 0) filter += ' blur(' + BG.blur + 'px)';
    var transform = BG.zoom > 100 ? 'scale(' + (BG.zoom / 100) + ')' : '';
    var opacity = String(Math.max(0, 1 - BG.dim / 100));
    /* 2026-10-29 用户：「背景缩放还跟着一层透明的像是卡片的一层跟着缩放」。
       根因：lens-canvas（WebGL 折射画布）也一起被 scale 了 —— 它本身是全屏透明画布，
       缩放后边缘露出底色，看起来就像"一层透明卡片在跟着缩放"。
       修法：**只缩放图片层**；画布只跟随 filter / opacity（它负责取样，不该改几何）。 */
    var bgLayer = document.getElementById('bg-layer');
    if (bgLayer) {
      bgLayer.style.filter = filter;
      bgLayer.style.opacity = opacity;
      bgLayer.style.transform = transform;
      bgLayer.style.transformOrigin = 'center';
    }
    var lensCanvas = document.getElementById('lens-canvas');
    if (lensCanvas) {
      lensCanvas.style.filter = filter;
      lensCanvas.style.opacity = opacity;
      // 不写 transform：画布必须恰好覆盖视口
    }
    refreshLens();
  }

  /* ==========================================================================
     设置页
     ========================================================================== */

  function bindSlider(id, onInput) {
    var input = document.getElementById(id);
    var readout = document.getElementById(id + 'V');
    if (!input) return;
    input.addEventListener('input', function () {
      if (readout) readout.textContent = input.value;
      onInput(Number(input.value), false);
    });
    input.addEventListener('change', function () {
      onInput(Number(input.value), true);
    });
  }

  /** 把某个滑杆的显示值同步到 DOM（恢复默认后回填用）。 */
  function setSlider(id, value) {
    if (value === null || value === undefined) return;
    var input = document.getElementById(id);
    var readout = document.getElementById(id + 'V');
    if (input) input.value = value;
    if (readout) readout.textContent = value;
  }

  function buildAccents(accents, currentIndex, customColor) {
    var host = document.getElementById('accentRow');
    if (!host) return;
    ui.clear(host);
    (accents || []).forEach(function (item, i) {
      var selected = i === currentIndex;
      host.appendChild(ui.el('button', {
        class: 'accent-cell',
        type: 'button',
        title: item.name,
        text: selected ? '\u2713' : '',
        style: { background: item.color },
        'aria-pressed': selected ? 'true' : 'false',
        onClick: function () {
          applyAccent(item.color);
          bridge.call('write', { key: 'ui.accent', type: 'accent', value: i });
          buildAccents(accents, i, customColor);
        },
      }));
    });

    // 第 12 格：自定义色盘（2026-10-31 用户：「模块的强调色的色盘选择器要改好了」）
    //   旧实现是 `<input type=color>`（系统取色对话框），现在改成自绘 HSV 圆盘。
    var wrap = ui.el('button', {
      class: 'accent-custom',
      type: 'button',
      title: '自定义颜色（色盘）',
      'aria-pressed': currentIndex === CUSTOM_ACCENT ? 'true' : 'false',
      style: { background: customColor
        ? customColor
        : 'conic-gradient(from 0deg,#ff3b30,#ff9500,#ffcc00,#34c759,#30b0c7,#007aff,#af52de,#ff2d55,#ff3b30)' },
    });

    function commit(color) {
      applyAccent(color);
      wrap.setAttribute('aria-pressed', 'true');
      wrap.style.background = color;
      bridge.call('write', { key: 'ui.accentColor', type: 'accentColor', value: color });
    }
    wrap.addEventListener('click', function () {
      ui.openColorWheel(customColor || '#FF007AFF', function (hex) {
        commit(hex);
      }, { title: '自定义强调色' });
    });

    host.appendChild(wrap);
  }

  /** 打开 / 关闭背景选择弹窗（点「选择背景」才出现，见 2026-10-29 用户要求）。 */
  function openBgModal() {
    var modal = document.getElementById('bgModal');
    if (!modal) return;
    modal.classList.remove('hidden');
    buildBgGrid(currentBgIndex);
  }

  function closeBgModal() {
    var modal = document.getElementById('bgModal');
    if (modal) modal.classList.add('hidden');
  }

  /** 当前选中的内置背景序号（1–8），由 appearance 回填。 */
  var currentBgIndex = 1;

  /** 缩略图已经成功拿过一次就不再重建（避免每次进设置页都闪一下）。 */
  var bgGridReady = false;

  function buildBgGrid(currentIndex) {
    var host = document.getElementById('bgGrid');
    if (!host) return;
    // 已经有格子且索引没变 → 只更新选中态，不重建（防闪）
    if (bgGridReady && host.querySelector('.bg-cell')) {
      host.querySelectorAll('.bg-cell').forEach(function (c, i) {
        c.setAttribute('aria-pressed', i === currentIndex - 1 ? 'true' : 'false');
      });
      return;
    }
    host.textContent = '正在读取内置背景…';
    bridge.call('thumbnails').then(function (list) {
      if (!list || !list.length) {
        // 失败（可能是超时）—— 明确告诉用户可以重试，下次进页面会再取一次
        ui.clear(host);
        host.appendChild(ui.el('p', { class: 'empty', text: '背景读取中，稍候重进本页' }));
        bgGridReady = false;
        return;
      }
      bgGridReady = true;
      ui.clear(host);
      list.forEach(function (item) {
        var cell = ui.el('button', {
          class: 'bg-cell',
          type: 'button',
          'aria-pressed': item.index === currentIndex ? 'true' : 'false',
          onClick: function () {
            bridge.call('write', { key: 'ui.pickBg', type: 'index', value: item.index })
              .then(function () {
                currentBgIndex = item.index;
                setText('bgCurrent', '内置 ' + item.index);
                closeBgModal();
                host.querySelectorAll('.bg-cell').forEach(function (c, i) {
                  c.setAttribute('aria-pressed', i === item.index - 1 ? 'true' : 'false');
                });
                refreshWallpaper();
              });
          },
        }, [
          item.url ? ui.el('img', { src: item.url, alt: '背景 ' + item.index }) : null,
          ui.el('span', { class: 'bg-idx', text: String(item.index) }),
        ]);
        host.appendChild(cell);
      });
    });
  }

  /** 把一整份 appearance 落到界面（启动与设置页共用）。
      变量与控件必须同步改：只改变量的话，滑杆还停在旧读数上，
      用户看到的就是"滑杆没动但界面变了"。 */
  function applyAppearance(a) {
    if (!a) return;
    applyTheme(a.theme);
    if (a.accentColor) applyAccent(a.accentColor);
    applyFont(a.fontPercent === undefined ? 100 : a.fontPercent);
    applyDensity(a.density === undefined ? 100 : a.density);
    applyRadius(a.radius === undefined ? 16 : a.radius);
    applyMotion(a.motion !== false);
    applyLensBlur(a.blur === undefined ? 18 : a.blur);
    applyLens({
      strength: a.refraction === undefined ? 26 : a.refraction,
      edge: a.edge === undefined ? 34 : a.edge,
      rimW: a.rimWidth === undefined ? 4 : a.rimWidth,
      rimB: a.rimBrightness === undefined ? 15 : a.rimBrightness,
      tint: a.tint === undefined ? 0 : a.tint,
    });
    applyBackground({
      blur: a.bgBlur === undefined ? 0 : a.bgBlur,
      bright: a.bgBright === undefined ? 100 : a.bgBright,
      dim: a.bgDim === undefined ? 18 : a.bgDim,
      zoom: a.bgZoom === undefined ? 100 : a.bgZoom,
      sat: a.bgSat === undefined ? 100 : a.bgSat,
    });
    syncControls(a);
  }

  /** 控件回填：滑杆读数、主题按钮、动效开关。 */
  function syncControls(a) {
    setSlider('bgBlur', a.bgBlur);
    setSlider('bgDim', a.bgDim);
    setSlider('bgZoom', a.bgZoom);
    setSlider('bgSat', a.bgSat);
    setSlider('bgBright', a.bgBright);
    setSlider('lsBlur', a.blur);
    setSlider('lsStrength', a.refraction);
    setSlider('lsEdge', a.edge);
    setSlider('lsRimW', a.rimWidth);
    setSlider('lsRimB', a.rimBrightness);
    setSlider('lsTint', a.tint);
    setSlider('uiFont', a.fontPercent);
    setSlider('uiDensity', a.density);
    setSlider('uiRadius', a.radius);

    document.querySelectorAll('#themeRow .btn').forEach(function (btn) {
      btn.setAttribute('aria-pressed', btn.dataset.theme === a.theme ? 'true' : 'false');
    });
    var motion = document.getElementById('uiMotion');
    if (motion) motion.setAttribute('aria-checked', a.motion === false ? 'false' : 'true');
  }

  function loadSettings() {
    bindFolds();
    bridge.call('appearance').then(function (a) {
      if (!a) return;
      applyAppearance(a);
      buildAccents(a.accents, a.accent, a.customAccent);
      // ★ 2026-10-29 用户：「还是选择不了背景」。
      //   缩略图首次要解 8 张内置图（冷启动常 >3s），旧超时兜底会让网格停在
      //   「暂无可选背景」且再无重试。现在：有内容就不重建（不闪），空就重取一次。
      // ★ 2026-11-07：background == 0 表示「本地图片」（LocalImagePicker 落盘后写 0）。
      //   旧代码 `a.background || 1` 会把 0 吞成 1，再拼成「内置 1」——和真实状态不符；
      //   现在 0 单独显示「本地图片」，与 MenuBridge.wallpaper() 的取图分支对齐。
      currentBgIndex = (a.background === 0) ? 0 : (a.background || 1);
      setText('bgCurrent', currentBgIndex === 0 ? '本地图片' : ('内置 ' + currentBgIndex));
    });
  }


  /* ---------------- 可展开卡片（设置页） ----------------
     用户 2026-10-29：「卡片做成可展开可收起来的样式，收起来只显示标题，点展开就显示整个卡片」。
     默认全收起；展开状态记在 localStorage，重进菜单保持。 */
  var FOLD_KEY = 'bilinp.fold';

  /* ★ 2026-10-31 用户：「app设置页不要备份与恢复」⇒ 那个折叠面板已从 index.html 删掉，
     这里原来的「备份配置 / 恢复配置 / 恢复默认配置」点击分发一并删除。
     `bridge.call('backupExport'|'backupImport'|'backupReset')` 三条通路仍留在 bridge，
     将来要加回入口时直接接上即可。 */

  function foldState() {
    try { return JSON.parse(localStorage.getItem(FOLD_KEY) || '{}'); } catch (e) { return {}; }
  }

  function saveFoldState(state) {
    try { localStorage.setItem(FOLD_KEY, JSON.stringify(state)); } catch (e) { /* 隐私模式忽略 */ }
  }

  function setFold(card, open, persist) {
    card.setAttribute('data-open', open ? 'true' : 'false');
    var head = card.querySelector('.fold-head');
    if (head) head.setAttribute('aria-expanded', open ? 'true' : 'false');
    if (persist !== false) {
      var title = card.querySelector('.fold-title');
      if (title) {
        var state = foldState();
        state[title.textContent.trim()] = open;
        saveFoldState(state);
      }
    }
  }

  function bindFolds() {
    var state = foldState();
    document.querySelectorAll('#page-settings .fold').forEach(function (card) {
      var title = card.querySelector('.fold-title');
      var key = title ? title.textContent.trim() : '';
      // 默认收起：只有用户显式展开过才打开
      setFold(card, state[key] === true, false);
      var head = card.querySelector('.fold-head');
      if (head && !head.dataset.bound) {
        head.dataset.bound = '1';
        head.addEventListener('click', function () {
          setFold(card, card.getAttribute('data-open') !== 'true');
        });
      }
    });
  }
  function bindSettings() {
    /* ---- 背景 ---- */
    bindSlider('bgBlur', function (v) {
      applyBackground({ blur: v });
      bridge.call('write', { key: 'ui.bg.blur', type: 'int', value: v });
    });
    bindSlider('bgDim', function (v) {
      applyBackground({ dim: v });
      bridge.call('write', { key: 'ui.bg.dim', type: 'int', value: v });
    });
    bindSlider('bgZoom', function (v) {
      applyBackground({ zoom: v });
      bridge.call('write', { key: 'ui.bg.zoom', type: 'int', value: v });
    });
    bindSlider('bgSat', function (v) {
      applyBackground({ sat: v });
      bridge.call('write', { key: 'ui.bg.sat', type: 'int', value: v });
    });
    bindSlider('bgBright', function (v) {
      applyBackground({ bright: v });
      bridge.call('write', { key: 'ui.bg.bright', type: 'int', value: v });
    });

    /* ---- 液态玻璃 ---- */
    bindSlider('lsBlur', function (v) {
      applyLensBlur(v);
      refreshLens();
      bridge.call('write', { key: 'ui.blur', type: 'int', value: v });
    });
    bindSlider('lsStrength', function (v) {
      applyLens({ strength: v });
      bridge.call('lensParam', { param: 'strength', value: v });
    });
    bindSlider('lsEdge', function (v) {
      applyLens({ edge: v });
      bridge.call('lensParam', { param: 'edge', value: v });
    });
    bindSlider('lsRimW', function (v) {
      applyLens({ rimW: v });
      bridge.call('lensParam', { param: 'rimW', value: v });
    });
    bindSlider('lsRimB', function (v) {
      applyLens({ rimB: v });
      bridge.call('lensParam', { param: 'rimB', value: v });
    });
    bindSlider('lsTint', function (v) {
      applyLens({ tint: v });
      bridge.call('lensParam', { param: 'tint', value: v });
    });

    /* ---- 排版与动效 ---- */
    bindSlider('uiFont', function (v) {
      applyFont(v);
      bridge.call('write', { key: 'ui.font', type: 'int', value: v });
    });
    bindSlider('uiDensity', function (v) {
      applyDensity(v);
      bridge.call('write', { key: 'ui.density', type: 'int', value: v });
    });
    bindSlider('uiRadius', function (v) {
      applyRadius(v);
      bridge.call('write', { key: 'ui.radius', type: 'int', value: v });
    });

    /* ---- 主题 ---- */
    document.querySelectorAll('#themeRow .btn').forEach(function (btn) {
      btn.addEventListener('click', function () {
        var mode = btn.dataset.theme;
        document.querySelectorAll('#themeRow .btn').forEach(function (b) {
          b.setAttribute('aria-pressed', b === btn ? 'true' : 'false');
        });
        applyTheme(mode);
        bridge.call('write', { key: 'ui.theme', type: 'theme', value: mode });
      });
    });

    /* ---- 动效开关 ---- */
    var motion = document.getElementById('uiMotion');
    if (motion) {
      motion.addEventListener('click', function () {
        var next = motion.getAttribute('aria-checked') !== 'true';
        motion.setAttribute('aria-checked', next ? 'true' : 'false');
        applyMotion(next);
        bridge.call('write', { key: 'ui.motion', type: 'bool', value: next });
      });
    }
  }

  /* ---------------- 全局动作 ---------------- */

  document.addEventListener('click', function (e) {
    var target = e.target.closest('[data-action]');
    if (!target) return;
    var action = target.dataset.action;

    if (action === 'back') goBack();
    /* 页头两个按钮，每页都在：
         restart → 结束宿主进程（模块钩子下次冷启动重装）
         exit    → 关掉模块菜单，回到哔哩哔哩 */
    if (action === 'restart') bridge.call('restartHost');
    if (action === 'exit') bridge.call('exitMenu');
    if (action === 'log-refresh') loadLog();
    if (action === 'log-clear') {
      var clearMethod = logKind === 'crash' ? 'clearCrashLog' : 'clearLog';
      bridge.call(clearMethod).then(loadLog);
    }
    /* 保存：把当前日志交给 Android 侧落盘到「下载」目录（WebUI 拿不到系统分享面板）。 */
    if (action === 'log-save') {
      bridge.call('saveLog', { kind: logKind });
    }
    if (action === 'log-share') {
      bridge.call('shareLog', { kind: logKind });
    }

    /* ---- 背景卡：恢复默认（不动壁纸本身，只回参数） ---- */
    if (action === 'bg-reset') {
      bridge.call('write', { key: 'ui.resetBg', type: 'action' }).then(function () {
        applyBackground({ blur: 0, dim: 18, zoom: 100, sat: 100, bright: 100 });
        setSlider('bgBlur', 0); setSlider('bgDim', 18);
        setSlider('bgZoom', 100); setSlider('bgSat', 100); setSlider('bgBright', 100);
      });
    }
    if (action === 'bg-modal-close') { closeBgModal(); }
    if (action === 'bg-pick') {
      // ★ 2026-10-29 用户：「背景图片卡片不需要直接显示背景图片，点选择背景才应该弹出缩略图选择」。
      //   原来这里直接 `ui.pickBg` 循环切下一张（用户感受是「莫名其妙会变背景」），
      //   现在改为打开缩略图弹窗，选哪张就换哪张。
      openBgModal();
    }
    if (action === 'bg-local') {
      // 本地图片：交给 Android 侧打开系统图片选择器
      bridge.call('write', { key: 'ui.localBg', type: 'action' });
    }

/* ---- 主题卡：恢复默认（浅色 + 首个强调色） ---- */
    if (action === 'theme-reset') {
      bridge.call('write', { key: 'ui.theme', type: 'theme', value: 'light' });
      bridge.call('write', { key: 'ui.accent', type: 'accent', value: 0 }).then(loadSettings);
    }

    /* ---- 液态玻璃卡：恢复默认 ---- */
    if (action === 'lens-reset') {
      // 原版默认：模糊 18 / 折射 26 / 边宽 34 / 高光宽 4 / 高光亮度 15 / 染色 0
      applyLensBlur(18);
      applyLens({ strength: 26, edge: 34, rimW: 4, rimB: 15, tint: 0 });
      bridge.call('lensParamReset').then(loadSettings);
    }

    /* ---- 排版与动效卡：恢复默认 ---- */
    if (action === 'type-reset') {
      applyFont(100); applyDensity(100); applyRadius(16); applyMotion(true);
      var m = document.getElementById('uiMotion');
      if (m) m.setAttribute('aria-checked', 'true');
      setSlider('uiFont', 100); setSlider('uiDensity', 100); setSlider('uiRadius', 16);
      bridge.call('write', { key: 'ui.font', type: 'int', value: 100 });
      bridge.call('write', { key: 'ui.density', type: 'int', value: 100 });
      bridge.call('write', { key: 'ui.radius', type: 'int', value: 16 });
      bridge.call('write', { key: 'ui.motion', type: 'bool', value: true });
    }
  });

  document.querySelectorAll('.dock-tab').forEach(function (tab) {
    tab.addEventListener('click', function () {
      subStack = [];
      switchPage(tab.dataset.page);
    });
  });

  /* 日志页签（运行日志 / 崩溃日志） */
  document.querySelectorAll('#logSegRow .seg-btn').forEach(function (btn) {
    btn.addEventListener('click', function () { setLogKind(btn.dataset.log); });
  });

  /* 日志页：置顶 / 置底 + 滚动时更新按钮显隐 */
  var logScrollEl = document.getElementById('logScroll');
  if (logScrollEl) logScrollEl.addEventListener('scroll', updateLogFabs, { passive: true });
  var logTopBtn = document.getElementById('logTop');
  if (logTopBtn) logTopBtn.addEventListener('click', function () { if (logScrollEl) logScrollEl.scrollTop = 0; });
  var logBottomBtn = document.getElementById('logBottom');
  if (logBottomBtn) logBottomBtn.addEventListener('click', function () {
    if (logScrollEl) logScrollEl.scrollTop = logScrollEl.scrollHeight;
  });

  /* 功能页搜索框（2026-10-29 用户要求） */
  var searchInput = document.getElementById('funcSearch');
  var searchClear = document.getElementById('funcSearchClear');
  var searchBar = document.querySelector('.search-bar');
  if (searchInput) {
    searchInput.addEventListener('input', function () {
      if (searchBar) searchBar.classList.toggle('has-text', !!searchInput.value);
      renderSearch(searchInput.value);
    });
    searchInput.addEventListener('keydown', function (e) {
      if (e.key === 'Escape') clearSearch();
    });
  }
  if (searchClear) searchClear.addEventListener('click', clearSearch);

  /* ---------------- 启动 ---------------- */

  // One wallpaper transfer per page. A later selection invalidates the old reply;
  // missing/slow imagery never blocks controls or starts overlapping bridge calls.
  var wallpaperBusy = false, wallpaperClosed = false, wallpaperTimer = null;
  var wallpaperVersion = 0, wallpaperTries = 0, wallpaperProbe = null;
  function cancelWallpaperTimer() {
    if (wallpaperTimer !== null) clearTimeout(wallpaperTimer);
    wallpaperTimer = null;
  }
  function requestWallpaper() {
    if (wallpaperClosed || wallpaperBusy || wallpaperTries >= 3) return;
    cancelWallpaperTimer();
    wallpaperBusy = true;
    var version = wallpaperVersion;
    var attempt = ++wallpaperTries;
    function finish(ok) {
      wallpaperBusy = false;
      if (wallpaperClosed) return;
      if (version !== wallpaperVersion) { requestWallpaper(); return; }
      if (!ok && attempt < 3) wallpaperTimer = setTimeout(requestWallpaper, 900 * attempt);
    }
    bridge.call('wallpaper').then(function (url) {
      if (wallpaperClosed || version !== wallpaperVersion || !url) { finish(false); return; }
      if (url === global.__lastWallpaper) { finish(true); return; }
      // Verify decode before marking it visible; don't blank a working page on an invalid image.
      var image = new Image();
      wallpaperProbe = image;
      image.onload = function () {
        image.onload = image.onerror = null;
        wallpaperProbe = null;
        if (!wallpaperClosed && version === wallpaperVersion) {
          bridge.setWallpaper(url);
          refreshLens();
        }
        finish(true);
      };
      image.onerror = function () {
        image.onload = image.onerror = null;
        wallpaperProbe = null;
        finish(false);
      };
      image.src = url;
    }, function () { finish(false); });
  }
  function refreshWallpaper() {
    if (wallpaperClosed) return;
    wallpaperVersion++;
    wallpaperTries = 0;
    cancelWallpaperTimer();
    requestWallpaper();
  }
  global.addEventListener('pagehide', function () {
    wallpaperClosed = true;
    cancelWallpaperTimer();
    if (wallpaperProbe) {
      wallpaperProbe.onload = wallpaperProbe.onerror = null;
      wallpaperProbe = null;
    }
  });

  function boot() {
    initPill();
    // 系统字体栈：原生按厂商给出**族名**（不内嵌字体文件，见 MenuBridge.fontStack）
    bridge.call('fontStack').then(function (r) {
      if (r && r.stack) setVar('--font-stack', r.stack);
      setTimeout(function () {
        // 自检：等字体真正 ready 后量宽度 —— 与兜底字体不同 = 字体真的加载成功
      (document.fonts && document.fonts.load
        ? document.fonts.load('16px BiliNPSysUI')
        : Promise.resolve()
      ).then(function () {
        var c = document.createElement('canvas').getContext('2d');
        var s = '\u8bd5\u8bd5\u8bd5ABCD';
        c.font = '40px sans-serif';
        var w0 = c.measureText(s).width;
        c.font = '40px BiliNPSysUI';
        var w1 = c.measureText(s).width;
        console.info('[bridge] font applied=' + getComputedStyle(document.body).fontFamily +
          ' wDefault=' + w0.toFixed(1) + ' wCustom=' + w1.toFixed(1) +
          ' loaded=' + (Math.abs(w1 - w0) > 0.5));
      }).catch(function (e) {
        console.info('[bridge] font load failed: ' + e);
      });
      }, 300);
    });
    bindSettings();
    loadHome();
    // 首屏也要弹一次：原版 index.html 里卡片带 .in，进页面就有弹簧
    replayCards(pageEl('home'));

    // 外观先落地：强调色/字号/玻璃参数在首屏就该生效，不必等进设置页
    bridge.call('appearance').then(applyAppearance);

    refreshWallpaper();

    global.addEventListener('resize', function () {
      movePill();
      applyBackground();
    });
    global.addEventListener('orientationchange', movePill);

    // 系统深色切换时，随系统模式要跟着变
    if (global.matchMedia) {
      var mq = global.matchMedia('(prefers-color-scheme: dark)');
      var onChange = function () {
        var sysBtn = document.querySelector('#themeRow .btn[data-theme="system"]');
        if (sysBtn && sysBtn.getAttribute('aria-pressed') === 'true') applyTheme('system');
      };
      if (mq.addEventListener) mq.addEventListener('change', onChange);
      else if (mq.addListener) mq.addListener(onChange);
    }
  }

  if (document.readyState === 'complete') boot();
  else global.addEventListener('load', boot);

  /* Android 侧主动刷新入口 */
  global.BiliNPApp = {
    refresh: function (what) {
      // `status` 由模块 App 的 Activity 在框架服务绑定后触发（见 SettingsActivity.refreshStatus）；
      // 状态渲染就是 loadHome 的事，所以两者走同一入口。
      if (what === 'home' || what === 'status') loadHome();
      else if (what === 'log') loadLog();
      else if (what === 'settings') loadSettings();
      else if (what === 'all') { loadHome(); loadFunc(); loadLog(); loadSettings(); }
    },
    back: back,
    refreshWallpaper: refreshWallpaper,
    switchPage: switchPage,
    applyAppearance: applyAppearance,
    applyLens: applyLens,
    cycleSub: openCycleSub,
  };
})(window);
