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
