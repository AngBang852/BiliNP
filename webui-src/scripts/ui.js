/* ==========================================================================
   ui.js — DOM 构建层
   只负责把数据变成元素，不取数据、不处理业务。

   ## 卡片模型（2026-10-29 重写，不再打补丁）

   一条规则：**一个 section = 一张卡**，卡里「标题 + 该 section 的全部行」。
   - 有标题的 section 立刻挂到页面上（标题本身就是内容）；
   - 没标题的 section 先准备好卡，等第一行来了再挂（不留空卡）；
   - 分隔线只在**卡内两行之间**插，由 appendRow 统一管 —— 每个行类型不再自己判 rows，
     之前「第一个勾选项上方多一条横线」就是两处各自判 rows 造成的；
   - `checklist` 是**行集合**（一次给 N 行），和 switch/nav 一样交给 appendRow 逐行追加，
     所以它和标题必然在同一张卡里。
   ========================================================================== */

(function (global) {
  'use strict';

  /** 建元素：el('div', {class:'card'}, [child, 'text']) */
  function el(tag, attrs, children) {
    var node = document.createElement(tag);
    if (attrs) {
      Object.keys(attrs).forEach(function (k) {
        var v = attrs[k];
        if (v === null || v === undefined || v === false) return;
        if (k === 'text') node.textContent = v;
        else if (k === 'class') node.className = v;
        else if (k === 'html') node.innerHTML = v;
        else if (k.indexOf('data-') === 0 || k === 'role' || k.indexOf('aria-') === 0) {
          node.setAttribute(k, v === true ? 'true' : v);
        } else if (k === 'style') {
          Object.keys(v).forEach(function (p) { node.style[p] = v[p]; });
        } else if (k.indexOf('on') === 0 && typeof v === 'function') {
          node.addEventListener(k.slice(2).toLowerCase(), v);
        } else {
          node[k] = v;
        }
      });
    }
    (children || []).forEach(function (c) {
      if (c === null || c === undefined) return;
      node.appendChild(typeof c === 'string' ? document.createTextNode(c) : c);
    });
    return node;
  }

  function clear(node) {
    while (node && node.firstChild) node.removeChild(node.firstChild);
  }

  /* ---------------- 行：标题 / 说明 / 右侧控件 ---------------- */

  function rowText(title, summary) {
    var parts = [el('span', { class: 'row-title', text: title })];
    if (summary) parts.push(el('span', { class: 'row-sub', text: summary }));
    return el('div', { class: 'row-text' }, parts);
  }

  function row(title, summary, trailing, options) {
    var opts = options || {};
    var children = [rowText(title, summary)];
    if (trailing) children.push(trailing);
    return el('div', {
      class: 'row' + (opts.static ? ' row-static' : '') + (opts.back ? ' row-back' : ''),
      onClick: opts.onClick,
    }, children);
  }

  /* ---------------- 控件 ---------------- */

  function toggleSwitch(checked, onChange) {
    var btn = el('button', {
      class: 'switch',
      type: 'button',
      role: 'switch',
      'aria-checked': checked ? 'true' : 'false',
      onClick: function () {
        var next = btn.getAttribute('aria-checked') !== 'true';
        btn.setAttribute('aria-checked', next ? 'true' : 'false');
        onChange(next);
      },
    });
    return btn;
  }

  function chip(label, onClick) {
    return el('span', { class: 'chip', text: label, onClick: onClick });
  }

  /** 勾选框：用于「需要隐藏的底栏项目 / 顶部标签 / 按类型过滤」这类多选列表。 */
  function checkbox(checked, onChange) {
    var btn = el('button', {
      class: 'checkbox',
      type: 'button',
      role: 'checkbox',
      'aria-checked': checked ? 'true' : 'false',
      onClick: function () {
        var next = btn.getAttribute('aria-checked') !== 'true';
        btn.setAttribute('aria-checked', next ? 'true' : 'false');
        onChange(next);
      },
    });
    return btn;
  }

  function chevron() {
    return el('span', { class: 'chevron', text: '\u203A' });
  }

  function button(label, onClick, pressed) {
    return el('button', {
      class: 'btn',
      type: 'button',
      text: label,
      'aria-pressed': pressed ? 'true' : 'false',
      onClick: onClick,
    });
  }

  function sliderRow(id, label, min, max, value, unit) {
    var input = el('input', {
      type: 'range', id: id, min: min, max: max, value: value,
    });
    var readout = el('span', { id: id + 'V', text: String(value) });
    var rowEl = el('div', { class: 'slider-row' }, [
      el('span', { class: 'slider-label', text: label }),
      input,
      el('span', { class: 'slider-value' }, [readout, el('span', { class: 'slider-unit', text: unit })]),
    ]);
    return { row: rowEl, input: input, readout: readout };
  }

  /* ---------------- 节点树 → DOM ---------------- */

  /**
   * 一个 section 一张卡。见文件头「卡片模型」。
   *
   * @param opts.hideSectionTitles true = 仍然按 section 分卡，但不画大标题（功能页一级入口用）
   * @param opts.onBack 给了就在最上面单独放一张「返回上一页」的卡
   */
  function renderNodes(container, nodes, handlers, opts) {
    var options = opts || {};
    var hideTitles = !!options.hideSectionTitles;
    var onBack = options.onBack;
    var backLabel = options.backLabel || '返回上一页';
    clear(container);

    if (onBack) {
      container.appendChild(el('div', { class: 'card glass' }, [
        row(backLabel, '', el('span', { class: 'chevron back-chevron', text: '\u2039' }),
            { onClick: onBack, back: true }),
      ]));
    }

    /* 当前卡的状态 */
    var card = null;
    var rowCount = 0;      // 本卡已有多少行（决定是否插分隔线）

    function startCard(title) {
      card = el('div', { class: 'card glass' });
      rowCount = 0;
      if (title) {
        card.appendChild(el('div', { class: 'section-title', text: title }));
        container.appendChild(card);        // 有标题立刻挂
      }
    }

    /** 往当前卡追加一行；卡还没挂就先挂（无标题 section 的懒挂载）。 */
    function appendRow(node) {
      if (!card) startCard(null);
      if (!card.parentNode) container.appendChild(card);
      if (rowCount++ > 0) card.appendChild(el('div', { class: 'divider' }));
      card.appendChild(node);
    }

    (nodes || []).forEach(function (node) {
      if (!node) return;

      if (node.type === 'section') {
        startCard(hideTitles ? null : node.title);
        return;
      }
      if (node.type === 'note') {
        card = null;
        rowCount = 0;
        container.appendChild(el('p', { class: 'note', text: node.title || '' }));
        return;
      }

      if (node.type === 'switch') {
        appendRow(row(node.title, node.summary,
          toggleSwitch(!!node.value, function (v) { handlers.write(node.key, 'switch', v); })));
        return;
      }

      /* 「开关 + 输入框」行：按关键词过滤这类「一组关键词配一个开关」的项。 */
      if (node.type === 'text') {
        var lines = node.lines || 2;
        var input = el('textarea', {
          class: 'row-input' + (lines > 1 ? ' row-input-multi' : ''),
          rows: lines,
          placeholder: node.hint || '逗号分隔',
        });
        input.value = node.value || '';
        input.addEventListener('change', function () {
          handlers.write(node.key, 'text', input.value);
        });
        appendRow(el('div', { class: 'row row-text-edit' }, [
          el('div', { class: 'row-text-edit-top' }, [
            rowText(node.title, node.summary),
            // ★ 2026-10-31：没有开关键的行（`enabledKey` 为空，如「解析服务器」四个输入框）
            //   不能画开关 —— 否则一点就把地址写成一个布尔值。
            node.enabledKey ? toggleSwitch(!!node.enabled, function (v) {
              handlers.write(node.enabledKey, 'switch', v);
            }) : null,
          ]),
          input,
        ]));
        return;
      }

      /* 「开关 + 下限/上限两个输入框」行：按时长 / 播放量 / 评论数 / 点赞数过滤。 */
      if (node.type === 'range') {
        var minInput = el('input', {
          class: 'row-input row-input-half', type: 'number', inputmode: 'numeric',
          placeholder: '下限',
        });
        var maxInput = el('input', {
          class: 'row-input row-input-half', type: 'number', inputmode: 'numeric',
          placeholder: '上限',
        });
        minInput.value = node.min || '';
        maxInput.value = node.max || '';
        var commit = function () {
          handlers.write(node.key, 'range', { min: minInput.value, max: maxInput.value });
        };
        minInput.addEventListener('change', commit);
        maxInput.addEventListener('change', commit);
        appendRow(el('div', { class: 'row row-text-edit' }, [
          el('div', { class: 'row-text-edit-top' }, [
            rowText(node.title, node.summary || node.hint),
            toggleSwitch(!!node.enabled, function (v) {
              handlers.write(node.enabledKey, 'switch', v);
            }),
          ]),
          el('div', { class: 'row-range-inputs' }, [
            minInput,
            el('span', { class: 'row-range-sep', text: '～' }),
            maxInput,
            node.unit ? el('span', { class: 'row-range-unit', text: node.unit }) : null,
          ]),
        ]));
        return;
      }

      /* 「开关 + 拖动条」行（2026-10-31 字幕样式：字号 / 描边宽度 / 偏移 / 阴影半径）。
         拖动中只更新右侧数值，松手才写配置。 */
      if (node.type === 'slider') {
        var step = Math.max(1, node.step || 1);
        var decimals = node.decimals || 0;
        var range = el('input', {
          class: 'row-slider', type: 'range',
          min: node.min, max: node.max, step: step,
        });
        range.value = node.value != null ? node.value : node.min;
        var valueLabel = el('span', { class: 'row-slider-value' });
        var fmt = function (v) {
          var scaled = decimals > 0 ? (v / Math.pow(10, decimals)).toFixed(decimals)
                                    : String(v);
          return node.unit ? (scaled + ' ' + node.unit) : scaled;
        };
        valueLabel.textContent = fmt(Number(range.value));
        range.addEventListener('input', function () {
          valueLabel.textContent = fmt(Number(range.value));
        });
        range.addEventListener('change', function () {
          handlers.write(node.key, 'slider', Number(range.value));
        });
        appendRow(el('div', { class: 'row row-text-edit' }, [
          el('div', { class: 'row-text-edit-top' }, [
            rowText(node.title, node.summary),
            node.enabledKey ? toggleSwitch(!!node.enabled, function (v) {
              handlers.write(node.enabledKey, 'switch', v);
            }) : null,
          ]),
          el('div', { class: 'row-slider-wrap' }, [range, valueLabel]),
        ]));
        return;
      }

      /* 「开关 + 颜色」行（2026-10-31）：预置色块 + 真色盘。
         色盘 = 自绘 HSV 圆盘弹窗（用户 2026-10-31：「色盘选择器也不是真正的色盘」）。 */
      if (node.type === 'color') {
        var cur = node.value || '';
        var swatches = [];
        var wheelDot = el('span', { class: 'row-color-wheel-dot' });
        var wheel = el('button', {
          class: 'row-color-wheel', type: 'button', title: '色盘',
        }, [wheelDot]);
        var paintSwatch = function (hex) {
          swatches.forEach(function (s) {
            s.classList.toggle('on', s.dataset.hex.toLowerCase() === String(hex).toLowerCase());
          });
          wheelDot.style.background = hex ? cssColor(hex) : 'transparent';
        };
        (node.palette || []).forEach(function (hex) {
          var sw = el('span', { class: 'row-swatch' });
          sw.dataset.hex = hex;
          sw.style.background = cssColor(hex);
          if (hex.toLowerCase() === cur.toLowerCase()) sw.classList.add('on');
          sw.addEventListener('click', function () {
            paintSwatch(hex);
            handlers.write(node.key, 'color', hex);
          });
          swatches.push(sw);
        });
        wheel.addEventListener('click', function () {
          global.BiliNPUi.openColorWheel(cur || '#FFFFFFFF', function (hex) {
            paintSwatch(hex);
            handlers.write(node.key, 'color', hex);
          });
        });
        paintSwatch(cur);
        appendRow(el('div', { class: 'row row-text-edit' }, [
          el('div', { class: 'row-text-edit-top' }, [
            rowText(node.title, node.summary),
            node.enabledKey ? toggleSwitch(!!node.enabled, function (v) {
              handlers.write(node.enabledKey, 'switch', v);
            }) : null,
          ]),
          el('div', { class: 'row-swatches' }, swatches.concat([wheel])),
        ]));
        return;
      }

      /* 字幕预览行（2026-10-31 用户：「字幕样式里加上字幕预览」）。
         用当前样式参数画一段示例字幕，改任何一项都能立刻看到效果。 */
      if (node.type === 'subtitlePreview') {
        var stage = el('div', { class: 'subtitle-stage' });
        var line = el('div', { class: 'subtitle-line' });
        line.textContent = node.sample || '字幕预览效果 Subtitle Preview';
        stage.appendChild(line);
        applySubtitlePreview(stage, node);
        appendRow(el('div', { class: 'row row-text-edit', 'data-preview': node.key }, [
          el('div', { class: 'row-text-edit-top' }, [
            rowText(node.title, node.summary),
          ]),
          stage,
        ]));
        return;
      }

      /* 单选列表（圆点）：页面样式这类互斥取值。
         2026-10-29 用户：「我的页页面样式选择不要开关改成圆点选择」。 */
      if (node.type === 'radio') {
        var opts = node.options || [];
        var cur = node.value || '';
        var dots = [];      // 自己这一组的圆点（不能用外层 card，渲染完它指向最后一张卡）
        // ★ 2026-10-31：分组标题必须显示。清晰度那种 14 个档位铺开时，
        //   若只列「默认 / 8K / 杜比…」用户根本不知道这组是什么。
        if (node.title) {
          appendRow(el('div', { class: 'row row-radio-head' }, [
            el('div', { class: 'row-text' }, [
              el('span', { class: 'row-title', text: node.title }),
              node.summary ? el('span', { class: 'row-sub', text: node.summary }) : null,
            ]),
          ]));
        }
        opts.forEach(function (opt, idx) {
          var dot = el('span', { class: 'radio-dot' });
          if (opt.value === cur) dot.classList.add('on');
          dots.push(dot);
          /* 2026-11-10 用户：「删除按钮放在和皮肤名一行在名字后面」。
             项自带 action 时，在名字后面渲染一个按钮；点它只执行动作，不改选中态。 */
          var tail = null;
          if (opt.action && opt.action.label) {
            tail = el('button', {
              class: 'radio-del' + (opt.action.danger ? ' danger' : ''),
              type: 'button',
              text: opt.action.label,
              onClick: function (ev) {
                if (ev && ev.stopPropagation) ev.stopPropagation();
                handlers.write(node.key, 'radioAction', opt.value);
              },
            });
          }
          appendRow(el('div', {
            class: 'row row-radio',
            onClick: function () {
              if (opt.value === cur) return;
              cur = opt.value;
              dots.forEach(function (d, i) {
                d.classList.toggle('on', opts[i] && opts[i].value === cur);
              });
              handlers.write(node.key, 'radio', cur);
            },
          }, [
            el('div', { class: 'row-text' }, [el('span', { class: 'row-title', text: opt.label })]),
            tail,
            dot,
          ]));
        });
        return;
      }

      /* 勾选列表：**N 行**，逐行交给 appendRow —— 与标题必然同卡、分隔线只出现在行之间。 */
      if (node.type === 'checklist') {
        var items = node.items || [];
        if (node.summary) {
          appendRow(el('div', { class: 'row row-static' }, [
            el('div', { class: 'row-text' }, [el('span', { class: 'row-sub', text: node.summary })]),
          ]));
        }
        if (!items.length) {
          appendRow(el('p', { class: 'empty', text: node.emptyText || '暂无可选项' }));
          return;
        }
        /* 2026-11-08: <=3 items -> one horizontal row. Pure DOM, cannot break the page.
           （2026-11-10 从 assets 版搬回源码树：之前只在打包产物里手改，重新 build 就被冲掉。） */
        try {
          if (items.length <= 3) {
            var box = document.createElement('div');
            box.setAttribute('style', 'display:flex;width:100%;align-items:center;gap:0;');
            items.forEach(function (item, idx) {
              var cell = document.createElement('div');
              cell.setAttribute('style', 'flex:1 1 0;min-width:0;display:flex;align-items:center;justify-content:center;gap:6px;');
              var lab = document.createElement('span');
              lab.className = 'row-title';
              lab.textContent = item.title;
              var cb = document.createElement('input');
              cb.type = 'checkbox';
              cb.checked = !!item.checked;
              cb.setAttribute('style', 'width:18px;height:18px;flex:0 0 auto;');
              cb.addEventListener('change', (function (i2) {
                return function (ev) {
                  items[i2].checked = !!ev.target.checked;
                  handlers.write(node.key, 'checklist',
                    items.filter(function (x) { return x.checked; }).map(function (x) { return x.title; }));
                };
              })(idx));
              cell.appendChild(lab);
              cell.appendChild(cb);
              box.appendChild(cell);
            });
            var host = document.createElement('div');
            host.className = 'row';
            host.appendChild(box);
            appendRow(host);
            return;
          }
        } catch (e) {
          console.log('[np] checklist compact failed: ' + e);
        }
        items.forEach(function (item, idx) {
          appendRow(row(item.title, '', checkbox(!!item.checked, function (v) {
            items[idx].checked = v;
            handlers.write(node.key, 'checklist',
              items.filter(function (x) { return x.checked; }).map(function (x) { return x.title; }));
          })));
        });
        return;
      }

      /* 缩略图行（2026-11-10）：左边一张图，右边标题/说明 + 按钮。
         用户：「装扮库里点开皮肤……点进去再显示有几个并显示缩略图和应用和保存按钮」。 */
      if (node.type === 'thumb') {
        var thumb = null;
        if (node.url) {
          thumb = el('img', { class: 'row-thumb', src: node.url, alt: '', loading: 'lazy' });
        } else {
          thumb = el('span', { class: 'row-thumb row-thumb-empty' });
        }
        var tbtns = [];
        (node.items || []).forEach(function (it) {
          tbtns.push(el('button', {
            class: 'thumb-btn' + (it.danger ? ' danger' : ''),
            type: 'button',
            text: it.label,
            onClick: function (ev) {
              if (ev && ev.stopPropagation) ev.stopPropagation();
              handlers.action(it.key);
            },
          }));
        });
        appendRow(el('div', { class: 'row row-thumb-row' }, [
          thumb,
          el('div', { class: 'row-thumb-main' }, [
            el('div', { class: 'row-text' }, [
              el('span', { class: 'row-title', text: node.title }),
              node.summary ? el('span', { class: 'row-sub', text: node.summary }) : null,
            ]),
            tbtns.length ? el('div', { class: 'row-thumb-actions' }, tbtns) : null,
          ]),
        ]));
        return;
      }

      /* 2026-11-08: buttons row (MenuBridge emits type:'buttons').
         （2026-11-10 从 assets 版搬回源码树 —— 之前只改了打包产物，
          `tools/build_webui.py` 一跑就整段丢掉，表现是「导入主题页没有导入/选文件按钮」。） */
      if (node.type === 'buttons') {
        try {
          if (node.title) {
            appendRow(el('div', { class: 'row row-static' }, [
              el('div', { class: 'row-text' }, [el('span', { class: 'row-title', text: node.title })]),
            ]));
          }
          var bitems = node.items || [];
          var bar = document.createElement('div');
          bar.setAttribute('style', 'display:flex;gap:10px;width:100%;align-items:center;');
          bitems.forEach(function (it) {
            var b = document.createElement('button');
            b.textContent = it.label;
            var color = it.danger ? '#e5484d' : '#fb7299';
            b.setAttribute('style', 'flex:1 1 0;min-width:0;min-height:40px;border-radius:10px;'
              + 'border:1px solid rgba(128,128,128,.35);background:transparent;'
              + 'font-size:14px;color:' + color + ';');
            b.addEventListener('click', function () { handlers.action(it.key); });
            bar.appendChild(b);
          });
          var bwrap = document.createElement('div');
          bwrap.className = 'row';
          bwrap.appendChild(bar);
          appendRow(bwrap);
          return;
        } catch (e) {
          console.log('[np] buttons failed: ' + e);
        }
      }

      if (node.type === 'cycle') {
        var opts = node.options || [];
        /* 带 options 的 cycle 行 = **进子页选档**（2026-10-30 用户：「和之前一样子页选择」）。
           行尾只放箭头 —— 不再显示当前档位文案（用户：「项目后面显示什么清晰度干啥」）。 */
        if (opts.length) {
          appendRow(row(node.title, node.summary, chevron(), {
            onClick: function () { handlers.cycleSub(node); },
          }));
          return;
        }
        var chipEl = chip(node.label || node.value || '');
        appendRow(row(node.title, node.summary, chipEl, {
          onClick: function () {
            handlers.cycle(node.key).then(function (res) {
              if (res && res.label) chipEl.textContent = res.label;
            });
          },
        }));
        return;
      }
      if (node.type === 'nav') {
        appendRow(row(node.title, node.summary, chevron(), {
          onClick: function () { handlers.nav(node.pageId, node.title); },
        }));
        return;
      }
      if (node.type === 'action') {
        appendRow(row(node.title, node.summary, chevron(), {
          onClick: function () { handlers.action(node.key); },
        }));
        return;
      }
      /* 开关 + 入口同一行（2026-11-10 从 assets 版搬回源码树，UiNode.Link 用）。 */
      if (node.type === 'link') {
        appendRow(row(node.title, node.summary,
          el('span', { class: 'row-link-right', style: 'display:flex;align-items:center;gap:14px;', onClick: function (e) { e.stopPropagation(); } }, [
            toggleSwitch(!!node.value, function (v) { handlers.write(node.enabledKey, 'switch', v); }),
            chevron()
          ]),
          { onClick: function () { handlers.nav(node.pageId, node.title); } }));
        return;
      }
      // info
      appendRow(row(node.title, node.summary, null, { static: true }));
    });

    if (!container.firstChild) {
      container.appendChild(el('p', { class: 'empty', text: '这里还没有可调整的项目' }));
    }
  }

  /**
   * 勾选列表子页（宿主侧 `pick:*` 专用）：一张卡 = 标题 + 全部勾选项。
   *
   * 与 renderNodes 的 checklist 节点同一形态，只是数据来自 `pickItems`。
   *
   * @param items [{title, checked}]
   * @param onToggle (index, checked) => void
   */
  function renderCheckList(container, title, items, onToggle, opts) {
    var options = opts || {};
    clear(container);
    if (options.onBack) {
      container.appendChild(el('div', { class: 'card glass' }, [
        row('返回上一页', '', el('span', { class: 'chevron back-chevron', text: '\u2039' }),
            { onClick: options.onBack, back: true }),
      ]));
    }
    var card = el('div', { class: 'card glass' });
    if (title) card.appendChild(el('div', { class: 'section-title', text: title }));
    (items || []).forEach(function (item, i) {
      if (i > 0) card.appendChild(el('div', { class: 'divider' }));
      card.appendChild(row(item.title, item.summary || '',
        checkbox(!!item.checked, function (v) { onToggle(i, v); })));
    });
    container.appendChild(card);
    if (!items || !items.length) {
      container.appendChild(el('p', { class: 'empty', text: options.emptyText || '暂无可选项' }));
    }
  }

  /**
   * 单选列表子页（档位选择）：一张卡 = 标题 + 每档一行，当前档右侧打勾。
   *
   * 与 renderCheckList 的区别：这是**单选**（点一档就定），不是多选。
   * 2026-10-30 用户：「搞弹窗干嘛？和之前一样子页选择啊」。
   *
   * @param labels 档位文案
   * @param curIndex 当前档下标（-1 = 未选中）
   * @param onPick (index) => void
   */
  function renderChoiceList(container, title, labels, curIndex, onPick, opts) {
    var options = opts || {};
    clear(container);
    if (options.onBack) {
      container.appendChild(el('div', { class: 'card glass' }, [
        row('返回上一页', '', el('span', { class: 'chevron back-chevron', text: '\u2039' }),
            { onClick: options.onBack, back: true }),
      ]));
    }
    var card = el('div', { class: 'card glass' });
    if (title) card.appendChild(el('div', { class: 'section-title', text: title }));
    (labels || []).forEach(function (label, i) {
      if (i > 0) card.appendChild(el('div', { class: 'divider' }));
      var trail = i === curIndex
        ? el('span', { class: 'chevron', text: '\u2713' })
        : null;
      card.appendChild(row(label, '', trail, {
        onClick: function () { onPick(i); },
      }));
    });
    container.appendChild(card);
  }
  /* ---------------- 色盘（色相环 + 饱和度/明度方块） ----------------

     2026-10-31 用户两轮反馈：「色盘选择器也不是真正的色盘呀」→「色盘还是不标准吧，
     不行看看别人开源的项目参考下」。

     标准形态参考主流开源取色器（PixiEditor 的 `SquarePicker`、`just_color_picker`、
     CuoreUI 的 `cuiColorPickerWheel`）：**外圈色相环 + 内嵌饱和度/明度方块**。
     - 外环：角度 = 色相 H（360° 全彩）
     - 内方块：横轴 = 饱和度 S（左白 → 右本色），纵轴 = 明度 V（上亮 → 下黑）

     字幕颜色行与设置页「强调色」共用这一个组件（[openColorWheel]）。
  */

  /**
   * `#AARRGGBB` → CSS 可用的 `#RRGGBB`。
   *
   * ★ 2026-10-31 修的真 bug：之前直接 `hex.slice(0, 7)`，
   * 而本模块存的格式是 **AARRGGBB**（alpha 在前）—— `#FFFF0000`（红）截出来是
   * `#FFFF00`（黄），于是所有预置色块和色盘里的颜色**整体错位**。
   * 正确做法是丢掉前两位 alpha：`'#' + hex.slice(3)`。
   */
  function cssColor(hex) {
    var v = String(hex || '').trim();
    if (!v) return '';
    if (v[0] !== '#') v = '#' + v;
    if (v.length === 9) return '#' + v.slice(3);   // #AARRGGBB
    return v;                                      // #RRGGBB 原样
  }

  /** `#AARRGGBB` / `#RRGGBB` → `{h,s,v}`（0–360 / 0–1 / 0–1）。 */
  function hexToHsv(hex) {
    var m = /^#?([0-9a-fA-F]{6,8})$/.exec(String(hex || '').trim());
    if (!m) return { h: 0, s: 0, v: 1 };
    var h = m[1].length === 8 ? m[1].slice(2) : m[1];
    var r = parseInt(h.slice(0, 2), 16) / 255;
    var g = parseInt(h.slice(2, 4), 16) / 255;
    var b = parseInt(h.slice(4, 6), 16) / 255;
    var max = Math.max(r, g, b), min = Math.min(r, g, b), d = max - min;
    var hue = 0;
    if (d !== 0) {
      if (max === r) hue = 60 * (((g - b) / d) % 6);
      else if (max === g) hue = 60 * ((b - r) / d + 2);
      else hue = 60 * ((r - g) / d + 4);
    }
    if (hue < 0) hue += 360;
    return { h: hue, s: max === 0 ? 0 : d / max, v: max };
  }

  /** `{h,s,v}` → `#AARRGGBB`。 */
  function hsvToHex(h, s, v) {
    var hh = ((h % 360) + 360) % 360;
    var ss = Math.min(1, Math.max(0, s));
    var vv = Math.min(1, Math.max(0, v));
    var c = vv * ss;
    var x = c * (1 - Math.abs(((hh / 60) % 2) - 1));
    var m = vv - c;
    var rgb;
    if (hh < 60) rgb = [c, x, 0];
    else if (hh < 120) rgb = [x, c, 0];
    else if (hh < 180) rgb = [0, c, x];
    else if (hh < 240) rgb = [0, x, c];
    else if (hh < 300) rgb = [x, 0, c];
    else rgb = [c, 0, x];
    var out = '#FF';
    rgb.forEach(function (n) {
      out += ('0' + Math.round((n + m) * 255).toString(16)).slice(-2).toUpperCase();
    });
    return out;
  }

  /**
   * 打开色盘弹窗（模态）。`onPick(hex)` 在用户按「确定」时回调一次。
   *
   * 交互：拖外环改色相，拖内方块改饱和度/明度；两者都实时刷新预览与 hex。
   */
  function openColorWheel(currentHex, onPick, opts) {
    var options = opts || {};
    var hsv = hexToHsv(currentHex);
    var modal = el('div', { class: 'modal color-wheel-modal' });
    var canvas = el('canvas', { class: 'color-wheel-canvas', width: 300, height: 300 });
    var preview = el('div', { class: 'color-wheel-preview' });
    var hexText = el('div', { class: 'color-wheel-hex' });

    function paint() {
      var hex = hsvToHex(hsv.h, hsv.s, hsv.v);
      preview.style.background = hex;
      hexText.textContent = hex;
      drawRingWheel(canvas, hsv);
    }

    var dragging = false;
    var dragSquare = false;

    function geometry() {
      var w = canvas.width, h = canvas.height;
      var cx = w / 2, cy = h / 2;
      var outer = Math.min(cx, cy) - 4;
      var ring = Math.min(w, h) * 0.13;
      var inner = outer - ring;
      var side = inner * 1.18;
      return { cx: cx, cy: cy, outer: outer, ring: ring, inner: inner, side: side,
               left: cx - side / 2, top: cy - side / 2 };
    }

    function pickFromEvent(ev) {
      var rect = canvas.getBoundingClientRect();
      var px = (ev.clientX - rect.left) * (canvas.width / rect.width);
      var py = (ev.clientY - rect.top) * (canvas.height / rect.height);
      var g = geometry();
      if (px >= g.left && px <= g.left + g.side && py >= g.top && py <= g.top + g.side) {
        hsv.s = Math.max(0, Math.min(1, (px - g.left) / g.side));
        hsv.v = Math.max(0, Math.min(1, 1 - (py - g.top) / g.side));
        dragSquare = true;
      } else {
        var dx = px - g.cx, dy = py - g.cy;
        var dist = Math.sqrt(dx * dx + dy * dy);
        if (dist >= g.inner) {
          var angle = Math.atan2(dy, dx) * 180 / Math.PI;
          hsv.h = ((angle % 360) + 360) % 360;
        }
        dragSquare = false;
      }
      paint();
    }
    canvas.addEventListener('pointerdown', function (ev) {
      dragging = true;
      canvas.setPointerCapture && canvas.setPointerCapture(ev.pointerId);
      pickFromEvent(ev);
      ev.preventDefault();
    });
    canvas.addEventListener('pointermove', function (ev) {
      if (dragging) { pickFromEvent(ev); ev.preventDefault(); }
    });
    canvas.addEventListener('pointerup', function () { dragging = false; dragSquare = false; });
    canvas.addEventListener('pointercancel', function () { dragging = false; dragSquare = false; });

    var card = el('div', { class: 'modal-card card glass' }, [
      el('div', { class: 'section-title', text: options.title || '选择颜色' }),
      el('div', { class: 'color-wheel-body' }, [
        el('div', { class: 'color-wheel-stage' }, [canvas]),
        el('div', { class: 'color-wheel-side' }, [preview, hexText]),
      ]),
      el('div', { class: 'btn-row' }, [
        el('button', {
          class: 'btn', type: 'button', text: '取消',
          onClick: function () { close(); },
        }),
        el('button', {
          class: 'btn primary', type: 'button', text: '确定',
          onClick: function () {
            var hex = hsvToHex(hsv.h, hsv.s, hsv.v);
            close();
            onPick(hex);
          },
        }),
      ]),
    ]);
    modal.appendChild(card);

    function close() {
      if (modal.parentNode) modal.parentNode.removeChild(modal);
      document.removeEventListener('keydown', onKey);
    }
    function onKey(ev) { if (ev.key === 'Escape') close(); }
    document.addEventListener('keydown', onKey);
    modal.addEventListener('click', function (ev) {
      if (ev.target === modal) close();
    });

    document.body.appendChild(modal);
    paint();
    return { close: close };
  }

  /**
   * 画「色相环 + 饱和度/明度方块」（标准取色器形态）。
   *
   * 环用 `ImageData` 逐像素写（仅环带范围，像素数不多）；
   * 方块用两个 `createLinearGradient` 叠加（左白→右本色，再叠上透明→下黑），
   * 与原生实现同一套公式。
   */
  function drawRingWheel(canvas, hsv) {
    var ctx = canvas.getContext && canvas.getContext('2d');
    if (!ctx) return;
    var w = canvas.width, h = canvas.height;
    var g = { cx: w / 2, cy: h / 2, outer: Math.min(w, h) / 2 - 4 };
    g.ring = Math.min(w, h) * 0.13;
    g.inner = g.outer - g.ring;
    g.side = g.inner * 1.18;
    g.left = g.cx - g.side / 2;
    g.top = g.cy - g.side / 2;

    ctx.clearRect(0, 0, w, h);

    // ---- 外圈色相环 ----
    var img = ctx.createImageData(w, h);
    var data = img.data;
    for (var y = 0; y < h; y++) {
      for (var x = 0; x < w; x++) {
        var dx = x - g.cx + 0.5, dy = y - g.cy + 0.5;
        var dist = Math.sqrt(dx * dx + dy * dy);
        var i = (y * w + x) * 4;
        if (dist > g.outer || dist < g.inner) { data[i + 3] = 0; continue; }
        var angle = Math.atan2(dy, dx) * 180 / Math.PI;
        // ★ 2026-10-31 修：`hsvToHex` 返回的是 **#AARRGGBB**（9 字符，alpha 在前），
        //   直接按 `slice(1,3)/(3,5)/(5,7)` 取的是 A/R/G —— 红会变成黄、绿会变成青。
        //   必须先转成 CSS 的 `#RRGGBB` 再取通道。
        var rgbHex = cssColor(hsvToHex(((angle % 360) + 360) % 360, 1, 1));
        data[i] = parseInt(rgbHex.slice(1, 3), 16);
        data[i + 1] = parseInt(rgbHex.slice(3, 5), 16);
        data[i + 2] = parseInt(rgbHex.slice(5, 7), 16);
        data[i + 3] = 255;
      }
    }
    ctx.putImageData(img, 0, 0);

    // ---- 内方块：左白 → 右本色，再叠上透明 → 下黑 ----
    var pure = cssColor(hsvToHex(hsv.h, 1, 1));
    var base = ctx.createLinearGradient(g.left, 0, g.left + g.side, 0);
    base.addColorStop(0, '#ffffff');
    base.addColorStop(1, pure);
    ctx.fillStyle = base;
    ctx.fillRect(g.left, g.top, g.side, g.side);

    var shade = ctx.createLinearGradient(0, g.top, 0, g.top + g.side);
    shade.addColorStop(0, 'rgba(0,0,0,0)');
    shade.addColorStop(1, 'rgba(0,0,0,1)');
    ctx.fillStyle = shade;
    ctx.fillRect(g.left, g.top, g.side, g.side);

    // ---- 两个游标 ----
    function cursor(px, py) {
      ctx.beginPath();
      ctx.arc(px, py, 8, 0, Math.PI * 2);
      ctx.lineWidth = 2.4;
      ctx.strokeStyle = '#ffffff';
      ctx.stroke();
      ctx.beginPath();
      ctx.arc(px, py, 9.4, 0, Math.PI * 2);
      ctx.lineWidth = 1;
      ctx.strokeStyle = 'rgba(0,0,0,.45)';
      ctx.stroke();
    }
    cursor(g.left + g.side * hsv.s, g.top + g.side * (1 - hsv.v));
    var ang = hsv.h * Math.PI / 180;
    cursor(g.cx + Math.cos(ang) * (g.outer - g.ring / 2), g.cy + Math.sin(ang) * (g.outer - g.ring / 2));
  }

  /**
   * 把一份预览参数画到 `stage` 上（字幕预览行与「改完立刻刷新」共用）。
   *
   * 描边用 8 向 `text-shadow` 模拟，与原生「先描边后填充」的视觉一致。
   */
  function applySubtitlePreview(stage, node) {
    if (!stage) return;
    var line = stage.querySelector('.subtitle-line');
    if (!line) return;
    var fill = cssColor(node.fillColor) || '#ffffff';
    var stroke = cssColor(node.strokeColor) || '#000000';
    var sp = node.fontSizeSp > 0 ? node.fontSizeSp : 20;
    line.style.fontSize = sp + 'px';
    line.style.color = fill;
    line.style.fontWeight = node.bold ? '700' : '400';
    line.style.transform = 'translateY(' + (-(node.offsetDp || 0)) + 'px)';
    line.title = node.fontPath || '';
    var shadows = [];
    if (node.strokeWidth > 0) {
      var w = Math.max(1, Math.round(node.strokeWidth));
      for (var dx = -w; dx <= w; dx++) {
        for (var dy = -w; dy <= w; dy++) {
          if (dx === 0 && dy === 0) continue;
          shadows.push(dx + 'px ' + dy + 'px 0 ' + stroke);
        }
      }
    }
    if (node.shadow && node.shadowRadius > 0) {
      shadows.push('0 ' + Math.round(node.shadowRadius * 0.5) + 'px ' +
        Math.round(node.shadowRadius) + 'px rgba(0,0,0,.6)');
    }
    line.style.textShadow = shadows.length ? shadows.join(', ') : 'none';
    return line;
  }

  global.BiliNPUi = {
    el: el,
    clear: clear,
    row: row,
    toggleSwitch: toggleSwitch,
    checkbox: checkbox,
    chip: chip,
    button: button,
    sliderRow: sliderRow,
    renderNodes: renderNodes,
    renderCheckList: renderCheckList,
    renderChoiceList: renderChoiceList,
    openColorWheel: openColorWheel,
    cssColor: cssColor,
    hexToHsv: hexToHsv,
    hsvToHex: hsvToHex,
    applySubtitlePreview: applySubtitlePreview,
  };
})(window);
