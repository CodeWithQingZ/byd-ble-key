# qinl-car 源码快照 git 仓库（重建）

由发布快照合集重建，**非作者原始 git 历史**（原始 .git 未随包发布）。

- 主线 `main`：42 个 base 版本快照，按 versionCode 升序逐个 commit，每个 commit 打 `v<版本号>` tag，最新 tag = v3.26.109
- 分支 `variants`：19 个发布变体快照（desens / sanitized / full / src_apk）
- commit 日期为**合成递增日期**（真实日期不可得，快照内时间戳已被打包时间覆盖）
- commit message 内含快照来源 zip 名

常用操作：
  git tag -l | tail                # 查看版本标签
  git log --oneline | head         # 演进历史
  git diff v3.24.82 v3.24.83       # 对比相邻版本
  git checkout v3.26.109           # 检出最新版
