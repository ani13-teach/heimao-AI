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
- Android、Kotlin、Python 与其他包依赖见各模块构建配置，原有许可证继续适用。

分发 APK 时同时提供对应版本源码、构建说明和必要的依赖许可；涉及 AGPL 的网络服务按许可证提供修改后源码。
