/* ══════════════════════════════════════════════════════════════
   BYD 控车 · 界面逻辑
   车况数据由本机直连比亚迪云取回（无自有服务器）；蓝牙控车走车机链路。
   不依赖任何第三方 App 的接口、回调或 SDK。
   ══════════════════════════════════════════════════════════════ */
(function () {
  'use strict';

  var B = window.AndroidBridge || null;
  var $ = function (id) { return document.getElementById(id); };
  var $$ = function (sel, root) { return Array.prototype.slice.call((root || document).querySelectorAll(sel)); };

  function call(name) {
    if (!B || typeof B[name] !== 'function') return null;
    try { return B[name].apply(B, Array.prototype.slice.call(arguments, 1)); }
    catch (e) { return null; }
  }
  function json(s, fb) { try { return JSON.parse(s || ''); } catch (e) { return fb; } }

  /* ─────────── 一键复制（3.20.68） ───────────
     ★★★ 用户 2026-10-30：「好多人反馈说你添加那个抖音ID他找不到。点击一下复制」
     任何带 `data-copy="要复制的文本"` 的元素，点一下就把文本抄进剪贴板。

     ⚠ 走原生 `copyText`，**不用** `navigator.clipboard` —— assets 页面是 file:// 来源，
       不是 secure context，WebView 里大概率 reject 且没有任何提示，用户只会觉得点了没反应。

     ⚠ 必须 capture + stopPropagation：弹层里那个 <b> 在段落中间、关于行在 kv 行里，
       冒泡上去可能被其他点击处理顺手吃掉（当成整行点击）。 */
  function copyText(txt) {
    if (!txt) return;
    var r = {};
    try { r = json(call('copyText', txt), {}) || {}; } catch (e) { r = {}; }
    try { haptic('light'); } catch (e) {}
    if (r && r.ok) toast(r.msg || ('已复制：' + txt), 'ok');
    else toast((r && r.msg) || '复制失败', 'warn');
  }
  /* ─────────── 抖音名片弹层（3.20.68） ───────────
     ★★★ 用户 2026-10-30：「把这张图片美化一下。点击作者的抖音ID之后，复制的同时弹出这个图片。」
     ⇒ 带 `data-copy-pic="1"` 的复制点，复制完顺手把这名片图弹出来。
     为什么只给抖音号这一处：复制车牌/日志的地方弹图是噪音，只有「想关注作者」这个动作需要图。 */
  function openDyCard() {
    var s = $('sheetDouyin');
    if (s) s.hidden = false;
  }

  function initDyCard() {
    var s = $('sheetDouyin');
    if (!s) return;
    // 点遮罩空白处关闭（点卡片本体不关）
    s.addEventListener('click', function (e) { if (e.target === s) s.hidden = true; });
    var c = $('dyClose');
    if (c) c.addEventListener('click', function () { s.hidden = true; });
    var v = $('dySave');
    if (v) v.addEventListener('click', function () {
      try { haptic('light'); } catch (e) {}
      var r = {};
      try { r = json(call('saveAssetImage', 'douyin-card.webp'), {}) || {}; } catch (e) { r = {}; }
      toast(r.msg || (r.ok ? '已保存到相册' : '保存失败'), r.ok ? 'ok' : 'warn');
    });
  }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', initDyCard);
  else initDyCard();

  document.addEventListener('click', function (e) {
    var t = e.target;
    var el = (t && t.closest) ? t.closest('[data-copy]') : null;
    if (!el) return;
    e.preventDefault();
    e.stopPropagation();
    copyText(el.getAttribute('data-copy') || '');
    if (el.getAttribute('data-copy-pic') === '1') openDyCard();
  }, true);

  /* ─────────── 小工具 ─────────── */
  /* ★★★ 3.14.158（用户：「车牌号双击界面所有关于车牌号隐藏」）：
     双击主界面那颗「车牌」小标签 = 显示 / 隐藏**界面上所有车牌号**（隐私遮挡，
     给别人看手机或截图时用）。状态存 localStorage（与主题同一套持久化方式），
     重启 App 仍生效；再双击一次就恢复。
     ⚠ 隐的是**显示层**，不是数据层 —— 车况照常刷新，只是车牌位置打成掩码。 */
  var PLATE_HIDE_KEY = 'qinl_plate_hidden';
  var PLATE_MASK = '••••••';
  var plateHidden = false;
  try { plateHidden = (localStorage.getItem(PLATE_HIDE_KEY) === '1'); } catch (e) {}
  /* 最近一次读到的车牌原文 —— 原生回执里拼好的字符串靠它再做一次替换 */
  var knownPlate = '';
  /* 把一段文本里出现的车牌换成掩码（仅隐藏态、且车牌已知时才换） */
  function maskPlate(text) {
    if (!plateHidden || !text || !knownPlate) return text;
    return String(text).split(knownPlate).join(PLATE_MASK);
  }

  var toastTimer = null;
  function toast(msg, kind) {
    var t = $('toast');
    t.textContent = maskPlate(msg);
    t.className = 'toast show' + (kind ? ' ' + kind : '');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { t.className = 'toast'; }, 2600);
  }
  function fmtNum(v, d) {
    if (v === null || v === undefined || v === '' || isNaN(v)) return '--';
    var n = Number(v);
    return d === undefined ? String(Math.round(n)) : n.toFixed(d);
  }
  /* ★ 3.15.54（用户 2026-10-11「改成 时 分，不然太长，第一个卡片会把空调状态折叠」）：
     首页那条充电时长用**短格式** —— <1 小时只给分钟；≥1 小时给「X 时 Y 分」；整点省略分。
     （原「X 小时 Y 分钟」太长，右侧不换行会把左边的空调数据挤到折行。） */
  function fmtDur(min) {
    var m = Math.round(Number(min));
    if (!isFinite(m) || m <= 0) return '';
    if (m < 60) return m + ' 分';
    var h = Math.floor(m / 60), r = m % 60;
    return r > 0 ? (h + ' 时 ' + r + ' 分') : (h + ' 时');
  }
  /* ★★★ 3.15.61（用户 2026-10-11「以后发布历史更新公告里面。添加进去。累计添加：
     最上面是最新的。最下面是最旧的。记住」）：
     更新日志 = **累计版本历史**（离线可查、不依赖网络）。数组顺序即渲染顺序：**新 → 旧**。
     ⚠ 发版流程（每次必做）：把新版本号那一条插到**数组最前面**（头部），旧的依次往下，其余不动。
        例如发 3.15.62 时，在最前面插入 { v: '3.15.62', items: [ ... ] }。
     另外：更新公告只在**发现比本机新的版本**时提示一次，装好之后就不再弹
     （原生侧 UpdateChecker 记「本版已提示」），用户想回顾就来这张卡看。 */
  /* ★★★ 3.15.90（用户 2026-10-13「取消历史版本下载卡片，改成每条更新日志下面附带下载，
     让觉得老版本好用的用户能自由下载」）：
     历史版本下载能力从独立卡片**并入更新日志列表** —— 每个「服务器上有安装包」的版本，
     日志条下面自动露出「⬇ 下载」按钮（当前正在用的版本不显示，没包的版本也不显示）。
     APK_VERS = 服务器 /path/to/your/apk/dir/ 下真实存在的 qinl-car 安装包版本。
     新增历史安装包时：上传到服务器 + 在这里加一行即可，无需改渲染逻辑。 */
  var APK_BASE = 'http://YOUR_SERVER_IP/YOUR_PATH_TOKEN/apk/qinl-car-pub-VER-release.apk';
  var APK_VERS = {
    '3.14.184': 1,
    '3.15.63': 1, '3.15.64': 1, '3.15.65': 1, '3.15.66': 1, '3.15.67': 1,
    '3.15.68': 1, '3.15.69': 1, '3.15.71': 1, '3.15.72': 1, '3.15.73': 1,
    '3.15.83': 1, '3.15.88': 1, '3.15.89': 1, '3.15.90': 1,
    '3.16.14': 1, '3.16.15': 1,
    '3.16.27': 1, '3.16.31': 1, '3.16.42': 1, '3.16.43': 1, '3.16.50': 1, '3.16.51': 1, '3.16.52': 1, '3.16.53': 1, '3.16.54': 1, '3.16.55': 1,
    '3.16.88': 1, '3.16.89': 1, '3.16.90': 1, '3.16.91': 1, '3.16.92': 1,
    '3.20.12': 1, '3.20.25': 1, '3.20.30': 1, '3.20.36': 1, '3.20.37': 1, '3.20.38': 1, '3.20.41': 1,
    '3.20.43': 1, '3.20.44': 1, '3.20.68': 1, '3.20.71': 1, '3.20.72': 1,
    '3.20.73': 1, '3.20.74': 1, '3.20.75': 1, '3.20.76': 1, '3.20.77': 1, '3.20.78': 1,
    '3.21.29': 1, '3.21.30': 1, '3.21.31': 1, '3.21.32': 1, '3.21.33': 1, '3.21.34': 1, '3.21.35': 1,
    '3.21.36': 1
  };
  /* ★★★ 3.21.37（用户 2026-11-06）：「更新日志不内置固定死，每次打开 APP 拉一下。
     如果服务器不可用，就显示『服务器故障，暂时不可用』」。

     ⇒ 原来这里有 1000 多行硬编码的版本历史（APP_CHANGELOG），已整段删除，
       改由原生从 http://<服务器>/changelog 取（见 DocsStore.kt），前端只负责渲染。
       好处：发版之后发现文案写错/漏写，改服务器上的 changelog.json 即可，不用重编 App。
       ⚠ 别在这里再往回加一份「兜底数据」—— 那正是这次要去掉的「固定死」。
       服务器连不上时，界面按 docs().changelog.state 显示「服务器故障，暂时不可用」，
       而不是拿一份旧数据假装成功。 */
  /* ★ 3.14.171：车型名净化（与原生 BydLocal.cleanModelName **同规则**，这里是显示层兜底）。
     用户 2026-10-07 截图：车名显示成「秦L (HA3HL HA3HK HA3HU)」—— 云端「车辆列表」对部分车
     把**生产型号代码**塞进了 modelName。规则（只做减法）：删掉「括号内无中文且含空格」的括号段
     （型号代码的形态）；含中文的（如「（冠军版）」）和单段的（如「（120KM）」）一律保留。
     为什么要在前端也做一遍：车辆信息在原生侧缓存 1 小时、车况还有 `stale` 缓存态，
     升级后首屏可能先拿到旧的脏值 ⇒ 显示层再兜一层，保证一眼就是干净的。 */
  function cleanModel(s) {
    if (!s) return '';
    return String(s).replace(/[（(]\s*([^)）]*?)\s*[)）]/g, function (m, inner) {
      var hasCjk = /[\u4e00-\u9fff\u3400-\u4dbf]/.test(inner);
      var hasLower = /[a-z]/.test(inner);
      var hasDigit = /[0-9]/.test(inner);
      var hasSep = inner.indexOf(' ') >= 0 || inner.indexOf('_') >= 0;
      var allUpper = !hasDigit && inner.length >= 4 && /^[A-Z]+$/.test(inner);
      return (!hasCjk && !hasLower && (hasSep || allUpper)) ? ' ' : m;
    }).replace(/\s+/g, ' ').trim();
  }
  /* ★★★ 3.14.24 修（用户报「为什么时间是 1970-01-22」）★★★
     秒 / 毫秒时间戳的判据，原来用的是**字符串长度**：
         var ms = Number(ts) * (String(ts).length <= 10 ? 1000 : 1);
     这个判据碰到**带小数点的浮点时间戳**就废了 ——
     服务器 car_hub 的 now() = time.time() 返回 float，序列化成 1790445662.0685594，
     String 之后 **18 个字符 > 10** → 被判成"毫秒" → 不乘 1000 →
     new Date(1790445662) = 1970-01-21 17:20 UTC = **1970-01-22 01:20 北京时间**。
     （老的 ts 是比亚迪云给的 10 位整数，恰好躲过了这个判据，
       所以这个潜在雷一直没爆，直到我加了浮点的 fetch_ts 才踩出来。）

     ⇒ 改成按**数值量级**判断，与字符串形态完全解耦：
       现在的秒级时间戳 ≈ 1.79e9，毫秒级 ≈ 1.79e12；
       分界取 1e11 —— 秒级要 5138 年才够得着，毫秒级在 1973 年就超过，两边都不会误伤。
       同时容错字符串数字（"1790445662.07" 也能正确解析）。 */
  var SEC_MS_CUTOFF = 1e11;   // < 1e11 视为「秒」，否则视为「毫秒」
  function toMs(ts) {
    if (ts === null || ts === undefined || ts === '') return NaN;
    var n = Number(ts);
    if (!isFinite(n) || n <= 0) return NaN;
    return n < SEC_MS_CUTOFF ? n * 1000 : n;
  }
  function fmtTime(ts) {
    if (!ts) return '--';
    var d = new Date(toMs(ts));
    if (isNaN(d.getTime())) return '--';
    var p = function (n) { return n < 10 ? '0' + n : '' + n; };
    return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate())
      + ' ' + p(d.getHours()) + ':' + p(d.getMinutes());
  }
  /* ★ 3.14.23：到秒的时间。顶栏「刷新于 …」用它 —— 精确到秒才看得出每次刷新都真的动了。
     ★ 3.14.24：不能再自己算一遍 ms（原实现复制了上面那个坏判据，等于这个坑存了两份）。 */
  function fmtTimeSec(ts) {
    var s = fmtTime(ts);
    if (s === '--') return '--';
    var d = new Date(toMs(ts));
    var p = function (n) { return n < 10 ? '0' + n : '' + n; };
    return s + ':' + p(d.getSeconds());
  }
  function busy(btn, on) { if (btn) btn.classList.toggle('busy', !!on); }

  /* ═══ ★★★ 3.20.99（用户 2026-11-04）：说明角标 + 蓝牙页横向标签 ═══

     【角标·只作用于蓝牙页】用户：「只改动蓝牙界面的 按钮或者自定义输入框角标描述
     其他界面的取消改动」。
     · 只收集 #page-ble 里的 .hint；带 data-keep 的跳过（那些是 JS 实时写文字的状态行：
       锁车链回显、自启步骤、拉门上电提示…）。
     · 角标插在**所属那一行的标签后面**（.kv-k / .sec-inline / .tune-line 尾部），行内，
       绝不另起一行 —— 上一版另起一行，就是用户说的「曲率判定这种角标跑到下一行了」。
     · 说明文字本身 display:none，不再参与排版；点角标弹 .qtip 浮层（position:fixed，
       独立节点），不占文档流，不会挤动或撑开任何已有元素。
     · 找不到可靠挂载点就**不转换**，宁可让说明照旧显示，也不乱插一个角标。 */
  var _qTipEl = null, _qOpenMark = null;
  function qTipNode() {
    if (!_qTipEl) {
      _qTipEl = document.createElement('div');
      _qTipEl.className = 'qtip';
      document.body.appendChild(_qTipEl);
    }
    return _qTipEl;
  }
  function hideQtip() {
    if (!_qOpenMark) return;                       // ★ 没有打开的浮层：直接走，不查 DOM
    try { _qOpenMark.classList.remove('on'); } catch (e) {}
    if (_qTipEl) _qTipEl.classList.remove('on');
    _qOpenMark = null;
  }
  function showQtip(q, text) {
    if (!text) return;
    var t = qTipNode();
    t.textContent = text;
    t.style.left = '0px'; t.style.top = '0px';
    t.classList.add('on');                       // 先显示才量得到宽高
    var r = q.getBoundingClientRect();
    var w = t.offsetWidth, hh = t.offsetHeight;
    var vw = window.innerWidth, vh = window.innerHeight;
    var left = Math.round(r.left + r.width / 2 - w / 2);
    left = Math.max(8, Math.min(left, vw - w - 8));
    var top = Math.round(r.bottom + 8);
    if (top + hh > vh - 8) top = Math.round(r.top - hh - 8);   // 下面放不下就翻到上方
    if (top < 8) top = 8;
    hideQtip();                                   // 先清掉其它角标高亮
    t.style.left = left + 'px';
    t.style.top = top + 'px';
    t.classList.add('on');
    q.classList.add('on');
    _qOpenMark = q;
  }

  /* 找「这一行的根元素」+ 问号插在哪。返回 null = 这一处不转换。
     ★★★ 3.21.46（用户 2026-11-06）：「那个角标问号 很乱 没有对齐 一个按钮和一个按钮的
     没有对齐…现在每个按钮的那个角标不在同一条竖线上 界面看起来很杂乱」。
     病根：旧实现把问号插在**标签后面**，而 .kv / .switch-row 是 `justify-content:space-between`
     ⇒ 标签长短不同，问号就落在不同 x 上；开关行更明显（三项均分，问号飘在标签和开关中间）。
     现在：问号一律钉在行内**定宽元素旁边**（有开关 ⇒ 开关正左边；没开关 ⇒ 行尾），
     再由 CSS 的 .qrow 让标签吃满余量 ⇒ 整页问号落在同一条竖线上。 */
  function qRowOf(el) {
    if (!el || !el.closest) return null;
    return el.closest('.kv') || el.closest('.switch-row') ||
           el.closest('.tune-line') || el.closest('.opt-row');
  }
  function qMountFor(h) {
    var prev = h.previousElementSibling;
    while (prev && getComputedStyle(prev).display === 'none') prev = prev.previousElementSibling;
    if (!prev) return null;
    var row = qRowOf(prev);
    if (row) {
      /* 一律挂到**行尾**。曾试过"插在开关左边"（开关本身定宽，问号也能成一列），
         但那样开关行的问号在 294、键值行在 360 —— 两类行之间差 66px 仍然刺眼。
         统一贴右端点，整页才真的是同一条竖线；开关跟着左移一个问号位，行行一致。 */
      return { row: row, before: null };
    }
    if (prev.classList.contains('kv-k') || prev.classList.contains('kv-v') ||
        prev.classList.contains('tune-line') || prev.classList.contains('opt-row') ||
        prev.classList.contains('sec-inline')) {
      return { row: prev.parentNode, before: null };
    }
    return null;
  }
  function applyQmarks(root) {
    /* ★★★ 3.21.78（用户 2026-11-09「描述没有做成角标」）：角标化范围从蓝牙页
       扩到「后台停采」页 —— 3.21.75 新搬过去的「车机蓝牙」卡描述落在这页，
       不扩的话那页的长描述永远常显，跟蓝牙页观感不一致。 */
    var pages = ['page-ble'];
    for (var pi = 0; pi < pages.length; pi++) {
      var page = document.getElementById(pages[pi]);
      if (!page) continue;
      applyQmarksIn(page);
    }
  }
  function applyQmarksIn(page) {
    var list = page.querySelectorAll('.hint:not([data-keep]):not([data-qdone])');
    for (var i = 0; i < list.length; i++) {
      var h = list[i];
      if (h.closest && h.closest('[data-keep-tree]')) continue;
      var m = qMountFor(h);
      if (!m || !m.row) continue;                    // 挂不干净就别动，说明照旧显示
      var txt = (h.textContent || '').replace(/\s+/g, ' ').trim();
      if (!txt) continue;
      h.setAttribute('data-qdone', '1');
      var q = document.createElement('span');
      q.className = 'qmark';
      q.textContent = '?';
      q._tip = txt;
      q.setAttribute('role', 'button');
      q.setAttribute('aria-label', '查看说明');
      // 标记这一行已被改造：CSS 的 .qrow 规则只作用于它，别的 .kv 一个字都不动
      try { m.row.classList.add('qrow'); } catch (e) {}
      if (m.before) m.row.insertBefore(q, m.before);
      else m.row.appendChild(q);
      h.style.display = 'none';
    }
  }
  /* 点角标：弹浮层；点别处 / 滚动页面都收起。 */
  document.addEventListener('click', function (e) {
    var q = (e.target && e.target.closest) ? e.target.closest('.qmark') : null;
    if (!q) { hideQtip(); return; }
    e.stopPropagation();
    var txt = q._tip;
    if (!txt && q._tipFn) { try { txt = q._tipFn(); } catch (e1) { txt = ''; } }  // 按当前状态现取
    if (!txt) {                                   // 参数行模板生成的角标：文字在同行的 .tune-tip 里
      var row = q.closest ? q.closest('.tune-row') : null;
      var tip = row ? row.querySelector('.tune-tip') : null;
      if (tip) txt = (tip.textContent || '').replace(/\s+/g, ' ').trim();
    }
    if (!txt) return;
    if (q.classList.contains('on')) { hideQtip(); return; }
    showQtip(q, txt);
  });
  window.addEventListener('scroll', hideQtip, true);

  /* ★ 3.20.99（用户 2026-11-04）：「示波器界面 连接状态这里 有时候会显示连接 待命中 守护未开
     这个在这种状态后面都加一个角标 点开角标 悬浮一个提示显示每个状态所代表的含义」。
     文案与 renderScope 的四种取值一一对应（已直连 / 待命 / 未连接 / 守护未开），
     只解释、不改判定 —— 状态仍由原生 link 字段决定。 */
  /* ★ 3.21.01（用户 2026-11-04）：「示波器连接状态 什么状态显示什么样的提示 别点个问号
     显示一大堆… 只显示当前状态」。
     ⇒ 不再写死四段话，点开时读 #scopeConn 的当前文字，只回一条。 */
  (function initConnTip() {
    var q = $('qConn');
    if (!q) return;
    q._tipFn = function () {
      var el = $('scopeConn');
      var t = el ? String(el.textContent || '').trim() : '';
      /* ★ 3.21.78：带「· 抑制中」后缀时优先解释抑制（否则会被「已直连」那条先拦住）。 */
      if (t.indexOf('抑制中') >= 0) return '媒体抑制正在生效：手机还连着车机的音频（媒体 A2DP 或通话 HFP），已选中的「解锁 / 上锁」方向的自动控车此刻会被拦住。断开音频立即恢复。';
      if (t.indexOf('已直连') >= 0) return '链路已认证，解锁 / 锁车可直接走蓝牙，不用等云端。';
      if (t.indexOf('待命') >= 0) return '蓝牙钥匙已连上，但认证还没走完，正在自动重试；此时控车可能要转云端。';
      /* ★★★ 3.21.40（用户 2026-11-06）：「车机和车钥匙是两个，车钥匙永远不会休眠」。
         原来这里写「超出范围或车机休眠」—— 把两个设备混成一个了。会休眠的是车机
         （管车况上报和音乐蓝牙的那套），蓝牙钥匙独立供电、一直在广播，永远不会睡。 */
      if (t.indexOf('未连接') >= 0) return '后台守护在跑，但搜不到蓝牙钥匙。钥匙一直在广播、不会休眠，通常是离得太远，走近会自动再连。';
      if (t.indexOf('守护未开') >= 0) return '后台守护服务没启动，走近解锁和离开锁车都不会自动触发。去查「后台采集」开关与系统省电限制。';
      return '正在读取连接状态…';
    };
  })();

  (function initBleTabs() {
    var bar = $('bleTabs');
    if (!bar) return;
    var KEY = 'qinl_ble_tab';
    /* ★ 3.20.99：示波器常驻，不参与切换 —— 只有下面这四张"设置类"卡片跟着标签走。 */
    var cards = {
      tune: $('bleTabTune'), near: $('bleTabNear'),
      far: $('bleTabFar'), misc: $('bleTabMisc')
    };
    function show(name) {
      if (!cards[name]) name = 'tune';
      for (var k in cards) {
        if (cards[k]) cards[k].style.display = (k === name) ? '' : 'none';
      }
      var bs = bar.querySelectorAll('.ble-tab');
      for (var i = 0; i < bs.length; i++) {
        bs[i].classList.toggle('on', bs[i].getAttribute('data-tab') === name);
      }
      /* ★ 3.21.79：抑制标签平铺了原 bgstop 子页的五张卡（WiFi/定时/充电/车机蓝牙/现在），
         切进来就拉一次场景数据 —— 不再依赖"先点过打开设置"那条旧链路。 */
      if (name === 'misc') { try { bgLoad(); } catch (e) {} }
      try { localStorage.setItem(KEY, name); } catch (e) {}
    }
    bar.addEventListener('click', function (e) {
      var b = (e.target && e.target.closest) ? e.target.closest('.ble-tab') : null;
      if (!b) return;
      show(b.getAttribute('data-tab') || 'tune');
      try { haptic('light'); } catch (e2) {}
    });
    var last = null;
    try { last = localStorage.getItem(KEY); } catch (e) {}
    show(cards[last] ? last : 'tune');
  })();

  /* 静态 DOM 一次性角标化（动态渲染区各自在渲染后自行调 applyQmarks / 模板自带）。 */
  try { applyQmarks(document); } catch (e) {}

  /* ★ 3.14.23 修：showPage() 里三处 `warn('loadBle', e)` 引用的 warn **根本没定义**，
     而整个文件跑在 'use strict' 下 —— 引用未声明标识符会抛 ReferenceError，
     这个异常又发生在 catch 块内部，等于「catch 了自己再炸一次」，
     直接穿出 showPage() → curPage 落定之后的逻辑全断。现在补上。 */
  function warn(tag, e) {
    try { console.warn('[qinl] ' + tag, e && e.message ? e.message : e); } catch (_) {}
  }

  /* ─────────── 主题 ─────────── */
  var THEME_KEY = 'qinl_theme';
  function applyTheme(id) {
    var t = id;
    if (t === 'system' || !t) {
      t = (call('sysDark') === '1') ? 'dark' : 'light';
    }
    document.documentElement.setAttribute('data-theme', t);
    /* ★★★ 3.14.177（用户：「外观选项这个卡片去掉。因为在 APP 上面的标签页是可以控制的，
       所以这个标签页纯粹是多余」）：设置页那组三选一 chips（#chipTheme）已从 HTML 删除，
       这里原来同步 .active 的那行一并删除 —— 主题入口只剩顶栏 🌙（#btnTheme）。 */
    try { localStorage.setItem(THEME_KEY, id); } catch (e) {}
    call('setBars', t === 'dark' ? '1' : '0');
  }

  /* ─────────── 页面切换 ─────────── */
  var TITLES = { home: ['BYD 控车', ''], ble: ['蓝牙钥匙', ''], trips: ['行程与里程', ''], account: ['账户', ''], settings: ['设置', ''] };
  var curPage = 'home';
  /* ★★★ 3.15.94：示波器常驻蓝牙页 —— 进页启动渲染循环/恒扫，离页停止（由 initScope 赋值）。 */
  var scopePageEnter = null, scopePageLeave = null;
  /* ★ 3.14.23：showPage(id, forcedDir) —— 第二个参数给左右滑动用，
     滑动方向是用户手指决定的（左滑 = 下一标签），不能靠"是不是回首页"去猜。 */
  function showPage(id, forcedDir) {
    if (id === curPage && id !== 'ble') return; /* 同页不重复切换（除 ble 每次刷新） */
    var dir = forcedDir || (id === 'home' ? 'slide-right' : (curPage === 'home' ? 'slide-left' : ''));
    $$('.page').forEach(function (p) {
      var act = p.id === 'page-' + id;
      p.classList.toggle('active', act);
      if (dir && act) { p.classList.remove('slide-left','slide-right'); void p.offsetWidth; p.classList.add(dir); }
    });
    $$('.nav-item').forEach(function (n) { n.classList.toggle('active', n.dataset.page === id); });
    /* ★ 3.14.21 修（用户报：「显示不全，且处于第四个标签页面切换不到第三个」）：
       curPage 必须**在页面回调之前**落定。原实现把它写在函数末尾，一旦下面任一渲染回调抛异常，
       这一行就被整个跳过 → curPage 与「当前真正显示的页面」失同步 →
       再点回上一页时被开头的「同页守卫」(id === curPage) 直接 return，
       表现就是「点导航没反应、切不过去」。
       另给每个页面回调独立 try/catch：单页渲染异常不许再拖垮导航。 */
    curPage = id;
    /* ★★★ 3.15.26：设置已不是底部标签 ⇒ .nav-item 高亮不再覆盖设置页，
       改为把右上角那颗 ⚙️ 高亮（提示"当前正停在设置页"）。 */
    var _bsEl = $('btnSettings');
    if (_bsEl) _bsEl.classList.toggle('active', id === 'settings');
    var c = $('content'); if (c) c.scrollTop = 0;
    var tt = $('tbTitle'); if (tt && TITLES[id]) tt.textContent = TITLES[id][0];
    /* ★★★ 3.21.44（用户 2026-11-06）：「切换底下四个标签页的都要在上面显示，这样方便用户
       截图的时候能看到他是哪个版本」⇒ 角标**常显**，不再按页面隐藏。
       它挂在 .tb-title 里、紧跟当前页标题，四个标签页（首页/车况/蓝牙/账户）都能看到。 */
    /* ★ 3.15.110：钥匙三件套（本机钥匙/当前车机/扫码授权）从蓝牙页搬到账户页后，切进账户页也要刷新状态（否则着不到）。 */
    /* ★ 3.15.110：钥匙三件套（本机钥匙/当前车机/扫码授权）从蓝牙页搬到账户页后，切进账户页也要刷新状态（否则着不到）。
       ⚠ 账户页只 loadBle，不起 scopePageEnter —— 那里没有波形画布，200ms 渲染循环纯属白烧。 */
    try { if (id === 'ble') { loadBle(); if (scopePageEnter) scopePageEnter(); } else if (id === 'account') { loadBle(); } } catch (e) { warn('loadBle', e); }
    try { if (id !== 'ble' && scopePageLeave) scopePageLeave(); } catch (e) { warn('scopeLeave', e); }
    try { if (id === 'trips') { renderTrips(); maybeLoadEnergy(false); } } catch (e) { warn('renderTrips', e); }
    /* ★★★ 3.15.31：页面拆分 ——
       · 账户页（底部第 4 格）：账号登录 / 小爱卡片 / 操作日志；
       · 设置页（顶栏 ⚙️ 进入）：自动化 / 自动控车 / 保活。
       各页只加载自己那部分，避免进来就全量读一遍。 */
    try { if (id === 'account') { loadConfig(); loadCmdLog(); cardsInit(); } } catch (e) { warn('loadConfig/loadCmdLog', e); }
    /* ★★★ 3.15.83：设置页也要填「关于」版本号 + 「更新日志」——
       这两张卡在设置页（page-settings），而填充代码原本只挂账户页分支。 */
    try { if (id === 'settings') { renderAboutChangelog(); loadKeepAlive(); try { iconInit(); } catch (e2) {} } } catch (e) { warn('loadKeepAlive', e); }
    /* ★★★ 3.16.92（用户 2026-10-23「媒体卡片设置里面没有内容，你让用户怎么选？」）：
       **根因就在这一行缺的那句。** 卡片中心（#cardCenterCard）挂在 page-settings，
       而 `call('cardCfg')` 只写在 loadConfig() 里，loadConfig() 又只挂在 `id==='account'` 分支
       ⇒ 用户点右上角 ⚙️ 进设置页时，`cardCfg` 从来没被调用过 ⇒ 原生 onCardCfg 不回 ⇒
       cardCatalog 恒为空 ⇒ 四个下拉零选项（打开是空白）。
       现在进设置页就拉一次（幂等，原生每次都重推全量）。 */
    try { if (id === 'settings') { cardFold(); call('cardCfg'); } } catch (e) { warn('cardCfg', e); }
    // ★★★ 3.15.40：空调预约台账已删 ⇒ 回首页不再读预约记录。
  }
  $$('.nav-item').forEach(function (n) {
    n.addEventListener('click', function () { haptic('light'); showPage(n.dataset.page); });
  });

  /* ★★★ 3.15.26（用户 2026-10-10）：右上角 ⚙️ = **设置入口**（底部「设置」标签已删）。
     点一下进设置页；已在设置页时再点一下回首页（等于返回）。
     ⇒ 平时浏览控车界面完全看不到设置那一格，需要自定义时才点 ⚙️ 进去。 */
  (function () {
    var bs = $('btnSettings');
    if (!bs) return;
    bs.addEventListener('click', function () {
      haptic('light');
      if (curPage === 'settings') showPage('home');   // 已在设置页 → 再点=返回
      else showPage('settings');
    });
  })();

  /* ─────────── 3.14.23 标签页左右滑动（用户：「可以直接左右滑动切换，体感会更好」）───────────
     设计原则：**只接管"明确的横向手势"，其余一律放行**，所以全程不调用 preventDefault ——
     纵向滚动、首页长按换图、下拉刷新全部照旧。
       · 判向：|dx| > 12 且 |dx| > |dy| * 1.25 才算横向；一旦判定纵向就当场退出，绝不抢。
       · 起点落在「横向可滚动的子元素」里（空调时长 chip 条之类）直接不接管。
       · 拖动时当前页跟手位移（阻尼 0.42；已经在第一/最后页时阻尼降到 0.16 = 橡皮筋）。
       · 松手：位移 > 56px 或甩动速度 > 0.35px/ms 才切页，否则回弹。
       · 切页复用 showPage(id, dir)，底部标签栏高亮自动同步，两向一致。 */
  (function () {
    // ★★★ 3.15.26：设置已不在底部标签里（挪到右上角 ⚙️）⇒ 滑动顺序也不含 settings。
    var ORDER = ['home', 'ble', 'trips', 'account'];
    var el = $('content');
    if (!el) return;
    var sx = 0, sy = 0, dx = 0, axis = null, t0 = 0, tracking = false;

    function hScrollAncestor(node) {
      for (var n = node; n && n !== el; n = n.parentElement) {
        if (!n.tagName) continue;
        var st = getComputedStyle(n);
        if (n.scrollWidth - n.clientWidth > 6 && /(auto|scroll)/.test(st.overflowX)) return n;
      }
      return null;
    }

    /* ★★ 2026-09-29（用户：「每个页面拉动滑轨时 会被判定 标签页滑动切换」）：
       原判据只排除了「横向可滚动的祖先」—— 而 <input type="range"> 滑轨
       **不是可滚动元素**（scrollWidth == clientWidth），hScrollAncestor 恒返回 null，
       于是手指在滑轨上左右一拖，这里照样判成 axis='x' → 页面被拖走 / 直接切了页。
       表现就是：调风量/温度/预约时间拖到一半，标签页跳走了，值也停了。

       修法：起点落在**任何表单控件**（滑轨 / 开关 / 输入 / 下拉）或标了 .no-swipe 的
       容器里，滑页逻辑**当场完全不接管**，手势原样交给控件自己处理。
       ⚠ 必须逐个祖先往上找：滑轨常常被 <label> / <div class="row"> 包着，
         e.target 未必直接就是 input。 */
    function inFormControl(node) {
      for (var n = node; n && n !== el; n = n.parentElement) {
        if (!n.tagName) continue;
        var t = n.tagName.toLowerCase();
        // 只排**有自己横向手势语义**的控件。button 不排：它本身不吃横滑，
        // 从按钮上起手滑走页面是正常的、也是用户想要的。
        if (t === 'input' || t === 'select' || t === 'textarea') return true;
        if (n.classList && n.classList.contains('no-swipe')) return true;
      }
      return false;
    }
    function reset(p) {
      if (!p) return;
      p.style.transform = ''; p.style.opacity = '';
      p.classList.remove('dragging', 'springback');
    }

    el.addEventListener('touchstart', function (e) {
      if (e.touches.length !== 1) { tracking = false; return; }
      if (hScrollAncestor(e.target)) { tracking = false; return; }
      // ★ 2026-09-29：拖滑轨（风量 / 温度 / 预约时间）不再被当成切页手势
      if (inFormControl(e.target)) { tracking = false; return; }
      tracking = true; axis = null; dx = 0;
      sx = e.touches[0].clientX; sy = e.touches[0].clientY; t0 = Date.now();
    }, { passive: true });

    el.addEventListener('touchmove', function (e) {
      if (!tracking) return;
      dx = e.touches[0].clientX - sx;
      var dy = e.touches[0].clientY - sy;
      if (axis === null) {
        if (Math.abs(dx) > 12 && Math.abs(dx) > Math.abs(dy) * 1.25) axis = 'x';
        else if (Math.abs(dy) > 12) { axis = 'y'; tracking = false; return; }
        else return;
      }
      if (axis !== 'x') return;
      var i = ORDER.indexOf(curPage);
      var atEdge = (dx > 0 && i <= 0) || (dx < 0 && i >= ORDER.length - 1);
      var p = $('page-' + curPage);
      if (!p) return;
      p.classList.add('dragging');
      p.style.transform = 'translateX(' + (dx * (atEdge ? 0.16 : 0.42)).toFixed(1) + 'px)';
      p.style.opacity = Math.max(0.7, 1 - Math.abs(dx) / 560).toFixed(3);
    }, { passive: true });

    function finish() {
      var wasX = (axis === 'x'), moved = dx, dt = Math.max(1, Date.now() - t0);
      tracking = false; axis = null; dx = 0;
      var p = $('page-' + curPage);
      if (!p) return;
      if (!wasX) { reset(p); return; }
      var i = ORDER.indexOf(curPage);
      var v = Math.abs(moved) / dt;                       // px/ms
      var next = null;
      if (Math.abs(moved) > 26 && (Math.abs(moved) > 56 || v > 0.35)) {
        if (moved < 0 && i < ORDER.length - 1) next = ORDER[i + 1];
        if (moved > 0 && i > 0) next = ORDER[i - 1];
      }
      if (next) {
        reset(p);
        haptic('light');
        showPage(next, moved < 0 ? 'slide-left' : 'slide-right');
      } else {
        // 回弹：先加过渡类，下一帧再归零，否则同一帧改值不会产生动画
        p.classList.remove('dragging');
        p.classList.add('springback');
        requestAnimationFrame(function () {
          p.style.transform = 'translateX(0)'; p.style.opacity = '1';
        });
        setTimeout(function () { reset(p); }, 260);
      }
    }
    el.addEventListener('touchend', finish, { passive: true });
    el.addEventListener('touchcancel', finish, { passive: true });
  })();

  /* ═══════════ 车况 ═══════════ */
  var lastBrief = null;

  /* ★★★ 3.15.40：纯电判定（供「纯电车隐藏燃油类数据」用）。
     口径：油量 / 燃油续航 / HEV 里程**没有任何一项 > 0** ⇒ 视为纯电。
     混动车（含 DM-i）只要油量或 HEV 里程有值就 >0，因此不会误判成纯电。
     ⚠ 完全没数据（全 null）时也判为"纯电" ⇒ 首屏空白期会短暂隐藏油量格，
       这与 kvHev / kvCoolant「无数就不显示」的口径一致：宁可少显示，也不摆假 "--"。 */
  function isPureEv(b) {
    b = b || lastBrief || {};
    var fuel = enNum(b, 'fuel', 'fuel');
    var fr = enNum(b, 'fuel_range', 'fuel_range');
    var hev = enNum(b, 'hev_mileage', 'hev_mileage');
    var hasFuel = (fuel != null && fuel > 0) || (fr != null && fr > 0);
    var hasHev = (hev != null && hev > 0);
    return !hasFuel && !hasHev;
  }

  /* ★ 3.14.158：车牌文本统一出口 —— 主界面大牌 + 顶栏副标题一起写，隐藏态下两处都打掩码。
     为什么抽成函数：双击切换隐藏时要**立刻重绘这两处**，但又不能重跑整个 renderStatus
     —— 那会重复 recordSample()，把同一份数据再采一次样、污染采样曲线。 */
  function setPlateTexts(b) {
    var plate = (b && b.plate) ? String(b.plate) : '';
    if (plate) knownPlate = plate;
    var el = $('carPlate');
    if (el) el.textContent = plateHidden ? PLATE_MASK : (plate || '——');
    var sub = $('tbSub');
    if (!sub) return;
    var onTxt = (!b || b.online == null) ? '' : ((b.online === true ? '在线' : '离线') + ' · ');
    var stamp = b ? (b.fetch_ts || b.ts) : 0;
    sub.textContent = ((plateHidden || !plate) ? '' : plate + ' · ') + onTxt +
      '刷新于 ' + fmtTimeSec(stamp) +
      (b && b.empty ? '（云端暂未上报）' : (b && b.stale ? '（缓存）' : ''));
  }

  /* ★★★ 3.16.x 改（用户 2026-10-16：「去掉品牌，只留车型 + 年份后2位」）：
     顶栏标题 = **车型 24款**（空格分隔、无括号）—— 不再拼品牌。
     ★ 2026-10-16 二次改口径（用户）：「车型和年份中间加个空格就行，年份不要带括号，年份加款 比如24款」。
     · 年份一律 2 位：原生 year 给的是 4 位（车型名「XXXX款」提取 / VIN 第 10 位年款码），
       这里统一压成后 2 位；车型名里若自带「XXXX款」也一并压成「XX款」，两边口径不打架；
     · 车型名仍以车况 brief 的 model 为准（与旧口径同源，cleanModel 净化）；
     · carNameOv() 用户长按自定义仍是**最高优先** —— 有自定义就完全不碰组合逻辑；
     · 年份取不到就不显示括号（绝不编）。 */
  function renderCarTitle(b) {
    var el = $('carName');
    if (!el) return;
    var ov = carNameOv();
    if (ov) { el.textContent = ov; return; }
    var st = lastBleSt || {};
    var model = cleanModel((b && b.model) || (lastBrief && lastBrief.model) || '');
    var yr = String(st.year || '').trim();
    if (yr.length > 2) yr = yr.slice(-2);                    /* 年份只留后 2 位 */
    var txt = model.replace(/(\d{4})款/g, function (m, y4) {  /* 车型名里的年款同样压 2 位 */
      return y4.slice(-2) + '款';
    });
    /* 已含「XX款」就不再追加；否则空格 + 「XX款」 */
    if (txt && yr && !/\d{2}款/.test(txt)) txt = txt + ' ' + yr + '款';
    el.textContent = txt || 'BYD 控车';
  }

  function renderStatus(b) {
    // ★★★ 2026-10-02（用户：「界面刷新的时候车辆所有状态都会变成未知，刷新出来才回填」）：
    //   根因就在这一段 —— 云端没上报时回的是 114 字段全 0 的**空壳**（brief.empty=true），
    //   原实现把数值项一律清成 null ⇒ 界面瞬间整屏 "--"（"未知"），
    //   等下一轮真数据回来再回填，看着就是每刷一次闪一次空白。
    //
    //   新口径（画面连续性优先，但仍不编数据）：
    //     · 有上一份好数据 → **沿用它的值**，界面不闪；只标 b.stale，
    //       顶栏照实写"（云端暂未上报）"，不伪装成刚取到的新数据。
    //     · 一份好数据都没有（首次就失败）→ 才保留原来的清空行为，如实显示 "--"。
    if (b && b.empty) {
      if (lastGoodBrief) {
        b = Object.assign({}, lastGoodBrief, {
          empty: true,
          stale: true,
          fetch_ts: b.fetch_ts || lastGoodBrief.fetch_ts
        });
      } else {
        ['battery', 'ev_range', 'fuel', 'fuel_range', 'mileage', 'hev_mileage',
          'in_car_temp', 'ac_wind', 'tires'].forEach(function (k) { b[k] = null; });
        b.online = null;
        b.locked = null;
        b.charging = null;
        b.engine_on = null;
        // ★ 2026-10-01：门窗锁这四项也要清 —— 空壳里它们可能是上一份的残留，
        //   不清就会拿旧数据说"车门全关/门锁已锁"。清成 null ⇒ 「车门」行隐藏、「门锁」显示 --。
        b.door_open_n = null;
        b.door_open_known = null;
        b.door_lock_locked_n = null;
        b.door_lock_unlocked_n = null;
      }
    }
    lastBrief = b;
    // ★ 3.14.23：刷新失败时不清空界面，靠它继续显示上一份数据。
    //   2026-09-30：**空壳不算好数据**，不能用来覆盖 lastGoodBrief。
    if (!b.empty) lastGoodBrief = b;
    /* ★ 3.14.180（用户 2026-10-08：「车型 长按3秒后就能自定义」）：
       车型名优先用**用户自定义值**（长按顶栏车型名 3 秒设置，存原生）；
       自定义为空 ⇒ 照旧用云端下发的车型名（cleanModel 净化）。 */
    renderCarTitle(b);
    // ★ 3.14.158：车牌（大牌）与顶栏副标题统一由 setPlateTexts 写 —— 隐藏态打掩码
    setPlateTexts(b);

    $('hmBattery').textContent = fmtNum(b.battery);
    $('hmEvRange').textContent = fmtNum(b.ev_range);
    $('hmFuel').textContent = fmtNum(b.fuel);
    $('hmFuelRange').textContent = fmtNum(b.fuel_range);

    /* ★★★ 3.15.40（用户 2026-10-10）：「纯电车没有燃油之类的数据 ⇒ 是纯电就把相关的全部隐藏，
       且隐藏后要保持布局对齐（不能干巴巴地留空）。」
       纯电 ⇒ ① 隐藏 hero 的「油量 / 燃油续航」两格；
              ② 指标行由 4 列改 2 列（#heroMetric.ev），两格居中撑满、不留空档。
       混动车（任一燃油/HEV 数据 >0）照旧 4 列全显。 */
    var pureEv = isPureEv(b);
    var _hmFuelItem = $('hmFuelItem'), _hmFuelRangeItem = $('hmFuelRangeItem');
    if (_hmFuelItem) _hmFuelItem.style.display = pureEv ? 'none' : '';
    if (_hmFuelRangeItem) _hmFuelRangeItem.style.display = pureEv ? 'none' : '';
    var _heroMetric = $('heroMetric');
    if (_heroMetric) _heroMetric.classList.toggle('ev', pureEv);

    // ★★★ 3.15.30（用户：「状态描述做好」）：在线**三态**改用 online_known。
    //   online 是布尔，无法表达"字段根本没给"；以前缺失时显示"离线"——而"没取到"≠"离线"。
    // ★★★ 3.20.5（用户 2026-10-25「车窗关应该是绿色的，开才应该是红色的；包括其他三个胶囊
    //   也改成绿色+红色」）：四个胶囊统一成**两色语义**，不再用橙色：
    //     绿 = 正常/安全  已锁车 · 已熄火 · 车窗关 · 云在线
    //     红 = 需要注意    未锁车 · 已启动 · 车窗开 · 云离线
    //   原来「未锁车 / 已启动 / 车窗开」用橙色 warn，和绿/红并排放着分不清轻重。
    var onlineKnown = (b.online_known != null) ? (b.online_known === true) : (b.online != null);
    var online = b.online === true;
    if (!onlineKnown) setPill('pillOnline', '', '--', false);
    else setPill('pillOnline', online ? 'on' : 'danger', online ? '云在线' : '云离线', online);
    var locked = b.locked;
    if (locked === true) setPill('pillLock', 'on', '已锁车', true);
    else if (locked === false) setPill('pillLock', 'danger', '未锁车', true);
    // ★ 3.14.30：车况没读到时不显示「未知」（用户不爱看这个字），用中性占位。
    else setPill('pillLock', '', '--', false);

    // ★ 3.14.41（用户：在线 已锁车 再加个已熄火，三个做成一排放卡片右上角）：
    //   第三个胶囊 = 启动状态，与「车况详情」里的启动状态同源（brief.engine_on）：
    //   true=已启动（红，车在运行=停车场景下需注意） / false=已熄火（绿） / 接口没给='--'，不编数据。
    var eng = b.engine_on;
    if (eng === true) setPill('pillEngine', 'danger', '已启动', true);
    else if (eng === false) setPill('pillEngine', 'on', '已熄火', true);
    else setPill('pillEngine', '', '--', false);

    // ★★★ 3.20.1（用户 2026-10-24：「把主页第一个卡片上面的空调状态变成窗户状态，
    //   显示窗户关或者开」）：第四个胶囊 = **车窗**（原为空调）。
    //   数据源 BydLocal 早已算好，前端只做展示：
    //     · windows_known  = 车机真的上报了几扇（0~4）；=0 ⇒ 一律 "--"，绝不硬报
    //     · windows_open_n = 明确"开着"的窗数（车况编码 1=关 / -1=关 / 2=开，只有 2 算开）
    //     · windows_closed = 已知的都没开 ⇒ 关
    //   三态：车窗开（红）/ 车窗关（绿）/ "--"（没上报 —— 不编数据，与 3.14.175 同口径）。
    var wKnown = Number(b.windows_known || 0);
    var wOpen = Number(b.windows_open_n || 0);
    if (wKnown <= 0) setPill('pillWin', '', '--', false);
    // ★ 3.20.2（用户 2026-10-24「车窗开 车窗关 用这样的字样，不然那四个胶囊不对齐」）：
    //   其余三个胶囊都是固定 3 字（云在线 / 已锁车 / 已启动），原来「窗开 2」带空格+数字
    //   比「窗关」宽一截 ⇒ 第四个胶囊被撑歪。这里统一成 3 字，开窗扇数不再写进胶囊。
    else if (wOpen > 0) setPill('pillWin', 'danger', '车窗开', true);
    else setPill('pillWin', 'on', '车窗关', true);

    /* ★★★ 2026-10-01（用户：「主界面显示『已锁车』，最下面车门却显示『4 扇开启』」）
       根因：这一行叫「车门」，绑的却是 **门锁** 数组 —— `doors[i]===true` 的含义是
       「这个门的锁是锁上的」（来自 leftFrontDoorLock==2），界面却拿它当"开着"来数。
       结果就是**车锁得越结实，越显示"4 扇开启"**：数据没错，是口径用错了。

       现在拆成两行（见 index.html 同段注释），各管各的：
         · 「车门」行 = 真的开/关，只认 door_open_*（车机上报了几个门的开合状态）；
             一个都没上报就**整行隐藏** —— 宁可不显示，也不摆一个假状态。
         · 「门锁」行 = 门锁，与顶部「已锁车」胶囊同源，两者不会再互相打架。 */
    var dKnown = Number(b.door_open_known || 0);
    var dOpen = Number(b.door_open_n || 0);
    var rowDoorOpen = $('kvDoorOpen');
    if (rowDoorOpen) {
      if (dKnown > 0) {
        rowDoorOpen.style.display = '';
        setKV('kvDoorOpen', dOpen === 0 ? '全部关闭' : (dOpen + ' 扇开启'), dOpen === 0 ? 'ok' : 'warn');
      } else {
        rowDoorOpen.style.display = 'none';   // 车机没上报车门开合 → 不显示这一行，别编
      }
    }

    var dLockedN = Number(b.door_lock_locked_n || 0);
    var dUnlockedN = Number(b.door_lock_unlocked_n || 0);
    if (b.locked === true) setKV('kvDoors', '全部已锁', 'ok');
    else if (dUnlockedN > 0) setKV('kvDoors', dUnlockedN + ' 扇未锁', 'warn');
    else if (b.locked === false) setKV('kvDoors', dLockedN + ' 扇已锁', 'warn');
    else setKV('kvDoors', '--', '');

    /* ★★★ 3.14.175（用户：「车窗他确定已经关了，但是上面显示未关」）：
       先看车机**真的上报了**几扇（windows_known，原生侧新加的）。
       旧代码直接按 `x === false` 数"开着几扇" —— 四扇窗字段全没上报时，原生给出的是
       [false,false,false,false]（null == 1 的产物），这里就会数出 4 ⇒ 硬报「4 扇开启」。
       这不是车机说的，是判据造出来的假告警。
       windows_known 缺失时（老 APK 的 html 混装新 js 等）回退 wins.length，行为与旧版一致。 */
    var wins = b.windows || [];
    var wKnown = (b.windows_known != null) ? Number(b.windows_known) : wins.length;
    if (wKnown > 0) {
      /* ★★★ 3.15.59（秦L 实测：窗全关却显示「4 扇开启」）：
         优先用原生给的 `windows_open_n`（只数 2=未关 那几扇）。
         退回旧算法时只数**明确的 false** —— 原生已把"未上报(-1)"给成 null，
         所以 `x === false` 再也不会把"没上报"数成"开着"。 */
      var wOpen = (b.windows_open_n != null)
        ? Number(b.windows_open_n)
        : wins.filter(function (x) { return x === false; }).length;
      setKV('kvWindows', wOpen === 0 ? '全部关闭' : (wOpen + ' 扇开启'), wOpen === 0 ? 'ok' : 'warn');
    } else {
      setKV('kvWindows', '--', '');
    }

    setKV('kvTrunk', b.trunk_open === true ? '已打开' : '已关闭', b.trunk_open === true ? 'warn' : 'ok');

    // ★ 3.15.30：天窗 / 前备箱 —— 有值才显示，没有整行隐藏。
    var rowSky = $('kvSkylight');
    if (rowSky) {
      if (b.skylight == null) { rowSky.style.display = 'none'; }
      else { rowSky.style.display = ''; setKV('kvSkylight', b.skylight === false ? '已开启' : '已关闭', b.skylight === false ? 'warn' : 'ok'); }
    }
    var rowFore = $('kvForehold');
    if (rowFore) {
      if (b.forehold == null) { rowFore.style.display = 'none'; }
      else { rowFore.style.display = ''; setKV('kvForehold', b.forehold === true ? '已打开' : '已关闭', b.forehold === true ? 'warn' : 'ok'); }
    }

    // ★★★ 3.14.37：启动状态（问题1「缺少车辆启动状态」）。
    //   服务端 brief.engine_on 一直都有（car_hub.car_status 里 engineStatus==1），
    //   但这个槽位此前**从未在界面上绑定过** —— 所以用户一直看不到。
    //   ★★★ 3.15.83+（用户 2026-10-12）三态如实显示：行驶中 / 启动中 / 已熄火，其余（接口没给）='--'。
    setKV('kvPower',
      (b.speed != null && b.speed > 0) ? '行驶中'
        : (b.engine_on === true ? '启动中' : (b.engine_on === false ? '已熄火' : '--')),
      (b.speed != null && b.speed > 0) ? 'warn' : (b.engine_on === true ? 'warn' : ''));

    /* ★★★ 3.14.58（用户：「日志里返回了很多我们界面上没显示的字段，比如车速、胎压」）
       下面这几项的数据 brief 里**一直都有**，只是界面从来没绑过 —— 属于"有数据没处看"。
       ⚠ 一律 `!= null` 判"有没有上报"，**不看真假值**：
         车速 0 km/h、温度 0℃ 都是合法数据，用 `if (b.speed)` 会把它们当成"没有"。 */
    setKV('kvSpeed', b.speed != null ? (fmtNum(b.speed) + ' km/h') : '--', '');

    // ★★★ 3.15.30：充电**分档**（而非 Yes/No）—— 区分 充电中 / 已插枪未充 / 未充电 / 未知。
    // ★★★ 3.15.52（用户 2026-10-11「充电中 / 正在充电 / 充电时间三段堆一行太累赘」）：
    //   旧写法把「充电中」+ charge_tip（云端 smallUiSmartChargeTips，本身常就是"正在充电中"）
    //   + 剩余分钟数拼在同一句，加上下面「剩余充电」那行，同一个信息出现了三遍。
    //   改为两态：充电中=「正在充电」；其余（含已插枪未充）=「未充电」；
    //   时间只在「剩余充电」那一行显示，状态栏不再拼 tip / 分钟。
    var phase = b.charge_phase || (b.charging === true ? 'charging' : (b.charging === false ? 'off' : 'unknown'));
    var cl = Number(b.charge_left_min);
    var chgTxt, chgCls;
    if (phase === 'charging') { chgTxt = '正在充电'; chgCls = 'ok'; }
    else if (phase === 'off' || phase === 'gun') { chgTxt = '未充电'; chgCls = ''; }
    else { chgTxt = '--'; chgCls = ''; }
    setKV('kvCharge', chgTxt, chgCls);
    /* ★★★ 3.15.53（用户 2026-10-11「正在充电，第一个卡片上后面应该跟时间的呀」）：
       剩余时长改挂到首页「充电」那一条（「正在充电 2 小时 30 分钟」），
       车况详情里不再单列「剩余充电」一行 —— 同一信息只出现在一个地方。 */
    var _rowChgLeft = $('kvChargeLeft');
    if (_rowChgLeft) _rowChgLeft.style.display = 'none';
    /* ★★★ 3.15.51（用户 2026-10-11「首页第一个卡片。左对齐是空调数据。同一行右对齐，
       加一个充电数据」）：hero 右下角那颗「充电」；3.15.53 起充电时后面直接跟剩余时长
       （绿点只在充电中时亮）。未充电 = 「未充电」，不带时间。 */
    var _chgLive = $('chgLive');
    if (_chgLive) {
      var _t = (phase === 'charging' && cl > 0) ? fmtDur(cl) : '';
      var _chgShow = _t ? ('正在充电 ' + _t) : chgTxt;
      _chgLive.textContent = (chgTxt === '--') ? '充电 --' : _chgShow;
      _chgLive.classList.toggle('on', phase === 'charging');
    }

    setKV('kvInTemp', b.in_car_temp != null ? (fmtNum(b.in_car_temp) + ' ℃') : '--', '');
    setKV('kvOutTemp', b.out_car_temp != null ? (fmtNum(b.out_car_temp) + ' ℃') : '--', '');
    setKV('kvAcTemp', b.ac_set_temp != null ? (fmtNum(b.ac_set_temp) + ' ℃') : '--', '');
    // ★ 3.15.30：纯电无发动机冷却液 → 整行隐藏。
    // ★ 3.15.30 / 3.15.40：纯电车无发动机冷却液 → 整行隐藏。
    var rowCool = $('kvCoolant');
    if (rowCool) {
      if (!pureEv && b.coolant_temp != null) { rowCool.style.display = ''; setKV('kvCoolant', fmtNum(b.coolant_temp) + ' ℃', ''); }
      else { rowCool.style.display = 'none'; }
    }
    setKV('kvMileage', fmtNum(b.mileage) + ' km', '');
    // ★ 3.15.30 / 3.15.40：纯电车无 HEV 里程 → 整行隐藏（不摆没意义的 "--"）。
    var rowHev = $('kvHev');
    if (rowHev) {
      if (!pureEv && b.hev_mileage != null && Number(b.hev_mileage) > 0) { rowHev.style.display = ''; setKV('kvHev', fmtNum(b.hev_mileage) + ' km', ''); }
      else { rowHev.style.display = 'none'; }
    }
    setKV('kvConsume', b.consumption || '--', '');

    // ★★★ 2026-10-02（用户：「车机信号去掉」）：kvSignal 整行已从 index.html 移除，
    //   这里同步删掉渲染逻辑（留着只会打到不存在的 DOM 上白跑一遍）。
    setKV('kvTs', fmtTime(b.ts), '');
    // ★★★ 3.15.30：车辆告警汇总（ABS/SVS/SRS/EPS/ESP/制动/转向/机油/充电/动力）。
    var rowWarn = $('kvWarn');
    if (rowWarn) {
      if (b.warning_known === false) { rowWarn.style.display = 'none'; }   // 该车不上报告警位 → 不编
      else {
        rowWarn.style.display = '';
        var warns = b.warnings || [];
        if (warns.length > 0) setKV('kvWarn', warns.join('、'), 'danger');
        else setKV('kvWarn', '无', 'ok');
      }
    }

    /* ★★★ 2026-10-02（用户：「轮胎温度去掉」）：tire-temp 四行已从 index.html 移除 ——
       比亚迪云端 vehicleRealTime 的 117 个字段里**没有任何胎温字段**（只有胎压），
       那行长期只能显示「温度未上报」。这里同步删掉胎温渲染，只留胎压。 */
    var tires = b.tires || [];
    for (var i = 0; i < 4; i++) {
      var el = $('tire' + i);
      if (!el) continue;
      var v = Number(tires[i]);
      el.textContent = (isFinite(v) && v > 0) ? (v + ' kPa') : '--';
      el.classList.toggle('bad', isFinite(v) && (v < 180 || v > 300));
    }

    // ★ 2026-09-26：右上角那个「切换」开关已按用户要求**移除**。
    //   它原来靠 air_run_state 判断状态，而车辆熄火时该字段返回 null，
    //   于是开关恒显示「关」→ 一点必发开机指令（用户实测：点一下就开机了）。
    //   现在空调不再有「模式」这个概念：填了预约时间 = 预约，没填 = 立即。
    //   ⚠ 这里绝不能再引用被删掉的 DOM，否则 renderStatus 会中断，
    //     导致电量之后的字段全部不渲染（这个坑本月已经踩过一次）。
    syncAcUI(b);

    // 顶栏副标题
    // ★ 3.14.23（用户报「这个时间不变化」）：时间改用 fetch_ts ——
    //   fetch_ts = 服务器**本次取数完成**的时间戳，每次刷新都不一样；
    //   ts（比亚迪云上报的车机数据时间）保留在下方「数据时间」那一项里，语义不混。
    //   再加「刷新于」前缀，刷没刷一眼可辨；若这次吃的是缓存/回退数据，后面挂个（缓存）。
    // ★★★ 3.14.66（用户：「上面只显示最后一次成功的时间」）：
    //   顶栏 = 车牌 +（在线/离线，只有**知道**时才写）+「刷新于 HH:MM:SS」。
    //   状态未知时不再写"状态未知"占位 —— 只留时间。
    // ★ 3.14.158：顶栏副标题已由 setPlateTexts() 在上面统一写（含「车牌隐藏」处理），
    //   这里**不再重复赋值** —— 否则会把隐藏态覆盖回明文车牌。

    // 空壳不进采样曲线（否则电量历史会被 0 拉出一个假坑）
    if (!b.empty) recordSample(b);
  }

  function setPill(id, cls, text, dot) {
    var el = $(id);
    // ★ 2026-09-29：加空值保护 —— 老版本 APK 的 HTML 里没有 #pillWin（3.20.1 起的车窗胶囊，
    //   3.20.1 之前叫 #pillAc 的空调胶囊，同理），
    //   不判空就会在这里抛 TypeError，把 renderStatus 后半段全打断
    //   （"电量之后什么都不显示"这个坑已经踩过一次，见 setKV 的注释）。
    if (!el) return;
    el.className = 'pill' + (cls ? ' ' + cls : '');
    el.innerHTML = (dot ? '<i></i>' : '<i></i>') + text;
  }
  function setKV(id, val, cls) {
    var el = $(id);
    if (!el) return;
    /* ★ 3.14.21 修（「显示不全」的真凶）：
       id 允许挂在外层 .kv 容器上（9 个车况项），也允许直接挂在内层 .kv-v 上
       （保活两项 keepBattery / keepPerm 原来就是挂在 span 上的）。
       原实现只认第一种写法，遇到第二种时 querySelector('.kv-v') 返回 null，
       `v.textContent = val` 直接抛 TypeError —— 而这个异常恰好发生在
       showPage('settings') 调的 loadKeepAlive() 里，于是设置页保活两项永远显示 '--'
       （显示不全），并且 curPage 被跳过、导航状态错乱（详见 showPage 注释）。
       现在两种挂法都兼容，并把 null 收敛成静默返回。 */
    var v = el.classList.contains('kv-v') ? el : el.querySelector('.kv-v');
    if (!v) return;
    v.textContent = val;
    v.className = 'kv-v' + (cls ? ' ' + cls : '');
  }

  /* ═══════════ 车况刷新（3.14.23 整条链路重做）═══════════
     用户报：「这个时间不变化」「下拉刷新 服务器不返回数据 或者直接离线」「右上角刷新也是一样」
             「界面点击刷新 服务器必须同步刷新 并且快速下发 app及时响应」。

     三个真病根：
       ① App 从来没给服务器带过 fresh=1 → 服务器一直吃 120 秒缓存，
          120 秒内连点刷新拿到的是**逐字节相同**的旧包，时间当然一动不动；
       ② 顶栏那个时间显示的是 ts（比亚迪云上报的车机数据时间），车没上报它就是死的；
       ③ 刷新失败时前端把真实原因吞掉，只写「车况读取失败」，看不出到底卡在哪。

     现在的分工：
       · 主动刷新（右上角按钮 / 下拉 / 控车执行完 / 保存配置后）→ statusFresh()，
         服务器**现取现算**（car_status_live：不读缓存、失败不回退），原生读超时放宽到 75s；
       · 60 秒后台静默轮询 → status()，继续吃缓存，不给服务器和比亚迪云添压力；
       · 顶栏改成「刷新于 <fetch_ts>」（= 服务器本次取数完成时间，每次都不同，精确到秒）；
       · 失败时把服务器原话照实显示，并保留上一份数据，不清空界面。 */
  var refreshing = false, refreshWatchdog = null, lastManual = false, lastGoodBrief = null;
  // ★ 3.14.63：上一次**真正渲染**过的车况指纹。静默轮询回推的是同一份缓存，
  //   指纹没变就不重绘 —— 否则界面每几秒整页闪一次（用户：「界面刷新太频繁」）。
  var lastBriefSig = '';
  // ★ 3.14.27：静默轮询（1 秒一次）的 in-flight 去重 —— 上一次 status 还没回就跳过本轮，
  //   防止网络慢时请求堆积；10 秒兜底，回调万一丢了也不会把轮询卡死。
  var statusInflight = false, statusWatchdog = null;

  /* ★★★ 3.14.177（用户：「右上角的刷新按钮取消。因为我们采用的是下拉刷新和自动刷新」）：
     顶栏那颗刷新按钮（#btnRefresh）已从 HTML 删除 —— 原来往它上面挂的 busy() 转圈反馈
     是三处 `busy($('btnRefresh'), …)`，一并删除（busy 自身有 null 保护，留着也不会崩，
     但按钮都不存在了，转给谁看）。刷新入口仍在：下拉 90px、控车后自动刷新、保存配置后自刷新。 */
  function refreshDone() {
    refreshing = false;
    statusInflight = false;
    clearTimeout(refreshWatchdog);
    clearTimeout(statusWatchdog);
  }

  function refreshStatus(silent, fresh) {
    fresh = (fresh !== false);          // 不传 = 主动刷新（要新数据）
    lastManual = !silent;
    if (fresh) {
      if (refreshing) return;           // 连点去重，别把服务器刷爆
      refreshing = true;
      // ★★★ 3.14.66（用户：「上面最上面不显示正在拉取数据，只显示最后一次成功的时间」）：
      //   顶栏**只在取到数据时**写「刷新于 HH:MM:SS」；这里不再写"正在取…"。
      //   ★ 3.14.177：刷新按钮已删 ⇒ 原来的转圈反馈没了，进行中只由 toast（下拉那条）表达，
      //     顶栏保持"最后一次成功的时间"不动。
      clearTimeout(refreshWatchdog);
      // 原生层读超时 75s，这里再兜一道 80s：回调万一彻底丢了，refreshing 也不会永远卡住
      refreshWatchdog = setTimeout(function () {
        refreshing = false;
      }, 80000);
      // 老版本原生层没有 statusFresh → 退回普通 status，别让界面卡在"正在要最新车况"
      if (B && typeof B.statusFresh === 'function') {
        call('statusFresh');
      } else {
        call('status');
      }
    } else {
      // ★ 3.14.27 静默轮询通道（每秒一次，走服务器缓存，不触发行程控风控）：
      //   上一次还没回就跳过本轮，避免请求堆积；10 秒兜底防回调丢失卡死。
      //   ⚠ 服务端取数节流不在这里 —— App 每秒读的是服务器缓存，
      //     "服务器多久打一次比亚迪云"由服务器侧按 App 是否在线动态决定（5 秒 / 5 分钟）。
      if (statusInflight) return;
      statusInflight = true;
      clearTimeout(statusWatchdog);
      statusWatchdog = setTimeout(function () { statusInflight = false; }, 10000);
      call('status');
    }
  }

  /* ═══════════ 控车 ═══════════ */
  var ACT_CN = {
    unlock: '解锁', lock: '锁车', flash: '闪灯', findcar: '寻车', find: '寻车',
    windows: '关车窗', trunk_open: '开后备箱', trunk_close: '关后备箱',
    start: '启动', off: '熄火',
    air_vent: '车窗透气',
    ac_off: '关空调', ac_on: '开空调'
  };

  // 空调**默认**运行时长（分钟），只作兜底。
  // ★ 2026-09-26 更新（用户要求「持续时长必须能设置，不能让它一直运行下去」）：
  //   云端 timeSpan 只支持 1~5 档 = 10/15/20/25/30 分钟，**最长 30 分钟** ——
  //   所以"一直运行下去"在设计上就不会发生；界面仍显式提供 10~30 分钟可选（#chipDur）。
  //   ⚠ 两个时间概念必须分清：
  //       「预约时间」= 几点**开始**开（可留空 = 立即开）
  //       「持续时长」= 开起来之后**运行多久**（两种模式都必带）
  var AC_RUN_MIN = 20;


  /* ═══════════════════════════════════════════════════════════════════════
     ★★★ 客户需求（2026-10-29）：「防误触确定键做成开关样式，让用户自己决定要不要弹」。
     · 拦截点只有一个：sendCmd()。界面上**所有**控车按钮（.ctl[data-act] 循环 +
       空调开/关两个按钮 + 后面新增的）都从它出去，所以只在这里判一次就全覆盖；
     · 总开关是首页「车辆控制」标题行右侧那个小开关（#swConfirmCmd），
       **不在设置页**（用户 2026-10-29 改口径：「加到这里，默认关闭，别放在设置里面」）；
     · 存 localStorage（qinl_confirm_cmd），'1' = 弹，其余一律不弹。**默认关** ——
       点一下立刻执行是大家习惯的行为，要防手滑的人自己打开；
     · 危险动作（熄火 / 开后备箱 / 升窗 / 启动）整卡转红，其余用蓝色主色；
     · 桌面卡片 / 锁屏卡片 / 通知栏按钮不经过前端，天然不弹（那边是"点一下就走"）。
     ═══════════════════════════════════════════════════════════════════════ */
  var CFM_KEY = 'qinl_confirm_cmd';
  function cfmEnabled() {
    try { return localStorage.getItem(CFM_KEY) === '1'; } catch (e) { return false; }
  }
  /* 每个动作一句话说清"按下去会发生什么"。d:1 = 危险（红卡）。 */
  var CFM_ACTS = {
    unlock:     { em: '🔓', t: '解锁四个车门', s: '车门将解锁，任何人拉门都能打开。' },
    lock:       { em: '🔒', t: '锁车',         s: '将锁闭四个车门（并折叠后视镜，若已开启）。' },
    trunk_open: { em: '🧳', t: '开启后备箱',   s: '后备箱会弹开，请确认后方无人、无障碍物。', d: 1 },
    trunk_close:{ em: '🧳', t: '关闭后备箱',   s: '后备箱将自动关闭，请勿把手留在箱盖附近。', d: 1 },
    windows:    { em: '🪟', t: '升起所有车窗', s: '车窗会全部关闭，注意车内人员与宠物。', d: 1 },
    start:      { em: '⏻',  t: '启动发动机',   s: '车辆将启动。请确认挡位在 P 挡、车内无人。', d: 1 },
    off:        { em: '⏻',  t: '熄火',         s: '整车下电，空调与影音会一起停止。', d: 1 },
    find:       { em: '📍', t: '闪灯鸣笛',     s: '车辆会闪灯并鸣笛，在地库找车用。' },
    flash:      { em: '💡', t: '闪灯',         s: '车辆大灯会闪烁数次。' },
    ac_on:      { em: '❄️', t: '开启空调',     s: '空调按上次的设定运行，会消耗电量。' },
    ac_off:     { em: '❄️', t: '关闭空调',     s: '空调将停止运行。' },
    air_vent:   { em: '🌬️', t: '车窗透气',     s: '车窗会降下一小段缝隙通风。' }
  };
  var cfmCb = null;
  /* ★★★ 3.21.82（用户 2026-11-09「主页确认弹窗出现的触摸穿透」）：
     症状 = 弹窗开着的时候，手指在弹窗上滑动，背后的首页跟着滚；有时关掉弹窗那一下
     还会把点击送到下面的控车按钮上。
     根因两条，各自处理：
       ① **滚动穿透**：弹窗层是 position:fixed 且不可滚动，Android WebView 会把
          这一层上的滑动手势转交给最近的可滚动祖先（#content）⇒ 背后在滚。
          修法 = 打开期间给 #content 加 .cfm-lock（overflow:hidden）并锁 html/body，
          关闭时还原并写回 scrollTop（不然长列表会跳回顶部）。
          CSS 侧另有 touch-action:none / overscroll-behavior:contain 兜底。
       ② **点击穿透**：关闭动作（取消 / 确认 / 点遮罩）发生在一次触摸序列里，
          浏览器随后可能补一个合成 click，落点已经是下面的按钮 ⇒ 误触发控车。
          修法 = 关闭后 260ms 内在**捕获阶段**吃掉 click（比任何按钮监听都早）。
     两者都只在弹窗打开/关闭的瞬间起作用，不影响其它弹窗与正常点击。 */
  var _cfmScrollTop = 0, _cfmGuardUntil = 0;
  function cfmLockScroll(on) {
    try {
      var c = $('content');
      if (on) {
        _cfmScrollTop = c ? c.scrollTop : 0;
        if (c) c.classList.add('cfm-lock');
        document.documentElement.classList.add('cfm-open');
        document.body.classList.add('cfm-open');
      } else {
        if (c) {
          c.classList.remove('cfm-lock');
          try { c.scrollTop = _cfmScrollTop; } catch (e) {}
        }
        document.documentElement.classList.remove('cfm-open');
        document.body.classList.remove('cfm-open');
      }
    } catch (e) {}
  }
  document.addEventListener('click', function (e) {
    if (Date.now() < _cfmGuardUntil) {
      try { e.stopPropagation(); e.preventDefault(); } catch (e2) {}
    }
  }, true);
  function cfmClose() {
    var s = $('cfmSheet');
    var wasOpen = !!(s && !s.hidden);
    if (s) s.hidden = true;
    cfmCb = null;
    if (wasOpen) {
      cfmLockScroll(false);
      _cfmGuardUntil = Date.now() + 260;   // 关弹窗那一下不许顺手点到底下的按钮
    }
  }
  function cfmAsk(action, onOk) {
    var s = $('cfmSheet');
    if (!s || !cfmEnabled()) { onOk(); return; }
    var d = CFM_ACTS[action] || { em: '⚙️', t: '执行：' + (ACT_CN[action] || action), s: '确认要执行这个操作吗？' };
    $('cfmIco').textContent = d.em;
    $('cfmTitle').textContent = d.t;
    $('cfmSub').textContent = d.s;
    var okBtn = $('cfmOk');
    if (okBtn) okBtn.textContent = d.d ? '确认执行' : '确认';
    s.classList.toggle('danger', !!d.d);
    cfmCb = onOk;
    cfmLockScroll(true);
    s.hidden = false;
    haptic('light');
  }
  (function initCfm() {
    var s = $('cfmSheet');
    if (s) {
      var cancel = $('cfmCancel'), mask = $('cfmMask'), ok = $('cfmOk');
      if (cancel) cancel.addEventListener('click', function () { haptic('light'); cfmClose(); });
      if (mask) mask.addEventListener('click', function () { cfmClose(); });
      if (ok) ok.addEventListener('click', function () {
        var cb = cfmCb; cfmClose();
        haptic('medium');
        if (cb) { try { cb(); } catch (e) {} }
      });
    }
    var sw = $('swConfirmCmd');
    if (sw) {
      var paint = function (on) {
        sw.classList.toggle('on', on);
        try { sw.setAttribute('aria-checked', on ? 'true' : 'false'); } catch (e) {}
      };
      paint(cfmEnabled());
      sw.addEventListener('click', function () {
        var on = !this.classList.contains('on');
        paint(on);
        try { localStorage.setItem(CFM_KEY, on ? '1' : '0'); } catch (e) {}
        haptic(on ? 'light' : 'medium');
        toast(on ? '已开启：点控车按钮先弹确认' : '已关闭：点控车按钮直接执行', 'ok');
      });
    }
  })();

  /* skipConfirm：确认后的第二次进来用它绕过弹窗（不要重复弹）。 */
  function sendCmd(action, args, btn, skipConfirm) {
    if (!skipConfirm) {
      cfmAsk(action, function () { sendCmd(action, args, btn, true); });
      return;
    }
    busy(btn, true);
    toast('正在执行：' + (ACT_CN[action] || action) + '…');
    call('cmd', action, JSON.stringify(args || {}));
    /* ★★★ 3.16.76（用户 2026-10-21「手动操作不能有时间限制」）：
       按钮的 busy 标记原来**只靠 onCmd 回调清**（见 onCmd 开头那句 remove('busy')）。
       一旦原生那条链异常/回调丢失，按钮就永久 busy —— 之后每次手动点击都被
       下面 `if (b.classList.contains('busy')) return` **静默吞掉**：
       点了没反应、日志里一条记录都没有，看着就像"手动操作被时间限制了"。
       这里加一道兜底自愈（正常路径 onCmd 早清了，这行不会生效）。
       ⚠ 时长必须 ≥ 蓝牙签名链路最长超时（45 秒）+ 余量：设短了会在旧请求还在跑时
         把按钮放开，用户再点就变成两条链同时抢 GATT（互相踢下线）。 */
    setTimeout(function () { busy(btn, false); }, 50000);
  }

  /* ── ★ 3.16.90 修订版（用户）：控制按钮自定义音效 ──
     音效只分两种：默认（内置 WebAudio 合成「叮」）和自定义（用户从手机挑一段音频，
     原生拷到私有目录、MediaPlayer 播放）。不内置任何其它自定义音效。
     选择与音量存 localStorage（只存本机）：
       qinl_btn_sound     = 'default' | 'custom'
       qinl_btn_sound_vol = 0..100
     ⚠ 长按触发后要**吞掉随后的 click**，否则抬起那一下会把指令发出去 ——
       用 sndLongPress 标志，click 里见到即跳过并清标志。 */
  var SND_DEFAULT = [[1568, 0.02, 0.16, 'sine'], [2093, 0.05, 0.22, 'sine']];
  var sndCtx = null;
  /* ★★★ 3.20.1（用户 2026-10-24：「自定义音效每个按钮用户自定义的时候是要区分开的。
     为什么你现在设置一个自定义，后面的都是一样的」）：**音效按按钮独立保存**。
     根因：原来 key 是全局的 qinl_btn_sound / _vol / _name，原生落盘文件名也是固定的
     (`filesDir/btn_custom_sound`)，后选的直接覆盖先选的 ⇒ 全部按钮共用一个音。
     现在：key 一律加按钮维度 `…::<act>`（act = 按钮的 data-act，如 unlock / lock / trunk_open）；
     没配过的按钮自然回落默认音；拿不到按钮上下文时（老调用点）退回旧的全局 key，保证不倒退。
     ⚠ act 会原样传给原生当文件名后缀 —— 原生侧必须白名单校验，防路径穿越。 */
  var sndCurAct = '';        // 当前正在配置音效的按钮（长按/右键打开面板时写入）
  function sndKey(name, act) {
    var base = (name === 'id') ? 'qinl_btn_sound' : ('qinl_btn_sound_' + name);
    return act ? (base + '::' + act) : base;
  }
  function sndReadLocal(act) {
    try {
      return {
        id: localStorage.getItem(sndKey('id', act)) || 'default',
        vol: Number(localStorage.getItem(sndKey('vol', act)) || 70),
        name: localStorage.getItem(sndKey('name', act)) || ''
      };
    } catch (e) { return { id: 'default', vol: 70, name: '' }; }
  }
  /* ★★★ 3.20.82：优先读原生持久化（不受 WebView localStorage 被系统清空影响）。
     回落 localStorage（旧路径 / 兜底）。 */
  function sndGet(act) {
    if (act === undefined) act = sndCurAct;
    try {
      var n = call('sndLoad', act || '');
      if (n && n !== '{}') {
        var o = JSON.parse(n);
        if (o && (o.id === 'custom' || o.name)) {
          return { id: o.id || 'default', vol: Number(o.vol || 70), name: o.name || '' };
        }
      }
    } catch (e) {}
    return sndReadLocal(act);
  }
  /* ★★★ 3.20.82：把当前 localStorage 里的值镜像到原生持久化，避免 localStorage 被系统清空后丢失。 */
  function sndMirror(act) {
    try { call('sndStore', act || '', JSON.stringify(sndReadLocal(act))); } catch (e) {}
  }
  var MUTE_KEY = 'qinl_mute_all';
  function sndMuted() {
    try { return localStorage.getItem(MUTE_KEY) === '1'; } catch (e) { return false; }
  }

  function sndPlay(act, id) {
    if (sndMuted()) return;                  // ★ 3.20.49：全局静音 ⇒ 试听/点击/自定义音 一律不响
    if (act === undefined) act = sndCurAct;
    var cfg = sndGet(act);
    if (id) cfg.id = id;                     // 传参 = 试听，不覆盖当前偏好
    if (cfg.vol <= 0) return;
    if (cfg.id === 'custom') {
      // 自定义：原生 MediaPlayer 播；没选过文件（miss）回落默认音
      var r = '';
      try { r = call('playBtnSound', act || '', String(cfg.vol)) || ''; } catch (e) {}
      if (r !== 'miss') return;
    } else {
      // ★ 3.20.83：默认音效走**原生铃声流**播官方默认音（与自定义音、自动控车统一走铃声），
      //   不再用 WebView WebAudio 媒体流。原生不可用（老版本/接口缺失）才回落下面的 WebAudio 兜底。
      try {
        var d = call('playDefaultSound', act || '', String(cfg.vol)) || '';
        if (d === 'muted') return;          // 用户已静音：原生不响、前端也不响
        if (d === 'ok') return;             // 原生铃声流已播官方默认音
      } catch (e) {}
    }
    var notes = SND_DEFAULT;
    try {
      if (!sndCtx) sndCtx = new (window.AudioContext || window.webkitAudioContext)();
      if (sndCtx.state === 'suspended') sndCtx.resume();
      var t0 = sndCtx.currentTime, g0 = sndCtx.createGain();
      g0.gain.value = Math.pow(cfg.vol / 100, 1.6) * 0.5;   // 感觉音量近似线性
      g0.connect(sndCtx.destination);
      notes.forEach(function (n) {
        var o = sndCtx.createOscillator(), g = sndCtx.createGain();
        o.type = n[3]; o.frequency.value = n[0];
        var st = t0 + n[1], en = st + n[2];
        g.gain.setValueAtTime(0.0001, st);
        g.gain.exponentialRampToValueAtTime(1, st + 0.008);
        g.gain.exponentialRampToValueAtTime(0.0001, en);
        o.connect(g); g.connect(g0);
        o.start(st); o.stop(en + 0.02);
      });
    } catch (e) {}
  }
  var sndLongPress = false, sndLpTimer = null;
  /* 取某个 act 对应的中文按钮名（面板上告诉用户"现在改的是哪个按钮"） */
  function sndActLabel(act) {
    if (!act) return '';
    var t = '';
    try {
      $$('.ctl[data-act]').forEach(function (x) {
        if (x.dataset.act === act && !t) {
          t = (x.textContent || '').replace(/\s+/g, ' ').trim();
        }
      });
    } catch (e) {}
    return t || act;
  }
  function sndSheetOpen(act) {
    var sh = $('sheetBtnSound'); if (!sh) return;
    sndCurAct = act || '';
    var cur = sndGet(sndCurAct);
    var tg = $('sndTarget');
    if (tg) {
      var nm = sndActLabel(sndCurAct);
      tg.style.display = nm ? '' : 'none';
      tg.textContent = nm ? ('正在设置：' + nm + ' 的音效（各按钮互不影响）') : '';
    }
    var grid = $('sndGrid');
    Array.prototype.forEach.call(grid.querySelectorAll('.snd-item'), function (x) {
      x.classList.toggle('on', x.getAttribute('data-snd') === cur.id);
    });
    var vol = $('sndVol'); if (vol) { vol.value = cur.vol; $('sndVolVal').textContent = cur.vol; }
    sndCustomHintRefresh();
    sh.hidden = false;
  }
  function sndCustomHintRefresh() {
    var el = $('sndCustomName'); if (!el) return;
    var name = '';
    try { name = localStorage.getItem(sndKey('name', sndCurAct)) || ''; } catch (e) {}
    if (name) {
      el.style.display = '';
      el.textContent = '当前自定义音效：' + name + '（再点一次「自定义音效」可更换）';
    } else {
      el.style.display = 'none';
    }
  }
  (function sndBind() {
    var grid = $('sndGrid'); if (!grid) return;
    grid.addEventListener('click', function (ev) {
      var b = ev.target.closest('.snd-item'); if (!b) return;
      var id = b.getAttribute('data-snd');
      var act = sndCurAct;                    // ★ 3.20.1：写入"当前按钮"那一份，别碰别的按钮
      if (id === 'custom') {
        // 打开系统音频选择器；取消（空串）不动当前设置
        var name = '';
        try { name = call('pickSound', act || '') || ''; } catch (e) {}
        if (!name) return;
        try { localStorage.setItem(sndKey('name', act), name); } catch (e) {}
      } else {
        /* ★ 修复「选回默认音效后，自动控车/锁屏卡/通知栏还播旧自定义音」：
           原生那几路播不播自定义音只看 filesDir/btn_custom_sound__<act> 在不在（前端不在场），
           光把 localStorage 的 id 改成 default 文件还在就照样响。
           delBtnSound（3.20.83）让原生删干净：音文件 + BTNSND 持久化的 id/name
           （vol 是面板偏好，保留，重设自定义音时沿用）；
           前端这份 name 也要清，面板顶部「当前自定义音效：xxx」提示才不残留。 */
        try { call('delBtnSound', act || ''); } catch (e) {}
        try { localStorage.removeItem(sndKey('name', act)); } catch (e) {}
      }
      try { localStorage.setItem(sndKey('id', act), id); } catch (e) {}
      sndMirror(act);
      Array.prototype.forEach.call(grid.querySelectorAll('.snd-item'), function (x) {
        x.classList.toggle('on', x === b);
      });
      sndCustomHintRefresh();
      sndPlay(act, id);                       // 试听
    });
    var vol = $('sndVol');
    if (vol) vol.addEventListener('input', function () {
      $('sndVolVal').textContent = vol.value;
      try { localStorage.setItem(sndKey('vol', sndCurAct), vol.value); } catch (e) {}
      sndMirror(sndCurAct);
    });
    if (vol) vol.addEventListener('change', function () {
      /* ★ 3.20.15：音量同步给原生 —— 自动控车/桌面卡片播这个按钮的自定义音时要用 */
      try { call('setBtnSoundVol', sndCurAct, vol.value); } catch (e) {}
      sndPlay(sndCurAct);                     // 松手试听当前音效
    });
    var close = $('btnSndClose');
    if (close) close.addEventListener('click', function () { $('sheetBtnSound').hidden = true; });
  })();

  /* ── HMI 触觉反馈 ── */
  function haptic(type) {
    try { if (call) call('haptic', type || 'light'); } catch(e) {}
  }

  /* ★★★ 3.14.172（用户反馈：「预约时间和蓝牙阈值那个总是触碰到，希望能解决一下」）：
     所有滑动条改为「**长按约 0.35 秒**才能拖动」——
     页面上下滚、手指无意划过滑轨，值都不再被改；长按成功后**震动 + 发光**告诉用户"现在能拖了"，
     松手（且值真的变过）补发一次 `change`，让阈值那条"松手即保存"的原逻辑照旧生效。

     为什么要自己按 x 算值：滑块要设 `pointer-events:none` 才能挡住浏览器原生拖动（否则原生拖动
     会和我们的映射在同一帧各写一次值）；可一旦由外层容器接下手指，后续 pointermove 就**不会**
     再转交给 <input>。所以只能自己算进度写回 `input.value`（它自己会重绘手柄）。

     ⚠ 两个必须记住的点：
       ① 外壳必须带 `no-swipe` —— 否则页面切换的滑页手势会把这里重新当成切页起手点
          （就是 2026-09-29「拖滑轨结果标签页跳走」那个 bug 的翻版）；
       ② 只有**真的动过**才补发 change —— 否则用户长按一下就弹「阈值已保存」，比误触还烦。 */
  function initRangeLocks() {
    var HOLD = 350;          // 长按判定
    var SLOP = 12;           // 长按期间允许的手指抖动（超过就当成"想滚页面"，放弃）
    $$('input[type=range]').forEach(function (inp) {
      if (inp.dataset.rglock) return;
      inp.dataset.rglock = '1';
      var wrap = document.createElement('div');
      wrap.className = 'rglock no-swipe';
      inp.parentNode.insertBefore(wrap, inp);
      wrap.appendChild(inp);

      var timer = null, armed = false, tracking = false, dirty = false, sx = 0, sy = 0;

      function valFromX(x) {
        var r = inp.getBoundingClientRect();
        var ratio = r.width > 0 ? (x - r.left) / r.width : 0;
        if (ratio < 0) ratio = 0;
        if (ratio > 1) ratio = 1;
        var mn = parseFloat(inp.min), mx = parseFloat(inp.max);
        var st = parseFloat(inp.step) || 1;
        var raw = mn + ratio * (mx - mn);
        var v = (st >= 1)
          ? Math.round(raw / st) * st
          : parseFloat((Math.round(raw / st) * st).toFixed(4));
        if (String(v) !== String(inp.value)) {
          inp.value = v;
          inp.dispatchEvent(new Event('input', { bubbles: true }));
          dirty = true;
        }
      }
      function arm() {
        timer = null; armed = true;
        wrap.classList.add('armed');
        /* ★★★ 3.14.178（用户：「界面所有滑轨左右拖的时候会乱跳」）：
           挂上 `dragging` 标记 —— 外部渲染（renderBle / 车况推送）**在这一刻起不许再回写它的值**。
           根因：renderBle 挂在 onBleState（原生蓝牙状态推送，心跳/探针每秒都在推）上，
           里面无条件 `rgEnter.value = en;` —— 用户正拖着，被推来的旧值盖回去 ⇒ 手柄乱跳、
           松手保存的还是旧值。见下方 [setRange]。 */
        inp.dataset.dragging = '1';
        haptic('light');
        /* ★ 长按**只解锁、不改值** —— 手指按在滑轨上不动时，值一个都不许变 */
      }
      function stop(all) {
        if (timer) { clearTimeout(timer); timer = null; }
        if (!all) return;
        if (armed && dirty) inp.dispatchEvent(new Event('change', { bubbles: true }));
        armed = false; tracking = false; dirty = false;
        delete inp.dataset.dragging;      // ★ 拖完（含 pointercancel / 放弃）解除保护
        wrap.classList.remove('armed');
      }
      wrap.addEventListener('pointerdown', function (e) {
        if (e.pointerType === 'mouse' && e.button !== 0) return;
        stop(true);
        tracking = true; sx = e.clientX; sy = e.clientY;
        // 捕获指针：手指滑出滑轨再抬起也收得到 pointerup，不会卡在"拖着"的状态
        try { wrap.setPointerCapture(e.pointerId); } catch (_e) {}
        timer = setTimeout(arm, HOLD);
      });
      wrap.addEventListener('pointermove', function (e) {
        if (!tracking) return;
        if (!armed) {
          // 长按还没到时间手指就动了 → 用户其实想滚页面，放弃
          if (Math.abs(e.clientX - sx) > SLOP || Math.abs(e.clientY - sy) > SLOP) stop(true);
          return;
        }
        if (e.cancelable) e.preventDefault();
        valFromX(e.clientX);
      });
      wrap.addEventListener('pointerup', function () { stop(true); });
      wrap.addEventListener('pointercancel', function () { stop(true); });

      /* ★ 最后一步才关掉原生拖动 —— 万一上面任何一步抛错，滑块仍退回"原生可拖"，
         绝不会出现"永远调不动值"的死状态（缺前置条件要给恢复路径，别把用户丢进死局）。 */
      inp.style.pointerEvents = 'none';
    });
  }

  /* ★★★ 3.14.178：**滑块值统一从这里回写**（禁止再直接 `$('rgX').value = v`）。
     规则一句话：**用户正在拖的那一根，外部一个字都不许改**。
     判定靠 [initRangeLocks] 挂在元素上的 `dataset.dragging`：
       · `=='1'` → 用户在长按/拖动中 → 值 + 标签**全部跳过**（连标签也不写，
         否则会看到"手柄在我手上、数字却显示旧值"这种自相矛盾的画面）；
       · 其余情况（普通渲染 / 车况推送 / 切页加载）→ 照常写入。
     ⚠ 拖动结束（pointerup / pointercancel）后 `dragging` 即被删除，
       原生随后推来的新状态能正常回显，不会把滑块永久"冻"在用户手上。 */
  function setRange(id, v, labelId) {
    var inp = $(id);
    if (!inp) return false;
    if (inp.dataset.dragging === '1') return false;
    inp.value = v;
    if (labelId) { var el = $(labelId); if (el) el.textContent = v; }
    return true;
  }

  /* ★ 3.20.15（用户「统一音效」）：把各按钮的音量偏好批量同步给原生 ——
     自动控车/桌面卡片播自定义音时前端不在场，原生按 btnsnd.vol.<act> 取音量。
     每次进界面同步一次（存量用户升级后第一次打开即对齐；约 10 次 call，零负担）。 */
  (function syncBtnSoundVols() {
    try {
      $$('.ctl[data-act]').forEach(function (b) {
        var a = b.dataset.act; if (!a) return;
        call('setBtnSoundVol', a, String(sndGet(a).vol));
      });
    } catch (e) {}
  })();

  $$('.ctl[data-act]').forEach(function (b) {
    b.addEventListener('click', function () {
      if (sndLongPress) { sndLongPress = false; return; }   // ★ 3.16.90：长按后的抬起不发指令
      if (b.classList.contains('busy')) return;
      haptic('medium');
      /* ★★★ 3.20.56（用户 2026-10-29：「首页卡片开启确认选项后，音效应该在确认后发出，
         取消后不发出」）：
         原来这行 `sndPlay` 写在 `sendCmd` 之前 —— 确认框刚弹出来就已经响过一声，
         点「取消」照样响。声音跟"到底执行没执行"完全脱钩，等于在骗人。
         现在音效挂在**确认结果**上：确认才播，取消一声不响。
         ⚠ sendCmd 这里直接传 skipConfirm=true：确认已经在下面做过了，
           不能再让它弹第二次（cfmAsk 里那种"确认后又弹一遍"的递归就是这么来的）。 */
      var act = b.dataset.act;
      /* ★★★ 3.21.16（用户 2026-11-04「点一下有个音效 执行完后又有一个音效 这样显得音效很重复
         / 点击后发送成功是成功音效，失败是失败音效」）：
         点击**不再出声**，整条按钮的音效只留给结果 ——
           成功 → 该按钮自定义音（配了才播）/ 官方成功音
           失败 → 官方失败音（始终能听出"没成"）
         之前这里 `sndPlay(act)` 播的是"点击音"（默认模式下就是该动作的官方音），
         动作结束 `ActionFeedback.report` 又播一次结果音 ⇒ 默认音模式下必然是两声。
         ⚠ 试听（音效面板里点一下）仍然走 sndPlay，不受影响。 */
      var go = function () { sendCmd(act, {}, b, true); };
      if (cfmEnabled()) cfmAsk(act, go); else go();
    });
    /* HMI: 触摸开始即反馈，不等点击完成 */
    b.addEventListener('touchstart', function () { haptic('light'); }, {passive:true});
    /* ★ 3.16.90：长按 0.55s 弹「按钮音效」面板（touch 与鼠标都支持） */
    var lpStart = function () {
      sndLpTimer = setTimeout(function () {
        sndLongPress = true;
        haptic('medium');
        sndSheetOpen(b.dataset.act);          // ★ 3.20.1：带上按钮维度
      }, 550);
    };
    var lpCancel = function () { if (sndLpTimer) { clearTimeout(sndLpTimer); sndLpTimer = null; } };
    b.addEventListener('touchstart', lpStart, {passive:true});
    b.addEventListener('touchmove', lpCancel, {passive:true});
    b.addEventListener('touchend', lpCancel, {passive:true});
    b.addEventListener('touchcancel', lpCancel, {passive:true});
    b.addEventListener('contextmenu', function (e) {        // 桌面右键 = 长按等价入口
      e.preventDefault(); sndSheetOpen(b.dataset.act);
    });
    b.addEventListener('mousedown', lpStart);
    b.addEventListener('mouseup', lpCancel);
    b.addEventListener('mouseleave', lpCancel);
  });

  /* 空调 */
  var acTemp = $('acTemp');
  /* ★★★ 3.21.79（用户「温度没有记忆」）：滑条值存 localStorage，重进页面回显。
     车端当前设定温度不回写滑条 —— 那是「车在用什么」，滑条是「下次开空调想用什么」，两者混一起
     会被车端值悄悄改掉用户选的值。 */
  try {
    var _mt = parseInt(localStorage.getItem('qinl_ac_temp') || '', 10);
    if (_mt >= 16 && _mt <= 30) acTemp.value = _mt;
  } catch (e) {}
  try { $('acTempVal').textContent = acTemp.value; } catch (e) {}
  acTemp.addEventListener('input', function () {
    $('acTempVal').textContent = acTemp.value;
    try { localStorage.setItem('qinl_ac_temp', String(acTemp.value)); } catch (e) {}
  });

  /* ★★★ 3.15.40（用户 2026-10-10）：「取消空调风量功能」—— 风量变量/滑轨整块删除。
     历史备注（防以后误加回来）：比亚迪协议层**不可写**风量
     （云端开空调参数集固定 5 键、蓝牙 cmd=3 帧无风量位），原滑轨也只做本机记录。 */

  // ★ 2026-09-26：持续时长（分钟）取值 + 选中交互。
  //   立即开启、预约开启两种模式都会带上这个值（对应云端 timeSpan）。
  function acDurVal() {
    // ★ 2026-09-26 修复「选了时长但按钮文案不跟着变」：
    //   $ 是 getElementById 的包装，**只认纯 id、不认选择器** ——
    //   原先写成 $('#chipDur .chip.active') 会恒返回 null，导致永远回退到默认 20 分。
    var a = $$('#chipDur .chip.active')[0];
    return a ? Number(a.dataset.v) : AC_RUN_MIN;
  }
  $$('#chipDur .chip').forEach(function (c) {
    c.addEventListener('click', function () {
      $$('#chipDur .chip').forEach(function (x) { x.classList.remove('active'); });
      c.classList.add('active');
      syncAcUI();
    });
  });

  /* ★★★ 3.15.40：风量本机记录（WIND_KEY / acLastWind / acSaveWind / 事件绑定）随功能删除。 */

  /* ★★★ 3.15.40（用户 2026-10-10）：「取消空调预约功能」—— 预约时间滑条及其换算/回显
     （acTime / fmtOffset / acTimeMin / renderTimeLabel / markPastSlots / acBookInfo）全部删除，
     只保留「直接开启空调」。 */

  function pad2(n) { return (n < 10 ? '0' : '') + n; }

  /** 统一刷新空调卡片文案：副标题 / 提示行 / 开启按钮（★ 3.15.40 去掉预约分支）。 */
  function syncAcUI(b) {
    b = b || lastBrief || {};

    var dur = acDurVal();
    var sub = $('acSub');
    if (sub) {
      if (b.air_on === true) {
        sub.textContent = '运行中' + (b.ac_set_temp != null ? ' · 设定 ' + fmtNum(b.ac_set_temp) + '℃' : '');
      } else {
        sub.textContent = '点「开启」立即启动 · 运行 ' + dur + ' 分钟';
      }
    }

    // 时长必须显式可见 —— 提示语和按钮文案都要带上它，让用户知道"会吹多久"。
    var tip = $('acBookTip');
    if (tip) tip.textContent = '立即开启，运行 ' + dur + ' 分钟后自动停止';

    var on = $('btnAcOn');
    if (on) on.textContent = '立即开启 · ' + dur + ' 分';

    // ★ 2026-09-26 新增：空调状态一览（开关 / 车内温度 / 车外温度）。
    //   · 车辆熄火时官方接口把 air_run_state / temp_in_car 一律返回 null
    //     ⇒ 如实写「状态未上报」，**不写「已关闭」**（那是编数据）。
    //   · ★ 3.15.40：风量、设定温度已不在 hero 行重复（风量功能已删）。
    var live = $('acLive'), liveTxt = $('acLiveTxt');
    if (live && liveTxt) {
      var run = b.air_on === true;
      var seg = [];
      seg.push(run ? '运行中' : (b.air_on === false ? '已关闭' : '状态未上报'));
      if (b.in_car_temp != null) seg.push('车内 ' + fmtNum(b.in_car_temp) + '℃');
      if (b.out_car_temp != null) seg.push('车外 ' + fmtNum(b.out_car_temp) + '℃');
      liveTxt.textContent = seg.join(' · ');
      live.classList.toggle('on', run);
    }
  }

  /* ═══════════ 控制日志（★ 2026-09-29 用户要求）═══════════
     台账**原生持久化**（SharedPreferences），杀进程/重启都还在：
       · 控制日志：每次控车（蓝牙 / 云端）记一条，含通道、结果、耗时
     JS 这里只负责渲染与按钮回调，数据一律向原生要。
     （★ 3.15.40：原「空调预约台账」随「取消空调预约功能」一并删除。） */

  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"]/g, function (c) {
      return ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' })[c];
    });
  }

  /* ★★★ 3.15.40：fmtAcTime / renderAcBooks / loadAcBooks（空调预约台账渲染）随功能删除。 */

  /* ★ 3.16.90（用户）：蓝牙控制与云端兜底的日志分开 —— 顶部筛选（全部/蓝牙/云端/未执行） */
  var cmdLogFilter = 'all';
  (function bindCmdLogFilter(){
    var row = document.getElementById('cmdLogFilterRow');
    if (!row) return;
    row.addEventListener('click', function (ev) {
      var b = ev.target.closest('.seg-btn');
      if (!b) return;
      cmdLogFilter = b.getAttribute('data-clf') || 'all';
      Array.prototype.forEach.call(row.querySelectorAll('.seg-btn'), function (x) {
        x.classList.toggle('on', x === b);
      });
      loadCmdLog();
    });
  })();

  /** 控制日志（设置页）—— 拉一次原生台账再渲染 */
  function loadCmdLog() {
    renderCmdLog(json(call('cmdLog'), []) || []);
  }

  /** ★ 3.20.66：渲染台账。抽出来是为了让原生 push('onCmdLog') 直接带数据进来，
      不必再走一次 call('cmdLog')（桌面卡/媒体卡点完，面板里要立刻能看到）。 */
  function renderCmdLog(arr0) {
    var arr = arr0;
    if (cmdLogFilter === 'ble') arr = arr0.filter(function (it) { return String(it.via || '').indexOf('蓝牙') >= 0; });
    else if (cmdLogFilter === 'cloud') arr = arr0.filter(function (it) { return String(it.via || '').indexOf('云端') >= 0; });
    else if (cmdLogFilter === 'skip') arr = arr0.filter(function (it) { return it.ok !== true && it.skipped === true; });
    var box = $('cmdLogList'), cnt = $('cmdLogCnt');
    if (!box) return;
    if (cnt) cnt.textContent = arr.length ? (arr.length + ' 条' + (cmdLogFilter !== 'all' ? (' / 共 ' + arr0.length) : '')) : '';
    if (!arr.length) {
      box.innerHTML = '<div class="cmdlog-empty">还没有控车记录 —— 执行一次控车后这里会自动记一笔</div>';
      return;
    }
    box.innerHTML = '';
    arr.slice(0, 60).forEach(function (it) {
      var t = new Date(Number(it.ts) || Date.now());
      var tstr = pad2(t.getMonth() + 1) + '-' + pad2(t.getDate()) + ' ' +
                 pad2(t.getHours()) + ':' + pad2(t.getMinutes()) + ':' + pad2(t.getSeconds());
      var isBle = String(it.via || '').indexOf('蓝牙') >= 0;
      var isSkip = String(it.via || '').indexOf('未执行') >= 0;   // ★ 3.16.14：被门槛挡下（灰）
      /* ★★★ 3.15.19（#230，用户 2026-10-10「云端解锁其实是成功的，但状态返回显示的是失败」）：
         台账结果**三态**，不再是二态 ——
           · ok=true            → 成功（绿）；
           · ok=false+uncertain → **未确认**（黄）＝ 指令已下发、只是没等到车端执行确认；
           · ok=false           → 真失败（红）。
         `uncertain` 由原生侧写入（CmdLogStore.Item.uncertain）：
           云端链路 = 「已受理但 remoteControlResult 没回终态」；
           蓝牙链路 = 「指令已发出、车机未回执」的幂等静默（如非锁车态点启动）。
         老记录没有这个键 ⇒ unc=false ⇒ 还是走原来的红/绿，不影响历史台账。 */
      /* ★★★ 3.16.14（用户 2026-10-16：「如果被挡了，为什么被挡的 控车日志里面应该有显示才对吧？」）：
         台账结果**四态** ——
           · ok=true            → 成功（绿）
           · skipped=true       → **未执行**（灰）＝ 本该动作、但被门槛挡下，压根没发起控车
           · ok=false+uncertain → 未确认（黄）＝ 指令已下发、只是没等到车端执行确认
           · ok=false           → 真失败（红）
         `skipped` 由原生侧写入（CmdLogStore.Item.skipped）：
           服务重建静默期 / 车况门控 / 锁车冷却 / 临时下车豁免 / 开关关闭 / 云端冷却与状态未变…
         ⚠ skipped 必须排在 uncertain 之前判断 —— 被挡的记录 ok=false，但语义是"没做"、
           不是"没等到回执"，混了就又变成用户看不懂的"失败"。
         老记录没有这个键 ⇒ skp=false ⇒ 仍是原来的红/绿/黄，不影响历史台账。 */
      var unc = (it.ok !== true) && (it.uncertain === true);
      var skp = (it.ok !== true) && (it.skipped === true);
      var row = document.createElement('div');
      row.className = 'cmdlog-row' + (it.ok ? '' : (skp ? ' skip' : (unc ? ' unc' : ' bad')));
      // ★ 3.14.113：详情行 = 返回值 + 信号值 + 手机状态 + 用时（用户要求）
      var meta = [];
      if (it.rssi) meta.push('信号 ' + it.rssi + ' dBm');
      if (it.phone) meta.push('手机' + esc(it.phone));
      if (it.cost) meta.push((Number(it.cost) / 1000).toFixed(1) + 's');
      row.innerHTML =
        '<div class="cl-l"><div class="cl-t">' + tstr + '</div>' +
          '<div class="cl-m"><b>' + esc(it.cn || it.action) + '</b></div></div>' +
        '<div class="cl-r">' +
          (it.trigger ? '<span class="cl-trig">' + esc(it.trigger) + '</span>' : '') +
          '<span class="cl-via ' + (isSkip ? 'skip' : (isBle ? 'ble' : 'cloud')) + '">' + esc(it.via || '未知') + '</span>' +
          '<span class="cl-res">' + (it.ok ? '成功' : (skp ? '未执行' : (unc ? '未确认' : '失败'))) + '</span>' +
        '</div>' +
        '<div class="cl-d">' + esc(it.detail || '') +
          (meta.length ? ('<span class="cl-meta"> · ' + meta.join(' · ') + '</span>') : '') + '</div>';
      box.appendChild(row);
    });
  }

  // 日志/台账按钮：绑在初始化区，切到设置页才调也来得及（与 showPage 里的加载互补）
  var _clRf = $('btnCmdLogRefresh');
  if (_clRf) _clRf.addEventListener('click', function () { loadCmdLog(); toast('控制日志已刷新'); });
  var _clCl = $('btnCmdLogClear');
  if (_clCl) _clCl.addEventListener('click', function () {
    call('cmdLogClear');
    loadCmdLog();
    toast('控制日志已清空');
  });

  /* ═══════════ ★★★ 3.16.42（用户 2026-10-18）导出诊断包 ═══════════
     一次导出 = ① 日志正文（含用户改过的设置 + 全部参数 + 每项说明）② 示波器**当前画面**。
     图直接取 canvas 的 toDataURL —— 所见即所得，不重画、不截屏 WebView，
     双指缩放后的视窗 / 阈值线 / 触发竖线一个不差。

     ⚠ 图是当字符串穿过 @JavascriptInterface 的：超过阈值就降级成 JPEG。
       纯 PNG 的线图约 100~300KB，正常不会触顶；触顶说明屏很大/缩得很远。 */
  function diagScopeMeta() {
    var st = lastBleSt || {};
    var spanMs = scopeViewSpan;
    var t1 = scopeViewEnd || Date.now();
    var t0 = t1 - spanMs;
    var vis = 0, gaps = 0;
    for (var i = 0; i < scopeBuf.length; i++) {
      var p = scopeBuf[i];
      if (!p || typeof p.t !== 'number' || p.t < t0 || p.t > t1) continue;
      if (p.raw === 0 || p.filt === 0) gaps++;
      else vis++;
    }
    var cv = $('scopeCanvas');
    var trendOn = !!st.nearTrend;
    return {
      spanTxt: scopeFmtDur(spanMs),
      viewSpanMs: Math.round(spanMs),
      t0: Math.round(t0),
      t1: Math.round(t1),
      top: SCOPE_TOP,
      bot: SCOPE_BOT,
      enter: (st.rssiEnter != null ? st.rssiEnter : -70),
      exit: (st.rssiExit != null ? st.rssiExit : -80),
      trendTxt: trendOn
        ? ('开（形状 + 位置：窗内要持续走近，位置还要到进入阈值线；'
            + '开了口袋遮挡补偿时，这道位置门会按学到的遮挡量放宽，最多 8dB）')
        : '关（只走固定阈值：判定值上穿进入阈值线即解锁）',
      points: scopeBuf.length,
      visible: vis,
      gaps: gaps,
      cw: cv ? cv.width : 0,
      ch: cv ? cv.height : 0,
      dpr: window.devicePixelRatio || 1,
      liveRssi: (st.rssiFilt != null ? (Math.round(st.rssiFilt) + ' dBm') : '--'),
      state: st.state || '--',
      note: '可见点数 = 视窗内的采样/保持点；断档标记 = 原生在≥5秒无新帧时插入的断线点（曲线在此断开）'
    };
  }

  function exportDiag() {
    var btn = $('btnExportDiag'), hint = $('diagExportHint');
    var cv = $('scopeCanvas'), png = '';
    /* 只在「确实画过」的情况下带图：
       · canvas 默认尺寸是 300×150，没被 renderScope 撑开过就是一张空白小图，导出去反而误导；
       · scopeBuf 为空 = 一次都没采到，也没有画的东西。 */
    if (cv && cv.width > 400 && cv.height > 150 && scopeBuf.length > 0) {
      try { png = cv.toDataURL('image/png'); } catch (e) { png = ''; }
      if (png && png.length > 3500000) {
        try { png = cv.toDataURL('image/jpeg', 0.92); } catch (e) {}
      }
    }
    if (btn) { btn.disabled = true; btn.textContent = '导出中…'; }
    if (hint) hint.textContent = '正在打包（日志可能上千行，稍等几秒）…';
    /* 让按钮文字先上屏，再做同步重活（读日志 + 拆图 + 打 zip 都在原生侧同步跑） */
    setTimeout(function () {
      var meta = JSON.stringify(diagScopeMeta());
      var r = json(call('exportDiag', png, meta), null);
      if (btn) { btn.disabled = false; btn.textContent = '📤 导出诊断包'; }
      if (!r || Number(r.ok) !== 1) {
        var why = (r && r.err) ? r.err : '原生没返回结果（可能被系统拦了）';
        if (hint) hint.textContent = '导出失败：' + why;
        toast('诊断包导出失败');
        return;
      }
      if (hint) {
        /* ★ 3.16.66：主交付位置改成 /sdcard/Download/；published=0 = 公共目录写不进去，
           原生已回退到沙盒，这里如实说，不谎报"在下载目录里"。 */
        var where = Number(r.published) > 0
          ? (' → ' + r.dir)
          : (' → ' + r.dir + '（公共下载目录写不进去，已存沙盒）');
        hint.textContent = '已导出 ' + (r.kb || 0) + ' KB' + where +
          (r.png ? '' : '（这次没有示波器画面：先打开蓝牙页让它画一屏再导出）');
      }
      toast('诊断包已生成，选一个发送');
    }, 30);
  }
  var _bED = $('btnExportDiag');
  if (_bED) _bED.addEventListener('click', exportDiag);

  /* ═══════════════════════════════════════════════════════════════════
     ★★★ 3.16.62：无障碍保活（照抄 DriveLinkPro v1.4.1 的核心手段）
     「开关打开了」≠「服务在跑」—— 两个状态分开显示，避免用户以为开了就生效。
     ═══════════════════════════════════════════════════════════════════ */
  (function initA11y() {
    var btn = $('btnA11y'), hint = $('a11yHint');
    if (!btn) return;

    function refresh() {
      var s = json(call('a11yState'), null) || {};
      var on = !!s.enabled, run = !!s.running;
      if (on && run) {
        hint.innerHTML = '<b style="color:#2e7d32">已生效</b>：被清理后台后会由系统主动拉起。' +
          '我们只挂了一个 1×1 的隐形窗口，<b>不读取任何屏幕内容</b>。';
        btn.textContent = '已开启';
      } else if (on && !run) {
        hint.innerHTML = '<b>开关已开，但服务当前没连上</b> —— 系统通常会在几秒内重启它；' +
          '一直这样就在系统设置里关掉再重新打开一次。';
        btn.textContent = '查看';
      } else {
        hint.innerHTML = '当前<b>未开启</b>。这是所有保活手段里最抗杀的一条（被清后台后由系统主动拉起）。' +
          '开启后系统会提示「可查看屏幕内容」—— 我们<b>不读屏幕</b>，只挂一个 1×1 隐形窗口。';
        btn.textContent = '开启无障碍保活';
      }
    }

    btn.addEventListener('click', function () {
      call('openA11y');
      setTimeout(refresh, 1200);
    });

    refresh();
    document.addEventListener('visibilitychange', function () {
      if (!document.hidden) refresh();
    });
    window.addEventListener('focus', refresh);
  })();


  // ★★★ 3.15.40：预约时间滑条已删 ⇒ 不再绑滑条事件、不再每分钟刷标签。
  syncAcUI();

  $('btnAcOn').addEventListener('click', function () {
    // 「取消空调预约功能」后只保留**直接开启**（remoteMode=4 / OPENAIR）。
    // 官方权威参数集固定 5 键 {copilotSettingTemp, mainSettingTemp, cycleMode, remoteMode, timeSpan}。
    sendCmd('ac_on', {
      temp: acTemp.value,
      min: acDurVal()
    }, this);
  });
  $('btnAcOff').addEventListener('click', function () { sendCmd('ac_off', {}, this); });
  /* ★ 3.14.61（用户：「开空调我不需要蓝牙开启蓝牙关闭这两个按钮」）：
     3.14.60 在这里挂的 ⚡ 纯蓝牙两个按钮已整块删除。
     开/关空调现在只有上面两个按钮 —— 与其余车控按钮同语义：**蓝牙优先，失败自动走云端**。 */


  /* ═══════════ 蓝牙 ═══════════ */
  // ★ 2026-09-26 修复（用户报「远近距离一直显示未知」）：
  //   BleScanService.proximityState 是**中文**（"靠近"/"远离"/"安全区域"），
  //   而这张映射表原来只有英文键 → 永远查不到 → 界面恒显示"未知"。
  //   中英两套键都放上，谁改都不会再断。
  // ★ 3.14.30（用户：「老在状态栏/锁屏/界面显示个未知，能不能改成安全区域」）：
  //   UNKNOWN 一律显示「安全区域」—— 还没判定出靠近/远离，就是「没触发任何动作的区域」。
  /* ★★★ 3.15.95 修：通道稳定态 4 个声明在 3.15.94 UI 重构中被误删
     （renderBle → stableChannel 一调用就 ReferenceError）。按 3.15.90 原版补回。 */
  var CHAN_STABLE_MS = 2000;
  var chanShown = null;        // 当前「已坐实」、真正显示出来的值
  var chanCand = null;         // 正在观察的候选值
  var chanCandSince = 0;       // 候选值本轮连续出现的起始时刻

  function stableChannel(rawIsBle, now) {
    if (chanShown === null) { chanShown = rawIsBle; chanCand = rawIsBle; chanCandSince = now; return chanShown; }
    if (rawIsBle === chanShown) {           // 又回到当前值 ⇒ 候选作废（这一抖不算数）
      chanCand = rawIsBle; chanCandSince = now;
      return chanShown;
    }
    if (rawIsBle !== chanCand) {            // 换了个新候选 ⇒ 重新计时
      chanCand = rawIsBle; chanCandSince = now;
      return chanShown;
    }
    if (now - chanCandSince >= CHAN_STABLE_MS) chanShown = rawIsBle;   // 连续坐满 ⇒ 切换
    return chanShown;
  }

  /* ★★★ 3.15.95 修：loadBle 在 3.15.94 UI 重构中被误删（boot:3003 调用处 ReferenceError
     → 顶层 IIFE 中断 → 示波器/采样卡/阈值拖动全部没初始化，采样卡永远「读取中」）。
     重建最小等效版：拉一次 bleState → renderBle（回显已全在 renderBle 里）。 */
  /* ★★★ 3.15.95 修：lastBleSt 也在 UI 重构中被删 —— 严格模式下 renderBle 第一行
     `lastBleSt = st` 抛 ReferenceError。在 loadBle 前补回声明（同一 IIFE 顶层作用域）。 */
  var lastBleSt = null;

  function loadBle() {
    var st = json(call('bleState'), {}) || {};
    try { renderBle(st); } catch (e) { warn('loadBle', e); }
    try { renderSound(st); } catch (e2) {}
  }

  /* ═══════════════════════════════════════════════════════════════════════════
     ★★★ 3.16.12（用户 2026-10-16「只保留媒体蓝牙抑制开关。**如果媒体蓝牙已连接，
       就不执行自动解锁**，这样不就好了吗？」）
     设置页「控车设置」卡里那一行：开关 + 车机媒体蓝牙绑定区。
     · 开关默认关；开 → 判据 = 媒体蓝牙(A2DP/HFP)连接态（不再读任何信号、不再有阈值）；
     · 绑定选的是**系统已配对**的经典蓝牙设备（先在系统蓝牙里跟车机配好「媒体音频 A2DP」）。
     ═══════════════════════════════════════════════════════════════════════════ */
   function renderBtSup(st) {
     if (!st) st = {};
     /* ★★★ 3.21.79（用户「通话单独做按钮，和解锁上锁抑制选项分开」）：
        通话 = 独立开关（判据认 HFP，上面各条同时生效）；
        媒体抑制 = 只剩 解锁 / 上锁 两颗选择按钮（多选），角标只汇总这两颗。 */
     var u = (st.mediaSupUnlock === true), l = (st.mediaSupLock === true), h = (st.mediaHfpOn === true);
     var swH = $('swBtHfp');
     if (swH) swH.classList.toggle('on', h);
     var seg = $('btSupSeg');
     if (seg) {
       var bs = seg.querySelectorAll('.seg-btn');
       for (var i = 0; i < bs.length; i++) {
         var k = bs[i].getAttribute('data-sup');
         bs[i].classList.toggle('on', (k === 'unlock' && u) || (k === 'lock' && l));
       }
     }
     var tag = $('tagBtSup');
     if (tag) {
       var sel = [];
       if (u) sel.push('解锁');
       if (l) sel.push('上锁');
       tag.textContent = sel.length ? sel.join('·') : '关';
     }
    var bd = $('btSupBound');
    if (bd) {
      bd.textContent = st.mediaBound
        ? ((String(st.mediaBoundName || '').trim() || '(未命名)') + ' · ' + st.mediaBound)
        : '未绑定';
    }
    /* 两路分开报 —— 「媒体音频」「通话音频」各自的链路状态是事实，与开关无关。 */
    var cn = $('btSupConn');
    if (cn) cn.textContent = !st.mediaBound ? '--' : (st.mediaA2dp ? '已连接' : '未连接');
    var ch = $('btSupConnHfp');
    if (ch) {
      var t = !st.mediaBound ? '--' : (st.mediaHfp ? '已连接' : '未连接');
      // 连着但开关关着 ⇒ 明说"不参与判定"，否则用户会以为抑制没生效是 bug。
      if (st.mediaBound && st.mediaHfp && st.mediaHfpOn !== true) t += '（开关关着，不参与判定）';
      ch.textContent = t;
    }
  }

  /** 已配对经典蓝牙列表（点一下即绑定）。 */
  function renderBtList() {
    var box = $('btSupList'); if (!box) return;
    var arr = json(call('carBtPaired'), []) || [];
    box.innerHTML = '';
    if (!arr.length) {
      var h = document.createElement('div');
      h.className = 'hint';
      h.textContent = '没读到已配对设备。请先到系统蓝牙里把手机与车机配成「媒体音频(A2DP)」，再回来点。';
      box.appendChild(h);
      return;
    }
    arr.forEach(function (d) {
      var btn = document.createElement('button');
      btn.className = 'btn btn-ghost';
      btn.style.cssText = 'display:block;width:100%;margin:6px 0;text-align:left;font-size:13px';
      btn.textContent = (d.name || '(未命名)') + (d.bound ? ' · 已绑定' : '') +
        (d.connected ? ' · 已连接' : '') + '   ' + d.mac;
      btn.addEventListener('click', function () {
        try { call('carBtBind', d.mac, d.name || ''); } catch (e) {}
        toast('已绑定车机媒体蓝牙：' + (d.name || d.mac), 'ok');
        if ($('btSupList')) $('btSupList').hidden = true;
        try { renderBtSup(json(call('bleState'), {}) || {}); } catch (e) {}
      });
      box.appendChild(btn);
    });
  }

  /* ★★★ 3.20.62（用户 2026-10-29 23:24「加入口袋遮挡自动调节信号值功能」）：
     开关 + 补偿量 + 实时态。
     · 开关 → advSet pocket.enable（原生 PocketSense.offsetDb 第一句就查它）
     · 补偿量 → advSet pocket.offsetDb（0 = 自动学，1~25 = 固定）
     · 实时态 → bridge pocketState()：在不在兜里 / 现在下移了多少 dB / 学到的衰减是多少
     ⚠ 不要把"当前生效的补偿"写进阈值输入框：阈值是基准值，补偿是运行时叠加的，
       两者混一起会让用户改完阈值下次进兜又被改回去。 */
  (function initPocket() {
    var sw = $('swPocket'), inp = $('pocketOffsetIn');
    if (!sw) return;
    var swU = $('swPocketUnlockOnly');   // ★★★ 3.20.76：仅解锁开关（默认关）

    /* ⚠ 必须读 _advDumpLast（onAdvParams 回推的缓存），不能 call('advParams') ——
       那个桥方法是 void，返回值取不到任何东西，会让人以为"参数没生效"。 */
    function advOf(key) {
      var r = json(_advDumpLast, {}) || {};
      var v = null;
      (r.groups || []).forEach(function (g) {
        (g.items || []).forEach(function (it) {
          if (it && it.key === key && it.value != null) v = it.value;
        });
      });
      return v;
    }

    function isOn() { return sw.classList.contains('on'); }

    /* ★★★ 3.20.72（用户反馈「口袋补偿按钮关闭不了」）：
       原来这个开关的视觉只在两个地方变 —— boot() 一次、点一下一次。而 boot() 跑的时候
       `_advDumpLast` 还是 null（advParams 是异步回推的），只能按默认值"开"画一遍；
       回推回来后 **没有任何代码把视觉同步回真值** ⇒ 真值明明是 0，界面还是"开"，
       用户点一下变关、再进一次页面又变开，看起来就是"关不掉"。

       现在：① paint() 每次都用原生 prefs 的真值校准视觉（3 秒一次，回推后也会触发）；
            ② 用户刚点完的 3 秒内，如果真值还没变成他点的那个，就**不抢**视觉
               （桥是异步的，抢了就会出现"点了闪一下又弹回去"）。 */
    var pendEn = null, pendAt = 0;
    var pendOff = null, pendAtOff = 0;   // ★ 3.20.72：补偿量输入框的异步回推保护（同 pendEn）

    function syncSw() {
      var en = advOf('pocket.enable');
      if (en == null) return;                       // 参数还没回推，别拿默认值乱改
      var want = (String(en) === '1' || String(en).toLowerCase() === 'true');
      if (pendEn != null) {
        if (String(en) === pendEn) { pendEn = null; }          // 真值已跟上，解除保护
        else if (Date.now() - pendAt < 3000) { return; }        // 还在路上，先别覆盖
        else { pendEn = null; }                                 // 超时：以真值为准
      }
      sw.classList.toggle('on', want);
      // ★★★ 3.20.76：仅解锁开关的真值校准（默认关）
      if (swU) {
        var uo = advOf('pocket.unlockOnly');
        if (uo != null) swU.classList.toggle('on', (String(uo) === '1' || String(uo).toLowerCase() === 'true'));
      }
    }

    function paint() {
      syncSw();
      var p = json(call('pocketState'), {}) || {};
      var avail = Number(p.avail || 0) === 1;
      var inPocket = Number(p.on || 0) === 1;
      var off = Number(p.offset || 0);
      var learn = Number(p.learn || 0);
      var box = $('pocketVal');
      if (box) {
        if (!avail) {
          /* ★★★ 3.20.94（用户 2026-11-04「我手机有硬件，你没申请权限反倒说手机不支持」）：
             不再一句话糊过去。按原生探针给出**真实原因**：
               · 0 个传感器 ⇒ 系统级「传感器已关闭」（Android 12+ 开发者选项 / ROM 屏蔽）
               · 有传感器但没有距离/光感 ⇒ 硬件真没有
               · 有、但注册被拒 ⇒ 后台限制 / 省电策略
             ⚠ 这两个传感器在 Android 上本来就不需要任何权限，不能拿"没权限"当解释。 */
          var pr = json(p.probe || '{}', {}) || {};
          var all = Number(pr.all || 0);
          var why = pr.why || p.state || '';
          if (Number(pr.probed || 0) !== 1) {
            box.textContent = '正在探测传感器…（后台服务未就绪时最长等 15 秒）';
          } else if (all === 0) {
            box.textContent = '系统把传感器关了（Android 12+「传感器已关闭 / Sensors off」或 ROM 屏蔽）。到系统设置里打开后回来，这边 15 秒内自动恢复。';
          } else if (!pr.proxName && !pr.lightName) {
            box.textContent = '本机 ' + all + ' 个传感器里没有距离/光感（硬件没有或驱动未暴露），本功能不生效。';
          } else {
            box.textContent = why || '距离/光感存在但拿不到数据（被后台限制或省电策略拦了），本功能暂不生效。';
          }
        } else if (!isOn()) {
          box.textContent = '已关闭：判定按原阈值' + (p.state ? ('（' + p.state + '）') : '');
        } else if (inPocket) {
          box.textContent = '口袋中：阈值整体下移 ' + off + ' dB（进/离同时下移，迟滞带宽不变）';
        } else {
          box.textContent = '未在口袋：补偿 0 dB' +
            (learn > 0 ? ('｜学到的遮挡衰减 ' + learn + ' dB') : '｜还没学到，暂用默认 10 dB');
        }
      }
      if (inp && document.activeElement !== inp) {
        var raw = advOf('pocket.offsetDb');
        if (raw != null) {
          // ★ 3.20.72：刚通过 advSet 提交后，原生回推 _advDumpLast 是异步的，
          //   这 3 秒内缓存里还是旧值（常是 0）。若直接用旧值覆盖输入框，用户刚输的数
          //   会被冲成 0 —— 体感就是「一输入就被强制归零」。有 pendOff 保护时先别抢。
          if (pendOff != null) {
            if (String(raw) === pendOff) { pendOff = null; }        // 真值已跟上，解除保护
            else if (Date.now() - pendAtOff < 3000) { /* 异步回推还在路上，不覆盖 */ }
            else { pendOff = null; }                                // 超时：以真值为准
          }
          if (pendOff == null && String(inp.value) !== String(raw)) inp.value = String(raw);
        }
      }
    }

    window.__pocketRepaint = function () { try { paint(); } catch (e) {} };

    (function boot() {
      var en = advOf('pocket.enable');
      sw.classList.toggle('on', en == null ? true : (String(en) === '1' || String(en).toLowerCase() === 'true'));
      paint();
      if (_advDumpLast == null) { try { call('advParams'); } catch (e) {} }   // 主动拉一次全量
    })();

    sw.addEventListener('click', function () {
      var on = !isOn();
      pendEn = on ? '1' : '0'; pendAt = Date.now();
      sw.classList.toggle('on', on);
      try { call('advSet', 'pocket.enable', on ? '1' : '0'); } catch (e) {}
      haptic(on ? 'light' : 'medium');
      toast(on ? '口袋遮挡补偿已开启' : '口袋遮挡补偿已关闭', 'ok');
      paint();
    });

    /* ★★★ 3.20.76（用户 2026-11-01「口袋模式 加入仅解锁按钮，默认关闭；
       选仅解锁则锁车采样不补偿」）：仅解锁开关 —— 只在「自动调节信号」开着时才有意义。
       开启 = 补偿仅作用于解锁方向，锁车方向用基准阈值（揣兜锁车不会被下移的阈值漏锁）。默认关。 */
    if (swU) {
      swU.addEventListener('click', function () {
        var on = !swU.classList.contains('on');
        swU.classList.toggle('on', on);
        try { call('advSet', 'pocket.unlockOnly', on ? '1' : '0'); } catch (e) {}
        haptic(on ? 'light' : 'medium');
        toast(on ? '仅解锁：锁车不再补偿' : '仅解锁已关闭（锁车也补偿）', 'ok');
      });
    }

    /* ★★★ 2026-11-02：锁车「没锁好」报警自定义铃声
       ⚠ 回显只能走 bleState 的 lockAlarmSound / lockAlarmSoundName ——
         这两个 key 挂 "notify" 组，而 AdvancedConfig.dump() 只遍历 GROUPS（notify 不在里面，
         故意不进高级设置页）⇒ advOf()/advParams 永远读不到它们，用 advOf 回显会让开关每次进页面都画回"关"。
         写入仍走 advSet（INDEX 由 PARAMS 建，和 dump 无关，能落盘）。 */
    var _lockAlarmSw = $('swLockAlarmSound');
    var _lockAlarmPick = $('btnLockAlarmSoundPick');
    var _lockAlarmHint = $('lockAlarmSoundHint');
    var _lockAlarmVib = $('swLockAlarmVibrate');
    function paintLockAlarmSound(st) {
      st = st || lastBleSt;
      if (!st) {   // 状态还没回来：先别画"关"，免得用户以为设置丢了
        if (_lockAlarmHint) _lockAlarmHint.textContent = '读取中…';
        return;
      }
      var on = String(st.lockAlarmSound || '0') === '1';
      if (_lockAlarmSw) _lockAlarmSw.classList.toggle('on', on);
      // ★ 3.20.86：锁车报警震动开关回显（未取到默认按"开"，与原生默认 1 一致）
      var vib = String(st.lockAlarmVibrate == null ? '1' : st.lockAlarmVibrate) === '1';
      if (_lockAlarmVib) _lockAlarmVib.classList.toggle('on', vib);
      if (_lockAlarmHint) {
        if (!on) {
          _lockAlarmHint.textContent = '已关闭：锁车没锁好走系统默认报警提示音。';
        } else {
          var nm = String(st.lockAlarmSoundName || '');
          _lockAlarmHint.textContent = nm
            ? ('当前铃声：' + nm + '（再点「选择音效」可更换）')
            : '已开启，但还没选音效 —— 点「选择音效」挑一段音频。';
        }
      }
    }
    window.__lockAlarmPaint = paintLockAlarmSound;   // renderBle 每帧回调（见 renderBle 末尾）
    if (_lockAlarmSw) {
      _lockAlarmSw.addEventListener('click', function () {
        var on = !_lockAlarmSw.classList.contains('on');
        _lockAlarmSw.classList.toggle('on', on);
        if (lastBleSt) lastBleSt.lockAlarmSound = on ? '1' : '0';   // 先本地生效，等回推校正
        try { call('advSet', 'notify.lockAlarmSoundEnable', on ? '1' : '0'); } catch (e) {}
        haptic(on ? 'light' : 'medium');
        toast(on ? '锁车报警自定义铃声已开启' : '锁车报警自定义铃声已关闭', 'ok');
        paintLockAlarmSound();
      });
    }
    if (_lockAlarmVib) {
      _lockAlarmVib.addEventListener('click', function () {
        var on = !_lockAlarmVib.classList.contains('on');
        _lockAlarmVib.classList.toggle('on', on);
        if (lastBleSt) lastBleSt.lockAlarmVibrate = on ? '1' : '0';   // 先本地生效，等回推校正
        try { call('advSet', 'notify.lockAlarmVibrate', on ? '1' : '0'); } catch (e) {}
        haptic(on ? 'light' : 'medium');
        toast(on ? '锁车报警震动已开启' : '锁车报警震动已关闭', 'ok');
        paintLockAlarmSound();
      });
    }
    if (_lockAlarmPick) {
      _lockAlarmPick.addEventListener('click', function () {
        var name = '';
        try { name = call('pickSound', 'lock_alarm') || ''; } catch (e) {}
        if (!name) { toast('未选择音效', 'ok'); return; }
        try { call('advSet', 'notify.lockAlarmSoundName', name); } catch (e) {}
        if (lastBleSt) lastBleSt.lockAlarmSoundName = name;
        try { call('playBtnSound', 'lock_alarm', '80'); } catch (e) {}  // 试听
        toast('锁车报警铃声已设为：' + name, 'ok');
        paintLockAlarmSound();
      });
    }
    paintLockAlarmSound();

    if (inp) {
      var commit = function () {
        var v = String(inp.value || '').replace(/[^0-9]/g, '');
        if (v === '') v = '0';
        var n = Math.max(0, Math.min(25, parseInt(v, 10) || 0));
        inp.value = String(n);
        pendOff = String(n); pendAtOff = Date.now();   // ★ 3.20.72：标记「刚提交」，挡住 paint() 用旧缓存把值冲成 0
        try { call('advSet', 'pocket.offsetDb', String(n)); } catch (e) {}
        toast(n === 0 ? '补偿量：自动学习' : ('补偿量：固定 ' + n + ' dB'), 'ok');
        paint();
      };
      inp.addEventListener('change', commit);
      inp.addEventListener('blur', commit);
    }

    /* 实时态：3 秒一刷。页面不可见（offsetParent === null）或后台时直接跳过，不白烧 CPU。 */
    setInterval(function () {
      if (document.hidden) return;
      var box = $('pocketVal');
      if (!box || box.offsetParent === null) return;
      paint();
    }, 3000);
  })();

  /* ★★★ 3.20.93（用户：「这几个不应该都是按钮吗？不应该让用户自定义」）：
     微动按压解锁 —— 界面上**只留一个开关**，信号门槛/成对窗口不常驻。
     ★★★ 3.20.94（用户 2026-11-04）：「打开了这个开关，信号值调节窗口必须出现；
     关闭就隐藏」⇒ #microRssiRow 随开关联动显隐，开着才可调，关着一个数字都不露。

     · 开关 → advSet micro.unlockEnable（原生 BleScanService.handleMicroPressed 第一句就读它）
     · 门槛 → advSet micro.rssi（原生默认 -62，允许 -100~-40）
     · 成对窗口 micro.pairMs 仍然完全固化，界面不出现。
     · 视觉校准同 pocket 开关：读 _advDumpLast 的真值，点完 3 秒内不抢视觉（桥是异步的）。 */
  (function initMicroUnlock() {
    var sw = $('swMicroUnlock');
    if (!sw) return;
    var row = $('microRssiRow'), inp = $('microRssiIn');

    function advOf(key) {
      var r = json(_advDumpLast, {}) || {};
      var v = null;
      (r.groups || []).forEach(function (g) {
        (g.items || []).forEach(function (it) {
          if (it && it.key === key && it.value != null) v = it.value;
        });
      });
      return v;
    }

    /* 开关状态 → 门槛行显隐。视觉与真值都用它，避免两处各画一套。 */
    function applyRow(on) {
      if (row) row.style.display = on ? '' : 'none';
    }

    var pend = null, pendAt = 0;
    var pendRssi = null, pendRssiAt = 0;

    function syncSw() {
      var v = advOf('micro.unlockEnable');
      if (v == null) return;
      var want = (String(v) === '1' || String(v).toLowerCase() === 'true');
      if (pend != null) {
        if (String(v) === pend) { pend = null; }
        else if (Date.now() - pendAt < 3000) return;
        else { pend = null; }
      }
      sw.classList.toggle('on', want);
      applyRow(want);
      // 门槛输入框只在开着的时候才跟真值同步（关着时它是隐藏的，不用管）
      if (inp && want && document.activeElement !== inp) {
        var rv = advOf('micro.rssi');
        if (rv != null) {
          if (pendRssi != null) {
            if (String(rv) === pendRssi) pendRssi = null;
            else if (Date.now() - pendRssiAt < 3000) return;
            else pendRssi = null;
          }
          if (pendRssi == null && String(inp.value) !== String(rv)) inp.value = String(rv);
        }
      }
    }

    sw.addEventListener('click', function () {
      var on = !sw.classList.contains('on');
      sw.classList.toggle('on', on);
      applyRow(on);
      pend = on ? '1' : '0'; pendAt = Date.now();
      try { call('advSet', 'micro.unlockEnable', on ? '1' : '0'); } catch (e) {}
      haptic(on ? 'light' : 'medium');
      toast(on ? '微动按压解锁已开启' : '微动按压解锁已关闭', 'ok');
    });

    /* 门槛提交：-100 ~ -40 dBm。空/非法 ⇒ 回退默认 -62。
       用 change + blur 双保险（车机上软键盘不一定派发 change）。 */
    if (inp) {
      var commitRssi = function () {
        var raw = String(inp.value || '').replace(/[^0-9-]/g, '');
        var n = parseInt(raw, 10);
        if (!isFinite(n)) n = -62;
        n = Math.max(-100, Math.min(-40, n));
        inp.value = String(n);
        pendRssi = String(n); pendRssiAt = Date.now();
        try { call('advSet', 'micro.rssi', String(n)); } catch (e) {}
        toast('解锁信号门槛：' + n + ' dBm', 'ok');
      };
      inp.addEventListener('change', commitRssi);
      inp.addEventListener('blur', commitRssi);
    }

    setInterval(syncSw, 3000);
    syncSw();
  })();

  /* ★★★ 3.20.95（用户 2026-11-04）：「这三个只应该放出来一个 就是云端解锁兜底，
     做成开关的形式，应该放到自动靠近解锁下面」。
     · 开 = 自动解锁时蓝牙帧确认没发出去（车没收到）⇒ 立刻云端补发一次
     · 车机明确拒绝（SessionRevoked）不补发 —— 收到并拒绝 ≠ 没收到
     · 视觉校准与其它开关同口径：读 _advDumpLast 真值，点完 3 秒内不抢视觉。 */
  (function initUnlockCloudFb() {
    var sw = $('swUnlockCloudFb');
    if (!sw) return;

    function advOf(key) {
      var r = json(_advDumpLast, {}) || {};
      var v = null;
      (r.groups || []).forEach(function (g) {
        (g.items || []).forEach(function (it) {
          if (it && it.key === key && it.value != null) v = it.value;
        });
      });
      return v;
    }

    var pend = null, pendAt = 0;
    function syncSw() {
      var v = advOf('ble.unlockCloudFallback');
      if (v == null) return;
      var want = (String(v) === '1' || String(v).toLowerCase() === 'true');
      if (pend != null) {
        if (String(v) === pend) { pend = null; }
        else if (Date.now() - pendAt < 3000) return;
        else { pend = null; }
      }
      sw.classList.toggle('on', want);
    }

    sw.addEventListener('click', function () {
      var on = !sw.classList.contains('on');
      sw.classList.toggle('on', on);
      pend = on ? '1' : '0'; pendAt = Date.now();
      try { call('advSet', 'ble.unlockCloudFallback', on ? '1' : '0'); } catch (e) {}
      haptic(on ? 'light' : 'medium');
      toast(on ? '云端解锁兜底已开启' : '云端解锁兜底已关闭', 'ok');
    });

    setInterval(syncSw, 3000);
    syncSw();
  })();

   (function initBtSup() {
     /* ★★★ 3.21.79：通话 = 独立开关；媒体抑制 = 解锁 / 上锁 两颗选择按钮（多选）。
        · 通话   → setCarBtHfp（判据认 HFP；临时下车 + 媒体抑制的判据同时认）
        · 解锁   → setCarBtSuppress（连着车机音频时不自动解锁；沿用旧开关的落库键）
        · 上锁   → setCarBtSupLock（连着车机音频时不自动锁车） */
     var seg = $('btSupSeg');
     if (seg) seg.addEventListener('click', function (e) {
       var b = (e.target && e.target.closest) ? e.target.closest('.seg-btn') : null;
       if (!b) return;
       var k = b.getAttribute('data-sup');
       var on = !b.classList.contains('on');
       try {
         if (k === 'unlock') call('setCarBtSuppress', on ? '1' : '0');
         else if (k === 'lock') call('setCarBtSupLock', on ? '1' : '0');
       } catch (e2) {}
       try { haptic('light'); } catch (e3) {}
       var NAMES = { unlock: '解锁', lock: '上锁' };
       toast('媒体抑制·' + NAMES[k] + '：' + (on ? '已选中' : '已取消'), 'ok');
       try { renderBtSup(json(call('bleState'), {}) || {}); } catch (e4) {}
     });
     var swHfp = $('swBtHfp');
     if (swHfp) swHfp.addEventListener('click', function () {
       var on = !swHfp.classList.contains('on');
       swHfp.classList.toggle('on', on);
       try { call('setCarBtHfp', on ? '1' : '0'); } catch (e) {}
       try { haptic(on ? 'light' : 'medium'); } catch (e2) {}
       toast(on ? '通话音频也算连着：开（临时下车 + 媒体抑制同时生效）'
               : '通话音频也算连着：关（只认媒体音频）', 'ok');
       try { renderBtSup(json(call('bleState'), {}) || {}); } catch (e3) {}
     });
    var pick = $('btnBtSupPick');
    if (pick) pick.addEventListener('click', function () {
      var box = $('btSupList'); if (!box) return;
      box.hidden = !box.hidden;
      if (!box.hidden) renderBtList();
    });
    var clr = $('btnBtSupClear');
    if (clr) clr.addEventListener('click', function () {
      try { call('carBtClear'); } catch (e) {}
      if ($('btSupList')) $('btSupList').hidden = true;
      toast('已清除车机蓝牙绑定', 'ok');
      try { renderBtSup(json(call('bleState'), {}) || {}); } catch (e) {}
    });
  })();

  /* ★ 用户 2026-10-26：「这个二选一不要做成选择框，做成单选按钮」——
     判据来源从 <select> 换成两枚 radio（#doorStartSrcRow 里 name=doorStartSrc）。
     取值 / 回显统一走这一对函数，任何地方都别再直接读 `#doorStartSrc.value`（元素已不存在）。 */
  function getDoorStartSrc() {
    var r = document.querySelector('#doorStartSrcRow input[type=radio]:checked');
    return (r && r.value === 'cloud') ? 'cloud' : 'ble';
  }
  function setDoorStartSrc(v) {
    var want = (v === 'cloud') ? 'cloud' : 'ble';
    $$('#doorStartSrcRow input[type=radio]').forEach(function (r) {
      var on = (r.value === want);
      if (r.checked !== on) r.checked = on;
      var lab = r.closest ? r.closest('.opt') : null;
      if (lab) lab.classList.toggle('on', on);
    });
  }

  /* ★★★ 3.20.29（用户 2026-10-27）：「开门上电取消启动 保留上电 开空调」⇒ 二选一。
     · power 上电 = 只发蓝牙 0x02（bleOnly），蓝牙不通就如实记失败、不走云端；
     · ac_on 开空调 = 0x03，蓝牙失败可改走云端。
     · 「启动」已取消：官方 so 电源类只有 0x02 一个码，启动与上电车上效果相同，
       留着只是多一个让人纠结的选项。存量值 start 一律读成 power（与原生 doorStartCmd() 同口径）。 */
  var DOOR_START_CMDS = ['power', 'ac_on'];
  function getDoorStartCmd() {
    var r = document.querySelector('#doorStartRow input[type=radio]:checked');
    var v = r ? r.value : 'power';
    return DOOR_START_CMDS.indexOf(v) >= 0 ? v : 'power';
  }
  function setDoorStartCmdUI(v) {
    var want = DOOR_START_CMDS.indexOf(v) >= 0 ? v : 'power';
    $$('#doorStartRow input[type=radio]').forEach(function (r) {
      var on = (r.value === want);
      if (r.checked !== on) r.checked = on;
      var lab = r.closest ? r.closest('.opt') : null;
      if (lab) lab.classList.toggle('on', on);
    });
  }
  function doorStartCmdCn(v) {
    /* ★★★ 3.20.35（用户 2026-10-27）：这里只出**动作名**。
       通道由本卡片内的 chanCn() 说（只走蓝牙 / 只走云端）—— 判据来源决定通道，不写死在动作名里。 */
    return v === 'ac_on' ? '开空调' : '上电';
  }

  function renderBle(st) {
    /* ★★★ 3.14.180：留一份最近状态给「扫码授权钥匙」按钮判断钥匙是否就绪。
       ⚠ 必须放这里（不能只在 loadBle 里存）—— boot 里还有一条 2 秒轮询直接调
       renderBle，走不到 loadBle，放那儿会一直是老数据。 */
    lastBleSt = st;
    /* ★ 3.16.x：媒体蓝牙抑制那一行（开关 / 绑定 / 连接 / 实时信号）随 bleState 回显。 */
    try { renderBtSup(st); } catch (e) {}
    /* ★ 3.21.80：进入/离开阈值输入框回显（正在输入时不抢，提交后 1.5 秒内挡旧快照）。 */
    try { echoRssiInputs(st); } catch (e) {}
    // ★ 3.16.x：蓝牙状态里带品牌/年份 ⇒ 顶栏「品牌 · 车型（年份）」跟着即时刷新
    //   （renderStatus 只在车况刷新时跑，品牌要是只在那里刷，会迟到好几秒）。
    renderCarTitle(lastBrief);
    // ★★ 3.14.27（用户：「我连接了蓝牙，他那个『立即连接』是不是应该显示『已连接』」）：
    //   「已连接」看的是**本机蓝牙到底有没有连上钥匙**（原生给的 st.connected =
    //   守护在跑 且 扫到本车广播），与「靠近/远离」判定彻底解耦 ——
    //   ★ 3.14.124：判定期已无 GATT 握手，通道判据只认广播（handshake 字段现 = 广播新鲜度）。
    //   人在车里但还没越进入阈值时，蓝牙明明连上了，旧逻辑却因 state!=='near' 显示「立即连接」。
    // ★★★ 3.20.82（用户：「环不绿、曲线死，其实连着」）：**三态，不再二态**。
    //   原生 bleState 现在给 st.link = live / standby / down（ATT 层真证据）：
    //     · live    = isLive()，已认证，可直发控车帧            → 绿、「已直连」
    //     · standby = GATT 已连未认证 / 白名单已登记正在重连 → 琥珀、「待命」
    //       ★ 3.21.42：不存在"等车出现"——蓝牙钥匙一直在广播，不会休眠
    //     · down    = 无活动客户端                              → 灰、「未连接」
    //   ⚠ 旧 APK 没有 link 字段 → 退回 connected / state==='near'，两代都兼容。
    //   ⚠ 只有 live 才算 connected：standby 绝不能点亮「已连接」角标，
    //     否则「标签说已连接、实际走云端」的错位会回来。
    var link = st.link;
    if (link !== 'live' && link !== 'standby' && link !== 'down') {
      link = (st.connected === true || (st.connected === undefined && st.state === 'near'))
        ? 'live' : 'down';
    }
    var linkLive = (link === 'live');
    var linkStandby = (link === 'standby');
    var connected = linkLive;
    // ★ 3.14.40（用户：蓝牙连接时每个控制卡片右上角显示蓝牙角标）：
    //   连接状态挂到 <body> 的 .ble-on 上，所有控制卡片的角标由 CSS 统一显隐，
    //   不用逐个卡片去通知 —— 蓝牙一连上，主界面 8 个控制按钮 + 空调卡片
    //   右上角同时亮起蓝色蓝牙角标；断开时一并熄灭。
    //
    // ★★ 3.14.61（用户：「如果蓝牙没有连接，所有控制卡片右上角的那个蓝牙图标不应该出现」）：
    //   角标只看**物理连接**（原生 connected = 守护在跑 且 扫到广播/握手通过）。
    // ★★★ 3.14.66：原生 cmd() 的蓝牙门控现在也**要求真的连上**（bleLive），
    //   所以角标 / 通道标签 / 实际路由三者终于同源 —— 不一致的错位问题连根拔掉。
    document.body.classList.toggle('ble-on', connected);
    document.body.classList.toggle('ble-live', connected);
    // ★ 3.20.82：待命 = 已登记白名单 / 认证中 —— 角标不点亮「已连接」，但可以给一个弱态，
    //   让用户知道「蓝牙在、只是还没认证完」，而不是以为整个蓝牙没了。
    document.body.classList.toggle('ble-standby', linkStandby);

    // ★ 2026-09-29：控制区标题右侧的**通道标签** —— 一句话说清"点下去走哪条路"
    var tag = $('chanTag');
    if (tag) {
      // ★★★ 3.14.66：通道标签必须与**真实路由**同源 —— 现在走不走蓝牙要**真的连上**，
      //   所以这里只看 st.channel（= 有 MAC + 钥匙 + 这一刻真连着）。
      //   原来写成 `(st.channel === 'ble') || armed`，armed 不要求连接 →
      //   蓝牙没连也显示"蓝牙优先"，与实际"走云端"不符（用户看出来的错位）。
      var isBle = (st.channel !== undefined) ? (st.channel === 'ble') : connected;
      // ★★★ 3.15.6：过一道「稳定态」—— 连续 CHAN_STABLE_MS 都是同一方向才真正切换显示。
      isBle = stableChannel(isBle, Date.now());
      tag.textContent = isBle ? '蓝牙优先' : '云端';
      tag.className = 'chan-tag' + (isBle ? ' ble' : '');
      tag.title = isBle
        ? '手机与车钥匙已连上 —— 指令走本地蓝牙直连，不经过云端、不受风控、不用排队'
        : '蓝牙暂不可用 —— 指令由 App 直连比亚迪云下发（约 10~30 秒）';
    }
    // ★ 3.15.94：圆环卡已撤销，连接状态只看按钮文案（已连接 / 重新连接 / 立即连接）。
    //   已连接时按钮变绿并显示「已连接」，点击幂等（再调一次 keeperStart 无副作用）。
    // ★ 3.20.82：三态 —— 已直连（绿）/ 待命（琥珀）/ 未连接（灰）。
    var _bc = $('btnBleConn');
    if (_bc) {
      _bc.textContent = linkLive ? '已直连'
        : (linkStandby ? '待命' : (st.running ? '重新连接' : '立即连接'));
      _bc.classList.toggle('done', linkLive);
      _bc.classList.toggle('standby', linkStandby);
      _bc.title = st.linkDetail || '';
    }

    // ★ 2026-10-12：车机卡片回显（车机地址由蓝牙钥匙自动绑定，不再手动选择）
    var carBound = $('carBound');
    if (carBound) {
      carBound.textContent = st.mac
        ? ((st.name || 'BYD 车机') + '（' + String(st.mac).slice(-5) + '）')
        : '未绑定';
    }
    /* ★★★ 3.15.103：去抖次数输入框（#inDeb）与阈值滑条都已删除 ——
       用户指令「去掉解锁和锁车防抖和轮数」，判定改为单帧命中即触发；
       解锁/锁车的阈值仍可在示波器波形上长按拖动设定（setRssiEnter / setRssiExit）。 */

    $('swNear').classList.toggle('on', !!st.autoNear);
    $('swFar').classList.toggle('on', !!st.autoFar);
    /* ★★★ 3.16.22（用户 2026-10-16）：**趋势解锁**开关（字段 nearTrend）+ 趋势跨度（nearTrendWinMs）。
       开 = 解锁改用「趋势+曲率」，示波器绿线（进入阈值）隐藏、图例与提示同步隐藏；
       关 = 默认，回到纯阈值判定。跨度输入框只在开启时露出，值 = 毫秒 ÷ 1000 取整秒。
       ★ 3.16.33：趋势解锁改为 R=L/D 形状判据（绕路比上限 + 曲率尖峰门，高级设置可调），跨度 = 时间旋钮。 */
    /* ★★★ 3.16.70（用户「改成纯直连模式，不给用户选择权利」）：`swAlwaysConn` 开关已删。
       ★★★ 3.16.72（「不用区分直连和公用了」）：`applyTuneMode(true)` 也删了 ——
       采样面板不再按模式切显隐，只剩一个「始终生效」区，不需要任何切换动作。 */
    var swNT = $('swNearTrend');
    if (swNT) swNT.classList.toggle('on', !!st.nearTrend);
    var ntRow = $('nearTrendWinRow');
    if (ntRow) ntRow.style.display = st.nearTrend ? '' : 'none';
    var ntHint = $('nearTrendWinHint');
    if (ntHint) ntHint.style.display = st.nearTrend ? '' : 'none';
    var inNT = $('inNearTrendWin');
    if (inNT && document.activeElement !== inNT) {
      var _ntsec = Math.round((Number(st.nearTrendWinMs) || 10000) / 1000);
      if (_ntsec < 5) _ntsec = 5;
      if (_ntsec > 300) _ntsec = 300;
      inNT.value = _ntsec;
    }
    /* ★ 3.16.44：绿线恢复恒画 ⇒ 图例与提示不再随趋势开关切换，两条阈值线永远可见可拖。 */
    var lgEn = $('lgEnter');
    if (lgEn) lgEn.style.display = '';
    var sHint = $('scopeHint');
    if (sHint) {
      sHint.textContent = '双指缩放 15 秒 ~ 10 分钟 · 单指左右拖动看历史 · 双击还原 · 长按 绿/橙 阈值线上下拖动设定';
    }
    /* ★ 3.15.114「临时下车」回显（字段 tempPark）。
       ★★★ 3.16.21：勾选 = **仅暂停「离开自动锁车」**；走近解锁照常（不再拦解锁）。不动原开关。 */
    var swTP = $('swTempPark');
    if (swTP) swTP.classList.toggle('on', !!st.tempPark);
    /* ★★★ 3.20.22（用户 2026-10-25）：拉门自动上电回显（字段 doorStart / doorStartCmd）。
       开关关着时「拉门后发送」下拉与说明一并收起 —— 不开的功能不给多余选项。
       ★★★ 3.20.26：再补「判据来源」（doorStartSource：ble / cloud）。
       ★★★ 3.20.31（用户 2026-10-27）：「窗口期 60 秒、延迟 3 秒固定，不再显示延时自定义输入」
       ⇒ 云端延迟那一行（doorStartCloudRow / doorStartCloudSec）连同输入框一起删了。 */
    var swDS = $('swDoorStart');
    if (swDS) swDS.classList.toggle('on', !!st.doorStart);
    var dsRow = $('doorStartRow'), dsHint = $('doorStartHint');
    if (dsRow) dsRow.style.display = st.doorStart ? '' : 'none';
    if (dsHint) dsHint.style.display = st.doorStart ? '' : 'none';
    /* ★ 3.20.29：二选一（上电 / 开空调）—— radio 回显；存量 start 由 setDoorStartCmdUI 归一成上电。 */
    if (st.doorStartCmd) setDoorStartCmdUI(st.doorStartCmd);
    var dsSrcRow = $('doorStartSrcRow');
    if (dsSrcRow) dsSrcRow.style.display = st.doorStart ? '' : 'none';
    if (st.doorStartSource) setDoorStartSrc(st.doorStartSource);
    $('swKeeper').classList.toggle('on', !!st.running);
    /* ★★★ 3.15.88：通知「媒体形态」开关回显（字段 media_style，'1'=开）。 */
    var swMS = $('swMediaStyle');
    if (swMS) swMS.classList.toggle('on', st.media_style === '1');
    /* ★★★ 3.16.86：保活卡「低频扫描保活」开关回显（字段 low_scan，'1'=开，默认关）。 */
    var swLS = $('swLowScan');
    if (swLS) swLS.classList.toggle('on', st.low_scan === '1');
    /* ★★★ 3.20.80（用户）：保活卡「隐藏最近任务卡片」开关回显（原生 hideRecents() 读当前状态）。 */
    var swHR = $('swHideRecents');
    if (swHR) { try { swHR.classList.toggle('on', call('hideRecents') === '1'); } catch (e) {} }
    /* ★★★ 3.14.177：【锁车动作】多选回显（3.14.150 那个单开关 #swLockChain 已换成复选框组）。
       后端 bleStatus 给 `lockSteps` = 逗号分隔的**已选步骤**（不含恒选的 lock），
       例如 `"off,windows"`（3.14.194 起关空调已移出联动链）；空串 = 只锁车。
       老版本原生没有这个字段 ⇒ 回落旧布尔 `lockChain`（!== false 视为开 = 三个全勾），两代兼容。 */
    renderLockSteps(st);

    /* ★★★ 2026-11-02：锁车「没锁好」报警自定义铃声回显（字段 lockAlarmSound / lockAlarmSoundName）。
       （3.15.17 删掉的是旧的「锁车失败告警音」，2026-11-02 重做的是自定义铃声，两回事。） */
    if (window.__lockAlarmPaint) { try { window.__lockAlarmPaint(st); } catch (e) {} }

    /* ★★★ 3.14.96 建 / 3.15.13 改：钥匙来源直接决定蓝牙能不能用，必须如实标注并着色，
       别让一把开不了车的钥匙看起来"已就绪"。
       ⚠ 3.15.13（用户：「去掉扫码授权」）：扫码链路已删除，本机来源只剩两种 ——
         · 「老钥匙·账号直连」= 登录后本地直连（挖车主手机号 + 云端蓝牙密码），**能用**；
         · 「未授权」= 本机还没有可用钥匙。
         （老用户本机若还留着历史的 `扫码授权` 标记 —— KEY_SRC 是旧数据 —— 一律视作就绪，
           不给他添堵；刷新钥匙材料后它自然会被清掉。） */
    // ★★★ 3.15.40（用户 2026-10-10）：「蓝牙钥匙来源」行删除 ⇒ 不再渲染 #bleKeySrc。
    //   keySrc 仍用于给「本机钥匙」着色（有可用钥匙 = ok / 缺失 = danger）。
    var src = st.keySrc || '未授权';
    var srcOk = (src !== '未授权');
    var ready = $('bleKeyReady');
    if (ready) {
      ready.textContent = st.keyReady ? '已就绪' : '缺失';
      ready.className = 'kv-v ' + (st.keyReady ? (srcOk ? 'ok' : 'warn') : 'danger');
    }

    /* ★ 3.15.24（规格 v2 §4）：**界面不再显示协议族** —— 蓝牙一律走老钥匙，
       协议是实现细节，不该暴露给用户。用户只看「本机钥匙：就绪 / 缺失」两态。
       原 #btProto / #btProtoHint 回显整段移除（HTML 里对应行也已删）。 */

    /* ★★★ 3.14.179（用户 2026-10-08：「输入手机号码兜底的那个。输入框取消吧。」）：
       原「老钥匙手机号输入区按协议显隐」（3.14.170）已随 #blePhoneBox 整块删除。
       号码本身仍会被 uid 候选链使用（已存的 / 扫码头 / 云端下发的）。 */
  }

  // ★ 3.14.40（用户：蓝牙连接时每个控制卡片右上角显示蓝牙角标）：
  //   给主界面「车辆控制」8 个按钮 + 远程空调卡片注入蓝牙角标（纯装饰节点，
  //   pointer-events:none 不挡点击）。显隐由 renderBle 挂在 <body> 上的
  //   .ble-on 驱动，这里只负责一次性把节点塞进去。
  (function () {
    var GLYPH = '<svg viewBox="0 0 24 24" fill="currentColor"><path d="M12 2l5 5-3.6 3.6L17 14l-5 5v-6.2l-3.4 3.4-1.2-1.2L11.6 11 7.4 6.8 8.6 5.6 12 9V2zm2 5.8L13.2 7 14 6.2l0 1.6zm-0.8 9.4L14 18l-0.8-0.8v0z"/></svg>';
    // ★ 2026-09-29：补上空调的两个按钮（用户点「开启空调 / 关闭空调」时也要能看到
    //   蓝牙角标 —— 之前只给了 10 个 .ctl 和空调卡片本体，按钮上没有）。
    var targets = document.querySelectorAll('.ctl, .ac-card, #btnAcOn, #btnAcOff');
    for (var i = 0; i < targets.length; i++) {
      var b = document.createElement('i');
      b.className = 'ble-badge';
      b.innerHTML = GLYPH;
      targets[i].appendChild(b);
    }
  })();


  /* ★ 2026-10-03：蓝牙钥匙「零扫码同步」入口已删除（登录直下发整条链路移除）。 */


  // $('btnBleUnlock').addEventListener('click', function () {
  //   busy(this, true); toast('蓝牙解锁中…'); call('bleUnlock');
  // });
  // $('btnBleLock').addEventListener('click', function () {
  //   busy(this, true); toast('蓝牙锁车中…'); call('bleLock');
  // });
  // ★ 3.14.6：蓝牙页的解锁/锁车按钮已删（用户要求去重，主界面就有，且主界面是
  //   「蓝牙优先→远程兜底」的完整链路）。保留注释防止以后误加回来。
  // ★ 3.14.82：原「蓝牙码表自检」（btnBleCodes / bleCodeTable）已整体删除 ——
  //   用户 2026-10-01：「蓝牙码表相关的代码删了吧，没用。」
  /* ★★★ 3.21.51（用户 2026-11-07）：「示波器这两个按钮 = 桌卡的停采集 / 启动采集，
     功能完全一致；手动停就把所有前台后台全停，启动必须手动」。
     所以这里不再叫"连接/断开" —— 那会让用户以为是"连一下蓝牙"，
     实际动的是整个采集链路（长连接 + 前台服务 + 通知 + 自愈闹钟）。 */
  $('btnBleConn').addEventListener('click', function () {
    busy(this, true); toast('正在启动采集…'); call('keeperStart');
    // ★★★ 2026-10-12（用户要求「不让用户手动选择蓝牙地址」）：本按钮**不再**触发
    //   "扫描附近车机 → 列候选 → 用户点选"；车机地址改由蓝牙钥匙自动绑定
    //   （见原生 `BleScanService.autoLearn`：扫到 + 握手验证通过即自动绑）。
    setTimeout(function () { busy($('btnBleConn'), false); loadBle(); }, 1500);
    // ★★★ 3.15.13（用户：「去掉扫码授权」）：原来这里在"钥匙没就绪"时会**自动弹出扫码授权窗**；
    //   现在改成**静默**触发一次本地直连准备（挖车主手机号 + 取蓝牙密码），
    //   不弹窗、不打断 —— 成功只落日志；失败的原因由 onLegacyPrepare 回调按需提示。
    try {
      var st0 = lastBleSt || {};
      if (!st0.keyReady) { try { call('legacyPrepare'); } catch (e2) {} }
    } catch (e) {}
  });
  $('btnBleDisc').addEventListener('click', function () {
    // 提示语要说清后果：这不是"临时断开"，是彻底停 —— 不会自己恢复。
    toast('已停止采集 · 前台后台全部停止，需手动启动');
    call('keeperStop'); setTimeout(loadBle, 600);
  });

  /* ★★★ 3.14.179（用户 2026-10-08：「输入手机号码兜底的那个。输入框取消吧。」）：
     原「老钥匙手机号」保存按钮 handler 已随界面整块删除。
     ⚠ 原生 saveConfig 的 `ble_phone` 处理、uid 候选链**保持不变** ——
       老用户此前手填过的号码继续生效，只是界面不再提供修改入口。 */

  /* ★★★ 3.15.103：去抖次数输入框（#inDeb）事件绑定已删除（连同原生 setDebounceCount 一起）。 */

  // ★ 3.14.14：媒体蓝牙抑制已整体移除（用户指令「没用，去掉」）

  /* ★★★ 3.20.49（用户 2026-10-29：「那个静音的按钮不能取消。
     我的意思是让它对 APP 所有的音效生效」）：
     3.20.48 把这颗键整颗删了 —— 理解错了。现在恢复，且升级为**全局静音**：
       · 关 ⇒ sndPlay 入口直接 return（合成音、自定义按钮音、试听 全哑）
              + 原生 ActionFeedback.soundEnabled=false（官方提示音、自动控车音全哑）
              + 原生 playBtnSound 自己也判（防有人绕过 sndPlay 直接调）；
       · 开 ⇒ 一切照旧，各按钮自己的音效配置生效。
     真值来源始终是原生（bleState.sound → ActionFeedback），localStorage 只是
     前端这一侧的镜像（每次刷新都被原生值覆盖），避免两边不一致。 */
  function renderSound(st) {
    var on = !!(st && st.sound !== false);          // 原生没给 sound 字段 ⇒ 默认开
    try { localStorage.setItem(MUTE_KEY, on ? '0' : '1'); } catch (e) {}
    var b = $('btnSound');
    if (!b) return;
    b.classList.toggle('off', !on);
    b.style.opacity = on ? '1' : '.45';
    b.title = on ? '音效总开关：开（点一下全部静音）'
                  : '音效总开关：已全部静音（点一下恢复）';
  }
  $('btnSound').addEventListener('click', function () {
    var curOn = !$('btnSound').classList.contains('off');   // 当前是不是开着
    var next = !curOn;
    call('setSoundEnabled', next ? '1' : '0');             // 原生落盘（真值）
    renderSound({ sound: next });                          // 界面 + localStorage 跟上
    toast(next ? '音效已恢复（App 内所有提示音）'
               : '已全部静音（App 内所有提示音都不响）', 'ok');
  });

  /* ═══ ★★★ 3.14.177：锁车动作多选（锁车必选 + 关空调/熄火/关车窗可选）═══
     用户 2026-10-08：「锁车四联动。必须要保证蓝牙云端小爱这三个控制指令都是这个按钮控制。
       并且这个按钮不要做成简单的开启和关闭。要做成多选项，锁车是必选项，剩下的三个按钮是多选项。」

     · 界面 = #lockSteps 里四个复选框（lock 那枚 checked + disabled，永远勾着）；
     · 落盘 = 原生 CredentialManager.lockSteps()（逗号分隔；空串 = 只锁车）；
     · 生效 = **三条通道共用** —— 蓝牙 BleLinkage / 云端 CloudLockChain / 小爱 BemfaMqtt 的
       carlock006 都读同一份配置（3.14.177 前小爱那条是硬编码三步、不读配置，已统一）。 */

  /** 把选中项拼成后端要的字符串（不含恒选的 lock）。 */
  function lockStepsSel() {
    var out = [];
    $$('#lockSteps input[type=checkbox]').forEach(function (x) {
      var s = x.getAttribute('data-step');
      if (s && s !== 'lock' && x.checked) out.push(s);
    });
    return out;
  }

  /* ★★★ 3.20.27（用户 2026-10-27：「联动步骤间隔自定义输入后会被清空0 代码问题 改」）：
     「步骤间隔」输入框最后一次本地提交的时间戳。用来挡"提交瞬间的旧快照"，详见下方回显处。 */
  var lockGapSentAt = 0;

  /** 回显：st.lockSteps（字符串）优先；老版本原生给不了 ⇒ 退回旧布尔 lockChain。 */
  function renderLockSteps(st) {
    var raw;
    if (st && typeof st.lockSteps === 'string') raw = st.lockSteps;
    // ★ 3.15.114：默认值改为 'windows'（熄火默认不勾选；原生 CredentialManager 同步）
    else raw = (st && st.lockChain === false) ? '' : 'windows';
    var sel = String(raw).split(',').map(function (s) { return s.trim(); }).filter(Boolean);
    // ★ 3.16.15：熄火 / 熄火候选 互斥 —— 老配置同时含两者时只留「熄火」，并顺手落盘纠正。
    if (sel.indexOf('off') >= 0 && sel.indexOf('ac_off') >= 0) {
      sel = sel.filter(function (s) { return s !== 'ac_off'; });
      call('setLockSteps', sel.join(','));
    }
    $$('#lockSteps input[type=checkbox]').forEach(function (x) {
      var s = x.getAttribute('data-step');
      if (s === 'lock') { x.checked = true; return; }   // 必选：永远勾上
      x.checked = sel.indexOf(s) >= 0;
    });
    // ★★★ 3.20.39（用户 2026-10-27）：顺序回显（st.lockOrder，老原生给不了 ⇒ 默认 'lock'）。
    //   原生是唯一权威：这里只做勾选态展示，点选才走 setLockOrder 落盘。
    var order = (st && st.lockOrder === 'off') ? 'off' : 'lock';
    $$('#lockOrder input[type=radio]').forEach(function (r) {
      var on = (r.value === order);
      r.checked = on;
      var lb = r.parentNode;
      if (lb && lb.classList) lb.classList.toggle('on', on);
    });
    setLockChainHint(sel, order);
    // ★★★ 3.20.26（用户 2026-10-26）：联动「步骤间隔」回显（st.lockGapMs，★ 3.20.33 默认 500）。
    // ★★★ 3.20.27 修「填了会被清空成 0」—— 两个成因一起堵：
    //   ① **输入过程中被抢**：这个框原来没有 activeElement 保护（隔壁「锁车复核」有），
    //      而 renderBle 每秒跑一次 ⇒ 你敲 1500 敲到一半就被 st.lockGapMs(0) 冲成 0，
    //      change 提交时读到的已经是 0 ⇒ 存进去就是 0，看起来"填了没用"。
    //   ② **提交瞬间的旧快照**：轮询恰好在写入之前拉了 bleState，写入完成后那次 render
    //      会把旧值 0 盖回去，而且不会自己恢复（要等下一次状态推送才可能翻新）。
    //      ⇒ 本地提交后 1.5 秒内不吃回显。⚠ 只挡"回显"这一个动作，不挡真实读取：
    //      超时后照样以磁盘值渲染，真写失败（日志会打「联动步骤间隔写入失败」）不会被藏住。
    var gapEl = $('inLockGap');
    if (gapEl && st && st.lockGapMs != null
        && document.activeElement !== gapEl
        && (Date.now() - lockGapSentAt) > 1500) {
      gapEl.value = String(st.lockGapMs);
    }
    // ★ 用户 2026-10-26：「锁车复核」也搬到这里（st.lockRecheckMs，默认 3000）。
    //   正在输入时不覆盖（每秒轮询会把用户刚敲的数字抢走）。
    var rcEl = $('inLockRecheck');
    if (rcEl && st && st.lockRecheckMs != null && document.activeElement !== rcEl) {
      rcEl.value = String(st.lockRecheckMs);
    }
  }

  /* 说明文案 —— 三种状态（全不选 / 部分选 / 全选）共用一份，避免文案漂移。
     ★ 3.16.15：「熄火候选」（ac_off）加回，与「熄火」互斥；执行顺序 熄火 → 熄火候选 → 关车窗。 */




  var LOCK_STEP_CN = { off: '熄火', ac_off: '熄火候选', windows: '关车窗' };

  /* ★★★ 3.16.15（用户 2026-10-16）：「熄火」与「熄火候选」只能选一个 —— 互斥映射。
     勾了一项即自动取消对家；原生侧 setLockSteps / lockSteps 还有一道同源清洗兜底。 */
  var LOCK_STEP_EXCL = { off: 'ac_off', ac_off: 'off' };

  var LOCK_STEP_OPT = ['off', 'ac_off', 'windows'];

  /* ★★★ 3.20.39（用户 2026-10-27）：「把锁车和熄火的顺序做成可调的，让用户可以选择先做哪个。
     但最后一步一定是关车窗。」→ 返回**含锁车**的完整中文序列，供文案与实际执行对齐。
     · order = 'lock'（默认）：锁车 → 熄火 → 关车窗
     · order = 'off'         ：熄火 → 锁车 → 关车窗
     ⚠ 关车窗永远排在最后（云端关窗要求车已熄火，否则固定回 code=283）。 */
  function lockSeqNames(steps, order) {
    var off = steps.filter(function (s) { return s === 'off' || s === 'ac_off'; })
      .map(function (s) { return LOCK_STEP_CN[s]; });
    var win = steps.indexOf('windows') >= 0 ? ['关车窗'] : [];
    return (order === 'off') ? off.concat(['锁车'], win) : ['锁车'].concat(off, win);
  }

  function setLockChainHint(steps, order) {
    var el = $('lockChainHint');
    if (!el) return;
    el.className = 'hint';
    var on = LOCK_STEP_OPT.filter(function (s) {
      return steps.indexOf(s) >= 0;
    });
    var seq = lockSeqNames(steps, order);
    el.textContent = on.length
      ? ('锁车 = ' + seq.join(' → ') + '　（蓝牙 / 云端 / 小爱语音三条通道都照这份设置执行）')
      : '锁车只发一条锁车指令，不熄火 / 不关车窗';
    // ★ 3.20.39：顺序说明单独一行 —— 用户改了顺序必须立刻看到"实际会怎么跑"。
    var oEl = $('lockOrderHint');
    if (oEl) {
      oEl.textContent = on.length
        ? ('实际执行：' + seq.join(' → ') + '（关车窗固定最后一步）')
        : '当前没勾可选项，顺序不影响执行';
    }
  }

  /** ★★★ 3.20.39：当前界面选中的执行顺序（'lock' = 先锁车 / 'off' = 先熄火）。 */
  function lockOrderSel() {
    var r = document.querySelector('#lockOrder input[type=radio]:checked');
    return (r && r.value === 'off') ? 'off' : 'lock';
  }

  /* 勾选/取消 → 立刻落盘 + 刷新说明。锁车那枚 disabled，浏览器不会给它发 change。 */
  $$('#lockSteps input[type=checkbox]').forEach(function (x) {
    x.addEventListener('change', function () {
      if (x.disabled) return;
      // ★ 3.16.15：互斥对家先取消 —— 熄火 ⇄ 熄火候选，二者只能选一个。
      var foe = LOCK_STEP_EXCL[x.getAttribute('data-step')];
      if (foe && x.checked) {
        var fo = document.querySelector('#lockSteps input[data-step="' + foe + '"]');
        if (fo && fo.checked) fo.checked = false;
      }
      var sel = lockStepsSel();
      haptic(sel.length ? 'light' : 'medium');
      call('setLockSteps', sel.join(','));
      setLockChainHint(sel, lockOrderSel());
      toast(sel.length
        ? ('锁车动作已更新：' + sel.map(function (s) { return LOCK_STEP_CN[s]; }).join(' + ') + ' + 锁车')
        : '锁车动作已更新：只锁车', 'ok');
    });
  });

  /* ★★★ 3.20.39（用户 2026-10-27）：「把锁车和熄火的顺序做成可调的，让用户可以选择先做哪个。
     但最后一步一定是关车窗。这个顺序用户改完之后，云端和蓝牙都要做出相对应的变化。」
     · 落盘 = 原生 CredentialManager.LOCK_ORDER（key `lock_order`，值 'lock' / 'off'）；
     · 改完**下次锁车即生效**（三条通道每轮现读），不需要重启、不需要重进页面；
     · 选中态用 .opt.on（沿用 3.20.26 判据来源那套选项片）。 */
  $$('#lockOrder input[type=radio]').forEach(function (r) {
    r.addEventListener('change', function () {
      if (!r.checked) return;
      $$('#lockOrder input[type=radio]').forEach(function (x) {
        if (x !== r) x.checked = false;
        var lb = x.parentNode;
        if (lb && lb.classList) lb.classList.toggle('on', x.checked);
      });
      var ord = (r.value === 'off') ? 'off' : 'lock';
      haptic('light');
      call('setLockOrder', ord);
      setLockChainHint(lockStepsSel(), ord);
      toast('锁车顺序：' + lockSeqNames(lockStepsSel(), ord).join(' → '), 'ok');
    });
  });

  /* ★★★ 3.20.26（用户 2026-10-26）：「联动 500 毫秒间隔」+「加个自定义输入框，让用户根据
     他自己的车辆去自定义」。★ 3.20.33（用户 2026-10-27）：**默认值改为 500ms**（原为 0 = 不等待）。
     · 落盘 = 原生 AdvancedConfig（key `linkage.stepGapMs`），BleLinkage.lockStepGapMs() 每轮现读
       ⇒ 保存后**下一次锁车即生效**，不用重启、不用重进页面；
     · 前端先夹 0~3000 并回写输入框 —— 后端也会夹，但界面不回写就会出现「填 5000、实际存 3000」的假象；
     · 0 = 步骤之间不等待（背靠背连写，容易被车机丢帧）。 */
  (function initLockGap() {
    var el = $('inLockGap');
    if (!el) return;
    function submit() {
      var n = parseInt(String(el.value).replace(/[^0-9]/g, ''), 10);
      /* ★ 客户需求（2026-10-29「自定义输入项要有默认值」）：
         清空后原来是回落 0 = "步骤之间不等待"，用户以为"恢复默认"，实际存成了
         最激进的值（背靠背连写，车机容易丢步）。默认值就是 500，空就回 500。 */
      var restored = isNaN(n);
      if (restored) n = 500;
      n = Math.max(0, Math.min(3000, n));
      el.value = String(n);
      lockGapSentAt = Date.now();   // ★ 3.20.27：挡住"提交瞬间的旧快照"回显（见 renderLockSteps）
      haptic('light');
      call('setLockGap', String(n));
      if (restored) { toast('已恢复默认：500 毫秒', 'ok'); return; }
      toast(n === 0 ? '联动步骤间隔：不等待（步骤之间立刻发）'
                    : ('联动步骤间隔：' + n + ' 毫秒'), 'ok');
    }
    el.addEventListener('change', submit);
    el.addEventListener('keydown', function (e) {
      if (e.key === 'Enter') { submit(); el.blur(); }
    });
   })();

  /* ★★★ 3.21.80（用户「解锁 上锁阈值 需要添加手动输入的 拖动保留」）：
     进入/离开阈值加数字输入。与波形长按拖动写同一个 key（setRssiEnter / setRssiExit），
     两条路互相覆盖，后写者生效。回显 = bleState 的 rssiEnter / rssiExit。 */
  var rssiEnterSentAt = 0, rssiExitSentAt = 0;
  function echoRssiInputs(st) {
    if (!st) return;
    var en = $('inRssiEnter');
    if (en && st.rssiEnter != null && document.activeElement !== en
        && (Date.now() - rssiEnterSentAt) > 1500) en.value = String(st.rssiEnter);
    var ex = $('inRssiExit');
    if (ex && st.rssiExit != null && document.activeElement !== ex
        && (Date.now() - rssiExitSentAt) > 1500) ex.value = String(st.rssiExit);
  }
  (function initRssiInputs() {
    function bind(id, lo, hi, dflt, setter, sentRef) {
      var el = $(id);
      if (!el) return;
      function submit() {
        var n = parseInt(String(el.value).replace(/[^0-9\-]/g, ''), 10);
        if (isNaN(n)) n = dflt;
        n = Math.max(lo, Math.min(hi, n));
        el.value = String(n);
        if (sentRef === 'enter') rssiEnterSentAt = Date.now(); else rssiExitSentAt = Date.now();
        haptic('light');
        call(setter, String(n));
        toast((setter === 'setRssiEnter' ? '进入阈值' : '离开阈值') + '：' + n + ' dBm', 'ok');
      }
      el.addEventListener('change', submit);
      el.addEventListener('keydown', function (e) {
        if (e.key === 'Enter') { submit(); el.blur(); }
      });
    }
    bind('inRssiEnter', -90, -30, -70, 'setRssiEnter', 'enter');
    bind('inRssiExit', -100, -40, -80, 'setRssiExit', 'exit');
  })();

  /* ★ 用户 2026-10-26：「锁车复核时间 放在联动选择的那个下面」。
     · 原生 Param = auto.recheckLockMs（AdvancedConfig，cloud 组，默认 3000 / 500~20000），
       读取点 BleScanService.lockRecheckDelayMs()；写入仍走 advSet 桥，key 不变 ⇒ 存量值继续有效；
     · 前端先夹并回写（同「步骤间隔」的理由：后端会夹，界面不回写就是假的）；
     · 回显走 st.lockRecheckMs（见 renderLockSteps）。 */
  (function initLockRecheck() {
    var el = $('inLockRecheck');
    if (!el) return;
    var lastSent = null;
    function submit() {
      var n = parseInt(String(el.value).replace(/[^0-9]/g, ''), 10);
      if (isNaN(n)) n = 3000;
      n = Math.max(500, Math.min(20000, n));
      el.value = String(n);
      if (lastSent === n) return;   // change + blur 连着触发 → 去重
      lastSent = n;
      haptic('light');
      try { call('advSet', 'auto.recheckLockMs', String(n)); } catch (e) {}
      toast('锁车复核：最多等 ' + n + ' 毫秒', 'ok');
    }
    el.addEventListener('change', submit);
    el.addEventListener('blur', submit);
    el.addEventListener('keydown', function (e) {
      if (e.key === 'Enter') { submit(); el.blur(); }
    });
  })();

  /* ★ 3.15.17（#228，用户 2026-10-10「删除锁车失败警告」）：
     原「锁车失败告警音」开关（#swLockAlarmSound 监听 + setLockAlarmSoundHint）整块删除 ——
     对应的设置行已从 index.html 移除，留着监听会在元素缺失时抛 TypeError。
     随之消失的还有原生那条「锁车后 60 秒云端复核 → 没锁上就循环响铃 + 通知栏告警」链路
     （见 BleScanService）：车机上报有滞后，复核会把"其实锁上了"误判成没锁上。
     锁车结果照旧进控制台账、照旧在通知栏/日志里显示。 */

  [['swNear', 'setAutoNear'], ['swFar', 'setAutoFar'], ['swTempPark', 'setTempPark']].forEach(function (p) {
    $(p[0]).addEventListener('click', function () {
      var on = !this.classList.contains('on');
      this.classList.toggle('on', on);
      haptic(on ? 'light' : 'medium');
      call(p[1], on ? '1' : '0');
    });
  });

  /* ★★★ 3.20.22（用户 2026-10-25 定案）：**拉门自动上电** —— 开关 + 指令 2 选 1。
     · 开关单独绑（不塞进上面那个 forEach）：它还要连带显隐「拉门后发送」下拉与说明，
       并且要给一句人话提示，让用户知道选中的是哪条指令。
     · 下拉只允许 start（0x02 上电）/ ac_on（开空调），原生再判一次，传错也存不出第三种。
     ★★★ 3.20.26（用户 2026-10-26）：再加 **判据来源 云端/蓝牙二选一**。
       用户原话：「选蓝牙就默认现在的状态。自定义延时只出现在选云端后。」
     ★★★ 3.20.31（用户 2026-10-27）：「云端开门上电窗口期 60 秒，延迟 3 秒固定，
       **不再显示延时自定义输入**」⇒ 输入框整块删除（index.html 已删 #doorStartCloudRow），
       这里对应的监听/回显/提交一并移除；toast 改为"整窗一直查"。 */
  (function initDoorStart() {
    var sw = $('swDoorStart');
    var srcRow = $('doorStartSrcRow');
    function cmdCn() { return doorStartCmdCn(getDoorStartCmd()); }
    function isCloud() { return getDoorStartSrc() === 'cloud'; }
    /* ★ 3.20.35：**发指令走哪条通道** —— 与判据来源同一个选择，且**双向锁死**：
         · 判据云端车况 ⇒ 只走云端（一个蓝牙帧都不试）；
         · 判据蓝牙车况 ⇒ 只走蓝牙（失败就如实记失败，不转云端）。
       ⚠ 这是「拉门」功能自己的规则，与首页按钮的「蓝牙优先、失败转云端」互不影响。 */
    function chanCn() { return isCloud() ? '只走云端' : '只走蓝牙'; }
    function show(on) {
      var row = $('doorStartRow'), hint = $('doorStartHint');
      if (row) row.style.display = on ? '' : 'none';
      if (hint) hint.style.display = on ? '' : 'none';
      if (srcRow) srcRow.style.display = on ? '' : 'none';
    }
    if (sw) {
      sw.addEventListener('click', function () {
        var on = !this.classList.contains('on');
        this.classList.toggle('on', on);
        haptic(on ? 'light' : 'medium');
        call('setDoorStart', on ? '1' : '0');
        show(on);
        toast(on ? ('已开启：解锁后 60 秒内拉门 → ' + cmdCn() + '（' + chanCn() + '）')
                 : '拉门自动上电已关闭');
      });
    }
    /* 拉门后发送 = 三枚 radio（启动 / 上电 / 开空调，用户 2026-10-27）。
       三枚绑同一套逻辑，只有被点中的那枚触发 change（与「判据来源」同一写法）。 */
    $$('#doorStartRow input[type=radio]').forEach(function (r) {
      r.addEventListener('change', function () {
        if (!r.checked) return;
        setDoorStartCmdUI(r.value);
        haptic('light');
        call('setDoorStartCmd', getDoorStartCmd());
        toast('已生效：拉门后发送 ' + cmdCn() + '（' + chanCn() + '）');
      });
    });
    /* 判据来源 = 两枚 radio（用户：不要选择框，要单选按钮）。
       点中就落盘；两枚绑定同一逻辑，只有被选中的那枚会触发 change。
       ★ 3.20.31：不再有延时输入行要显隐（延时固定 3 秒）。 */
    $$('#doorStartSrcRow input[type=radio]').forEach(function (r) {
      r.addEventListener('change', function () {
        if (!r.checked) return;
        setDoorStartSrc(r.value);
        haptic('light');
        call('setDoorStartSource', getDoorStartSrc());
        show(sw ? sw.classList.contains('on') : false);
        toast(isCloud()
          ? '判据改为云端车况：解锁后立即开始查，整个 60 秒窗内一直查（每次取新数据）→ 只走云端'
          : '判据改为蓝牙车况：车况帧报「左前门 关→开」就发 → 只走蓝牙');
      });
    });
    show(sw ? sw.classList.contains('on') : false);
  })();

  /* ★★★ 3.16.70：「常连模式」开关删除。★★★ 3.16.72（用户「不用区分直连和公用了」）：
     连那行只读的「连接方式：纯直连（固定）」也删了 —— 界面上**完全不出现模式概念**。
     原生侧 BleRuntime.bleMode()/setBleMode()/alwaysConnected() 与桥方法 setAlwaysConn
     已一并删除（固定纯直连，没有任何切换入口）。 */

  /* ★★★ 3.16.22（用户 2026-10-16）：「趋势解锁」开关 + 「趋势跨度」输入框。
     · 开关单独绑：切换后要**立刻**露出 / 收起跨度行与说明，并给出人话提示，
       不等原生 onBleState 回来（回显也会兜一遍，保证一致）。
     · 跨度输入框：失焦 / 回车提交，前端先夹到 5~300，原生再夹一次并回读真实值。 */
  (function initNearTrend() {
    var sw = $('swNearTrend');
    if (sw) sw.addEventListener('click', function () {
      var on = !this.classList.contains('on');
      this.classList.toggle('on', on);
      haptic(on ? 'light' : 'medium');
      var row = $('nearTrendWinRow'), hh = $('nearTrendWinHint');
      if (row) row.style.display = on ? '' : 'none';
      if (hh) hh.style.display = on ? '' : 'none';
      var lg = $('lgEnter');
      if (lg) lg.style.display = '';   // ★ 3.16.44 绿线恒画恒可拖
      var sh = $('scopeHint');
      if (sh) {
        sh.textContent = '双指缩放 15 秒 ~ 10 分钟 · 单指左右拖动看历史 · 双击还原 · 长按 绿/橙 阈值线上下拖动设定';
      }
      call('setNearTrend', on ? '1' : '0');
      toast(on ? '趋势解锁已开启（看窗内是否持续走近，不再靠单帧突跳；进入阈值线照旧可见可拖）'
               : '趋势解锁已关闭（回到阈值判定）');
    });

    var el = $('inNearTrendWin');
    if (!el) return;
    /* ★ 初值 = 页面里已有的值（回显前是 HTML 的 40）。用户什么都没改就点别处 ⇒ 不空发一次指令、
       不刷一条「趋势跨度已更新」日志（否则用户看日志会以为设置被改过）。 */
    var lastSent = parseInt(el.value, 10);
    if (!isFinite(lastSent)) lastSent = null;
    function commit() {
      var sec = parseInt(el.value, 10);
      if (!isFinite(sec)) sec = 10;
      if (sec < 5) sec = 5;
      if (sec > 300) sec = 300;
      el.value = sec;
      if (lastSent === sec) return;      // 没改 / change + blur 连着触发 → 去重
      lastSent = sec;
      call('setNearTrendWinMs', String(sec));
      toast('趋势跨度 = ' + sec + ' 秒', 'ok');
    }
    el.addEventListener('change', commit);
    el.addEventListener('blur', commit);
    el.addEventListener('keydown', function (e) {
      if (e.key === 'Enter' || e.keyCode === 13) { try { el.blur(); } catch (e2) {} }
    });
  })();
  $('swKeeper').addEventListener('click', function () {
    var on = !this.classList.contains('on');
    this.classList.toggle('on', on);
    haptic(on ? 'light' : 'medium');
    if (on) call('keeperStart'); else call('keeperStop');
  });
  /* ★★★ 3.15.88：通知「媒体形态」开关（默认关；保活不住的机器可选开）。 */
  var swMS = $('swMediaStyle');
  if (swMS) swMS.addEventListener('click', function () {
    var on = !this.classList.contains('on');
    this.classList.toggle('on', on);
    haptic(on ? 'light' : 'medium');
    call('setMediaStyle', on ? '1' : '0');
    toast(on ? '已切换媒体形态（锁屏出控车大按钮）' : '已还原普通通知');
  });
  /* ★★★ 3.16.86（用户 2026-10-22「低频扫描 做成保活设置里可选项」）：
     保活卡「低频扫描保活」开关（默认关）。
     开 = 已绑车机时仍保留一路 BALANCED 广播扫描喂活进程（不改判定源，判定仍看直连 RSSI）；
     关 = 恢复 3.16.70 行为：已绑定 ⇒ 广播扫描整条停掉。
     原生侧主循环每轮现读该参数 ⇒ 0.5 秒内生效，不用重启。 */
  var swLS = $('swLowScan');
  if (swLS) swLS.addEventListener('click', function () {
    var on = !this.classList.contains('on');
    this.classList.toggle('on', on);
    haptic(on ? 'light' : 'medium');
    call('setLowScan', on ? '1' : '0');
    toast(on ? '低频扫描保活：已开启（略耗电，保活更稳）' : '低频扫描保活：已关闭（已绑车后不再扫广播）');
  });
  /* ★★★ 3.20.80（用户）：保活卡「隐藏最近任务卡片」开关。
     开 = IconSwitcher 把桌面入口切到 excludeFromRecents=true 的隐藏 alias，
     App 不进多任务列表，用户无法从最近任务划掉它（堵住「划掉卡片后保活拉不起来」）。 */
  var swHR = $('swHideRecents');
  if (swHR) swHR.addEventListener('click', function () {
    var on = !this.classList.contains('on');
    this.classList.toggle('on', on);
    haptic(on ? 'light' : 'medium');
    call('setHideRecents', on ? '1' : '0');
    toast(on ? '已开启：App 将从最近任务列表隐藏（只能从桌面图标进入）' : '已关闭：App 恢复正常多任务卡片');
  });

  /* ═══ ★★★ 3.16.90（用户 2026-10-23）：卡片中心 ═══
     ★ 修订：只保留锁屏媒体卡片通知四钮自定义。桌面卡片的设置撤出 App
     （按钮功能在卡片自己的设置页里调）；媒体会话键自动对齐四钮，不单独配置。
     · 目录与当前值由原生 cardCfg() push（onCardCfg）—— 一次拉全；
     · 改动逐键 setCardCfg(key, value)，原生侧即刷通知，无需重启。 */
  var cardCatalog = {};
  var cardCur = {};
  /* ★★★ 3.16.92（用户 2026-10-23「折叠展开 你能不能用以前的卡片方案呀？同一个界面，
     两种折叠方式。你感觉合理吗？」）：**删掉自造的「折叠」文字标签**，卡片中心并入
     全站统一的 `.card.foldable + .fold-head + .fold-body` 方案（点标题整行折叠，▾ 箭头）。
     折叠状态 = 父卡上的 `.folded` 类，由 document 上的全局委托统一管（见 initFoldCards），
     这里只负责「每次进设置页回到折叠」。 */
  function cardFold() {
    var c = $('cardCenterCard');
    if (c) c.classList.add('folded');
    // ★ 3.20.67（用户：「这个标签也是默认折叠的」）：桌面图标卡同样每次进设置页收起，
    //   只留标题 + 当前图标名。展开才看到四张缩略图和「放回桌面」按钮。
    var i = $('iconCard');
    if (i) i.classList.add('folded');
    /* ★★★ 3.21.79（用户「配置卡片没有折叠，默认打开设置是折叠的」）：
       设置页**全部**可折叠卡每次进页都收起 —— HTML 里的 folded 只兜首屏，
       用户上次展开过的也要归位。 */
    var sp = document.getElementById('page-settings');
    if (sp) {
      var cs = sp.querySelectorAll('.card.foldable');
      for (var k = 0; k < cs.length; k++) cs[k].classList.add('folded');
    }
  }
  /* ★ 3.16.92：**前端兜底目录** —— 原生 onCardCfg 万一没回来（老包 / 桥异常），
     下拉也不许是空的（用户会以为功能没做）。这里只做"最后一道兜底"，
     正常路径永远用原生推来的 catalog（两边都在 MediaCardCfg 里维护，顺序一致）。 */
  var CARD_FALLBACK = ['unlock','lock','trunk_open','trunk_close','ac_on','ac_off','find','flash',
                       'windows','start','off','temp_park_toggle','auto_toggle',
                       'near_unlock_toggle','far_lock_toggle','door_start_toggle','bg_toggle',
                       'none'];
  var CARD_FALLBACK_LABEL = {
    unlock:'车门解锁', lock:'车门上锁', trunk_open:'开后备箱', trunk_close:'关后备箱',
    ac_on:'空调开', ac_off:'空调关', find:'寻车', flash:'闪灯',
    windows:'关车窗', start:'启动', off:'熄火',
    temp_park_toggle:'临时下车', auto_toggle:'自动化开关',
    near_unlock_toggle:'走近解锁开关', far_lock_toggle:'离开锁车开关',
    door_start_toggle:'拉门自动上电开关', bg_toggle:'后台采集开关',
    none:'不执行（空值）'
  };
  function cardFillSels() {
    var ids = Object.keys(cardCatalog);
    if (!ids.length) {                     // 兜底：原生没推过来也别给空下拉
      CARD_FALLBACK.forEach(function (k) { cardCatalog[k] = CARD_FALLBACK_LABEL[k] || k; });
      ids = Object.keys(cardCatalog);
    }
    ['mcBtn1','mcBtn2','mcBtn3','mcBtn4'].forEach(function (id) {
      var sel = $(id); if (!sel) return;
      /* ★★★ 三修（用户截图：四钮全显示「车门解锁」= 默认值被吃）：
         读的键和写的键不是同一个 —— 原生 cardCfg 回的 media 里键是 **btn1..btn4**
         （MediaCardCfg.KEYS），而存储/写入用 **media.btn1..media.btn4**（AdvancedConfig）。
         之前读取也拼成 media.btnN ⇒ 一个都对不上 ⇒ cur 为空 ⇒ 浏览器选第一项。
         现在：读 btnN，写 media.btnN。 */
      var readKey = id.replace('mcBtn', 'btn');
      var cur = cardCur[readKey] || '';
      var opts = '';
      ids.forEach(function (cid) {
        opts += '<option value="' + cid + '"' + (cid === cur ? ' selected' : '') + '>' + cardCatalog[cid] + '</option>';
      });
      sel.innerHTML = opts;
    });
  }
  /* ★ 二修（下拉点不开/里面没东西的根因）：原生 push() 走的是 window.Q.onCardCfg
     （见 WebBridge.push：`window.Q&&window.Q.$fn&&…`）—— 之前挂在 window.onCardCfg
     上永远收不到事件，四个下拉框一片空白。真注册点在 window.Q 字面量里。 */
  window.__cardCfgPush = function (jsonStr) {
    try {
      var o = JSON.parse(jsonStr);
      if (o.error) { warn('卡片中心配置读取失败：' + o.error); return; }
      cardCatalog = o.catalog || {};
      cardCur = o.media || {};
      cardFillSels();
    } catch (e) { warn('卡片中心配置解析失败'); }
  };
  (function cardBind() {
    ['mcBtn1','mcBtn2','mcBtn3','mcBtn4'].forEach(function (id) {
      var sel = $(id); if (!sel) return;
      sel.addEventListener('change', function () {
        // 写入用存储键 media.btnN；读取（cardFillSels）用原生回的 btnN
        var key = id.replace('mcBtn', 'media.btn');
        cardCur[id.replace('mcBtn', 'btn')] = sel.value;
        call('setCardCfg', key, sel.value);
        toast('已生效：' + (cardCatalog[sel.value] || sel.value));
      });
    });
  })();

  /* ★★★ 3.15.95 修：openWatchQr / wqLog 在 3.15.94 UI 重构中被误删
     → 点「扫码授权钥匙」直接 ReferenceError，弹层永远弹不出来。按原职责重建。 */
  function wqLog(msg) {
    var el = $('wqLog');
    if (!el) return;
    var tt = new Date();
    var p = function (n) { return n < 10 ? '0' + n : '' + n; };
    var line = p(tt.getHours()) + ':' + p(tt.getMinutes()) + ':' + p(tt.getSeconds()) + '  ' + msg;
    if (el.textContent === '等待中…' || el.textContent === '已清空') el.textContent = line;
    else el.textContent += '\n' + line;
    el.scrollTop = el.scrollHeight;
  }
  /* ★★★ 3.16.3（用户 2026-10-16「安卓11为什么弹不出扫码」）：
     出码看门狗。原先这几处是裸取元素 + 外层 try{}catch{} **静默吞异常** ——
     只要任一元素缺失/或原生那边卡住，用户看到的就是「点了没反应、弹不出扫码」，
     而日志里一个字都没有。现在：元素逐个判空并如实报错 + 4 秒没进度就写清卡在哪。 */
  var wqLastEventAt = 0;
  /* ★★★ 3.16.13（用户 2026-10-16）：看门狗**自愈**计数 —— 超时不再只写一行提示，
     而是**自动强制重启一趟出码**（原生 start() 已支持强制重启，见 WatchQrService.start）。
     最多自动重试 2 次，之后只提示，避免弱网下无脑循环打服务器。 */
  var wqWatchdogRetry = 0;
  function wqWatchdog() {
    var mark = Date.now();
    wqLastEventAt = mark;
    setTimeout(function () {
      if (wqLastEventAt !== mark) return;              // 期间来过事件 ⇒ 链路在动，不打扰
      var sh = $('sheetWatchQr');
      if (!sh || sh.hidden) return;                    // 弹层已关
      var box = $('wqQrBox');
      if (box && !box.hidden) return;                  // 已经出码了
      if (wqWatchdogRetry < 2) {
        wqWatchdogRetry++;
        wqLog('⚠ 4 秒内原生没回进度 → 自动强制重启出码（第 ' + wqWatchdogRetry + ' 次）');
        try { call('watchQrStart'); } catch (e) {}
        wqWatchdog();
        return;
      }
      wqLog('⚠ 4 秒内原生没回任何进度 —— 出码请求疑似卡住（弱网常见）。');
      var hn = $('wqHint');
      if (hn) { hn.className = 'hint err'; hn.textContent = '出码超时：检查手机网络后点「重新出码」再试'; }
    }, 4000);
  }
  function openWatchQr() {
    var _sh = $('sheetWatchQr');
    if (!_sh) { toast('界面异常：授权弹层缺失，请截图反馈', 'err'); return; }
    wqWatchdogRetry = 0;                               // ★ 3.16.13：每趟重新计数
    _sh.hidden = false;
    var _qb = $('wqQrBox'); if (_qb) _qb.hidden = true;
    var _sb = $('wqSub');   if (_sb) _sb.textContent = '正在准备…';
    var _hn = $('wqHint');
    if (_hn) { _hn.className = 'hint'; _hn.textContent = '二维码会自动换新，请勿使用旧截图。'; }
    wqLog('等待中…');
    try { call('watchQrCancel'); } catch (e) {}
    /* ★ 3.16.3：原生 start() 若发现上一趟流程还挂着，现在会**强制重启**（不再静默 return）。 */
    try { call('watchQrStart'); } catch (e) { wqLog('调起原生扫码失败：' + e); }
    wqWatchdog();
  }

  /* ★★★ 2026-10-11（用户要求「恢复扫码入口」）：扫码授权按钮绑定。
     ★★★ 3.16.13 修（用户 2026-10-16「扫码不弹出：点扫码授权按钮，按钮变灰了，
        但是没有授权二维码出来」）—— **真因就在下面那条 if**：
       旧实现：本机已有授权会话（watchHasSession=1）→ 走 watchKeyRefresh **静默刷新**，
       **弹层根本不打开** —— 用户只看到按钮变灰（busy()），一张码都没出。
       而 watchKeyRefresh 是**原生异步桥**（scope.launch），JS 的 try/catch **抓不到**
       它的异步失败 ⇒ 刷新一挂，连一行提示都没有，只能杀进程恢复。
       扫过码的老用户 100% 踩这条死路 —— 这正是「部分用户扫码弹不出」的来源。
     ⇒ 现在：**点这颗按钮一律先出码**（按钮就叫「扫码授权钥匙」，点了就该有码）；
        有会话时**同时**后台静默刷新一次 —— 刷新成功才自动关弹层（老用户免再扫），
        刷新失败当没发生（用户手上始终有一张可扫的码），不再吞掉整条链路。 */
  $('btnKeySync').addEventListener('click', function () {
    busy(this, true);
    var self = this;
    var has = '0';
    try { has = call('watchHasSession') || '0'; } catch (e) {}
    openWatchQr();
    if (has === '1') {
      wqLog('本机有已授权记录，正在后台尝试免扫码刷新（失败也不影响手扫这张码）…');
      try { call('watchKeyRefresh'); } catch (e) { wqLog('免扫码刷新未调起：' + e); }
    }
    setTimeout(function () { busy(self, false); }, 3000);
  });
  $('btnWqCancel').addEventListener('click', function () {
    try { call('watchQrCancel'); } catch (e) {}
    $('sheetWatchQr').hidden = true;
    toast('已取消授权');
  });
  $('btnWqRetry').addEventListener('click', function () { openWatchQr(); });

  /* ★★★ 3.21.79（用户「扫码授权界面添加移除授权按钮 红色 并添加确认弹窗」）：
     通用确认弹窗（sheetConfirm）—— WebChromeClient 是空实现，window.confirm 在
     ColorOS/HyperOS 上不弹，破坏性操作必须用这个。 */
  var cfmCb = null;
  function showConfirm(title, msg, okLabel, onOk) {
    var sh = $('sheetConfirm');
    if (!sh) { if (onOk) onOk(); return; }
    $('cfmTitle').textContent = title || '确认';
    $('cfmMsg').innerHTML = msg || '';
    $('btnCfmOk').textContent = okLabel || '确认';
    cfmCb = onOk || null;
    sh.hidden = false;
  }
  if ($('btnCfmCancel')) $('btnCfmCancel').addEventListener('click', function () {
    cfmCb = null; $('sheetConfirm').hidden = true;
  });
  if ($('btnCfmOk')) $('btnCfmOk').addEventListener('click', function () {
    var cb = cfmCb; cfmCb = null; $('sheetConfirm').hidden = true;
    if (cb) cb();
  });
  /* 移除授权：清本机蓝牙钥匙材料（车机 MAC / 账号 / VIN 不动），之后需重新扫码。 */
  if ($('btnWqRemove')) $('btnWqRemove').addEventListener('click', function () {
    haptic('medium');
    showConfirm('移除授权？',
      '将清掉<b>本机的蓝牙钥匙授权</b>（扫码拿到的钥匙材料与会话），<b>需重新扫码</b>才能恢复蓝牙控车。<br>' +
      '车机绑定 MAC、比亚迪账号、VIN 都不动；账号+密码的老钥匙链路不受影响。',
      '移除', function () {
        var r = {};
        try { r = json(call('removeBtAuth'), {}) || {}; } catch (e) { r = {}; }
        if (r.ok === true) {
          toast('已移除本机授权（清了 ' + (r.cleared || 0) + ' 项钥匙材料），重新扫码可恢复', 'ok');
          try { call('watchQrCancel'); } catch (e) {}
          $('sheetWatchQr').hidden = true;
          try { loadBle(); } catch (e) {}
        } else {
          toast('移除失败（详见运行日志）', 'err');
        }
      });
  });
  /* ★★★ 3.15.13（用户 2026-10-09）：「去掉扫码授权这个按钮。包括出二维码的这个功能。」
     ⇒ 原 `#btnKeySync`（扫码授权钥匙）+ `#btnWqCancel` / `#btnWqRetry`（出码弹层两颗按钮）
       绑定一并删除；`openWatchQr()` 本身也已移除。
     ★★★ 3.15.40（用户 2026-10-10）：连「蓝牙直连 · 一键准备」这颗手动入口也删除 ——
       钥匙完全靠**登录 / 冷启动自动准备**（保存账号 force 备一次 + 冷启动按需补，见 BydLoginKeyFetch）。 */
  /* ★★★ 3.15.40（用户 2026-10-10）：「蓝牙直连 · 一键准备」按钮删除，其点击绑定一并移除。
     钥匙改为**登录后自动准备**（保存账号 force 备一次 + 冷启动按需补），无需手动入口。
     （原生 legacyPrepare 桥方法保留 —— [btnBleConn] 的点击里仍在静默调用它做一次兜底准备。） */

  /* ═══════════ ★★★ 2026-10-12（用户要求）：车机地址**自动选择**，不提供手动选择 ═══════════
     撤销 3.14.164 的「点圆环 → 扫描列出附近车机 → 用户点「选它」」入口。
     现在车机地址只由蓝牙钥匙自动带下来：
       · 走「登录直取」⇒ 云端返回的 bluetoothMacAddress（云端权威值）自动绑定；
       · 走「扫码授权」⇒ 扫码返回的车机地址自动绑定；
       · 两者都没有时，扫到车机并**握手验证通过**（密码学互证是本车）也会自动绑定
         —— 见原生 `BleScanService.autoLearn`。
     用户不再需要、也无法手动选车机。 */
  // ★ 3.14.6：日志功能已按用户要求整体移除（界面日志卡/导出/自动上传全删）

  function appendBleLog(msg) {
    var el = $('bleLog');
    if (!el) return;   // ★ 3.14.6：日志卡已移除，静默丢弃（调用方不用改）
    var t = new Date();
    var p = function (n) { return n < 10 ? '0' + n : '' + n; };
    var line = p(t.getHours()) + ':' + p(t.getMinutes()) + ':' + p(t.getSeconds()) + '  ' + msg;
    if (el.textContent === '等待事件…' || el.textContent === '已清空') el.textContent = line;
    else el.textContent += '\n' + line;
    el.scrollTop = el.scrollHeight;
  }

  /* ======= 行程（按上电 → 熄火切分） =======
     ★★★ 3.20.68（用户 2026-10-30）：「里程计算不应该是按照启动和熄火间隔算的吗？
     为什么断联也算」—— 他问得对，旧实现根本不是按行程：
     每拿到一份车况（不管来自云端、蓝牙、还是断联重连后的缓存）就跟上一条采样相减，
     差分有变化就记一条 ⇒「断联」也成了记录点，列表看着像"又跑了一趟"。

     现在：
       · 行程的开始 / 结束只认 engine_on（云端 powerGear：3=上电 / 1=熄火；
         蓝牙 0x3D 的熄火位）。engine_on 判不出（null）时既不开始也不结束 ——
         老钥匙断联时正是 null，绝不能把"断联"当成"熄火"。
       · 里程 = 熄火时的总里程 − 上电时的总里程，一次行程一笔；断联不产生条目。
       · 今日累计仍是"今天总里程净增量"（它问的是今天跑了多少公里，与行程条数无关）：
         今天首/末有效里程 + 昨天末条做跨日插值。
     诚实的边界：全程拿不到 engine_on 的车（云端一直不给 powerGear、蓝牙又没 0x3D），
       行程页会一直空着 —— 不猜、不拿断联凑数。 */
  var TRIP_KEY = 'qinl_trips';       // [{t0,t1,mi0,mi1,km}] 已结束的行程
  var TRIP_CUR = 'qinl_trip_cur';    // {t0,mi0,lastMi,lastSeen} 进行中
  var TRIP_DAY = 'qinl_trip_day';    // {"2026-10-30":{f,ft,l,lt}} 每日首末有效里程
  var TRIP_MI = 'qinl_trip_mi';      // {mi,t} 最后一次有效里程（防倒退/暴涨）
  var TRIP_MAX = 400;
  var TRIP_DAY_KEEP = 60;

  function loadTrips() {
    var a = json(localStorage.getItem(TRIP_KEY), []) || [];
    var out = [];
    for (var i = 0; i < a.length; i++) {
      var x = a[i] || {};
      // 只认新结构（有 km）。旧版存的"采样点"无法反推行程，升级后直接丢弃 ——
      // 留着只会让列表出现一堆 0 公里的假行程。
      if (x.km == null || x.t0 == null || x.t1 == null) continue;
      var km = Number(x.km);
      var mi0 = Number(x.mi0), mi1 = Number(x.mi1);
      if (!isFinite(km) || km <= 0.4) continue;
      if (!isFinite(mi0) || !isFinite(mi1) || mi1 < mi0) continue;
      out.push({ t0: x.t0, t1: x.t1, mi0: mi0, mi1: mi1, km: km, est: x.est ? 1 : 0 });
    }
    return out;
  }
  function saveTrips(a) { try { localStorage.setItem(TRIP_KEY, JSON.stringify(a.slice(-TRIP_MAX))); } catch (e) {} tripFlush(true); }

  /* ═══ ★★★ 3.20.94：行程数据的原生存档 ═══
     用户「我查询不到之前的里程数据」—— localStorage 一旦被清（换 WebView 内核、
     系统回收配额、手动清数据），历史整批消失且追不回。这里做一份原生 SharedPreferences
     备份：启动时两边取有值的一方，之后每次落盘都推一份过去。
     ⚠ 推的是四份 JSON **原文**，前端不做二次序列化 —— 结构升级时原生那份也不会被误解。 */
  var _tripFlushAt = 0;
  function tripFlush(force) {
    var now = Date.now();
    if (!force && now - _tripFlushAt < 5000) return;   // 非强制：5 秒最多一次（车况每来一份都会走）
    _tripFlushAt = now;
    try {
      call('tripStorePut', JSON.stringify({
        t: localStorage.getItem(TRIP_KEY) || '',
        c: localStorage.getItem(TRIP_CUR) || '',
        d: localStorage.getItem(TRIP_DAY) || '',
        m: localStorage.getItem(TRIP_MI) || ''
      }));
    } catch (e) {}
  }
  (function tripRestore() {
    try {
      var raw = call('tripStore');
      var o = raw ? json(raw, null) : null;
      if (!o) return;
      var pairs = [[TRIP_KEY, o.t], [TRIP_CUR, o.c], [TRIP_DAY, o.d], [TRIP_MI, o.m]];
      var pulled = 0;
      for (var i = 0; i < pairs.length; i++) {
        var k = pairs[i][0], v = pairs[i][1];
        if (k && v && !localStorage.getItem(k)) { localStorage.setItem(k, v); pulled++; }
      }
      if (pulled) { try { console.log('[trip] 已从原生存档恢复 ' + pulled + ' 份'); } catch (e) {} }
      else tripFlush();   // 本地有、原生空 ⇒ 反向写一次，把备份建起来
    } catch (e) {}
  })();

  function dayKey(ts) {
    var d = new Date(ts * 1000);
    function p(n) { return (n < 10 ? '0' : '') + n; }
    return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate());
  }
  function loadDays() { return json(localStorage.getItem(TRIP_DAY), {}) || {}; }
  function saveDays(o) {
    var ks = Object.keys(o).sort();
    while (ks.length > TRIP_DAY_KEEP) { delete o[ks.shift()]; }
    try { localStorage.setItem(TRIP_DAY, JSON.stringify(o)); } catch (e) {}
    tripFlush(true);
  }

  /* 每一次有效里程都更新"今天档案"。返回 false = 这次读数不合理（倒退/暴涨），别拿它算里程。
     ★★★ 3.20.96（用户：「确保每天的里程采样数据正确、准确」）：
     原来只要「比上次多 200km 以上」就一律判脏数据 —— 隔夜跑了趟长途、或者 App 一天没开，
     当天档案就整天不更新，那天直接变空白/0。现在按**时间跨度**分开判：
       · 倒退                    ⇒ 脏数据，不记（换车/换账号会一直卡，这是既有行为）
       · 6 小时内涨 > 200km      ⇒ 脏数据，不记（一次采样间隔内不可能跑这么多）
       · 6 小时以上涨 > 200km    ⇒ 正常长途，照记
       · 涨 > 2000km             ⇒ 离谱，不记 */
  function noteMileage(mi, t) {
    var last = json(localStorage.getItem(TRIP_MI), null);
    if (last && isFinite(Number(last.mi)) && Number(last.mi) > 0) {
      var d = mi - Number(last.mi);
      var gapH = (t - Number(last.t || 0)) / 3600;
      if (d < -0.5) return false;
      if (d > 2000) return false;
      if (d > 200 && gapH < 6) return false;
    }
    try { localStorage.setItem(TRIP_MI, JSON.stringify({ mi: mi, t: t })); } catch (e) {}
    tripFlush();
    var days = loadDays(), k = dayKey(t), e = days[k];
    if (!e) days[k] = { f: mi, ft: t, l: mi, lt: t };
    else { e.l = mi; e.lt = t; }
    saveDays(days);
    return true;
  }

  /* 车况每来一份就过一遍。 */
  function recordSample(b) {
    if (!b || b.empty) return;
    /* ★ 3.20.96：缓存态（stale / 沿用上一份好数据）**不进里程采样**。
       那份 mileage 可能是几小时前的旧值，记进当天档案会把"首次/末次"读错位，
       一天的里程就被算歪。宁可当天少一条，也不写一条错的。 */
    if (b.stale) return;
    var mi = Number(b.mileage);
    var miOk = isFinite(mi) && mi > 0;
    var eng = (b.engine_on === true || b.engine_on === false) ? b.engine_on : null;
    var now = Math.floor(Date.now() / 1000);
    var cur = json(localStorage.getItem(TRIP_CUR), null);
    var changed = false;
    /* ★★★ 3.21.06（用户 2026-11-04「为什么里程没有统计到」）：
       补记要用"上一次采样"的里程/时刻，必须先读、再让 noteMileage 覆盖掉。 */
    var prevRec = json(localStorage.getItem(TRIP_MI), null);
    var prevMi = (prevRec && isFinite(Number(prevRec.mi))) ? Number(prevRec.mi) : null;
    var prevT = (prevRec && isFinite(Number(prevRec.t))) ? Number(prevRec.t) : null;
    var mileOk = miOk ? noteMileage(mi, now) : false;

    if (eng === true) {
      if (!cur) {
        cur = { t0: now, mi0: (miOk && mileOk) ? mi : null, lastMi: (miOk && mileOk) ? mi : null, lastSeen: now };
        changed = true;
      } else {
        if (miOk && mileOk && (cur.lastMi == null || mi >= cur.lastMi)) {
          if (cur.mi0 == null) cur.mi0 = mi;
          if (mi !== cur.lastMi) changed = true;
          cur.lastMi = mi;
        }
        cur.lastSeen = now;
      }
      try { localStorage.setItem(TRIP_CUR, JSON.stringify(cur)); } catch (e) {}
      tripFlush();
    } else if (eng === false) {
      /* 只有"明确熄火"才结束行程 —— 这是本次修复的核心。 */
      if (cur) {
        var km = (miOk && mileOk && cur.mi0 != null && mi >= cur.mi0) ? (mi - cur.mi0) : null;
        if (km != null && km >= 0.5) {
          var arr = loadTrips();
          arr.push({ t0: cur.t0, t1: now, mi0: cur.mi0, mi1: mi, km: km });
          saveTrips(arr);
        }
        try { localStorage.removeItem(TRIP_CUR); } catch (e) {}
        tripFlush(true);
        changed = true;
      } else if (miOk && mileOk && prevMi != null && prevT != null) {
        /* ★★★ 3.21.06（用户 2026-11-04「为什么里程没有统计到」）——**补记**。
           现场：测试车 今日累计 26.0 km，行程记录却一条都没有（只有昨天那条 3.0 km）。
           根因不是里程算错，是"上电那一刻没人看着"：
             dayKm（今日累计）只要首末两次里程采样就能算出来，所以它有数；
             而行程条目要求 engine_on 由 true→false 走完一个闭环 —— 采样只在界面收到车况时
             发生，人开车时 App 在后台/被停扫/WebView 已销毁，全程没采到过 powerGear=3
             ⇒ 这一趟从来没"开始"过，熄火时也就没有可结算的 cur ⇒ 列表空白。
           ⇒ 采到「明确熄火」且没有进行中的行程时，用**上一次有效采样 → 这次**的里程增量补一条。
           边界（宁可漏，不可编）：
             · 两次采样都必须是"明确熄火"（本分支只在 eng===false 里跑），断联不算；
             · 间隔 ≤ 24h：再长就可能是好几天没开 App，堆成一条没有意义；
             · 增量 0.5 ~ 500 km：超过 500km 视为脏数据/换车，不记；
             · 只补一次：noteMileage 已把 TRIP_MI 推到本次，下一次增量就是 0。
           条目带 est=1，列表上标「（补记）」—— 时间区间是真实的采样区间，不是伪造的分段。 */
        var dMi = mi - prevMi;
        var gapH = (now - prevT) / 3600;
        if (dMi >= 0.5 && dMi <= 500 && gapH > 0.05 && gapH <= 24) {
          var a2 = loadTrips();
          a2.push({ t0: prevT, t1: now, mi0: prevMi, mi1: mi, km: dMi, est: 1 });
          saveTrips(a2);
          changed = true;
        }
      }
    } else if (cur) {
      /* 判不出上电状态（老钥匙断联、云端没给 powerGear）：行程原样挂着，
         只把里程往前推。绝不在这里结束行程把断联算成一次出车。 */
      if (miOk && mileOk && cur.lastMi != null && mi > cur.lastMi && mi - cur.lastMi <= 200) {
        cur.lastMi = mi;
        cur.lastSeen = now;
        changed = true;
        try { localStorage.setItem(TRIP_CUR, JSON.stringify(cur)); } catch (e) {}
      tripFlush();
      }
    }
    if (changed || curPage === 'trips') renderTrips();
  }

  function renderTrips() {
    var b = lastBrief || {};
    $('stMileage').textContent = fmtNum(b.mileage);
    /* ★★★ 3.20.96：四张统计卡原样恢复（3.20.94 改成五格紧凑条是越权改动）。 */
    var _pureEv = isPureEv(b);
    var _hevCard = $('stHevCard');
    if (_hevCard) _hevCard.style.display = _pureEv ? 'none' : '';
    var _tripStats = $('tripStats');
    if (_tripStats) _tripStats.classList.toggle('ev', _pureEv);
    $('stHev').textContent = fmtNum(b.hev_mileage);
    var ev = (b.mileage != null && b.hev_mileage != null) ? (Number(b.mileage) - Number(b.hev_mileage)) : null;
    $('stEv').textContent = ev != null ? fmtNum(ev) : '--';
    var _cons = b.consumption || '--';
    var _ce = $('stConsume');
    if (_ce) { _ce.textContent = _cons; _ce.classList.toggle('long', String(_cons).length > 8); }

    /* ── 今日累计 ── */
    var today = new Date(); today.setHours(0, 0, 0, 0);
    var t0 = Math.floor(today.getTime() / 1000);
    var kmToday = dayKm(loadDays(), dayKey(t0 + 60));
    var _todayEl = $('tripToday');
    if (_todayEl) _todayEl.textContent = (kmToday != null) ? kmToday.toFixed(1) : '--';

    /* ═══ 行程记录 = 每条一段，本地采样（★ 3.20.97）═══
       用户 2026-11-04：「我什么时间让你给我做成了每天一行了？我只是让你做成能查询的历史，
       当天正常显示每条啊，查询历史也要查询的详细的每条啊」
       ⇒ 3.20.96 的"每天一行"撤掉，恢复成**每条行程一行**（上电→熄火一段一条），
          当天和历史都是明细。只保留两处与列表无关的精度修复（stale 不采样 / 长途不误杀）。

       文字压短规则（用户：「文字信息变短一点 超长了一行显示不下了」）：
         · 同一天结束的：  `11-04 05:12 → 06:30`
         · 跨天结束的：    `11-03 22:10 → 11-04 00:35`
         · 行驶中的：      `11-04 05:12 → 行驶中` */
    var arr = loadTrips();
    var cur = json(localStorage.getItem(TRIP_CUR), null);
    var list = $('tripList');
    if (!arr.length && !cur) {
      list.innerHTML = '<div class="empty">还没有行程 —— 车一上电开始记、熄火结算一笔</div>';
      return;
    }
    var html = '';
    if (cur) {
      var run = (cur.mi0 != null && cur.lastMi != null && cur.lastMi >= cur.mi0) ? (cur.lastMi - cur.mi0) : null;
      html += '<div class="trip-item"><span class="tm">' + tripSpan(cur.t0, null)
        + '</span><span class="mi">' + (run != null ? run.toFixed(1) + ' km' : '--') + '</span></div>';
    }
    var rev = arr.slice().reverse().slice(0, 200);
    for (var i = 0; i < rev.length; i++) {
      var x = rev[i];
      html += '<div class="trip-item"><span class="tm">' + tripSpan(x.t0, x.t1)
        + (x.est ? ' ·补记' : '')
        + '</span><span class="mi">' + x.km.toFixed(1) + ' km</span></div>';
    }
    list.innerHTML = html;
  }

  /* 行程的时间段文案：同一天结束 → 起点带日期、终点只带时分；跨天 → 两边都带日期。 */
  function tripSpan(t0, t1) {
    var a = new Date(toMs(t0));
    if (isNaN(a.getTime())) return '--';
    function p(n) { return (n < 10 ? '0' : '') + n; }
    var day0 = a.getFullYear() + '-' + p(a.getMonth() + 1) + '-' + p(a.getDate());
    var hm0 = p(a.getHours()) + ':' + p(a.getMinutes());
    if (t1 == null) return day0.slice(5) + ' ' + hm0 + ' → 行驶中';
    var z = new Date(toMs(t1));
    if (isNaN(z.getTime())) return day0.slice(5) + ' ' + hm0;
    var day1 = z.getFullYear() + '-' + p(z.getMonth() + 1) + '-' + p(z.getDate());
    var hm1 = p(z.getHours()) + ':' + p(z.getMinutes());
    return (day1 === day0)
      ? day0.slice(5) + ' ' + hm0 + ' → ' + hm1
      : day0.slice(5) + ' ' + hm0 + ' → ' + day1.slice(5) + ' ' + hm1;
  }

  /* ★★★ 3.20.96：某一天的里程（公里）。
     ① 当天拿到 ≥2 次采样：末 − 首。这是最准的口径，不掺任何估算。
     ② 当天只拿到 1 次采样：退到「昨天最后一次 → 今天这次」——
        那一跳里必然含了当天的行驶量；**只有昨天也采到过才算**，否则返回 null。
        否则连续两三天没开 App 时，第一天的量会被整个堆到回归那天。
     ③ 当天采到多次但总里程没变：0（车没动，这是准确值，不是缺数据）。 */
  function dayKm(days, k) {
    var e = days && days[k];
    if (!e) return null;
    var f = Number(e.f), l = Number(e.l);
    if (!isFinite(f) || !isFinite(l)) return null;
    if (l > f) return l - f;
    if (Number(e.ft) !== Number(e.lt)) return 0;      // 采到多次、确实没动
    var p = days[prevDayKey(k)];
    if (!p) return null;
    var pl = Number(p.l);
    if (!isFinite(pl) || pl > l) return null;
    return l - pl;
  }
  function prevDayKey(k) {
    try {
      var a = String(k).split('-');
      var d = new Date(Number(a[0]), Number(a[1]) - 1, Number(a[2]));
      d.setDate(d.getDate() - 1);
      function p(n) { return (n < 10 ? '0' : '') + n; }
      return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate());
    } catch (e) { return ''; }
  }

  /* ═══════════ 车辆能耗（★ 3.15.17 / #226） ═══════════
     数据源 = 云端 `/vehicleInfo/vehicle/getEnergyConsumption`
     （原生 BydLocal.energy → push onEnergy，见 WebBridge.energy）。
     · 官方 App 的「充电记录」是**充电地图 / 订单**体系（时间 / 地点 / 金额 / 充了多少度），
       不在本工程已验证的车云域内，公开资料也查不到端点 —— **不猜、不试**。
       这里给的是车云域里**确有其数据**的能耗：最近 50km 电耗/油耗、终身平均、7 天趋势。
     · 请求节奏：进「行程」页按需拉一次，成功后 10 分钟内不重复拉；要新的点「刷新」。
       **绝不进轮询** —— 这是新增的云端请求，别放大。
     · 字段名以云端原文为准（camelCase）；这里 camel/snake 两种都兼容取，
       万一云端换写法也只掉成 "--"，不抛异常。 */
  var enData = null, enAt = 0, enBusy = false;
  /* ★★★ 3.15.19（#226）：本机已确认该端点**不存在**（实测 HTTP 404）
     ⇒ 一旦知道就**不再请求、不再显示**（见下方 maybeLoadEnergy / onEnergy）。 */
  var enUnsupported = false;
  var EN_TTL = 10 * 60 * 1000;

  function enNum(o, camel, snake) {
    if (!o) return null;
    var v = (o[camel] !== undefined) ? o[camel] : o[snake];
    if (v === null || v === undefined || v === '') return null;
    var n = Number(v);
    return isFinite(n) ? n : null;
  }
  function enSub(d, camel, snake) { return (d && (d[camel] || d[snake])) || {}; }
  /* 有油量/油续航 ⇒ 按混动合并视图拉；否则纯电视图（两种视图返回的"腿"不同） */
  function enPowerType() {
    var b = lastBrief || {};
    return (enNum(b, 'fuel', 'fuel') > 0 || enNum(b, 'fuel_range', 'fuel_range') > 0) ? '2' : '0';
  }
  function maybeLoadEnergy(force) {
    /* ★★★ 3.15.19（#226）：端点已确认不存在 ⇒ **连桥都不调**（原生侧也早就停了，这里是省一次 IPC）。 */
    if (enUnsupported) return;
    if (enBusy) return;
    if (!force && enData && (Date.now() - enAt) < EN_TTL) { renderEnergy(); return; }
    enBusy = true;
    var h = $('enHint'); if (h) h.textContent = '正在查询…';
    call('energy', enPowerType());
  }
  /* ★ 3.15.19（#226）：整块「车辆能耗」默认隐藏（index.html 里 #secEnergy 带 display:none），
     只有**真拿到数据**才显示 —— 拿不到就当作没有这个功能，用户看不到任何报错。 */
  function showEnergy() { var e = $('secEnergy'); if (e) e.style.display = ''; }
  function renderEnergy() {
    var d = enData || {};
    var near = enSub(d, 'nearestEnergyConsumption', 'nearest_energy_consumption');
    var cum = enSub(d, 'cumulativeEnergyConsumption', 'cumulative_energy_consumption');
    var sg = enSub(d, 'selfGraph', 'self_graph');
    var arr = sg.energyConsumption || sg.energy_consumption || [];
    var uEv = near.evUnit || near.ev_unit || 'kWh/100km';
    var uOil = near.oilUnit || near.oil_unit || 'L/100km';

    var nev = enNum(near, 'avgEvConsumption', 'avg_ev_consumption');
    var noi = enNum(near, 'avgOilConsumption', 'avg_oil_consumption');
    var aev = enNum(cum, 'avgEvConsumption', 'avg_ev_consumption');
    var aoi = enNum(cum, 'avgOilConsumption', 'avg_oil_consumption');

    function put(id, v) { var e = $(id); if (e) e.textContent = v != null ? v.toFixed(1) : '--'; }
    put('enNearEv', nev); put('enNearOil', noi); put('enAvgEv', aev); put('enAvgOil', aoi);

    var list = $('enTrend');
    if (list) {
      if (!arr || !arr.length) {
        list.innerHTML = '<span class="empty">暂无趋势数据</span>';
      } else {
        var mx = 1;
        for (var i = 0; i < arr.length; i++) { var v = Number(arr[i]); if (isFinite(v) && v > mx) mx = v; }
        var html = '';
        for (var j = 0; j < arr.length; j++) {
          var vv = Number(arr[j]); if (!isFinite(vv)) vv = 0;
          var hh = Math.max(2, Math.round(vv / mx * 46));
          html += '<span class="en-bar" title="' + arr[j] + '"><i style="height:' + hh + 'px"></i><b>'
            + vv.toFixed(1) + '</b></span>';
        }
        list.innerHTML = html;
      }
    }
    var hint = $('enHint');
    if (hint) {
      var oilShown = (noi != null || aoi != null);
      hint.textContent = '电耗单位 ' + uEv + (oilShown ? ' · 油耗单位 ' + uOil : '')
        + ' · 更新于 ' + fmtTimeSec(Math.floor(Date.now() / 1000));
    }
  }

  $('btnEnRefresh').addEventListener('click', function () { maybeLoadEnergy(true); });

  /* ★ 3.20.68：清空要把行程 / 进行中 / 每日档案 / 里程基线一起清 ——
     只删 TRIP_KEY 的话，"今日累计"和"行驶中"会立刻用残留数据把列表又填回来。 */
  $('btnTripClear').addEventListener('click', function () {
    try {
      localStorage.removeItem(TRIP_KEY);
      localStorage.removeItem(TRIP_CUR);
      localStorage.removeItem(TRIP_DAY);
      localStorage.removeItem(TRIP_MI);
    } catch (e) {}
    /* ★ 3.20.94：清空必须把**原生那份备份一起洗掉** —— 否则下次启动 tripRestore
       会把刚删掉的历史原样写回来，用户会以为"清空按钮没用"。 */
    tripFlush(true);
    renderTrips(); toast('行程记录已清空');
  });

  /* ═══════════ 设置 ═══════════ */
  /* ★★★ 3.15.36（用户 2026-10-10）：「云端功能默认全部禁止…禁止 = 不参加任何耗电活动」。
     云端车况的 5 秒静默轮询 = 一条常驻定时器。**未配置比亚迪账号时一律不注册**：
       · 登录态来源 = config().byd_user（本机加密读，零网络）；
       · 登录成功（onSync）/ 退登 / 进账户页 → loadConfig() 都会再调本函数同步启停。 */
  var cloudPollTimer = null;
  function syncCloudPoll(on) {
    if (on) {
      if (cloudPollTimer) return;
      cloudPollTimer = setInterval(function () {
        var p = document.querySelector('.nav-item.active');
        if (p && p.dataset.page === 'home') refreshStatus(true, false);   // 静默轮询吃本地缓存
      }, 5000);
    } else if (cloudPollTimer) {
      clearInterval(cloudPollTimer);
      cloudPollTimer = null;
    }
  }

  /* ★★★ 3.15.83（用户 2026-10-11「为什么这个上面不显示版本号和历史更新日志」）：
     把「关于」版本号 + 「更新日志」渲染**独立成本函数**。
     原实现只写在 loadConfig() 里，而 loadConfig() 仅挂在「账户」页切换分支
     （见下方 showPage 的 id==='account'）；但这两张卡是放在「设置」页
     ⇒ 冷启动后直接点右上角 ⚙️ 进设置页时，loadConfig() 从没跑过，
        版本/当前版本/日志正文一直是 HTML 里的占位符 '--'。
     现改为：账户页、设置页两个分支都调本函数 ⇒ 填充与页面归属解耦。
     （原封不动搬过来，只加 $() 空值保护，逻辑与 3.15.61 一致。） */
  /* ★★★ 3.21.37（用户 2026-11-06）：
     「更新日志做成服务器实时更新的，不内置固定死，每次打开 APP 拉一下。
      如果服务器不可用，就显示服务器故障，暂时不可用。」
     ⇒ 原来那 1000 多行硬编码历史已整段删除；内容来自原生 DocsStore
       （GET <服务器>/changelog），前端只负责渲染。
       ⚠ 四种状态必须分开显示，不能一律当成「有内容」：
         ok    拉到过、最近一次也成功
         stale 有上次的内容，但这次没拉到 → 照常显示 + 顶部讲清「这是上次的」
         fail  一份都没有（首次装 / 清过数据）→ 整块换成故障提示 + 重试
         empty 还没拉完 → 转圈，并在前台最多补读 6 次
       服务器坏了却拿旧内容冒充「现在」，比什么都不显示更糟 —— 所以 stale 一定带说明。 */
  var _chgTimer = null, _chgTry = 0, _chgVerName = '';

  function fmtAgo(ms) {
    if (!ms) return '未知';
    var s = Math.max(0, Math.round((Date.now() - ms) / 1000));
    if (s < 60) return '刚刚';
    if (s < 3600) return Math.round(s / 60) + ' 分钟前';
    if (s < 86400) return Math.round(s / 3600) + ' 小时前';
    return Math.round(s / 86400) + ' 天前';
  }

  /** 渲染更新日志正文；返回 true = 已经有结论（ok / stale / fail），false = 还在等。 */
  function paintChangelogBody(verName) {
    var _cb = $('chgBody'); if (!_cb) return true;
    if (verName) _chgVerName = verName;
    var r = json(call('docs'), {}) || {};
    var d = r.changelog || {};
    var state = String(d.state || 'empty');
    var raw = String(d.body || '');
    var doc = null;
    if (raw) { try { doc = JSON.parse(raw); } catch (e) { doc = null; } }

    if (!doc && state !== 'fail') {
      _cb.innerHTML = '<div class="chg-note">正在从服务器读取…</div>';
      if (_chgTry < 6) {
        _chgTry++;
        if (_chgTimer) clearTimeout(_chgTimer);
        _chgTimer = setTimeout(function () { paintChangelogBody(_chgVerName); }, 1500);
      } else {
        _cb.innerHTML = '<div class="chg-fail"><b>服务器故障，暂时不可用</b>' +
          '<div class="chg-fail-sub">一直没读到更新日志，稍后再试。</div>' +
          '<button class="btn btn-ghost chg-retry" id="btnChgRetry">重试</button></div>';
      }
      return false;
    }
    if (!doc) {
      _cb.innerHTML = '<div class="chg-fail"><b>服务器故障，暂时不可用</b>' +
        '<div class="chg-fail-sub">连不上更新日志服务器，稍后再试。</div>' +
        '<button class="btn btn-ghost chg-retry" id="btnChgRetry">重试</button></div>';
      return true;
    }

    var h = '';
    if (state === 'stale') {
      h += '<div class="chg-note warn">服务器暂时连不上 —— 下面是上次取到的内容（' +
           fmtAgo(Number(d.at) || 0) + '）</div>';
    }
    (doc.versions || []).forEach(function (blk) {
      if (!blk || !blk.v) return;
      h += '<div class="chg-ver">' + blk.v +
           (blk.v === verName ? '<span class="chg-tag">当前</span>' : '') + '</div>';
      (blk.items || []).forEach(function (it) {
        h += '<div class="chg-item">' + it + '</div>';
      });
      // ★ 3.15.90：服务器上有这版安装包、且不是当前版本 ⇒ 日志下面附「下载」。
      if (APK_VERS[blk.v] && blk.v !== verName) {
        h += '<button class="chg-dl" data-v="' + blk.v + '">⬇ 下载 v' + blk.v + '</button>';
      }
    });
    if (state === 'ok') {
      h += '<div class="chg-note">以上内容来自服务器 · 更新于 ' + fmtAgo(Number(d.at) || 0) + '</div>';
    }
    _cb.innerHTML = h || '<div class="chg-note">服务器上暂时没有内容。</div>';
    return true;
  }

  /* 「重试」：走一次原生重新拉，1.2 秒后再读（拉取在后台线程，不会卡界面）。 */
  document.addEventListener('click', function (e) {
    var t = e.target;
    if (!t || t.id !== 'btnChgRetry') return;
    try { call('refreshDocs'); } catch (_) {}
    _chgTry = 0;
    var cb = $('chgBody');
    if (cb) cb.innerHTML = '<div class="chg-note">正在重新连接服务器…</div>';
    setTimeout(function () { paintChangelogBody(_chgVerName); }, 1200);
  });

  function renderAboutChangelog() {
    var v = json(call('version'), {}) || {};
    var _av = $('abVersion');
    if (_av) _av.textContent = (v.name || '--') + ' (' + (v.code || '--') + ')';
    /* ★★★ 3.16.x（用户 2026-10-15）：主界面底部导航栏下方常驻版本行。
       不随标签切换消失，用户截图报问题时一眼可辨版本；与设置页「关于」同源同值。 */
    var _aver = $('appVer');
    if (_aver) _aver.textContent = 'BYD 控车 v' + (v.name || '--') + '（build ' + (v.code || '--') + '）';
    /* ★★★ 3.21.38：首页顶栏那颗版本角标。启动时 boot() 就调这个函数，
       所以打开 App 立刻有值，不用等切到设置页。 */
    var _tbv = $('tbVer');
    if (_tbv) _tbv.textContent = 'v' + (v.name || '--');
    /* ★ 3.21.37：这里只留「当前版本 + 转交正文渲染」，历史列表不再内置。 */
    var _cv = $('chgVer');
    if (_cv) _cv.textContent = (v.name || '--');
    _chgTry = 0;
    paintChangelogBody(v.name || '');
  }

  function loadConfig() {
    var c = json(call('config'), {}) || {};
    try { cardFold(); } catch (e) {}        // ★ 3.16.92：每次进设置页，卡片中心恒折叠
    try { cardsFold(); } catch (e) {}       // ★ 3.16.92：小爱卡片区同样恒折叠
    try { call('cardCfg'); } catch (e) {}   // ★ 3.16.90：卡片中心配置一并拉（onCardCfg 回）
    // ★★★ 2026-09-29 本地化：服务器四项（host/port/key/master）已从界面彻底移除 ——
    //   App 直连比亚迪云，不再有中间那台机器。这里只回填真正还在用的字段。
    $('cfBemfa').value = c.bemfa || '';
    // ★★★ 3.14.178：同步"已保存"快照 —— change 监听靠它判断用户是否真的改过（避免白提交、白弹提示）
    if ($('cfBemfa')) $('cfBemfa').dataset.saved = c.bemfa || '';
    // ★ 3.20.51：后台自动停扫两项回填（WiFi 名单 / 定时段）
    if ($('inpBgWifi')) { $('inpBgWifi').value = c.bg_wifi || ''; $('inpBgWifi').dataset.saved = c.bg_wifi || ''; }
    if ($('inpBgSched')) { $('inpBgSched').value = c.bg_sched || ''; $('inpBgSched').dataset.saved = c.bg_sched || ''; }
    /* ★ 3.20.63：停扫信号门槛回填（真值在原生 AdvancedConfig `bgstop.wifiRssi`，
       这里读的是 config() 里带出来的那个数；写回统一走 advSet，不新增第二个写入口）。 */
    if ($('bgWifiRssiIn')) {
      var _wr = (c.bg_wifi_rssi == null || c.bg_wifi_rssi === '') ? '-70' : String(c.bg_wifi_rssi);
      $('bgWifiRssiIn').value = _wr;
      $('bgWifiRssiIn').dataset.saved = _wr;
    }
    // ★ 3.20.61：值回填后同步刷新蓝牙页那两行摘要
    try { refreshBgStop(); } catch (e) {}
    // ★ 3.12.3 修：比亚迪账号/密码/控制 PIN 此前只在界面上摆着、没有回显与保存
    //   （loadConfig/saveConfig 都漏了 byd_* 三个字段），导致「没地方登录比亚迪账户」。
    $('cfUser').value = c.byd_user || '';
    $('cfPass').value = c.byd_pass || '';
    $('cfPin').value = c.byd_pin || '';
    // ★★★ 2026-10-12（用户要求）：回显「登录时获取蓝牙钥匙」勾选态（缺省 / 空 = 勾选）。
    if ($('cfGetKey')) $('cfGetKey').checked = (c.login_get_key !== '0');
    /* ★★★ 3.14.190（2026-10-08 深夜）：**撤销 3.14.189 的「账号一改就清空 PIN 框」**。
       为什么撤（同一台机、同一套代码的实测对照，实锤）：
         · 23:21:44 账号 HASH_A（PIN PIN_A / md5 MD5_A）⇒ verify `code=0` → remoteControl **`code=0`**，全链路通；
         · 23:24:36 账号 HASH_B（PIN **空**，日志「未配置 PIN → 跳过 PIN 校验」）⇒ remoteControl **`code=780`**。
       ⇒ `code=780`（云端原文「控制失败，请退出App重新登录后再试」）的真因 = **库里 PIN 是空的**，
         既不是会话过期、也不是身份档（两次都是 idt=2，一次成、一次败）。
       而 PIN 为什么会变空：189 这段监听会在用户**任何一次**改动账号框时**静默清空 PIN 框**
       —— 23:24:06 用户填的 PIN_B 还在（verify 回了 code=3），23:24:36 就没了。
       用户没注意就点了保存 ⇒ 库里 PIN 被写空 ⇒ 780。
       ⇒ 也就是说，189 为了防「带旧 PIN」加的这段，直接制造了 780，用更大的问题换了更小的问题。
       现在改为**完全不动用户的输入**：换账号后 PIN 该不该改，让云端在 verify 时说了算
       （填错 ⇒ `code=3 密码错误，您今天还有N次机会`，界面会原样报出来，用户自然知道要换）。
       原生侧（WebBridge.saveConfig）那条「换账号这一轮 + 提交值与库中一模一样 ⇒ 丢弃」**保留** ——
       它条件严格、会打日志，而且**不会碰用户正在输入的新值**。 */
    // ★ 3.14.72：车辆 VIN 输入框已删除 —— 登录后云端自动下发，界面不再回显/保存。
    // ★★★ 3.14.177：「运行日志」卡片整体删除 ⇒ 这里的 log_host / log_port 回填
    //   与「日志上传」状态行（kvLogUp）一并删除。
    //   ★ 3.21.76：后台自动上传也停了（`LogUploader` 只剩空实现），
    //     那行「上传地址由原生内置」已经不再成立 —— 日志只存内存，出口只有「导出诊断包」。
    // ★★★ 3.14.179：原「老钥匙手机号」输入框回显已删（界面入口取消）。
    //   `c.ble_phone` 仍由原生侧保存并在 uid 候选链中使用。
    // 两条实时状态：云直连有没有会话 / 小爱语音 MQTT 在不在
    setKV('cfgCloud', c.cloud_on === '1' ? '已登录' : '未登录（填好后保存即会自动登录）',
      c.cloud_on === '1' ? 'ok' : 'warn');
    // ★ 3.15.111：钥匙授权角标按扫码会话还原（冷启动不记住「已授权」会让用户以为授权丢了）
    try { var ka = $('tagKeyAuth'); if (ka && c.watch_on === '1') ka.textContent = '已授权'; } catch (e) {}
    setKV('cfgMqtt', c.mqtt_on === '1' ? '已在线' : (c.bemfa ? '未连接（服务启动中）' : '未启用（没填 UID）'),
      c.mqtt_on === '1' ? 'ok' : '');
    // ★ 3.14.101：控车队列（用户「延迟高」时要看得见"在等前面几条"）
    var qw = parseInt(c.queue_wait || '0', 10) || 0;
    setKV('cfgQueue', qw > 0 ? ('排队中 ' + qw + ' 条 —— 正在按顺序下发') : '空闲',
      qw > 0 ? 'warn' : 'ok');
    renderAboutChangelog();
    // ★ 3.15.31：账户页那颗按钮按登录态切「保存账户并测试 / 退出登录」
    try { setAcctBtn(c.cloud_on === '1'); } catch (e) {}
    // ★★★ 3.15.36：按登录态同步云端轮询定时器（未配置比亚迪账号 → 停；已配置 → 起）
    try { syncCloudPoll(!!((c.byd_user || '').trim()) || c.watch_on === '1'); } catch (e) {}
    var saved = null;
    try { saved = localStorage.getItem(THEME_KEY); } catch (e) {}
    applyTheme(saved || 'system');
  }


  /* ★★★ 3.15.31（用户 2026-10-10）：「取消登录这个按钮。『保存账户并测试』这个按钮
     点完确认登录完成之后，把它显示成退出登录不就好了吗？」——
     账户卡只留**一颗** #btnSaveCfg，按登录态切换职责（并排的 #btnLogout 已删除）：
       · 未登录 → 「保存账户并测试」：保存凭据 + 直连比亚迪云自检；
       · 已登录 → 「退出登录」    ：清账号凭据（**蓝牙钥匙保留**，退出后照样蓝牙控车）。
     判据 = 原生 loadConfig 回填的 cloud_on（'1' = 有云会话 = 已登录）。 */
  function setAcctBtn(loggedIn) {
    var el = $('btnSaveCfg');
    if (!el) return;
    el.dataset.logged = loggedIn ? '1' : '0';
    el.textContent = loggedIn ? '退出登录' : '保存账户并测试';
    el.classList.toggle('btn-logout', !!loggedIn);
  }
  function acctLoggedIn() {
    var el = $('btnSaveCfg');
    return !!(el && el.dataset.logged === '1');
  }

  /* ★★★ 2026-10-11（用户规格）：「登录」四步可视化 ——
     ① 登录（账号/密码/控制密码）② 账户身份（主/授权）③ 车辆 VIN ④ 蓝牙钥匙。
     每步由原生 onLoginStep 推来（index/ok/msg），这里逐条点亮；四步全绿后
     原生 loginFlow 会把 cloud_on 置 1，按钮随之切「退出登录」。 */
  var loginStepsData = {};
  var LOGIN_STEP_NAMES = { 1: '登录', 2: '账户身份', 3: '车辆 VIN', 4: '蓝牙钥匙' };
  function renderLoginStepsAll() {
    var box = $('loginSteps'); if (!box) return;
    box.style.display = '';
    var html = '';
    for (var i = 1; i <= 4; i++) {
      var s = loginStepsData[i];
      var mark = !s ? '○' : (s.ok ? '✓' : '✗');
      var cls = !s ? '' : (s.ok ? ' ok' : ' err');
      var body = s ? (s.msg ? '：' + maskPlate(s.msg) : '') : '（等待中）';
      html += '<div class="hint' + cls + '" style="margin:2px 0">' +
        mark + ' ' + i + '. ' + LOGIN_STEP_NAMES[i] + body + '</div>';
    }
    box.innerHTML = html;
  }

  $('btnSaveCfg').addEventListener('click', function () {
    var btn = this, hint = $('cfgHint');
    /* ── 已登录 → 退出登录（只清账号凭据，不动蓝牙钥匙）── */
    if (acctLoggedIn()) {
      var lr = json(call('logoutAccount'), {}) || {};
      if (lr.ok === false) { toast(lr.msg || '退出失败', 'err'); return; }
      ['cfUser', 'cfPass', 'cfPin'].forEach(function (id) {
        var el = $(id); if (el) el.value = '';
      });
      if (hint) { hint.className = 'hint'; hint.textContent = lr.msg || '已退出登录（蓝牙钥匙已保留）'; }
      toast(lr.msg || '已退出登录（蓝牙钥匙已保留）', 'ok');
      setAcctBtn(false);
      try { loadConfig(); } catch (e) {}
      try { loadBle(); } catch (e) {}
      return;
    }
    /* ── 未登录 → 保存账户 + 走「四步登录」（登录 / 账户身份 / VIN / 蓝牙钥匙）── */
    busy(btn, true);
    hint.className = 'hint';
    hint.textContent = '正在保存账户…';
    var r = json(call('saveConfig', JSON.stringify({
      bemfa: $('cfBemfa').value.trim(),
      // ★ 3.12.3 修：补上比亚迪凭据的保存（原生侧 saveConfig 已支持 byd_user/byd_pass/byd_pin，
      //   落盘前由 CredentialManager 做 AES 加密，绝不写明文）。
      byd_user: $('cfUser').value.trim(),
      byd_pass: $('cfPass').value.trim(),
      byd_pin: $('cfPin').value.trim(),
      // ★★★ 2026-10-12（用户要求）：登录时是否自动获取蓝牙钥匙（'1' 勾选 / '0' 取消）。
      //   原生据此决定四步登录第④步是否取钥匙、以及冷启动是否自动补取。
      get_key: ($('cfGetKey') && $('cfGetKey').checked) ? '1' : '0'
    })), {}) || {};
    if (r.ok === false) {
      hint.className = 'hint err'; hint.textContent = r.msg || '保存失败';
      busy(btn, false); return;
    }
    hint.className = 'hint';
    // ★ 客户需求（2026-10-29）：原生对"留空的账号/密码/PIN"是**保留原值**而不是清空，
    //   它会带回一句 msg。这里必须显示出来，否则用户以为清空成功了。
    hint.textContent = r.msg ? (r.msg + '，正在登录（四步）…') : '账户已保存，正在登录（四步）…';
    loginStepsData = {};
    renderLoginStepsAll();
    call('loginFlow');
  });

  /* ★★★ 3.14.184：控制 PIN 的「显示 / 隐藏」眼睛。
     密码框默认看不到内容 —— PIN 填错时用户毫无察觉（尤其"全角数字"这类看着一模一样的输入）。
     点一下切明文，让他自己核对一遍再保存。纯显示层，不参与任何提交逻辑。 */
  /* ★★★ 3.15.34（用户 2026-10-10）：「比亚迪登录密码也增加小眼睛」——
     把 3.14.184 给控制 PIN 做的这套控件抽成 bindEye()，密码框一并复用。 */
  var bindEye = function (eyeId, pwdId) {
    var eye = $(eyeId), box = $(pwdId);
    if (!eye || !box) return;
    eye.addEventListener('click', function () {
      var show = box.type === 'password';
      box.type = show ? 'text' : 'password';
      eye.classList.toggle('on', show);
      haptic('light');
    });
  };
  bindEye('cfPinEye', 'cfPin');
  bindEye('cfPassEye', 'cfPass');

  /* ★★★ 3.14.178（用户：「改版之后巴法云 UID 填写后无法自动登录，又要返回到上面的
     『保存并测试连接』按钮点一下，下面才能登录」）：
     3.14.177 把「巴法云 UID」输入框搬进了「小爱卡片」折叠区（#cardsBody），
     而保存按钮 #btnSaveCfg 留在上面的设置页主体里 —— 用户在卡片里填完 UID 后
     根本看不到、也不会想到要滚回去点那个按钮，于是 MQTT 一直不连、卡片一直显示「未连接」。

     现在：**UID 失焦且值有变化 → 立刻自动保存 + 自动重连 MQTT**，不必回到上面点任何按钮。
     ⚠ 只提交 `bemfa` 一个键：saveConfig 只覆盖传进来的键，其余配置原样保留；
       原生侧同时已改成「只在比亚迪凭据变化时才作废云会话」（见 WebBridge.saveConfig），
       所以改 UID 不会把车况的云会话清掉。 */
  if ($('cfBemfa')) {
    $('cfBemfa').addEventListener('change', function () {
      var v = this.value.trim();
      if (v === (this.dataset.saved || '')) return;      // 值没变 → 不重复提交
      this.dataset.saved = v;
      var r = json(call('saveConfig', JSON.stringify({ bemfa: v })), {}) || {};
      if (r.ok === false) { toast('小爱卡片保存失败：' + (r.msg || '未知原因'), 'err'); return; }
      haptic('light');
      toast(v ? '小爱卡片已保存，正在连接…' : '小爱卡片已关闭（UID 已清空）', 'ok');
    });
  }

  /* ★ 3.20.51（用户）：后台自动停扫的两行输入 —— 失焦即存即生效。
     原生 saveConfig 收到键后会立刻 AutoPause.sync：填了家里的 WiFi 且此刻正连着
     就当场停后台；清空了就恢复。 */
  /* ★★★ 3.20.61（用户 2026-10-29 23:1x）：「WiFi 定时停扫 这个和蓝牙抑制放到一起；
     wifi 用选择连接过的 wifi，定时用时间选择器；注意弹窗和 ui 保持主题一致 好看」。

     界面全换成「点按钮 → 弹层选」，但**落盘仍走上面那两条 change 路线**
     （inpBgWifi / inpBgSched 只是挪成 hidden 的数据载体）：
     判据、格式校验、原生 AutoPause.sync 一个字都没改，改的只有"怎么填"。 */

  function bgEsc(x) {
    return String(x == null ? '' : x).replace(/&/g, '&amp;')
      .replace(/"/g, '&quot;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
  }
  function bgPad2(x) { x = String(x); return x.length < 2 ? ('0' + x) : x; }
  function bgToMin(h, m) { return (parseInt(h, 10) || 0) * 60 + (parseInt(m, 10) || 0); }
  function bgFmtHM(mins) {
    mins = ((mins % 1440) + 1440) % 1440;
    return bgPad2(Math.floor(mins / 60)) + ':' + bgPad2(mins % 60);
  }

  /* ══════════════════════════════════════════════════════════════════
     ★★★ 3.20.68（用户 2026-10-30）：「WiFi 和定时 功能 做成一个按钮。点开之后是
     这两个的设置页。这个里面可以设置多场景。每一个场景选一个 WiFi，每个场景信号值
     单独设置。定时功能也分多个场景。这两个都默认是一个场景，但用户可以点添加场景。」

     数据源只有一个：原生 `BgScene`（prefs 里的 JSON 场景表）。
       · 读  bgScenes()      → {wifi:[{ssid,rssi,on,usable}], times:[{start,end,on,usable}], max, defRssi, stat}
       · 写  bgScenesSet({wifi,times}) 整表覆盖 → 原生存盘 + 立刻重判 + 重排复核闹钟
     前端**不留第二份真相**：每次改动整表提交，回来的结果覆盖本地缓存再重画。

     ⚠ 老的 hidden input（inpBgWifi / inpBgSched）和全局信号门槛输入框已删 ——
       那条路表达不了「每场景一个门槛」，留着只会让人以为改了没生效。
     ══════════════════════════════════════════════════════════════════ */
  var BG = { wifi: [], times: [], max: 8, defRssi: -70, stat: {} };
  var bgTimer = null;
  var wifiPickOne = -1;   // >=0：单选模式，正在给第几条 WiFi 场景选
  var tpPickOne = -1;     // >=0：正在给第几条定时场景选时段

  function bgNorm() {
    if (!BG.wifi.length) BG.wifi = [{ ssid: '', rssi: BG.defRssi, on: true, usable: false }];
    if (!BG.times.length) BG.times = [{ start: '', end: '', on: true, usable: false }];
  }

  function bgUse(w) {
    return String(w.ssid || '').trim() !== '' && w.on !== false;
  }
  function bgTUse(t) {
    return String(t.start || '').trim() !== '' && String(t.end || '').trim() !== '' && t.on !== false;
  }

  function bgLoad(cb) {
    var r = {};
    try { r = json(call('bgScenes'), {}) || {}; } catch (e) { r = {}; }
    if (r && !r.error) {
      if (r.wifi && r.wifi.length) BG.wifi = r.wifi;
      if (r.times && r.times.length) BG.times = r.times;
      BG.max = Number(r.max || 8);
      BG.defRssi = Number(r.defRssi || -70);
      BG.stat = r.stat || {};
    }
    bgNorm();
    /* ★ 3.21.24：充电停采开关的状态要在这里同步一次 ——
       #bgSummary 那行摘要（在蓝牙页）要用它，而用户可能从没进过子页。 */
    try { paintChargeSwitch(); } catch (e) {}
    bgPaint();
    if (cb) cb();
  }

  /** 整表提交（350ms 防抖：连点开关不会打出一串提交）。 */
  function bgSave(immediate) {
    if (bgTimer) { clearTimeout(bgTimer); bgTimer = null; }
    function run() {
      var body = JSON.stringify({ wifi: BG.wifi, times: BG.times });
      var r = {};
      try { r = json(call('bgScenesSet', body), {}) || {}; } catch (e) { r = {}; }
      if (!r || r.error || r.ok === false) {
        toast((r && (r.msg || r.error)) || '保存失败', 'err');
        return;
      }
      if (r.wifi && r.wifi.length) BG.wifi = r.wifi;
      if (r.times && r.times.length) BG.times = r.times;
      if (r.stat) BG.stat = r.stat;
      bgNorm();
      bgPaint();
    }
    if (immediate) run();
    else bgTimer = setTimeout(run, 350);
  }

  /* ★★★ 3.21.80：与原生 BleRuntime.ssidMatch 同口径 —— 精确相等 + 频段后缀变体。
     3.21.79 的边界前后缀还是太宽（改名后互为后缀仍命中，用户实测「改名了还识别着」）；
     现在只有「精确相等」或「剥掉 -5G/-2.4G 等频段尾巴后相等」才算命中。 */
  function ssidHit(a0, b0) {
    var a = String(a0 || '').trim(), b = String(b0 || '').trim();
    if (!a || !b) return false;
    if (a === b) return true;
    function band(s) {
      var m = s.match(/[-_. －＿．]((5|2\.4|2|6)[Gg](Hz)?)$/);
      return m ? s.slice(0, m.index) : s;
    }
    return band(a) === band(b);
  }

  /** 渲染两个场景列表（WiFi / 定时）。每改一处都整表重画 —— 场景最多 8 条，代价可忽略。 */
  function bgPaint() {
    bgNorm();
    var curSsid = String((BG.stat && BG.stat.ssid) || '');

    var wb = $('wifiSceneList');
    if (wb) {
      var h = '';
      BG.wifi.forEach(function (s, i) {
        var empty = !String(s.ssid || '').trim();
        var cur = '';
        if (!empty && curSsid && ssidHit(curSsid, s.ssid)) {
          var onNow = Number(BG.stat.on || 0) === 1;
          var dbm = Number(BG.stat.rssi == null ? -127 : BG.stat.rssi);
          cur = '<span class="scene-cur' + (onNow ? '' : ' weak') + '">' +
                (onNow ? '正在停扫' : (dbm + 'dBm 未达门槛')) + '</span>';
        }
        h += '<div class="scene' + (s.on ? '' : ' off') + '" data-kind="wifi" data-idx="' + i + '">' +
             '<div class="scene-h">' +
               '<span class="scene-sw' + (s.on ? ' on' : '') + '" data-act="toggle"><i></i></span>' +
               '<span class="scene-nm' + (empty ? ' empty' : '') + '">' +
                 (empty ? '未选择 WiFi' : bgEsc(s.ssid)) + '</span>' +
               '<button class="scene-tg" data-act="pick">' + (empty ? '选择' : '更换') + '</button>' +
               (BG.wifi.length > 1 ? '<button class="scene-del" data-act="del">×</button>' : '') +
             '</div>' +
             '<div class="scene-m">' +
               '<span class="scene-k">信号门槛</span>' +
               '<input class="scene-thr" data-act="thr" type="text" inputmode="numeric" ' +
                 'autocomplete="off" value="' + Number(s.rssi || BG.defRssi) + '">' +
               '<span class="scene-u">dBm</span>' + cur +
             '</div>' +
           '</div>';
      });
      wb.innerHTML = h;
    }
    if ($('tagWifiCnt')) {
      var wn = 0;
      BG.wifi.forEach(function (x) { if (bgUse(x)) wn++; });
      $('tagWifiCnt').textContent = wn + ' / ' + BG.wifi.length + ' 生效';
    }

    var tb = $('timeSceneList');
    if (tb) {
      var g = '';
      BG.times.forEach(function (t, i) {
        var empty = !String(t.start || '').trim() || !String(t.end || '').trim();
        var night = '';
        if (!empty) {
          var sa = String(t.start).split(':'), sb = String(t.end).split(':');
          var sm = bgToMin(sa[0], sa[1]), em = bgToMin(sb[0], sb[1]);
          night = sm > em ? '<span class="scene-night">跨夜</span>' : '';
        }
        g += '<div class="scene' + (t.on ? '' : ' off') + '" data-kind="time" data-idx="' + i + '">' +
             '<div class="scene-h">' +
               '<span class="scene-sw' + (t.on ? ' on' : '') + '" data-act="toggle"><i></i></span>' +
               '<span class="scene-time' + (empty ? ' empty' : '') + '">' +
                 (empty ? '未选择时段' : (bgEsc(t.start) + ' → ' + bgEsc(t.end))) + '</span>' + night +
               '<button class="scene-tg" data-act="pick">' + (empty ? '选择' : '更改') + '</button>' +
               (BG.times.length > 1 ? '<button class="scene-del" data-act="del">×</button>' : '') +
             '</div>' +
           '</div>';
      });
      tb.innerHTML = g;
    }
    if ($('tagTimeCnt')) {
      var tn = 0;
      BG.times.forEach(function (x) { if (bgTUse(x)) tn++; });
      $('tagTimeCnt').textContent = tn + ' / ' + BG.times.length + ' 生效';
    }

    bgSummaryPaint();
    paintBgWifiSig();
  }

  /** 蓝牙页那行摘要（入口下面）。 */
  function bgSummaryPaint() {
    var el = $('bgSummary');
    if (!el) return;
    var wn = 0, tn = 0;
    BG.wifi.forEach(function (x) { if (bgUse(x)) wn++; });
    BG.times.forEach(function (x) { if (bgTUse(x)) tn++; });
    var head = (wn ? ('WiFi ' + wn + ' 个场景') : 'WiFi 未设') +
               ' ｜ ' + (tn ? ('定时 ' + tn + ' 段') : '定时未设') +
               /* ★ 3.21.24：第三条（充电）—— 第三项后加，老用户看不出区别，但"有没有开"必须可见 */
               ' ｜ ' + (chargePauseOn ? '充电停采 开' : '充电停采 关');
    var now = [];
    try {
      if (Number(BG.stat.on || 0) === 1) now.push('正在按 WiFi 停扫');
      if (Number(BG.stat.sched || 0) === 1) now.push('正在定时停扫');
      if (Number(BG.stat.charge || 0) === 1) now.push('正在按充电停扫');
      /* ★ 3.21.36：第四条停采条件（临时下车 + 媒体蓝牙连着）。原生 bgStat.temp 上报，
         不写出来用户会以为"明明勾了临时下车，为什么界面还说正在扫描"。 */
      if (Number(BG.stat.temp || 0) === 1) now.push('临时下车·媒体蓝牙连着');
    } catch (e) {}
    el.textContent = head + '　·　' + (now.length ? now.join(' + ') : '当前照常扫描');
  }

  /** 兼容老调用点（loadConfig / 保存后）：重新拉一次并重画。 */
  function refreshBgStop() {
    bgLoad();
  }

  /* 实时结论那一行：结论句子由原生给（verdict），前端不自己再拼一套 —— 两处口径迟早打架。 */
  function paintBgWifiSig() {
    var box = $('bgSigLine');
    if (!box) { bgSummaryPaint(); return; }
    var r = (BG.stat && !BG.stat.error) ? BG.stat : {};
    if (r.error) { box.textContent = '状态读取失败：' + r.error; return; }
    var txt;
    /* ★★★ 3.21.52（用户 2026-11-07）：「手动优先级永远最高」—— 用户亲手按的停止，
       必须单独说，不能混在"后台采集已停（定时时段内）"里。后者是临时的、会自己恢复；
       前者不会。用户看到"已停"却分不清哪种，就会反复开关找原因。 */
    if (Number(r.userOff || 0) === 1) {
      txt = '采集已停止（手动）· 需点「启动采集」才会恢复';
    } else if (Number(r.paused || 0) === 1) {
      txt = '后台采集已暂停';
      if (Number(r.on || 0) === 1) {
        txt += '（WiFi：' + String(r.ssid || '-') + ' ' +
          (Number(r.known || 0) === 1 ? (Number(r.rssi) + ' dBm') : '信号不可读') +
          '，门槛 ' + Number(r.thr) + '）';
      }
      if (Number(r.sched || 0) === 1) txt += '（定时时段内）';
      /* ★ 3.21.15：充电停采也是"为什么要停"的一种，必须写出来，否则用户以为功能坏了 */
      if (Number(r.charge || 0) === 1) txt += '（手机正在充电）';
      /* ★ 3.21.36：临时下车停采 —— 车没熄火、人还在车边，媒体蓝牙一断就恢复 */
      if (Number(r.temp || 0) === 1) txt += '（临时下车·媒体蓝牙连着，车未熄火）';
    } else {
      txt = '照常扫描 · ' + (r.verdict || '没有命中任何场景');
      if (Number(r.wifi || 0) === 1) {
        /* ★ 3.20.72：区分「没连 WiFi」和「连着但系统不给名字」——
           后者去开精确定位就能好，写成"未连"会让用户以为功能坏了、怎么调都没用。 */
        if (r.ssid && String(r.ssid).length) {
          txt += '｜当前 ' + String(r.ssid) + ' ' +
            (Number(r.known || 0) === 1 ? (Number(r.rssi) + ' dBm') : '信号不可读');
        } else {
          /* ★★★ 3.21.64（用户「Wifi 的定位权限恢复到 50 版本」）：
             读 WiFi 名 = 读位置敏感字段，12+ 必须有「位置」权限，而且要「始终」那一档 ——
             只有「仅在使用时允许」时，一划掉后台系统就按后台处理，SSID 立刻变 unknown。
             这是"划掉后台停扫失效、打开 App 又正常"的唯一原因。 */
          txt += '｜已连 WiFi，但读不到名字 → 位置权限要选「始终允许」' +
                 '（系统设置 → 应用 → BYD 控车 → 权限 → 位置）。只给「仅在使用时允许」时，' +
                 '划掉后台就读不到 WiFi 名，停扫会失效';
        }
      } else {
        txt += '｜当前未连 WiFi';
      }
    }
    box.textContent = txt;
    bgSummaryPaint();
  }
  window.__bgWifiRepaint = function () { try { paintBgWifiSig(); } catch (e) {} };

  /* ── 场景交互（事件委托：列表是整表重画的，逐个绑定会随重画丢）── */
  function bgClick(e) {
    var t = e.target;
    if (!t || !t.closest) return;
    var box = t.closest('.scene');
    if (!box) return;
    var kind = box.getAttribute('data-kind');
    var idx = parseInt(box.getAttribute('data-idx'), 10);
    if (isNaN(idx)) return;
    var actEl = t.closest('[data-act]');
    var act = actEl ? actEl.getAttribute('data-act') : '';
    haptic('light');

    if (act === 'toggle') {
      if (kind === 'wifi') BG.wifi[idx].on = !BG.wifi[idx].on;
      else BG.times[idx].on = !BG.times[idx].on;
      bgPaint();
      bgSave(true);
      return;
    }
    if (act === 'del') {
      if (kind === 'wifi' && BG.wifi.length > 1) BG.wifi.splice(idx, 1);
      if (kind === 'time' && BG.times.length > 1) BG.times.splice(idx, 1);
      bgPaint();
      bgSave(true);
      toast('已删除该场景', 'ok');
      return;
    }
    if (act === 'pick') {
      if (kind === 'wifi') wifiOpen(idx);
      else tpOpen(idx);
    }
  }

  if ($('wifiSceneList')) $('wifiSceneList').addEventListener('click', bgClick);
  if ($('timeSceneList')) $('timeSceneList').addEventListener('click', bgClick);

  /* 门槛输入：失焦/回车才提交（每键提交会拿半截数字当门槛） */
  function bgThrCommit(inp) {
    var host = inp.closest('.scene');
    if (!host) return;
    var idx = parseInt(host.getAttribute('data-idx'), 10);
    if (isNaN(idx) || !BG.wifi[idx]) return;
    var raw = String(inp.value || '').replace(/[^0-9\-]/g, '');
    var n = parseInt(raw, 10);
    if (isNaN(n)) n = BG.defRssi;
    n = Math.max(-95, Math.min(-40, n));      // 与原生夹取口径一致
    inp.value = String(n);
    if (Number(BG.wifi[idx].rssi) === n) return;
    BG.wifi[idx].rssi = n;
    haptic('light');
    bgSave(true);
  }
  document.addEventListener('change', function (e) {
    var t = e.target;
    if (t && t.getAttribute && t.getAttribute('data-act') === 'thr') bgThrCommit(t);
  }, true);
  document.addEventListener('keydown', function (e) {
    var t = e.target;
    if (e.key !== 'Enter' || !t || !t.getAttribute) return;
    if (t.getAttribute('data-act') === 'thr') { try { t.blur(); } catch (x) {} }
  }, true);

  /* 添加场景 —— 「用户可以点 WiFi 或者定时下面的添加场景来添加更多」 */
  if ($('btnAddWifi')) $('btnAddWifi').addEventListener('click', function () {
    if (BG.wifi.length >= BG.max) { toast('最多 ' + BG.max + ' 个 WiFi 场景', 'warn'); return; }
    haptic('light');
    BG.wifi.push({ ssid: '', rssi: BG.defRssi, on: true, usable: false });
    bgPaint();
    bgSave(true);
    wifiOpen(BG.wifi.length - 1);
  });
  if ($('btnAddTime')) $('btnAddTime').addEventListener('click', function () {
    if (BG.times.length >= BG.max) { toast('最多 ' + BG.max + ' 个定时场景', 'warn'); return; }
    haptic('light');
    BG.times.push({ start: '', end: '', on: true, usable: false });
    bgPaint();
    bgSave(true);
    tpOpen(BG.times.length - 1);
  });

  /* 入口 / 返回 —— 「WiFi 和定时 做成一个按钮」 */
  /* ★★★ 3.21.15（用户 2026-11-04）：「加入手机充电关闭采集开关 默认关，
     和定时 wifi 功能一样，不充电就开始采集」 */
  function paintChargeSwitch() {
    var sw = $('swChargePause');
    if (!sw) return;
    var on = false;
    try { on = call('chargePause') === '1'; } catch (e) {}
    chargePauseOn = on;
    sw.classList.toggle('on', on);
  }
  /* ★★★ 3.21.24（用户 2026-11-04）：「WiFi 停扫和定时这个里面我们加了电量，但你卡片上没更新文字」
     ⇒ 入口卡片那行摘要（#bgSummary）要把充电这一条也写出来，否则用户在蓝牙页只看得到
       "WiFi 未设 ｜ 定时未设"，完全不知道还有第三个条件、更不知道它是不是开着。 */
  var chargePauseOn = false;
  if ($('swChargePause')) $('swChargePause').addEventListener('click', function () {
    var on = !this.classList.contains('on');
    this.classList.toggle('on', on);
    haptic(on ? 'light' : 'medium');
    try { call('setChargePause', on ? '1' : '0'); } catch (e) {}
    toast(on ? '已开启：充电时停止采集，拔掉充电器立即恢复'
             : '已关闭：充电时也照常采集');
    setTimeout(function () { try { refreshBgStop(); } catch (e) {} }, 400);
  });

  /* 停在子页时 3 秒刷一次「现在」那行；页面不可见直接跳过，不白烧 CPU */
  setInterval(function () {
    if (document.hidden) return;
    var box = $('bgSigLine');
    if (!box || box.offsetParent === null) return;
    var r = {};
    try { r = json(call('bgStopStat'), {}) || {}; } catch (e) { return; }
    if (r && !r.error) { BG.stat = r; paintBgWifiSig(); }
  }, 3000);

  /* ★ 3.20.68：首次回填要等 WebBridge 注入（原来只读本地 input，
     现在要走一次原生 bgScenes）—— 拿不到就等下一次进页面时再拉。 */
  setTimeout(function () { try { refreshBgStop(); } catch (e) {} }, 800);

  /* ── WiFi 选择：候选来自原生 wifiCandidates（当前连接 / 保存过的 / 周边） ── */
  var wifiAll = [];   // [{s, src}] 本次弹层展示的全部候选
  var wifiSel = [];   // ['Home', ...] 已勾选

  function wifiRender() {
    var box = $('wifiList');
    if (!box) return;
    if (!wifiAll.length) { box.innerHTML = ''; return; }
    var h = '';
    wifiAll.forEach(function (x) {
      var on = wifiSel.indexOf(x.s) >= 0;
      h += '<div class="wrow' + (on ? ' on' : '') + '" data-ssid="' + bgEsc(x.s) + '">' +
           '<span class="wdot"></span>' +
           '<span class="wname">' + bgEsc(x.s) + '</span>' +
           '<span class="wtag">' + bgEsc(x.src || '') + '</span></div>';
    });
    box.innerHTML = h;
  }

  /**
   * ★ 3.20.68：`oneIdx` >= 0 = **单选模式**（给第 N 条 WiFi 场景挑一个）。
   * 老的多选路径保留（没有入口再走它），单选是这条子页唯一在用的形态。
   */
  function wifiOpen(oneIdx) {
    wifiPickOne = (typeof oneIdx === 'number' && oneIdx >= 0) ? oneIdx : -1;
    wifiSel = [];
    if (wifiPickOne >= 0) {
      var cur = BG.wifi[wifiPickOne];
      if (cur && cur.ssid) wifiSel = [cur.ssid];
    } else {
      var el0 = $('inpBgWifi');
      wifiSel = (el0 ? el0.value : '').split(',').map(function (x) { return x.trim(); }).filter(Boolean);
    }
    wifiAll = [];
    var r = {};
    try { r = json(call('wifiCandidates'), {}) || {}; } catch (e) { r = {}; }
    var list = (r && Array.isArray(r.list)) ? r.list : [];
    list.forEach(function (x) {
      var ss = (x && x.s) ? x.s : String(x || '');
      if (ss) wifiAll.push({ s: ss, src: (x && x.src) || '' });
    });
    // 已选但候选里没有的补进来 —— 否则他会以为"我设的那个丢了"
    wifiSel.forEach(function (ss) {
      var hit = wifiAll.some(function (x) { return x.s === ss; });
      if (!hit) wifiAll.push({ s: ss, src: '已保存' });
    });
    if (!wifiAll.length && $('wifiList')) {
      $('wifiList').innerHTML = '<div class="wempty">' +
        bgEsc((r && r.why) || '系统没给出 WiFi 名单，在下面手动填一个吧。') + '</div>';
    } else {
      wifiRender();
    }
    if ($('wifiManual')) $('wifiManual').value = '';
    if ($('sheetBgWifi')) $('sheetBgWifi').hidden = false;
  }

  /** 提交选择。单选模式 = 只写那一条场景；`only` 用于"点一条就直接定"。 */
  function wifiCommit(only) {
    if (wifiPickOne >= 0) {
      var ss = (typeof only === 'string') ? only : (wifiSel[0] || '');
      var s0 = BG.wifi[wifiPickOne];
      if (s0) {
        s0.ssid = ss;
        bgSave(true);
      }
      wifiPickOne = -1;
    } else {
      var el = $('inpBgWifi');
      if (el) {
        el.value = wifiSel.join(',');
        // change 里 v === dataset.saved 会直接 return（那是防重复提交，不是防刷新）
        try { el.dispatchEvent(new Event('change', { bubbles: true })); } catch (e) {}
      }
      refreshBgStop();
    }
    if ($('sheetBgWifi')) $('sheetBgWifi').hidden = true;
  }

  if ($('btnBgWifiPick')) $('btnBgWifiPick').addEventListener('click', function () { haptic('light'); wifiOpen(); });
  if ($('wifiList')) $('wifiList').addEventListener('click', function (e) {
    var row = (e.target && e.target.closest) ? e.target.closest('.wrow') : null;
    if (!row) return;
    var ss = row.getAttribute('data-ssid');
    // ★ 3.20.68：单选模式（给场景挑一个 WiFi）—— 点一条就定，直接关弹层
    if (wifiPickOne >= 0) {
      wifiSel = [ss];
      wifiCommit(ss);
      haptic('light');
      toast('已选：' + ss, 'ok');
      return;
    }
    var i = wifiSel.indexOf(ss);
    if (i >= 0) wifiSel.splice(i, 1); else wifiSel.push(ss);
    row.classList.toggle('on', i < 0);
    haptic('light');
  });
  if ($('wifiManual')) $('wifiManual').addEventListener('keydown', function (e) {
    if (e.key !== 'Enter') return;
    var ss = this.value.trim();
    if (!ss) return;
    // ★ 3.20.68：单选模式下手填一个就直接定（不能往数组里拼）
    if (wifiPickOne >= 0) {
      wifiSel = [ss];
      wifiCommit(ss);
      haptic('light');
      toast('已选：' + ss, 'ok');
      return;
    }
    if (wifiSel.indexOf(ss) < 0) wifiSel.push(ss);
    if (!wifiAll.some(function (x) { return x.s === ss; })) wifiAll.push({ s: ss, src: '手动' });
    this.value = '';
    wifiRender();
    haptic('light');
  });
  if ($('btnWifiCancel')) $('btnWifiCancel').addEventListener('click', function () { if ($('sheetBgWifi')) $('sheetBgWifi').hidden = true; wifiPickOne = -1; });
  if ($('btnWifiClear')) $('btnWifiClear').addEventListener('click', function () {
    if (wifiPickOne >= 0) {
      wifiCommit('');
      toast('已清空该场景的 WiFi', 'ok');
      return;
    }
    wifiSel = [];
    wifiCommit();
    toast('已清空：不按 WiFi 停扫', 'ok');
  });
  if ($('btnWifiSave')) $('btnWifiSave').addEventListener('click', function () {
    if (!wifiSel.length) { toast('一个都没选；要关掉就点「清空」', 'warn'); return; }
    // ★ 注意：wifiCommit 里会把 wifiPickOne 清 -1，所以判断要先做
    var one = wifiPickOne >= 0;
    var ss0 = wifiSel[0];
    wifiCommit(one ? ss0 : undefined);
    toast(one ? ('已保存场景：' + ss0) : ('已保存：连上 ' + wifiSel.join(' / ') + ' 时停扫'), 'ok');
  });

  /* ── 定时：自绘滚轮（时 / 分），跟随 App 主题，不弹系统白色 TimePicker ── */
  var tp = { s: 23 * 60, e: 30, target: 's', lock: false, timer: null };

  function tpPaintBtn() {
    if ($('tsegStart')) $('tsegStart').textContent = bgFmtHM(tp.s);
    if ($('tsegEnd')) $('tsegEnd').textContent = bgFmtHM(tp.e);
  }
  function tpMarkSel(hh, mm) {
    var h = $('tpH'), m = $('tpM');
    if (h) {
      var kids = h.children;
      for (var i = 0; i < kids.length; i++) kids[i].classList.toggle('sel', i === hh);
    }
    if (m) {
      var k2 = m.children;
      for (var j = 0; j < k2.length; j++) k2[j].classList.toggle('sel', j === mm);
    }
  }
  function tpSetWheel(mins) {
    var h = $('tpH'), m = $('tpM');
    if (!h || !m) return;
    tp.lock = true;
    h.scrollTop = Math.floor(mins / 60) * 34;
    m.scrollTop = (mins % 60) * 34;
    tpMarkSel(Math.floor(mins / 60), mins % 60);
    setTimeout(function () { tp.lock = false; }, 140);
  }
  function tpBuild() {
    var h = $('tpH'), m = $('tpM');
    if (!h || !m) return;
    if (h.dataset.built !== '1') {
      var a = '';
      for (var i = 0; i < 24; i++) a += '<div class="tpick-it" data-v="' + i + '">' + bgPad2(i) + '</div>';
      h.innerHTML = a;
      h.dataset.built = '1';
      h.addEventListener('scroll', function () { tpOnScroll(); });
    }
    if (m.dataset.built !== '1') {
      var b = '';
      for (var j = 0; j < 60; j++) b += '<div class="tpick-it" data-v="' + j + '">' + bgPad2(j) + '</div>';
      m.innerHTML = b;
      m.dataset.built = '1';
      m.addEventListener('scroll', function () { tpOnScroll(); });
    }
  }
  function tpOnScroll() {
    clearTimeout(tp.timer);
    tp.timer = setTimeout(function () {
      if (tp.lock) return;
      var h = $('tpH'), m = $('tpM');
      if (!h || !m) return;
      var hh = Math.max(0, Math.min(23, Math.round(h.scrollTop / 34)));
      var mm = Math.max(0, Math.min(59, Math.round(m.scrollTop / 34)));
      var mins = hh * 60 + mm;
      if (tp.target === 's') tp.s = mins; else tp.e = mins;
      tpMarkSel(hh, mm);
      tpPaintBtn();
    }, 90);
  }
  /** ★ 3.20.68：`oneIdx` >= 0 = 给第 N 条定时场景挑时段（单选）。 */
  function tpOpen(oneIdx) {
    tpPickOne = (typeof oneIdx === 'number' && oneIdx >= 0) ? oneIdx : -1;
    if (tpPickOne >= 0) {
      var t = BG.times[tpPickOne] || {};
      var ms = /(\d{1,2}):(\d{2})/.exec(String(t.start || ''));
      var me = /(\d{1,2}):(\d{2})/.exec(String(t.end || ''));
      tp.s = ms ? bgToMin(ms[1], ms[2]) : 23 * 60;
      tp.e = me ? bgToMin(me[1], me[2]) : (6 * 60 + 30);
    } else {
      var el = $('inpBgSched');
      var v = (el ? el.value : '').trim();
      var m = /(\d{1,2}):(\d{2})\s*-\s*(\d{1,2}):(\d{2})/.exec(v);
      tp.s = m ? bgToMin(m[1], m[2]) : 23 * 60;
      tp.e = m ? bgToMin(m[3], m[4]) : (6 * 60 + 30);
    }
    tp.target = 's';
    if ($('tsegStart')) $('tsegStart').classList.add('on');
    if ($('tsegEnd')) $('tsegEnd').classList.remove('on');
    tpBuild();
    tpPaintBtn();
    if ($('sheetBgSched')) $('sheetBgSched').hidden = false;
    // 弹层刚显示时元素还没有高度，下一帧再定位滚轮
    setTimeout(function () { tpSetWheel(tp.s); }, 60);
  }

  if ($('btnBgSchedPick')) $('btnBgSchedPick').addEventListener('click', function () { haptic('light'); tpOpen(); });
  if ($('tsegStart')) $('tsegStart').addEventListener('click', function () {
    tp.target = 's';
    this.classList.add('on');
    if ($('tsegEnd')) $('tsegEnd').classList.remove('on');
    tpSetWheel(tp.s);
    haptic('light');
  });
  if ($('tsegEnd')) $('tsegEnd').addEventListener('click', function () {
    tp.target = 'e';
    this.classList.add('on');
    if ($('tsegStart')) $('tsegStart').classList.remove('on');
    tpSetWheel(tp.e);
    haptic('light');
  });
  if ($('btnSchedCancel')) $('btnSchedCancel').addEventListener('click', function () { if ($('sheetBgSched')) $('sheetBgSched').hidden = true; tpPickOne = -1; });
  if ($('btnSchedClear')) $('btnSchedClear').addEventListener('click', function () {
    if (tpPickOne >= 0) {
      if (BG.times[tpPickOne]) {
        BG.times[tpPickOne].start = '';
        BG.times[tpPickOne].end = '';
        bgSave(true);
      }
      tpPickOne = -1;
      if ($('sheetBgSched')) $('sheetBgSched').hidden = true;
      toast('已清空该场景的时段', 'ok');
      return;
    }
    var el = $('inpBgSched');
    if (el) { el.value = ''; try { el.dispatchEvent(new Event('change', { bubbles: true })); } catch (e) {} }
    refreshBgStop();
    if ($('sheetBgSched')) $('sheetBgSched').hidden = true;
    toast('已关闭：不按时间停扫', 'ok');
  });
  if ($('btnSchedSave')) $('btnSchedSave').addEventListener('click', function () {
    var a0 = bgFmtHM(tp.s), b0 = bgFmtHM(tp.e);
    if (tpPickOne >= 0) {
      var t0 = BG.times[tpPickOne];
      if (t0) {
        t0.start = a0;
        t0.end = b0;
        bgSave(true);
      }
      tpPickOne = -1;
      if ($('sheetBgSched')) $('sheetBgSched').hidden = true;
      haptic('light');
      toast('已保存场景：' + a0 + ' → ' + b0, 'ok');
      return;
    }
    var v = a0 + '-' + b0;
    var el = $('inpBgSched');
    if (el) { el.value = v; try { el.dispatchEvent(new Event('change', { bubbles: true })); } catch (e) {} }
    refreshBgStop();
    if ($('sheetBgSched')) $('sheetBgSched').hidden = true;
    haptic('light');
    toast('已保存：每天 ' + a0 + ' → ' + b0 + ' 停扫', 'ok');
  });

  // 首次进页面先把两行摘要填上（loadConfig 回来后会再刷一次）
  try { refreshBgStop(); } catch (e) {}

  /* ★★★ 3.14.177（用户 2026-10-08：「诊断 车况获取不到点他 这个按钮取消，相关代码已删除。
     只记录日志供上传」）：诊断按钮（#btnDiag）与它的整段 handler **删除**；
     配套的 `window.Q.onDiag` 结果回填（原来写 #logBox）**同步删除** ——
     HTML 里 btnDiag / logBox 都没了，这里若还 `$('btnDiag').addEventListener` 会
     在脚本启动时抛 TypeError，把后面所有绑定全打断（本次改动最容易踩的坑）。 */


  /* ═══════════ 小爱卡片（巴法云建卡 / 删卡）═══════════
     ★★★ 2026-10-02（用户：「巴法云 ID 配置之后下面应该有个设置界面，他想点配置几个卡片，
       选上就行，选完之后显示正在建立或者是已开启状态。如果关闭一次再重新点开的话，
       就重新建立一次。重新建立的时候要保证卡片名称不能变，不然还得去小爱自定义训练里重新配置」）。
     卡片表 / 建卡 / 删卡全部在原生 BemfaCards；这里只管勾选、发指令、显示进度与状态。 */
  var CARDS = [];          // 原生给的表 [{topic,name,desc,sel}]
  var CUSTOMS = [];        // ★ 3.16.30：自定义卡 [{topic,name,action,label,sel}]
  var CMDOPTS = [];        // ★ 3.16.30：执行命令下拉 [{id,label}]
  var customEditing = null;// 正在编辑的自定义卡 topic；null = 新建
  var cloudCards = null;   // 云端已有 topic 数组；null = 还没拉到
  var cardsBusy = false;

  /* ★ 3.16.30：自定义卡的勾选框在 #customList 里 —— 必须一起收，
     否则「开启所选」永远漏掉用户自己建的那些卡（这是最容易犯的错）。 */
  function cardsSel() {
    return $$('#cardList input[type=checkbox]').concat($$('#customList input[type=checkbox]'))
      .filter(function (x) { return x.checked; })
      .map(function (x) { return x.getAttribute('data-topic'); });
  }

  /* ★★★ 3.14.177（用户 2026-10-08：「APP 刚安装后小爱这个卡片是不展示的。我们已经有
     未开启这种标签，点击未开启这个标签才展示这个卡片」）：
     小爱卡片**默认收起** —— 内容整块在 #cardsBody（HTML 上带 hidden），点状态标签展开。
     ★ 3.16.90 二修：自动展开彻底移除 —— 无论巴法云有没有设置，每次进设置页恒折叠。
       · 折叠只影响显示，输入框始终在 DOM 里 ⇒ 不会把已存的巴法云 UID "弄丢"。 */
  function cardsFold() {
    var c = $('cardCards');
    if (c) c.classList.add('folded');
  }

  /* ★ 3.16.90 二修（用户：「巴法云 不管有没有设置，每次切换过去必须是折叠的」）：
     自动展开逻辑删除 —— cardsTag 里原来「已开启就自动展开一次」，
     现在无论状态如何都保持收起，用户想用再点状态标签展开。 */
  function cardsTag() {
    var el = $('tagCards');
    if (!el) return;
    if (cloudCards === null) { el.textContent = '状态未知'; return; }
    var n = 0;
    CARDS.forEach(function (c) { if (cloudCards.indexOf(c.topic) >= 0) n++; });
    // ★ 3.16.30：总数要把自定义卡算进去，否则「已开启 13/12」这种鬼数字会出来
    var all = CARDS.length + CUSTOMS.length;
    el.textContent = n > 0 ? ('已开启 ' + n + '/' + all) : '未开启';
    el.title = '点这里展开 / 收起小爱卡片设置';
    var tc = $('tagCustom');
    if (tc) tc.textContent = CUSTOMS.length + ' 张';
  }

  function cardsRender() {
    var box = $('cardList');
    if (!box) return;
    if (!CARDS.length) { box.innerHTML = '<div class="hint">卡片表载入中…</div>'; return; }
    var html = '';
    CARDS.forEach(function (c) {
      var has = cloudCards !== null && cloudCards.indexOf(c.topic) >= 0;
      var st = cloudCards === null ? '—' : (has ? '已建立' : '未建立');
      var col = has ? 'var(--ok)' : 'rgba(127,127,127,.85)';
      html += '<label style="display:flex;align-items:center;gap:9px;padding:8px 2px;border-bottom:1px solid rgba(127,127,127,.16)">'
        + '<input type="checkbox" data-topic="' + c.topic + '"' + (c.sel ? ' checked' : '')
        + ' style="width:18px;height:18px;flex:none">'
        + '<span style="flex:1;min-width:0"><b>' + c.name + '</b>'
        + '<br><span style="opacity:.6;font-size:12px">' + c.topic
        + (c.desc ? ' · ' + c.desc : '') + '</span></span>'
        + '<span class="cs" style="font-size:12px;flex:none;color:' + col + '">' + st + '</span></label>';
    });
    box.innerHTML = html;
    $$('#cardList input[type=checkbox]').forEach(function (x) {
      x.addEventListener('change', function () { call('cardsSaveSel', cardsSel().join(',')); });
    });
    cardsTag();
  }

  /* ★★★ 3.16.30（用户 2026-10-17）：「开启巴法云自定义卡片。可以自定义名称和执行命令。」
     自定义卡列表：勾选 + 名称 / 执行命令 / topic + 改名 + 删除。
     ⚠ 改名 / 删除用 <span> 而不是 .btn —— .btn 带 width:100%，塞进 flex 行会把整行撑坏
       （车机名被挤成竖排那次事故就是这个原因）。 */
  function customRender() {
    var box = $('customList');
    if (!box) return;
    if (!CUSTOMS.length) {
      box.innerHTML = '<div class="hint" style="padding:6px 2px">还没有自定义卡片。' +
        '点下面的「+ 添加自定义卡片」建一张。</div>';
      cardsTag();
      return;
    }
    var html = '';
    CUSTOMS.forEach(function (c) {
      var has = cloudCards !== null && cloudCards.indexOf(c.topic) >= 0;
      var st = cloudCards === null ? '—' : (has ? '已建立' : '未建立');
      var col = has ? 'var(--ok)' : 'rgba(127,127,127,.85)';
      html += '<div style="display:flex;align-items:center;gap:9px;padding:8px 2px;border-bottom:1px solid rgba(127,127,127,.16)">'
        + '<input type="checkbox" data-topic="' + c.topic + '"' + (c.sel ? ' checked' : '')
        + ' style="width:18px;height:18px;flex:none">'
        + '<span style="flex:1;min-width:0"><b>' + esc(c.name) + '</b>'
        + '<br><span style="opacity:.6;font-size:12px">' + esc(c.topic) + ' · ' + esc(c.label || c.action) + '</span></span>'
        + '<span class="cs" style="font-size:12px;flex:none;color:' + col + '">' + st + '</span>'
        + '<span class="cm-ren" data-topic="' + c.topic + '" style="flex:none;font-size:12px;color:var(--accent);padding:4px 6px">改名</span>'
        + '<span class="cm-del" data-topic="' + c.topic + '" style="flex:none;font-size:12px;color:#ff6b6b;padding:4px 6px">删除</span>'
        + '</div>';
    });
    box.innerHTML = html;
    $$('#customList input[type=checkbox]').forEach(function (x) {
      x.addEventListener('change', function () { call('cardsSaveSel', cardsSel().join(',')); });
    });
    $$('#customList .cm-ren').forEach(function (b) {
      b.addEventListener('click', function () { customOpen(b.getAttribute('data-topic')); });
    });
    $$('#customList .cm-del').forEach(function (b) {
      b.addEventListener('click', function () { customDel(b.getAttribute('data-topic')); });
    });
    cardsTag();
  }

  /** 打开新建（topic 为空）/ 编辑弹层。 */
  function customOpen(topic) {
    var sel = $('cfCustomCmd');
    if (!sel) return;
    sel.innerHTML = CMDOPTS.map(function (o) {
      return '<option value="' + esc(o.id) + '">' + esc(o.label) + '</option>';
    }).join('');
    customEditing = topic || null;
    var c = null;
    if (topic) c = CUSTOMS.filter(function (x) { return x.topic === topic; })[0] || null;
    $('customSheetTitle').textContent = c ? '✏️ 修改自定义卡片' : '➕ 自定义卡片';
    $('btnCustomSave').textContent = c ? '保存改名' : '建立卡片';
    $('cfCustomName').value = c ? c.name : '';
    // 编辑时命令不可改 —— 改命令等于换一张卡，让用户删了重建更不容易搞混
    sel.disabled = !!c;
    if (c) {
      // ★ 3.16.30：用 optId 回显（action 名 ac_on 对不上下拉里的 ac25/ac18/ac30 三档）
      var hit = CMDOPTS.filter(function (o) { return o.id === (c.optId || c.action); })[0];
      if (hit) sel.value = hit.id;
    }
    $('customHint').textContent = c
      ? '命令不可改（要换命令请删了重建）。改名只改本机 —— 要让云端和小爱里的名字也变：勾上这张卡 → 点「关闭（删除）」→ 再点「开启所选」。'
      : '最多 10 张自定义卡片；名称最多 12 个字。';
    $('sheetCustomCard').hidden = false;
    try { $('cfCustomName').focus(); } catch (e) {}
  }

  function customClose() {
    $('sheetCustomCard').hidden = true;
    customEditing = null;
  }

  /* ★ 删除用「点两次」确认，不用 window.confirm ——
     项目里的 WebChromeClient 是空实现，部分机型（ColorOS/HyperOS）的 confirm 对话框
     不弹、直接返回 false，用户会以为"点了没反应"。 */
  var delArmed = null, delArmTimer = 0;
  function customDel(topic) {
    var c = CUSTOMS.filter(function (x) { return x.topic === topic; })[0];
    if (!c) return;
    if (delArmed !== topic) {
      delArmed = topic;
      var el = document.querySelector('#customList .cm-del[data-topic="' + topic + '"]');
      if (el) el.textContent = '确认删';
      toast('再点一次「确认删」：只删本机配置，云端卡要「关闭（删除）」才会删', 'warn');
      clearTimeout(delArmTimer);
      delArmTimer = setTimeout(function () {
        delArmed = null;
        customRender();
      }, 4000);
      return;
    }
    clearTimeout(delArmTimer);
    delArmed = null;
    var r = json(call('cardsCustomDel', topic), null) || { ok: false, msg: '删除失败' };
    toast(r.msg, r.ok ? 'ok' : 'warn');
    if (r.ok) cardsInit(); else customRender();
  }

  /** 界面进设置页时调：先渲染本地表，再异步拉云端真实状态。 */
  function cardsInit() {
    cardsFold();        // ★ 3.16.92：每次进设置页，小爱卡片区恒折叠
    var t = json(call('cardsTable'), {}) || {};
    CARDS = t.cards || [];
    CUSTOMS = t.customs || [];
    CMDOPTS = t.options || [];
    cardsRender();
    customRender();
    call('cardsRefresh');
  }

  function cardsMarkRows(text) {
    // ★ 3.16.30：自定义卡的行也要一起标「排队中…」
    $$('#cardList input[type=checkbox]').concat($$('#customList input[type=checkbox]'))
      .forEach(function (x) {
        if (!x.checked) return;
        var cs = x.parentNode ? x.parentNode.querySelector('.cs') : null;
        if (cs) { cs.textContent = text; cs.style.color = 'rgba(127,127,127,.85)'; }
      });
  }

  $('btnCardsOn').addEventListener('click', function () {
    if (cardsBusy) return;
    var sel = cardsSel();
    if (!sel.length) { toast('先勾选要用的卡片', 'warn'); return; }
    cardsBusy = true;
    cardsMarkRows('排队中…');
    $('cardsHint').textContent = '正在建立…（已存在的会跳过，卡名保持原样）';
    call('cardsEnable', sel.join(','));
  });

  $('btnCardsOff').addEventListener('click', function () {
    if (cardsBusy) return;
    var sel = cardsSel();
    if (!sel.length) { toast('先勾选要关闭的卡片', 'warn'); return; }
    cardsBusy = true;
    cardsMarkRows('删除中…');
    $('cardsHint').textContent = '正在删除…（再点「开启所选」会按原名字重建）';
    call('cardsDisable', sel.join(','));
  });

  $('btnCardsFresh').addEventListener('click', function () {
    if (cardsBusy) return;
    $('cardsHint').textContent = '正在读取云端状态…';
    call('cardsRefresh');
  });

  /* ══ 界面设置快照（3.20.50）═════════════════════════════════════════
     用户：「所有的自定义值保存一下，卸载重装要能自动读取。」
     原生能备份的是 prefs（凭据 / 阈值 / 车控开关），这里补上**只活在 localStorage**
     的那一半：主题、防误触开关、每个按钮的音效 id 与音量、静音总开关、
     车牌隐藏、行程记录…… 不补这一半，"所有自定义值"就是句空话。

     做法：每 30 秒（有变化才发）+ 切到后台时，把筛过的快照交给原生缓存
     （putLsSnapshot，只落本地 prefs）；原生推云端存档时把它一起带走。
     重装后点「从巴法云同步」，原生把快照原样丢回来 → lsApply 写回 → 重载界面。

     ⚠ 不进快照的东西：
        scope.*          示波器采样缓冲，重装后本就该是空的
        qinl_car_img_*   车图 base64，一张几十万字符，分片存档扛不住
        任何 > LS_MAX 的值（同上，且大概率是误存的大对象）               */
  var LS_SKIP = ['scope.', 'qinl_car_img_', 'qinl_diag'];
  var LS_MAX = 8000;
  /* 行程记录例外：TRIP_MAX=400 条、每条 60~80 字符 ⇒ 满打满算 ~30 KB。
     只带最近 150 条（≈10 KB，gzip 后 2~3 KB、分三五片就能存下）——
     重装后看到的是近期行程，不是一份 400 条的完整档案，这个取舍比"一条都不存"强。 */
  var LS_TRIPS = 'qinl_trips';
  var LS_TRIPS_KEEP = 150;
  var LS_MAX_BY_KEY = {};
  LS_MAX_BY_KEY[LS_TRIPS] = 16000;

  function lsSkipKey(k) {
    for (var j = 0; j < LS_SKIP.length; j++) {
      if (k.indexOf(LS_SKIP[j]) === 0) return true;
    }
    return false;
  }

  /** 行程数组太长就截到最近 LS_TRIPS_KEEP 条（解析失败则原样返回，交给长度闸兜）。 */
  function lsTrimTrips(v) {
    try {
      var a = JSON.parse(v);
      if (!a || !a.length || a.length <= LS_TRIPS_KEEP) return v;
      return JSON.stringify(a.slice(-LS_TRIPS_KEEP));
    } catch (e) {
      return v;
    }
  }

  function lsCollect() {
    var out = {};
    try {
      for (var i = 0; i < localStorage.length; i++) {
        var k = localStorage.key(i);
        if (!k || lsSkipKey(k)) continue;
        var v = localStorage.getItem(k);
        if (v === null) continue;
        if (k === LS_TRIPS) v = lsTrimTrips(v);
        if (v.length > (LS_MAX_BY_KEY[k] || LS_MAX)) continue;
        out[k] = v;
      }
    } catch (e) {}
    return out;
  }

  var lsLastSent = '';
  function lsReport(force) {
    try {
      var j = JSON.stringify(lsCollect());
      if (!force && j === lsLastSent) return;
      lsLastSent = j;
      call('putLsSnapshot', j);
    } catch (e) {}
  }

  /** 云端快照 → localStorage。返回写回了几项（0 = 没东西可写）。 */
  function lsApply(raw) {
    var o = null;
    try { o = (typeof raw === 'string') ? JSON.parse(raw) : raw; } catch (e) { o = null; }
    if (!o || typeof o !== 'object') return 0;
    var n = 0;
    for (var k in o) {
      if (!Object.prototype.hasOwnProperty.call(o, k)) continue;
      if (typeof o[k] !== 'string' || lsSkipKey(k)) continue;
      try { localStorage.setItem(k, o[k]); n++; } catch (e) {}
    }
    return n;
  }

  /* 首推（3 秒后，避开页面刚起来的渲染高峰）+ 30 秒巡检 + 切后台补一次。 */
  setTimeout(function () { lsReport(true); }, 3000);
  setInterval(function () { lsReport(false); }, 30000);
  try {
    document.addEventListener('visibilitychange', function () {
      if (document.hidden) lsReport(true);
    });
    window.addEventListener('pagehide', function () { lsReport(true); });
  } catch (e) {}

  /* ★★★ 3.20.66（用户 2026-10-30）：「每次 APP 清除数据或者卸载重装。都先从这个里面扫一下配置」。
     原生在 Application.onCreate 里已经去 /sdcard/Download/qinl-car-conf.json 扫过了
     （cloud/ConfFile.autoRestore）—— 但那会儿 WebView 还没起来，localStorage 写不进去。
     这里把「恢复了什么」取回来：
       · report 非空 ⇒ 弹一次 toast，用户能看见 App 自己把配置找回来了；
       · ls 非空   ⇒ 写回 localStorage（主题 / 音效 / 防误触 / 按钮音），再重载一次让全部生效。
     只干一次：原生侧取完就清空，重装/清数据才会有下一次。 */
  (function () {
    /* ★★★ 3.21.24：原来只试一次（2 秒后）。而原生的恢复线程要读 MediaStore、
       解密、写一堆 prefs，慢的时候 2 秒还没收尾 ⇒ 前端拿到空，用户什么都看不到，
       看起来就是"没恢复"。现在改成轮询：pending=1 就再来一次，最多 10 秒。 */
    var tries = 0;
    function pullRestore() {
      tries++;
      var r = null;
      try { r = json(call('takeLocalRestore'), {}) || {}; } catch (e) { return; }
      if (!r) return;
      if (Number(r.pending || 0) === 1 && !r.report && !r.ls && tries < 10) {
        setTimeout(pullRestore, 1200);
        return;
      }
      if (!r.report && !r.ls) return;
      var n = 0;
      if (r.ls) { try { n = lsApply(r.ls); } catch (e) { n = 0; } }
      if (r.report) {
        try {
          if (Number(r.ok || 0) === 1) toast('已从手机备份恢复：' + r.report, 'ok');
          else toast('本地备份未生效：' + r.report, 'warn');
        } catch (e) {}
      }
      if (n > 0) setTimeout(function () { try { location.reload(); } catch (e) {} }, 1600);
    }
    setTimeout(pullRestore, 2000);
  })();

  /* ★★★ 3.20.64（用户 2026-10-30「清数据后自定义配置没读到」）：
     原来快照 30 秒才上报一次 —— 用户改完主题 / 音效 / 防误触，一分钟内去清数据，
     云端存的是**改之前**那一版，看起来就是"备份压根没做"。
     这里劫持 localStorage.setItem：任何一次界面设置落盘，800ms 防抖后
     立刻把最新快照交给原生，并顺手排一次云端上传（原生侧 90 秒节流）。
     ⚠ 只劫持写入；读照旧。scope.*（示波器缓冲）不参与。 */
  (function () {
    try {
      var rawSet = localStorage.setItem.bind(localStorage);
      var timer = 0;
      localStorage.setItem = function (k, v) {
        rawSet(k, v);
        try {
          if (!k || String(k).indexOf('scope.') === 0) return;
          if (timer) clearTimeout(timer);
          timer = setTimeout(function () {
            timer = 0;
            try {
              var j = JSON.stringify(lsCollect());
              lsLastSent = j;
              call('bemfaTouch', j);   // 原生：落本地快照 + 排一次上传（没填 UID 会自动跳过）
            } catch (e) {}
          }, 800);
        } catch (e) {}
      };
    } catch (e) {}
  })();

  /* ★★★ 客户需求（2026-10-29，用户）：「用户卸载重装后，填入 ID 之后点同步
     就把八法云的配置拉到我们 APP。」
     —— 丢的是本机那两样（勾选表 / 自定义卡表），云端 12 个设备一直在，
        所以拉回来 + 重新订阅之后，小爱那边一条训练都不用重做。
     ⚠ 点按钮时先把手输的 UID 落盘（用户可能填完直接点，没触发 change）。 */
  if ($('btnBemfaPull')) $('btnBemfaPull').addEventListener('click', function () {
    var inp = $('cfBemfa'), v = inp ? inp.value.trim() : '';
    if (!v) { toast('先填巴法云 UID', 'warn'); return; }
    if (inp && v !== (inp.dataset.saved || '')) {
      var r = json(call('saveConfig', JSON.stringify({ bemfa: v })), {}) || {};
      if (r.ok === false) { toast('UID 保存失败：' + (r.msg || '未知原因'), 'err'); return; }
      inp.dataset.saved = v;
    }
    var btn = this;
    btn.disabled = true;
    if ($('cardsHint')) $('cardsHint').textContent = '正在从巴法云读取配置…';
    haptic('light');
    call('bemfaSyncPull');
    /* 网络最长 ~30 秒（读列表 + 读存档）；超时就自己把按钮放回来，
       免得出异常回调丢了、按钮永久变灰。 */
    setTimeout(function () { btn.disabled = false; }, 30000);
  });

  /* ★★★ 3.20.67（用户 2026-10-30）：「手动备份的这个按钮删除。修改完自动保存备份」。
     原来这里挂着「立即备份到手机」的点击处理；按钮已从 index.html 删除，
     handler 一并删掉（留着只会对着 null 绑事件）。
     ⚠ 备份能力没删：原生 bemfaArchive() 在每一次配置写入后都会自动落一份到
       Download/qinl-car-conf.json（10 秒节流 + 到点补推），用户不用点任何东西。 */

  /* ★★★ 3.16.30：自定义卡片的三个按钮 —— 添加 / 取消 / 保存。 */
  if ($('btnCustomAdd')) $('btnCustomAdd').addEventListener('click', function () {
    if (CUSTOMS.length >= 10) { toast('最多 10 张自定义卡片', 'warn'); return; }
    customOpen(null);
    haptic('light');
  });
  if ($('btnCustomCancel')) $('btnCustomCancel').addEventListener('click', customClose);
  if ($('btnCustomSave')) $('btnCustomSave').addEventListener('click', function () {
    var name = ($('cfCustomName').value || '').trim();
    if (!name) { toast('先填卡片名称', 'warn'); return; }
    var r;
    if (customEditing) {
      r = json(call('cardsCustomRename', customEditing, name), null)
        || { ok: false, msg: '改名失败' };
    } else {
      r = json(call('cardsCustomAdd', name, $('cfCustomCmd').value), null)
        || { ok: false, msg: '添加失败' };
    }
    toast(r.msg, r.ok ? 'ok' : 'warn');
    if (r.ok) { customClose(); cardsInit(); }
  });

  /* ★★★ 3.16.92（用户：「同一个界面，两种折叠方式」）：tagCards 的**独立点击监听删除**。
     状态标签（未开启 / 已开启 N/M）现在只是**信息**，不再兼折叠按钮 ——
     点它（或点标题任意位置）会冒泡到 `.fold-head`，由全局 initFoldCards 统一切换 `.folded`。
     ⇒ 卡片中心与小爱卡片两处折叠，和「保活 / 耗电 / 控车设置」完全同一套手法。 */

  /* ★★★ 3.14.177（用户 2026-10-08：「运行日志，前台的卡片全部去掉。用户基本用不到这种。
     保留后台记录和自动上传」）：原「运行日志」卡片里的四个按钮 —— 读取（#btnLogRead）、
     复制全部（#btnLogCopy）、上传日志（#btnLogUp）、清空（#btnLogClear）——
     及其 handler **整段删除**（元素已从 HTML 移除，留着必抛 TypeError）。

     ⚠ 只删**前台入口**。后端那三个接口（logs / logUploadNow / clearLogs）在 3.21.76 之后
       已经退化成空壳 —— AppLog 只写内存、不落盘、不上传，那三个接口留着也不会再发任何网络请求。
       日志的唯一出口是设置页「导出诊断包」（原生 DiagExport，直读内存环形数组）。 */


  function loadKeepAlive() {
    /* ★★★ 3.14.197（用户 2026-10-09 二次澄清：「**我们不是去检测权限有没有给到，
       还是检测我们 APP 是否在后台运行**，如果不能就让用户自己去做后台保活」）：
       **后台运行**是保活卡的第一行 —— 判据是原生那份「我们自己的运行事实」
       （服务 24 小时内被系统重建了几次），**不是**查权限、也不是查系统设置；
       与通知栏那行「后台：…」读的是同一个函数（KeepAliveHelper.runtime）。 */
    var rt = json(call('runtimeState'), {}) || {};
    var rOk = rt.stable !== false;
    /* ★★★ 3.16.71：这里原来读 rt.launches（服务重建总次数）—— 开机、覆盖安装、
       用户自己从最近任务划掉再打开 全部算进去，正常用户也会被报「后台没保住」。
       现在只看 rt.kills（**被系统清掉后靠自愈爬回来**的次数），才真的是保活问题。 */
    var rN = Number(rt.kills) || 0;
    /* ★ 客户需求（2026-10-29）：「后台运行时间 保活设置里显示取消 不然重复了」
       —— 保活卡里这一行已删除，读数只在设置页第一张「耗电分析」卡的 #pwUptime 显示一份。
       这里的 rOk / rN 仍要给下面的「去修保活」按钮和耗电分析卡用，所以变量保留。 */
    // 「去修保活」只在判定没保住时出现 —— 平时别多堆一枚按钮。
    if ($('btnKeepFix')) $('btnKeepFix').style.display = rOk ? 'none' : '';
    var bat = call('batteryIgnored') === '1';
    setKV('keepBattery', bat ? '已加入白名单' : '未加入（后台可能被杀）', bat ? 'ok' : 'warn');
    var perm = call('hasBlePerm') === '1';
    setKV('keepPerm', perm ? '已授权' : '未授权', perm ? 'ok' : 'danger');
    /* ★★★ 3.14.196（用户 2026-10-09：「**息屏状态下的解锁和锁车都要在通知栏里面显示。
       可以在 APP 里面让用户授予权限。**」+「**运动检测要灵敏**」）：
       新增两行读数 —— 缺「通知权限」⇒ 息屏/锁屏看不到解锁锁车结果；
       缺「运动识别」⇒ 不再用计步器判运动，改**常驻扫描**（走近车必扫、更稳，略费电）。
       读数 + 下面的按钮 = 用户能自己补授的唯一入口（启动时那一次弹框被拒之后就没了）。 */
    var ps = json(call('permState'), {}) || {};
    var nOk = ps.postNotif !== false;
    setKV('keepNotif', nOk ? '已授权' : '未授权', nOk ? 'ok' : 'danger');
    // ★★★ 3.14.125（方案二瘦身）：删除「双进程守护」（guardAlive）与「无障碍保活」（accAlive）
    //   两行状态与 btnAcc 按钮 —— GuardService / KeepAliveAccessibilityService 已整体移除，
    //   保活只保留 托管扫描 + 开机自启 + 前台服务常驻。

    // ★★★ 3.14.174（用户 2026-10-08：「部分用户反馈后台保活不住，华为用户居多」）：
    //   ① 开机自启状态 —— **间接判定**（判据见原生 KeepAliveHelper.autoStartState）：
    //        on      = 本次开机后收到过 BOOT_COMPLETED ⇒ 自启动确实开着
    //        unknown = 装完 App 还没重启过 ⇒ 尚未验证（**不冤枉用户**）
    //        off     = 本次开机没被叫起来 ⇒ 基本就是「允许自启动」没打开
    //      ⚠ 华为/荣耀那三个开关**没有 API 可查** —— 这里给的是"反推"结论，不是直接读数。
    //   ② 保活体检：机型 / 服务启动次数 / 最近一次被拉起的时间与原因。
    var rep = json(call('keepAliveReport'), {}) || {};
    var st = rep.autoStart || 'unknown';
    var stTxt = st === 'on' ? '已生效（本次开机自动拉起过）'
             : (st === 'off' ? '未生效（本次开机没被自动拉起）'
                             : '尚未验证（装好后还没重启过手机）');
    setKV('keepAutoStart', stTxt, st === 'on' ? 'ok' : (st === 'off' ? 'danger' : 'warn'));

    // 步骤提示：华为 / 荣耀系、或自启动已判「未生效」→ 把分厂商的步骤摊开
    var box = $('autoStartSteps');
    if (box) {
      var hw = call('isHuaweiLike') === '1';
      if (hw || st === 'off') {
        var raw = (call('autoStartSteps') || '').split('\n').filter(function (s) { return s.trim(); });
        box.innerHTML = '<b>「' + (rep.vendor || '本机') + '」怎么开自启动（设一次即可）：</b><br>' +
          raw.join('<br>');
        box.style.display = '';
      } else {
        box.style.display = 'none';
      }
    }

    var line = $('keepReport');
    if (line) {
      var p = [];
      if (rep.model) p.push('机型 ' + rep.model);
      if (rep.android) p.push('Android ' + rep.android);
      if (rep.powerSave) p.push('省电模式 ' + rep.powerSave);
      if (rep.bootCount) p.push('蓝牙服务已启动 ' + rep.bootCount + ' 次');
      if (rep.lastStartAt) {
        p.push('最近拉起 ' + fmtTime(rep.lastStartAt) +
               (rep.lastStartReason ? '（' + rep.lastStartReason + '）' : ''));
      }
      line.textContent = p.length ? p.join('｜') : '（保活体检暂不可用）';
    }

    /* ★★★ 3.15.51（用户 2026-10-11「设置里面第一卡片做一个详细的耗电分析」）：
       耗电分析卡（设置页第一张）—— 复用本函数已取到的原生读数，不额外打任何请求。
       全部取真实事实；取不到的项显示 --（不估算、不编造）。 */
    /* ★★★ 3.21.24：三态显示 —— 只有"正在采集"才是真花钱的那些动作。
       原文案只写了"后台运行/今日被清理"，没有一处回答"它现在到底在不在耗电"。 */
    var modeTxt = '--', modeCls = '';
    if (!rOk) { modeTxt = '守护服务未运行（不耗电，也不会自动解锁）'; modeCls = 'danger'; }
    else if (Number(rep.idle || 0) === 1) {
      modeTxt = '已暂停采集' + (rep.idleReason ? '（' + rep.idleReason + '）' : '') + ' · 最省电';
      modeCls = 'ok';
    } else {
      modeTxt = '正在采集（后台保持蓝牙连接）；开「WiFi / 定时 / 充电」，或勾「临时下车」且媒体蓝牙连着，都能停采';
      modeCls = 'warn';
    }
    setKV('pwMode', modeTxt, modeCls);

    setKV('pwUptime', rOk ? ('已连续运行 ' + (rt.uptimeText || '—')) : '后台未保住',
      rOk ? 'ok' : 'danger');
    setKV('pwKill', rOk ? '0 次' : (rN + ' 次（24 小时内被系统清掉）'), rOk ? 'ok' : 'danger');
    setKV('pwBattery', bat ? '已加入（后台不易被杀）' : '未加入（后台可能被杀）', bat ? 'ok' : 'warn');
    setKV('pwPowerSave', rep.powerSave ? rep.powerSave : '--', '');
    setKV('pwSvcBoot', rep.bootCount ? (rep.bootCount + ' 次') : '--', '');
    setKV('pwLastStart', rep.lastStartAt
      ? (fmtTime(rep.lastStartAt) + (rep.lastStartReason ? '（' + rep.lastStartReason + '）' : ''))
      : '--', '');
  }
  $('btnBattery').addEventListener('click', function () { call('requestBattery'); setTimeout(loadKeepAlive, 1200); });

  /* ★★★ 3.21.24（用户 2026-11-04）：「卸载重装没恢复配置」的开关入口。
     只有开了「所有文件访问」，备份文件才不归本 App 所有、卸载时才不会被系统清掉。
     关着也能跑，只是退回到"清数据能恢复、卸载不能"。 */
  (function initConfAllFiles() {
    var btn = $('btnConfAllFiles'), st = $('confAllFilesState');
    var bak = $('confBakState'), rbtn = $('btnConfRestore');
    if (!btn) return;

    /* ★★★ 3.21.38（用户 2026-11-06「授权了文件管理，卸载之后配置还是不可以恢复」）：
       把「到底恢复没恢复」摆到界面上。原来这里只有开关状态，用户报"没恢复"时
       界面上一个字的线索都没有，只能导出日志 —— 而他看到的"已开启"其实是
       **重装之后才去点开的**，那时已经错过了唯一一次恢复窗口。 */
    function paintBak() {
      if (!bak) return;
      var s = null;
      try { s = JSON.parse(call('confBakState')); } catch (e) { s = null; }
      if (!s) { bak.textContent = '上次恢复：读不到状态'; bak.style.color = ''; return; }
      var ok = Number(s.ok) === 1, done = Number(s.done) === 1, tries = Number(s.tries) || 0;
      if (ok) {
        bak.textContent = '上次恢复：已成功（之后不会再自动覆盖）';
        bak.style.color = 'var(--ok)';
      } else if (done) {
        bak.textContent = '上次恢复：没找到备份文件（当时 Android/media 和 Download 都没有）';
        bak.style.color = '';
      } else if (tries > 0) {
        bak.textContent = '上次恢复：没成功，已重试 ' + tries + ' 次（点下面按钮再试）';
        bak.style.color = 'var(--danger)';
      } else {
        bak.textContent = '上次恢复：还没试过';
        bak.style.color = '';
      }
      if (rbtn) rbtn.disabled = ok;
    }

    function doRestore() {
      if (rbtn) rbtn.disabled = true;
      var r = null;
      try { r = JSON.parse(call('confRestoreNow')); } catch (e) { r = null; }
      if (rbtn) rbtn.disabled = false;
      if (!r) { toast('恢复失败：没有返回结果', 'danger'); paintBak(); return; }
      if (Number(r.already) === 1) {
        toast('这台手机已经恢复过一次了，不再覆盖现在的配置', 'warn');
      } else if (Number(r.ok) === 1) {
        toast('已从手机备份恢复，正在刷新界面…', 'ok');
        setTimeout(function () { try { location.reload(); } catch (e) {} }, 900);
      } else {
        toast('没恢复成功：' + (r.report || '未知原因'), 'warn');
        try { console.log('[conf] restore fail: ' + JSON.stringify(r)); } catch (e) {}
      }
      paintBak();
    }

    function paint() {
      var on = false;
      try { on = call('confAllFiles') === '1'; } catch (e) { on = false; }
      if (st) {
        st.textContent = on
          ? '已开启 · 卸载重装后第一次开机自动恢复'
          : '未开启 · 卸载重装时备份可能被系统清掉（现在还有 Android/media 那份兜底）';
        st.style.color = on ? '' : 'var(--warn)';
      }
      btn.textContent = on ? '已开启' : '去开启';
      btn.disabled = !!on;
      /* ★ 刚开通的那一刻，磁盘上那份还是旧的 MediaStore 条目（owner=本包），
         直接卸载仍会丢。这里补写一次，让新通道立刻生效，用户不必"先改个设置"。 */
      try {
        var was = localStorage.getItem('conf.allfiles.on') === '1';
        if (on && !was) {
          call('confBackupNow');
          /* ★ 3.21.38：更关键的一步 —— 如果重装首启时读不到（那时还没权限），
             现在能直读 Download 了，当场补一次恢复，用户不用再点按钮。 */
          var rr = null;
          try { rr = JSON.parse(call('confRestoreNow')); } catch (e) { rr = null; }
          if (rr && Number(rr.ok) === 1) {
            toast('已从手机备份恢复，正在刷新界面…', 'ok');
            setTimeout(function () { try { location.reload(); } catch (e) {} }, 900);
          } else {
            toast('已开启：备份已按新方式重写，卸载重装可自动恢复', 'ok');
          }
        }
        localStorage.setItem('conf.allfiles.on', on ? '1' : '0');
      } catch (e) {}
      paintBak();
    }
    paint();
    /* 从系统设置页回来会触发 focus —— 顺手刷新一次状态，不用重进 App */
    window.addEventListener('focus', function () { try { paint(); } catch (e) {} });
    btn.addEventListener('click', function () {
      haptic('light');
      var ok = '0';
      try { ok = call('openConfAllFiles'); } catch (e) { ok = '0'; }
      if (ok === '0') toast('打不开系统设置，请到「设置 → 应用 → 本应用 → 所有文件访问」手动开启', 'warn');
      setTimeout(function () { try { paint(); } catch (e) {} }, 1200);
    });
    if (rbtn) rbtn.addEventListener('click', function () { haptic('light'); doRestore(); });
  })();
  $('btnPerm').addEventListener('click', function () { call('requestBlePerm'); setTimeout(loadKeepAlive, 1200); });
  /* ★★★ 3.14.196：两枚补授按钮。授权结果回来后再刷一遍读数（权限框可能是"设置页"跳转，给它多点时间）。 */
  // ★★★ 3.14.197：App 内的「去修保活」—— 跳到最该先修的那一项的系统设置页
  //   （与通知栏「去设置保活」同一个原生函数，落点必然一致）。
  if ($('btnKeepFix')) $('btnKeepFix').addEventListener('click', function () { call('openKeepAliveFix'); setTimeout(loadKeepAlive, 1500); });
  if ($('btnNotifPerm')) $('btnNotifPerm').addEventListener('click', function () { call('requestPerm', 'notif'); setTimeout(loadKeepAlive, 1500); });
  /* ★★★ 3.14.174：打开本机「自启动 / 应用启动管理」页。
     打不开时（该机型没有已知入口）给出**可执行**的手动路径，而不是干瞪眼。 */
  if ($('btnOpenAutoStart')) $('btnOpenAutoStart').addEventListener('click', function () {
    var ok = false;
    try { ok = call('openAutoStart') === '1'; } catch (e) { ok = false; }
    toast(ok ? '请按上面列出的步骤设置一次'
             : '本机没找到启动管理入口，请到「系统设置 → 应用 → 本 BYD 控车」里手动允许自启动与后台运行');
  });

  /* ★★★ 3.21.24（用户 2026-11-04「删除 0x3D 的测试界面和按钮」）：
     微动解锁排查面板（#btnMicro3d → Micro3dActivity）已整块删除。
     ⚠ 只删"面板"：0x3D 的判定链路（MicroSwitchGate）与帧缓冲（Micro3dMonitor）原样保留，
       自动解锁逻辑一点没动。 */

  /* ★★★ 3.14.177（用户：「外观选项这个卡片去掉。因为在 APP 上面的标签页是可以控制的」）：
     设置页那组三选一 chips（#chipTheme）已从 HTML 删除，这里对它的点击绑定一并删除。
     主题切换唯一入口 = 下面这颗顶栏 🌙（#btnTheme）。 */

  // ★ 3.12.3 修：顶栏「夜晚模式」图标此前没有 click 监听（点了没反应），
  //   现在点一下按 跟随系统 → 深色 → 浅色 循环切换。
  $('btnTheme').addEventListener('click', function () {
    var cur = null;
    try { cur = localStorage.getItem(THEME_KEY); } catch (e) {}
    var next = (cur === 'system' || !cur) ? 'dark' : (cur === 'dark' ? 'light' : 'system');
    applyTheme(next);
    toast(next === 'system' ? '主题：跟随系统' : (next === 'dark' ? '主题：深色' : '主题：浅色'));
  });

  /* ★ 2026-10-09 废弃清理：原「双闪测试」的 refreshHazProbe() 及其「刷新」按钮绑定
     （3.15.0 临时物，过测即撤）已删除。
     结论留档：双闪状态全链路不可得 —— 云端 hazardLightStatus 恒为 0，
     蓝牙 3d00 帧开双闪前后逐字节相同。 */

  /* ★★★ 3.15.28（用户 2026-10-10）：「去掉使用教程」。原「使用教程」入口按钮 + 弹层
     （#btnTutorial / #sheetTutorial / #tutClose）已整体删除，这里不再有对应绑定。 */

  /* ★★★ 3.14.177（用户：「关于作者这个标签页设置成一个按钮。点击关于作者之后再弹出
     下面整个一长串的这些文字」）：原来那几段长文直接摊在「关于」卡片里，占掉整整一屏；
     现在收进弹层（#sheetAbout），卡片里只留一枚「关于作者」按钮，想看再点。 */
  /* ★★★ 3.21.76（用户 2026-11-09）：「取消日志自动上传…只保留导出诊断日志」。
     原来这里有一条隐藏入口 —— **长按「关于作者」3 秒**立即上传运行日志（`logUploadNow`）。
     该能力已整体移除（原生侧 LogUploader.uploadNow() 现在是空实现，网络出口不存在了）。
     ⇒ 这段长按监听一并删除：留着只会让用户长按后收到一个假的「日志已上传」提示。
     现在日志的唯一出口 = 设置页「导出诊断包」。 */
  $('btnAboutAuthor').addEventListener('click', function () {
    haptic('light');
    $('sheetAbout').hidden = false;
  });
  $('aboutClose').addEventListener('click', function () { $('sheetAbout').hidden = true; });
  /* ═══════════ ★★★ 3.21.37：常见问题（内容来自服务器）═══════════
     用户 2026-11-06：「把 q&a 文件在设置里面做一个常见问题解答按钮，点开之后就是这个文件，
     把这个文件放到服务器，和日志一样，服务器更新。」

     · 数据源 = 原生 DocsStore（GET <服务器>/qa），本页**不留任何兜底文案** ——
       服务器上改了 qa.json，这边点开就是新的，不用等发版。
     · 状态与更新日志同一套：ok / stale（有旧内容但这次没拉到）/ fail（什么都没有）/ empty。
     · 正文按 
 保留换行（.qa-a 用了 white-space:pre-wrap），条目默认折叠，点标题展开。 */
  var _qaTry = 0, _qaTimer = null;

  function qaFailHtml(sub) {
    return '<div class="chg-fail"><b>服务器故障，暂时不可用</b>' +
      '<div class="chg-fail-sub">' + esc(sub) + '</div></div>';
  }

  function paintQa() {
    var box = $('qaBody'); if (!box) return;
    var r = json(call('docs'), {}) || {};
    var d = r.qa || {};
    var state = String(d.state || 'empty');
    var raw = String(d.body || '');
    var doc = null;
    if (raw) { try { doc = JSON.parse(raw); } catch (e) { doc = null; } }

    var meta = $('qaMeta');
    if (meta) {
      meta.textContent = doc
        ? ('内容来自服务器 · ' + (state === 'stale'
            ? '服务器暂时连不上，这是上次取到的'
            : '更新于 ' + fmtAgo(Number(d.at) || 0)))
        : '';
    }

    if (!doc && state !== 'fail') {
      box.innerHTML = '<div class="chg-note">正在从服务器读取…</div>';
      if (_qaTry < 6) {
        _qaTry++;
        if (_qaTimer) clearTimeout(_qaTimer);
        _qaTimer = setTimeout(paintQa, 1500);
      } else {
        box.innerHTML = qaFailHtml('一直没读到常见问题，请检查网络后点「重新加载」。');
      }
      return;
    }
    if (!doc) {
      box.innerHTML = qaFailHtml('连不上常见问题服务器，请检查网络后点「重新加载」。');
      return;
    }

    var h = '';
    if (state === 'stale') {
      h += '<div class="chg-note warn">服务器暂时连不上 —— 下面是上次取到的内容（' +
           fmtAgo(Number(d.at) || 0) + '）</div>';
    }
    var ttl = $('qaTitle');
    if (ttl && doc.title) ttl.textContent = String(doc.title);
    var intro = $('qaIntro');
    if (intro) {
      if (doc.intro) { intro.textContent = String(doc.intro); intro.style.display = ''; }
      else { intro.style.display = 'none'; }
    }
    (doc.groups || []).forEach(function (g) {
      if (!g || !g.items || !g.items.length) return;
      h += '<div class="qa-group"><div class="qa-group-t">' + esc(String(g.name || '')) + '</div>';
      g.items.forEach(function (it) {
        if (!it || !it.q) return;
        h += '<div class="qa-item"><div class="qa-q">' + esc(String(it.q)) + '</div>' +
             '<div class="qa-a">' + esc(String(it.a || '')) + '</div></div>';
      });
      h += '</div>';
    });
    box.innerHTML = h || '<div class="chg-note">服务器上暂时没有内容。</div>';
  }

  /* 点标题展开 / 收起（委托，正文是 innerHTML 重建的，不能逐条绑） */
  document.addEventListener('click', function (e) {
    var q = (e.target && e.target.closest) ? e.target.closest('.qa-q') : null;
    if (!q) return;
    var it = q.parentNode;
    if (it) it.classList.toggle('open');
  });

  if ($('btnQa')) {
    $('btnQa').addEventListener('click', function () {
      haptic('light');
      _qaTry = 0;
      var sh = $('sheetQa');
      if (sh) sh.hidden = false;
      paintQa();
    });
  }
  if ($('btnQaClose')) {
    $('btnQaClose').addEventListener('click', function () { $('sheetQa').hidden = true; });
  }
  if ($('btnQaReload')) {
    $('btnQaReload').addEventListener('click', function () {
      haptic('light');
      try { call('refreshDocs'); } catch (_) {}
      _qaTry = 0;
      var box = $('qaBody');
      if (box) box.innerHTML = '<div class="chg-note">正在重新连接服务器…</div>';
      setTimeout(paintQa, 1200);
    });
  }


  /* ★★★ 3.14.155：检查更新 —— 手动入口（原生侧手动检查不节流，问了就给确定结果） */
  $('btnCheckUpdate').addEventListener('click', function () {
    haptic('light');
    updManual = true;
    toast('正在检查更新…');
    call('checkUpdateNow');
  });

  /* 「稍后再说」—— 记下版本号，之后**不再自动弹**（非强制）；设置页随时能手动查 */
  $('btnUpdLater').addEventListener('click', function () {
    $('sheetUpdate').hidden = true;
    if (updState && updState.versionCode) call('ignoreUpdate', String(updState.versionCode));
    toast('好的，不再自动提醒这一版（设置页可随时手动检查）');
  });

  /* 「立即更新」—— 交给系统浏览器打开下载页：**不加任何权限、不做静默安装** */
  $('btnUpdGo').addEventListener('click', function () {
    if (!updState) return;
    var u = (updState.apkUrl || '').trim();
    if (!u) { toast('作者还没给下载地址，请到群里找作者要安装包', 'warn'); return; }
    haptic('light');
    call('openUpdateUrl', u);
    $('sheetUpdate').hidden = true;
    toast('已打开下载页；装完覆盖安装即可（同一签名，数据不会丢）');
  });

  // ★★★ 3.15.90：历史版本回退入口已并入「更新日志」列表（每条日志下附「⬇ 下载」按钮，
  //   见 renderAboutChangelog 与 initChgDl 委托），这里原来的 btnRollback184 独立入口一并移除。

  // ★ 3.14.6：导出日志按钮已随日志功能一并移除

  /* ★★★ 3.14.177（用户：「右上角的刷新按钮取消。因为我们采用的是下拉刷新和自动刷新，
     没必要要它了」）：顶栏刷新按钮的点击绑定删除（按钮已从 HTML 移除）。
     主动刷新仍有三条路径：下拉 90px、控车执行完 2.5 秒、保存配置后。 */

  /* 下拉刷新
     ★ 3.14.23：加了左右滑动切页之后，这里必须**排除横向手势**，
     否则一个斜着往下的横滑会被当成「下拉 90px」→ 误触发刷新。 */
  (function () {
    var startY = 0, startX = 0, pulling = false, content = $('content');
    content.addEventListener('touchstart', function (e) {
      if (e.touches.length !== 1) { pulling = false; return; }
      startX = e.touches[0].clientX;
      if (content.scrollTop <= 0) { startY = e.touches[0].clientY; pulling = true; }
      else pulling = false;
    }, { passive: true });
    content.addEventListener('touchmove', function (e) {
      if (!pulling) return;
      var dx = Math.abs(e.touches[0].clientX - startX);
      var dy = e.touches[0].clientY - startY;
      if (dx > 12 && dx > Math.abs(dy)) { pulling = false; return; }   // 横向手势 → 交给滑页逻辑
      if (dy > 90) { pulling = false; refreshStatus(false, true); toast('正在从比亚迪云取最新车况…'); }
    }, { passive: true });
    content.addEventListener('touchend', function () { pulling = false; }, { passive: true });
  })();

  /* ★★★ 3.14.155：更新检查的界面状态
     updState  = 最近一次检查结果（「稍后/立即更新」都要用它）
     updManual = 这一次是不是用户手动点的「检查更新」——
                 手动时无论结果如何都要回一句明确反馈，自动检查则**静默**。 */
  var updState = null, updManual = false;

  /* ═══════════ 原生 → JS 回调 ═══════════ */
  /* ═══════════════════════════════════════════════════════════════════════
     ★★★ 客户需求（2026-10-29）：「报警要通知栏 + 首页警示」的**首页警示条**。
     为什么不用 toast：toast 2.6 秒就消失，而"车没锁上"这件事要一直摆在那儿，
     直到用户看见并点掉。所以是常驻条 + 「知道了」按钮（点掉 = 同时撤掉通知栏那条）。
     数据源双轨（缺一条就会丢）：
       · 原生 push("onAlarm") → window.Q.onAlarm → renderAlarmBar（立刻刷）
       · call('alarmState')   → 页面加载 / 回前台主动拉（后台报警时 WebView 不在，push 已经丢了）
     ═══════════════════════════════════════════════════════════════════════ */
  function renderAlarmBar(o) {
    var bar = $('alarmBar');
    if (!bar) return;
    if (!o || !o.on) { bar.hidden = true; return; }
    var t = $('abTitle'), d = $('abDetail');
    if (t) t.textContent = o.title || '车辆异常';
    if (d) d.textContent = o.detail || '';
    bar.hidden = false;
  }
  function pullAlarmBar() {
    try { renderAlarmBar(json(call('alarmState'), {}) || {}); } catch (e) {}
  }
  (function initAlarmBar() {
    var ack = $('abAck');
    if (ack) ack.addEventListener('click', function () {
      haptic('light');
      var r = null;
      try { r = json(call('alarmAck'), {}) || {}; } catch (e) {}
      renderAlarmBar(r && r.on ? r : { on: false });
    });
    /* 首屏拉一次 */
    pullAlarmBar();
    /* 从后台回来的每一次都重拉（用户很可能是在别处收到通知才回来的） */
    document.addEventListener('visibilitychange', function () {
      if (!document.hidden) pullAlarmBar();
    });
  })();

  window.Q = {
    /* ★ 客户需求（2026-10-29）：报警状态推送（原生 AlarmCenter → push("onAlarm")）。
       载荷 = {on:true,key,title,detail,at} 或 {on:false}。
       ⚠ 这只是"立刻刷一下"；主界面不在时推送会丢，回来时靠 initAlarmBar 里的
         call('alarmState') 主动拉 —— 两条路必须都在，否则后台报的警回到前台就没了。 */
    onAlarm: function (s) { renderAlarmBar(json(s, {}) || {}); },
    /* ★ 3.16.90 二修：卡片中心配置推送（原生 cardCfg() → push("onCardCfg")）。
       push() 只认 window.Q 上的成员，必须挂在这里才收得到。 */
    onCardCfg: function (s) { if (window.__cardCfgPush) window.__cardCfgPush(s); },
    onStatus: function (s) {
      var r = json(s, {}) || {};
      refreshDone();                       // ★ 3.14.23：无论成败，先把"刷新中"收掉
      if (r.ok && r.brief) {
        // ★ 3.14.63：静默轮询回推的是**同一份缓存**，指纹没变就不重绘 ——
        //   否则界面每隔几秒整页闪一次（用户：「界面刷新太频繁」）。
        var sig = '';
        try { sig = JSON.stringify(r.brief); } catch (_e) { sig = ''; }
        if (!sig || sig !== lastBriefSig) { lastBriefSig = sig; renderStatus(r.brief); }
      }
      else {
        // ★ 3.14.11（用户报「没登录服务器蓝牙解锁却报错」）：
        //   蓝牙解锁成功后 2.5s 自动刷车况，服务器没配置 → 这里弹红色 toast，
        //   紧跟在「解锁成功」后面，看着像解锁报错。改：车况失败**不弹错**，
        //   只在顶栏小字说明 —— 蓝牙控车不需要服务器，别让车况报错污染控车结果。
        //
        // ★ 3.14.23（用户报「下拉刷新 服务器不返回数据 或者直接离线」）：
        //   上面那条"不弹错"保留，但**原因不能吞**。原来不管什么错都写成「车况读取失败」，
        //   用户看不到是超时、鉴权失败还是车机不在线。现在把服务器/网络的原话照实显示，
        //   并且**保留上一份数据**（lastGoodBrief 已经在 renderStatus 里存了，界面不清空）。
        var msg = r.err || '读取车况失败';
        // ★★★ 3.14.66（用户：「上面只显示最后一次成功的时间」）：
        //   顶栏不再写"刷新中 / 刷新失败"这类**过程文案** —— 取过一次数据后，
        //   顶栏就永远停在"上一次成功的时间"，失败不改它（改动留给日志与手动刷新的 toast）。
        //   唯一的例外是"还没配置账号"这种**长期状态**（不是过程），照旧提示。
        // ★★★ 3.15.109（用户截图实锤：公版纯蓝牙用户顶栏一直挂「尚未获取车况」）：
        //   原生侧 3.15.36 起把「未配置账号」的 err 文案改成了「未登录账户」（WebBridge.doStatus），
        //   这里的关键词却还只在找「还没配置」⇒ 匹配不上 ⇒ 回退显示「尚未获取车况」——
        //   一句像故障的过程文案挂在顶栏，而它实际是**长期状态**（没配账号，蓝牙控车不受影响）。
        //   账号被比亚迪云锁定的「登录已暂停」同理（也是长期状态，不能显示成「尚未获取」）。
        /* ★★★ 3.21.43（用户 2026-11-06）：「我们全程没有比亚迪登录账户，为什么还有账户登录失败的这种说法」。
           实锤：账户页的登录表单从 3.15.110 起就整块收进 `#acctLoginBox hidden`，用户**看不到任何登录入口**。
           原来的三条兜底文案全在引导用户"去填账号 / 去登录"，等于让他去找一个不存在的东西。
           ⇒ 统一只说一条路：账户页「钥匙授权」扫码（扫码会话走 WatchCloud，车况/云控照样能用）。 */
        if (msg.indexOf('还没配置') >= 0 || msg.indexOf('未登录') >= 0 || msg.indexOf('尚未授权') >= 0) {
          $('tbSub').textContent = '车况需要授权：账户页「钥匙授权」扫一次码 · 蓝牙控车不受影响';
        } else if (r.need_rescan === true || msg.indexOf('code=9001') >= 0) {
          // ★★★ 3.15.113（用户截图：code=9001「已在其他手表设备登录」）：
          //   扫码会话被其他手表顶掉 —— 后端已清死会话，这里直接调出扫码窗，
          //   用户不用自己去账户页翻「扫码授权钥匙」按钮（用户原话：
          //   「应该让用户重新扫码的，但是我们无法调出二维码」）。
          $('tbSub').textContent = '扫码授权已失效（其他设备登录过），请重新扫码';
          if (lastManual) {
            toast('授权已失效，请重新扫码', 'err');
            try { openWatchQr(); } catch (e) {}
          }
        } else if (msg.indexOf('登录已暂停') >= 0) {
          /* ★ 3.21.43：这一条只有走「账户线」才可能触发（扫码用户碰不到）。
             文案也不再提"账号/登录"，只说云端限制 —— 界面没有登录入口，提了只会让人去找。 */
          $('tbSub').textContent = '比亚迪云暂时限制了车况查询，稍后再试';
        } else if (!lastGoodBrief) {
          // 一次都没成功过 —— 没有"上一次成功时间"可显示，如实说还没取到
          $('tbSub').textContent = '尚未获取车况';
        }
        // 手动刷新失败 → 给一次明确反馈（静默轮询失败不打扰）
        // ★ 3.15.113：9001 已在上面弹过「授权已失效」并调出扫码窗，不重复弹
        if (lastManual && r.need_rescan !== true && msg.indexOf('code=9001') < 0) {
          toast('车况刷新失败：' + msg, 'err');
        }
      }
    },
    /* ★★★ 3.14.155：更新检查结果（原生 UpdateChecker 回调）
         r.has === true  → 有新版本：把弹层填好再弹出来
         r.has === false → 没有更新；用户手动点时用 r.err 给一句明确答复，
                            自动检查（updManual=false）**静默处理，不打扰**。 */
    onUpdate: function (s) {
      var r = json(s, {}) || {};
      updState = r;
      if (updManual) {
        updManual = false;
        if (!r.has) {
          var e = r.err || '已是最新版本';
          toast(e, e.indexOf('已是最新') >= 0 ? 'ok' : 'warn');
        }
      }
      if (!r.has) return;
      $('updSub').textContent = '新版本 ' + (r.versionName || '--') + '（当前 ' + (r.cur || '--') + '）';
      $('updLog').textContent = (r.changelog || '').trim() || '（作者未填写更新说明）';
      $('updHint').textContent = (r.apkUrl || '').trim()
        ? '更新完全自愿：不更新也能照常用，功能不会因为版本旧被停用。'
        : '作者还没给下载地址 —— 请到群里找作者要安装包。';
      $('sheetUpdate').hidden = false;
    },

    onCmd: function (s) {
      var r = json(s, {}) || {};
      $$('.ctl').forEach(function (b) { b.classList.remove('busy'); });
      $$('.btn').forEach(function (b) { if (b.id === 'btnAcOn' || b.id === 'btnAcOff') b.classList.remove('busy'); });
      var nm = ACT_CN[r.action] || r.action;
      // ★ 2026-09-29：30 秒超时被取消 —— 必须说清"没等到结果"，不说成功也不说失败
      if (r.cancelled === true) {
        toast(nm + '：' + (r.detail || '已取消（30 秒没等到执行结果）'), 'warn');
        // 取消 ≠ 没下发：刷一次车况，让"车到底动没动"用数据说话，别让人瞎猜
        setTimeout(function () { refreshStatus(true, true); }, 2000);
        loadCmdLog();
        return;
      }
      if (r.ok) {
        /* ★★★ 3.15.19（#230）：`confirmed === false` ⇒ 云端已受理、但没等到车端执行确认
           （原生 `WebBridge` push 的 `out.confirmed` = settled）。
           以前这种"已下发但没确认"也弹**绿**的，跟控制台账（现在记黄色「未确认」）口径打架；
           统一成中性黄 —— 不谎报成功，也不说成失败。
           ⚠ 只有云端链路会带 `confirmed` 字段；蓝牙成功的 push 里没有它 ⇒ undefined ⇒ 照旧绿。 */
        toast(nm + '：' + (r.note || '已下发'), r.confirmed === false ? 'warn' : 'ok');
        // ★ 3.14.23：控车执行完要看到"这一下真的生效了"，所以 2.5 秒后拉**实时**数据（fresh）
        setTimeout(function () { refreshStatus(true, true); }, 2500);
      } else if (r.uncertain === true) {
        /* ★★★ 3.14.191：**中性档** —— 指令确实发出去了，只是车机没回执，这不是失败。
           典型场景：「启动」在非锁车态 / 车已启动时，车机对 0x02 幂等静默（实测）；
           ★ 3.16.36：**「熄火」也归到这一档** —— 未回执不等于已熄火（不同车/固件对同一条 0x09
           可能回 1、回 65(0x41)、或完全不回），无法反推车辆状态，所以如实报「未确认」。
           ⚠ 既不报绿（不谎报成功）也不报红（别让用户以为蓝牙坏了），黄色 + 照常刷车况让数据说话。 */
        toast(nm + '：' + (r.detail || '指令已发出，未收到车机回执'), 'warn');
        setTimeout(function () { refreshStatus(true, true); }, 2500);
      } else {
        // ★ 3.15.113：云控撞上 9001（扫码会话被其他手表顶掉）→ 直接调出扫码窗重授
        var d = r.detail || '未知原因';
        toast(nm + '失败：' + d, 'err');
        /* ★ 3.15.114（2026-10-14 日志实证）：卸载重装 / 清数据后扫码会话蒸发，
           所有控车按钮报「尚未授权」，但报错文案不带扫码入口，用户只能在账户页自己翻
           「扫码授权钥匙」（截图 22:11 实锤「全部功能不可用」）。
           ⇒ 「尚未授权」与 9001 同权：直接调出扫码窗，不用用户自己找入口。 */
        if (d.indexOf('重新扫码') >= 0 || d.indexOf('code=9001') >= 0 || d.indexOf('尚未授权') >= 0) {
          setTimeout(function () { try { openWatchQr(); } catch (e) {} }, 800);
        }
      }
      loadCmdLog();
    },

    /* ★★ 2026-09-29（用户：「云端指令发送 延时去掉 改成排队 超时30s取消」）
       下面三个是 CloudCmdQueue 的排队状态回调：
         onCmdQueued  入队（告诉用户前面还压着几条，别以为点了没反应）
         onCmdRunning 轮到它了，正在下发
         onCmdChain   复合链（例如"车辆没熄火 → 先熄火再关窗"）启动了 */
    onCmdQueued: function (s) {
      var r = json(s, {}) || {};
      var nm = ACT_CN[r.action] || r.action;
      var ahead = Number(r.ahead || 0);
      toast(ahead > 0 ? (nm + '：已排队，前面还有 ' + ahead + ' 条')
                      : (nm + '：已排队'), 'ok');
    },
    onCmdRunning: function (s) {
      var r = json(s, {}) || {};
      var nm = ACT_CN[r.action] || r.action;
      if (r.next) toast('先' + nm + '，完成后接着' + (ACT_CN[r.next] || r.next), 'warn');
      else toast(nm + '：正在下发…');
    },
    onCmdChain: function (s) {
      var r = json(s, {}) || {};
      toast(r.text || '正在按序执行', 'warn');
    },
    /* ★★★ 3.15.40：onAcBook（空调预约台账回推）随预约功能删除。 */
    onHealth: function (s) {
      var r = json(s, {}) || {};
      var hint = $('cfgHint');
      busy($('btnSaveCfg'), false);
      if (r.ok) { hint.className = 'hint ok'; hint.textContent = '✓ 已保存，比亚迪云直连正常'; setAcctBtn(true); refreshStatus(false, true); }
      else { hint.className = 'hint err'; hint.textContent = '已保存，但连不上比亚迪云：' + (r.msg || '请核对账号/密码'); }
      loadKeepAlive();
    },
    /* 车辆能耗回执（★ 3.15.17 / #226）—— 数据源与节奏见 renderEnergy 上方那段注释 */
    onEnergy: function (s) {
      var r = json(s, {}) || {};
      enBusy = false;
      /* ★★★ 3.15.19（#226，用户 2026-10-10「…这个近7天趋势。报错的。」）：
         端点实测 404（路径不存在）⇒ 原生回 `unsupported:true`，此后也不再请求。
         处理原则 = **静默**：既不显示错误、也不显示这块卡片（默认就是隐藏的）。
         只有真拿到数据（ok）才把「车辆能耗」整块显示出来。 */
      if (r.unsupported) { enUnsupported = true; enData = null; return; }
      if (!r.ok) { enData = null; return; }
      enData = r.data || null;
      enAt = Date.now();
      showEnergy();
      renderEnergy();
    },
    // ★ 3.12.7：保存配置后的真实结果（上传 + 登录比亚迪自检）
    onSync: function (s) {
      var r = json(s, {}) || {};
      var hint = $('cfgHint');
      busy($('btnSaveCfg'), false);
      if (r.ok) {
        hint.className = 'hint ok';
        // ★ 3.14.158：原生那份回执里拼了车牌（"…已直连比亚迪云（粤A…）"）—— 隐藏态下一起脱敏
        hint.textContent = '✓ ' + maskPlate(r.msg || '凭据可用，已直连比亚迪云');
        setAcctBtn(true);
        // ★★★ 3.15.36：登录成功 → 把云端轮询定时器（重新）起来
        try { syncCloudPoll(true); } catch (e) {}
        refreshStatus(false, true);
      } else {
        hint.className = 'hint err';
        hint.textContent = '⚠ ' + maskPlate(r.msg || '上传失败');
        /* ★★★ 2026-10-11（用户规格）：四步没走全 ⇒ 按钮保持「保存账户并测试」 */
        setAcctBtn(false);
      }
      loadKeepAlive();
    },
    /* ★★★ 2026-10-11（用户规格）：四步登录的逐步回执 + 最终回执。
       onLoginStep → 逐条点亮 #loginSteps；onLoginDone → 解除按钮忙碌态。
       按钮从「保存账户并测试」切成「退出登录」由随后的 onSync（原生同推）统一处理
       （判据 = config().cloud_on，即四步全绿的 LOGIN_READY）。 */
    onLoginStep: function (s) {
      var r = json(s, {}) || {};
      if (r.index) loginStepsData[r.index] = r;
      renderLoginStepsAll();
    },
    onLoginDone: function () {
      busy($('btnSaveCfg'), false);
    },
    /* ★★★ 3.14.177（用户：「诊断这个按钮取消，相关代码已删除」）：
       原 onDiag 回调（把诊断结果写进设置页日志框 #logBox、复位 #btnDiag）整段删除 ——
       两个元素都已从 HTML 移除，留着会在原生推送时抛 TypeError。
       原生的 `push()` 带 `window.Q.onDiag &&` 守卫（WebBridge 实现），
       所以前端不再定义 onDiag 也完全安全。 */
    onBle: function (s) {
      var r = json(s, {}) || {};
      $$('.ctl').forEach(function (b) { b.classList.remove('busy'); });
      if (r.state) { renderBle(r.state); return; }
      if (r.ok) { toast(r.msg || '蓝牙指令已执行', 'ok'); }
      else {
        toast('蓝牙失败：' + (r.msg || '未知原因'), 'err');
        /* ★ 3.16.13（用户 2026-10-16）：车机**拒绝本机凭据**（uid/pwd 不被认可，典型是
           授权账户用非车主账号）时，原生失败文案里带「重新扫码」——
           这里直接**自动弹出扫码窗**，用户不用自己跑到账户页翻入口。 */
        var _m = String(r.msg || '');
        if (_m.indexOf('重新扫码') >= 0) {
          setTimeout(function () { try { openWatchQr(); } catch (e) {} }, 900);
        }
      }
      setTimeout(loadBle, 800);
    },
    onBleState: function (s) {
      /* ★ 3.16.5：原生推送回调里各自兜错 —— 这是最高频路径，
         任何一个渲染函数抛异常都会被原生吞掉且刷屏。 */
      var st = json(s, {}) || {};
      try { renderBle(st); } catch (eB) { warn('renderBle', eB); }
      try { renderScope(st); } catch (eS) { warn('renderScope', eS); }
    },

    /* ★ 2026-10-03：onKeySync（登录直下发结果回调）已随链路删除。 */
    /* ★ 2026-10-11 恢复：扫码授权事件（原生 WatchQrService → 界面）。 */
    onWatchQr: function (s) {
      wqLastEventAt = Date.now();   // ★ 3.16.3：喂出码看门狗 —— 证明原生链路确实在动
      var r = json(s, {}) || {};
      var ph = r.phase || '';
      if (ph === 'log' || ph === 'init') {
        if (r.msg) { wqLog(r.msg); if (ph === 'init') $('wqSub').textContent = r.msg; }
        return;
      }
      if (ph === 'qr') {
        if (r.qr) { $('wqQrImg').src = 'data:image/png;base64,' + r.qr; $('wqQrBox').hidden = false; }
        $('wqSub').textContent = r.msg || '请用「比亚迪官方 App」扫码授权';
        $('wqHint').className = 'hint';
        $('wqHint').textContent = '第 ' + (r.ver || 1) + ' 张码 · 自动换新，别用旧截图';
        wqLog('出码成功，等待官方 App 扫码…');
        return;
      }
      if (ph === 'confirm') {
        $('wqSub').textContent = r.msg || '已确认，正在领取钥匙…';
        $('wqHint').className = 'hint ok';
        $('wqHint').textContent = '✅ 官方 App 已确认，正在领取蓝牙钥匙…';
        return;
      }
      if (ph === 'ok' || (ph === '' && r.ok === true)) {
        var famOk = r.family === 'legacy' ? '老钥匙（legacy）'
                  : (r.family === 'dk' ? 'DK 新钥匙' : '');
        $('wqSub').textContent = r.msg || '授权成功';
        $('wqHint').className = 'hint ok';
        $('wqHint').textContent = '✅ ' + (r.msg || '授权成功') + (r.dkFp ? '（dk ' + r.dkFp + '）' : '');
        toast(famOk
          ? ('授权成功：你的车是「' + famOk + '」，蓝牙已按对应方案配置')
          : '授权成功，蓝牙钥匙已写入本机', 'ok');
        // ★ 3.15.111：授权成功 → 角标从「扫码即用」切「已授权」
        //   （车况/云控此时也已放行，见原生 doStatusWatch / WatchCloud）
        try { var tag = $('tagKeyAuth'); if (tag) tag.textContent = '已授权'; } catch (e) {}
        setTimeout(function () { $('sheetWatchQr').hidden = true; loadBle(); }, 1800);
        return;
      }
      if (ph === 'fail' || r.ok === false) {
        /* ★ 3.16.13：后台「免扫码刷新」失败**不算出码失败** —— 别把红字糊在用户脸上，
           用户手上那张码照样能用。只写进弹层日志备查。 */
        if (r.silent) { wqLog('免扫码刷新未成功（不影响手扫）：' + (r.msg || '')); return; }
        $('wqSub').textContent = '授权未完成';
        $('wqHint').className = 'hint err';
        $('wqHint').textContent = '✗ ' + (r.msg || '未知原因');
        wqLog(r.msg || '');
        return;
      }
    },
    // ★ 3.14.14：媒体蓝牙探测已随抑制功能一起移除
    /* ★★★ 3.15.13（用户 2026-10-09：「去掉扫码授权这个按钮。包括出二维码的这个功能。」）：
       原 `onWatchQr`（扫码授权事件回调，处理 phase = log/init/qr/confirm/ok/fail）
       + `onKey`（登录直下发结果回调，早已无原生来源）**一并删除**。
       取而代之 = `onLegacyPrepare`：「蓝牙直连 · 一键准备」（原生 legacyPrepare）的结果。 */
    onLegacyPrepare: function (s) {
      var r = json(s, {}) || {};
      /* 原生返回的 msg 是多行报告；界面只要第一行做提示，全文已随日志上传。
         失败最常见的原因 = 「还没填比亚迪账号 / 密码」—— 那条提示本身就是可执行的下一步。 */
      var msg = String(r.msg || '').split('\n')[0];
      if (r.ok) {
        toast('蓝牙直连已就绪', 'ok');
      } else {
        toast(msg || '蓝牙直连准备失败', 'err');
      }
      try { loadBle(); } catch (e) {}
    },
    onLog: function (m) { appendBleLog(m); },

    /* ★★★ 3.20.66（用户 2026-10-30）：「媒体卡片或者桌面卡片。点击按钮 控制日志必须同步显示」。
       原生台账一有新增/改判就把全量推上来（CmdLogStore.setOnChange）。
       用户正停在设置页（日志面板可见）时就地重渲染；不在设置页就只更新计数，
       等他自己翻过去时再拉一次 —— 不抢当前页面的滚动位置。 */
    onCmdLog: function (s) {
      try {
        if (typeof curPage !== 'undefined' && curPage === 'settings') {
          renderCmdLog(json(s, []) || []);
        }
      } catch (e) { warn('onCmdLog', e); }
    },
    onTheme: function () { applyTheme(localStorage.getItem(THEME_KEY) || 'system'); },

    /* ★★★ 客户需求（2026-10-29）：从巴法云同步配置（重装/换机后一键拉回）的结果。
       ok 为真时重新渲染卡片列表并刷一次云端状态，界面立刻反映"恢复了哪几张"。
       3.20.50：存档里还带**界面设置快照**（lsJson）——照写回 localStorage，
       写回后必须重载一次（主题 / 防误触 / 音效 / 车牌隐藏都在初始化时读一次）。 */
    onBemfaSync: function (s) {
      var r = json(s, {}) || {};
      var btn = $('btnBemfaPull');
      if (btn) btn.disabled = false;
      var n = 0;
      if (r.ok && r.lsJson) { try { n = lsApply(r.lsJson); } catch (e) { n = 0; } }
      if ($('cardsHint')) {
        /* ★ 3.20.64：逐项列出来 —— 哪一类是 0 一眼可见，不用再猜"到底做没做" */
        var lines = [r.msg || ''];
        if (r.detail && r.detail.length) {
          for (var i = 0; i < r.detail.length; i++) {
            if (r.detail[i]) lines.push('· ' + r.detail[i]);
          }
        }
        $('cardsHint').innerHTML = lines.join('<br>');
      }
      toast(r.msg || (r.ok ? '同步完成' : '同步失败'), r.ok ? 'ok' : 'warn');
      if (r.ok) {
        try { cardsInit(); } catch (e) {}
        try { call('cardsRefresh'); } catch (e) {}
        /* 写回了界面设置 ⇒ 留 1.6 秒让用户看到提示，再整页重载把新设置吃掉。 */
        if (n > 0) setTimeout(function () { try { location.reload(); } catch (e) {} }, 1600);
      }
    },

    /* ★★★ 2026-10-02（用户：小爱卡片界面）—— 原生建卡/删卡的结果回推。
       phase: noid（没填 UID）/ state（云端当前状态）/ step（逐张进度）/ doneOn / doneOff */
    onCards: function (s) {
      var r = json(s, {}) || {};
      if (r.phase === 'noid') {
        cardsBusy = false;
        $('cardsHint').textContent = '先在上面填巴法云 UID 并保存，再回来点「刷新状态」。';
        $('tagCards').textContent = '未开启';
        return;
      }
      if (r.phase === 'state') {
        if (r.ok) {
          cloudCards = r.cloud || [];
          cardsRender();
          customRender();
          $('cardsHint').textContent = cloudCards.length
            ? ('云端现有 ' + cloudCards.length + ' 张卡片。勾选后点「开启所选」即可补齐缺的。')
            : '云端还没有卡片。勾选后点「开启所选」，App 直接给你建好。';
        } else {
          cloudCards = null;
          cardsRender();
          customRender();
          $('cardsHint').textContent = r.msg || '读取失败';
        }
        return;
      }
      if (r.phase === 'step') {
        $('cardsHint').textContent = (r.total ? ('[' + r.done + '/' + r.total + '] ') : '') + (r.msg || '');
        if (r.topic) {
          // ★ 3.16.30：自定义卡的行在 #customList 里，两处都要找
          var cb = document.querySelector('#cardList input[data-topic="' + r.topic + '"]')
            || document.querySelector('#customList input[data-topic="' + r.topic + '"]');
          var cs = (cb && cb.parentNode) ? cb.parentNode.querySelector('.cs') : null;
          if (cs) {
            var del = (r.msg || '').indexOf('已删除') >= 0;
            cs.textContent = r.ok ? (del ? '未建立' : '已建立') : '失败';
            cs.style.color = r.ok ? (del ? 'rgba(127,127,127,.85)' : 'var(--ok)') : 'var(--danger)';
          }
        }
        return;
      }
      if (r.phase === 'doneOn' || r.phase === 'doneOff') {
        cardsBusy = false;
        var on = r.phase === 'doneOn';
        $('cardsHint').textContent = (on ? '开启' : '关闭') + (r.ok ? '完成 ✓' : '有失败项 ✗')
          + '（' + (r.n || 0) + ' 张）'
          + (on ? ' —— 卡名与原来完全一致，小爱自定义训练不受影响。'
                : ' —— 重新点「开启所选」会按原名字重建。');
        toast(on ? '卡片已开启' : '卡片已关闭', r.ok ? 'ok' : 'warn');
        call('cardsRefresh');     // 复查：界面状态一律以云端为准
        return;
      }
    }
  };

  /* ═════════ 卡片背景图（长按换图 · **每个主题各一张**）══════════ */
  /* ★ 3.14.21：图片从「右上角 150×110 小框」改为「整张卡片背景」后，
     长按热区也从那个小框改成**整张 hero 卡片**（id 由 heroCarImg → heroCard）。

     ★ 3.14.22 续：用户要求「长按替换图片的时候需要用户准备**两张**图片，一张黑色一张白色」
     ⇒ **暗色 / 浅色各存一张、互不覆盖**：
        · 在哪个主题下长按，换的就是那个主题的图；
        · 内置图（car-default.jpg / car-default-light.jpg）的显隐由 CSS 按 data-theme 决定；
        · 用户图的显隐由本段 applyCarImage() 管，两者靠 .has-user-dark / .has-user-light 协调；
        · 双击卡片 = 还原当前主题的内置图。 */
  var CAR_IMG_KEY_DARK  = 'qinl_car_img_dark_b64';
  var CAR_IMG_KEY_LIGHT = 'qinl_car_img_light_b64';
  var CAR_IMG_KEY_OLD   = 'qinl_car_img_b64';   // 3.14.21 及以前：只有一张通用图
  var carImgEl = $('heroCard');
  /* ★ 3.14.41：「长按换图」提示文字已删（用户：这个字样没必要），
     carHintEl / syncCarHint() 一并移除 —— 换图功能本身保留：长按换 / 双击还原。 */
  var carImgActualDark  = $('carImgActualDark');
  var carImgActualLight = $('carImgActualLight');
  var heroBgEl = $('heroBg');
  var longPressTimer = null;
  var longPressTriggered = false;

  /* 'system' 已在 applyTheme 里被解析成实际的 light / dark，这里拿到的必然是二者之一 */
  function curTheme() { return document.documentElement.getAttribute('data-theme') === 'light' ? 'light' : 'dark'; }
  function carKey(theme) { return theme === 'light' ? CAR_IMG_KEY_LIGHT : CAR_IMG_KEY_DARK; }
  function carEl(theme)  { return theme === 'light' ? carImgActualLight : carImgActualDark; }
  function carCls(theme) { return theme === 'light' ? 'has-user-light' : 'has-user-dark'; }
  function hasCarImage(theme) {
    try { var b = localStorage.getItem(carKey(theme)); return !!(b && b.length > 50); }
    catch (e) { return false; }
  }

  /* 老数据迁移：3.14.21 只有一张通用图 → 归到**暗色**主题（升级后用户的图不会凭空消失），
     浅色主题仍有内置的 car-default-light.jpg 兜底，不会难看。 */
  function migrateCarImage() {
    try {
      var old = localStorage.getItem(CAR_IMG_KEY_OLD);
      if (old && old.length > 50) {
        if (!localStorage.getItem(CAR_IMG_KEY_DARK)) localStorage.setItem(CAR_IMG_KEY_DARK, old);
        localStorage.removeItem(CAR_IMG_KEY_OLD);
      }
    } catch (e) {}
  }

  /* 把某个主题的图挂上 / 撤下。内置图那边不用管 —— CSS 的 has-user-* 规则会自动让位。 */
  function applyCarImage(theme) {
    var el = carEl(theme); if (!el) return;
    var b64 = null;
    try { b64 = localStorage.getItem(carKey(theme)); } catch (e) {}
    if (b64 && b64.length > 50) {
      if (el.getAttribute('src') !== b64) el.setAttribute('src', b64);
      el.style.display = '';
      if (heroBgEl) heroBgEl.classList.add(carCls(theme));
    } else {
      el.style.display = 'none';
      el.removeAttribute('src');
      if (heroBgEl) heroBgEl.classList.remove(carCls(theme));
    }
  }

  function loadCarImage() {
    migrateCarImage();
    applyCarImage('dark');
    applyCarImage('light');
  }

  if (carImgEl) {
    carImgEl.addEventListener('touchstart', function(e) {
      longPressTriggered = false;
      longPressTimer = setTimeout(function() {
        longPressTriggered = true;
        carImgEl.classList.add('longpressing');
        haptic('medium');
      }, 500);
    }, {passive:true});
    carImgEl.addEventListener('touchmove', function() {
      clearTimeout(longPressTimer);
      carImgEl.classList.remove('longpressing');
    }, {passive:true});
    carImgEl.addEventListener('touchend', function(e) {
      clearTimeout(longPressTimer);
      carImgEl.classList.remove('longpressing');
      if (longPressTriggered) { e.preventDefault(); e.stopPropagation(); pickCarImage(); }
    });
    carImgEl.addEventListener('touchcancel', function() {
      clearTimeout(longPressTimer); carImgEl.classList.remove('longpressing');
    });
    carImgEl.addEventListener('contextmenu', function(e) { e.preventDefault(); pickCarImage(); });
    /* ★ 3.14.22 续：双击 = 还原**当前主题**的内置背景图（长按负责换、双击负责还原）。
       双击的两次点击都在 500ms 长按阈值内抬起，touchend 会把长按计时器清掉，不会误触发。 */
    carImgEl.addEventListener('dblclick', function(e) { e.preventDefault(); resetCarImage(); });
  }

  /* ★ 3.14.158：双击车牌 = 切换「隐藏界面上所有车牌号」。
     ⚠ 必须 stopPropagation —— heroCard 整卡也绑了 dblclick（还原背景图），
       不拦住的话双击车牌会顺带把用户的背景图还原掉（这两件事完全无关）。 */
  var plateEl = $('carPlate');
  if (plateEl) {
    plateEl.addEventListener('dblclick', function (e) {
      e.preventDefault();
      e.stopPropagation();
      plateHidden = !plateHidden;
      try { localStorage.setItem(PLATE_HIDE_KEY, plateHidden ? '1' : '0'); } catch (e2) {}
      setPlateTexts(lastBrief);
      toast(plateHidden ? '车牌号已隐藏（双击车牌可恢复）' : '车牌号已恢复显示');
      haptic('light');
    });
  }

  function pickCarImage() {
    // ★ 3.14.19 修复「长按车图没弹出选图窗口」：
    //   原判断是 typeof call('pickImage') === 'function' —— 但 call() 是**立即执行**的桥调用，
    //   返回值是字符串，永远不可能是 function ⇒ 判断恒为 false，永远走 <input type=file> 兜底；
    //   而 WebView 又没实现 onShowFileChooser，兜底同样弹不出窗口 —— 两条路全哑。
    //   正确做法：按「桥方法是否存在」(B.pickImage) 判断；原生侧 3.14.19 已真正实现该方法。
    if (B && typeof B.pickImage === 'function') {
      var result = call('pickImage', 'car_image');
      if (result && result.length > 50) { saveCarImage(result); }
      else { toast('已取消选择', ''); }
      return;
    }
    // 兜底：WebView 文件选择器（需原生实现 onShowFileChooser 才能弹窗）
    var inp = document.createElement('input');
    inp.type = 'file'; inp.accept = 'image/png,image/webp,image/jpeg';
    inp.style.display = 'none';
    inp.onchange = function() {
      if (inp.files && inp.files[0]) {
        var reader = new FileReader();
        reader.onload = function(ev) { saveCarImage(ev.target.result); };
        reader.readAsDataURL(inp.files[0]);
      }
      document.body.removeChild(inp);
    };
    document.body.appendChild(inp); inp.click();
  }

  function saveCarImage(dataUrl) {
    try {
      if (!dataUrl || dataUrl.length < 50) { toast('已取消选择', ''); return; }
      /* ★★★ 3.14.198（用户 2026-10-09：「自定义背景图后你会把他的图片压缩的很虚。
         咱能不能就说不压缩？人家上传的什么清晰度，我们就用什么清晰度」）：
         **这里原来还有第二道压缩** —— canvas 缩到 1280×720 + JPEG .82。
         原生刚保下来的清晰度，在这一步当场又丢一道，而且 **JPEG→JPEG 是二次有损**
         （哪怕尺寸不变也会掉质量）。
         原生侧（`WebBridge.readImageDataUrl`）现在已按"显示所需"给出最合适的数据
         （长边 2560 / quality 95，带字节预算自适应）⇒ 这里**原样落盘，不再重绘**。 */
      doSaveCarImage(dataUrl);
    } catch(e) { toast('图片保存失败', 'err'); }
  }
  function doSaveCarImage(b64) {
    var theme = curTheme();
    try {
      localStorage.setItem(carKey(theme), b64);   // ★ 只覆盖**当前主题**那一张，另一张不动
      applyCarImage(theme);
      toast('已设为' + (theme === 'light' ? '浅色' : '暗色') + '主题背景图', 'ok');
    } catch(e) { toast('存储空间不足', 'err'); }
  }
  /* 双击卡片 → 还原**当前主题**的内置背景图（另一个主题的自定义图不受影响） */
  function resetCarImage() {
    var theme = curTheme();
    if (!hasCarImage(theme)) { toast('现在用的就是内置背景图', ''); return; }
    try { localStorage.removeItem(carKey(theme)); } catch (e) {}
    applyCarImage(theme);
    toast('已还原内置' + (theme === 'light' ? '浅色' : '暗色') + '背景图', 'ok');
  }
  loadCarImage();

  /* ═══════════ ★★★ 3.14.180 车型名自定义（长按 3 秒）═══════════
     用户 2026-10-08：「车型 长按3秒后就能自定义」。
     · 长按顶栏车型名 3 秒 → 输入框 → 保存（落盘到原生 CredentialManager，
       重启、切页、清缓存都在；只有"清 App 数据"会跟着其他设置一起丢）；
     · 留空保存 / 点「取消」= 不改；想恢复云端车型名 ⇒ 清空输入框再保存。

     ⚠⚠ 必须 stopPropagation：#carName 在 heroCard 内部，而 heroCard 自己绑了
        「长按 500ms = 换车图」。不拦住的话：按住 0.5 秒先把换图弹窗弹出来，
        3 秒后又弹车型名框 —— 两个窗口打架（与车牌双击拦冒泡是同一类问题）。 */
  var CAR_NAME_HOLD_MS = 3000;
  var carNameOverride = null;   /* null = 还没从原生取过；'' = 未自定义 */
  function carNameOv() {
    if (carNameOverride === null) {
      var v = call('getCarName');
      carNameOverride = (typeof v === 'string') ? v : '';
    }
    return carNameOverride;
  }
  /* 把车型名按当前值重画一次（不依赖云刷新，保存后立刻见效）。
     ★ 3.16.x：改走 renderCarTitle —— 与顶栏**同源**（自定义优先；否则「车型（年份后2位）」），
     免得两条路径拼出两种样子（旧实现这里只写 model，会漏掉年份）。 */
  function paintCarName() {
    if (!$('carName')) return;
    renderCarTitle(lastBrief);
  }
  function openCarNameSheet() {
    var el = $('cfCarName');
    if (el) el.value = carNameOv() || '';
    var h = $('carNameHint');
    if (h) {
      h.className = 'hint';
      h.textContent = carNameOv()
        ? '现在用的是你自定义的名字；清空后再保存 = 回到自动标题（车型 + 年份款）。'
        : '最多 24 个字；留空保存 = 自动显示「车型 + 年份款」（例如 秦PLUS DM-i 24款）。';
    }
    $('sheetCarName').hidden = false;
    try { if (el) el.focus(); } catch (e) {}
  }
  (function initCarNameHold() {
    var el = $('carName');
    if (!el) return;
    var t = null, fired = false;
    function clearHold() {
      if (t) { clearTimeout(t); t = null; }
      el.classList.remove('holding');
    }
    el.addEventListener('touchstart', function (e) {
      e.stopPropagation();          /* ← 别让 heroCard 的「长按换图」也起来 */
      fired = false;
      el.classList.add('holding');
      t = setTimeout(function () {
        t = null; fired = true;
        el.classList.remove('holding');
        haptic('medium');
        openCarNameSheet();
      }, CAR_NAME_HOLD_MS);
    }, { passive: true });
    el.addEventListener('touchmove', function (e) {
      e.stopPropagation(); clearHold();
    }, { passive: true });
    el.addEventListener('touchend', function (e) {
      e.stopPropagation();
      if (fired) { e.preventDefault(); e.stopPropagation(); }
      clearHold();
    });
    el.addEventListener('touchcancel', function () { clearHold(); });
    /* 桌面 / 调试环境（没有触摸）也能打开：右键同一入口 */
    el.addEventListener('contextmenu', function (e) { e.preventDefault(); openCarNameSheet(); });
  })();
  $('btnCarNameSave').addEventListener('click', function () {
    var v = ($('cfCarName').value || '').trim();
    carNameOverride = v;
    try { call('setCarName', v); } catch (e) {}
    $('sheetCarName').hidden = true;
    paintCarName();
    toast(v ? ('车型名已改为「' + v + '」') : '已恢复云端车型名', 'ok');
  });
  $('btnCarNameCancel').addEventListener('click', function () {
    $('sheetCarName').hidden = true;
  });

  /* ═══════════ 自定义输入框的「重置」按钮（3.20.59）═══════════
     用户 2026-10-29：「每个自定义输入框旁边 重置按钮呢？」
     ⇒ 统一行为：把输入框恢复成**出厂默认值**（就是 HTML 里 value= 写死的那个；
        没写 value 的，默认值 = 空）。
     分两批，因为保存路径本来就不一样：
       · RST_AUTO  —— 改完自动落盘那批（change 监听里就存）。重置完顺手 dispatch
                      change，一步到位，用户不用再点别处。
       · RST_MANUAL —— 要按旁边的保存按钮才落盘那批（账号 / 密码 / PIN / 车型名）。
                      这里**只清输入框、绝不提交**：原生对「留空的账号/密码/PIN」是
                      **保留原值**而不是清空（见 3525 行注释），偷偷提交空值只会让他
                      以为清掉了、其实没清，还会白跑一遍四步登录。
     ⚠ 按钮是动态插的，不改 index.html —— 少改结构就少一次"布局被撑坏"的机会。 */
  /* 3.20.61：inpBgWifi / inpBgSched 已改成 hidden 的数据载体（界面走弹层选择），
     不能再挂「重置」——它俩的父节点是 <body>，按钮会被插到页面最底下。 */
  /* ★ 3.20.63：`bgWifiRssiIn`（停扫信号门槛）也走这条 —— 重置 = 回 -70 并立刻落盘，
     默认值从 HTML 的 value 属性取（不是当前值），见 initResetBtns。 */
  var RST_AUTO = ['cfBemfa', 'inNearTrendWin', 'inLockGap', 'inLockRecheck', 'bgWifiRssiIn'];
  /* cfCustomName 是弹层里"卡片名称"，默认值就是空；只清框、由「建立卡片」落盘。 */
  var RST_MANUAL = ['cfUser', 'cfPass', 'cfPin', 'cfCarName', 'cfCustomName'];

  function initResetBtns() {
    RST_AUTO.concat(RST_MANUAL).forEach(function (id) {
      var el = document.getElementById(id);
      if (!el || el.dataset.rstReady === '1') return;
      el.dataset.rstReady = '1';
      /* 默认值只能从 **HTML 属性** 取：`el.value` 此刻已经被 loadConfig 回填过了，
         拿它当默认值等于"重置成当前值"，点了没反应。 */
      el.dataset.def = el.getAttribute('value') || '';
      var box = el.parentElement;
      // 密码框外面多套了一层 .pinbox（定位小眼睛用的），按钮要挂到 .fld 上
      if (box && box.classList && box.classList.contains('pinbox')) box = box.parentElement;
      if (!box || box.querySelector('[data-rst="' + id + '"]')) return;
      var b = document.createElement('button');
      b.type = 'button';
      b.className = 'rst';
      b.textContent = '重置';
      b.setAttribute('data-rst', id);
      box.appendChild(b);
    });
  }

  function resetField(id) {
    var el = document.getElementById(id);
    if (!el) return;
    var def = (el.dataset.def === undefined ? '' : el.dataset.def);
    el.value = def;
    if (RST_AUTO.indexOf(id) >= 0) {
      try { el.dispatchEvent(new Event('change', { bubbles: true })); } catch (e) {}
      toast(def === '' ? '已清空并保存' : ('已重置为默认值 ' + def), 'ok');
    } else {
      toast('已恢复默认，点下面的保存按钮才会生效', 'warn');
    }
  }

  document.addEventListener('click', function (e) {
    var t = e.target;
    var b = (t && t.closest) ? t.closest('[data-rst]') : null;
    if (!b) return;
    e.preventDefault();
    e.stopPropagation();   // 按钮在 <label> 里，不拦住会顺带把焦点扔回输入框
    try { haptic('light'); } catch (_) {}
    resetField(b.getAttribute('data-rst'));
  }, true);

  /* ═══════════ 启动 ═══════════ */
  (function boot() {
    var saved = null;
    try { saved = localStorage.getItem(THEME_KEY); } catch (e) {}
    applyTheme(saved || 'system');
    showPage('home');
    /* ★★★ 3.16.x：底部常驻版本行启动即填（renderAboutChangelog 平时只在切到
       账户/设置页时才跑，等切页就晚了）。 */
    try { renderAboutChangelog(); } catch (e) {}
    // ★ 3.14.172：滑动条一律「长按才能拖」（防误触改值，用户反馈预约时间/阈值老被碰到）
    initRangeLocks();
    // ★ 3.20.59：给每个自定义输入框补「重置」按钮（动态插，DOM 就绪后一次）
    try { initResetBtns(); } catch (e) {}
    /* ★★★ 3.15.51（用户 2026-10-11「音效卡片…默认折叠 保活卡片默认折叠」）：
       可折叠卡片 —— 点 .fold-head 切换父 .card.foldable 的 .folded（纯显示，不动数据）。
       委托到 document 上一次绑定，后续动态卡片不用重复挂。 */
    (function initFoldCards() {
      document.addEventListener('click', function (e) {
        var h = (e.target && e.target.closest) ? e.target.closest('.card.foldable > .fold-head') : null;
        if (!h) return;
        var c = h.parentNode;
        if (c && c.classList && c.classList.contains('foldable')) c.classList.toggle('folded');
      });
    })();
    /* ★★★ 3.15.90：更新日志里的「⬇ 下载」按钮 —— 委托到 document，动态渲染不用重复挂。
       走系统浏览器打开安装包（复用 openUpdateUrl，不做静默安装）。
       ⚠ 安卓不允许降级覆盖安装 ⇒ 下载老版本后要提示先卸载再装。 */
    (function initChgDl() {
      document.addEventListener('click', function (e) {
        var b = (e.target && e.target.closest) ? e.target.closest('.chg-dl') : null;
        if (!b) return;
        var ver = b.getAttribute('data-v') || '';
        if (!ver) return;
        haptic('light');
        call('openUpdateUrl', APK_BASE.replace('VER', ver));
        toast('已打开下载页。装回老版本前请先在系统设置里卸载本 App（安卓不允许直接降级覆盖）。');
      });
    })();
    // ★★★ 3.15.36（用户 2026-10-10）：「云端功能默认全部禁止…禁止 = 不参加任何耗电活动」。
    //   一次同步桥调用读登录态（config 是本机加密读取，零网络）。
    //   未配置比亚迪账号（默认态）→ 不首刷车况、不注册 5 秒轮询定时器。
    var cloudCfg = false;
    try { cloudCfg = !!(((json(call('config'), {}) || {}).byd_user) || '').trim(); } catch (e) {}
    if (B) {
      // ★★★ 3.15.36：未配置比亚迪账号时**一次云端车况都不拉**（首屏也不打）。
      if (cloudCfg) { toast('正在连接比亚迪云…'); refreshStatus(false, true); }
      setTimeout(loadBle, 900);
      // ★★★ 3.15.40：首屏不再读空调预约台账（功能已删）。
    } else {
      $('tbSub').textContent = '界面未接上原生层';
      toast('界面未接上原生层', 'err');
    }
    // ★★★ 3.14.66（用户：「主界面 5 秒拉一次数据。用户手动刷新另算」）：
    //   静默轮询 = **5 秒**一次（与用户口径一致）。
    //   ⚠ 前端这句只是"问"一次；真去比亚迪云抓不抓得住、多久抓一次，
    //     由原生侧的「真抓取最小间隔闸」（MIN_REFRESH_MS）决定 ——
    //     无论前端问得多快，短窗口内一律回本地缓存，一个云请求都不发。
    //   **手动下拉/点刷新按钮（fresh=true）不走这道静默节流**，是"另算"的那一次。
    // ★★★ 3.15.36：这个定时器**只在已配置比亚迪账号时才注册**（syncCloudPoll）。
    //   未登录时**根本不注册**（不占任何 CPU / 不产生唤醒）—— 这才是"不参加任何耗电活动"。
    syncCloudPoll(cloudCfg);
    // ★ 3.14.14（用户报「UI 刷新太缓慢」）：蓝牙信号/状态改为原生推送（onBleState），
    //   这里再加一道本机轮询兜底（bleState 只读本地静态变量，零开销、零网络）。
    // ★★★ 3.15.51（用户 2026-10-11「蓝牙前台扫描变成 1 秒一次」）：2 秒 → **1 秒**。
    //
    // ★★★ 3.21.33：**退回 3 秒，并且页面隐藏时完全不跑。**
    //   3.15.51 那次提速的副作用被后来的东西放大了：
    //     · 原生 `WebBridge.push("onBleState")` 本来就每秒推一次，`renderBle` 挂在推送
    //       上已经在跑 ⇒ 这条 1 秒轮询是**第二条**每秒路径，两条叠起来 = 每秒两次；
    //     · `call()` 是同步 `@JavascriptInterface`，JS 线程会阻塞到原生返回，
    //       而原生侧 `AppLog.add` 还持着全局锁（见 AppLog 3.21.33 的注释）；
    //     · `renderBle` 不只是改一个数字：它会刷顶栏「品牌·车型」、媒体蓝牙抑制行、
    //       示波器状态 —— 每次都可能触发重排。
    //   页面在非蓝牙页滑动时，这些全是白做的工作，用户体感就是"滑起来发黏"。
    //   推送还在，1 秒变 3 秒不会让状态"卡住不更新"，只是少了一层无谓叠加。
    setInterval(function () {
      if (document.hidden) return;
      try { renderBle(json(call('bleState'), {}) || {}); } catch (e) {}
    }, 3000);
  })();

  /* ═══════════════════════════════════════════════════════════════════════════
     ★★★ 3.15.94（用户）：蓝牙示波器 —— 常驻蓝牙页首卡（只采集显示，不发任何控制指令）。
       · 进蓝牙页自动启动渲染循环，离开自动停；数据源 = 原生推送 + 200ms 自驱拉取（双保险）；
       · 波形：实时 RSSI 环形缓冲 + 进入/离开两条阈值虚线，一眼看清「信号 vs 设置」；
     ═══════════════════════════════════════════════════════════════════════════ */
  var scopeBuf = [];           // 环形：{t, raw, filt}；t=Date.now()，raw=瞬时采样，filt=滤波后
  var scopeTriggers = [];      // 触发标注：{t, action}；t=时间戳，action="unlock"/"lock"
  var SCOPE_MAX = 3600;        // 点数上限（10 分钟 @500ms = 1200 点，留余量）
  /* ★★★ 3.20.17（用户 2026-10-25：「示波器前台采样有补点现象，为什么不能跟息屏
     情况一样直接读取历史记录？延迟个几百毫秒没问题」）—— **实时段与历史同源化**。
     旧链路的病根：前台每 200ms 从 bleState 自补一个点。而 bleState 的 rssi 在读失败
     时是 -100 哨兵（lastRssi = if (bleValid) rawSample else -100），一帧失败就画一根
     竖刺；切标签页 scopePageEnter 整体重拉原生历史（原生只记真帧值，没有 -100）
     ⇒ 波形"突然好了"，随后实时补点又把刺喂回来 —— 这就是「切走再切回就正常、
     过一会又开始」的全部原因。
     现在：前端**不再自造任何波形点**。实时段每 500ms 调 scopeHistorySince(游标)
     增量拉原生缓冲（scopeAddPoint 只在真读到新帧时记点，-100/100 哨兵根本进不去；
     断开 ≥5s 由原生插 (0,0) 断点哨兵，画线遇 0 自动断线）。息屏 / 前台 / 切页
     三种状态画的是同一份数据，波形永远等于原生记到的真实帧序列。
     退役：前端 6s 宽限断点（SCOPE_BREAK_GRACE_MS）与 5s 无值断口（SCOPE_NOVAL_BREAK_MS）
     —— 断开显示完全由原生断点哨兵承担，前端自造断点的两条路径整体删除。 */
  /* ★ 3.16.12（用户「删除关于媒体蓝牙在示波器的显示」）：
     `scopeMediaBuf` / `SCOPE_MEDIA_MAX` / `SCOPE_MEDIA_STEP_MS` 三个媒体曲线变量
     随媒体曲线一并删除 —— 示波器只剩「原始采样 / 判定曲线 / 进入阈值 / 离开阈值」。 */
  var diagKeep = false;   // 「息屏取样本」独立开关（与「打开示波器」是或关系，任一为真都恒扫）
  var SCOPE_WINDOW_MS = 600000;  // ★ 3.15.104：数据保留上限 10 分钟（超出自动丢弃）
  /* ★★★ 3.15.104（用户）：数据留 10 分钟，但**平时只显示最近 2 分钟**。
     · 双指捏合 = 缩放（15 秒 ~ 10 分钟）；单指左右拖 = 平移看历史；双击 = 还原 2 分钟。
     · 放大/平移后视窗右边界不再跟随最新；拖回贴住右缘会自动恢复「跟随最新」。 */
  var SCOPE_VIEW_DEFAULT_MS = 120000;   // 平时显示 2 分钟
  var SCOPE_VIEW_MIN_MS = 15000;        // 最多放大到 15 秒
  var scopeViewSpan = SCOPE_VIEW_DEFAULT_MS;   // 当前显示时长（ms）
  var scopeViewEnd = 0;                        // 视窗右边界时间戳；0 = 跟随最新
  function scopeFmtDur(ms) {
    var s = Math.max(0, Math.round(ms / 1000));
    var m = Math.floor(s / 60);
    var ss = s - m * 60;
    return m + ':' + (ss < 10 ? '0' : '') + ss;
  }
  var SCOPE_TOP = -20, SCOPE_BOT = -110;   // 信号轴：-20(上) ~ -110(下)，覆盖实际 RSSI 全段
  var SCOPE_PAD_L = 34;   // 左侧 Y 轴刻度区宽度（像素）
  var SCOPE_PAD_B = 16;   // 底部 X 轴时间刻度区高度（像素）

  function scopeSetTxt(id, v) { var el = $(id); if (el) el.textContent = v; }

  var SCOPE_STORE_KEY = 'scope.buf.v1';
  var scopeLastSaveAt = 0;
  // ★★★ 3.15.9x：波形持久化 —— 划掉后台杀进程，重开后波形不丢。
  //   每 2 秒把 scopeBuf 落 localStorage（WebView 的 DOM storage 存在 app 数据目录，
  //   进程死了也不清）。打开示波器时读回。
  function scopeSave() {
    try {
      localStorage.setItem(SCOPE_STORE_KEY, JSON.stringify(scopeBuf));
    } catch (e) {}
  }
  function scopeLoad() {
    try {
      var raw = localStorage.getItem(SCOPE_STORE_KEY);
      if (!raw) return null;
      var arr = JSON.parse(raw);
      if (!Array.isArray(arr)) return null;
      var cutoff = Date.now() - SCOPE_WINDOW_MS;
      var out = [];
      for (var i = 0; i < arr.length; i++) {
        var r = arr[i];
        if (r && typeof r.t === 'number' && r.t >= cutoff) out.push(r);
      }
      return out.length ? out : null;
    } catch (e) { return null; }
  }
  // ★★★ 3.15.91（用户）：从原生拉波形历史 + 触发标注（划掉后台不丢）。
  //   原生（前台服务保活）在采样循环里持续记录并落盘文件；localStorage 那套
  //   存不下划掉期间的波形（前端 WebView 进程死）。这里优先读原生，localStorage 兜底。
  function scopeLoadNative() {
    try {
      var h = json(call('scopeHistory'), null);
      if (!h) return null;
      var out = { buf: [], triggers: [] };
      if (Array.isArray(h.buf)) out.buf = h.buf;
      if (Array.isArray(h.triggers)) out.triggers = h.triggers;
      if (Array.isArray(h.media)) out.media = h.media;   // ★ 3.16.x 媒体蓝牙曲线
      return out;
    } catch (e) { return null; }
  }
  function scopePush(rec) {
    scopeBuf.push(rec);
    var cutoff = Date.now() - SCOPE_WINDOW_MS;
    while (scopeBuf.length && scopeBuf[0].t < cutoff) scopeBuf.shift();
    while (scopeBuf.length > SCOPE_MAX) scopeBuf.shift();
    var now = Date.now();
    /* ★ 3.15.104：10 分钟满窗约 3300 点（序列化 ~130KB），2s 一写太重 → 10s 一次。
       这套 localStorage 只是原生历史（scopeHistory）的兜底，丢 10s 无影响。 */
    if (now - scopeLastSaveAt >= 10000) { scopeLastSaveAt = now; scopeSave(); }
  }

  /* ★★★ 3.20.17：实时段同源化 —— 增量拉原生波形点（前台不再自补点）。
     游标 = scopeBuf 里最后一个原生点的时间戳；每 500ms 拉一次 t > 游标的新点
     （真帧值 + 原生断点哨兵 (0,0)），triggers 全量同步。原生 scopeAddPoint 只在
     真读到新帧时记点，读失败的 -100 哨兵永远进不了这里 ⇒ 波形不再有竖刺，
     且与息屏 / 切页后的显示完全同一份数据。失败静默跳过（下轮游标不变重拉）。 */
  var scopePullCursor = 0;     // 已拉到的最后一个原生点 t
  var scopeLastPullAt = 0;
  var SCOPE_PULL_INTERVAL_MS = 500;
  function scopePullNative() {
    var now = Date.now();
    if (now - scopeLastPullAt < SCOPE_PULL_INTERVAL_MS) return;
    scopeLastPullAt = now;
    try {
      var h = json(call('scopeHistorySince', String(scopePullCursor)), null);
      if (!h) return;
      var pts = Array.isArray(h.buf) ? h.buf : [];
      for (var i = 0; i < pts.length; i++) {
        var p = pts[i];
        if (!p || typeof p.t !== 'number') continue;
        if (p.t <= scopePullCursor) continue;   // 去重（原生/前端时钟同一台机器，无偏移）
        scopePush(p);
        scopePullCursor = p.t;
      }
      if (Array.isArray(h.triggers)) scopeTriggers = h.triggers;
    } catch (e) { warn('scopePullNative', e); }
  }

  function renderScope(st) {
    if (!st) st = {};
    // 实时状态行
    // ★ 3.20.82：三态。旧版 `st.connected ? '已连接' : …` 在常连 + RSSI 读失败时
    //   会显示「未连接」，可链路其实 LIVE —— 这就是用户说的「环不绿」。
    var _lk = st.link;
    if (_lk !== 'live' && _lk !== 'standby' && _lk !== 'down') {
      _lk = (st.connected === true || (st.connected === undefined && st.state === 'near')) ? 'live' : 'down';
    }
    var _lkLive = (_lk === 'live');
    scopeSetTxt('scopeConn', (_lkLive ? '已直连' : (_lk === 'standby' ? '待命'
      : (st.running ? '未连接' : '守护未开'))) +
      /* ★★★ 3.21.78（用户「抑制在连接状态显示出来」）：媒体抑制**此刻生效**时，
         连接状态格追加「· 抑制中」—— 用户开着抑制来示波器页核对，
         一眼就能看出"连着 ⇒ 正在拦"，不用去停采页翻开关。 */
      ((st.mediaSupActive === true) ? ' · 抑制中' : ''));
    var _lc = $('scopeConn');
    if (_lc) {
      _lc.classList.toggle('link-live', _lkLive);
      _lc.classList.toggle('link-standby', _lk === 'standby');
      _lc.title = st.linkDetail || '';
    }
    /* ★ 3.15.104：这格显示**判定值**（judged），与「判定曲线」同源 —— 你现在看到的就是自动控车比较的那个数。 */
    /* ★ 3.20.82：直连在线但没有新采样时，如实写「在线·无采样」，不再显示一个像坏了的「--」。 */
    scopeSetTxt('scopeRssi', (st.rssiFilt != null) ? (Math.round(st.rssiFilt) + ' dBm')
      : (_lkLive ? '在线·无采样' : '--'));
    scopeSetTxt('scopeState', st.state || '--');
    /* ★ 3.15.110：车机完整 MAC（用户要求「蓝牙信号波右边显示完整的mac地址」）。 */
    scopeSetTxt('scopeMac', st.mac ? String(st.mac) : '未绑定');
    // ★★★ 3.15.91：触发标注以原生为准（原生在判定达成时记录，前端只回显）。
    if (st.triggers && Array.isArray(st.triggers)) scopeTriggers = st.triggers;
    var _dk = $('swDiagKeep');
    if (_dk) _dk.classList.toggle('on', !!diagKeep);

    /* ★★★ 3.20.17：实时补点整块退役。波形缓冲唯一来源 = 原生历史
       （scopePageEnter 全量 + scopePullNative 增量）。st.rssi 在读失败时是 -100 哨兵，
       旧实现把它当真值补进缓冲 —— 这就是竖刺与「切页就好、过会又犯」的根源。
       st 现在只用于：状态行文本、触发标注同步、息屏判定值显示。 */
    /* ★ 3.16.12（用户「删除关于媒体蓝牙在示波器的显示」）：
       媒体曲线缓冲填充（scopeMediaBuf）与「媒体」状态格文本（scopeSetTxt('scopeMedia', …)）
       已整块删除 —— 示波器不再有任何媒体蓝牙相关显示。 */

    /* ★★★ 3.16.5：画图本身抛错**不许**掀掉调用方（onBleState 推送 / scopePageEnter 钩子）。
       3.16.2~3.16.4 就是一个 scopeDraw 内的未声明变量抛 ReferenceError，沿
       scopeDraw → renderScope → scopePageEnter → showPage 的 catch 一路穿出去，
       把页面钩子后半段（call('advParams') / startScopeLoop()）整个废掉
       ⇒ 波形空白 **且** 采样调整卡永远「读取中…」。这里兜住，最坏只丢一帧波形。 */
    if (curPage === 'ble') { try { scopeDraw(st); } catch (eDraw) { warn('scopeDraw', eDraw); } }
  }

  function scopeY(v, h) {
    var y = h * (v - SCOPE_TOP) / (SCOPE_BOT - SCOPE_TOP);
    return Math.max(0, Math.min(h, y));
  }

  function scopeDraw(st) {
    var cv = $('scopeCanvas'); if (!cv) return;
    // ★ 3.20.82：直连在线 = 曲线不许看起来"死了"（见函数末尾的在线保持标注）。
    var _drawLink = st && st.link;
    var _drawLive = (_drawLink === 'live') ||
      (_drawLink === undefined && st && st.connected === true);
    var dpr = window.devicePixelRatio || 1;
    var w = cv.clientWidth || 300, h = cv.clientHeight || 150;
    if (w <= 0 || h <= 0) return;
    if (cv.width !== Math.round(w * dpr) || cv.height !== Math.round(h * dpr)) {
      cv.width = Math.round(w * dpr);
      cv.height = Math.round(h * dpr);
    }
    var ctx = cv.getContext('2d');
    if (!ctx) return;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, w, h);

    var plotW = w - SCOPE_PAD_L;
    var plotH = h - SCOPE_PAD_B;
    if (plotW <= 10 || plotH <= 10) return;

    // ── 绘图区边框（★ 3.16.46 二次修正）：X/Y 轴明确限定范围 —— 左 SCOPE_PAD_L、
    //    底 plotH，网格/波形/阈值线全部只在这个矩形里面，不越过轴。 ──
    ctx.strokeStyle = 'rgba(150,162,182,.40)';
    ctx.lineWidth = 1;
    ctx.strokeRect(SCOPE_PAD_L + 0.5, 0.5, plotW - 1, plotH - 1);

    // ── Y 轴：刻度数字（★ 3.16.44 二次修正）──
    //   · 档位随画布高度自适应：目标 5dB 一档，但相邻数字间距不足 14px 时自动放宽
    //     （5→10→20dB）—— 矮画布上 19 个数字会叠成一团糊满左侧（测试车 截图实锤）；
    //     高度够时就是用户要的 5dB 档。
    //   · 文字钳在绘图区内（y ∈ [7, plotH-7]）：顶部 -20 / 底部 -110 的数字不再被
    //     画布边缘裁掉一半。
    //   · 网格横线不画（只留刻度文字 + 波形 + 阈值线）。
    ctx.font = '10px system-ui, sans-serif';
    ctx.textBaseline = 'middle';
    var Y_STEPS = [5, 10, 20];
    var yStep = Y_STEPS[Y_STEPS.length - 1];
    for (var yi = 0; yi < Y_STEPS.length; yi++) {
      if (plotH * Y_STEPS[yi] / (SCOPE_BOT - SCOPE_TOP) >= 12) { yStep = Y_STEPS[yi]; break; }
    }
    for (var g = SCOPE_TOP; g >= SCOPE_BOT; g -= yStep) {
      var gy = scopeY(g, plotH);
      if (gy < 7 || gy > plotH - 7) continue;   // 贴边的整档直接不标（防裁剪/防叠 X 轴）
      var gyy = Math.round(gy) + 0.5;
      // ★ 分隔线（Y 轴档位）：横线严格限制在绘图区内（左轴 → 右边框），不越出
      ctx.strokeStyle = 'rgba(150,162,182,.16)';
      ctx.lineWidth = 1;
      ctx.beginPath();
      ctx.moveTo(SCOPE_PAD_L, gyy);
      ctx.lineTo(SCOPE_PAD_L + plotW, gyy);
      ctx.stroke();
      // 轴缘短刻度线
      ctx.strokeStyle = 'rgba(150,162,182,.55)';
      ctx.beginPath();
      ctx.moveTo(SCOPE_PAD_L, gyy);
      ctx.lineTo(SCOPE_PAD_L + 5, gyy);
      ctx.stroke();
      ctx.textAlign = 'right';
      ctx.fillStyle = 'rgba(150,162,182,.9)';
      ctx.fillText(String(g), SCOPE_PAD_L - 5, gyy);
    }

    // ── X 轴：时间刻度（★ 3.16.44：**真实时钟时间** HH:MM:SS + 档位随缩放自适应）──
    //   旧版是相对时间（「现在」「-30s」），用户看不出具体时刻；现在标签直接显示时分秒，
    //   刻度对齐真实时钟边界（Unix 毫秒 %step==0，跨缩放/平移稳定，不随拖动跳动）。
    //   ★ 二次修正（用户 18:50 截图：10 分钟视窗下 15s 固定档标签叠成一团）：
    //     档位随视窗自适应 —— 从 15s 起翻倍选档，让标签落在 3~8 个；所有档位都是 15s
    //     的整数倍，边界永远落在真实时钟的整齐时刻上。网格竖线不画（只留刻度文字）。
    var n = scopeBuf.length;
    /* ★★★ 3.21.78（用户 2026-11-09「示波器抑制的时候时间线要动」）：
       旧写法把窗口右端钉在**最后一个采样点**（t1 ≤ lastT）⇒ 停采/抑制期间没有新点，
       lastT 不动，整个时间窗连同刻度一起冻结 —— 用户看到的是"画面死了"，
       分不清"没在采"还是"App 卡了"。
       现在 follow 模式（没在拖动/平移）下右端跟**当前时刻**走：时间刻度持续向左滚动，
       没数据的时段曲线尾部留白 —— 一眼看出"时间在走，只是这段时间没采样"。
       手动平移（scopeViewEnd>0）不受影响；无论如何不画到未来（t1 ≤ now）。 */
    var nowMs = Date.now();
    var lastT = n ? scopeBuf[n - 1].t : nowMs;
    var firstT = n ? scopeBuf[0].t : (lastT - SCOPE_WINDOW_MS);
    var spanMs = Math.max(SCOPE_VIEW_MIN_MS, Math.min(SCOPE_WINDOW_MS, scopeViewSpan));
    var rightEdge = Math.max(lastT, nowMs);
    var t1 = (scopeViewEnd > 0) ? scopeViewEnd : rightEdge;
    if (t1 > nowMs) t1 = nowMs;
    var minEnd = Math.min(firstT + spanMs, rightEdge);
    if (t1 < minEnd) t1 = minEnd;
    var t0 = t1 - spanMs;
    var follow = (scopeViewEnd <= 0);
    var X_STEPS = [15, 30, 60, 120, 300, 600];   // 秒；全部为 15 的倍数 ⇒ 对齐真实时钟
    // 档位选择：不只数标签个数 —— **标签宽度也要算进去**（HH:MM:SS ≈ 8 字符 ≈ 50px），
    // 相邻标签间距必须 ≥ 54px，否则像 3:43 视窗选 30s 档那样叠成一团（测试车 截图实锤）。
    var stepMs = X_STEPS[X_STEPS.length - 1] * 1000;
    for (var xi = 0; xi < X_STEPS.length; xi++) {
      var cnt = spanMs / 1000 / X_STEPS[xi];
      if (cnt <= 8 && plotW / Math.max(1, cnt) >= 54) { stepMs = X_STEPS[xi] * 1000; break; }
    }
    ctx.textAlign = 'center';
    ctx.textBaseline = 'top';
    ctx.font = '10px system-ui, sans-serif';
    for (var tick = Math.ceil(t0 / stepMs) * stepMs; tick <= t1; tick += stepMs) {
      var tx = Math.round(SCOPE_PAD_L + (tick - t0) / spanMs * (w - SCOPE_PAD_L)) + 0.5;
      // 挤在最左/最右边缘的刻度标签会出画布或叠字 → 太贴边就不标（分隔线照画）
      var showLabel = (tx >= SCOPE_PAD_L + 28 && tx <= w - 30);
      // ★ 分隔线（X 轴档位）：竖线严格限制在绘图区内（顶 → 底轴），随拖动/缩放实时移动，
      //   一个时间档位对应一条，波形在哪个时刻对齐哪条线一眼可读
      ctx.strokeStyle = 'rgba(150,162,182,.16)';
      ctx.lineWidth = 1;
      ctx.beginPath();
      ctx.moveTo(tx, 0);
      ctx.lineTo(tx, plotH);
      ctx.stroke();
      // 轴缘短刻度线
      ctx.strokeStyle = 'rgba(150,162,182,.55)';
      ctx.beginPath();
      ctx.moveTo(tx, plotH - 5);
      ctx.lineTo(tx, plotH);
      ctx.stroke();
      if (!showLabel) continue;
      ctx.fillStyle = 'rgba(150,162,182,.9)';
      var d = new Date(tick);
      var hh = ('0' + d.getHours()).slice(-2), mm = ('0' + d.getMinutes()).slice(-2), ss = ('0' + d.getSeconds()).slice(-2);
      ctx.fillText(hh + ':' + mm + ':' + ss, tx, plotH + 3);
    }
    // 左上角：当前视图跨度 / 已存数据跨度（一眼知道缩放到哪一档）
    ctx.textAlign = 'left';
    ctx.textBaseline = 'top';
    ctx.font = '10px system-ui, sans-serif';
    ctx.fillStyle = 'rgba(150,162,182,.72)';
    ctx.fillText('视图 ' + scopeFmtDur(spanMs) + ' · 数据 ' + scopeFmtDur(lastT - firstT),
                 SCOPE_PAD_L + 3, 2);

    // ── 阈值线：进入(绿实线) / 离开(橙虚线) ──
    var en = Number(st.rssiEnter != null ? st.rssiEnter : -70);
    var ex = Number(st.rssiExit != null ? st.rssiExit : -80);
    /* ★ 3.16.12（用户「删除关于媒体蓝牙在示波器的显示」）：
       媒体抑制阈值 `md`（及示波器上那条紫线、拖动它的手势）已整块删除 ——
       示波器只剩「进入阈值(绿) / 离开阈值(橙)」两条线。 */
    /* ★ 3.15.94：长按拖动阈值时实时预览（拖动值临时盖掉原值，松手落盘）。 */
    if (dragOn) {
      if (dragWhich === 'enter') en = dragVal;
      else if (dragWhich === 'exit') ex = dragVal;
    }
    function thresh(v, color, dash) {
      var yy = scopeY(v, plotH);
      if (yy < 0 || yy > plotH) return;
      ctx.strokeStyle = color; ctx.lineWidth = 1.3;
      if (dash) ctx.setLineDash(dash); else ctx.setLineDash([]);
      ctx.beginPath(); ctx.moveTo(SCOPE_PAD_L, yy); ctx.lineTo(w, yy); ctx.stroke();
      ctx.setLineDash([]);
    }
    /* ★★★ 3.16.44（用户 18:53 截图）：绿线（解锁阈值）**恢复恒画** —— 3.16.22 曾在趋势解锁
       开启时隐藏它，但趋势解锁现在也要过阈值判定（双条件），线藏了用户就没法设定/核对
       解锁阈值。锁车(橙虚线) + 解锁(绿实线) 两条阈值线永远都显示。 */
    thresh(en, 'rgba(63,208,127,.9)', null);
    thresh(ex, 'rgba(255,180,84,.9)', [6, 4]);
    /* ★ 3.16.12：媒体抑制阈值紫线（thresh(md, …)）已删除，这里只剩进入 / 离开两条线。 */
    /* ★ 3.15.104：拖动阈值时在线上方实时显示当前 dBm —— 拖动过程的即时反馈。 */
    if (dragOn) {
      var dyy = scopeY(dragVal, plotH);
      var tyy = (dyy < 14) ? (dyy + 24) : (dyy - 3);
      ctx.font = 'bold 10px system-ui, sans-serif';
      ctx.textAlign = 'right';
      ctx.textBaseline = 'bottom';
      ctx.fillStyle = (dragWhich === 'enter') ? 'rgba(63,208,127,.95)' : 'rgba(255,180,84,.95)';
      ctx.fillText(dragVal + ' dBm', w - 6, tyy);
    }

    // ── 波形：原始采样（淡线，全量不过滤）+ 滤波曲线（亮线，App 实际判定用）──
    if (n >= 2) {
      var xOf = function (t) { return SCOPE_PAD_L + (1 - (t1 - t) / spanMs) * plotW; };
      /* ★ 3.16（用户「波形长出坐标系了」）：scopeBuf 存 10 分钟、默认只显示 2 分钟，
         缩放/平移后视窗外（更早或更新）的点 xOf 会算到绘图区外，画到 Y 轴刻度字上、
         甚至出画布。这里把波形裁剪到绘图区（左 SCOPE_PAD_L → 右 w，上 0 → 下 plotH）。 */
      ctx.save();
      ctx.beginPath();
      ctx.rect(SCOPE_PAD_L, 0, plotW, plotH);
      ctx.clip();
      // 原始采样点（全量，无滤波）
      ctx.strokeStyle = 'rgba(120,170,255,.35)';
      ctx.lineWidth = 1;
      ctx.lineJoin = 'round';
      ctx.beginPath();
      var started = false;
      for (var i = 0; i < n; i++) {
        var p = scopeBuf[i];
        if (p.raw == null || p.raw === 0) { started = false; continue; }  /* 0=失联断点(3.16.0) */
        var px = xOf(p.t), py = scopeY(p.raw, plotH);
        if (!started) { ctx.moveTo(px, py); started = true; }
        else ctx.lineTo(px, py);
      }
      ctx.stroke();
      // 滤波曲线（App 拿去判定靠近/远离的那个值）
      ctx.strokeStyle = 'rgba(59,158,255,.95)';
      ctx.lineWidth = 2;
      ctx.beginPath();
      started = false;
      for (var j = 0; j < n; j++) {
        var q = scopeBuf[j];
        if (q.filt == null || q.filt === 0) { started = false; continue; }  /* 0=失联断点(3.16.0) */
        var fx = xOf(q.t), fy = scopeY(q.filt, plotH);
        if (!started) { ctx.moveTo(fx, fy); started = true; }
        else ctx.lineTo(fx, fy);
      }
      ctx.stroke();
      // ★★★ 3.16.x（用户「波形采样明显不对」）：原始采样**逐点标记**。
      //   根因：原始线是 1px + alpha0.35 的淡线，紧挨着画在它上层的判定曲线（2px + alpha0.95）
      //   在两者数值接近的稳定段会把淡线**整段盖住** ⇒ 看上去「原始采样稀疏/缺失」，
      //   实际每帧都有点（日志实测广播 ~4Hz，raw 与 judged 逐帧都有值）。
      //   补一层小圆点（画在最上层），每个采样点都可见，也便于直接核对真实采样密度。
      ctx.fillStyle = 'rgba(255,205,120,.9)';
      for (var ri = 0; ri < n; ri++) {
        var rp = scopeBuf[ri];
        if (rp.raw == null || rp.raw === 0) continue;
        ctx.beginPath();
        ctx.arc(xOf(rp.t), scopeY(rp.raw, plotH), 1.5, 0, 6.2832);
        ctx.fill();
      }

      /* ★ 3.16.12（用户「删除关于媒体蓝牙在示波器的显示」）：
         媒体蓝牙曲线（紫线）绘制已整块删除。 */
      ctx.restore();
    }

    // ── 触发标注：判定达成（本该发解锁/锁车）的时刻，画竖虚线 + 顶部标签 ──
    //   没开自动控制时也只标注、不发任何指令（发不发由原生 autoAction 开关决定，与本标注解耦）。
    if (scopeTriggers.length) {
      for (var k = 0; k < scopeTriggers.length; k++) {
        var tg = scopeTriggers[k];
        if (!tg || typeof tg.t !== 'number') continue;
        if (tg.t < t0 || tg.t > t1) continue;
        var txx = SCOPE_PAD_L + (1 - (t1 - tg.t) / spanMs) * plotW;
        var isUnlock = tg.action === 'unlock';
        var col = isUnlock ? 'rgba(63,208,127,.95)' : 'rgba(255,148,77,.95)';
        ctx.strokeStyle = col; ctx.lineWidth = 1.4;
        ctx.setLineDash([3, 3]);
        ctx.beginPath(); ctx.moveTo(txx, 4); ctx.lineTo(txx, plotH); ctx.stroke();
        ctx.setLineDash([]);
        var tgLabel = isUnlock ? '解锁' : '锁车';
        ctx.font = '10px system-ui, sans-serif';
        ctx.textAlign = 'center';
        ctx.textBaseline = 'top';
        ctx.fillStyle = col;
        ctx.fillText(tgLabel, txx, 5);
      }
    }

    /* ★★★ 3.20.82：**直连在线、但没有新采样** —— 既不画假数据，也不让曲线看起来"死了"。
       现场：autoConnect 常连后车机不再发可连接广播，连接态 RSSI 也会被偶发拒绝；
       旧界面在这种情况下最后一个点之后就是空白，用户读成「蓝牙坏了」。
       现在的画法（三个信息分开表达，互不冒充）：
         · 最后一个**真实判定点**用空心圈保留（空心 = 不是新读数，别当成实时值）；
         · 从该点向右拉一条虚线到今天（虚线 = 保持推定，不是采样出来的平线）；
         · 顶部标「直连在线 · RSSI 无回」，把原因直接写在图上。
       一个点都没有（进页就是空的）时，只在顶部写状态，不无中生有画线。 */
    if (_drawLive) {
      var holdT = 0, holdV = null;
      for (var hi = 0; hi < n; hi++) {
        var hp = scopeBuf[hi];
        if (!hp || hp.t < t0 || hp.t > t1) continue;
        if (hp.filt == null || hp.filt === 0) continue;   // 0 = 失联断点，不是读数
        if (hp.t >= holdT) { holdT = hp.t; holdV = hp.filt; }
      }
      var stale = (!holdV) || (t1 - holdT >= 3000);
      if (stale) {
        var hx = holdV ? (SCOPE_PAD_L + (1 - (t1 - holdT) / spanMs) * plotW) : SCOPE_PAD_L;
        var hy = holdV ? scopeY(holdV, plotH) : Math.round(plotH * 0.18);
        ctx.save();
        ctx.beginPath();
        ctx.rect(SCOPE_PAD_L, 0, plotW, plotH);
        ctx.clip();
        ctx.strokeStyle = 'rgba(63,208,127,.55)';
        ctx.lineWidth = 1.2;
        ctx.setLineDash([4, 4]);
        ctx.beginPath();
        ctx.moveTo(hx, hy);
        ctx.lineTo(SCOPE_PAD_L + plotW, hy);
        ctx.stroke();
        ctx.setLineDash([]);
        if (holdV != null) {
          ctx.beginPath();
          ctx.arc(hx, hy, 3.2, 0, 6.2832);
          ctx.fillStyle = 'rgba(10,18,28,.9)';
          ctx.fill();
          ctx.strokeStyle = 'rgba(63,208,127,.95)';
          ctx.lineWidth = 1.4;
          ctx.stroke();
        }
        ctx.restore();
        ctx.font = '10px system-ui, sans-serif';
        ctx.textAlign = 'left';
        ctx.textBaseline = 'top';
        ctx.fillStyle = 'rgba(63,208,127,.9)';
        ctx.fillText('直连在线 · RSSI 无回', SCOPE_PAD_L + 4, holdV != null ? Math.max(2, hy - 14) : 14);
      }
    }
  }

  /* ★★★ 3.15.94：示波器采样调整 —— 全部采样参数（扫描 scan.* + 滤波 prox.*），
     标题 + 输入框：不限定值、不带说明。数据由原生 advParams 全量下发（onAdvParams 回推）。 */
  /* ★★★ 3.15.98（用户）：只留「调了真有区别」的参数，分两模块：
     · sig  信号 —— 波形好不好看、判定源断不断流；
     · sens 自动灵敏度 —— 解锁/锁车什么时候触发、会不会误触发。
     其余（扫描自愈、通知刷新、列表有效期、过滤方式、回归窗口等）只对调试有意义，不再显示。 */
  /* ★★★ 3.16.66：曾按蓝牙模式把调参分成「公用 / 广播专属 / 直连专属」三块。
     ★★★ 3.16.70：「改成纯直连模式，不给用户选择权利」。
     ★★★ 3.16.72（用户 2026-10-21「不用区分直连和公用了。直连专属里面那几个自定义设置
     好像也没用了吧。看一下还有什么功能是没有用的？也去掉。」）：
     ⇒ **三块合并成一块**（只剩 common），`adv` / `gatt` 两个分组的条目全部删除：
       · gatt.*（直连采样间隔 / 单次保持连接 / 断开后重连间隔）
         —— 原生 Param 与 Group 一起删，BleDirectSession 改回硬编码 500ms / 300ms；
       · scan.advFallbackMs —— 界面撤掉（原生参数保留：未绑定车机时认车阶段仍看广播）；
       · keepalive.screenScan（息屏保活）—— 原生改为**恒开**，不再给用户关掉的入口。
     界面上现在没有任何"这份设置在哪种模式下生效"的概念。 */

  /* ★★★ 3.20.56（用户 2026-10-29）：「精简所有描述性的文字 显示太繁琐了 太杂乱了
     + <br>是什么鬼东西」。
     两个问题是同一处出来的：
       ① 这些 tip 里写着 `<br>` / `<b>`，而渲染用的是 `esc(d.tip)`（转义后再落 DOM），
          标签根本不生效，屏幕上就原样打出「<br>」——用户看到的那串鬼东西就是它；
       ② 文案本身是"设计说明"体（★★★、括号三层、把实现原理也写进去），
          一屏能堆两百字，参数只有 9 个却要滚三屏。
     ⇒ 定稿规则：**一条参数一句话**，只讲"它管什么 + 调大调小会怎样"，不写原理、不写实现、
       不带任何 HTML 标签。渲染处另加了防呆（见 [render]：标签一律剥掉），
       以后谁再写 `<br>` 也不会漏到屏幕上。 */
  var TUNE_ITEMS = {
    /* ── 唯一的参数区：全部生效 ── */
    common: {
      sig: [
        /* 原生 Param = scan.rssiPollMs（AdvancedConfig），读它的是 BleDirectSession.RSSI_POLL_MS
           和 BleScanService.ROUND_MS_CONN —— 两者必须同频，所以只放这一个旋钮。
           ⚠ 它不是广播扫描：已绑定车机后广播扫描整条停掉，判定源是 readRemoteRssi（HCI）。 */
        { k: 'scan.rssiPollMs', name: '信号采样间隔(ms)', tip: '息屏时多久读一次车机信号，默认 500。调小更准但更耗电，调大更省电、判定更粗。' },
        { k: 'prox.emaAlpha', name: '信号平滑度', tip: '调大更跟手（解锁快），调小更稳（反应慢一点）。' },
        { k: 'prox.outlierDb', name: '抗干扰强度', tip: '多大的跳变算干扰。调小更抗干扰，调大更灵敏。' }
      ],
      sens: [
        { k: 'prox.stepJumpDb', name: '单步跳变门限', tip: '拦住翻手机、旁车干扰这类突跳。调大更宽松，调小更严。' },
        { k: 'prox.curvFilterDb', name: '波形曲率平滑', tip: '抹平曲线毛刺。调小抑制狠（更难达标），调大更跟手。' },
        /* ★★★ 3.21.24（用户 2026-11-04）：「这些锁车和解锁的选项应该放在锁车和上锁的页面里面，
           不应该出现在调节示波器里面」。
           ⇒ 与方向有关的那几项加了 `host`：
             · host:'near' → 渲染到蓝牙页「走近解锁」卡（#nearTuneSens）
             · host:'far'  → 渲染到蓝牙页「离开锁车」卡（#farTuneSens）
           不带 host 的仍留在「波形调整」里（纯滤波/信号，与锁不锁车无关）。
           `ro:true` = **只读**：只显示当前值，不给输入框、不给重置按钮。
           ⚠ 所有 key 一字未动，原生 AdvancedConfig / advSet / 落盘口径完全不变，
             只是"显示在哪一页"变了。 */
        { k: 'prox.curvBaseDb', host: 'near', name: '解锁曲率基准', tip: '走近解锁的门槛，默认 8。调大更严（慢走近可能不开），调小更灵。' },
        { k: 'prox.curvBaseDbLock', host: 'far', name: '锁车曲率基准', tip: '走远锁车的门槛，默认 6。调大要走得更干脆才锁，调小更松。' },
        { k: 'scan.connLostLockMs', host: 'far', name: '没信号多久锁车', tip: '判定源彻底断了多久算走远并锁车，默认 60 秒。' },
        /* ★★★ 3.21.24 修订（用户 2026-11-04）：「那就取消这个显示，既然都不能自定义了，
           那为什么还要显示」⇒ `prox.farConfirmMs`（锁车确认时长）**整项从界面移除**，
           连只读展示也不要。原生参数原样保留（默认 5000ms），判定链路一字未动 ——
           它同时还是蓝牙链路的预热窗口，见 BleScanService「远离确认窗」那段。 */
        { k: 'scan.autoActionCooldownMs', host: 'far', name: '两次动作间隔', tip: '两次自动动作的最小间隔，防信号抖动连发指令。' },
        { k: 'scan.lockCooldownMs', host: 'far', name: '两次锁车间隔', tip: '两次自动锁车的最小间隔，防重复补刀。0 = 不限制。' }
        /* ★★★ 3.20.95（用户 2026-11-04）：「这三个只应该放出来一个 就是云端解锁兜底，
           做成开关的形式，应该放到自动靠近解锁下面」。
           ⇒ ble.unlockCloudFallback 已从这里删除，改成蓝牙页「走近自动解锁」下的开关 #swUnlockCloudFb。
           ⇒ ble.liveWatchdog / ble.recoveryVerbose 也不再出现在界面上：它们是自愈内部阈值，
             默认就开着，放出来只会让人误关出问题。三个参数在 AdvancedConfig 里原样保留，
             dump() / advSet / 诊断包照旧可读可写。 */
        /* ★ 用户 2026-10-26：「锁车复核时间 放在联动选择的那个下面」——
           `auto.recheckLockMs` 已从本区移除，挪到蓝牙页「锁车动作」卡的
           「锁车复核（毫秒）」输入框（#inLockRecheck）。原生 Param 与落盘 key 一字未动，
           只是换了显示位置：它属于锁车联动，不属于波形敏感度。 */
      ]
    },
  };

  /* ★★★ 3.16.72（用户 2026-10-21「不用区分直连和公用了」）：
     采样调整**不再分「公用 / 广播专属 / 直连专属」三块** —— 只剩一个「始终生效」区。
     原来的 applyTuneMode() / _bleAlwaysConn 整段删除（它按模式切两块显隐，现在没有模式了）；
     `gatt.*`（直连采样间隔 / 单次保持连接 / 断开后重连间隔）三项也一并从界面撤掉：
     它们在原生侧已改回硬编码常量（500 / — / 300ms），留着就是"改了不生效"的假开关。
     `scan.advFallbackMs`（广播样本新鲜期）仍保留在原生参数表里 —— 未绑定车机时
     认车阶段还看广播，它仍有意义；只是不再占用户面板的位置。 */

  /* ★ 3.20.9：原生参数摊平表（key → item，含 min/max），供输入框**写入前**自己夹一次。
     为什么要在前端夹：后端 AdvancedConfig.set 会按 min/max 夹取，但前端原来只把原值
     丢过去、不回写输入框 ⇒ 用户填 1500 时实际存 1000、界面还显示 1500，会以为生效了。 */
  var _tuneFlat = {};
  /* ★ 3.20.62：最近一次 advParams 的原始 JSON。
     advParams() 是 void、只走 onAdvParams 回推，**没有返回值** ——
     想读某个不在 TUNE_ITEMS 白名单里的参数（如 pocket.enable）只能从这里取。 */
  var _advDumpLast = null;

  function scopeRenderParams(raw) {
    var bCS = $('tuneCommonSig'), bCN = $('tuneCommonSens');
    if (!bCS || !bCN) return;
    var r = json(raw, {}) || {};
    if (r.error || !r.groups) return;
    var aeKey = null;
    var ae = document.activeElement;
    if (ae && ae.closest) { var _row = ae.closest('.tune-row'); if (_row) aeKey = _row.getAttribute('data-key'); }
    /* 原生全量参数摊平：key → item（只挑白名单里要显示的） */
    var flat = {};
    r.groups.forEach(function (g) {
      (g.items || []).forEach(function (it) { if (it && it.key) flat[it.key] = it; });
    });
    _tuneFlat = flat;
    /* ★★★ 3.20.71：曲率开关（prox.curvEnable，默认关）。
       关 ⇒ 判定只看上穿/下穿阈值，下面三行曲率输入**整行不渲染**（用户：「关闭的状态不显示
       曲率的设置输入，打开的时候才显示」）。开关本体的状态从这里回显，保证进页/原生回推后一致。 */
    var _curvIt = flat['prox.curvEnable'];
    var _curvOn = _curvIt ? (String(_curvIt.value) === '1' || String(_curvIt.value).toLowerCase() === 'true') : false;
    var _swCurv = $('swCurvEnable');
    if (_swCurv) _swCurv.classList.toggle('on', _curvOn);
    function esc(s) { return String(s == null ? '' : s).replace(/&/g, '&amp;').replace(/"/g, '&quot;').replace(/</g, '&lt;'); }
    function render(list, box) {
      if (!box) return;
      var h = '';
      list.forEach(function (d) {
        /* ★ 3.20.71：曲率关 ⇒ 曲率相关项（波形曲率平滑 / 解锁曲率基准 / 锁车曲率基准）不渲染。 */
        if (!_curvOn && String(d.k).indexOf('prox.curv') === 0) return;
        var it = flat[d.k];
        if (!it) return;
        /* ★★★ 3.21.24：只读项渲染（d.ro）—— 只显示当前值，不给输入框、不给重置。
           ⚠ 当前**没有任何参数使用**（「锁车确认时长」已按要求整项隐藏），
             这段保留是为了以后有"该显示但不该改"的项时直接挂 ro:true 即可。 */
        if (d.ro) {
          /* 毫秒值在界面上换算成"秒"，比裸 5000 好读。 */
          var vTxt = esc(it.value);
          var ms = parseFloat(it.value);
          if (!isNaN(ms)) {
            var sec = ms / 1000;
            vTxt = (sec === Math.floor(sec) ? String(sec) : sec.toFixed(1)) + ' 秒';
          }
          h += '<div class="tune-row tune-row-ro" data-key="' + esc(it.key) + '">' +
               '<div class="tune-line"><span class="tune-k">' + esc(d.name || it.label) + '</span>' +
               '<span class="tune-ro">' + vTxt + '</span>' +
               '<span class="qmark">?</span>' +
               '</div>' +
               '<div class="tune-tip qmarkable">' + esc(String(d.tip || '').replace(/<[^>]*>/g, ' ')) + '</div></div>';
          return;
        }
        h += '<div class="tune-row" data-key="' + esc(it.key) + '">' +
             '<div class="tune-line"><span class="tune-k">' + esc(d.name || it.label) + '</span>' +
             '<input class="tune-input" type="text" inputmode="decimal" value="' + esc(it.value) + '"' +
             ' placeholder="' + (it.def !== '' && it.def != null ? ('默认 ' + esc(it.def)) : '留空=默认') + '"' +
             ' autocomplete="off">' +
             /* ★ 3.20.60：**这些参数行是 innerHTML 重建的**，所以重置按钮必须写进模板里，
                不能像静态那几个框一样用 initResetBtns 一次性插（一刷新就被冲掉，
                用户 23:00 截图里「单步跳变门限/波形曲率平滑…」全都没有按钮，就是栽在这）。
                默认值不写进 DOM：点击时回查 _tuneFlat[key].def，永远跟原生 dump 的 def 一致。 */
             '<button class="rst tune-rst" type="button" data-tune-rst="' + esc(it.key) + '">重置</button>' +
             /* ★ 3.20.98：说明角标 —— tip 默认收起，点行尾「?」展开（与全 App 角标同一套 CSS）。
                点击处理走全局 .qmark 委托（见 applyQmarks 上方），这里只负责生成。 */
             '<span class="qmark">?</span>' +
             '</div>' +
             /* ★ 3.20.56：tip 里若残留 `<br>` / `<b>` 这类标签，esc() 会把它们**原样显示**在
                屏幕上（用户「<br>是什么鬼东西」就是它）。这里先剥标签再转义 —— 文案已经改成一
                句话、不再需要换行，所以剥掉不影响任何排版，纯粹是防线。
                ★ 3.20.98：qmarkable = 默认 display:none，点 ? 加 .qopen 才显示。 */
             '<div class="tune-tip qmarkable">' + esc(String(d.tip || '').replace(/<[^>]*>/g, ' ')) + '</div></div>';
      });
      /* ★ 3.16.66：空列表也要落（清掉「读取中…」），否则某组删空后会一直挂着占位 */
      box.innerHTML = h || '<div class="empty">暂无可调项</div>';
      /* ★ 3.21.24：near/far 这两个小节的整段是"按方向搬过来的参数" ——
         曲率关闭时可能一项都不剩，那就连标题一起收起来，不留一个空壳和"暂无可调项"。 */
      var sec = box.parentElement;
      if (sec && sec.classList && sec.classList.contains('tune-sec') && sec.id !== 'tuneSecCommon') {
        sec.style.display = h ? '' : 'none';
      }
    }
    /* ★★★ 3.21.24：按 host 分派渲染目标。
       无 host = 留在「波形调整」；near/far = 蓝牙页对应的锁车/解锁卡。 */
    function pick(host) {
      return TUNE_ITEMS.common.sens.filter(function (d) { return String(d.host || '') === host; });
    }
    render(TUNE_ITEMS.common.sig, bCS);
    render(pick(''), bCN);
    render(pick('near'), $('nearTuneSens'));
    render(pick('far'), $('farTuneSens'));
    if (aeKey) {
      var keep = document.querySelector('.tune-row[data-key="' + aeKey + '"] .tune-input');
      if (keep) keep.focus();
    }
  }

  /* ★★★ 3.20.71（用户 2026-10-30）：「曲率设置默认关，在关闭的状态不显示曲率的设置输入。
     打开的时候才显示。不判断曲率，直接判断上穿或者下穿。」
     · 关（默认）⇒ 判定只认上穿/下穿两条阈值线，曲率三项输入整行消失；
     · 开 ⇒ 露出三项，判定额外要求方向为正（走近 d2 ≥ 0 / 走远 d2 ≤ 0）。
     切换后先改本地缓存再重画（不等原生回推，避免点了没反应的观感），原生回推会再校一次。 */
  (function initCurvSwitch() {
    var sw = $('swCurvEnable');
    if (!sw) return;
    sw.addEventListener('click', function () {
      var on = !sw.classList.contains('on');
      sw.classList.toggle('on', on);
      haptic(on ? 'light' : 'medium');
      try { call('advSet', 'prox.curvEnable', on ? '1' : '0'); } catch (e) {}
      try {
        var obj = json(_advDumpLast, {}) || {};
        (obj.groups || []).forEach(function (g) {
          (g.items || []).forEach(function (it) {
            if (it && it.key === 'prox.curvEnable') it.value = on ? '1' : '0';
          });
        });
        _advDumpLast = JSON.stringify(obj);
        scopeRenderParams(_advDumpLast);
      } catch (e2) {}
      toast(on ? '曲率判定已开启（只看方向正负）' : '曲率判定已关闭（只看上穿 / 下穿）', 'ok');
    });
  })();

  /* 输入框 change → 原生 advSet（改完即生效）。事件委托，一次绑定。
     ★★★ 3.21.24：委托目标从 `#scopeTuneBody` 改成 `document` ——
     参数行现在会渲染到蓝牙页的「走近解锁 / 离开锁车」两张卡里（#nearTuneSens / #farTuneSens），
     它们不在 scopeTuneBody 之内，绑在旧容器上会"看着能填、改完不生效"。
     安全性：两个 handler 都先要求 `closest('.tune-row')` 或 `[data-tune-rst]`，
     页面其它 .tune-input（锁车复核 / 步骤间隔 / 口袋补偿…）都在 .tune-row 之外，不会被误吃。 */
  (function initTuneBody() {
    var box = document;
    if (!box) return;
    box.addEventListener('change', function (e) {
      var tgt = e.target;
      if (!tgt || !tgt.classList || !tgt.classList.contains('tune-input')) return;
      var row = tgt.closest('.tune-row'); if (!row) return;
      var v = (tgt.value || '').trim();
      var it = _tuneFlat[row.getAttribute('data-key')];
      /* ★ 客户需求（2026-10-29「自定义输入项要有默认值」）：
         清空这一格 = 想要"恢复默认"，而原来 `return` 只是**不提交** ——
         界面空着、库里还是旧值，用户下次进来又被填回去，看着像"改不掉"。
         原生 dump() 每个参数都带 def（AdvancedConfig 里的原始硬编码值），
         所以这里直接把 def 写回输入框并提交，才是真的恢复默认。 */
      if (v === '') {
        if (it && it.def !== '' && it.def != null) {
          v = String(it.def);
          tgt.value = v;
          try { call('advSet', row.getAttribute('data-key'), v); } catch (e3) {}
          haptic('light');
          toast('已恢复默认：' + v, 'ok');
        }
        return;
      }
      /* ★ 3.20.9：按原生 min/max 先夹一次并**回写输入框** ——
         后端本来就会夹，但界面不回显 ⇒ 用户填 1500 看到的是 1500、实际存 1000。
         现在夹了就当场改显示 + 提示实际值，杜口"看着生效其实没生效"。 */
      var clamped = false;
      if (it && it.min !== '' && it.max !== '') {
        var n = parseFloat(v);
        var lo = parseFloat(it.min), hi = parseFloat(it.max);
        if (!isNaN(n)) {
          if (!isNaN(lo) && n < lo) { n = lo; clamped = true; }
          if (!isNaN(hi) && n > hi) { n = hi; clamped = true; }
          if (clamped) { v = String(n); tgt.value = v; }
        }
      }
      try { call('advSet', row.getAttribute('data-key'), v); } catch (e2) {}
      toast(clamped ? ('已保存（限 ' + v + '）') : '已保存', 'ok');
    });

    /* ★ 3.20.60：参数行的「重置」。默认值取原生 dump 的 `def`（_tuneFlat 每次 scopeRenderParams
       都重灌，永远是最新真值），写回输入框 + 立即 advSet —— 与「清空编辑框」走同一条恢复默认的路，
       不另造一套口径。原生没给 def 的项就如实说"没有默认值"，不猜一个数填进去。 */
    box.addEventListener('click', function (e) {
      var t = e.target;
      var b = (t && t.closest) ? t.closest('[data-tune-rst]') : null;
      if (!b) return;
      e.preventDefault();
      var k = b.getAttribute('data-tune-rst');
      var row = b.closest('.tune-row');
      var inp = row ? row.querySelector('.tune-input') : null;
      if (!inp) return;
      var it = _tuneFlat[k];
      var def = (it && it.def !== '' && it.def != null) ? String(it.def) : '';
      if (def === '') { toast('这项原生没有默认值', 'warn'); return; }
      inp.value = def;
      try { call('advSet', k, def); } catch (e2) {}
      try { haptic('light'); } catch (_) {}
      toast('已重置为默认值 ' + def, 'ok');
    });
  })();

  /* ★★★ 3.15.104（用户「拖动连贯性很差 会断触」）：示波器手势重写。
     · 阈值拖动：长按 450ms 抓线 → 竖向实时预览 → 松手落盘。
       **断触根因**：旧代码在 450ms 后才 setPointerCapture —— 这段空窗里浏览器可能已经
       把手势判给页面滚动并发 pointercancel，此后 move 事件不再回来。现在改为
       **pointerdown 当场 capture**，并加 lostpointercapture 兜底收尾。
     · 平移：单指横向拖动（|dx|>12 且 |dx|>|dy|）→ 视窗左右移动。
     · 缩放：双指捏合 → 以两指中点对应时刻为锚，15 秒 ~ 10 分钟。
     · 双击：还原 2 分钟视图并恢复跟随最新。
     竖向单指滑动不拦截 → 页面照常滚动（touch-action:pan-y）。 */
  var dragOn = false, dragWhich = '', dragVal = -70, dragMoved = false;
  var dragHoldTimer = null, dragDownX = 0, dragDownY = 0;

  function scopeYtoDb(y, plotH) {
    var v = SCOPE_TOP + (y / plotH) * (SCOPE_BOT - SCOPE_TOP);
    return Math.round(Math.max(SCOPE_BOT, Math.min(SCOPE_TOP, v)));
  }

  (function initScopeGesture() {
    var cv = $('scopeCanvas');
    if (!cv) return;
    var pointers = {};        // pointerId → {x,y}
    var nPtr = 0;
    var pinching = false, pinchStartDist = 1, pinchStartSpan = 0, pinchAnchorT = 0;
    var panning = false, panStartX = 0, panStartEnd = 0;
    var lastTapAt = 0, lastTapX = 0, lastTapY = 0;

    function plotW() { return (cv.clientWidth || 300) - SCOPE_PAD_L; }
    function plotH() { return (cv.clientHeight || 174) - SCOPE_PAD_B; }
    function yOf(v) { var h = plotH(); return h * (v - SCOPE_TOP) / (SCOPE_BOT - SCOPE_TOP); }
    function nowEnd() { var n = scopeBuf.length; return n ? scopeBuf[n - 1].t : Date.now(); }
    function curEnd() { return (scopeViewEnd > 0) ? scopeViewEnd : nowEnd(); }
    function ptrList() { var a = []; for (var k in pointers) a.push(pointers[k]); return a; }
    function clampSpan(v) { return Math.max(SCOPE_VIEW_MIN_MS, Math.min(SCOPE_WINDOW_MS, v)); }
    /* 右边界夹在「数据范围内」；拖到贴近最新 → 恢复跟随（scopeViewEnd = 0）。 */
    function clampEnd(t1) {
      var n = scopeBuf.length;
      var lastT = n ? scopeBuf[n - 1].t : Date.now();
      var firstT = n ? scopeBuf[0].t : (lastT - SCOPE_WINDOW_MS);
      if (t1 >= lastT - 500) { scopeViewEnd = 0; return; }
      var minEnd = Math.min(firstT + clampSpan(scopeViewSpan), lastT);
      scopeViewEnd = Math.max(minEnd, Math.min(lastT, t1));
    }
    function redraw() { if (lastBleSt) scopeDraw(lastBleSt); }
    function clearHold() { if (dragHoldTimer) { clearTimeout(dragHoldTimer); dragHoldTimer = null; } }
    function endDrag() {
      if (!dragOn) return;
      dragOn = false;
      if (dragMoved) {
        var _fn = (dragWhich === 'enter') ? 'setRssiEnter' : 'setRssiExit';
        try { call(_fn, String(dragVal)); } catch (e2) {}
        var _nm = (dragWhich === 'enter') ? '进入阈值' : '离开阈值';
        toast(_nm + ' = ' + dragVal + ' dBm', 'ok');
        try { haptic('light'); } catch (e2) {}
      }
      dragWhich = '';
    }
    function dropPointer(e) {
      if (pointers[e.pointerId]) { delete pointers[e.pointerId]; nPtr = Math.max(0, nPtr - 1); }
    }
    function releaseAll(e) {
      dropPointer(e);
      clearHold();
      if (dragOn) endDrag();
      pinching = false;
      panning = false;
      redraw();
    }

    cv.addEventListener('pointerdown', function (e) {
      pointers[e.pointerId] = { x: e.clientX, y: e.clientY };
      nPtr++;
      try { cv.setPointerCapture(e.pointerId); } catch (e2) {}   // ★ 当场捕获：断触根因修复
      if (nPtr >= 2) {
        /* 双指 → 缩放；取消长按与阈值拖动 */
        clearHold();
        if (dragOn) endDrag();
        panning = false;
        var ps = ptrList();
        var ddx = ps[0].x - ps[1].x, ddy = ps[0].y - ps[1].y;
        pinchStartDist = Math.max(1, Math.sqrt(ddx * ddx + ddy * ddy));
        pinchStartSpan = clampSpan(scopeViewSpan);
        var rect = cv.getBoundingClientRect();
        var midX = (ps[0].x + ps[1].x) / 2;
        var frac = Math.max(0, Math.min(1, (midX - rect.left - SCOPE_PAD_L) / Math.max(1, plotW())));
        pinchAnchorT = curEnd() - (1 - frac) * pinchStartSpan;   // 锚点 = 手指中点下的那一刻
        pinching = true;
        return;
      }
      if (nPtr !== 1 || dragOn) return;
      /* 双击 → 还原 2 分钟视图 */
      var tnow = Date.now();
      if (tnow - lastTapAt < 300 &&
          Math.abs(e.clientX - lastTapX) < 40 && Math.abs(e.clientY - lastTapY) < 40) {
        lastTapAt = 0;
        scopeViewSpan = SCOPE_VIEW_DEFAULT_MS;
        scopeViewEnd = 0;
        try { haptic('light'); } catch (e2) {}
        toast('波形视图已还原（2 分钟）');
        redraw();
        return;
      }
      lastTapAt = tnow; lastTapX = e.clientX; lastTapY = e.clientY;
      /* 长按 450ms → 抓最近的阈值线（超过 30px 不抓，避免波形中间误触） */
      var st = lastBleSt || {};
      var en = Number(st.rssiEnter != null ? st.rssiEnter : -70);
      var ex = Number(st.rssiExit != null ? st.rssiExit : -80);
      var rect2 = cv.getBoundingClientRect();
      var y = e.clientY - rect2.top;
      var dEn = Math.abs(y - yOf(en)), dEx = Math.abs(y - yOf(ex));
      /* ★ 3.16.12：媒体阈值紫线已删除 ⇒ 只剩 进入 / 离开 两条线参与抓取。
         ★★★ 3.16.44：趋势解锁也显示绿线（阈值双条件）⇒ 两条线都能抓，抓最近的那条。 */
      var which, near;
      which = 'enter'; near = dEn;
      if (dEx < near) { which = 'exit'; near = dEx; }
      var startVal = (which === 'enter') ? en : ex;
      dragDownX = e.clientX; dragDownY = e.clientY;
      dragHoldTimer = setTimeout(function () {
        dragHoldTimer = null;
        if (nPtr !== 1) return;              // 期间来了第二指 / 手指已抬 → 不激活
        if (near > 30) {
          toast('请长按绿色（进入）/ 橙色（离开）阈值线拖动');
          return;
        }
        dragOn = true; dragWhich = which; dragVal = startVal; dragMoved = false;
        try { haptic('medium'); } catch (e2) {}
        toast(which === 'enter' ? '拖动设定：进入阈值' : '拖动设定：离开阈值');
      }, 450);
    });

    cv.addEventListener('pointermove', function (e) {
      if (pointers[e.pointerId]) { pointers[e.pointerId].x = e.clientX; pointers[e.pointerId].y = e.clientY; }
      /* ① 双指捏合缩放 */
      if (pinching && nPtr >= 2) {
        var ps = ptrList();
        var ddx = ps[0].x - ps[1].x, ddy = ps[0].y - ps[1].y;
        var dist = Math.max(1, Math.sqrt(ddx * ddx + ddy * ddy));
        scopeViewSpan = clampSpan(pinchStartSpan * (pinchStartDist / dist));
        var rect = cv.getBoundingClientRect();
        var midX = (ps[0].x + ps[1].x) / 2;
        var frac = Math.max(0, Math.min(1, (midX - rect.left - SCOPE_PAD_L) / Math.max(1, plotW())));
        clampEnd(pinchAnchorT + (1 - frac) * scopeViewSpan);
        e.preventDefault();
        redraw();
        return;
      }
      /* ② 阈值拖动（capture 已在 down 时建立，越界也不丢事件） */
      if (dragOn) {
        var rect2 = cv.getBoundingClientRect();
        dragVal = scopeYtoDb(e.clientY - rect2.top, plotH());
        dragMoved = true;
        e.preventDefault();
        redraw();
        return;
      }
      if (nPtr !== 1) return;
      /* ③ 长按未激活：越过容差 → 取消长按；横向为主 → 转平移 */
      if (dragHoldTimer) {
        var mx = e.clientX - dragDownX, my = e.clientY - dragDownY;
        if (Math.abs(mx) > 14 || Math.abs(my) > 26) {
          clearHold();
          if (Math.abs(mx) > 12 && Math.abs(mx) > Math.abs(my)) {
            panning = true; panStartX = e.clientX; panStartEnd = curEnd();
          }
        }
      }
      /* ④ 单指平移 */
      if (panning) {
        var f = (panStartX - e.clientX) / Math.max(1, plotW());
        clampEnd(panStartEnd + f * clampSpan(scopeViewSpan));
        e.preventDefault();
        redraw();
      }
    });

    cv.addEventListener('pointerup', function (e) {
      if (dragOn) { endDrag(); clearHold(); dropPointer(e); pinching = false; panning = false; redraw(); return; }
      dropPointer(e);
      clearHold();
      if (nPtr < 2) pinching = false;
      if (nPtr === 0) panning = false;
    });
    cv.addEventListener('pointercancel', releaseAll);
    cv.addEventListener('lostpointercapture', releaseAll);
    /* 拖动/缩放/平移期间拦掉页面滚动与浏览器手势接管（非 passive 才有 preventDefault 权） */
    cv.addEventListener('touchmove', function (e) {
      if (dragOn || pinching || panning) e.preventDefault();
    }, { passive: false });
  })();

  /* 原生 → JS 回调：全量参数（进页拉取 / 每次改动后回推）→ 采样调整卡渲染。 */
  if (window.Q) window.Q.onAdvParams = function (s) {
    _advDumpLast = s;
    scopeRenderParams(s);
    try { if (window.__pocketRepaint) window.__pocketRepaint(); } catch (e) {}
    /* ★ 3.20.63：门槛也可能是在「高级设置」里改的 —— 那里改完同样要把蓝牙页那行
       实时结论重画一次，否则两处显示会对不上（一处新门槛、一处旧结论）。 */
    try { if (window.__bgWifiRepaint) window.__bgWifiRepaint(); } catch (e) {}
  };

  (function initScope() {
    // ★★★ 3.15.94（用户）：示波器常驻蓝牙页首卡（原弹层 + 入口按钮已撤）。
    //   进蓝牙页：拉原生历史波形 → 启动自驱渲染循环；离开蓝牙页：停循环、波形落盘。
    //   恒扫（WakeLock）只由「息屏取样本」开关决定 —— 看示波器时人在亮屏，不需要息屏采样。
    try { diagKeep = (localStorage.getItem('scope.diagKeep') === '1'); } catch (e) {}
    function syncDiag() {
      try { call('scopeKeepAwake', diagKeep ? '1' : '0'); } catch (e) {}
    }
    // ★ 示波器自驱渲染循环 —— 不依赖 onBleState 推送，推送断了波形也不冻结。
    //   ★★★ 3.20.17：渲染照旧 200ms 一帧（顺带刷新状态行）；数据不再来自 st.rssi，
    //   而是每 ≥500ms 从原生增量拉（scopePullNative 内部节流），延迟几百 ms，感知不到。
    var scopeTimer = null;
    function startScopeLoop() {
      stopScopeLoop();
      scopeTimer = setInterval(function () {
        // ★★★ 3.21.33：**页面不可见时彻底不跑。**
        //   这个循环每 200ms 打两次同步桥（`scopePullNative` + `call('bleState')`），
        //   等于每秒 10 次 IPC，全部阻塞 JS 线程。切到后台/锁屏后它照跑 —— 纯浪费，
        //   而且回来时积压的回调会瞬间挤在一块，反而更卡。
        if (document.hidden) return;
        try { scopePullNative(); } catch (eP) { warn('scopePullNative-loop', eP); }
        try { renderScope(json(call('bleState'), {}) || {}); } catch (e) {}
      }, 200);
    }
    function stopScopeLoop() {
      if (scopeTimer) { clearInterval(scopeTimer); scopeTimer = null; }
    }
    scopePageEnter = function () {
      var _st0 = lastBleSt || json(call('bleState'), {}) || {};
      /* ★ 3.15.113：蓝牙没连着 ⇒ 不读历史波形 —— 当时怕「旧点被 renderScope 清掉闪一下」。
         ★★★ 3.16.44（用户：「波形会被刷新 不记忆」）：**断开也读历史**。
         波形是「过去 10 分钟发生了什么」，跟此刻连没连无关；而且断开已经不再清缓冲
         （renderScope 3.16.44 改为只补断点），旧点读进来不会被清，「闪一下」的前提消失。
         断开段由断点机制断线，历史完整可见 —— 排查「断档后误解锁」正需要看断开前后的波形。 */
      var _hist = null;
      try { _hist = scopeLoadNative(); } catch (eHist) { warn('scopeLoadNative', eHist); }
      if (!_hist || !_hist.buf || !_hist.buf.length) {
        try { _hist = { buf: (scopeLoad() || []), triggers: [] }; } catch (eLs) { _hist = { buf: [], triggers: [] }; }
      }
      scopeBuf = (_hist && _hist.buf && _hist.buf.length) ? _hist.buf : [];
      scopeTriggers = (_hist && _hist.triggers) || [];
      // ★ 3.20.17：游标对齐到缓冲最后一个原生点 —— 之后 scopePullNative 只拉增量。
      scopePullCursor = scopeBuf.length ? scopeBuf[scopeBuf.length - 1].t : 0;
      scopeLastPullAt = 0;   // 进页立刻拉一次
      // ★ 3.16.12（用户「删除关于媒体蓝牙在示波器的显示」）：
      //   媒体曲线缓冲恢复（scopeMediaBuf = …）已删除 —— 不再有媒体那条线，历史里也没有 media 段。
      /* ★ 3.16.5：renderScope 单独兜一层 —— 它是页面钩子里最先跑的一步，
         它抛异常会把后面 advParams / startScopeLoop 一起带走（历史事故见上）。 */
      try { renderScope(_st0); } catch (e0) { warn('scopePageEnter', e0); }
      try { call('advParams'); } catch (e) {}   // ★ 3.15.94：采样调整卡参数回显
      startScopeLoop();
    };
    scopePageLeave = function () {
      stopScopeLoop();
      scopeSave();       // ★ 离页把最后一段波形落盘
    };

    // 息屏取样本：开 = 持 WakeLock + 恒扫（即使不在蓝牙页、屏幕熄灭，也持续采 RSSI）
    var dk = $('swDiagKeep');
    if (dk) dk.addEventListener('click', function () {
      diagKeep = !diagKeep;
      try { localStorage.setItem('scope.diagKeep', diagKeep ? '1' : '0'); } catch (e) {}
      this.classList.toggle('on', diagKeep);
      haptic(diagKeep ? 'light' : 'medium');
      syncDiag();
      toast(diagKeep ? '息屏取样已开启：息屏也持续采样' : '息屏取样已关闭', 'ok');
    });
    // 开机对齐一次恒扫状态（原生 diagMode 自带持久化，这里同步开关语义）
    syncDiag();
  })();

  /* ══ ★★★ 3.20.64：桌面图标（三套内置，点一下换）════════════════════
     用户 2026-10-30：「更换图标为白色这个，然后把其他两个内置，在设置里面可以更换」。
     Android 桌面图标运行时改不了 —— 原生用 3 个 activity-alias + 组件开关实现，
     切换后旧图标会消失、新图标出现，这是系统行为。缩略图由原生转 base64 发过来。 */
  function iconRender(d) {
    var box = $('iconGrid');
    if (!box) return;
    var o = (typeof d === 'string') ? (json(d, {}) || {}) : (d || {});
    var list = o.list || [];
    box.innerHTML = '';
    for (var i = 0; i < list.length; i++) {
      var it = list[i];
      var el = document.createElement('div');
      el.className = 'icoitem' + (it.cur ? ' on' : '');
      el.setAttribute('data-id', it.id);
      var im;
      /* ★★★ 3.20.65：图片没来 / 解码失败时**不许留裂图**。
         3.20.64 拿 mipmap 当缩略图源，在 API 26+ 上被解析成 adaptive-icon XML，
         decodeResource 返回 null ⇒ 三张全是裂图（用户截图）。
         资源已换成 drawable/thumb_*；这里再兜一层：失败就换成色块 + 名字首字。 */
      if (it.img) {
        im = document.createElement('img');
        im.alt = '';
        im.onerror = function () {
          var d = document.createElement('div');
          d.className = 'icoph';
          d.textContent = (it.name || it.id || '?').charAt(0);
          if (im.parentNode) im.parentNode.replaceChild(d, im);
        };
        im.src = it.img;
      } else {
        im = document.createElement('div');
        im.className = 'icoph';
        im.textContent = (it.name || it.id || '?').charAt(0);
      }
      var b = document.createElement('b');
      b.textContent = it.name || it.id;
      var sm = document.createElement('small');
      sm.textContent = it.desc || '';
      el.appendChild(im); el.appendChild(b); el.appendChild(sm);
      box.appendChild(el);
    }
    var cur = null;
    for (var j = 0; j < list.length; j++) if (list[j].cur) cur = list[j];
    if ($('tagIcon')) $('tagIcon').textContent = cur ? cur.name : '未设置';
  }

  function iconInit() {
    if (!$('iconGrid')) return;
    try { iconRender(call('iconList')); } catch (e) {}
  }

  (function () {
    var g = $('iconGrid');
    if (!g) return;
    g.addEventListener('click', function (e) {
      var el = e.target && e.target.closest ? e.target.closest('.icoitem') : null;
      if (!el) return;
      var id = el.getAttribute('data-id');
      if (!id) return;
      haptic('light');
      /* ★ 3.20.67（用户「让用户能自定义图片」）：第四项是相册选图，走的不是换别名，
         而是"选图 → 存成自定义图 → 钉一张带这张图的桌面快捷方式"。 */
      if (id === 'custom') {
        var rp = json(call('iconPick'), {}) || {};
        if (rp.data) iconRender(rp.data); else iconInit();
        toast(rp.msg || (rp.ok ? '已换图' : '选图失败'), rp.ok ? 'ok' : 'warn');
        return;
      }
      if (el.classList.contains('on')) return;
      var r = json(call('iconSet', id), {}) || {};
      if (r.data) iconRender(r.data); else iconInit();
      toast(r.msg || (r.ok ? '已切换' : '切换失败'), r.ok ? 'ok' : 'warn');
    });
    setTimeout(iconInit, 1200);
  })();

  /* ★ 3.20.66：桌面没看到图标时的唯一自救入口 —— 系统会弹一次"添加到主屏幕"。 */
  (function () {
    var b = $('btnIconPin');
    if (!b) return;
    b.addEventListener('click', function () {
      haptic('light');
      var r = json(call('iconPin'), {}) || {};
      toast(r.msg || (r.ok ? '已请求添加' : '请求失败'), r.ok ? 'ok' : 'warn');
    });
  })();

  /* ★★★ 3.21.03（用户 2026-11-04「界面没有刷新也点不了」）：
     JS 侧心跳看门狗。
     原生那边的主线程看门狗只能抓 Android 主线程的阻塞；而 WebView 的脚本跑在独立的
     渲染线程上，它一旦被长任务卡住，画面不刷新、点击没反应，原生主线程却一切正常 ——
     这种情况必须由 JS 自己报。
     做法：每秒一次，算出「这次回调比预期晚了多少」。页面在后台时浏览器会节流定时器，
     那不是卡顿，直接跳过（document.hidden）。真正的卡顿恢复后第一拍就会算出很大的延迟，
     于是落一条日志，导出诊断时能看到当时停在哪个页面。 */
  (function jsMainWatchdog() {
    var TICK = 1000, LAG = 2500, COOL = 15000;
    /* ★★★ 3.21.24：**这条看门狗原来会误报**（日志里「脚本阻塞约 2690088ms」「425215ms」
       全是假的，不是真卡顿）：
       页面切到后台时，浏览器把 setInterval 节流到 1 分钟甚至直接挂起；切回前台那一拍，
       `Date.now() - last` 就是"后台待了多久"，而不是"脚本卡了多久"。
       下面的 `document.hidden` 只挡住了"检查时仍在后台"的情况，挡不住"刚切回来"。
       ⇒ 两处修：
         ① 监听 visibilitychange：每次变回可见就重置基准时间戳，头一拍永远不算异常；
         ② 上限 120 秒：超过这个量级只可能是页面被系统冻结过，不是脚本卡死，不上报。 */
    var MAX_LAG = 120000;
    var last = Date.now(), lastRep = 0;
    function resetBase() { last = Date.now(); }
    document.addEventListener('visibilitychange', function () {
      if (!document.hidden) { resetBase(); lastRep = 0; }
    });
    window.addEventListener('pageshow', resetBase);
    window.addEventListener('focus', resetBase);
    setInterval(function () {
      var now = Date.now();
      var lag = now - last - TICK;
      last = now;
      if (document.hidden) return;                 // 后台节流，不算卡顿
      if (lag < LAG) return;
      if (lag > MAX_LAG) return;                   // 页面被冻结过，不是脚本卡死
      if (now - lastRep < COOL) return;
      lastRep = now;
      var pg = '';
      try {
        var a = document.querySelector('.page.active');
        pg = a ? (a.id || '') : '';
      } catch (e) {}
      try {
        call('jsLog', '[卡顿·界面] 脚本阻塞约 ' + Math.round(lag) + 'ms（' + pg + '）');
      } catch (e2) {}
    }, TICK);
  })();

  /* ─────────── BLE5 多发射器：环境源表（3.21.27） ───────────
     只在蓝牙页可见时刷新，3 秒一次 —— 只是展示，不参与任何判定。
     「同车」= 与主源信号同步变化、已被判为同一台车的第二个发射器。 */
  (function initBle5Src() {
    function paint() {
      var r = json(call('ble5Src'), null);
      if (!r) return;
      if (!r.enabled) { setKV('ble5SrcV', '已关闭', ''); return; }
      var n = Number(r.n || 0), m = Number(r.same || 0);
      var txt, cls;
      if (n <= 0 && Number(r.scan || 0) === 0) {
        // 已绑定车机后广播扫描本来是停的 —— 如实说明，别让人以为"车上只有一个发射器"
        txt = '扫描已停（开「保活低频扫描」后可测）'; cls = '';
      } else if (n <= 0) { txt = '附近没有其他比亚迪广播'; cls = ''; }
      else {
        txt = n + ' 个源' + (m > 0 ? ' · 同车 ' + m + ' 个（已参与靠近融合）' : ' · 未认出同车源');
        cls = m > 0 ? 'ok' : 'warn';
      }
      setKV('ble5SrcV', txt, cls);
    }
    setInterval(function () {
      if (document.hidden) return;
      var p = document.querySelector('.page.active');
      if (!p || p.id !== 'page-ble') return;
      paint();
    }, 3000);
  })();

})();
