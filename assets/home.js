/*!
 * 电视浏览器 — 首屏
 *
 * 三件事：
 *   1. 按屏幕尺寸算出栅格（一个格子多大、一排能放几个），
 *      收藏超过一排就折叠出「更多」，最近打开只显示一排。
 *   2. 把 URL 变成"图标 + 名称"：图标在线抓站点自己的 favicon，
 *      失败就回落到首字母色块；常见站点配了中文名和品牌色。
 *   3. 长按确定键弹出「收藏 / 删除」菜单（原生识别长按，页面接事件）。
 *
 * 数据由原生推过来（window.tvHome.setData），这里只负责显示和交互。
 */
(function () {
  'use strict';

  /* ------------------------------------------------------------ 搜索引擎 -- */

  var ENGINES = [
    { id: 'baidu', name: '百度', prefix: 'https://www.baidu.com/s?wd=' },
    { id: 'bing', name: '必应', prefix: 'https://cn.bing.com/search?q=' },
    { id: 'sogou', name: '搜狗', prefix: 'https://www.sogou.com/web?query=' },
    { id: 'google', name: '谷歌', prefix: 'https://www.google.com/search?q=' },
  ];

  /* -------------------------------------------------- 常见站点的名字与颜色 -- */

  /** 主域名 → 中文名（不在这张表里的就用域名本身当名字） */
  var NAMES = {
    'bilibili.com': '哔哩哔哩',
    'baidu.com': '百度',
    'google.com': 'Google',
    'weibo.com': '微博',
    'zhihu.com': '知乎',
    'taobao.com': '淘宝',
    'tmall.com': '天猫',
    'jd.com': '京东',
    'qq.com': '腾讯',
    'v.qq.com': '腾讯视频',
    'iqiyi.com': '爱奇艺',
    'youku.com': '优酷',
    'ixigua.com': '西瓜视频',
    'douban.com': '豆瓣',
    '163.com': '网易',
    'music.163.com': '网易云音乐',
    'cctv.com': '央视网',
    'tv.cctv.com': '央视影音',
    'sina.com.cn': '新浪',
    'sohu.com': '搜狐',
    'toutiao.com': '今日头条',
    'douyin.com': '抖音',
    'ximalaya.com': '喜马拉雅',
    'kuaishou.com': '快手',
    '12306.cn': '铁路12306',
    'amap.com': '高德地图',
    'github.com': 'GitHub',
    'youtube.com': 'YouTube',
    'wikipedia.org': '维基百科',
    'smzdm.com': '什么值得买',
    'zhihuishu.com': '智慧树',
  };

  /** 主域名 → 品牌色（没有的按域名哈希生成一个稳定的颜色） */
  var TINTS = {
    'bilibili.com': '#fb7299',
    'baidu.com': '#2932e1',
    'weibo.com': '#e6162d',
    'zhihu.com': '#0084ff',
    'taobao.com': '#ff5000',
    'tmall.com': '#ff0036',
    'jd.com': '#e1251b',
    'qq.com': '#12b7f5',
    'v.qq.com': '#ff7700',
    'iqiyi.com': '#00be06',
    'youku.com': '#1eb8ff',
    'ixigua.com': '#fa2a2a',
    'douban.com': '#2e963d',
    '163.com': '#c20c0c',
    'music.163.com': '#c20c0c',
    'cctv.com': '#c7000b',
    'tv.cctv.com': '#c7000b',
    'sina.com.cn': '#e6162d',
    'sohu.com': '#f5b800',
    'toutiao.com': '#f04142',
    'douyin.com': '#161823',
    'ximalaya.com': '#f86442',
    'kuaishou.com': '#ff5000',
    '12306.cn': '#3b7ede',
    'amap.com': '#00a6fb',
    'github.com': '#24292f',
    'youtube.com': '#ff0000',
    'wikipedia.org': '#636466',
    'smzdm.com': '#d93b3b',
  };

  /* ------------------------------------------------------------ DOM 引用 -- */

  var favGrid = document.getElementById('fav-grid');
  var favEmpty = document.getElementById('fav-empty');
  var recentGrid = document.getElementById('recent-grid');
  var recentEmpty = document.getElementById('recent-empty');
  var enginesBox = document.getElementById('engines');
  var form = document.getElementById('search');
  var input = document.getElementById('q');
  var sheet = document.getElementById('sheet');
  var sheetMask = document.getElementById('sheet-mask');
  var sheetTitle = document.getElementById('sheet-title');
  var sheetSite = document.getElementById('sheet-site');
  var sheetActions = document.getElementById('sheet-actions');
  var hintEl = document.querySelector('.hint');

  /* -------------------------------------------------------------- 状态 -- */

  var S = {
    favorites: [],
    recent: [],
    engine: 'baidu',
    /** 用户自定义的站点名（编辑卡片时填的） */
    titles: {},
    expanded: false,
    /** 正在调整位置的收藏项下标；-1 = 不在移动模式 */
    moving: -1,
    layout: { cell: 104, gap: 18, cols: 6 },
  };

  /* 手势吃掉一次点击：长按/拖拽结束后别让卡片顺手被打开 */
  var firedClick = false;
  /** 长按进入的编辑模式：卡片抖动、左上角出减号、可拖动排序 */
  var editMode = false;

  /* ------------------------------------------------------------ 小工具 -- */

  function clamp(lo, v, hi) {
    return Math.max(lo, Math.min(hi, v));
  }

  /** 主域名：去掉 www. 之类的常见前缀，用来查名字/颜色/图标 */
  function hostOf(url) {
    try {
      var u = new URL(url);
      return u.hostname.replace(/^(www|m|mobile|wap)\./i, '') || u.hostname;
    } catch (e) {
      return '';
    }
  }

  function matchTable(table, host) {
    if (!host) return null;
    if (Object.prototype.hasOwnProperty.call(table, host)) return table[host];
    var parts = host.split('.');
    // 逐级往上找：v.qq.com → qq.com
    for (var i = 1; i < parts.length - 1; i++) {
      var key = parts.slice(i).join('.');
      if (Object.prototype.hasOwnProperty.call(table, key)) return table[key];
    }
    return null;
  }

  function nameFor(url) {
    var key = normalize(url);
    if (S.titles && S.titles[key]) return S.titles[key];
    var host = hostOf(url);
    return matchTable(NAMES, host) || host || String(url || '').replace(/^https?:\/\//i, '');
  }

  /*
   * 卡片底色：按域名算一个稳定的低饱和渐变。
   * 用低饱和（30% 上下）而不是站点品牌色 —— 12 个卡片并排时，
   * 高饱和色块会互相打架，低饱和只留一点点色相差异，看着干净。
   */
  function tintFor(url) {
    var host = hostOf(url);
    var n = 0;
    for (var i = 0; i < host.length; i++) n = (n * 31 + host.charCodeAt(i)) >>> 0;
    var hue = n % 360;
    return {
      top: 'hsl(' + hue + ', 30%, 23%)',
      bottom: 'hsl(' + hue + ', 34%, 14%)'
    };
  }

  function initialFor(url) {
    var host = hostOf(url);
    var name = matchTable(NAMES, host);
    if (name) return name.slice(0, 1);
    return (host.replace(/^\W+/, '').slice(0, 1) || '?');
  }

  function normalize(url) {
    var s = String(url || '').trim();
    if (!s) return '';
    if (!/^https?:\/\//i.test(s)) s = 'https://' + s;
    return s;
  }

  /** 用户input 里打的是网址还是关键词 */
  function asUrl(text) {
    var t = String(text || '').trim();
    if (!t || /\s/.test(t)) return null;
    if (/^https?:\/\/\S+$/i.test(t)) return t;
    // example.com / example.com/path / 192.168.1.1:8080 —— 有域名形状就直接当网址
    if (/^[\w-]+(\.[\w-]+)+(:\d+)?(\/\S*)?$/.test(t)) return 'https://' + t;
    if (/^localhost(:\d+)?(\/\S*)?$/.test(t)) return 'http://' + t;
    return null;
  }

  function engineById(id) {
    for (var i = 0; i < ENGINES.length; i++) {
      if (ENGINES[i].id === id) return ENGINES[i];
    }
    return ENGINES[0];
  }

  function isFavorite(url) {
    var u = normalize(url);
    for (var i = 0; i < S.favorites.length; i++) {
      if (normalize(S.favorites[i]) === u) return true;
    }
    return false;
  }

  /* ------------------------------------------------------------ 原生桥 -- */

  function native(method, arg) {
    try {
      if (window.kbHost && typeof window.kbHost[method] === 'function') {
        window.kbHost[method](arg);
        return true;
      }
    } catch (e) { /* 桥不在（比如用浏览器打开调试）时静默降级 */ }
    return false;
  }

  /** 打开一个网页：交给原生开新标签页，普通浏览器里就退化成新窗口 */
  function openUrl(url) {
    if (!/^https?:\/\//i.test(url)) return;
    if (!native('newTab', url)) {
      try { window.open(url, '_blank', 'noopener'); } catch (e) { /* ignore */ }
    }
  }

  /* -------------------------------------------------------------- 尺寸 -- */
  /*
   * 电视的逻辑分辨率差得很远（1080p 常见 960×540，也有 1920×1080），
   * 所以格子大小按"屏高的一小部分"来定，再受屏宽和上下限约束。
   */

  /** 图标格子的大小 = 算出来的基准值 × 这个比例（0.75 就是缩到四分之三） */
  var ICON_SCALE = 0.75;

  function applyLayout() {
    var W = document.documentElement.clientWidth || window.innerWidth || 960;
    // 样式尺寸保持纯 vw（避免首帧闪跳和跨密度误差），这里仅同步记录布局数值供接口查询
    var cell = Math.round(W * 0.105);
    var gap = Math.round(W * 0.022);
    var cols = 7;

    S.layout = { cell: cell, gap: gap, cols: cols };
    return S.layout;
  }

  /* -------------------------------------------------------------- 卡片 -- */

  /*
   * 内置站点 logo：构建期从站点抓下来、打进 APK。
   *
   * 为什么不用运行时抓：现代站点基本都把图标写在 <link rel="icon"> 里，
   * 根目录 /favicon.ico 十有八九是 404 —— 于是整页卡片全部退回首字母，
   * 看起来就是"一片纯色 + 一个孤零零的字"。打包进来既稳又不用等网络。
   * 未知站点仍走网络兜底（apple-touch-icon → favicon.ico → 首字母）。
   */
  var LOCAL_ICONS = {
    'baidu.com': 'ic-baidu.png',
    'google.com': 'ic-google.png',
    'youtube.com': 'ic-youtube.png',
    'bilibili.com': 'ic-bilibili.png',
    'zhihu.com': 'ic-zhihu.png',
    'taobao.com': 'ic-taobao.png',
    'weibo.com': 'ic-weibo.png',
    'douban.com': 'ic-douban.png',
    'jd.com': 'ic-jd.png',
    'youku.com': 'ic-youku.png',
    'iqiyi.com': 'ic-iqiyi.png',
    'v.qq.com': 'ic-qqvideo.png',
    'music.163.com': 'ic-netease.png'
  };

  function bareHost(host) {
    return String(host || '').replace(/^www\./i, '').toLowerCase();
  }

  var FAVICON_CANDIDATES = [
    '/apple-touch-icon.png',
    '/apple-touch-icon-precomposed.png',
    '/favicon.ico',
    '/favicon.png'
  ];

  function markLoaded(img) {
    if (img.naturalWidth > 1 && img.naturalHeight > 1) {
      if (img.parentNode) img.parentNode.classList.add('has-icon');
    }
  }

  function loadFavicon(img, host) {
    if (!host) { img.remove(); return; }

    // 1) 内置 logo（默认站点全走这条，不依赖网络）
    var local = LOCAL_ICONS[bareHost(host)];
    if (local) {
      img.onload = function () { markLoaded(img); };
      img.onerror = function () { img.remove(); };
      img.src = local;
      return;
    }

    // 2) 未知站点：按常见路径试
    var tried = 0;
    function next() {
      if (tried >= FAVICON_CANDIDATES.length) { img.remove(); return; }
      var url = 'https://' + host + FAVICON_CANDIDATES[tried++];
      img.onerror = next;
      img.onload = function () {
        // 有的站点拿"找不到页"当 200 返回，解码不出图的时候自然尺寸是 0
        if (img.naturalWidth > 1 && img.naturalHeight > 1) markLoaded(img);
        else next();
      };
      img.src = url;
    }
    next();
  }

  /**
   * 一个网站卡片：图标 + 名称。
   * @param {string} url
   * @param {'fav'|'recent'} kind  长按菜单按它决定能做什么
   */
  function makeCard(url, kind) {
    var host = hostOf(url);

    var a = document.createElement('a');
    a.className = 'site';
    // 注意：必须用冒泡阶段。用捕获阶段会在事件到达减号按钮之前就被拦掉，
    // 结果就是"编辑模式里减号点不动"。
    a.addEventListener('click', function (e) {
      if (firedClick || editMode) {
        e.preventDefault();
        firedClick = false;
      }
    });
    a.href = normalize(url);
    a.target = '_blank';          // 交给注入脚本变成"新标签页"
    a.rel = 'noopener';
    a.dataset.url = normalize(url);
    a.dataset.kind = kind;

    var icon = document.createElement('span');
    icon.className = 'icon';
    var tint = tintFor(url);
    icon.style.setProperty('--tint-top', tint.top);
    icon.style.setProperty('--tint-bottom', tint.bottom);

    var initial = document.createElement('span');
    initial.className = 'initial';
    initial.textContent = initialFor(url);

    var img = document.createElement('img');
    img.alt = '';
    img.decoding = 'async';

    icon.appendChild(initial);
    icon.appendChild(img);

    var name = document.createElement('span');
    name.className = 'name';
    name.textContent = nameFor(url);

    var minus = document.createElement('span');
    minus.className = 'minus';
    minus.setAttribute('aria-label', '删除收藏：' + nameFor(url));
    minus.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M5 12h14"/></svg>';
    minus.addEventListener('touchstart', function (e) {
      e.stopPropagation();
    }, { passive: true });
    minus.addEventListener('click', function (e) {
      e.preventDefault();
      e.stopPropagation();
      native('unfavorite', url);
      var idx = S.favorites.indexOf(normalize(url));
      if (idx >= 0) S.favorites.splice(idx, 1);
      renderAll();
      if (!S.favorites.length) exitEdit();
    });

    a.appendChild(icon);
    a.appendChild(name);
    a.appendChild(minus);

    bindTouchLongPress(a, normalize(url), kind);

    loadFavicon(img, host);
    return a;
  }

  /* --------------------------------------------------------- 编辑模式 -- */
  /*
   * 长按任意卡片进入编辑模式：所有卡片轻微抖动、左上角出现减号。
   * 此时可以拖动排序、点减号删除；点右上角「完成」退出。
   * 不再弹菜单 —— 少一层跳转，和手机桌面整理图标一个手感。
   */
  function setCardsHref(on) {
    var grid = document.getElementById('fav-grid');
    if (!grid) return;
    var as = grid.querySelectorAll('.site');
    for (var i = 0; i < as.length; i++) {
      if (on) {
        if (as[i].dataset.href) as[i].setAttribute('href', as[i].dataset.href);
      } else {
        // 编辑模式下把 href 整个摘掉：点击物理上不可能跳转，
        // 不用再靠 click 拦截（拦截会被 DOM 重排打断）
        as[i].dataset.href = as[i].getAttribute('href') || normalize(as[i].dataset.url || '');
        as[i].removeAttribute('href');
      }
    }
  }

  function enterEdit() {
    if (editMode) return;
    editMode = true;
    var grid = document.getElementById('fav-grid');
    if (grid) grid.classList.add('editing');
    setCardsHref(false);
    var bar = document.getElementById('edit-bar');
    if (bar) bar.hidden = false;
  }

  function exitEdit() {
    if (!editMode) return;
    editMode = false;
    var grid = document.getElementById('fav-grid');
    if (grid) grid.classList.remove('editing');
    setCardsHref(true);
    var bar = document.getElementById('edit-bar');
    if (bar) bar.hidden = true;
    renderAll();
  }
  /* ------------------------------------------------------ 触摸长按 -- */
  /*
   * 卡片手势：长按进入编辑并拿起 → 拖动实时换位（补偿网格偏移，跟手不跳）；
   * 已在编辑模式时：按住拖动立即排序，轻点卡片直接编辑名称/网址，点空白处或「完成」退出。
   */
  var TOUCH_LONG_MS = 420;
  var DRAG_THRESHOLD_PX = 10;

  function bindTouchLongPress(el, url, kind) {
    var timer = null;
    var lifted = false;
    var dragged = false;
    var startedInEdit = false;
    var sx = 0;
    var sy = 0;

    function clearTimer() {
      if (timer) { clearTimeout(timer); timer = null; }
    }

    function drop() {
      el.classList.remove('dragging');
      el.style.transform = '';
      el.style.zIndex = '';
    }

    function currentOrder() {
      // 折叠时 DOM 只包含前 12 个可见收藏；不能把它直接当成完整列表。
      // 只重排这些可见项，隐藏项继续占据原来的位置并完整保留下来。
      var visible = [];
      var counts = {};
      var nodes = el.parentNode ? el.parentNode.querySelectorAll('.site') : [];
      for (var i = 0; i < nodes.length; i++) {
        if (nodes[i].dataset.kind === 'fav' && nodes[i].dataset.url) {
          var url = normalize(nodes[i].dataset.url);
          if (!url) continue;
          visible.push(url);
          counts[url] = (counts[url] || 0) + 1;
        }
      }
      if (!visible.length) return S.favorites.slice();

      var out = [];
      var next = 0;
      var full = S.favorites.slice();
      for (var j = 0; j < full.length; j++) {
        var key = normalize(full[j]);
        if (counts[key] > 0) {
          out.push(visible[next++]);
          counts[key]--;
        } else {
          out.push(full[j]);
        }
      }
      // 状态若在拖拽期间被原生更新，也不要丢掉当前 DOM 中的收藏。
      while (next < visible.length) out.push(visible[next++]);
      return out;
    }

    el.addEventListener('touchstart', function (e) {
      if (e.touches && e.touches.length > 1) return;
      if (e.target && e.target.closest && e.target.closest('.minus')) return;
      var t = e.touches[0];
      sx = t.clientX;
      sy = t.clientY;
      dragged = false;
      clearTimer();

      // 已经在编辑模式：按下等待移动即拖，若未拖动则松手进入站点编辑
      if (editMode && kind === 'fav') {
        startedInEdit = true;
        lifted = true;
        return;
      }

      startedInEdit = false;
      lifted = false;
      timer = setTimeout(function () {
        timer = null;
        if (kind !== 'fav') return;
        enterEdit();
        lifted = true;
        el.classList.add('dragging');
        el.style.transform = 'scale(1.06)';
        try { if (navigator.vibrate) navigator.vibrate(15); } catch (err) { /* ignore */ }
      }, TOUCH_LONG_MS);
    }, { passive: true });

    el.addEventListener('touchmove', function (e) {
      if (!e.touches || !e.touches.length) return;
      var t = e.touches[0];
      var dx = t.clientX - sx;
      var dy = t.clientY - sy;

      if (!lifted) {
        if (Math.abs(dx) > DRAG_THRESHOLD_PX || Math.abs(dy) > DRAG_THRESHOLD_PX) {
          clearTimer();      // 手指移动 = 想滚动，不是长按
        }
        return;
      }

      if (!dragged) {
        if (Math.abs(dx) <= DRAG_THRESHOLD_PX && Math.abs(dy) <= DRAG_THRESHOLD_PX) return;
        dragged = true;
        el.classList.add('dragging');
      }

      // 已进入拖拽：.site.dragging 带 pointer-events:none，elementFromPoint 才能准确命到下方卡片
      e.preventDefault();
      el.style.transform = 'translate3d(' + (t.clientX - sx) + 'px,' + (t.clientY - sy) + 'px,0) scale(1.06)';
      el.style.zIndex = '20';

      var under = document.elementFromPoint(t.clientX, t.clientY);
      var over = under && under.closest ? under.closest('.site') : null;
      if (over && over !== el && over.parentNode === el.parentNode && over.dataset.kind === 'fav') {
        var r = over.getBoundingClientRect();
        var before = t.clientX < r.left + r.width / 2;
        var targetRef = before ? over : over.nextSibling;
        if (targetRef !== el && targetRef !== el.nextSibling) {
          // DOM 换位会改变 el 在网格中的基准坐标，同步补偿 sx/sy 防止卡片瞬间跳离手指
          var prevRect = el.getBoundingClientRect();
          el.parentNode.insertBefore(el, targetRef);
          var nextRect = el.getBoundingClientRect();
          sx += (nextRect.left - prevRect.left);
          sy += (nextRect.top - prevRect.top);
          el.style.transform = 'translate3d(' + (t.clientX - sx) + 'px,' + (t.clientY - sy) + 'px,0) scale(1.06)';
        }
      }
    }, { passive: false });

    el.addEventListener('touchend', function () {
      clearTimer();
      if (!lifted) return;
      lifted = false;

      if (dragged) {
        drop();
        var list = currentOrder();
        S.favorites = list;
        native('saveFavorites', JSON.stringify(list));
        dragged = false;
        firedClick = true;          // 吃掉这次 click，别顺手把站点打开
        renderAll();
      } else {
        drop();
        firedClick = true;
        // 已处于编辑模式时轻点卡片（未拖动）→ 直接编辑名称/网址
        if (startedInEdit && editMode && kind === 'fav') {
          native('editFavorite', url);
        }
      }
    }, { passive: true });

    el.addEventListener('touchcancel', function () {
      clearTimer();
      lifted = false;
      dragged = false;
      drop();
    }, { passive: true });
  }

  /* 触摸屏上没有方向键，上游那个「移动位置 + 方向键」的玩法用不了。
     改成点一次挪一位，立即生效并写回原生。 */
  function shiftFavorite(url, delta) {
    var list = S.favorites.slice();
    var i = list.indexOf(url);
    if (i < 0) return;
    var j = i + delta;
    if (j < 0 || j >= list.length) return;
    var tmp = list[i];
    list[i] = list[j];
    list[j] = tmp;
    S.favorites = list;
    native('saveFavorites', JSON.stringify(list));
    renderAll();
  }

  // Lucide paths; ISC/MIT notices in assets/licenses/lucide.txt.
  var SVG_MORE = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">'
    + '<path d="m6 9 6 6 6-6"></path></svg>';
  var SVG_LESS = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">'
    + '<path d="m18 15-6-6-6 6"></path></svg>';
  var SVG_PLUS = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">'
    + '<path d="M5 12h14"></path><path d="M12 5v14"></path></svg>';

  function makeAddButton() {
    var b = document.createElement('button');
    b.type = 'button';
    b.className = 'site add-site';
    b.dataset.add = '1';
    b.setAttribute('aria-label', '添加网站');

    var icon = document.createElement('span');
    icon.className = 'icon plain';
    icon.innerHTML = SVG_PLUS;

    var name = document.createElement('span');
    name.className = 'name';
    name.textContent = '添加网站';

    b.appendChild(icon);
    b.appendChild(name);

    b.addEventListener('click', function (e) {
      e.preventDefault();
      if (editMode) exitEdit();
      if (window.kbHost && typeof window.kbHost.addFavorite === 'function') {
        try { window.kbHost.addFavorite(); } catch (err) { /* ignore */ }
      }
    });
    return b;
  }

  function makeMoreButton(expanded) {
    var b = document.createElement('button');
    b.type = 'button';
    b.className = 'site';
    b.dataset.more = '1';

    var icon = document.createElement('span');
    icon.className = 'icon plain';
    icon.innerHTML = expanded ? SVG_LESS : SVG_MORE;

    var name = document.createElement('span');
    name.className = 'name';
    name.textContent = expanded ? '收起' : '更多';

    b.appendChild(icon);
    b.appendChild(name);

    b.addEventListener('click', function (e) {
      e.preventDefault();
      S.expanded = !S.expanded;
      renderFavorites();
      // 折叠/展开会挪动后面的元素，把选中框重新画一下
      try { if (window.__kb && window.__kb.refresh) window.__kb.refresh(); } catch (err) { /* ignore */ }
    });
    return b;
  }

  /* -------------------------------------------------------------- 渲染 -- */

  function renderFavorites() {
    var cols = S.layout.cols;
    var list = S.favorites;

    favGrid.textContent = '';
    favEmpty.hidden = list.length > 0;
    if (!list.length) {
      favGrid.appendChild(makeAddButton());
      return;
    }

    // 两行（14 格）刚好放 13 个常用站 + 1 个「添加网站」；
    // 超过 13 个时折叠：首屏固定留出「添加网站」+「更多」，保证随时一键添加
    var maxTwoRows = cols * 2;
    var needMore = list.length > maxTwoRows - 1;
    var shown = (!needMore || S.expanded)
      ? list
      : list.slice(0, Math.max(1, maxTwoRows - 2));

    for (var i = 0; i < shown.length; i++) {
      var card = makeCard(shown[i], 'fav');
      if (i === S.moving) card.classList.add('moving');
      favGrid.appendChild(card);
    }
    if (list.length < 60) {
      favGrid.appendChild(makeAddButton());
    }
    if (needMore) favGrid.appendChild(makeMoreButton(S.expanded));
    if (editMode) setCardsHref(false);
  }

  function renderRecent() {
    // 首页不再放「最近」——历史记录有自己的整页，这里只在老 DOM 还在时才画
    if (!recentGrid) return;
    var cols = S.layout.cols;
    recentGrid.textContent = '';
    if (recentEmpty) recentEmpty.hidden = S.recent.length > 0;
    if (!S.recent.length) return;

    // 最多只显示一排
    var shown = S.recent.slice(0, cols);
    for (var i = 0; i < shown.length; i++) {
      recentGrid.appendChild(makeCard(shown[i], 'recent'));
    }
  }

  function renderEngines() {
    enginesBox.textContent = '';
    for (var i = 0; i < ENGINES.length; i++) {
      (function (engine) {
        var b = document.createElement('button');
        b.type = 'button';
        b.className = 'engine' + (engine.id === S.engine ? ' on' : '');
        b.dataset.engine = engine.id;
        b.textContent = engine.name;
        b.addEventListener('click', function (e) {
          e.preventDefault();
          S.engine = engine.id;
          renderEngines();
          native('setEngine', engine.id);
          try { input.focus(); } catch (err) { /* ignore */ }
        });
        enginesBox.appendChild(b);
      })(ENGINES[i]);
    }
  }

  function renderAll() {
    renderFavorites();
    renderEngines();
  }

  /* ---------------------------------------------------------- 长按菜单 -- */

  function addAction(label, danger, fn) {
    var b = document.createElement('button');
    b.type = 'button';
    b.className = 'act' + (danger ? ' danger' : '');
    b.textContent = label;
    b.addEventListener('click', function (e) {
      e.preventDefault();
      fn();
    });
    sheetActions.appendChild(b);
  }

  function openMenu(url, kind) {
    sheetTitle.textContent = normalize(url);
    sheetSite.textContent = nameFor(url);
    sheetActions.textContent = '';

    if (kind === 'recent') {
      if (isFavorite(url)) {
        addAction('取消收藏', false, function () {
          native('unfavorite', url);
          closeMenu();
        });
      } else {
        addAction('收藏这个网站', false, function () {
          native('favorite', url);
          closeMenu();
        });
      }
      addAction('从「最近打开」中删除', true, function () {
        native('forget', url);
        closeMenu();
      });
    } else {
      addAction('编辑', false, function () {
        closeMenu();
        native('editFavorite', url);
      });
      addAction('删除', true, function () {
        native('unfavorite', url);
        closeMenu();
      });
    }

    sheet.hidden = false;

    // 清掉原来的选中框：菜单一盖上，方向键就该在菜单里走
    try { if (window.__kb && window.__kb.clearSelection) window.__kb.clearSelection(); } catch (e) { /* ignore */ }
  }

  function closeMenu() {
    if (sheet.hidden) return false;
    sheet.hidden = true;
    sheetActions.textContent = '';
    try { if (window.__kb && window.__kb.refresh) window.__kb.refresh(); } catch (e) { /* ignore */ }
    return true;
  }

  function menuOpen() {
    return !sheet.hidden;
  }

  /* -------------------------------------------------------- 移动收藏 -- */
  /*
   * 长按收藏项 →「移动位置」→ 进入移动模式：
   *   ← ↑        往前挪一位
   *   → ↓        往后挪一位
   *   确定 / 返回  结束（顺序即时生效，结束时写回原生）
   *
   * 方向键本来归空间导航（换选中项），所以这里靠桥接层派发的 kb-key 事件
   * 把它接过来。只有首屏在移动模式下会接，别的页面完全不受影响。
   */

  var HINT_IDLE = '长按确定键：收藏 / 删除';
  var HINT_MOVING = '方向键挪动位置 · 确定键完成';

  function movingNow() {
    return S.moving >= 0;
  }

  function startMove(url) {
    var i = S.favorites.indexOf(normalize(url));
    if (i < 0) return false;
    S.moving = i;
    S.expanded = true;          // 展开全部：否则挪到看不见的位置人就懵了
    renderFavorites();
    if (hintEl) hintEl.textContent = HINT_MOVING;
    return true;
  }

  function endMove() {
    if (S.moving < 0) return false;
    S.moving = -1;
    renderFavorites();
    if (hintEl) hintEl.textContent = HINT_IDLE;
    native('saveFavorites', JSON.stringify(S.favorites));
    return true;
  }

  /** ← ↑ 往前挪一位，→ ↓ 往后挪一位；到头了就不动 */
  function moveFavorite(action) {
    var list = S.favorites;
    var i = S.moving;
    if (i < 0) return false;
    var j = (action === 'left' || action === 'up') ? i - 1 : i + 1;
    if (j < 0 || j >= list.length) return true;     // 按键算处理过了，只是没得挪
    var tmp = list[i];
    list[i] = list[j];
    list[j] = tmp;
    S.moving = j;
    renderFavorites();
    reselect(list[j]);
    return true;
  }

  /** 重排之后 DOM 是新的一批元素，把导航脚本的选中框挪到同一张卡上 */
  function reselect(url) {
    try {
      var target = normalize(url);
      var cards = favGrid.querySelectorAll('.site');
      var el = null;
      for (var k = 0; k < cards.length; k++) {
        if (cards[k].dataset.url === target) { el = cards[k]; break; }
      }
      if (!el || !window.__kb || typeof window.__kb.selectAt !== 'function') return;
      var list = window.__kb.refresh();
      for (var n = 0; n < list.length; n++) {
        if (list[n].el === el) { window.__kb.selectAt(n); return; }
      }
    } catch (e) { /* ignore */ }
  }

  // 方向键 / 确定键：移动模式下由首屏接管，不再交给空间导航
  document.addEventListener('kb-key', function (e) {
    if (!movingNow()) return;
    var action = e.detail && e.detail.action;
    if (action === 'ok') {
      e.preventDefault();
      endMove();
      return;
    }
    if (action === 'left' || action === 'right' || action === 'up' || action === 'down') {
      e.preventDefault();
      moveFavorite(action);
    }
  }, true);

  // 长按确定键：原生识别长按，脚本在选中项上派发这个事件
  document.addEventListener('kb-longpress', function (e) {
    if (menuOpen() || movingNow()) return;      // 移动中长按没有意义，忽略
    var card = e.target && e.target.closest ? e.target.closest('.site') : null;
    if (!card || !card.dataset.url) return;
    e.preventDefault();
    openMenu(card.dataset.url, card.dataset.kind || 'recent');
  }, true);

  // 返回键：编辑/移动中就结束，菜单开着就关菜单，别让它一路退到关标签页
  document.addEventListener('kb-back', function (e) {
    if (editMode) {
      e.preventDefault();
      exitEdit();
      return;
    }
    if (movingNow()) {
      e.preventDefault();
      endMove();                                // 位置已经生效，不回滚
      return;
    }
    if (!menuOpen()) return;
    e.preventDefault();
    closeMenu();
  }, true);

  sheetMask.addEventListener('click', function () { closeMenu(); });

  /* ------------------------------------------------------------ 搜索 -- */

  function doSearch() {
    var text = input.value.trim();
    if (!text) return;

    var direct = asUrl(text);
    if (direct) {
      openUrl(direct);
    } else {
      var engine = engineById(S.engine);
      openUrl(engine.prefix + encodeURIComponent(text));
    }

    input.value = '';
    try { input.blur(); } catch (e) { /* ignore */ }
  }

  form.addEventListener('submit', function (e) {
    e.preventDefault();
    doSearch();
  });

  input.addEventListener('keydown', function (e) {
    // 输入框里回车就搜（和提交表单是同一条路）
    if (e.key === 'Enter') {
      e.preventDefault();
      doSearch();
    }
  });

  /* -------------------------------------------------------- 原生推数据 -- */

  window.tvHome = {
    /**
     * @param {string|object} payload
     *   {
     *     favorites: ["https://...", ...],
     *     recent:    ["https://...", ...],
     *     engine:    "baidu" | "bing" | "sogou" | "google"
     *   }
     */
    setData: function (payload) {
      var d = payload;
      try {
        if (typeof payload === 'string') d = JSON.parse(payload);
      } catch (e) {
        return { ok: false, error: 'payload 不是合法 JSON' };
      }
      if (!d || typeof d !== 'object') return { ok: false, error: 'payload 不是对象' };

      if (Object.prototype.toString.call(d.favorites) === '[object Array]') {
        S.favorites = d.favorites.map(normalize).filter(Boolean);
      }
      if (Object.prototype.toString.call(d.recent) === '[object Array]') {
        S.recent = d.recent.map(normalize).filter(Boolean);
      }
      if (typeof d.engine === 'string' && d.engine) S.engine = d.engine;
      if (d.titles && typeof d.titles === 'object') {
        S.titles = {};
        for (var tk in d.titles) {
          if (Object.prototype.hasOwnProperty.call(d.titles, tk)) {
            S.titles[normalize(tk)] = d.titles[tk];
          }
        }
      }

      renderAll();
      return { ok: true, favorites: S.favorites.length, recent: S.recent.length };
    },

    /** 一排能放几个（测试用） */
    layout: function () {
      return { cell: S.layout.cell, gap: S.layout.gap, cols: S.layout.cols };
    },

    state: function () {
      return {
        favorites: S.favorites.slice(),
        recent: S.recent.slice(),
        engine: S.engine,
        expanded: S.expanded,
        cols: S.layout.cols,
      };
    },
  };

  /* -------------------------------------------------------------- 启动 -- */

  function onResize() {
    var before = S.layout.cols;
    applyLayout();
    if (S.layout.cols !== before) renderAll();
  }

  window.addEventListener('resize', onResize);

  var doneBtn = document.getElementById('edit-done');
  if (doneBtn) doneBtn.addEventListener('click', exitEdit);

  // 编辑模式下点空白处也能退出，不必每次伸手到顶部点「完成」
  document.addEventListener('click', function (e) {
    if (!editMode) return;
    if (e.target && e.target.closest && (e.target.closest('.site') || e.target.closest('#edit-bar'))) return;
    exitEdit();
  });

  applyLayout();
  renderAll();
})();
