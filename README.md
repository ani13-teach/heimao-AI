# 黑猫 AI

基于 [RikkaHub](https://github.com/rikkahub/rikkahub) 的 Android AI 聊天客户端，增加便携工作区、本地 Python、历史检索和提示词缓存诊断。本分支独立维护，沿用上游 [AGPL-3.0](LICENSE)，来源与差异见 [UPSTREAM.md](UPSTREAM.md)。

**简体中文** · [English](README_EN.md) · [繁體中文](README_ZH_TW.md)

## 下载与使用

从[本仓库 Releases](https://github.com/ani13-teach/heimao-AI/releases)选择安装包，`nightly` 为开发预发布版。Android 8.0 及以上，支持 arm64-v8a、x86_64。

1. 安装 APK，在供应商设置中填写自己的接口地址与 API Key。
2. 添加模型并分配给助手，先确认普通聊天可用。
3. 按需启用记忆、搜索、MCP 和工作区工具；工具调用需要模型支持。

正式包名保留为 `me.rerere.rikkahub`。与 RikkaHub 或其他分支的签名不同，升级前先备份并核对签名，不要直接卸载已有应用。

## 功能

- OpenAI、Google、Anthropic 类型供应商，自定义模型、请求头和请求体。
- 流式输出、消息分支、多模态附件，以及 Markdown、公式、表格、Mermaid 渲染。
- 独立助手、提示词模板、Mode Injection、MCP 和联网搜索；MCP 支持最多 20 条 API 密钥轮换及失败切换。
- 长期记忆、永久会话编号、历史检索和多会话总结。
- 上下文自动压缩与原文回查，聊天原件保留。
- 内置有限命令、本地 Python、工作区文件及独立 HOME，无需安装 Linux。文件页可按名称搜索当前目录及所有子目录，并显示匹配项所在路径。
- 原生 Code Mode：用 JavaScript 调用当前助手的 MCP、搜索和工作区工具，在本机筛选、统计后只把脚本输出交给模型；默认只提供工具用途，完整参数和示例按需查询；列目录、读文件和能力查询保留简短参数定义；执行详情随聊天保存。
- 提示词缓存设置、逐请求用量及工具变化诊断、工作区完整备份恢复。
- 本机 Token 用量统计：按供应商、模型和日期筛选，突出缓存命中率与累计 Token；供应商按所选时间范围的用量降序排列，支持搜索选择，明细可展开查看输入/输出/缓存 Token 与平均首字响应时间。
- 聚合模型、聊天备用线路和可选的断点续写。
- 聊天工具生图，可在“助手设置 → 本地工具 → 聊天绘图”中按助手开关，默认开启。
- 独立选择错误、缓存和思考日志，支持导出含应用版本的诊断记录；只勾选错误日志也会保留 Code Mode 解析 MCP 返回失败时的脱敏响应诊断。

配置方法与诊断记录范围见[详细功能说明](README_ZH_CN.md)。

当前默认运行时不提供完整 Bash 或 apt。旧版 Web 多端访问、ASR／TTS、Lorebook 和角色卡导入已移除。

## 构建

需要 JDK 21、Android SDK 37、NDK 28.2.13676358、CMake 3.22.1 和 Python 3.13。Gradle 使用仓库自带 Wrapper；Python 由 Chaquopy 接入。

~~~sh
git clone --recurse-submodules https://github.com/ani13-teach/heimao-AI.git
cd heimao-AI
~~~

在忽略提交的 `local.properties` 填写本机 SDK 路径，完整 APK 构建还需自己的 `app/google-services.json`。

~~~sh
./gradlew :app:assembleDebug
~~~

PowerShell 使用 `.\gradlew.bat`。Debug 产物在 `app/build/outputs/apk/debug/`，包名带 `.debug`。正式签名、测试和依赖细节见[开发与维护指南](docs/PROJECT_GUIDE.md)。

## 数据与权限

- 模型、搜索和 MCP 请求会把相关内容发送到所配置的服务。
- 新备份为明文 ZIP，包含聊天、设置和工作区，可能含 API Key 与同步凭据，应私密保存。
- 工作区文件工具限制在 `/workspace`；Python 与应用使用同一 UID，路径映射没有独立系统账号的隔离能力。
- 便携备份保存文件与 HOME，不携带旧 Linux 环境。旧包导入兼容范围见维护指南。

## 文档与反馈

[文档目录](docs/README.md) · [提示词缓存](docs/prompt-cache-optimization-plan.md) · [协作约定](AGENTS.md)

本分支问题请在本仓库反馈，附版本、设备、复现步骤和脱敏日志。RikkaHub 官网、商店和社区负责上游官方版本。

## 许可证

[GNU Affero General Public License v3.0](LICENSE)。保留 RikkaHub 作者和贡献者的版权；分发修改版时提供对应源码，提供适用的网络服务时履行 AGPL 的源码提供要求。第三方组件遵循其各自授权。
