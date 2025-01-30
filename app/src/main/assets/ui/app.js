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
      return (!hasCjk && inner.indexOf(' ') >= 0) ? ' ' : m;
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
    $$('#chipTheme .chip').forEach(function (c) { c.classList.toggle('active', c.dataset.v === id); });
    try { localStorage.setItem(THEME_KEY, id); } catch (e) {}
    call('setBars', t === 'dark' ? '1' : '0');
  }

  /* ─────────── 页面切换 ─────────── */
  var TITLES = { home: ['BYD 控车', ''], ble: ['蓝牙钥匙', ''], trips: ['行程与里程', ''], settings: ['设置', ''] };
  var curPage = 'home';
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
    var c = $('content'); if (c) c.scrollTop = 0;
    var tt = $('tbTitle'); if (tt && TITLES[id]) tt.textContent = TITLES[id][0];
    try { if (id === 'ble') loadBle(); } catch (e) { warn('loadBle', e); }
    try { if (id === 'trips') renderTrips(); } catch (e) { warn('renderTrips', e); }
    try { if (id === 'settings') { loadConfig(); loadKeepAlive(); loadCmdLog(); cardsInit(); } } catch (e) { warn('loadConfig/loadKeepAlive', e); }
    // ★ 2026-09-29：每次回首页都重读一次空调预约台账（可能刚撤销/删除过）
    try { if (id === 'home') loadAcBooks(); } catch (e) { warn('loadAcBooks', e); }
  }
  $$('.nav-item').forEach(function (n) {
    n.addEventListener('click', function () { haptic('light'); showPage(n.dataset.page); });
  });

  /* ─────────── 3.14.23 标签页左右滑动（用户：「可以直接左右滑动切换，体感会更好」）───────────
     设计原则：**只接管"明确的横向手势"，其余一律放行**，所以全程不调用 preventDefault ——
     纵向滚动、首页长按换图、下拉刷新全部照旧。
       · 判向：|dx| > 12 且 |dx| > |dy| * 1.25 才算横向；一旦判定纵向就当场退出，绝不抢。
       · 起点落在「横向可滚动的子元素」里（空调时长 chip 条之类）直接不接管。
       · 拖动时当前页跟手位移（阻尼 0.42；已经在第一/最后页时阻尼降到 0.16 = 橡皮筋）。
       · 松手：位移 > 56px 或甩动速度 > 0.35px/ms 才切页，否则回弹。
       · 切页复用 showPage(id, dir)，底部标签栏高亮自动同步，两向一致。 */
  (function () {
    var ORDER = ['home', 'ble', 'trips', 'settings'];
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
    $('carName').textContent = cleanModel(b.model) || 'BYD 控车';
    // ★ 3.14.158：车牌（大牌）与顶栏副标题统一由 setPlateTexts 写 —— 隐藏态打掩码
    setPlateTexts(b);

    $('hmBattery').textContent = fmtNum(b.battery);
    $('hmEvRange').textContent = fmtNum(b.ev_range);
    $('hmFuel').textContent = fmtNum(b.fuel);
    $('hmFuelRange').textContent = fmtNum(b.fuel_range);

    // 三态：true=在线 / false=离线 / 没上报(null)=「--」，别把"没取到"说成"离线"
    var online = b.online === true;
    if (b.online == null) setPill('pillOnline', '', '--', false);
    else setPill('pillOnline', online ? 'on' : 'off', online ? '在线' : '离线', online);
    var locked = b.locked;
    if (locked === true) setPill('pillLock', 'on', '已锁车', true);
    else if (locked === false) setPill('pillLock', 'warn', '未锁车', true);
    // ★ 3.14.30：车况没读到时不显示「未知」（用户不爱看这个字），用中性占位。
    else setPill('pillLock', '', '--', false);

    // ★ 3.14.41（用户：在线 已锁车 再加个已熄火，三个做成一排放卡片右上角）：
    //   第三个胶囊 = 启动状态，与「车况详情」里的启动状态同源（brief.engine_on）：
    //   true=已启动（橙） / false=已熄火（绿） / 接口没给='--'，不编数据。
    var eng = b.engine_on;
    if (eng === true) setPill('pillEngine', 'warn', '已启动', true);
    else if (eng === false) setPill('pillEngine', 'on', '已熄火', true);
    else setPill('pillEngine', '', '--', false);

    // ★★★ 2026-09-29（用户：「主界面没有空调开启状态」）：
    //   第四个胶囊 = 空调。三态如实显示，接口没上报就显示 "--"，
    //   **绝不把 null 当成"已关闭"**（那是编数据 —— 熄火时云端就是不给这个字段）。
    //   · 开 = 绿点「空调开」  · 关 = 灰点「空调关」  · 没上报 = "--"
    if (b.air_on === true) setPill('pillAc', 'on', '空调开', true);
    else if (b.air_on === false) setPill('pillAc', '', '空调关', true);
    else setPill('pillAc', '', '--', false);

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
      var wOpen = wins.filter(function (x) { return x === false; }).length;
      setKV('kvWindows', wOpen === 0 ? '全部关闭' : (wOpen + ' 扇开启'), wOpen === 0 ? 'ok' : 'warn');
    } else {
      setKV('kvWindows', '--', '');
    }

    setKV('kvTrunk', b.trunk_open === true ? '已打开' : '已关闭', b.trunk_open === true ? 'warn' : 'ok');

    // ★★★ 3.14.37：启动状态（问题1「缺少车辆启动状态」）。
    //   服务端 brief.engine_on 一直都有（car_hub.car_status 里 engineStatus==1），
    //   但这个槽位此前**从未在界面上绑定过** —— 所以用户一直看不到。
    //   三态如实显示：true=已启动 / false=已熄火 / 其余（接口没给）='--'，不编数据。
    setKV('kvPower',
      b.engine_on === true ? '已启动' : (b.engine_on === false ? '已熄火' : '--'),
      b.engine_on === true ? 'warn' : '');

    /* ★★★ 3.14.58（用户：「日志里返回了很多我们界面上没显示的字段，比如车速、胎压」）
       下面这几项的数据 brief 里**一直都有**，只是界面从来没绑过 —— 属于"有数据没处看"。
       ⚠ 一律 `!= null` 判"有没有上报"，**不看真假值**：
         车速 0 km/h、温度 0℃ 都是合法数据，用 `if (b.speed)` 会把它们当成"没有"。 */
    setKV('kvSpeed', b.speed != null ? (fmtNum(b.speed) + ' km/h') : '--', '');

    var chg = b.charging === true;
    var ct = b.charge_tip || '';
    var cl = Number(b.charge_left_min);
    var chgTxt = chg ? ('充电中 ' + (ct ? '· ' + ct : '')) : (ct ? '未充电 · ' + ct : '未充电');
    if (chg && cl > 0) chgTxt += ' · 剩 ' + cl + ' 分';
    setKV('kvCharge', chgTxt, chg ? 'ok' : '');
    setKV('kvChargeLeft', (chg && cl > 0) ? (cl + ' 分钟') : '--', '');

    setKV('kvInTemp', b.in_car_temp != null ? (fmtNum(b.in_car_temp) + ' ℃') : '未上报', '');
    setKV('kvOutTemp', b.out_car_temp != null ? (fmtNum(b.out_car_temp) + ' ℃') : '未上报', '');
    setKV('kvAcTemp', b.ac_set_temp != null ? (fmtNum(b.ac_set_temp) + ' ℃') : '未上报', '');
    setKV('kvCoolant', b.coolant_temp != null ? (fmtNum(b.coolant_temp) + ' ℃') : '--', '');
    setKV('kvMileage', fmtNum(b.mileage) + ' km', '');
    setKV('kvHev', b.hev_mileage != null ? (fmtNum(b.hev_mileage) + ' km') : '--', '');
    setKV('kvConsume', b.consumption || '--', '');

    // ★★★ 2026-10-02（用户：「车机信号去掉」）：kvSignal 整行已从 index.html 移除，
    //   这里同步删掉渲染逻辑（留着只会打到不存在的 DOM 上白跑一遍）。
    setKV('kvTs', fmtTime(b.ts), '');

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
    // ★ 2026-09-29：加空值保护 —— 老版本 APK 的 HTML 里没有 #pillAc（新加的空调胶囊），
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

  function refreshDone() {
    refreshing = false;
    statusInflight = false;
    clearTimeout(refreshWatchdog);
    clearTimeout(statusWatchdog);
    busy($('btnRefresh'), false);
  }

  function refreshStatus(silent, fresh) {
    fresh = (fresh !== false);          // 不传 = 主动刷新（要新数据）
    lastManual = !silent;
    if (fresh) {
      if (refreshing) return;           // 连点去重，别把服务器刷爆
      refreshing = true;
      busy($('btnRefresh'), true);
      // ★★★ 3.14.66（用户：「上面最上面不显示正在拉取数据，只显示最后一次成功的时间」）：
      //   顶栏**只在取到数据时**写「刷新于 HH:MM:SS」；这里不再写"正在取…"。
      //   进行中的反馈交给刷新按钮的转圈（busy），顶栏保持"最后一次成功的时间"不动。
      clearTimeout(refreshWatchdog);
      // 原生层读超时 75s，这里再兜一道 80s：回调万一彻底丢了，按钮不会永远转圈
      refreshWatchdog = setTimeout(function () {
        refreshing = false; busy($('btnRefresh'), false);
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
    windows: '关车窗', trunk_open: '开后备箱', trunk_close: '关后备箱', start: '启动', off: '熄火',
    ac_off: '关空调', ac_on: '开空调', booking_air: '预约空调'
  };

  // 空调**默认**运行时长（分钟），只作兜底。
  // ★ 2026-09-26 更新（用户要求「持续时长必须能设置，不能让它一直运行下去」）：
  //   云端 timeSpan 只支持 1~5 档 = 10/15/20/25/30 分钟，**最长 30 分钟** ——
  //   所以"一直运行下去"在设计上就不会发生；界面仍显式提供 10~30 分钟可选（#chipDur）。
  //   ⚠ 两个时间概念必须分清：
  //       「预约时间」= 几点**开始**开（可留空 = 立即开）
  //       「持续时长」= 开起来之后**运行多久**（两种模式都必带）
  var AC_RUN_MIN = 20;

  function sendCmd(action, args, btn) {
    busy(btn, true);
    toast('正在执行：' + (ACT_CN[action] || action) + '…');
    call('cmd', action, JSON.stringify(args || {}));
  }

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
        haptic('light');
        /* ★ 长按**只解锁、不改值** —— 手指按在滑轨上不动时，值一个都不许变 */
      }
      function stop(all) {
        if (timer) { clearTimeout(timer); timer = null; }
        if (!all) return;
        if (armed && dirty) inp.dispatchEvent(new Event('change', { bubbles: true }));
        armed = false; tracking = false; dirty = false;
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

  $$('.ctl[data-act]').forEach(function (b) {
    b.addEventListener('click', function () {
      if (b.classList.contains('busy')) return;
      haptic('medium');
      sendCmd(b.dataset.act, {}, b);
    });
    /* HMI: 触摸开始即反馈，不等点击完成 */
    b.addEventListener('touchstart', function () { haptic('light'); }, {passive:true});
  });

  /* 空调 */
  var acTemp = $('acTemp');
  acTemp.addEventListener('input', function () { $('acTempVal').textContent = acTemp.value; });

  // ★ 2026-09-26 用户要求：风量改用**滑轨**（原先是「低 / 中 / 高」三档按钮，档位不够用）。
  //
  // ★★★ 2026-10-01 定案（用户：「云端控制的风量调节没啥用」）—— 风量在协议层**不可写**。
  //   参考实现 com.byd.autokey 新版（Kotlin 重写版，实车验证过）两条独立铁证：
  //     ① 云端开空调参数集固定 5 键
  //        {copilotSettingTemp, mainSettingTemp, cycleMode, remoteMode, timeSpan}
  //        —— 没有任何风量字段；整包 2272 个中文串里「风量」零命中。
  //     ② 蓝牙开空调（cmd=3）的帧里也没有参数位（DATA[4] 是写死的 0x00）。
  //   ⇒ 这颗滑轨**不驱动任何东西**，只做本机记录（见下方 WIND_KEY）。
  //     别再给它接任何下发逻辑 —— 上一版接的 BOOKINGAIR 通道把「开空调」本身都带坏了。
  var acWind = $('acWind');
  function acWindVal() { return acWind ? Number(acWind.value) : 3; }

  // ★ 保留：仅用于本机记录（不再参与任何下发）。
  var windTouched = false;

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

  // ★ 2026-09-26：风量档位的**本机记录**。
  //   为什么需要：车况接口 110 个字段里**没有风量**（实测），
  //   所以首页那一栏"风量 N 档"只能取"本机最近一次下发的档位"。
  //   ⚠ UI 上必须标注出来（（风量为本机记录）），不能冒充车机回读 ——
  //     万一别人用官方 App 改过风量，这个值就是旧的。
  var WIND_KEY = 'qinl_ac_wind';
  function acLastWind() {
    try {
      var v = localStorage.getItem(WIND_KEY);
      if (v == null || v === '') return null;
      var n = Number(v);
      return isFinite(n) ? n : null;
    } catch (e) { return null; }
  }
  function acSaveWind(v) {
    try { localStorage.setItem(WIND_KEY, String(v)); } catch (e) {}
  }
  if (acWind) {
    // ★ 2026-09-26：先把滑轨恢复成"本机记录的风量档位" —— 接口不返回风量，
    //   只能靠自己记；这样用户上次设了 5 档，下次打开界面还是 5 档。
    var _lw = acLastWind();
    if (_lw != null && _lw >= 1 && _lw <= 7) {
      acWind.value = _lw;
      var _lwEl = $('acWindVal');
      if (_lwEl) _lwEl.textContent = _lw;
    }
    acWind.addEventListener('input', function () {
      var el = $('acWindVal');
      if (el) el.textContent = acWind.value;
    });
    // ★★★ 2026-09-26 起（2026-10-01 最终定案）：拖风量**只记录本机档位、绝不下发任何指令**。
    //   历史事故：更早的版本在 change 里直接 sendCmd('ac_on', {...}) —— 拖一下滑轨就等于按了
    //   「开启空调」，09:44~09:49 那几十条 `控车 ac_on → 成功` 就是这么刷出来的。
    //   再后来改成「点开启时把 wind 带上、服务端改走 BOOKINGAIR」—— 那条把开空调本身也搞坏了
    //   （BOOKINGAIR 官方从不用、参数集还多了个不存在的 firstWind），2026-10-01 已整段删除。
    acWind.addEventListener('change', function () {
      var v = acWindVal();
      windTouched = true;
      acSaveWind(v);
      syncAcUI();
      // ★ 不再承诺「按此风量运行」—— 比亚迪空调协议里没有风量字段，实际以车机保持值为准。
      toast('风量已记为本机 ' + v + ' 档（比亚迪协议不支持远程调风量，实际以车机为准）');
    });
  }

  /* ══ 预约时间 **滑条**（★ 2026-09-26 用户第三次定案） ══
     演进：原生 <input type="time"> → 48 格刻度 → 进度条滑条 → **现在：滚动窗口**
     取值：min=0 max=1440 step=15
       · 0        = 立即（不预约 → 下发 OPENAIR，即 ac_on）
       · 15..1440 = **从当前时间往后推的偏移分钟**（15 分钟 .. 24 小时）：
                    拖到哪就是「现在 + 偏移」那一刻开。窗口永远向前看 24 小时，
                    不再有"过时刻顺延到明天"的概念（用户：以当前时间为基准往后 24 小时）。
     ⚠ 样式与风量滑轨**刻意做成两种颜色两种形状**（预约=青色刻度轨道 + 数值气泡；
       风量=蓝色细轨），避免用户分不清在拖哪一根。 */
  var acTime = $('acTime');

  function pad2(n) { return (n < 10 ? '0' : '') + n; }

  /** 偏移分钟 → 「X小时Y分后（HH:MM）」 */
  function fmtOffset(m) {
    var t = new Date(Date.now() + m * 60000);
    var h = Math.floor(m / 60), mi = m % 60;
    var dur = (h > 0 ? h + '小时' : '') + ((mi > 0 || h === 0) ? mi + '分' : '');
    return dur + '后（' + pad2(t.getHours()) + ':' + pad2(t.getMinutes()) + '）';
  }

  /** 滑条数值 → 距现在的偏移分钟；0 = 立即 → 返回 -1 */
  function acTimeMin() {
    if (!acTime) return -1;
    var v = Number(acTime.value);
    if (!isFinite(v) || v < 15) return -1;
    return v;
  }

  /** 刷新滑条上的时刻标签 + 已走过轨道的染色比例 */
  function renderTimeLabel() {
    var m = acTimeMin();
    var lab = $('acTimeVal');
    if (lab) {
      if (m < 0) {
        lab.textContent = '立即';
        lab.classList.add('now');
      } else {
        lab.textContent = fmtOffset(m);
        lab.classList.remove('now');
      }
    }
    if (acTime) {
      var lo = Number(acTime.min) || 0, hi = Number(acTime.max) || 1440;
      var pct = (Number(acTime.value) - lo) / ((hi - lo) || 1) * 100;
      acTime.style.setProperty('--tl-pct', pct + '%');
    }
  }

  /** 旧调用点的兼容名（页面长期开着时每分钟刷一次标签，保证"倒计时"显示不过时） */
  function markPastSlots() { renderTimeLabel(); }

  /** 当前选中的时刻 → Unix 秒（选「立即」返回 null；目标 = 当前时间 + 偏移分钟） */
  function acBookInfo() {
    var m = acTimeMin();
    if (m < 0) return null;                      // -1 = 立即
    var d = new Date(Date.now() + m * 60000);
    return {
      ts: Math.floor(d.getTime() / 1000),
      hhmm: pad2(d.getHours()) + ':' + pad2(d.getMinutes()),
      label: fmtOffset(m)
    };
  }

  /** 统一刷新空调卡片的三处文案：副标题 / 提示行 / 开启按钮 */
  function syncAcUI(b) {
    b = b || lastBrief || {};
    var info = acBookInfo();

    var sub = $('acSub');
    if (sub) {
      if (b.air_on === true) {
        sub.textContent = '运行中' + (b.ac_set_temp != null ? ' · 设定 ' + fmtNum(b.ac_set_temp) + '℃' : '');
      } else if (info) {
        sub.textContent = '预约 ' + info.label + ' 自动开启';
      } else {
        sub.textContent = '未选预约时间 · 点「开启」立即启动';
      }
    }

    // ★ 2026-09-26（用户要求）：时长必须显式可见 —— 提示语和按钮文案都要带上它，
    //   不能让用户点下去还不知道"会吹多久"。
    var dur = acDurVal();
    var tip = $('acBookTip');
    if (tip) {
      tip.textContent = info
        ? ('预约 ' + info.label + ' 开始，运行 ' + dur + ' 分钟后自动停止 —— 到点会自己开，不用守着')
        : ('立即开启，运行 ' + dur + ' 分钟后自动停止');
    }

    var on = $('btnAcOn');
    if (on) on.textContent = info
      ? ('预约 ' + info.hhmm + ' 开启 · ' + dur + ' 分')
      : ('立即开启 · ' + dur + ' 分');

    // ★ 2026-09-26 新增：空调状态一览（开关 / 设定温度 / 车内温度 / 风量）。
    //   · 车辆熄火时官方接口把 air_run_state / main_setting_temp(_new) / temp_in_car
    //     一律返回 null ⇒ 如实写「状态未上报」，**不写「已关闭」**（那是编数据）。
    //   · 风量取本机记录并明确标注（该接口不返回风量，见 acLastWind 的说明）。
    // ★★★ 2026-10-02（用户：「『空调正在运行中』这一行把风量去掉、设定温度去掉」）：
    //   这一行只保留 运行中/已关闭/状态未上报 + 车内/车外温度。
    //   风量、设定温度在下面的「远程空调」卡里本来就有，hero 行不再重复。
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

  /* ═══════════ 空调预约台账 + 控制日志（★ 2026-09-29 用户要求）═══════════
     两条台账都是**原生持久化**的（SharedPreferences），杀进程/重启都还在：
       · 预约台账：每次下发「预约开启」记一条，可撤销（并关一次空调）/ 删除（只清记录）
       · 控制日志：每次控车（蓝牙 / 云端）记一条，含通道、结果、耗时
     JS 这里只负责渲染与按钮回调，数据一律向原生要。 */

  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"]/g, function (c) {
      return ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' })[c];
    });
  }

  /** Unix 秒 → "M-D HH:mm" */
  function fmtAcTime(sec) {
    var n = Number(sec);
    if (!n) return '--';
    var d = new Date(n * 1000);
    return (d.getMonth() + 1) + '-' + pad2(d.getDate()) + ' ' + pad2(d.getHours()) + ':' + pad2(d.getMinutes());
  }

  function renderAcBooks(s) {
    var arr = json(s, []) || [];
    var wrap = $('acBookWrap'), list = $('acBookList'), cnt = $('acBookCnt');
    if (!wrap || !list) return;
    if (!arr.length) { wrap.hidden = true; return; }   // 没有预约就整块收起，不占地方
    wrap.hidden = false;
    if (cnt) cnt.textContent = '共 ' + arr.length + ' 条';
    list.innerHTML = '';
    arr.forEach(function (it) {
      var row = document.createElement('div');
      row.className = 'ac-book' + (it.status === 'cancelled' ? ' off' : '');
      var stTxt = it.status === 'cancelled' ? '已撤销'
        : (it.status === 'done' ? '已执行' : '待执行');
      row.innerHTML =
        '<div class="ac-book-main">' +
          '<div class="ac-book-t">' + fmtAcTime(it.runAtSec) + ' 开启</div>' +
          '<div class="ac-book-s">' +
            (it.temp ? esc(it.temp) + '℃' : '--') +
            (it.minutes ? ' · ' + esc(it.minutes) + ' 分' : '') +
            (it.wind ? ' · 风量 ' + esc(it.wind) + ' 档' : '') +
            ' · <em>' + stTxt + '</em></div>' +
        '</div>' +
        '<div class="ac-book-ops">' +
          '<button class="ab-op rev">撤销</button>' +
          '<button class="ab-op del">删除</button>' +
        '</div>';
      row.querySelector('.rev').addEventListener('click', function () {
        toast('正在撤销 ' + fmtAcTime(it.runAtSec) + ' 的预约…');
        call('acBookCancel', Number(it.id));
      });
      row.querySelector('.del').addEventListener('click', function () {
        call('acBookDelete', Number(it.id));
        toast('已删除这条记录（未对车下发任何指令）');
      });
      list.appendChild(row);
    });
  }

  function loadAcBooks() {
    var s = call('acBookList');
    if (s) renderAcBooks(s);
  }

  /** 控制日志（设置页） */
  function loadCmdLog() {
    var arr = json(call('cmdLog'), []) || [];
    var box = $('cmdLogList'), cnt = $('cmdLogCnt');
    if (!box) return;
    if (cnt) cnt.textContent = arr.length ? (arr.length + ' 条') : '';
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
      var row = document.createElement('div');
      row.className = 'cmdlog-row' + (it.ok ? '' : ' bad');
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
          '<span class="cl-via ' + (isBle ? 'ble' : 'cloud') + '">' + esc(it.via || '未知') + '</span>' +
          '<span class="cl-res">' + (it.ok ? '成功' : '失败') + '</span>' +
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

  // ⚠ 顺序：先绑滑条 + 刷标签，再第一次 syncAcUI —— 否则首屏按钮文案会漏掉"预约 HH:MM"。
  if (acTime) {
    acTime.addEventListener('input', function () { renderTimeLabel(); });
    acTime.addEventListener('change', function () { renderTimeLabel(); syncAcUI(); });
    renderTimeLabel();
  }
  // 页面长期开着时，每分钟刷一次标签（"立即 / 今天 / 明天"的显示保鲜）
  setInterval(markPastSlots, 60000);
  syncAcUI();

  $('btnAcOn').addEventListener('click', function () {
    var info = acBookInfo();
    if (info) {
      // 预约开启：remoteMode=1（BOOKINGAIR），必须带 bookingTime（Unix 秒）。
      // ★ 2026-10-01：不再带 wind —— 风量在协议层不可写（见上方 acWind 处的定案）。
      sendCmd('booking_air', {
        temp: acTemp.value,
        min: acDurVal(),
        bookingTime: info.ts
      }, this);
    } else {
      // 立即开启（remoteMode=4 / OPENAIR）。
      // ★ 2026-10-01：不再带 wind。官方权威参数集固定 5 键
      //   {copilotSettingTemp, mainSettingTemp, cycleMode, remoteMode, timeSpan}；
      //   服务端对 wind 已改为直接忽略（原先那段「带 wind 就改走 BOOKINGAIR」已删除）。
      sendCmd('ac_on', {
        temp: acTemp.value,
        min: acDurVal()
      }, this);
    }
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
  var PROX_CN = {
    near: '已靠近', far: '已远离', unknown: '安全区域',
    '靠近': '已靠近', '远离': '已远离', '未知': '安全区域', '安全区域': '安全区域'
  };

  /* ═══ ★★★ 3.14.96 恢复：扫码授权（App 内闭环，全本地跑，只跟比亚迪官方云端通信）═══
     为什么恢复（实机铁证，见 index.html「蓝牙钥匙」卡片注释）：
       09-30 20:21:55 蓝牙直控唯一成功那次，dk=E58434 就是本流程从**手表域**取到的；
       登录直查主域拿到的 dk=DCBE0D 车机一律回 2bd8 0x60 拒绝，还会把好钥匙覆盖掉。
     ⇒ 扫码授权是唯一被车机接受的拿钥匙路径，必须保留并优先。 */
  var wqLines = [];
  function wqLog(msg) {
    if (!msg) return;
    wqLines.push(msg);
    if (wqLines.length > 80) wqLines.shift();
    var el = $('wqLog'); if (el) el.textContent = wqLines.join('\n');
  }

  /** 打开授权窗口并开始出码（钥匙从比亚迪官方云端直接取到本机，不经自己的服务器）。 */
  function openWatchQr() {
    wqLines = [];
    var l = $('wqLog'); if (l) l.textContent = '正在出码…';
    $('wqQrBox').hidden = true;
    $('wqSteps').hidden = false;
    $('wqSub').textContent = '正在准备…';
    var h = $('wqHint');
    h.className = 'hint';
    h.textContent = '二维码会自动换新，请勿使用旧截图。';
    $('sheetWatchQr').hidden = false;
    try { call('watchQrStart'); } catch (e) { wqLog('启动失败：' + e); }
  }

  function loadBle() {
    var st = json(call('bleState'), {}) || {};
    renderBle(st);
    renderSound(st);
  }

  /* ★ 2026-10-03：「零扫码同步」入口已删除 —— 蓝牙钥匙唯一来源 = 扫码授权。
     与之配套的渲染函数、点击绑定、结果回调一并不再存在。 */


  function renderBle(st) {
    // ★★ 3.14.27（用户：「我连接了蓝牙，他那个『立即连接』是不是应该显示『已连接』」）：
    //   「已连接」看的是**本机蓝牙到底有没有连上钥匙**（原生给的 st.connected =
    //   守护在跑 且 扫到本车广播），与「靠近/远离」判定彻底解耦 ——
    //   ★ 3.14.124：判定期已无 GATT 握手，通道判据只认广播（handshake 字段现 = 广播新鲜度）。
    //   人在车里但还没越进入阈值时，蓝牙明明连上了，旧逻辑却因 state!=='near' 显示「立即连接」。
    //   老版本 APK 没有 connected 字段 → 退回旧的 state==='near'，两代都兼容。
    var connected = (st.connected === true) ||
      (st.connected === undefined && st.state === 'near');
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

    // ★ 2026-09-29：控制区标题右侧的**通道标签** —— 一句话说清"点下去走哪条路"
    var tag = $('chanTag');
    if (tag) {
      // ★★★ 3.14.66：通道标签必须与**真实路由**同源 —— 现在走不走蓝牙要**真的连上**，
      //   所以这里只看 st.channel（= 有 MAC + 钥匙 + 这一刻真连着）。
      //   原来写成 `(st.channel === 'ble') || armed`，armed 不要求连接 →
      //   蓝牙没连也显示"蓝牙优先"，与实际"走云端"不符（用户看出来的错位）。
      var isBle = (st.channel !== undefined) ? (st.channel === 'ble') : connected;
      tag.textContent = isBle ? '蓝牙优先' : '云端';
      tag.className = 'chan-tag' + (isBle ? ' ble' : '');
      tag.title = isBle
        ? '手机与车钥匙已连上 —— 指令走本地蓝牙直连，不经过云端、不受风控、不用排队'
        : '蓝牙暂不可用 —— 指令由 App 直连比亚迪云下发（约 10~30 秒）';
    }
    var ring = $('bleRing');
    ring.classList.toggle('on', connected);
    /* ★ 3.14.21：图标由 emoji（🔓/🔑）改为两个小线性 SVG，
       这里只切 .on，由 CSS 决定显示开锁还是闭锁图标。 */
    $('bleRingIco').classList.toggle('on', connected);
    $('bleRingTxt').textContent = connected ? '已连接' : (st.running ? '守护中' : '未连接');

    // ★ 3.14.27：底部「立即连接 / 已连接」按钮跟着连接状态走（用户问的就是这里）。
    //   已连接时按钮变绿并显示「已连接」，点击幂等（再调一次 keeperStart 无副作用）。
    var _bc = $('btnBleConn');
    if (_bc) {
      _bc.textContent = connected ? '已连接' : (st.running ? '重新连接' : '立即连接');
      _bc.classList.toggle('done', connected);
    }

    $('bleName').textContent = st.name || 'BYD 车钥匙';
    /* ★ 3.14.170：文案跟上 169 的实现 —— 那张卡已改名「车机」、且主路径是**扫码自动绑定**，
       旧文案指向一个**已不存在的界面名**（用户按它去找会找不到）。 */
    $('bleMac').textContent = st.mac || '未指定车机（扫码授权后会自动绑定）';
    // ★★★ 3.14.164：车机卡片回显（169 起：扫码直绑为主，点重连可重选）
    curBoundMac = st.mac || '';
    var carBound = $('carBound');
    if (carBound) {
      carBound.textContent = st.mac
        ? ((st.name || 'BYD 车机') + '（' + String(st.mac).slice(-5) + '）')
        : '未绑定';
    }
    // ★★ 3.14.26（用户：「信号动画和信号没关联，一直没颜色没填充」）：两处根因都已修 ——
    //   ① 动画值原先只吃 st.rssi 瞬时值：蓝牙瞬时 RSSI 抖动极大、没扫到就是 -100，
    //      动画于是跟着一闪一灭。现在优先吃原生给的**去极值平均** st.rssiAvg（稳得多）。
    //   ② 着色/填充原先全挂在 CSS 的 .ble-ring.on（仅「已连接」）下 ⇒ 没连上就整圈全灰。
    //      现在只要有有效信号就加 .sig，与连接状态解耦（见 styles.css）。
    //   ★ 3.14.124 起：RSSI 只来自**广播**（判定期已无 GATT 探测/握手兜底），
    //     不再存在「-55 兜底估值」，故不再需要「握手验证」标注（见下方 bleRssi）。
    var _avg = (st.rssiAvg != null) ? Number(st.rssiAvg) : NaN;
    var _rv = !isNaN(_avg) ? _avg : ((st.rssi != null) ? Number(st.rssi) : -100);
    var _hasSig = _rv > -100;                 /* 有效信号；-100 = 本轮没扫到 */
    ring.classList.toggle('sig', _hasSig);
    /* ★ 3.14.21 用户要求：圆环颜色**随信号值变化**
       （原来只有「连上 = 绿蓝渐变」一种色，信号强弱完全看不出来）。
       RSSI −100(最弱) → −30(最强) 线性映射到色相 0(红) → 145(绿)：
         ≥ −45     绿     贴脸 / 很近
         −55 ~ −70 黄绿   正常可用
         −75 ~ −85 橙黄   偏弱
         ≤ −90     红     几乎不可用
       未连上（.on 未加）时不着色，仍是灰环。 */
    var _sig = Math.max(0, Math.min(1, (_rv + 100) / 70));   /* 0=最弱 → 1=最强 */
    var _hue = Math.round(_sig * 145);
    ring.style.setProperty('--ble-c',    'hsl(' + _hue + ',82%,60%)');
    ring.style.setProperty('--ble-c2',   'hsl(' + _hue + ',82%,46%)');
    ring.style.setProperty('--ble-glow', 'hsla(' + _hue + ',85%,55%,.33)');
    /* ★ 3.14.21 用户要求：「圆环也要动起来，类似液体充满」
       → 同一个 _sig 再驱动两处「充满」：
         --ble-sweep  环上亮弧绕过的角度（0°→360°，信号越强绕得越满）
         --ble-lvl    内圈液面高度（0%→100%，波浪涌动的那层水）
       两者共用「信号越强 = 越满」的语义，一眼可比。水位带 transition，
       信号跳变时能看见液面「涨/退」的过程。 */
    ring.style.setProperty('--ble-sweep', Math.round(_sig * 360) + 'deg');
    ring.style.setProperty('--ble-lvl',   Math.round(_sig * 100) + '%');
    /* ★ 3.14.124：去掉「（握手验证）」标注 —— 判定与展示已全走广播 RSSI，
       不再存在「没扫到广播、只有 GATT 握手兜底估值」那种状态（handshake 字段现=广播新鲜度）。 */
    $('bleRssi').textContent = _hasSig
      ? (Math.round(_rv) + ' dBm')
      : '-- dBm';
    // ★ 3.14.28：处于「中间段」（进入阈值与离开阈值之间）时**不做任何动作** ——
    //   把这件事显式标在状态文字上，避免"看起来没反应"被误以为卡死。
    var _prox = PROX_CN[st.state] || st.state || '安全区域';
    if (st.hysteresis === true) _prox += '（过渡区·不动作）';
    $('bleStateTxt').textContent = _prox;

    // ★ 3.14.6 修复「距离尺标反」：轨道左端=近、右端=远（跟下方"近中远"刻度一致）。
    //   旧公式 (rssi+100)/70 把**强信号画到右端**（远），进入/离开标记位置也跟着全反。
    //   新公式：-30dBm（贴脸）→ 0%（最左=近），-100dBm（远）→ 100%（最右=远）。
    var rssi = _rv;   // ★ 3.14.26：尺标也跟平均值走（原来吃瞬时值，指针乱跳）
    var pct = Math.max(0, Math.min(100, (-30 - rssi) / 70 * 100));
    $('rulerFill').style.left = pct + '%';

    var en = Number(st.rssiEnter || -70), ex = Number(st.rssiExit || -80);
    // 进入阈值：rssi≥阈值 算进入 → 标记画在对应位置；进入标记在左、离开在右，语义正确。
    $('rulerEnter').style.left = Math.max(0, Math.min(100, (-30 - en) / 70 * 100)) + '%';
    $('rulerExit').style.left = Math.max(0, Math.min(100, (-30 - ex) / 70 * 100)) + '%';

    $('rgEnter').value = en; $('lbEnter').textContent = en;
    $('rgExit').value = ex; $('lbExit').textContent = ex;
    var deb = Number(st.debounce || 3);
    $('rgDeb').value = deb; $('lbDeb').textContent = deb;

    $('swNear').classList.toggle('on', !!st.autoNear);
    $('swFar').classList.toggle('on', !!st.autoFar);
    $('swKeeper').classList.toggle('on', !!st.running);
    /* ★ 3.14.150：锁车四联动开关回显。
       后端 bleStatus 的 lockChain 恒为布尔（CredentialManager.lockChainEnabled()），
       默认开 —— 所以用 !== false 兜底，只有明确 false 才算关。 */
    var lcOn = st.lockChain !== false;
    $('swLockChain').classList.toggle('on', lcOn);
    setLockChainHint(lcOn);

    /* ★★★ 3.14.152：锁车失败告警音开关回显（后端 lockAlarmSound 恒为布尔，默认开）。 */
    var laOn = st.lockAlarmSound !== false;
    $('swLockAlarmSound').classList.toggle('on', laOn);
    setLockAlarmSoundHint(laOn);

    /* ★★★ 3.14.96：钥匙来源直接决定蓝牙能不能用 ——
       「扫码授权」= 车机唯一认证通过过的那把（09-30 成功 dk=E58434）；
       「主域直查」给的 dk 车机一律回 2bd8 0x60 拒绝（10-01 全天实测）。
       所以来源一栏必须如实标注并着色，别让一把开不了车的钥匙看起来"已就绪"。 */
    var src = st.keySrc || '未授权';
    var srcOk = (src === '扫码授权');
    var ready = $('bleKeyReady');
    ready.textContent = st.keyReady ? (srcOk ? '已就绪' : '已就绪（待验证）') : '缺失';
    ready.className = 'kv-v ' + (st.keyReady ? (srcOk ? 'ok' : 'warn') : 'danger');
    var srcEl = $('bleKeySrc');
    srcEl.textContent = srcOk ? src
      : (src === '未授权' ? src : src + '（建议重新扫码授权）');
    srcEl.className = 'kv-v ' + (srcOk ? 'ok' : 'warn');

    /* ★★★ 3.14.107：**本车协议族** —— 决定蓝牙走哪条链路，用户一眼可见。
       "0"   = 老钥匙 legacy（扫码下发的账号标识 uid11 + 蓝牙密码，CRC 帧那条）
       非 0  = DK 新钥匙（扫码 dk + 激活件那条）
       空    = 还没判别 → 引导用户去扫码，扫完自动识别 */
    var fam = (st.btFamily || '').trim();
    var pEl = $('btProto'), pHint = $('btProtoHint');
    if (pEl) {
      if (fam === '0') {
        pEl.textContent = '老钥匙（legacy）';
        pEl.className = 'kv-v ok';
        if (pHint) {
          pHint.className = 'hint ok';
          pHint.textContent = '蓝牙解锁走「老钥匙」方案：扫码下发的账号标识 + 蓝牙密码（CRC 帧）。';
        }
      } else if (fam !== '') {
        pEl.textContent = 'DK 新钥匙（协议 ' + fam + '）';
        pEl.className = 'kv-v ok';
        if (pHint) {
          pHint.className = 'hint ok';
          pHint.textContent = '蓝牙解锁走「DK 新钥匙」方案：扫码授权拿到的 dk + 激活件。';
        }
      } else {
        pEl.textContent = '扫码后自动识别';
        pEl.className = 'kv-v warn';
        if (pHint) {
          pHint.className = 'hint';
          pHint.textContent = '点一次「🔑 扫码授权钥匙」，App 会自动判断你这台车是老钥匙还是 DK 新钥匙，然后走对应方案。';
        }
      }
    }

    /* ★★★ 3.14.170：**老钥匙手机号输入区按协议显隐** —— 协议已识别为 DK 新钥匙（fam 非空且非 '0'）
       的用户**看不到**这一块。用户 2026-10-07 原话：「新老钥匙不是你自己能区分吗？为什么新钥匙也会有这个界面？」
       fam==='0'（老钥匙）/ fam===''（还没识别）→ 显示 —— 老钥匙用户必须能找到这个兜底入口，
       没识别的用户也无从判断，不能砍掉恢复路径。 */
    var phBox = $('blePhoneBox');
    if (phBox) phBox.style.display = (fam !== '' && fam !== '0') ? 'none' : '';
  }

  // ★ 3.14.40（用户：蓝牙连接时每个控制卡片右上角显示蓝牙角标）：
  //   给主界面「车辆控制」8 个按钮 + 远程空调卡片注入蓝牙角标（纯装饰节点，
  //   pointer-events:none 不挡点击）。显隐由 renderBle 挂在 <body> 上的
  //   .ble-on 驱动，这里只负责一次性把节点塞进去。
  (function () {
    var GLYPH = '<svg viewBox="0 0 24 24" fill="currentColor"><path d="M12 2l5 5-3.6 3.6L17 14l-5 5v-6.2l-3.4 3.4-1.2-1.2L11.6 11 7.4 6.8 8.6 5.6 12 9V2zm2 5.8L13.2 7 14 6.2l0 1.6zm-0.8 9.4L14 18l-0.8-0.8v0z"/></svg>';
    // ★ 2026-09-29：补上空调的两个按钮（用户点「开启空调 / 关闭空调」时也要能看到
    //   蓝牙角标 —— 之前只给了 8 个 .ctl 和空调卡片本体，按钮上没有）。
    var targets = document.querySelectorAll('.grid4 .ctl, .ac-card, #btnAcOn, #btnAcOff');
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
  //   busy(this, true); toast('蓝牙上锁中…'); call('bleLock');
  // });
  // ★ 3.14.6：蓝牙页的解锁/上锁按钮已删（用户要求去重，主界面就有，且主界面是
  //   「蓝牙优先→远程兜底」的完整链路）。保留注释防止以后误加回来。
  // ★ 3.14.82：原「蓝牙码表自检」（btnBleCodes / bleCodeTable）已整体删除 ——
  //   用户 2026-10-01：「蓝牙码表相关的代码删了吧，没用。」
  $('btnBleConn').addEventListener('click', function () {
    busy(this, true); toast('正在启动蓝牙守护…'); call('keeperStart');
    // ★★★ 3.14.165（用户要求）：这颗按钮同时就是「扫描附近车机」的入口 ——
    //   点「重新连接 / 已连接」即扫描，下面「车机」卡片里直接列出候选让用户选（选中后会握手核验）。
    startCarScan();
    setTimeout(function () { busy($('btnBleConn'), false); loadBle(); }, 1500);
    // ★★★ 3.14.96：激活件没就绪 ⇒ 必须去拿**车机唯一认的那把钥匙**（扫码授权的手表域钥匙）。
    //   本机有扫码会话 → 静默刷新（免再扫）；没有 → 弹授权窗让用户扫一次。
    //   ⚠ 登录直查（原 call('syncBleKey')）已整条删除：它给的 dk 车机不认（10-01 全天 2bd8 0x60），
    //     还会覆盖扫码那把好钥匙 —— 那正是「蓝牙整个不可用」的成因。
    try {
      if (call('realBleKeyReady') !== '1') {
        setTimeout(function () {
          if (call('watchHasSession') === '1') { call('watchKeyRefresh'); }
          else { toast('还没有车钥匙，请扫码授权一次'); openWatchQr(); }
        }, 900);
      }
    } catch (e) {}
  });
  $('btnBleDisc').addEventListener('click', function () {
    toast('已停止蓝牙守护'); call('keeperStop'); setTimeout(loadBle, 600);
  });

  /* ★★★ 3.14.167：老钥匙手机号（手填兜底）——
     云端偶尔不给 shared_bt_phone（或只给到被污染的候选），uid11 就退化成 superId 前 11 位
     ⇒ 车机 code=40（本车实测此路必拒）。这里让用户手填一次「车主账号那个手机号」，
     写进 uid11 首选，**立刻生效、不用重扫码**。
     ⚠ 留空点保存 = 什么都不改（原生侧 saveConfig 同口径）——防手滑把好号抹掉。 */
  if ($('btnBlePhoneSave')) $('btnBlePhoneSave').addEventListener('click', function () {
    var el = $('cfBlePhone');
    var v = (el ? el.value : '').replace(/\D/g, '');
    if (!v) { toast('没填内容 —— 本机已存号码不会改动'); return; }
    if (!/^1\d{10}$/.test(v)) { toast('手机号要 11 位、1 开头'); return; }
    var r = json(call('saveConfig', JSON.stringify({ ble_phone: v })), {}) || {};
    if (r.ok === false) { toast(r.msg || '保存失败'); return; }
    toast('已保存，立刻生效 —— 去连蓝牙试试');
    var h = $('blePhoneHint');
    if (h) {
      h.innerHTML = '已保存 <b>' + v.replace(/^(\d{3})\d{4}(\d{4})$/, '$1****$2') +
        '</b> —— 现在点上面的圆环「重新连接」试试。';
    }
  });

  [['rgEnter', 'lbEnter'], ['rgExit', 'lbExit'], ['rgDeb', 'lbDeb']].forEach(function (p) {
    var r = $(p[0]);
    r.addEventListener('input', function () { $(p[1]).textContent = r.value; });
    r.addEventListener('change', pushThresholds);
  });
  function pushThresholds() {
    call('setProximity', $('rgEnter').value, $('rgExit').value, $('rgDeb').value);
    toast('阈值已保存');
  }

  // ★ 3.14.14：媒体蓝牙抑制已整体移除（用户指令「没用，去掉」）

  // ★ 3.14.14：操作音效开关（主页右上角 🔊/🔇）
  function renderSound(st) {
    var b = $('btnSound');
    if (!b) return;
    var on = st.sound !== false;
    b.classList.toggle('off', !on);
    b.style.opacity = on ? '1' : '.45';
    b.title = on ? '操作音效：开（点一下关闭）' : '操作音效：关（点一下打开）';
  }
  $('btnSound').addEventListener('click', function () {
    var on = !$('btnSound').classList.contains('off');
    call('setSoundEnabled', on ? '0' : '1');
    renderSound({ sound: !on });
    toast(on ? '操作音效已关闭' : '操作音效已开启', 'ok');
  });

  /* ★★★ 3.14.150：锁车四联动说明文案 —— 开关两种状态共用一份，避免两处文案漂移。
     （函数声明会提升，renderBle 里可以安全调用到。） */
  function setLockChainHint(on) {
    var el = $('lockChainHint');
    if (!el) return;
    el.className = 'hint';
    el.textContent = on
      ? '上锁 = 关空调 → 熄火 → 关车窗 → 锁车（蓝牙与云端一致）'
      : '上锁只发一条锁车指令，不关空调 / 不熄火 / 不关窗';
  }

  /* ★★★ 3.14.150：锁车四联动总开关 —— 一枚开关同时作用于蓝牙与云端两条上锁通道。
     开：BleLinkage / CloudLockChain 都走四联动；关：两边都只发单条上锁。 */
  $('swLockChain').addEventListener('click', function () {
    var on = !this.classList.contains('on');
    this.classList.toggle('on', on);
    haptic(on ? 'light' : 'medium');
    call('setLockChainEnabled', on ? '1' : '0');
    setLockChainHint(on);
    toast(on ? '锁车四联动已开启' : '锁车四联动已关闭（只锁车）', 'ok');
  });

  /* ★★★ 3.14.152：锁车失败告警音说明 —— 只关铃声、不关通知，这点必须写清楚，
     否则用户会以为"关了就等于不会被提醒车没锁上"。 */
  function setLockAlarmSoundHint(on) {
    var el = $('lockAlarmSoundHint');
    if (!el) return;
    el.className = 'hint';
    el.textContent = on
      ? '上锁后云端复核发现没锁上时，循环响铃 + 通知栏告警'
      : '已静音：只留通知栏「⚠ 车没锁上」，不再循环响铃';
  }

  /* ★★★ 3.14.152：锁车失败告警音开关（只管那声循环铃，通知照发）。 */
  $('swLockAlarmSound').addEventListener('click', function () {
    var on = !this.classList.contains('on');
    this.classList.toggle('on', on);
    haptic(on ? 'light' : 'medium');
    call('setLockAlarmSoundEnabled', on ? '1' : '0');
    setLockAlarmSoundHint(on);
    toast(on ? '锁车失败告警音已开启' : '锁车失败告警音已关闭（仍发通知）', 'ok');
  });

  [['swNear', 'setAutoNear'], ['swFar', 'setAutoFar']].forEach(function (p) {
    $(p[0]).addEventListener('click', function () {
      var on = !this.classList.contains('on');
      this.classList.toggle('on', on);
      haptic(on ? 'light' : 'medium');
      call(p[1], on ? '1' : '0');
    });
  });
  $('swKeeper').addEventListener('click', function () {
    var on = !this.classList.contains('on');
    this.classList.toggle('on', on);
    haptic(on ? 'light' : 'medium');
    if (on) call('keeperStart'); else call('keeperStop');
  });

  /* ★★★ 3.14.96 恢复：扫码授权按钮绑定（钥匙直接取到本机；蓝牙链路本身不经云端）。
     有会话 → 静默刷新（免再扫）；无会话 → 弹授权窗口让用户用官方 App 扫一次。 */
  $('btnKeySync').addEventListener('click', function () {
    busy(this, true);
    var self = this;
    var has = '0';
    try { has = call('watchHasSession') || '0'; } catch (e) {}
    if (has === '1') {
      toast('正在用已授权记录刷新钥匙…');
      try { call('watchKeyRefresh'); } catch (e) { openWatchQr(); }
    } else {
      openWatchQr();
    }
    setTimeout(function () { busy(self, false); }, 3000);
  });
  $('btnWqCancel').addEventListener('click', function () {
    try { call('watchQrCancel'); } catch (e) {}
    $('sheetWatchQr').hidden = true;
    toast('已取消授权');
  });
  $('btnWqRetry').addEventListener('click', function () { openWatchQr(); });

  /* ═══════════ ★★★ 3.14.169 车机：扫码自动绑 + 点重连可重选（重选要核验）═══════════
     用户 2026-10-07 两条要求合起来：
       · 「扫码不是能返回 Mac 地址吗？直接绑定这个 mac 地址。不让用户手动选择。」→ ② 见下
       · 「点重新连接的时候，让用户再选一次呀。**并且 mac 地址要和用户的车辆一样**。」
     形态：
       ① **默认不用管** —— 扫码时云端返回的车机地址会**自动绑定**（原生 WatchQrService 直接写）；
       ② **这儿是"重选"入口**：点圆环「重新连接」→ 扫描列出附近车机 → 用户点一台「选它」；
       ③ **点了不等于绑上** —— 原生 `bleBind` 会**握手核验**，不是本车就**自动撤销**并推
          `onCarBindResult` 回来（见上面 window.App.onCarBindResult）⇒ 绑上去的一定是你的车。 */
  var carScanTimer = null;
  /* 当前已绑定的 MAC（renderBle 更新；列表里给那台标「（当前）」） */
  var curBoundMac = '';

  function stopCarScan() {
    if (carScanTimer) { clearInterval(carScanTimer); carScanTimer = null; }
  }

  function renderCarList(arr) {
    var box = $('carList');
    if (!box) return;
    if (!arr || !arr.length) {
      box.innerHTML = '<div class="hint">还没扫到车机 —— 请走到<b>你的车</b>旁边（1~2 米内），保持蓝牙开启，再等几秒。</div>';
      return;
    }
    var html = '';
    arr.forEach(function (c) {
      var sig = (c.rssi != null && c.rssi > -100) ? (Math.round(c.rssi) + ' dBm') : '--';
      var macU = String(c.mac || '').toUpperCase();
      var isCur = !!curBoundMac && macU === String(curBoundMac).toUpperCase();
      var nm = String(c.name || 'BYD 车机').replace(/[<">]/g, '');
      html += '<div class="car-row">'
        + '<div class="car-main">'
        +   '<div class="car-name">' + (c.verified ? '✅ ' : '📶 ') + nm
        +     (isCur ? '<span class="car-cur">（当前）</span>' : '') + '</div>'
        +   '<div class="car-sub">' + (c.mac || '') + ' · ' + sig
        +     (c.verified ? ' · 已验证是本车钥匙' : '') + '</div>'
        + '</div>'
        + '<button class="btn btn-ghost car-pick" data-mac="' + (c.mac || '') + '" data-name="' + nm + '">选它</button>'
        + '</div>';
    });
    box.innerHTML = html;
    $$('.car-pick', box).forEach(function (btn) {
      btn.addEventListener('click', function () {
        var mac = btn.getAttribute('data-mac');
        var nm = btn.getAttribute('data-name') || 'BYD 车机';
        call('bleBind', mac, nm);
        stopCarScan();
        box.style.display = 'none';
        toast('已选定：' + nm + ' —— 正在核验是不是你的车…');
        call('haptic', 'light');
        loadBle();
      });
    });
  }

  function startCarScan() {
    call('bleDiscover');
    var box = $('carList');
    if (!box) return;
    box.style.display = 'block';
    box.innerHTML = '<div class="hint">正在扫描附近车机…（站到你的车旁边，几秒内出现）</div>';
    stopCarScan();
    var deadline = Date.now() + 25000;
    carScanTimer = setInterval(function () {
      var arr = json(call('bleCars'), []) || [];
      renderCarList(arr);
      if (Date.now() > deadline) {
        stopCarScan();
        if (!arr.length) {
          box.innerHTML = '<div class="hint">扫描结束，附近没扫到车机。可能：① 车机蓝牙没开 / 车不在附近；'
            + '② 蓝牙权限没给；③ 车机被别人连着时它不广播。把手机拿到车边、重开一次蓝牙再试。</div>';
        }
      }
    }, 1500);
  }

  /* ★★★ 3.14.165（用户 2026-10-07：「不要新加按钮。点重新连接或已连接，就开始扫描附近的车机呀。」）：
     扫描**不再有自己的按钮** —— 入口就是圆环里那颗「立即连接 / 重新连接 / 已连接」
     （见下方 `btnBleConn` 的绑定里调 `startCarScan()`）。选新车即覆盖旧绑定，所以也不需要「解绑」按钮。 */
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

  /* ═══════════ 行程（本地采样） ═══════════ */
  var TRIP_KEY = 'qinl_trips';
  var TRIP_MAX = 400;

  function loadTrips() {
    var a = json(localStorage.getItem(TRIP_KEY), []) || [];
    // ★ 2026-09-26 修复（用户报「每次刷新一下它就会把总里程整个重新加一遍」）：
    //   服务器偶发返回 mileage=0（车况没取到数时的占位值），下一次又回到真值，
    //   采样序列就变成 49833 → 0 → 49833 → …，列表里每相邻两条相减都得到
    //   「+49833」这种离谱增量，看起来就是每次刷新都把**总里程**当成一次新增里程。
    //   里程表的物理性质：① 只增不减；② 相邻采样（秒级/分钟级）不可能暴涨几百 km。
    //   这里在读取时统一清洗掉历史脏数据（早期版本没有这两道闸）。
    var out = [];
    for (var i = 0; i < a.length; i++) {
      var x = a[i] || {};
      var mi = Number(x.mi);
      if (!isFinite(mi) || mi <= 0) continue;          // 0 / 非法：占位值，丢
      if (out.length) {
        var d = mi - out[out.length - 1].mi;
        if (d < 0) continue;                            // 里程倒退：不合理，丢
        if (d > 200) continue;                          // 暴涨：占位值/异常，丢
        if (d < 0.5) continue;                          // 没变化：重复，丢
      }
      out.push({ t: x.t, mi: mi, lo: x.lo, fu: x.fu });
    }
    return out;
  }
  function saveTrips(a) { try { localStorage.setItem(TRIP_KEY, JSON.stringify(a.slice(-TRIP_MAX))); } catch (e) {} }

  function recordSample(b) {
    if (!b || b.mileage == null) return;
    var mi = Number(b.mileage);
    // ★ 2026-09-26：两道合理性闸（与 loadTrips 的清洗配套）。
    //   ① ≤0：那是「车况没取到数」时的占位值，绝不能当里程记进去；
    //   ② 与上一条相比倒退 / 暴涨：一律丢弃。
    //   否则服务器在 0 与真值之间跳变时，列表会反复算出「+49833」这种假增量。
    if (!isFinite(mi) || mi <= 0) return;
    var arr = loadTrips();
    var last = arr[arr.length - 1];
    if (last) {
      var d = mi - last.mi;
      if (d < 0.5) return;      // 没变化 / 倒退
      if (d > 200) return;      // 暴涨：占位值或异常数据
    }
    arr.push({ t: Math.floor(Date.now() / 1000), mi: mi, lo: b.battery, fu: b.fuel });
    saveTrips(arr);
    renderTrips();
  }

  function renderTrips() {
    var b = lastBrief || {};
    $('stMileage').textContent = fmtNum(b.mileage);
    $('stHev').textContent = fmtNum(b.hev_mileage);
    var ev = (b.mileage != null && b.hev_mileage != null) ? (Number(b.mileage) - Number(b.hev_mileage)) : null;
    $('stEv').textContent = ev != null ? fmtNum(ev) : '--';
    $('stConsume').textContent = b.consumption || '--';

    var arr = loadTrips();
    var today = new Date(); today.setHours(0, 0, 0, 0);
    var t0 = Math.floor(today.getTime() / 1000);
    var todayArr = arr.filter(function (x) { return x.t >= t0; });
    if (todayArr.length >= 2) {
      var km = todayArr[todayArr.length - 1].mi - todayArr[0].mi;
      $('tripToday').textContent = km > 0 ? km.toFixed(1) : '0.0';
    } else if (todayArr.length === 1) {
      $('tripToday').textContent = '0.0';
    } else {
      $('tripToday').textContent = '--';
    }

    var list = $('tripList');
    if (!arr.length) {
      list.innerHTML = '<div class="empty">还没有采样记录，下拉刷新车况即会自动记录</div>';
      return;
    }
    var html = '';
    var rev = arr.slice().reverse().slice(0, 60);
    for (var i = 0; i < rev.length; i++) {
      var x = rev[i];
      var prev = rev[i + 1];
      var d = prev ? (x.mi - prev.mi) : null;
      html += '<div class="trip-item"><span class="tm">' + fmtTime(x.t) + '</span>'
        + '<span class="mi">' + fmtNum(x.mi) + ' km'
        + (d != null && d > 0 ? ' <span style="color:var(--ok)">+' + d.toFixed(1) + '</span>' : '')
        + '</span></div>';
    }
    list.innerHTML = html;
  }

  $('btnTripClear').addEventListener('click', function () {
    try { localStorage.removeItem(TRIP_KEY); } catch (e) {}
    renderTrips(); toast('采样记录已清空');
  });

  /* ═══════════ 设置 ═══════════ */
  function loadConfig() {
    var c = json(call('config'), {}) || {};
    // ★★★ 2026-09-29 本地化：服务器四项（host/port/key/master）已从界面彻底移除 ——
    //   App 直连比亚迪云，不再有中间那台机器。这里只回填真正还在用的字段。
    $('cfBemfa').value = c.bemfa || '';
    // ★ 3.12.3 修：比亚迪账号/密码/控制 PIN 此前只在界面上摆着、没有回显与保存
    //   （loadConfig/saveConfig 都漏了 byd_* 三个字段），导致「没地方登录比亚迪账户」。
    $('cfUser').value = c.byd_user || '';
    $('cfPass').value = c.byd_pass || '';
    $('cfPin').value = c.byd_pin || '';
    // ★ 3.14.72：车辆 VIN 输入框已删除 —— 登录后云端自动下发，界面不再回显/保存。
    // ★ 公版：日志接收地址（默认空 = 不上传）+ 最近一次上传结果
    if ($('cfLogHost')) $('cfLogHost').value = c.log_host || '';
    if ($('cfLogPort')) $('cfLogPort').value = c.log_port || '';
    // ★★★ 3.14.167：老钥匙手机号（手填兜底）—— 回显本机已存的值，用户能看见自己填过什么。
    if ($('cfBlePhone')) $('cfBlePhone').value = c.ble_phone || '';
    setKV('kvLogUp', c.log_note || '尚未上传', (c.log_note || '').indexOf('已上传') === 0 ? 'ok' : '');
    // 两条实时状态：云直连有没有会话 / 小爱语音 MQTT 在不在
    setKV('cfgCloud', c.cloud_on === '1' ? '已登录' : '未登录（填好后保存即会自动登录）',
      c.cloud_on === '1' ? 'ok' : 'warn');
    setKV('cfgMqtt', c.mqtt_on === '1' ? '已在线' : (c.bemfa ? '未连接（服务启动中）' : '未启用（没填 UID）'),
      c.mqtt_on === '1' ? 'ok' : '');
    // ★ 3.14.101：控车队列（用户「延迟高」时要看得见"在等前面几条"）
    var qw = parseInt(c.queue_wait || '0', 10) || 0;
    setKV('cfgQueue', qw > 0 ? ('排队中 ' + qw + ' 条 —— 正在按顺序下发') : '空闲',
      qw > 0 ? 'warn' : 'ok');
    var v = json(call('version'), {}) || {};
    $('abVersion').textContent = (v.name || '--') + ' (' + (v.code || '--') + ')';
    var saved = null;
    try { saved = localStorage.getItem(THEME_KEY); } catch (e) {}
    applyTheme(saved || 'system');
  }


  $('btnSaveCfg').addEventListener('click', function () {
    var btn = this, hint = $('cfgHint');
    busy(btn, true);
    hint.className = 'hint';
    hint.textContent = '正在保存并测试…';
    var r = json(call('saveConfig', JSON.stringify({
      bemfa: $('cfBemfa').value.trim(),
      // ★ 3.12.3 修：补上比亚迪凭据的保存（原生侧 saveConfig 已支持 byd_user/byd_pass/byd_pin，
      //   落盘前由 CredentialManager 做 AES 加密，绝不写明文）。
      byd_user: $('cfUser').value.trim(),
      byd_pass: $('cfPass').value.trim(),
      byd_pin: $('cfPin').value.trim(),
      // ★ 公版：日志接收地址（留空 = 不上传，只存本机）
      log_host: $('cfLogHost') ? $('cfLogHost').value.trim() : '',
      log_port: $('cfLogPort') ? $('cfLogPort').value.trim() : ''
    })), {}) || {};
    if (r.ok === false) {
      hint.className = 'hint err'; hint.textContent = r.msg || '保存失败';
      busy(btn, false); return;
    }
    // ★★★ 2026-09-29 本地化：这里不再是「上传到服务器」，而是 App 自己
    //   拿刚存进本机的账号去登录比亚迪云、真读一次车况 —— 成不成一句话说清。
    hint.textContent = '已保存到本机，正在直连比亚迪云自检…';
    call('syncNow');
  });

  /* ★ 本地化后没有服务器可翻日志 —— 这个按钮把「配置/登录/拉车况/归一化」
     五步的真实返回一次性摊开，结果塞进下面的日志框，复制发作者即可定位问题。 */
  $('btnDiag').addEventListener('click', function () {
    var b = $('btnDiag');
    b.disabled = true; b.textContent = '🔍 诊断中（约 10 秒）…';
    $('logBox').value = '诊断已开始，结果出来后自动填到这里…';
    call('diag');
    setTimeout(function () { b.disabled = false; b.textContent = '🔍 诊断（车况取不到时点它）'; }, 15000);
  });

  /* ═══════════ 小爱卡片（巴法云建卡 / 删卡）═══════════
     ★★★ 2026-10-02（用户：「巴法云 ID 配置之后下面应该有个设置界面，他想点配置几个卡片，
       选上就行，选完之后显示正在建立或者是已开启状态。如果关闭一次再重新点开的话，
       就重新建立一次。重新建立的时候要保证卡片名称不能变，不然还得去小爱自定义训练里重新配置」）。
     卡片表 / 建卡 / 删卡全部在原生 BemfaCards；这里只管勾选、发指令、显示进度与状态。 */
  var CARDS = [];          // 原生给的表 [{topic,name,desc,sel}]
  var cloudCards = null;   // 云端已有 topic 数组；null = 还没拉到
  var cardsBusy = false;

  function cardsSel() {
    return $$('#cardList input[type=checkbox]')
      .filter(function (x) { return x.checked; })
      .map(function (x) { return x.getAttribute('data-topic'); });
  }

  function cardsTag() {
    var el = $('tagCards');
    if (!el) return;
    if (cloudCards === null) { el.textContent = '状态未知'; return; }
    var n = 0;
    CARDS.forEach(function (c) { if (cloudCards.indexOf(c.topic) >= 0) n++; });
    el.textContent = n > 0 ? ('已开启 ' + n + '/' + CARDS.length) : '未开启';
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

  /** 界面进设置页时调：先渲染本地表，再异步拉云端真实状态。 */
  function cardsInit() {
    CARDS = (json(call('cardsTable'), {}) || {}).cards || [];
    cardsRender();
    call('cardsRefresh');
  }

  function cardsMarkRows(text) {
    $$('#cardList input[type=checkbox]').forEach(function (x) {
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

  /* ★ 本地化：运行日志落在本机，点「读取」从 App 私有目录拉最近 400 行 */
  $('btnLogRead').addEventListener('click', function () {
    var t = call('logs', '400');
    $('logBox').value = t || '（没有读到日志，可能还没产生）';
    toast(t ? '已读取 ' + t.split('\n').length + ' 行' : '暂无日志');
  });
  $('btnLogCopy').addEventListener('click', function () {
    var v = $('logBox').value || '';
    if (!v) { toast('先点「读取」'); return; }
    try {
      $('logBox').select(); $('logBox').setSelectionRange(0, v.length);
      if (document.execCommand('copy')) { toast('日志已复制'); return; }
    } catch (e) {}
    toast('复制失败，请长按选中后手动复制');
  });
  /* ★ 公版：手动上传日志 —— 全 App 唯一的网络出口，用户不点就永远不发。 */
  if ($('btnLogUp')) $('btnLogUp').addEventListener('click', function () {
    try { call('logUploadNow'); } catch (e) {}
    toast('已提交上传，结果看上面那行');
    setTimeout(loadConfig, 1500);   // 回读上传结果
  });
  /* ★ 3.14.158（用户：「运行日志加清空按钮」）：清掉本机运行日志 ——
     内存列表 + 落盘文件 + 待上传队列一起清（原生 LogUploader.clearLocal 里做）。
     ⚠ 只清**本机**；已经上传到作者端的历史日志不受影响。 */
  if ($('btnLogClear')) $('btnLogClear').addEventListener('click', function () {
    try { call('clearLogs'); } catch (e) {}
    $('logBox').value = '（已清空）';
    toast('本机运行日志已清空');
  });

  function loadKeepAlive() {
    var bat = call('batteryIgnored') === '1';
    setKV('keepBattery', bat ? '已加入白名单' : '未加入（后台可能被杀）', bat ? 'ok' : 'warn');
    var perm = call('hasBlePerm') === '1';
    setKV('keepPerm', perm ? '已授权' : '未授权', perm ? 'ok' : 'danger');
    // ★★★ 3.14.125（方案二瘦身）：删除「双进程守护」（guardAlive）与「无障碍保活」（accAlive）
    //   两行状态与 btnAcc 按钮 —— GuardService / KeepAliveAccessibilityService 已整体移除，
    //   保活只保留 CDM（配套设备唤醒）+ 托管扫描 + 开机自启。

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
  }
  $('btnBattery').addEventListener('click', function () { call('requestBattery'); setTimeout(loadKeepAlive, 1200); });
  $('btnPerm').addEventListener('click', function () { call('requestBlePerm'); setTimeout(loadKeepAlive, 1200); });
  /* ★★★ 3.14.174：打开本机「自启动 / 应用启动管理」页。
     打不开时（该机型没有已知入口）给出**可执行**的手动路径，而不是干瞪眼。 */
  if ($('btnOpenAutoStart')) $('btnOpenAutoStart').addEventListener('click', function () {
    var ok = false;
    try { ok = call('openAutoStart') === '1'; } catch (e) { ok = false; }
    toast(ok ? '请按上面列出的步骤设置一次'
             : '本机没找到启动管理入口，请到「系统设置 → 应用 → 本 BYD 控车」里手动允许自启动与后台运行');
  });

  $$('#chipTheme .chip').forEach(function (c) {
    c.addEventListener('click', function () { applyTheme(c.dataset.v); });
  });

  // ★ 3.12.3 修：顶栏「夜晚模式」图标此前没有 click 监听（点了没反应），
  //   现在点一下按 跟随系统 → 深色 → 浅色 循环切换。
  $('btnTheme').addEventListener('click', function () {
    var cur = null;
    try { cur = localStorage.getItem(THEME_KEY); } catch (e) {}
    var next = (cur === 'system' || !cur) ? 'dark' : (cur === 'dark' ? 'light' : 'system');
    applyTheme(next);
    toast(next === 'system' ? '主题：跟随系统' : (next === 'dark' ? '主题：深色' : '主题：浅色'));
  });

  /* 使用教程（图文） */
  $('btnTutorial').addEventListener('click', function () { $('sheetTutorial').hidden = false; });
  $('tutClose').addEventListener('click', function () { $('sheetTutorial').hidden = true; });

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

  // ★ 3.14.6：导出日志按钮已随日志功能一并移除

  $('btnRefresh').addEventListener('click', function () { refreshStatus(false, true); });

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
  window.Q = {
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
        if (msg.indexOf('还没配置') >= 0) {
          $('tbSub').textContent = '车况需填比亚迪账号（设置页填一次）· 蓝牙控车不受影响';
        } else if (!lastGoodBrief) {
          // 一次都没成功过 —— 没有"上一次成功时间"可显示，如实说还没取到
          $('tbSub').textContent = '尚未获取车况';
        }
        // 手动刷新失败 → 给一次明确反馈（静默轮询失败不打扰）
        if (lastManual) toast('车况刷新失败：' + msg, 'err');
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
        toast(nm + '：' + (r.note || '已下发'), 'ok');
        // ★ 3.14.23：控车执行完要看到"这一下真的生效了"，所以 2.5 秒后拉**实时**数据（fresh）
        setTimeout(function () { refreshStatus(true, true); }, 2500);
      } else {
        toast(nm + '失败：' + (r.detail || '未知原因'), 'err');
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
    /* 空调预约台账（下发 / 撤销 / 删除后原生都会推一份全量过来） */
    onAcBook: function (s) { renderAcBooks(s); },
    onHealth: function (s) {
      var r = json(s, {}) || {};
      var hint = $('cfgHint');
      busy($('btnSaveCfg'), false);
      if (r.ok) { hint.className = 'hint ok'; hint.textContent = '✓ 已保存，比亚迪云直连正常'; refreshStatus(false, true); }
      else { hint.className = 'hint err'; hint.textContent = '已保存，但连不上比亚迪云：' + (r.msg || '请核对账号/密码'); }
      loadKeepAlive();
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
        refreshStatus(false, true);
      } else {
        hint.className = 'hint err';
        hint.textContent = '⚠ ' + maskPlate(r.msg || '上传失败');
      }
      loadKeepAlive();
    },
    // ★ 本地化：诊断结果 —— 直接填进设置页的日志框，方便长按/点「复制全部」发出来
    onDiag: function (s) {
      var r = json(s, {}) || {};
      $('logBox').value = r.text || '（诊断没返回内容）';
      var b = $('btnDiag');
      b.disabled = false; b.textContent = '🔍 诊断（车况取不到时点它）';
      toast('诊断完成，结果在下方日志框里');
    },
    onBle: function (s) {
      var r = json(s, {}) || {};
      $$('.ctl').forEach(function (b) { b.classList.remove('busy'); });
      if (r.state) { renderBle(r.state); return; }
      if (r.ok) toast(r.msg || '蓝牙指令已执行', 'ok');
      else toast('蓝牙失败：' + (r.msg || '未知原因'), 'err');
      setTimeout(loadBle, 800);
    },
    onBleState: function (s) { renderBle(json(s, {}) || {}); },
    /* ★★★ 3.14.169：手动选车机的**核验结果**（原生 bleBind 在后台握手核验后推回来）。
       ok=true  → 已确认「这台就是你钥匙能开的车」；
       ok=false → 不是你的车，**绑定已被自动撤销**（回到选之前的状态）。 */
    onCarBindResult: function (s) {
      var r = json(s, {}) || {};
      if (r.ok && r.verified === false) {
        /* ★ 3.14.169：还没扫码授权钥匙 ⇒ 核验根本做不了，**绑定照常生效、不撤销**
           （否则会误报"不是你的车"，正好踩在用户最反感的"绑错车"上）。给恢复路径：扫码。 */
        toast('已选定这台 —— 还没扫码授权钥匙，暂时无法核验是不是你的车');
      } else if (r.ok) {
        toast('已绑定 —— 已验证是你的车', 'ok');
      } else {
        toast('这台不是你的车（钥匙核验没过），已取消这次选择', 'err');
      }
      loadBle();
    },
    /* ★ 2026-10-03：onKeySync（登录直下发结果回调）已随链路删除。 */
    // ★ 3.14.14：媒体蓝牙探测已随抑制功能一起移除
    /* ★ 3.14.0 扫码授权事件（原生 WatchQrService → 界面）；3.14.96 恢复 */
    onWatchQr: function (s) {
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
        /* ★★★ 3.14.107：扫码成功即告诉用户「你的车是哪种钥匙、走哪条路」——
           老钥匙车没有 dk 是正常的，不能再让用户以为必须看到 dk 才算成功。 */
        var famOk = r.family === 'legacy' ? '老钥匙（legacy）'
                  : (r.family === 'dk' ? 'DK 新钥匙' : '');
        $('wqSub').textContent = r.msg || '授权成功';
        $('wqHint').className = 'hint ok';
        $('wqHint').textContent = '✅ ' + (r.msg || '授权成功') + (r.dkFp ? '（dk ' + r.dkFp + '）' : '');
        toast(famOk
          ? ('授权成功：你的车是「' + famOk + '」，蓝牙已按对应方案配置')
          : '授权成功，蓝牙钥匙已写入本机', 'ok');
        setTimeout(function () { $('sheetWatchQr').hidden = true; loadBle(); }, 1800);
        return;
      }
      if (ph === 'fail' || r.ok === false) {
        $('wqSub').textContent = '授权未完成';
        $('wqHint').className = 'hint err';
        $('wqHint').textContent = '✗ ' + (r.msg || '未知原因');
        wqLog(r.msg || '');
        return;
      }
    },
    onKey: function (s) {
      var r = json(s, {}) || {};
      busy($('btnKeySync'), false);
      if (r.ok) { toast('钥匙已更新：' + (r.src || ''), 'ok'); loadBle(); }
      else toast('同步失败：' + (r.msg || '这个账号名下还没有钥匙'), 'err');
    },
    onLog: function (m) { appendBleLog(m); },
    onTheme: function () { applyTheme(localStorage.getItem(THEME_KEY) || 'system'); },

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
          $('cardsHint').textContent = cloudCards.length
            ? ('云端现有 ' + cloudCards.length + ' 张卡片。勾选后点「开启所选」即可补齐缺的。')
            : '云端还没有卡片。勾选后点「开启所选」，App 直接给你建好。';
        } else {
          cloudCards = null;
          cardsRender();
          $('cardsHint').textContent = r.msg || '读取失败';
        }
        return;
      }
      if (r.phase === 'step') {
        $('cardsHint').textContent = (r.total ? ('[' + r.done + '/' + r.total + '] ') : '') + (r.msg || '');
        if (r.topic) {
          var cb = document.querySelector('#cardList input[data-topic="' + r.topic + '"]');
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
      /* ★ 3.14.21：图片要铺满整张 hero 卡片（车机上卡片宽约 1200px），
         原来 400×280 的上限铺上去会明显发虚 → 提到 1280×720 / JPEG .82。
         并且**统一走 canvas 重绘**（废掉原来「小于 300KB 就直接存原图」的分支），
         保证输出尺寸可控、格式统一，避免小图被 object-fit:cover 拉糊。 */
      var img = new Image();
      img.onload = function() {
        try {
          var maxW = 1280, maxH = 720;
          var s = Math.min(maxW / img.width, maxH / img.height, 1);
          var c = document.createElement('canvas');
          c.width = Math.max(1, Math.round(img.width * s));
          c.height = Math.max(1, Math.round(img.height * s));
          c.getContext('2d').drawImage(img, 0, 0, c.width, c.height);
          doSaveCarImage(c.toDataURL('image/jpeg', .82));
        } catch (e) { toast('图片保存失败', 'err'); }
      };
      img.onerror = function() { toast('图片解析失败', 'err'); };
      img.src = dataUrl;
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

  /* ═══════════ 启动 ═══════════ */
  (function boot() {
    var saved = null;
    try { saved = localStorage.getItem(THEME_KEY); } catch (e) {}
    applyTheme(saved || 'system');
    showPage('home');
    // ★ 3.14.172：滑动条一律「长按才能拖」（防误触改值，用户反馈预约时间/阈值老被碰到）
    initRangeLocks();
    if (B) {
      toast('正在连接比亚迪云…');
      refreshStatus(false, true);
      setTimeout(loadBle, 900);
      // ★ 2026-09-29：首屏把「空调预约台账」读出来（之前约过的都还在本机）
      setTimeout(loadAcBooks, 1200);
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
    setInterval(function () {
      var p = document.querySelector('.nav-item.active');
      if (p && p.dataset.page === 'home') refreshStatus(true, false);   // 静默轮询吃本地缓存
    }, 5000);
    // ★ 3.14.14（用户报「UI 刷新太缓慢」）：蓝牙信号/状态改为原生推送（onBleState），
    //   这里再加一道 2 秒本机轮询兜底（bleState 只读本地静态变量，零开销、零网络）。
    setInterval(function () {
      try { renderBle(json(call('bleState'), {}) || {}); } catch (e) {}
    }, 2000);
  })();

})();
