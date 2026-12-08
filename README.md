# BYD BLE Key（byd-ble-key）

比亚迪蓝牙钥匙 / 云端控车 App 源码快照仓库。基于第三方逆向 BYD 蓝牙钥匙协议实现，支持锁车/解锁、空调、座椅加热、无感进入、桌面小组件等功能。

> 本项目含 BYD 原厂密钥材料（`assets/byd/*.json`）及逆向协议产物，仅供个人研究，请勿公开传播或用于商业用途。

## 仓库说明

由网盘发布的快照合集重建，**非作者原始 git 历史**（原始 .git 未随包发布）。

- 主线 `main`：42 个 base 版本快照，按 versionCode 升序逐个 commit，每个 commit 打 `v<版本号>` tag，最新 tag = v3.26.109
- 分支 `variants`：19 个发布变体快照（desens / sanitized / full / src_apk）
- commit 日期为**合成递增日期**（真实日期不可得，快照内时间戳已被打包时间覆盖）
- commit message 内含快照来源 zip 名

## 如何拿到最新版 / 切换版本

**默认 `main` 就是最新版**（v3.26.109，versionCode 1060），clone 后无需操作即可编译。

```bash
git clone https://github.com/CodeWithQingZ/byd-ble-key.git
cd byd-ble-key          # 已在 main = 最新版
```

切换到任意历史版本（每个 tag 都是一套完整、可独立编译的工程）：

```bash
git tag -l                        # 列出全部 42 个版本
git checkout v3.26.105            # 切到指定版本（脱离分支的 detached 状态）
git checkout main                 # 切回最新版
```

> 切换版本时 Git 会自动增删差异文件（例如 v3.24.82 有 485 个文件、v3.26.109 有 478 个），这是正常的版本演进，不是缺文件。

想在新版本上改代码而不是处于 detached 状态，基于 tag 建分支：

```bash
git checkout -b my-fix v3.26.109  # 从最新版拉一个自己的分支
```

## 其他常用操作

```bash
git log --oneline | head          # 演进历史
git diff v3.24.82 v3.24.83        # 对比任意两版差异
git checkout variants             # 查看脱敏/发布变体快照分支
```

## 代码组织约定（增强逻辑）

本项目由第三方快照重建，后续会持续合入上游新版本；而快照是**整包替换**的（141 升级就曾整包冲掉围栏判定层）。为降低合并冲突、避免增强被覆盖或遗漏，所有增强逻辑遵循以下约定：

1. **一个功能一个文件**：新增功能优先放进**独立的新文件**，按职责拆分，不往既有大文件（`WebBridge.kt`、`BleScanService.kt`、`CarWidgetProvider.kt` 等）里堆叠。独立文件在整包替换后是"要么全在、要么全无"，合并时整文件拷回即可，不会出现逐行冲突。
2. **改动集中且可识别**：确实不得不在既有文件里插入时，改动要小而集中，并用 `★` 注释标注用途和引入版本，合并时按标记快速定位、逐处核对。
3. **取数与渲染分层**：车况取数统一收敛在 App 数据层（`CloudRoute` / `BydLocal`），桌面组件只读 `qinl_runtime/last_brief` 缓存做渲染，**不在 widget 侧另起一套取数**。需要定时刷新时，把定时逻辑加在 App 侧（如 `BleScanService` 心跳），落盘后由 `BleBriefSink.publishCloud` 统一推卡片——widget 保持零改动。
4. **升级后逐项核对**：合入新版本后，按下方清单确认每个增强文件仍在、既有文件里的 `★` 改动仍在，尤其复查曾出过遗漏的链路（围栏展示、车型图、车名别名、桌面同源）。
5. **一切机制以省电为前提**：任何定时 / 轮询 / 唤醒 / 联网增强，先过省电这关，做不到就别加。具体红线：
   - **不轻易唤醒车机**：后台静默取数一律 `CloudRoute.brief(force = false, wake = false)`——`wake=false` 会一路透传到 `BydLocal.brief`，从根上短路 `BydCar.awake()`（耗电+扰民）。注意：光 `force=false` 只把唤醒地板从 30s 放宽到 5min，挡不住 15min 级别的后台周期，车休眠时仍会被叫醒；唤醒只留给"用户主动刷新 / 控车后要真值"（`wake=true`）。
   - **缓存新鲜就跳过**：联网前先判 `last_brief_at` 新鲜度（如 `BriefAutoSync` 的 5min 闸），不开无意义的网络往返。
   - **无卡片 / 无凭据不动作**：没放桌面组件、没登录就静默跳过，不花流量和电。
   - **闹钟用省电档**：定时一律 `setExactAndAllowWhileIdle` / `setAndAllowWhileIdle`，让 Doze 下系统批处理；不用 `setRepeating`。
   - **WakeLock 必带租约超时**：任何 `acquire` 都要 `acquire(timeoutMs)`，禁止无超时悬挂（3.16.x 曾因此永久偷偷耗电）。
   - **能搭心跳便车就不另起闹钟**：新增周期性动作优先挂 `BleScanService` 心跳（60s，Doze 下天然延迟），内部自行节流，而不是新建 AlarmManager。

已按此约定拆出的主要增强模块：

| 文件 | 职责 |
|---|---|
| `CarActionRunner.kt` | 控车动作统一入口（含智能一键锁车联动） |
| `BleBriefSink.kt` | 车况落盘 → 桌面卡片 → 通知的统一出口 |
| `CarStateGate.kt` | 控车前车况门控（新鲜度 / 开闭状态） |
| `GeoFence.kt` / `GeoCoord.kt` | 围栏判定（141 曾整包丢失，已补回） |
| `WifiRelock.kt` / `CloudAckConfirm.kt` / `MicroRemoteGate.kt` | WiFi 复锁 / 云端回执确认 / 微动判定 |
| `AutoPause.kt` / `CarPrep.kt` / `LocationPullReceiver.kt` / `BootReceiver.kt` | 自动停采 / 用车预热 / 定时拉定位 / 开机自愈 |
| `sign/SignInClient.kt`（+ `SignIn.java`） | 自动签到（挂心跳，每天首次触发） |
| `DiagExport.kt` | 诊断包导出 |
| `widget/WidgetCfg.kt` | 桌面组件配置（按钮定义 / 开关 / 车名同源） |

> 新增增强时同样遵守：先问"能不能放进一个新文件"。能，就绝不塞进既有大文件。
