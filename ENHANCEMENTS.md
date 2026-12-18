# release 分支增强功能清单 + 升级检查点

> 本文件回答三个问题：**我们做了哪些加强**、**升级后怎么逐项核对**、**哪些点最容易在整包替换时丢**。
> 背景：本项目基于第三方快照重建，上游每次升级都是**整包替换**（141、170 都曾整包冲掉定制层）。这份清单的目的就是让升级后"照着 grep 一遍"即可确认无遗漏，不靠记忆。
> 配合 README 的《代码组织约定》一起看：新增功能优先独立文件；不得已在既有文件插入时，用小改动 + `★` 注释标注。
>
> **当前基线：官方 3.26.209 / versionCode 1159**（2026-12-17 由 3.26.170 三方合并升级）。
> ⚠ **升级方法已改进：从"整包替换再逐条补回"改为"三方合并"**（见第五节第 0 步）。170 那次整包替换丢了围栏UI/复制token/围栏距离/车型图/首屏秒显等一大堆（靠 8 个 fix 提交才补回）；209 用 `git merge main`（base=170、ours=release、theirs=main）只产生 4 个冲突、0 内容丢漏，ui-check + 38 项特征串 + 全量编译三重验证全绿。**以后升级一律走三方合并，不要整包替换。**

---

## 一、功能加强总览（6 大类）

| 类 | 解决什么 | 核心文件（独立文件优先） |
|---|---|---|
| ① 后台取数与桌面卡片刷新 | 卡片时间停旧值：App 侧定时落盘 + widget 只读缓存；失败三重兜底、不唤醒车机 | `BriefAutoSync.kt`、`BriefSyncAlarm.kt`、`BleBriefSink.kt` |
| ② 车辆位置 | 取数收敛为唯一内核，8s 去重 / VIN 失效 / 失败不缓存，对 170 改动最小 | `VehicleLocation.kt`、`LocationScheduler.kt`、`LocationPullReceiver.kt` |
| ③ 地理围栏 | 围栏判定 + 停采码全链路 + 围栏 UI；端点纠正 | `GeoFence.kt`、`GeoCoord.kt`、`AutoPause.kt`、`app.js`/`index.html` |
| ④ 车型图与车名显示 | 账号域取时光灰实车图（pickImage/score 兜底、防蓝唐覆盖）、别名优先、车名同源、顶栏按别名隐藏年款 | `CarImageStore.kt`、`WebBridge.kt`、`CarWidgetProvider.kt` |
| ⑤ 桌面组件交互 / 控车快捷键 | 智能一键锁车（解锁+联动锁车二合一）、按钮/图标/布局 | `CarActionRunner.kt`、`WidgetCfg.kt`、`drawable/ic_w_smart_far_lock.xml` |
| ⑥ 稳定性 / 诊断 / 双击复制 token / 首屏秒显 | 诊断导出、失败原因落盘、自愈；双击钥匙类型复制全套 token；首屏车况先推缓存不空等云端 | `DiagExport.kt`、`WebBridge.kt:copyLocalToken/statusFirst`、`app.js` |

架构红线（贯穿①）：车况取数统一在 App 数据层（`CloudRoute`/`BydLocal`），widget 只读 `qinl_runtime/last_brief` 渲染，widget 侧零取数。所有定时/唤醒/联网机制先过省电关。

---

## 二、升级后核对清单（照此 grep，缺一即补）

在仓库根目录执行。每条给出**特征串 → 应在的文件**，全命中才算这个增强没丢。

### ① 后台取数与兜底
```bash
ls app/src/main/java/com/qinl/car/pub/BriefAutoSync.kt \
   app/src/main/java/com/qinl/car/pub/BriefSyncAlarm.kt
grep -n "RETRY_GAP_MS\|FRESH_SKIP_MS\|wake = false\|setExactAndAllowWhileIdle" \
   app/src/main/java/com/qinl/car/pub/BriefAutoSync.kt
grep -n "auto_refresh_fail_streak\|失败原因\|DNS" app/src/main/java/com/qinl/car/pub/BriefAutoSync.kt
```
- [ ] `BriefAutoSync.kt` 存在；`RETRY_GAP_MS=2min`、`FRESH_SKIP_MS=5min`、`wake=false` 透传、闹钟 `setExactAndAllowWhileIdle`
- [ ] 失败原因分类落盘 `auto_refresh_fail_streak` 在
- [ ] `AndroidManifest.xml` 含 `<receiver android:name=".BriefSyncAlarm">`

### ② 车辆位置（收敛内核）
```bash
ls app/src/main/java/com/qinl/car/pub/VehicleLocation.kt
grep -n "VehicleLocation.fetch" app/src/main/java/com/qinl/car/pub/cloud/CloudRoute.kt \
   app/src/main/java/com/qinl/car/pub/wui/WebBridge.kt
grep -n "EP_VEHICLE_LOCATION = EP_GPS_LOCATION" app/src/main/java/com/qinl/car/pub/byd/BydCloud.kt
```
- [ ] `VehicleLocation.kt` 存在；`CloudRoute.vehicleLocation` / `WebBridge.gps()` 都走 `VehicleLocation.fetch`
- [ ] `EP_VEHICLE_LOCATION = EP_GPS_LOCATION`（单一真相源）
- [ ] 已删的 `BydCar.fetchVehicleLocation` / `BydLocal.vehicleLocation()` 只剩注释，**无真实调用**（收敛后不能复活第二套取数）

### ③ 地理围栏（最高危，丢过两次）
```bash
grep -n "initGeoFenceUI\|window.geoLoad" app/src/main/assets/ui/app.js
grep -n "swGeoOn\|kvGeoRadius\|btnGeoSyncCar\|rowLocDist\|tagGeoLocType\|geoHint" \
   app/src/main/assets/ui/index.html
grep -n "geofence" app/src/main/assets/ui/app.js   # _rsCn / PAUSE_CN / _pauseCn / BG.stat.geofence 四处
grep -n "Number(r.geofence || 0) === 1" app/src/main/assets/ui/app.js  # 实时结论行围栏原因
ls app/src/main/java/com/qinl/car/pub/GeoFence.kt app/src/main/java/com/qinl/car/pub/GeoCoord.kt
grep -n "locationRequestService" app/src/main/java/com/qinl/car/pub/byd/BydCloud.kt
# ★ 通知栏必须 WiFi 优先（两条独立链路，别只查角标就以为没事）
grep -n "stopReasonCode(this) != \"geofence\"\|r = autoPauseWhy()" \
   app/src/main/java/com/qinl/car/pub/BleScanService.kt
```
- [ ] 围栏卡 DOM 六件套齐全；`initGeoFenceUI` IIFE 在；进抑制页调 `window.geoLoad()`
- [ ] **进页自动拉车机位置**：`show('misc')` 里 `if (!window.__geoAutoPulled) { __geoAutoPulled = true; call('vehicleLocation'); }` 在（2026-12-09 补回，否则距离恒 `--` 必须手点同步）
- [ ] 停采码 `geofence` 在**四处**映射都在：`_rsCn`、`PAUSE_CN`、`_pauseCn`、`BG.stat.geofence`
- [ ] **实时结论行**列围栏原因：`Number(r.geofence || 0) === 1` + `离开地理围栏` 在（141/170 丢过两次）
- [ ] **通知栏 WiFi 优先校正**：`notificationText()` 休眠分支里 `svcIdleReason` 含围栏但 `stopReasonCode(this) != "geofence"` 时用 `autoPauseWhy()` 覆盖（2026-12-09 补，否则 WiFi 停采仍显示"地理围栏停采"）
- [ ] `GeoFence.kt`/`GeoCoord.kt` 存在；端点 `/vehicleInfo/gps/locationRequestService`

### ④ 车型图与车名
```bash
grep -n "scorePick\|pickImage\|picMain\|\"45\"\|autoPicConfigResultList" \
   app/src/main/java/com/qinl/car/pub/CarImageStore.kt
grep -n "autoAlias\|小灰灰\|不显示24款\|vinYearOf" app/src/main/java/com/qinl/car/pub/wui/WebBridge.kt
grep -n "brief.model\|autoAlias" app/src/main/java/com/qinl/car/pub/widget/CarWidgetProvider.kt
```
- [ ] `CarImageStore.kt` 的 `scorePick` / `picMain[45]` / `pickImage` / 账号域 `autoPicConfigResultList` 在
- [ ] `WebBridge.kt` 顶栏"别名时不显示 VIN 年款"（`小灰灰` 注释）在
- [ ] widget 车名同源：优先 `brief.model`（已含 autoAlias）

### ⑤ 桌面组件快捷键
```bash
grep -n "smart_far_lock\|ACTION_LOCK_CHAIN" app/src/main/java/com/qinl/car/pub/widget/WidgetCfg.kt \
   app/src/main/java/com/qinl/car/pub/CarActionRunner.kt
ls app/src/main/res/drawable/ic_w_smart_far_lock.xml
# ★ 3.26.209+ 几何根治方案：确认态底 + 常态底都内缩成胶囊（根治淡青"小月牙"）
grep -n "<inset\|insetLeft=\"10dp\"\|insetBottom=\"10dp\"\|android:radius=\"9dp\"" \
   app/src/main/res/drawable/widget_btn_confirm_bg.xml \
   app/src/main/res/drawable/widget_btn_normal_bg.xml
ls app/src/main/res/drawable/widget_btn_confirm_bg.xml   # 确认态，只有这一个，_bl/_br 已删
ls app/src/main/res/drawable/widget_btn_normal_bg.xml    # 常态（方案B新增）
grep -n "fun btnConfirmBgRes(ctx: Context): Int" app/src/main/java/com/qinl/car/pub/widget/WidgetCfg.kt
grep -n "btnConfirmBgRes(ctx)" app/src/main/java/com/qinl/car/pub/widget/CarWidgetProvider.kt   # 无 edge 参数
grep -n "widget_btn_busy_bg else R.drawable.widget_btn_normal_bg" app/src/main/java/com/qinl/car/pub/widget/WidgetCfg.kt
```
- [ ] 智能一键锁车：按钮 `smart_far_lock` + 动作 `ACTION_LOCK_CHAIN` + 专属图标在
- [ ] 确认态底：`widget_btn_confirm_bg.xml` 用 `<inset>` 左右10dp/上6dp/下10dp + 圆角9dp + **无 stroke**（居中胶囊）；Kotlin `btnConfirmBgRes(ctx)` 单档无参数
- [ ] 常态底（方案B）：`widget_btn_normal_bg.xml` 同样 `<inset>` 左右10dp/上6dp/下10dp + 圆角9dp + 白8% `#14FFFFFF` + 无 stroke；`WidgetCfg.btnBgRes()` neon 常态分支返回它，**经典版分支与 busy 九宫图分支不动**（`widget_cls_btn_bg` 保留给经典版）
- [ ] ⚠ 月牙真因有两处坑，都要内缩才根治：
  - ①确认态淡绿底：w_card 圆角外矩形区透明、LinearLayout 不裁子 View，按钮背景角伸进透明区成绿月牙；内缩顶点 (10,10) 满足 16²+16²=512 < 26²。1.5dp/12dp 不够、按位置设大圆角(BtnEdge/_bl/_br 已删)也不够
  - ②**常态白8%底（2026-12-18 才定位）**：`widget_cls_btn_bg` 白8%铺满按钮，角戳进同样的 26dp 圆角透明区，叠壁纸成**淡青月牙，常态就有、与点中无关**。取色实证：壁纸(10,34,36) 上弧带(28,52,54) ≈ 白8%叠加值(29,52,54)。前四次只改确认底都没碰到它。neon 常态改内缩胶囊后消失。别再让贴边按钮用铺满的白底

### ⑥ 双击钥匙类型复制 token（极易丢，真机错过三次）
```bash
grep -n "copyLocalToken" app/src/main/assets/ui/app.js        # 前端双击绑定（曾丢失）
grep -n "_kfRow._tokenDbl\|_kfRow.addEventListener('dblclick'" app/src/main/assets/ui/app.js  # ★ 绑定必须打在整行 .kv
grep -n "fun copyLocalToken" app/src/main/java/com/qinl/car/pub/wui/WebBridge.kt  # 原生实现
```
- [ ] **`app.js` 里整行 `.kv` 的 `dblclick → call('copyLocalToken')` 必须在** —— 原生 `copyLocalToken()` 一直在，但 170 合并冲掉过前端绑定（2026-12-09 补回）
- [ ] ⚠ **绑定热区必须是整行 `.kv`（`_kfRow`），不能只绑右侧值 `_kfEl`** —— 三次反馈"丢了"的真正根因：绑定只在 `#kvKeyFamily`（真机仅 42px、无提示），用户点的「钥匙类型」四个字是 `.kv-k` 兄弟节点、事件不冒泡，永远打不中；问号 `qKeyFamily` 需排除（单击弹 tip）
- [ ] 测试必须用**真机路径**：touch 模式 + 进 account 页 + tap 左侧 label（旧测试桌面 `dispatchEvent` 打值元素是假绿，测不出热区问题）
- [ ] 原生 `WebBridge.copyLocalToken()` 返回脱敏 msg（`已复制 N 项`）

### ⑦ 首屏车况秒显（进程活着、WebView 重建时最易漏）
```bash
grep -n "fun statusFirst" app/src/main/java/com/qinl/car/pub/wui/WebBridge.kt    # 首屏专线 JSI
grep -n "firstScreen: Boolean" app/src/main/java/com/qinl/car/pub/wui/WebBridge.kt
grep -n "coldCache || firstScreen" app/src/main/java/com/qinl/car/pub/wui/WebBridge.kt  # ★ 判据必须两路都推缓存
grep -n "refreshStatus(false, true, true)\|call('statusFirst')" app/src/main/assets/ui/app.js  # boot 首屏走 statusFirst
```
- [ ] ⚠ **秒显判据必须是 `(coldCache || firstScreen)`，不能只看 `coldCache`** —— 12-06 原逻辑只看 `coldCache=lastBriefJson.isBlank()`，进程被杀的冷启动能覆盖；但进程活着（实测存活 11h46m）而 WebView 重建（回前台/切账号）时内存有值 → `coldCache=false` → 不推缓存 → 全新前端空白干等云端（首屏先回 114 字段全 0 空壳、3 秒后才出真数据）。这就是 2026-12-12 诊断包「后台为什么被杀」暴露的 bug
- [ ] 复用现有 `pushCached(true)` 通道（带 stale 标记、云端回来自动覆盖），**不要另写缓存推送函数**；仍守 `!blePushed`（蓝牙已推实时数据让位）、不落盘、不碰节流闸、不动空壳判定
- [ ] 前端 boot 那一次调 `refreshStatus(false, true, true)` → `statusFirst`；其余刷新点（控车后/下拉）不传第三参，走 `statusFresh`，不受影响；对旧 APK 无 `statusFirst` 时回退 `statusFresh`
- [ ] 兼容扫码会话线：`doStatusWatch` 同样经 `doStatus` 入口首屏逻辑，不用单独改

### 自动核对（推荐）
```bash
cd /workspace/wb-skills/skills/ui-check
python3 ui_check.py --repo /workspace/byd-ble-key
```
覆盖：4 页渲染 / JS 错误 / JSI 差集（前端调用但 Kotlin 缺失）/ 车辆位置链路 / 围栏链路 / **双击复制 token 链路** / 停采原因文案静态检查（实时结论行围栏原因 + 通知栏 WiFi 优先校正）/ **首屏秒显静态检查**（前端 boot 走 statusFirst + Kotlin `coldCache || firstScreen` 判据）。结论必须是
`✓ UI 测试通过（含车辆位置 + 地理围栏 + 复制token + 停采原因 + 首屏秒显链路）`，`前端调用但 Kotlin 缺失: 无`；
报告里 `实时结论行列出围栏停采(离开地理围栏): True`、`通知栏WiFi优先校正(不误报围栏): True`、`前端boot首屏走statusFirst: True`、`Kotlin statusFirst+firstScreen判据: True` 四项都要为 True。
⚠ **ui-check 必须是 touch 模式（`has_touch/is_mobile`）+ 走真机路径**：token 测试进 account 页 tap 左侧 label。
早期桌面模式 + `dispatchEvent` 直打元素是**假绿**——测不出热区/触摸问题（复制 token 因此真机错了三次）。

最后再强制全量编译一次，排除缓存假象：
```bash
export JAVA_HOME=/root/.sdkman/candidates/java/current
/opt/gradle/gradle-8.7/bin/gradle :app:compileReleaseKotlin --rerun-tasks --no-daemon
```

---

## 三、易错点（血泪史，升级必查）

| 易错点 | 现象 | 根因 | 判据 / 预防 |
|---|---|---|---|
| **ui-check 测试假绿（元教训）** | 测试全绿但真机功能不行 | 桌面模式 + `dispatchEvent(MouseEvent('dblclick'))` 直打元素，绕过了真机的触摸、事件冒泡、热区、页面可见性——复制 token 因此真机错了三次都没测出来 | ui-check 必须 touch 模式（`has_touch/is_mobile`）+ 真机路径（进正确页面、tap 用户真实会点的元素）；新交互加测试时先问"真机手指会怎么点到它" |
| **围栏 UI + 停采码被冲掉** | 围栏卡消失、角标空白 | 141 / 170 整包替换前端重写，`app.js`/`index.html` 定制层被覆盖 | 按 ③ 六件套 + 四处 `geofence` grep；这是丢过两次的头号高危 |
| **围栏距离恒 `--`、要手点同步** | 距离不显示，必须点「重新同步车机位置」才有数 | 170 冲掉了 `show('misc')` 里进页自动 `call('vehicleLocation')`，只剩 `__geoAutoPulled` 失败重置的残骸，`gLoc` 恒空 | 按 ③ 查 `show('misc')` 的 `__geoAutoPulled` 自动拉取；已加进 ui-check（进页自动拉≥1 次） |
| **双击钥匙类型不复制 token** | 点了没反应 | 两层原因：① 170 合并冲掉前端绑定（已补回）；② 真机三次反馈的真根因——双击只绑在右侧值(42px)，用户点左侧「钥匙类型」文字不冒泡，永远打不中。桌面 `dispatchEvent` 测试是假绿 | 按 ⑥ grep `_kfRow` 双击打整行 `.kv`（不是 `_kfEl`）；ui-check 已改真机 touch+tap label 路径 |
| **实时结论行不显示围栏停采原因** | 围栏停了但"现在那行"不写"离开地理围栏"，用户以为没工作 | `paintBgWifiSig()` 里 `if (r.geofence) txt += '（离开地理围栏）'` 这行在 141、170 两次整包替换都丢过（本身就是 12-07 补 141 遗漏时加的） | grep `app.js` 的 `Number(r.geofence \|\| 0) === 1` + `离开地理围栏`；已加进 ui-check 静态检查。⚠ `r.geofence` 来自 `bgStopStat.geofence`（WiFi 命中短路为 0），故 WiFi 优先时不会误报围栏，不要自己造 `wifiPause`/`outsideShown` 字段——复用现有短路链口径 |
| **WiFi 停采时通知栏仍显示"地理围栏停采"** | 加了 WiFi 停采，通知栏休眠文案写围栏 | 通知栏走 `svcIdleReason`（进入休眠时调用方随手写的自由文本 `why`），GMS 围栏 EXIT 事件 `safeSync(ctx,"离开地理围栏")` 会把它覆盖；而角标走 `AutoPause.stopReasonCode()`（WiFi 优先短路链）——**两条独立链路**，前者没接优先级。历史上一直存在，非 170 合并引入 | `BleScanService.notificationText()` 休眠分支必须有校正：`svcIdleReason` 含围栏但 `stopReasonCode(this) != "geofence"` 时用 `autoPauseWhy()`（WiFi 优先、带 verdict）覆盖。已加进 ui-check 静态检查 `notif_wifi_guard`。⚠ 不要自造原因字段，复用 `stopReasonCode`/`autoPauseWhy` 现有口径 |
| **车型图变蓝唐 / 没图** | 车名图错乱 | 141 升级整包冲掉账号域取图层；或只搜车辆记录漏读顶层 `autoPicConfigResultList` | 按 ④ grep `scorePick`/`autoPicConfigResultList` |
| **桌面时间停旧值** | 卡片时间不更新 | widget 侧另起取数 / 后台不落盘 | 确认 widget 只读缓存、`BriefAutoSync` 在、Manifest 有 `BriefSyncAlarm` |
| **styles.css 伪 diff** | 整文件 6527 行变更 | Python 文本模式把 CRLF 写成 LF（或反之） | 该文件是 **CRLF**；改它用二进制方式 `newline=''`，或编辑后核对 `file` 行尾 |
| **位置取数复活第二套** | 收敛白做、重复请求 | 升级带回上游的 `fetchVehicleLocation` / `BydLocal.vehicleLocation()`，与 `VehicleLocation` 并存 | 按 ② 确认旧函数只剩注释、无真实调用 |
| **后台刷新唤醒车机** | 车休眠被叫醒、扰民耗电 | 只传了 `force=false`（唤醒地板 5min），没传 `wake=false` | `BriefAutoSync` 一律 `wake=false`；`BydLocal.brief` 短路 `BydCar.awake()` |
| **app.js 行尾** | 误报大段 diff | 与 styles.css 相反，`app.js`/`index.html` 是 **LF** | 编辑前用 `python3 -c` 确认行尾，别想当然 |
| **微动解锁 byFinger 注释误导** | 看注释以为 byFinger 被 170 关了，想去"恢复"反而搞乱 | `BleDirectSession.kt` 文件头注释还写"byFinger 已置 false"（描述官方 3.26.130 原始状态），但 2026-12-06 已按用户要求恢复：`MicroRemoteGate.kt` 的 `val byFinger` 是**活的**、参与 `byFinger \|\| byDrop` 判定 | 以 `MicroRemoteGate.kt:894` 代码为准，别信 `BleDirectSession` 的过时注释；170 基线本就带 `MicroRemoteGate`，微动从未丢 |
| **首屏不用缓存、拉取后才显示**（2026-12-12 诊断包暴露） | 打开 App 第一屏一片空白，先显示全 0（电量/里程 0），3 秒后云端才出真数据；桌面卡片却有数 | 12-06 的冷启动秒显判据只看 `coldCache=lastBriefJson.isBlank()`，只覆盖"进程被杀"；进程活着（实测 11h46m）但 WebView 重建（回前台/切账号）时内存有值 → `coldCache=false` → 不推缓存 → 新前端空白干等云端往返 | 判据改成 `(coldCache \|\| firstScreen)`，新增 `statusFirst()` JSI（前端 boot 首屏调），复用 `pushCached(true)` 秒显、不另造函数、不碰节流/空壳/蓝牙优先。按 ⑦ grep 四项 + ui-check 静态检查两项都为 True。**别重新实现一套缓存推送，也别把判据退回只看 coldCache** |
| **三方合并解冲突漏了方法闭合 `}`**（2026-12-17 升级 209 踩到） | 全量编译报 `CarActionRunner.kt Missing '}'` 并级联一串 Unresolved reference | 解 CarActionRunner 冲突时，HEAD 侧 `runLockChainManual` 的 `scope.launch{}` 闭合在，但**方法体本身的 `}` 被 git 归到了冲突另一侧**，取 HEAD 时漏掉。特征串核对/ui-check 全绿都测不出——只有编译能发现 | 解完 Kotlin 冲突后数大括号配平；**必须强制全量编译** `:app:compileReleaseKotlin --rerun-tasks`（不是 assemble 缓存）。补回方法闭合 `}` 后编译 SUCCESSFUL |
| **整文件级冲突别贸然取官方版**（2026-12-17 CarWidgetProvider） | 取官方版会丢 brief.model 车名同源/autoAlias/smart_far_lock 智能锁车 | CarWidgetProvider 冲突标记横跨整个文件（几百行），官方 209 版没有我们的增强 | **优先整文件取 release 版保增强**，把官方新增（209 的 `door_open_n` 车门数 / `wavePctOf` 水位跟随格配置）登记为"本次未吸收"已知差异；拿不准不移植，避免冒险。已在本节末"官方新增未吸收清单"登记 |
| **桌面组件确认态"小绿角/小月牙"（2026-12-17，方案A+1.5dp内缩均翻车后几何根治）** | 点底部按钮后，淡绿确认底沿卡片左下/右下外框弧线溢出一小条绿月牙；比原来 16dp 独立描边更难看，两次修正用户仍反馈"还是有" | **真因**：w_card 圆角背景只画在 26dp 圆角内，圆角外的矩形区是透明的，而 LinearLayout 不把子 View 裁剪到圆角 —— 按钮背景的角伸进透明区，在深色壁纸衬托下就是淡绿月牙。方案A"下角设26dp贴合外框"被 launcher 二次裁剪切出月牙；第2次 inset1.5dp/圆角12dp 那个角仍落在弧线切除区，都挡不住。**根子：内缩量不够，角还压在弧线上，调圆角数值治标不治本** | 几何根治：淡绿底用 `<inset>` 左右10dp/上6dp/下10dp + 圆角9dp + 无描边（居中胶囊），左下角顶点 (10,10) 满足 16²+16²=512 < 26²，稳在卡片白色区内，任何裁剪半径都不溢出；`BtnEdge`/`_bl`/`_br` 三档全回退删除，`btnConfirmBgRes(ctx)` 单档。⚠ 别再试"按位置设大圆角贴合外框"，也别把内缩量缩太小；RemoteViews 不能用 HTML，只能 `res/drawable` inset+shape。已加进 ui-check 静态检查 `widget_confirm_static`（查 inset胶囊/无描边9dp/无分档/无残留） |
| **桌面组件"小月牙"真凶其实是常态底（2026-12-18 定位，改确认底四次都没用）** | 卡片左下/右下角常态就有一条淡青月牙，**不点按钮也在**；连改四次确认态淡绿底都"还是有" | 真凶是 **neon 常态底 `widget_cls_btn_bg`（#14FFFFFF 白8%铺满按钮）**：按钮行贴卡片外框底边，白8%铺满的角戳进 w_card 26dp 圆角透明区，叠在深绿壁纸上成淡青月牙。取色实证：壁纸(10,34,36) 上弧带(28,52,54) ≈ 白8%叠加(29,52,54)。**它跟点中的淡绿底是两套 drawable，改 `btnConfirmBgRes` 永远碰不到它** | 方案B：neon 常态底改 `widget_btn_normal_bg`（inset 左右10/上6/下10 + 圆角9dp 白8%），与确认胶囊同几何、不碰圆角；`WidgetCfg.btnBgRes()` neon 常态分支返回它，busy 九宫图与经典版分支不动（`widget_cls_btn_bg` 保留给经典版）。⚠ 排查"贴边按钮漏色"要看**所有**铺到按钮上的 drawable：常态底/忙碌底/确认底三套，别只盯着确认底。ui-check 加 `widget_normal_static`（常态内缩胶囊/neon 用 normal/经典版未动） |

### 官方新特性吸收/未吸收清单（2026-12-17 升级 209）

**已吸收**（三方合并自动带入，验证在）：
- 3.26.175 `command()` 返回 `_via`（熄火复核按实际通道判语义）—— CloudRoute.kt
- 3.26.191 `energyType` 能源类型（纯电/混动/燃油读云端字段，不再猜车名）—— BydLocal.kt + app.js
- 3.26.197 滚动中推迟全量重绘（修车辆页显示抖动）—— app.js `renderStatusWhenIdle`
- 3.26.208 `verifyManualPower` 手动启停后台复核入口 —— CarActionRunner.kt + WebBridge.kt
- 授权过期重拉、蓝牙卡死自恢复、熄火 3min 冷却等（官方迭代）

**未吸收**（登记备查，需要时再移植）：
- `CarWidgetProvider.kt` 官方 209 的 `door_open_known`/`door_open_n`（widget 显示 N 门未关）与 `wavePctOf`（油表水位跟随所在格配置）—— 本次整文件取 release 版，widget 既有「门未关」State 与水位逻辑，未冒险合并这两处

---

## 四、其他功能核对（2026-12-09 全量回溯 30 项确认在）

这些不在 6 大类里、但用户反馈过或常混淆，升级时也顺手 grep：

| 功能 | 特征串 → 文件 | 状态 |
|---|---|---|
| 自动签到 | `signIn` / `积分` → `sign/SignInClient.kt`；`signState()` → `WebBridge.kt` | ✅ 在，挂心跳每天首次 + 签到成功顺手刷积分 |
| 积分首次登录 | key 探测逻辑（superId vs 手机号会员）→ `SignInClient.kt:409` | ✅ 在 |
| 熄火候选 vs 熄火 | `ac_off" to "熄火候选"` → `DiagExport.kt:804` | ✅ 在 |
| 检查更新 / 关于源码 | `updateUrls` / `"has"` → `UpdateChecker.kt`；`btnCheckUpdate` → `app.js`+`index.html` | ✅ 在 |
| WiFi 复锁 / 云端回执 | `WifiRelock.kt`、`CloudAckConfirm.kt` | ✅ 在 |
| 开机自愈 / 服务看门狗 | `BootReceiver.kt`、`ServiceWatchdogReceiver.kt`、`QinlApp.kt` | ✅ 在 |
| 诊断导出 | `DiagExport.kt` | ✅ 在 |

> 2026-12-09 用 30 项特征串脚本全量核对，零遗漏（2 项初判"缺失"是特征串放错文件/写错格式，复核后功能都在：`pickImage` 在 `WebBridge.kt:661`、`scorePick` 在 `CarImageStore.kt:263`、`"has"` 在 `UpdateChecker.kt:203`）。

---

## 五、升级标准流程（照做一遍，不用重新补）

### ★ 第 0 步：三方合并（2026-12-17 起替代整包替换，最重要）

上游发布新源码快照后，**先导入 `main`，再用三方合并进 `release`**，不要整包覆盖 release 的 app/：

```bash
# ① main 导入新官方包（整体覆盖 app/，保留 README/.gitignore），提交 push
# ② release 上三方合并：base 自动取 merge-base(=上次官方基线)，ours=release 增强，theirs=main 新官方
cd byd-ble-key
git tag backup/release-before-<版本> release        # 打备份
git checkout release
git merge --no-commit --no-ff main                   # 三方合并，一般会出少量冲突
# 逐项解决冲突，铁律：ours(release)侧的自有增强与 theirs(官方)侧的新特性【都要保留】，
#   不是二选一！同一个位置两个方法就写两个方法，并列字段就都声明。
# ⚠ 整文件级冲突(如 CarWidgetProvider)：优先取 release 版保增强，再评估官方新特性是否值得移植；
#   拿不准就取 release 版，在文档登记"官方新增未吸收"，别冒险移植。
# ⚠ 解决 Kotlin 冲突后务必数大括号闭合——曾因少一个 } 导致全量编译失败(见第三节易错点)。
git add <冲突文件>
python3.11 /workspace/wb-skills/skills/ui-check/ui_check.py --repo .   # 必须全绿
# 再做第二节 38 项特征串核对(见 verify 脚本) + 全量编译，全过才 commit
git commit; git push origin release
```

**为什么改方法**：170 用整包替换 + 前端取官方重写版，`app.js/index.html` 定制层全丢，发了 8 个 fix 才补齐；209 用三方合并，git 自动合成保留增强 + 吸收官方新特性（滚动重绘/energyType/手动复核等），只 4 个冲突，一次到位。**三方合并不会"整包冲掉"，但仍要用 ui-check + 特征串验证——git 也可能"干净地"用官方版覆盖你没注意的定制点。**

1. 切到 `main`，拉最新上游源码；基于它建 `release` 工作分支。（若走第 0 步三方合并，此步已包含）
2. 按 **第二节** 六类逐段 grep（复制命令块直接跑），缺哪条补哪条——优先从 `release` 旧提交整文件拷回独立文件。
3. `git diff` 复查既有大文件里的 `★` 注释改动是否还在（用 `git log -S"<特征串>"` 定位引入提交）。
4. 跑 **自动核对**（ui-check + 强制全量编译）。
5. 打包签名，确认包内前端特征串在：`initGeoFenceUI` / `swGeoOn` / `copyLocalToken` / `__geoAutoPulled = true`。
   Kotlin 侧修复（如通知栏 WiFi 校正）打进 classes2.dex，`unzip ... | strings` 抓不到方法名属正常，改用 ui-check 静态检查 + 源码 grep 核对，别误判"没打进"。
6. 更新本文件顶部的版本/日期，把这次新踩的坑补进第三节易错点表，**并同步补进第二节对应类的核对清单**（check 与易错两处都要更新，别只写一处）。
