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
  var APP_CHANGELOG = [
    { v: '3.15.83', items: [
      '【修复】设置页「关于 → 版本」与「更新日志」**冷启动后显示 `--` / 空白**（时好时坏）—— 根因：这两张卡在**设置页**，但填充它们的代码只挂在**账户页**的页面切换回调上；冷启动后直接点右上角 ⚙️ 进设置页（没先去账户页），就一直是占位符。',
      '现已把「版本号 + 更新日志」的填充逻辑独立出来，**账户页与设置页都会执行** ⇒ 只要打开设置页就必定显示当前版本与累计更新日志。'
    ]},
    { v: '3.15.82', items: [
      '【新增】「**高级设置**」：把 App 里所有**可现场调整**的参数，集中到一个面板里 —— 蓝牙扫描节奏（窗口/间隔/重建阈值）、连接与让路时长、CDM 关联、靠近/远离判定（趋势速率/迟滞）、运动与门控、云端命令超时/重试、日志与上报周期等，**共 49 项**，每项都附**中文说明**（它管什么、调大调小各有什么后果、单位与取值范围）。',
      '【用法】设置页「关于」卡片**标题连点 5 次**即可打开（隐藏入口，普通使用不会误触）。改动**当下生效、无需重启**；每项右侧「默认」可单独还原，底部「全部恢复默认」一键还原。⚠ 这些是排查/调试用的参数，改错可能让解锁/锁车不灵 —— 不确定就恢复默认。'
    ]},
    { v: '3.15.73', items: [
      '【新增】设置 → 自动化：新增「**非运动不锁车**」开关（默认关）。开启后，**离开自动锁车**前会先判断一次运动状态：**最近 1 秒内有运动**才执行；没有运动（例如手机被落在车里、你已走开）就**挡掉、不锁车**。只作用于自动锁车，手动点锁车不受影响。'
    ]},
    { v: '3.15.72', items: [
      '【优化】问题定位：上传日志会同时带上**车牌**与车机蓝牙标识，方便快速对应到具体车辆（仅在你点「上传日志」时随日志一起发送，不影响任何控车功能）。'
    ]},
    { v: '3.15.71', items: [
      '【修复·重要】**「锁车显示成功、车实际没锁」** —— 蓝牙联动锁车时，偶尔会把**上一步（熄火/关窗）的结果帧**误当成本次锁车成功：App 报「锁车✓」，锁车指令其实**根本没发出去**。现已修正判定：必须确认**本步已发出控制帧、且车机回显的动作码与本次一致**才算成功，否则如实上报、绝不虚报。',
      '【修复】手动选车（点「重新连接」后在列表里点「选它」）时，若核验未通过，**不再自动撤销**你的选择 —— 车继续绑着，只提示「这台可能用新协议，连不上就重选身边信号最强的那台」。',
      '【新增】**通知栏**（下拉展开）新增一行「常驻」状态，可直接看到系统级后台常驻（划掉后台也能被唤醒）是否已开启。'
    ]},
    { v: '3.15.69', items: [
      '【修复·重要】**「关后备箱」支持云端下发** —— 之前误判「云端没有关后备箱指令」（只能蓝牙，没连蓝牙就点不了）；核实官方云端本来就有该指令，现已补上：蓝牙不通时自动走云端。'
    ]},
    { v: '3.15.68', items: [
      '【调整】主页「后备箱」按钮恢复为**固定的「开后备箱」**（取消上一个版本的"一个按钮管开/关两态"）。',
      '【新增】支持**电动尾门**的车型，控车区的「闪灯」按钮会变成**「关后备箱」** —— 一键关尾门；不支持电动尾门的车型，「闪灯」保持闪灯。'
    ]},
    { v: '3.15.67', items: [
      '【修复·重要】部分车型（如仰望 U8）「蓝牙钥匙已就绪、却一直"找不到车"」—— 根因是**车机的蓝牙广播地址会变**（随机地址），而 App 一直在按固定地址找车。现改为按车机广播里的**真身**认车，并把连接地址自动跟随到它当前实际地址。',
      '【修复·重要】补齐对新车机**第二套蓝牙服务（00003008 系）**的识别：扫描列表、绑定、连接通道都认它。',
      '【改进】新增**未识别蓝牙设备的广播采样**（限频），遇到"扫不到车"的车型时能留下证据、便于继续定位。'
    ]},
    { v: '3.15.66', items: [
      '【修复·重要】蓝牙控车（近车解锁 / 上锁 / 熄火）偶发失败、要等云端兜底 —— 修复了蓝牙认证的**重试策略**：以前遇到车机不回应时会反复重发「同一帧」，等于白等；现在改为**主动重新握手、取得车机新挑战再认证**，直连成功率更高、更少回落到云端。'
    ]},
    { v: '3.15.65', items: [
      '【新增】登录账户失败、蓝牙控车失败 → **自动上传日志**（帮助更快定位问题）。'
    ]},
    { v: '3.15.64', items: [
      '【重要·建议更新】更新检测 / 安装包下载 / 日志上传全部迁到**独立云服务器**（IPv4+IPv6 全覆盖）——彻底解决「部分 WiFi 一直收不到更新、下载失败」的问题，更新更快更稳。'
    ]},
    { v: '3.15.63', items: [
      '【修复·重要】很多用户一直收不到「有新版本」提示 —— 更新检测原来只走家用 IPv6 通道，纯 IPv4 的 WiFi 连不上；现改为走独立的 HTTPS 静态通道（IPv4 全覆盖），更新检测与下载都更稳更快。'
    ]},
    { v: '3.15.62', items: [
      '【新增】主页「后备箱」按钮：支持电动尾门的车型可一键开关——关着显示「开尾箱」、开着显示「关尾箱」，一个按钮管两种动作；非电动尾门车型仍只「开尾箱」。',
      '【新增】锁车联动恢复「熄火候选」选项（部分车型只有发关空调才能熄火）—— 默认不勾，所有车型都显示。'
    ]},
    { v: '3.15.61', items: [
      '【改进】设置页「更新日志」改为**累计版本历史**：每次更新都记在这里，最新在最上面、最旧在最下面。'
    ]},
    { v: '3.15.60', items: [
      '【修复】车况「车窗」：车机未上报（值 -1）时按「关闭」显示；只有确认开着才显示开启。'
    ]},
    { v: '3.15.59', items: [
      '【修复】车况「车窗」误报「4 扇开启」—— 车机未上报窗户状态时，不再当成开启。'
    ]},
    { v: '3.15.58', items: [
      '【调整】省电提醒精简为一句：「App 在前台最耗电，清理后台最省电」。'
    ]},
    { v: '3.15.57', items: [
      '【新增】设置页加省电提醒红字：前台最耗电、放后台/清理后台最省电。'
    ]},
    { v: '3.15.56', items: [
      '【新增】设置页「更新日志」卡 —— 更新内容随时可查、离线可看。',
      '【调整】更新提示只提醒一次，装好之后不再反复弹。'
    ]},
    { v: '3.15.55', items: [
      '【重要·用法变了】控车不再需要扫码授权：打开「账户」页，填比亚迪账号 + 登录密码 + 控制密码登录，App 自动识别你的车、自动取蓝牙钥匙。老用户升级后请务必用账号登录一次。',
      '【修复】部分车「能看不能控」（点控车报 246 云服务未开通）—— 按你当前这辆车自动校正，不再被拒。',
      '【修复】控制密码误报「密码错误」—— 登录时密码处理方式不对，已修。',
      '【修复】控车成功 / 失败不进通知栏 —— 通知被系统整条丢弃，已修。',
      '【修复】蓝牙已连上却显示未连接 / 一直转圈 —— 判定改为看实际连接。',
      '【修复】App 划掉后台再打开会自己锁车 / 解锁 —— 已修，不再乱动。',
      '【修复】云端解锁成功却显示失败 —— 状态改为「未确认」，不再冤枉成失败。',
      '【新增】空调开 / 关改走蓝牙直控（以前只能云端，界面显示蓝牙却控不了）。',
      '【新增】控车前先看车况：车辆行驶中一律拒绝远程控制；已锁 / 已解锁自动跳过；后备箱开着时不锁车。',
      '【新增】自动控车走完 5 秒后用云端复核一次（只补没成功的）。',
      '【新增】登录做成四步可见：①登录账号 ②判定车主/授权账户 ③取车架号 ④取蓝牙钥匙；四步走完按钮才变「退出登录」。',
      '【新增】一键退出账户：清账号与会话，但不动你的蓝牙钥匙和车机绑定。',
      '【新增】音效库：内置 45 种合成音效，也支持自定义上传。',
      '【新增】历史版本回退入口：可下载 3.14.184（扫码授权版）。',
      '【调整】靠近 / 远离判定升级：阈值方案固定生效，另给「解锁趋势」「离开趋势」两个可选开关。',
      '【调整】界面重整：底部导航=车辆 / 蓝牙 / 行程 / 账户，设置挪到右上角；纯电车自动隐藏燃油类数据；首页左空调右充电，充电只显示「正在充电 X 时 X 分」或「未充电」。',
      '【省电·隐私】未登录 / 退出账户后不进行任何联网；上传日志区分机型与车机 MAC，车架号脱敏。',
      '不强制更新：点「稍后再说」不再打扰，不更新也能继续用。'
    ]},
    { v: '3.15.54', items: [
      '【调整】首页充电条时长改短格式（X 时 X 分），不再挤占左边的空调显示。'
    ]},
    { v: '3.15.53', items: [
      '【调整】剩余充电时长挪到首页充电条上（正在充电 + 时长），车况详情不再单列。'
    ]},
    { v: '3.15.52', items: [
      '【调整】充电显示去冗余：只显示「正在充电 / 未充电」，剩余时间按「X 时 X 分」显示，不再重复。'
    ]},
    { v: '3.15.51', items: [
      '【新增】设置页耗电分析卡；胎压卡移到车辆详情上方；音效卡 / 保活卡默认折叠。',
      '【调整】首页第一卡左空调右充电；车况 5 秒自动刷新、蓝牙前台 1 秒扫描。'
    ]}
  ];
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
    try { if (id === 'ble') loadBle(); } catch (e) { warn('loadBle', e); }
    try { if (id === 'trips') { renderTrips(); maybeLoadEnergy(false); } } catch (e) { warn('renderTrips', e); }
    /* ★★★ 3.15.31：页面拆分 ——
       · 账户页（底部第 4 格）：账号登录 / 小爱卡片 / 操作日志；
       · 设置页（顶栏 ⚙️ 进入）：自定义音效 / 自动化 / 自动控车 / 保活。
       各页只加载自己那部分，避免进来就全量读一遍。 */
    try { if (id === 'account') { loadConfig(); loadCmdLog(); cardsInit(); } } catch (e) { warn('loadConfig/loadCmdLog', e); }
    /* ★★★ 3.15.83：设置页也要填「关于」版本号 + 「更新日志」——
       这两张卡在设置页（page-settings），而填充代码原本只挂账户页分支。 */
    try { if (id === 'settings') { renderAboutChangelog(); loadKeepAlive(); loadSounds(); } } catch (e) { warn('loadKeepAlive/loadSounds', e); }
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
    $('carName').textContent = carNameOv() || cleanModel(b.model) || 'BYD 控车';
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
    var onlineKnown = (b.online_known != null) ? (b.online_known === true) : (b.online != null);
    var online = b.online === true;
    if (!onlineKnown) setPill('pillOnline', '', '--', false);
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
      /* ★★★ 3.15.59（车「PLATE_1004 / 秦L」实测：窗全关却显示「4 扇开启」）：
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
    syncTrunkBtns(b);   // ★ 3.15.68：后备箱位固定「开后备箱」；支持电动尾门时闪灯位变「关后备箱」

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
    //   三态如实显示：true=已启动 / false=已熄火 / 其余（接口没给）='--'，不编数据。
    setKV('kvPower',
      b.engine_on === true ? '已启动' : (b.engine_on === false ? '已熄火' : '--'),
      b.engine_on === true ? 'warn' : '');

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

  /* ★★★ 3.15.68（用户 2026-10-11）：**取消** 3.15.62 的「一个后备箱按钮开/关两态」。
     现在的规则：
       · `#btnTrunk`（后备箱位）—— **固定「开后备箱」**，永远只发 trunk_open，不再随车况变身。
       · `#btnFlash`（闪灯位）—— 判据同前：原生能力表（getLatestConfig functionNo 10020003）
            ⇒ 车况字段 power_trunk === true 表示该车支持电动尾门（能关）：
              支持 → 这一位变成「关后备箱」发 trunk_close；
              不支持 / 能力未知 → 保持「闪灯」发 flash（非电动尾门靠人手动关，
              不能瞎给一个"关"按钮；车况没到手时也先按闪灯显示，拿到再切）。
     ⚠ 关后备箱只有蓝牙通道（云端无此指令）；没连蓝牙时点"关"会失败，由上层如实提示。 */
  // 两个按钮位的 svg 内容（与 index.html 初始值一致，运行期整块换）
  var SVG_TRUNK_OPEN =
    '<path d="M3.8 15V11.3l4.4-1.2 2.4-2.7h4.4l5.2 3.5V15z"/>' +
    '<path d="M6 15a1.9 1.9 0 0 0 3.8 0"/><path d="M14.6 15a1.9 1.9 0 0 0 3.8 0"/>' +
    '<path d="M18.2 9.3 19.4 7.1 20.9 8.2"/>';
  var SVG_TRUNK_CLOSE =
    '<path d="M3.8 15V11.3l4.4-1.2 2.4-2.7h4.4l5.2 3.5V15z"/>' +
    '<path d="M6 15a1.9 1.9 0 0 0 3.8 0"/><path d="M14.6 15a1.9 1.9 0 0 0 3.8 0"/>' +
    '<path d="M16.9 7.2 18.6 8.9 20.3 7.2"/>';
  var SVG_FLASH =
    '<ellipse cx="7.2" cy="12" rx="3.4" ry="5"/>' +
    '<path d="M13.4 9.6h4.2"/><path d="M13.4 12h6"/><path d="M13.4 14.4h4.2"/>';

  function setCtl(btn, act, txt, svgInner) {
    if (!btn) return;
    if (btn.dataset.act !== act) btn.dataset.act = act;
    var lbl = btn.querySelector('.ctl-t');
    if (lbl && lbl.textContent !== txt) lbl.textContent = txt;
    var svg = btn.querySelector('.ctl-svg');
    if (svg && svgInner && svg.dataset.k !== act) { svg.innerHTML = svgInner; svg.dataset.k = act; }
  }

  function syncTrunkBtns(b) {
    var pt = (b && b.power_trunk === true);
    // 后备箱位：固定「开后备箱」
    setCtl($('btnTrunk'), 'trunk_open', '开后备箱', SVG_TRUNK_OPEN);
    // 闪灯位：支持电动尾门 → 「关后备箱」，否则「闪灯」
    if (pt) setCtl($('btnFlash'), 'trunk_close', '关后备箱', SVG_TRUNK_CLOSE);
    else setCtl($('btnFlash'), 'flash', '闪灯', SVG_FLASH);
  }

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
      /* ★★★ 3.15.19（#230，用户 2026-10-10「云端解锁其实是成功的，但状态返回显示的是失败」）：
         台账结果**三态**，不再是二态 ——
           · ok=true            → 成功（绿）；
           · ok=false+uncertain → **未确认**（黄）＝ 指令已下发、只是没等到车端执行确认；
           · ok=false           → 真失败（红）。
         `uncertain` 由原生侧写入（CmdLogStore.Item.uncertain）：
           云端链路 = 「已受理但 remoteControlResult 没回终态」；
           蓝牙链路 = 「指令已发出、车机未回执」的幂等静默（如非锁车态点启动）。
         老记录没有这个键 ⇒ unc=false ⇒ 还是走原来的红/绿，不影响历史台账。 */
      var unc = (it.ok !== true) && (it.uncertain === true);
      var row = document.createElement('div');
      row.className = 'cmdlog-row' + (it.ok ? '' : (unc ? ' unc' : ' bad'));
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
          '<span class="cl-res">' + (it.ok ? '成功' : (unc ? '未确认' : '失败')) + '</span>' +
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
  var PROX_CN = {
    near: '已靠近', far: '已远离', unknown: '安全区域',
    '靠近': '已靠近', '远离': '已远离', '未知': '安全区域', '安全区域': '安全区域'
  };

  /* ═══ ★★★ 2026-10-11（用户要求「恢复扫码入口」）：扫码授权（App 内闭环）═══
     3.15.13 删掉的这块已整体恢复：`wqLines` / `wqLog()` / `openWatchQr()`（出码弹层）
     + `#btnKeySync` 处理器 + `#btnWqCancel` / `#btnWqRetry` 绑定 + `window.Q.onWatchQr` 回调。
     与「登录直取」并存 —— 它是第二条拿钥匙路径（DK 车 / 挖不到车主号时的兜底）。 */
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

  /* ★★★ 3.14.180：把最近一次蓝牙状态留一份 —— 给「扫码授权钥匙」按钮判断
     「钥匙到底就绪没有」用（只有"本地还有旧会话"是不够的，见 btnKeySync）。
     ⚠ 赋值点在 renderBle 开头 —— boot 里那条 2 秒轮询是直接调 renderBle 的。 */
  var lastBleSt = null;

  function loadBle() {
    var st = json(call('bleState'), {}) || {};
    renderBle(st);
    renderSound(st);
  }

  /* ★ 2026-10-03：「零扫码同步」入口已删除 —— 蓝牙钥匙唯一来源 = 扫码授权。
     与之配套的渲染函数、点击绑定、结果回调一并不再存在。 */


  /* ★★★ 3.15.6（用户 2026-10-09：「前端应该做个稳定态判断」）：
     控制区那个通道标签（#chanTag，显示「蓝牙优先 / 云端」）**一直来回跳**的修法。

     为什么会跳：renderBle 挂在原生 onBleState 上，而原生扫描主循环**每 200ms** 就
     pushState → push("onBleState", bleState())，每次都重算一遍 channel；而 channel 的
     判定源是**瞬态量**（`GattProbe.isConnected() && RSSI 读到有效值`）⇒ 采样一抖，
     标签就翻一次 ⇒ 肉眼看到高频来回跳。

     ⚠ 这里**只做「显示」的稳定态判断**，绝不改任何路由判定 ——
        点下去走蓝牙还是走云端，仍由原生 cmd() 独立决定，两边互不污染。

     判据：新值必须**连续保持 [CHAN_STABLE_MS] 毫秒**（期间一次都不能翻回去）才允许切换。
     抖动（翻一两次就回去）被吞掉；真实的长时变化仍会反映，最多滞后 CHAN_STABLE_MS。
     首次加载立即采用，不等。 */
  var CHAN_STABLE_MS = 2000;
  var chanShown = null;        // 当前"已坐实"、真正显示出来的值
  var chanCand = null;         // 正在观察的候选值
  var chanCandSince = 0;       // 候选值**本轮连续**出现的起始时刻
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

  function renderBle(st) {
    /* ★★★ 3.14.180：留一份最近状态给「扫码授权钥匙」按钮判断钥匙是否就绪。
       ⚠ 必须放这里（不能只在 loadBle 里存）—— boot 里还有一条 2 秒轮询直接调
       renderBle，走不到 loadBle，放那儿会一直是老数据。 */
    lastBleSt = st;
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
      // ★★★ 3.15.6：过一道「稳定态」—— 连续 CHAN_STABLE_MS 都是同一方向才真正切换显示。
      isBle = stableChannel(isBle, Date.now());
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
    /* ★★★ 3.14.177（用户 2026-10-08：「信号球上面的已连接变成已远离 / 已接近 / 安全区域，
       然后就可以去掉当前状态这个了」）：环形里的文字改说**靠近判定结果**。
       · 文案表就是 [PROX_CN]（已靠近 / 已远离 / 安全区域），与原来「当前状态」那一行同源 ——
         等于把那行搬到这里，原来那行（#bleStateTxt）删掉，不再重复说两遍。
       · 连接与否**不会丢**：圆环的 .on 视觉 + 下方「立即连接 / 已连接」按钮仍在表达它。
       · 老版本原生不带 state 时兜底「安全区域」（与 PROX_CN 的 UNKNOWN 口径一致）。 */
    $('bleRingTxt').textContent = PROX_CN[st.state] || st.state || '安全区域';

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
    $('bleMac').textContent = st.mac || '未指定车机';
    /* ★ 3.14.195：空态文案从「未指定车机（扫码授权后会自动绑定）」精简为「未指定车机」——
       两行两列布局下右列只剩 ~1/3 卡宽，18 字会被省略号截成「未指定车机（扫码授…」这种
       半句话（真渲染实测）。绑定引导在卡片下方「扫码授权钥匙」按钮 + 说明里已有，不丢信息。 */
    /* ★★★ 3.14.194（用户 2026-10-09：「我得知道他是不是在运动状态。蓝牙那个界面它得显示」）：
       运动状态 —— 「走远自动锁车」「省电休眠」都吃这个量，摆在这里与信号并排看最直观。
       st.motionOk === false ⇒ 本机根本没有「显著运动」传感器（省电休眠永不启用），必须说清，
       否则用户会以为"静止了怎么还不停"是 bug。老版本原生不带这两个字段 ⇒ 兜底当成正常。 */
    var _mo = $('bleMotion');
    if (_mo) {
      /* ★ 3.14.195：改两行两列后「运动」已是独立标签（.ble-info-k），值只写状态本身，
         不再自带「运动：」前缀（否则会显示成「运动 运动：静止」）。
         ★★★ 3.14.196（用户：「**通知栏和前端显示都要同步跟上。不然用户以为这个检测不灵敏。**」）：
         把「运动 → 扫描」这条链**显示出来**，四档（值要短，左列只有约 6 个字的位置）：
           运动中        → 「运动中」
           静止倒计时    → 「静止 Ns 后停扫」（原生给 motionLeftMs，一眼看出"检测在工作"）
           已停扫描      → 「静止·已停扫描」（省电档，有信号才怪 —— 用户就不会以为坏了）
           无传感器      → 「本机不支持」（不按运动停扫描） */
      if (st.motionOk === false) {
        _mo.textContent = '本机不支持';
      } else if (st.moving) {
        _mo.textContent = '运动中';
      } else if (st.sleeping) {
        _mo.textContent = '静止·已停扫描';
      } else {
        var _l = Math.max(0, Math.round((Number(st.motionLeftMs) || 0) / 1000));
        _mo.textContent = '静止 ' + _l + 's 后停扫';
      }
    }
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
    // ★★★ 3.14.177：原来这里往「当前状态」那一行（#bleStateTxt）写靠近文案；
    //   用户要求把状态搬到信号球上、把那行去掉 ⇒ 赋值已上移到 [bleRingTxt]（见上文）。
    //   ⚠ `#bleStateTxt` 元素已从 HTML 删除，这里**不能再写** —— 否则 $('bleStateTxt')
    //     返回 null，`.textContent =` 直接抛 TypeError，把 renderBle 后半段（钥匙状态 /
    //     协议族 / 手机号区显隐）整段打断。这是本次改动最容易踩的坑。

    // ★ 3.14.6 修复「距离尺标反」：轨道左端=近、右端=远（跟下方"近中远"刻度一致）。
    //   旧公式 (rssi+100)/70 把**强信号画到右端**（远），进入/离开标记位置也跟着全反。
    //   新公式：-30dBm（贴脸）→ 0%（最左=近），-100dBm（远）→ 100%（最右=远）。
    var rssi = _rv;   // ★ 3.14.26：尺标也跟平均值走（原来吃瞬时值，指针乱跳）
    var pct = Math.max(0, Math.min(100, (-30 - rssi) / 70 * 100));
    $('rulerFill').style.left = pct + '%';

    /* ★★★ 3.15.22（#235）：**距离尺上的「进入 / 离开」两个刻度标记还原**
       —— 3.15.7 随阈值判定一起删掉，这次阈值方案回来了，标记就一起还原。
       公式与 [rulerFill] 同源：-30dBm→0%（近/左）、-100dBm→100%（远/右）。
       ⇒ 进入阈值（默认 -70）落在 57%、离开阈值（默认 -80）落在 71%：**左=进入、右=离开**，语义正确
         （3.14.6 专门修过的"标反"就是这条）。拖动滑条时随下一帧推送实时移动。
       ★ 3.15.49：判定方案二选一取消 ⇒ 两标记**恒显示**（阈值永远生效，无需按模式显隐）。 */
    var enM = Number((st.rssiEnter != null) ? st.rssiEnter : -70);
    var exM = Number((st.rssiExit != null) ? st.rssiExit : -80);
    var rmEnter = $('rulerEnter'), rmExit = $('rulerExit');
    if (rmEnter) rmEnter.style.left = Math.max(0, Math.min(100, (-30 - enM) / 70 * 100)) + '%';
    if (rmExit)  rmExit.style.left  = Math.max(0, Math.min(100, (-30 - exM) / 70 * 100)) + '%';

    /* ★★★ 3.15.49（用户 2026-10-11「两个卡片合二为一」）：判定方案二选一**已取消** ——
       阈值方案三参数（进入/离开阈值、去抖次数）常显；趋势判定改为两枚可选开关叠加。
       回显全部走 [setRange]：它内部会跳过「用户正拖着的那一根」（dataset.dragging）——
       直接 `$('rgEnter').value = ...` 会让手柄在拖动中被原生推来的旧值盖回去（3.14.178 的坑）。 */
    setRange('rgEnter', (st.rssiEnter != null) ? st.rssiEnter : -70, 'lbEnter');
    setRange('rgExit', (st.rssiExit != null) ? st.rssiExit : -80, 'lbExit');
    setRange('rgDeb', (st.debounceCount != null) ? st.debounceCount : 5, 'lbDeb');
    var swTU = $('swTrendUnlock'), swTL = $('swTrendLeave');
    if (swTU) swTU.classList.toggle('on', !!st.trendUnlock);
    if (swTL) swTL.classList.toggle('on', !!st.trendLeave);

    $('swNear').classList.toggle('on', !!st.autoNear);
    $('swFar').classList.toggle('on', !!st.autoFar);
    /* ★ 3.15.73（用户「非运动状态下禁止锁车」）：「非运动不锁车」开关回显（字段 lockNeedMotion）。 */
    var swNM = $('swNeedMotion');
    if (swNM) swNM.classList.toggle('on', !!st.lockNeedMotion);
    $('swKeeper').classList.toggle('on', !!st.running);
    /* ★★★ 3.14.177：【锁车动作】多选回显（3.14.150 那个单开关 #swLockChain 已换成复选框组）。
       后端 bleStatus 给 `lockSteps` = 逗号分隔的**已选步骤**（不含恒选的 lock），
       例如 `"off,windows"`（3.14.194 起关空调已移出联动链）；空串 = 只锁车。
       老版本原生没有这个字段 ⇒ 回落旧布尔 `lockChain`（!== false 视为开 = 三个全勾），两代兼容。 */
    renderLockSteps(st);

    /* ★ 3.15.17（#228）：原「锁车失败告警音」开关回显（swLockAlarmSound /
       setLockAlarmSoundHint）已删除 —— 该开关连同整条锁车告警链路一起移除。 */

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
       号码本身仍会被 LegacyBleFrames 的 uid 候选链使用（已存的 / 扫码头 / 云端下发的）。 */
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
    // ★★★ 3.15.13（用户：「去掉扫码授权」）：原来这里在"钥匙没就绪"时会**自动弹出扫码授权窗**；
    //   现在改成**静默**触发一次本地直连准备（挖车主手机号 + 取蓝牙密码），
    //   不弹窗、不打断 —— 成功只落日志；失败的原因由 onLegacyPrepare 回调按需提示。
    try {
      var st0 = lastBleSt || {};
      if (!st0.keyReady) { try { call('legacyPrepare'); } catch (e2) {} }
    } catch (e) {}
  });
  $('btnBleDisc').addEventListener('click', function () {
    toast('已停止蓝牙守护'); call('keeperStop'); setTimeout(loadBle, 600);
  });

  /* ★★★ 3.14.179（用户 2026-10-08：「输入手机号码兜底的那个。输入框取消吧。」）：
     原「老钥匙手机号」保存按钮 handler 已随界面整块删除。
     ⚠ 原生 saveConfig 的 `ble_phone` 处理、[LegacyBleFrames] 的 uid 候选链**保持不变** ——
       老用户此前手填过的号码继续生效，只是界面不再提供修改入口。 */

  /* ★★★ 3.15.49（用户 2026-10-11「趋势做成可选、阈值不可取消；两个卡片合二为一；去掉趋势
     防抖条与所有趋势描述」）：**判定方案二选一已取消** —— 阈值方案三参数常显；趋势判定改为
     两枚**可选开关**叠加在阈值之上：
       · 解锁趋势判定（串联）→ `setTrendUnlock`（阈值达标 ∧ 趋势递增，才解锁）；
       · 离开趋势判定（并联）→ `setTrendLeave`（阈值达标 ∨ 趋势递减，任一成立即锁车）。
     两开关默认关 ⇒ 行为 = 3.15.6 阈值方案。判定侧每轮现读 ⇒ 改了下一轮即生效、不用重启。
     ── 阈值三条滑条（长按 0.35s 才能拖；松手且真改过才 change）──
       · 进入阈值 rgEnter（-90~-30，默认 -70）→ `setRssiEnter`
       · 离开阈值 rgExit （-100~-40，默认 -80）→ `setRssiExit`
       · 去抖次数 rgDeb  （3~15，默认 5）      → `setDebounceCount`
     ⚠ 回显一律走 [setRange]（被 `dataset.dragging` 保护，拖动中不会被推来的旧值盖回）。 */
  (function () {
    /* [元素 id, 标签 id, 桥方法名, 单位后缀] */
    [['rgEnter', 'lbEnter', 'setRssiEnter',     ' dBm'],
     ['rgExit',  'lbExit',  'setRssiExit',      ' dBm'],
     ['rgDeb',   'lbDeb',   'setDebounceCount', ' 次']].forEach(function (p) {
      var inp = $(p[0]);
      if (!inp) return;
      inp.addEventListener('input', function () {
        var el = $(p[1]); if (el) el.textContent = inp.value;
      });
      inp.addEventListener('change', function () {
        call(p[2], inp.value);
        toast('已保存：' + inp.value + p[3], 'ok');
      });
    });
    /* ★ 3.15.49：两个趋势开关（点击切换 + 落盘 + 回显） */
    [['swTrendUnlock', 'setTrendUnlock', '解锁趋势判定'],
     ['swTrendLeave',  'setTrendLeave',  '离开趋势判定']].forEach(function (p) {
      var sw = $(p[0]);
      if (!sw) return;
      sw.addEventListener('click', function () {
        var on = !sw.classList.contains('on');
        sw.classList.toggle('on', on);
        call(p[1], on ? '1' : '0');
        toast(p[2] + (on ? '：已开启' : '：已关闭'), 'ok');
      });
    });
  })();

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

  /** 回显：st.lockSteps（字符串）优先；老版本原生给不了 ⇒ 退回旧布尔 lockChain。 */
  function renderLockSteps(st) {
    var raw;
    if (st && typeof st.lockSteps === 'string') raw = st.lockSteps;
    // ★ 3.14.194：默认值同步去掉 ac_off（联动改为「熄火 → 关车窗 → 锁车」三联动）。
    else raw = (st && st.lockChain === false) ? '' : 'off,windows';
    var sel = String(raw).split(',').map(function (s) { return s.trim(); }).filter(Boolean);
    $$('#lockSteps input[type=checkbox]').forEach(function (x) {
      var s = x.getAttribute('data-step');
      if (s === 'lock') { x.checked = true; return; }   // 必选：永远勾上
      x.checked = sel.indexOf(s) >= 0;
    });
    setLockChainHint(sel);
  }

  /* 说明文案 —— 三种状态（全不选 / 部分选 / 全选）共用一份，避免文案漂移。
     （函数声明会提升，renderBle 里可以安全调用到。）
     ★★★ 3.15.62（用户 2026-10-11「部分车型熄火命令执行不了，只有关空调才能熄火 ——
       恢复关空调那个选项，名称改成熄火候选，默认不勾、所有车型都显示」）：
       `ac_off` **重新纳入**联动链，显示名 = 「熄火候选」（底层实际下发仍是关空调命令）。
       位置固定在「熄火」之后、「关车窗」之前 —— 与三通道执行顺序一致。 */
  var LOCK_STEP_CN = { ac_off: '熄火候选', off: '熄火', windows: '关车窗' };
  /* ★ 3.15.62：可选项列表加回 ac_off —— 与原生 LOCK_STEP_ALL 严格一致（顺序即执行顺序）。 */
  var LOCK_STEP_OPT = ['off', 'ac_off', 'windows'];
  function setLockChainHint(steps) {
    var el = $('lockChainHint');
    if (!el) return;
    el.className = 'hint';
    var on = LOCK_STEP_OPT.filter(function (s) {
      return steps.indexOf(s) >= 0;
    });
    el.textContent = on.length
      ? ('上锁 = ' + on.map(function (s) { return LOCK_STEP_CN[s]; }).join(' → ') +
         ' → 锁车　（蓝牙 / 云端 / 小爱语音三条通道都照这份设置执行）')
      : '上锁只发一条锁车指令，不熄火 / 不关车窗';
  }

  /* 勾选/取消 → 立刻落盘 + 刷新说明。锁车那枚 disabled，浏览器不会给它发 change。 */
  $$('#lockSteps input[type=checkbox]').forEach(function (x) {
    x.addEventListener('change', function () {
      if (x.disabled) return;
      var sel = lockStepsSel();
      haptic(sel.length ? 'light' : 'medium');
      call('setLockSteps', sel.join(','));
      setLockChainHint(sel);
      toast(sel.length
        ? ('锁车动作已更新：' + sel.map(function (s) { return LOCK_STEP_CN[s]; }).join(' + ') + ' + 锁车')
        : '锁车动作已更新：只锁车', 'ok');
    });
  });

  /* ★ 3.15.17（#228，用户 2026-10-10「删除上锁失败警告」）：
     原「锁车失败告警音」开关（#swLockAlarmSound 监听 + setLockAlarmSoundHint）整块删除 ——
     对应的设置行已从 index.html 移除，留着监听会在元素缺失时抛 TypeError。
     随之消失的还有原生那条「上锁后 60 秒云端复核 → 没锁上就循环响铃 + 通知栏告警」链路
     （见 BleScanService）：车机上报有滞后，复核会把"其实锁上了"误判成没锁上。
     锁车结果照旧进控制台账、照旧在通知栏/日志里显示。 */

  [['swNear', 'setAutoNear'], ['swFar', 'setAutoFar']].forEach(function (p) {
    $(p[0]).addEventListener('click', function () {
      var on = !this.classList.contains('on');
      this.classList.toggle('on', on);
      haptic(on ? 'light' : 'medium');
      call(p[1], on ? '1' : '0');
    });
  });
  /* ★ 3.15.73（用户「非运动状态下禁止锁车」）：「非运动不锁车」开关（默认关）。
     开启 = 离开自动锁车前要求 1 秒内有运动，静止则挡掉不锁车；原生侧见 BleRuntime.LOCK_NEED_MOTION。 */
  var swNM = $('swNeedMotion');
  if (swNM) swNM.addEventListener('click', function () {
    var on = !this.classList.contains('on');
    this.classList.toggle('on', on);
    haptic(on ? 'light' : 'medium');
    call('setLockNeedMotion', on ? '1' : '0');
  });
  $('swKeeper').addEventListener('click', function () {
    var on = !this.classList.contains('on');
    this.classList.toggle('on', on);
    haptic(on ? 'light' : 'medium');
    if (on) call('keeperStart'); else call('keeperStop');
  });

  /* ★★★ 3.15.78（用户 2026-10-11）：「CDM 能不能检查，做个（状态）检查的按钮也可以。」
     系统级唤醒（CDM）面板：只读检查 + 手动重新关联。
     自动弹框失败满 3 次会永久停手（见 CarCompanion.canAutoAsk），这里是唯一的重来入口。 */
  (function initCdmSheet() {
    var open = $('btnCdmDiag');
    if (!open) return;
    open.addEventListener('click', function () {
      $('cdmText').textContent = '读取中…';
      $('sheetCdm').hidden = false;
      call('companionDiag');
    });
    $('btnCdmClose').addEventListener('click', function () { $('sheetCdm').hidden = true; });
    $('btnCdmRefresh').addEventListener('click', function () {
      $('cdmText').textContent = '读取中…';
      call('companionDiag');
    });
    $('btnCdmAssoc').addEventListener('click', function () {
      $('sheetCdm').hidden = true;   // 先收起本面板，让系统关联框（含让路断连）露出来
      toast('已断开车机让路，请在系统框里选车机（列表要等几秒才刷出来）');
      call('companionAssoc');
    });
  })();

  /* ★★★ 2026-10-11（用户要求「恢复扫码入口」）：扫码授权按钮绑定。
     有会话 → 静默刷新（免再扫）；无会话 → 弹授权窗口让用户用官方 App 扫一次。
     这是「登录直取」之外的第二条拿钥匙路径（DK 车 / 挖不到车主号时的兜底）。 */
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

  /* ═══════════ 自定义控车音效（★ 3.15.17 / #229）═══════════
     槽位 = 「听感动作组 × 成败」，与原生 ActionFeedback.SOUND_KEYS 一一对应
     （改这里必须同步改 Kotlin 那一份，否则 pickSound 会拒收）。
     存储/优先级全在原生侧（拷进私有目录、自定义优先、坏了回落官方音），
     前端只做三件事：回显 / 选文件 / 还原。
     ⚠ call('pickSound') 是**同步阻塞**的（原生 latch 等系统选择器返回，最长 120 秒），
       与「长按车图换背景图」的 pickImage 同一套模型 —— 期间页面不响应属于正常。 */
  /* ═══════════ 自定义控车音效（★ 3.15.17 / #229；★ 3.15.32 扩成「音效库」）═══════════
     槽位 = 「听感动作组 × 成败」，与原生 ActionFeedback.SOUND_KEYS 一一对应（16 个）。
     每个槽位三选一：
       · 官方音（比亚迪原声，默认）
       · 内置音（★ 3.15.32 新增：45 种随包发布的合成音，清单见原生 ActionFeedback.BUILTIN）
       · 自定义（从手机里选一段音频，原生拷进私有目录）
     存储与优先级全在原生侧：**自定义 > 内置 > 官方**；前端只做回显 / 选音 / 试听 / 还原。
     ⚠ call('pickSound') 是**同步阻塞**的（原生 latch 等系统选择器返回，最长 120 秒）；
       试听 previewSound、选内置 pickBuiltin 都是立即返回。 */
  var SND_SLOTS = [
    ['unlock', '解锁'], ['lock', '锁车'], ['windows', '关车窗'], ['find', '寻车 / 闪灯'],
    ['engine', '启动 / 熄火'], ['ac', '空调'], ['trunk', '后备箱'], ['other', '其它动作']
  ];
  var SND_SLOT_CN = {};
  SND_SLOTS.forEach(function (s) { SND_SLOT_CN[s[0]] = s[1]; });
  var sndState = {};      // 槽位键 → {mode,custom,builtin,builtinName}
  var sndLib = null;      // 内置音效清单 [{id,name}]（null = 还没拉过）
  var sndEditKey = '';    // 音效库面板当前编辑的槽位键

  function sndModeLabel(st) {
    if (!st) return '官方';
    if (st.mode === 'custom') return '自定义';
    if (st.mode === 'builtin') return (st.builtinName || '内置');
    return '官方';
  }
  function sndBtn(key, kind) {
    var st = sndState[key] || {};
    var on = st.mode && st.mode !== 'official';
    return '<button class="mini-btn snd-btn' + (on ? ' on' : '') + '" data-snd="' + key + '">'
      + (kind === 'ok' ? '成功' : '失败') + '：' + sndModeLabel(st) + '</button>';
  }
  function renderSounds() {
    var box = $('sndList');
    if (!box) return;
    var html = '';
    for (var i = 0; i < SND_SLOTS.length; i++) {
      var s = SND_SLOTS[i];
      html += '<div class="snd-row"><span class="snd-k">' + s[1] + '</span>'
        + sndBtn(s[0] + '_ok', 'ok') + sndBtn(s[0] + '_fail', 'fail') + '</div>';
    }
    box.innerHTML = html;
  }
  function loadSounds(cb) {
    // 原生不可用（老版本内核）→ call 返回 null，json(null,{}) = {} ⇒ 全显示"官方"
    sndState = json(call('soundList'), {}) || {};
    renderSounds();
    if (sndLib === null) {
      try { sndLib = JSON.parse(call('soundLib') || '[]') || []; } catch (e) { sndLib = []; }
    }
    if (cb) { try { cb(); } catch (e) {} }
  }

  /* ── 音效库面板 ── */
  function sndSlotInfo(key) {
    var m = /^([a-z]+)_(ok|fail)$/.exec(key);
    if (!m) return { name: key, kind: '' };
    return { name: SND_SLOT_CN[m[1]] || m[1], kind: m[2] === 'ok' ? '成功' : '失败' };
  }
  function renderSndSheet() {
    var box = $('sndLib');
    if (!box) return;
    var st = sndState[sndEditKey] || {};
    var info = sndSlotInfo(sndEditKey);
    var t = $('sndSheetTitle');
    if (t) t.textContent = '🔊 ' + info.name + ' · ' + info.kind + ' 的音效';
    var sub = $('sndSheetSub');
    if (sub) {
      sub.innerHTML = '当前：<b>' + sndModeLabel(st) + '</b>　点条目即选中并试听；'
        + '恢复官方音点下面的按钮。';
    }
    if (!sndLib || !sndLib.length) { box.innerHTML = '<div class="empty">音效库载入中…</div>'; return; }
    var html = '';
    for (var i = 0; i < sndLib.length; i++) {
      var s = sndLib[i];
      var on = (st.mode === 'builtin' && st.builtin === s.id);
      html += '<div class="snd-item' + (on ? ' active' : '') + '" data-id="' + s.id + '">'
        + '<span class="snd-name">' + s.name + '</span>'
        + '<button class="snd-play" data-play="' + s.id + '" title="试听">▶</button></div>';
    }
    box.innerHTML = html;
  }
  function openSndSheet(key) {
    sndEditKey = key;
    var sh = $('sheetSound'); if (sh) sh.hidden = false;
    renderSndSheet();
    if (!sndLib || !sndLib.length) loadSounds(renderSndSheet);
  }
  function closeSndSheet() { var sh = $('sheetSound'); if (sh) sh.hidden = true; sndEditKey = ''; }

  (function () {
    // 槽位按钮：短按 = 打开音效库面板；长按 = 一键恢复官方音
    var box = $('sndList');
    if (box) {
      var holdTimer = null, held = false;
      function stopHold() { if (holdTimer) { clearTimeout(holdTimer); holdTimer = null; } }
      box.addEventListener('pointerdown', function (e) {
        var b = e.target.closest ? e.target.closest('.snd-btn') : null;
        if (!b) return;
        var key = b.getAttribute('data-snd');
        held = false;
        stopHold();
        holdTimer = setTimeout(function () {
          holdTimer = null; held = true; haptic('medium');
          json(call('clearSound', key), {});                       // 清自定义
          var r2 = json(call('pickBuiltin', key, ''), {}) || {};   // 清内置
          loadSounds();
          if (r2.ok === false) toast('还原失败', 'err'); else toast('已恢复官方音', 'ok');
        }, 700);
      });
      box.addEventListener('pointerup', function (e) {
        stopHold();
        var b = e.target.closest ? e.target.closest('.snd-btn') : null;
        if (!b) return;
        if (held) { held = false; return; }      // 长按已处理（还原），别再开面板
        openSndSheet(b.getAttribute('data-snd'));
      });
      box.addEventListener('pointercancel', function () { stopHold(); held = false; });
      box.addEventListener('pointerleave', function () { stopHold(); });
    }

    // 音效库面板
    var lib = $('sndLib');
    if (lib) {
      lib.addEventListener('click', function (e) {
        var t = e.target;
        var pl = t.closest ? t.closest('.snd-play') : null;      // ▶ 试听
        if (pl) { json(call('previewSound', pl.getAttribute('data-play')), {}); haptic('light'); return; }
        var it = t.closest ? t.closest('.snd-item') : null;      // 选中
        if (!it) return;
        var id = it.getAttribute('data-id');
        var r = json(call('pickBuiltin', sndEditKey, id), {}) || {};
        if (r.ok === false) { toast(r.msg || '设置失败', 'err'); return; }
        json(call('previewSound', id), {});                      // 选中顺带试听一次
        haptic('light');
        loadSounds(renderSndSheet);
      });
    }
    var pf = $('sndPickFile');
    if (pf) pf.addEventListener('click', function () {
      // 同步阻塞（原生等系统选择器），最长 120s
      var r = json(call('pickSound', sndEditKey), {}) || {};
      if (r.cancelled) return;
      if (r.ok) { loadSounds(renderSndSheet); toast('已设为自定义音效（自定义优先于内置）', 'ok'); }
      else toast(r.msg || '设置失败', 'err');
    });
    var rs = $('sndReset');
    if (rs) rs.addEventListener('click', function () {
      json(call('clearSound', sndEditKey), {});
      var r = json(call('pickBuiltin', sndEditKey, ''), {}) || {};
      if (r.ok === false) { toast('还原失败', 'err'); return; }
      haptic('light');
      loadSounds(renderSndSheet);
      toast('已恢复官方音', 'ok');
    });
    var cl = $('sndClose');
    if (cl) cl.addEventListener('click', function () { haptic('light'); closeSndSheet(); });
  })();

  /* ★★★ 3.15.13（用户 2026-10-09）：「去掉扫码授权这个按钮。包括出二维码的这个功能。」
     ⇒ 原 `#btnKeySync`（扫码授权钥匙）+ `#btnWqCancel` / `#btnWqRetry`（出码弹层两颗按钮）
       绑定一并删除；`openWatchQr()` 本身也已移除。
     ★★★ 3.15.40（用户 2026-10-10）：连「蓝牙直连 · 一键准备」这颗手动入口也删除 ——
       钥匙完全靠**登录 / 冷启动自动准备**（保存账号 force 备一次 + 冷启动按需补，见 BydLoginKeyFetch）。 */
  /* ★★★ 3.15.40（用户 2026-10-10）：「蓝牙直连 · 一键准备」按钮删除，其点击绑定一并移除。
     钥匙改为**登录后自动准备**（保存账号 force 备一次 + 冷启动按需补），无需手动入口。
     （原生 legacyPrepare 桥方法保留 —— [btnBleConn] 的点击里仍在静默调用它做一次兜底准备。） */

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
    /* ★★★ 3.15.40：纯电车隐藏「混动里程」卡片，并把统计行由 2 列改 3 列（#tripStats.ev）
       —— 隐藏后仍是一行摆满、对齐，不留空档。混动车照旧 4 格两行。 */
    var _pureEv = isPureEv(b);
    var _hevCard = $('stHevCard');
    if (_hevCard) _hevCard.style.display = _pureEv ? 'none' : '';
    var _tripStats = $('tripStats');
    if (_tripStats) _tripStats.classList.toggle('ev', _pureEv);
    $('stHev').textContent = fmtNum(b.hev_mileage);
    var ev = (b.mileage != null && b.hev_mileage != null) ? (Number(b.mileage) - Number(b.hev_mileage)) : null;
    $('stEv').textContent = ev != null ? fmtNum(ev) : '--';
    $('stConsume').textContent = b.consumption || '--';

    var arr = loadTrips();
    /* ★ 3.15.17（用户 2026-10-10「当日里程累加少算」）：
       旧算法拿「今天第一条采样」当今日起点。问题：用户当天第一次打开 App 时车往往已经开过一段
       （早上出门、中午才看手机），那段里程已含在第一条读数里 ⇒ 基线偏高 ⇒ **少算**；
       今天只采到一条时更是直接显示 0.0（明明开了车）。
       改法：今日起点改取「时间上离今天 0 点最近的一条采样」——
       在「今天 0 点前最后一条」与「今天第一条」之间夹逼，取更靠近 0 点的那条，误差最小。
       云端不提供当日里程字段（mileage 就是 totalMileage），只能这样本地估。 */
    var today = new Date(); today.setHours(0, 0, 0, 0);
    var t0 = Math.floor(today.getTime() / 1000);
    var iFirst = -1;
    for (var q = 0; q < arr.length; q++) { if (arr[q].t >= t0) { iFirst = q; break; } }
    var lastToday = iFirst >= 0 ? arr[arr.length - 1] : null;
    var base = null;
    if (lastToday) {
      var prevDay = iFirst > 0 ? arr[iFirst - 1] : null;      // 今天 0 点之前的最后一条（跨日基线）
      var firstToday = arr[iFirst];
      if (prevDay && firstToday && firstToday.t !== prevDay.t) {
        base = (t0 - prevDay.t) <= (firstToday.t - t0) ? prevDay : firstToday;
      } else {
        base = prevDay || (arr.length - iFirst >= 2 ? firstToday : null);
      }
    }
    if (lastToday && base) {
      var km = lastToday.mi - base.mi;
      $('tripToday').textContent = km > 0 ? km.toFixed(1) : '0.0';
    } else if (lastToday) {
      $('tripToday').textContent = '0.0';    // 今天有采样，但没有任何可当基线的样本（新装 / 刚清空）
    } else {
      $('tripToday').textContent = '--';     // 今天还没采到样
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

  $('btnTripClear').addEventListener('click', function () {
    try { localStorage.removeItem(TRIP_KEY); } catch (e) {}
    renderTrips(); toast('采样记录已清空');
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
  function renderAboutChangelog() {
    var v = json(call('version'), {}) || {};
    var _av = $('abVersion');
    if (_av) _av.textContent = (v.name || '--') + ' (' + (v.code || '--') + ')';
    /* ★★★ 3.15.61：设置页「更新日志」= **累计版本历史**（数组顺序 = 新→旧）。
       每版一个标题块 + 条目；当前运行的版本高亮标「当前」。 */
    var _cv = $('chgVer'), _cb = $('chgBody');
    if (_cv) _cv.textContent = (v.name || '--');
    if (_cb) {
      var _h = '';
      (APP_CHANGELOG || []).forEach(function (blk) {
        if (!blk || !blk.v) return;
        _h += '<div class="chg-ver">' + blk.v +
              (blk.v === v.name ? '<span class="chg-tag">当前</span>' : '') + '</div>';
        (blk.items || []).forEach(function (it) {
          _h += '<div class="chg-item">' + it + '</div>';
        });
      });
      _cb.innerHTML = _h || '--';
    }
  }

  function loadConfig() {
    var c = json(call('config'), {}) || {};
    // ★★★ 2026-09-29 本地化：服务器四项（host/port/key/master）已从界面彻底移除 ——
    //   App 直连比亚迪云，不再有中间那台机器。这里只回填真正还在用的字段。
    $('cfBemfa').value = c.bemfa || '';
    // ★★★ 3.14.178：同步"已保存"快照 —— change 监听靠它判断用户是否真的改过（避免白提交、白弹提示）
    if ($('cfBemfa')) $('cfBemfa').dataset.saved = c.bemfa || '';
    // ★ 3.12.3 修：比亚迪账号/密码/控制 PIN 此前只在界面上摆着、没有回显与保存
    //   （loadConfig/saveConfig 都漏了 byd_* 三个字段），导致「没地方登录比亚迪账户」。
    $('cfUser').value = c.byd_user || '';
    $('cfPass').value = c.byd_pass || '';
    $('cfPin').value = c.byd_pin || '';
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
    //   与「日志上传」状态行（kvLogUp）一并删除。**后台自动上传链路完全不受影响**：
    //   上传地址由原生 LogUploader 内置，不再需要用户在界面填。
    // ★★★ 3.14.179：原「老钥匙手机号」输入框回显已删（界面入口取消）。
    //   `c.ble_phone` 仍由原生侧保存并在 LegacyBleFrames 候选链中使用。
    // 两条实时状态：云直连有没有会话 / 小爱语音 MQTT 在不在
    setKV('cfgCloud', c.cloud_on === '1' ? '已登录' : '未登录（填好后保存即会自动登录）',
      c.cloud_on === '1' ? 'ok' : 'warn');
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
    try { syncCloudPoll(!!((c.byd_user || '').trim())); } catch (e) {}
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
      byd_pin: $('cfPin').value.trim()
    })), {}) || {};
    if (r.ok === false) {
      hint.className = 'hint err'; hint.textContent = r.msg || '保存失败';
      busy(btn, false); return;
    }
    hint.className = 'hint';
    hint.textContent = '账户已保存，正在登录（四步）…';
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
  var cloudCards = null;   // 云端已有 topic 数组；null = 还没拉到
  var cardsBusy = false;

  function cardsSel() {
    return $$('#cardList input[type=checkbox]')
      .filter(function (x) { return x.checked; })
      .map(function (x) { return x.getAttribute('data-topic'); });
  }

  /* ★★★ 3.14.177（用户 2026-10-08：「APP 刚安装后小爱这个卡片是不展示的。我们已经有
     未开启这种标签，点击未开启这个标签才展示这个卡片」）：
     小爱卡片**默认收起** —— 内容整块在 #cardsBody（HTML 上带 hidden），点状态标签展开。
     两条细则：
       · **已开启就自动展开一次**（云端确实有我们建的卡）—— 已经用小爱的老用户升级后
         不该突然找不到设置；用户手动收起之后不再自动展开（cardsAutoOpened 一旦置位）。
       · 折叠只影响显示，输入框始终在 DOM 里 ⇒ 不会把已存的巴法云 UID "弄丢"。 */
  var cardsAutoOpened = false;
  function cardsFold(open) {
    var body = $('cardsBody');
    if (body) body.hidden = !open;
  }

  function cardsTag() {
    var el = $('tagCards');
    if (!el) return;
    if (cloudCards === null) { el.textContent = '状态未知'; return; }
    var n = 0;
    CARDS.forEach(function (c) { if (cloudCards.indexOf(c.topic) >= 0) n++; });
    el.textContent = n > 0 ? ('已开启 ' + n + '/' + CARDS.length) : '未开启';
    el.title = n > 0 ? '点这里收起 / 展开小爱卡片设置' : '点这里展开小爱卡片设置';
    if (n > 0 && !cardsAutoOpened) { cardsAutoOpened = true; cardsFold(true); }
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

  /* ★★★ 3.14.177：点「小爱卡片」标题右边那个状态标签（未开启 / 已开启 N/M）展开 / 收起整张卡。
     用户手动动过之后就把 cardsAutoOpened 置位，避免下次刷新又被自动展开（见 [cardsTag]）。 */
  if ($('tagCards')) $('tagCards').addEventListener('click', function () {
    var body = $('cardsBody');
    if (!body) return;
    cardsAutoOpened = true;
    cardsFold(body.hidden);      // 当前收起 → 展开；当前展开 → 收起
    haptic('light');
  });

  /* ★★★ 3.14.177（用户 2026-10-08：「运行日志，前台的卡片全部去掉。用户基本用不到这种。
     保留后台记录和自动上传」）：原「运行日志」卡片里的四个按钮 —— 读取（#btnLogRead）、
     复制全部（#btnLogCopy）、上传日志（#btnLogUp）、清空（#btnLogClear）——
     及其 handler **整段删除**（元素已从 HTML 移除，留着必抛 TypeError）。

     ⚠ 只删**前台入口**，后端能力一个不少（原生 WebBridge 的 logs / logUploadNow /
       clearLogs 三个接口原样保留，随时可再挂入口）：
         · AppLog 照常记录 + 落盘（保留 7 天）；
         · LogUploader 照常自动上传（启动 90 秒后首次、之后每天一次、当天首次解锁失败提前触发）；
         · 上传前照常在服务端 sanitize（手机号 / VIN 打码）。 */


  function loadKeepAlive() {
    /* ★★★ 3.14.197（用户 2026-10-09 二次澄清：「**我们不是去检测权限有没有给到，
       还是检测我们 APP 是否在后台运行**，如果不能就让用户自己去做后台保活」）：
       **后台运行**是保活卡的第一行 —— 判据是原生那份「我们自己的运行事实」
       （服务 24 小时内被系统重建了几次），**不是**查权限、也不是查系统设置；
       与通知栏那行「后台：…」读的是同一个函数（KeepAliveHelper.runtime）。 */
    var rt = json(call('runtimeState'), {}) || {};
    var rOk = rt.stable !== false;
    var rN = Number(rt.launches) || 0;
    setKV('keepRuntime',
      rOk ? ('已连续运行 ' + (rt.uptimeText || '—')) : ('今日被清理 ' + rN + ' 次'),
      rOk ? 'ok' : 'danger');
    // 「去修保活」只在判定没保住时出现 —— 平时别多堆一枚按钮。
    if ($('btnKeepFix')) $('btnKeepFix').style.display = rOk ? 'none' : '';
    var bat = call('batteryIgnored') === '1';
    setKV('keepBattery', bat ? '已加入白名单' : '未加入（后台可能被杀）', bat ? 'ok' : 'warn');
    var perm = call('hasBlePerm') === '1';
    setKV('keepPerm', perm ? '已授权' : '未授权', perm ? 'ok' : 'danger');
    /* ★★★ 3.14.196（用户 2026-10-09：「**息屏状态下的解锁和锁车都要在通知栏里面显示。
       可以在 APP 里面让用户授予权限。**」+「**运动检测要灵敏**」）：
       新增两行读数 —— 缺「通知权限」⇒ 息屏/锁屏看不到解锁锁车结果；
       缺「运动识别」⇒ 运动检测只能退到「显著运动」基础档（观感就是"不灵敏"）。
       读数 + 下面的按钮 = 用户能自己补授的唯一入口（启动时那一次弹框被拒之后就没了）。 */
    var ps = json(call('permState'), {}) || {};
    var nOk = ps.postNotif !== false;
    setKV('keepNotif', nOk ? '已授权' : '未授权', nOk ? 'ok' : 'danger');
    var mOk = ps.activityRecog !== false;
    /* ★ 3.14.196：值取短档名（原生的「计步（灵敏）」/「显著运动（基础）」太长，
       360 视口下会把这一行挤爆）—— 只在前端做展示压缩，原生语义不动。 */
    var mRaw = ps.motionMode || '';
    var mMode = mRaw.indexOf('计步') >= 0 ? '计步·灵敏'
      : (mRaw.indexOf('显著') >= 0 ? '显著运动' : (mRaw || '—'));
    setKV('keepMotion', (mOk ? '已授权 · ' : '未授权 · ') + mMode, mOk ? 'ok' : 'warn');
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

    /* ★★★ 3.15.51（用户 2026-10-11「设置里面第一卡片做一个详细的耗电分析」）：
       耗电分析卡（设置页第一张）—— 复用本函数已取到的原生读数，不额外打任何请求。
       全部取真实事实；取不到的项显示 --（不估算、不编造）。 */
    setKV('pwUptime', rOk ? ('已连续运行 ' + (rt.uptimeText || '—')) : '后台未保住',
      rOk ? 'ok' : 'danger');
    setKV('pwKill', rOk ? '0 次' : (rN + ' 次（24 小时内被系统重建）'), rOk ? 'ok' : 'danger');
    setKV('pwBattery', bat ? '已加入（后台不易被杀）' : '未加入（后台可能被杀）', bat ? 'ok' : 'warn');
    setKV('pwPowerSave', rep.powerSave ? rep.powerSave : '--', '');
    setKV('pwSvcBoot', rep.bootCount ? (rep.bootCount + ' 次') : '--', '');
    setKV('pwLastStart', rep.lastStartAt
      ? (fmtTime(rep.lastStartAt) + (rep.lastStartReason ? '（' + rep.lastStartReason + '）' : ''))
      : '--', '');
    setKV('pwWake', mOk ? '计步唤醒（灵敏）' : '显著运动（基础档）', mOk ? 'ok' : 'warn');
  }
  $('btnBattery').addEventListener('click', function () { call('requestBattery'); setTimeout(loadKeepAlive, 1200); });
  $('btnPerm').addEventListener('click', function () { call('requestBlePerm'); setTimeout(loadKeepAlive, 1200); });
  /* ★★★ 3.14.196：两枚补授按钮。授权结果回来后再刷一遍读数（权限框可能是"设置页"跳转，给它多点时间）。 */
  // ★★★ 3.14.197：App 内的「去修保活」—— 跳到最该先修的那一项的系统设置页
  //   （与通知栏「去设置保活」同一个原生函数，落点必然一致）。
  if ($('btnKeepFix')) $('btnKeepFix').addEventListener('click', function () { call('openKeepAliveFix'); setTimeout(loadKeepAlive, 1500); });
  if ($('btnNotifPerm')) $('btnNotifPerm').addEventListener('click', function () { call('requestPerm', 'notif'); setTimeout(loadKeepAlive, 1500); });
  if ($('btnMotionPerm')) $('btnMotionPerm').addEventListener('click', function () { call('requestPerm', 'motion'); setTimeout(loadKeepAlive, 1500); });
  /* ★★★ 3.14.174：打开本机「自启动 / 应用启动管理」页。
     打不开时（该机型没有已知入口）给出**可执行**的手动路径，而不是干瞪眼。 */
  if ($('btnOpenAutoStart')) $('btnOpenAutoStart').addEventListener('click', function () {
    var ok = false;
    try { ok = call('openAutoStart') === '1'; } catch (e) { ok = false; }
    toast(ok ? '请按上面列出的步骤设置一次'
             : '本机没找到启动管理入口，请到「系统设置 → 应用 → 本 BYD 控车」里手动允许自启动与后台运行');
  });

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
  /* ★★★ 3.15.5（用户 2026-10-09）：「关于作者这个按钮长按可以立马上传日志。隐藏式上传。」
     —— 隐藏入口：**长按「关于作者」3 秒** ⇒ 立刻手动上传一次运行日志（原生 `logUploadNow`，
     与自动上传走同一条通道，只是把时机交给用户）。普通点按照旧打开弹层；长按触发过就**吞掉**
     紧随其后的那次 click，免得"想传日志却弹了个窗"。
     用 pointer 事件：按住不动满 3s 才算；手指移动超过 12px（其实是想滚页面）立即取消。 */
  var aboutLongFired = false;
  (function () {
    var HOLD_MS = 3000, SLOP = 12;
    var el = $('btnAboutAuthor');
    if (!el) return;
    var timer = null, sx = 0, sy = 0;
    function cancelHold() { if (timer) { clearTimeout(timer); timer = null; } }
    el.addEventListener('pointerdown', function (e) {
      aboutLongFired = false; sx = e.clientX; sy = e.clientY;
      cancelHold();
      timer = setTimeout(function () {
        timer = null; aboutLongFired = true;
        haptic('light');
        call('logUploadNow');
        toast('日志已上传（作者端可查）', 'ok');
      }, HOLD_MS);
    });
    el.addEventListener('pointermove', function (e) {
      if (!timer) return;
      if (Math.abs(e.clientX - sx) > SLOP || Math.abs(e.clientY - sy) > SLOP) cancelHold();
    });
    el.addEventListener('pointerup', cancelHold);
    el.addEventListener('pointercancel', cancelHold);
    el.addEventListener('pointerleave', cancelHold);
  })();
  $('btnAboutAuthor').addEventListener('click', function () {
    if (aboutLongFired) { aboutLongFired = false; return; }   // 长按已处理 ⇒ 这次 click 是余波，不弹层
    haptic('light');
    $('sheetAbout').hidden = false;
  });
  $('aboutClose').addEventListener('click', function () { $('sheetAbout').hidden = true; });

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

  /* ★★★ 3.15.55（用户 2026-10-11「加个历史回退 184版本」）：历史版本回退入口。
     只用系统浏览器打开作者托管的 184 安装包（复用「立即更新」那条 openUpdateUrl，不做静默安装）。
     ⚠ 安卓不允许用更低 versionCode 覆盖安装 ⇒ 必须"先卸载本 App 再装"，toast 里已提示。 */
  (function () {
    var el = $('btnRollback184');
    if (!el) return;
    el.addEventListener('click', function () {
      haptic('light');
      var u = 'http://YOUR_SERVER_IP/YOUR_UPLOAD_TOKEN/apk/qinl-car-pub-3.14.184-release.apk';
      call('openUpdateUrl', u);
      toast('已打开下载页。装之前请先在系统设置里卸载本 App —— 否则会提示「未安装」。');
    });
  })();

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
           另有「熄火」在车已熄火时同样静默（那条原生侧已按"视为已熄火"记成功，走不到这里）。
           ⚠ 既不报绿（不谎报成功）也不报红（别让用户以为蓝牙坏了），黄色 + 照常刷车况让数据说话。 */
        toast(nm + '：' + (r.detail || '指令已发出，未收到车机回执'), 'warn');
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
      if (r.ok) toast(r.msg || '蓝牙指令已执行', 'ok');
      else toast('蓝牙失败：' + (r.msg || '未知原因'), 'err');
      setTimeout(loadBle, 800);
    },
    onBleState: function (s) { renderBle(json(s, {}) || {}); },

    /* ★ 3.15.78：CDM 状态检查结果（原生 → 面板纯文本回填） */
    onCompanionDiag: function (s) {
      var r = json(s, {}) || {};
      var el = $('cdmText');
      if (el) el.textContent = r.text || '（无内容）';
    },
    /* ★★★ 3.14.169：手动选车机的**核验结果**（原生 bleBind 在后台握手核验后推回来）。
       ok=true  → 已确认「这台就是你钥匙能开的车」；
       ok=false → 不是你的车，**绑定已被自动撤销**（回到选之前的状态）。 */
    onCarBindResult: function (s) {
      var r = json(s, {}) || {};
      if (r.ok && r.unverified === true) {
        /* ★ 3.15.70（测试版）：手动选的车**核验没过也保留**（不再撤销）。
           U8 这类新车机（协议族=DK）legacy 核验恒失败；旧逻辑会撤销 ⇒ 用户“选不上车”。
           这里只如实提示；连不上就重选身边信号最强那台。 */
        toast('已选定 —— 没能核验这台（可能用新协议）；要是连不上，就重选你身边信号最强那台');
      } else if (r.ok && r.verified === false) {
        /* ★ 3.14.169：还没准备好蓝牙钥匙 ⇒ 核验根本做不了，**绑定照常生效、不撤销**
           （否则会误报"不是你的车"，正好踩在用户最反感的"绑错车"上）。
           给恢复路径：到设置页填好账号保存（会自动准备），或点「蓝牙直连 · 一键准备」。 */
        toast('已选定这台 —— 还没准备好蓝牙钥匙，暂时无法核验是不是你的车');
      } else if (r.ok) {
        toast('已绑定 —— 已验证是你的车', 'ok');
      } else {
        toast('这台不是你的车（钥匙核验没过），已取消这次选择', 'err');
      }
      loadBle();
    },
    /* ★ 2026-10-03：onKeySync（登录直下发结果回调）已随链路删除。 */
    /* ★ 2026-10-11 恢复：扫码授权事件（原生 WatchQrService → 界面）。 */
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
  /* 把车型名按当前值重画一次（不依赖云刷新，保存后立刻见效） */
  function paintCarName() {
    var nm = $('carName');
    if (!nm) return;
    var base = (lastBrief && lastBrief.model) ? cleanModel(lastBrief.model) : '';
    nm.textContent = carNameOv() || base || 'BYD 控车';
  }
  function openCarNameSheet() {
    var el = $('cfCarName');
    if (el) el.value = carNameOv() || '';
    var h = $('carNameHint');
    if (h) {
      h.className = 'hint';
      h.textContent = carNameOv()
        ? '现在用的是你自定义的名字；清空后再保存 = 用云端下发的车型名。'
        : '最多 24 个字；留空保存 = 用云端下发的车型名。';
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

  /* ═══════════ 启动 ═══════════ */
  (function boot() {
    var saved = null;
    try { saved = localStorage.getItem(THEME_KEY); } catch (e) {}
    applyTheme(saved || 'system');
    showPage('home');
    // ★ 3.14.172：滑动条一律「长按才能拖」（防误触改值，用户反馈预约时间/阈值老被碰到）
    initRangeLocks();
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
    setInterval(function () {
      try { renderBle(json(call('bleState'), {}) || {}); } catch (e) {}
    }, 1000);
  })();

  /* ═══════════════════════════════════════════════════════════════════════════
     ★★★ 3.15.82（用户 2026-10-11）：「整一个高级设置。把所有能调的参数放出来，
     并且附上说明。连点关于 5 次才能调出。」
       · 入口  = 设置页「关于」卡片标题（#abTitle）**连点 5 次**（隐藏，普通用户不会误入）；
       · 内容  = 全 App 可调参数，按组折叠；每项 = 名称 + 当前值输入 + 默认值 + 一句话说明；
       · 落点  = 原生 AdvancedConfig（普通 prefs），**改完即生效**（多数参数每轮现读、无需重启）；
       · 回显  = 每次打开 / 每次改动后，原生回推全量（onAdvParams）→ 这里整块重渲染，
                 保证界面上的值必然等于原生正在用的值（不本地缓存、不猜）。
     ⚠ 参数含义、范围、默认值全部由**原生**下发（AdvancedConfig 的表），前端一个字都不写死 ——
       以后在 Kotlin 表里加一项，这里**零改动**就能显示、能调。 */
  var advArmed = false;   // 「全部恢复默认」的二次确认标记

  function advEsc(x) {
    return String(x == null ? '' : x)
      .replace(/&/g, '&amp;').replace(/</g, '&lt;')
      .replace(/>/g, '&gt;').replace(/"/g, '&quot;');
  }

  function advOpen() {
    var sh = $('sheetAdv'); if (!sh) return;
    sh.hidden = false;
    $('advBody').innerHTML = '<div class="empty">读取中…</div>';
    try { call('advParams'); } catch (e) {}
  }

  function advRender(raw) {
    var body = $('advBody'); if (!body) return;
    var r = json(raw, {}) || {};
    if (r.error || !r.groups) {
      body.innerHTML = '<div class="empty">读取失败：' + advEsc(r.error || '无数据') + '</div>';
      return;
    }
    var h = '';
    r.groups.forEach(function (g) {
      if (!g.items || !g.items.length) return;
      h += '<div class="card foldable folded adv-group"><div class="sec-inline fold-head">'
         + advEsc(g.label) + '（' + g.items.length + '）</div><div class="fold-body">';
      g.items.forEach(function (it) {
        var isText = (it.kind === 'TEXT');
        var ctl = isText
          ? '<input class="adv-input" type="text" value="' + advEsc(it.value) + '" autocomplete="off">'
          : '<input class="adv-input" type="number" inputmode="decimal"'
            + ' min="' + advEsc(it.min) + '" max="' + advEsc(it.max) + '"'
            + (it.step ? ' step="' + advEsc(it.step) + '"' : '')
            + ' value="' + advEsc(it.value) + '">';
        h += '<div class="adv-item' + (it.dirty ? ' adv-dirty' : '')
           + '" data-key="' + advEsc(it.key) + '" data-kind="' + advEsc(it.kind) + '">'
           + '<div class="adv-top"><span class="adv-label">' + advEsc(it.label) + '</span>'
           + '<span class="adv-def">默认 ' + advEsc(it.def)
           + (it.unit ? ' ' + advEsc(it.unit) : '') + '</span></div>'
           + '<div class="adv-ctl">' + ctl
           + '<button class="mini-btn adv-reset" type="button">默认</button></div>'
           + '<div class="adv-desc">' + advEsc(it.desc) + '</div></div>';
      });
      h += '</div></div>';
    });
    body.innerHTML = h || '<div class="empty">没有可调参数</div>';
  }

  /* ── 隐藏入口：连点「关于」标题 5 次（两次点击间隔 >1.5 秒则重数）── */
  (function initAdvEntry() {
    var el = $('abTitle');
    if (!el) return;
    var n = 0, last = 0;
    el.addEventListener('click', function () {
      var now = Date.now();
      if (now - last > 1500) n = 0;
      last = now; n++;
      if (n >= 5) {
        n = 0;
        try { haptic('medium'); } catch (e) {}
        toast('⚙️ 已进入高级设置', 'ok');
        advOpen();
      }
    });
  })();

  /* ── 面板交互：单项改值 / 单项恢复 / 全部恢复 / 关闭 ── */
  (function initAdvPanel() {
    var sh = $('sheetAdv');
    if (!sh) return;
    sh.addEventListener('click', function (e) {
      var t = e.target;
      if (!t || !t.closest) return;
      var rb = t.closest('.adv-reset');
      if (rb) {
        var item = rb.closest('.adv-item');
        if (item) {
          try { call('advReset', item.getAttribute('data-key')); } catch (e2) {}
        }
      }
    });
    var body = $('advBody');
    if (body) body.addEventListener('change', function (e) {
      var t = e.target;
      if (!t || !t.classList || !t.classList.contains('adv-input')) return;
      var item = t.closest('.adv-item'); if (!item) return;
      var key = item.getAttribute('data-key');
      var v = (t.value || '').trim();
      if (v === '') return;   // 空值不提交（别把数字清成空）
      var lbl = item.querySelector('.adv-label');
      try { call('advSet', key, v); } catch (e2) {}
      toast('已保存：' + (lbl ? lbl.textContent : key), 'ok');
    });
    var closeBtn = $('btnAdvClose');
    if (closeBtn) closeBtn.addEventListener('click', function () { sh.hidden = true; });
    var rAll = $('btnAdvResetAll');
    if (rAll) rAll.addEventListener('click', function () {
      var btn = this;
      if (!advArmed) {
        advArmed = true;
        btn.textContent = '再点一次确认全部恢复';
        setTimeout(function () { advArmed = false; btn.textContent = '全部恢复默认'; }, 3000);
        return;
      }
      advArmed = false; btn.textContent = '全部恢复默认';
      try { call('advResetAll'); } catch (e) {}
      toast('已全部恢复默认', 'ok');
    });
  })();

  /* 原生 → JS 回调：全量参数（打开面板 / 每次改动后都会来一次） */
  if (window.Q) window.Q.onAdvParams = function (s) { advRender(s); };

})();
