# 上游来源与分支改动

上游：[rikkahub/rikkahub](https://github.com/rikkahub/rikkahub)。黑猫 AI 直接基于其 Android 客户端代码修改，使用 [AGPL-3.0](LICENSE)。原有版权、许可证与源码文件头继续保留。

本仓库在 GitHub 上以独立仓库保存，代码来源仍为 RikkaHub。当前默认分支为 `release/portable-workspace-cache`，本地功能改动可从 [8dc5ae512d347d5002a1c614275e5b950c180e2f](https://github.com/ani13-teach/heimao-AI/commit/8dc5ae512d347d5002a1c614275e5b950c180e2f) 及之前的历史查阅；源码分支与 Releases 各自记录版本。

## 主要差异

- `workspace/`：便携文件与独立 HOME、有限命令、本地 Python、Codemode 和备份迁移。
- `app/`：永久会话编号、历史搜索与总结、上下文压缩、记忆及生成流程调整。
- `ai/`：请求缓存、会话路由、用量诊断和供应商适配。
- 移除旧 Web 多端访问、ASR／TTS、Lorebook 和角色卡导入等功能，保留应用内内容预览。

合并上游时保留原历史，记录实际提交与冲突处理。本分支的问题在本仓库反馈，上游支持其官方发行版。

## 第三方组件

- `material3/material-color-utilities` 的来源由 [.gitmodules](.gitmodules) 记录，使用对应提交中的授权。
- `app/src/main/assets/codemode/prelude.js` 改编自 [Pi](https://github.com/earendil-works/pi/tree/main/packages/codemode) 的 `@earendil-works/pi-codemode` 1.4.0 脚本辅助代码，查询提示使用 `api()`，脚本全局目录由 `api()` 提供。当前文件 SHA-256 为 `c8ae8ba43034e6081d9aed3b412a667970b4ed23e84596f1fdff024ce0971029`。使用 MIT 许可，版权和许可位于同目录 `LICENSE`；Android JNI、调度、权限及持久化接入由本项目实现。
- `workspace/src/main/cpp/quickjs/` 的核心引擎源码取自 [QuickJS-NG v0.18.0](https://github.com/quickjs-ng/quickjs/releases/tag/v0.18.0)，未修改上游文件，不编译其文件／网络标准库。来源归档 SHA-256 为 `28bcd89aa3683fd2a946537e5ce3f11cc46b5cbf3383c7561aaef3df5ff9f1dd`；使用 MIT 许可，保留目录内 `LICENSE`，APK 同时携带 `assets/codemode/quickjs-LICENSE`。
- Android、Kotlin、Python 与其他包依赖见各模块构建配置，原有许可证继续适用。

分发 APK 时同时提供对应版本源码、构建说明和必要的依赖许可；涉及 AGPL 的网络服务按许可证提供修改后源码。
