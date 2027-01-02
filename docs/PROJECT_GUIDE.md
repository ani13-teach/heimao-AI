# 黑猫ai：开发与维护指南

本指南介绍源码结构、开发环境、数据兼容、构建和发布。功能入口见[项目首页](../README.md)，上游与第三方来源见 [UPSTREAM.md](../UPSTREAM.md)。版本与工具链以构建配置为准。

## 1. 项目定位与阅读顺序

黑猫ai是 RikkaHub 的 Android fork，使用 Kotlin、Jetpack Compose / Material 3、Koin、Room、DataStore、协程与 Flow。`ai` 模块对接多种模型协议；应用维护助手、会话、记忆与工具。

- 本分支：<https://github.com/ani13-teach/heimao-AI>
- 上游：<https://github.com/rikkahub/rikkahub>
- 功能与使用入口：[简体中文 README](../README_ZH_CN.md)。
- 文档分类：[文档目录](README.md)。
- 修改规则：[AGENTS.md](../AGENTS.md)。

推荐顺序：README → 本指南 → 所涉模块代码与测试 → 专题设计/历史报告。计划不是完成证明，测试文件存在也不是测试通过证明。

## 2. 本机工作区与协作边界

```text
heimao-workspace/
├─ project/       唯一当前源码与 Git 仓库
├─ deliveries/    已核验 APK、SHA-256、构建记录
├─ history/       旧源码和历史资料，不是实现源
├─ evidence/      本地设备日志、截图、数据库等证据
├─ tools/         环境检查与校验脚本
└─ environment/   环境说明与非敏感模板
```

上图是可选的本地工作区布局。代码、构建和测试在源码仓库根目录执行；交付、历史和证据与源码分开存放。

开始和结束任务时运行：

```bash
git status --short
git branch --show-current
git remote -v
```

- 开始工作前确认实际分支；默认分支的发布定位见仓库首页和上游说明。
- 保留已存在的修改、删除和未跟踪文件，不自动 discard、reset、restore、clean 或 stash。
- 清理或覆盖已有改动前先确认归属和备份，不执行来源不明的旧环境清理指令。
- 文档/源码近期被其他会话修改时重新读取，避免用旧内容覆盖。重型构建前检查并发写入和 Gradle 进程。
- 不自动提交、推送、改 remote 或同步上游。同步需求须先核对工作树和冲突，再 fetch 比较，不强制覆盖。

## 3. 功能现状与开发状态

当前源码包含多供应商聊天、消息分支、附件解析、MCP、网络搜索、记忆、历史参考、永久编号与总结、便携工作区、备份恢复、运行日志及后台生成。

设置首页使用连续列表，默认依次为提供商、助手、默认模型和提示词、常规、偏好设置、颜色模式、搜索服务、扩展管理、MCP、数据备份、聊天记录存储、运行日志。右上角「排序」进入调整模式，拖动手柄可换位置并在边缘自动滚动，也支持无障碍上移、下移。点「完成」后写入 `Settings.settingsItemOrder`，通过 DataStore 保存并随设置备份；取消与系统返回键放弃草稿，「恢复默认顺序」也需点完成后保存。未知和重复项会清理，缺少的设置项按默认顺序追加到末尾。

精简后已无 `speech`、`web` 和 `web-ui` 模块；ASR/TTS、快捷消息、角色卡导入、Lorebook 与旧更新/赞助/关于入口已移除。Android WebView、Mode Injection、普通助手/附件、导出分享继续保留。后来恢复的运行日志不能与早期删除的请求日志入口混为一谈。

自动上下文压缩由 `ContextBlocks.kt` 与 `GenerationHandler.kt` 实现，在普通发送、重新生成和工具续跑请求前检查完整上下文预算。较早且完整结束的历史合并为一份滚动摘要，原聊天记录保留，当前轮和最近一个完整轮保留全文。未达到阈值时，复用完全相同的摘要消息并追加近期历史；达到阈值后，将旧摘要和新增可压缩历史一起生成一份新摘要。全局触发长度与压缩目标在模型设置中配置，默认分别为估算的 100000 和 10000 token；触发长度为 0 时完全跳过自动压缩与旧摘要投影，使用历史原文。摘要块通过来源内容、选中消息路径、会话与助手归属校验，失效块不参与发送。旧摘要仅在来源有效且不覆盖近期保护轮时导入。

摘要块保存在 `context_block` 表中，与原件在同一事务提交；删除会话时级联删除。该表由 31→32 迁移建立；31、32 版工作区备份先在隔离暂存副本升级，通过当前版本结构校验后激活。普通聊天导出仍使用原始选中消息。滚动摘要使用 formatVersion=2 的不可变快照，沿用现有表结构。旧版块在下次达到阈值时合并，历史快照保留。必留内容超过目标、摘要请求或输出超出预算时停止该次请求并返回错误。旧的手动压缩入口和按消息条数限制上下文的设置已移除。

提供商页面在搜索栏下区分“当前”和“已归档”，归档数量实时显示；当前列表左滑弹出归档确认、右滑弹出删除确认，两种弹窗共用布局与按钮样式，取消或返回后卡片复位；已归档列表支持右滑删除和直接恢复。详情配置页可确认归档或取消归档。供应商的 `archived` 标记独立于 `enabled`，随现有 DataStore 设置和完整备份保存，旧配置默认未归档；取消归档保留原启用状态、排序、模型、收藏及各类引用。归档模型从模型选择、收藏和备用候选中隐藏，聚合调用跳过并记录原因；旧会话和默认模型保留选择并标注已归档。`data/datastore/ProviderAvailability.kt` 集中提供请求前检查，覆盖聊天、标题、建议、翻译、OCR、压缩和生图，模型覆盖供应商配置也不能绕过归档。历史消息与用量统计继续读取原配置，不调整聊天库结构。相关回归为 `ProviderArchiveSettingsTest`、`ProviderArchiveTest` 和设备 `ProviderArchiveInstrumentedTest`、`SwipeableProviderItemInstrumentedTest`。

## 4. 模块与主调用链

`settings.gradle.kts` 是实际模块清单来源：

| 模块 | 职责 |
| --- | --- |
| `app` | Android UI、ViewModel、生成服务、Repository、Room/DataStore、工具编排 |
| `ai` | OpenAI/Google/Anthropic 提供商抽象、消息/内容 part、流式协议 |
| `common` | 通用工具与扩展 |
| `document` | PDF、DOCX、PPTX、EPUB 等附件解析 |
| `highlight` | 代码语法高亮 |
| `material3` | Material 色彩相关工具 |
| `search` | 多种联网搜索提供商 |
| `workspace` | 工作区文件、独立 HOME、Kotlin 有限命令执行、迁移及本地 native 构建 |
| `app:baselineprofile` | 启动/运行性能 profile |
| `build-logic` | included build，统一模块构建约定 |

`locale-tui`、`trace-cli`、`tools/runtime-probe` 是各自带说明的辅助工具，不在上述 Android 模块列表中。

生成主链：

```text
ChatPage / ChatVM
  → ChatService（会话状态、队列、后台生成）
  → GenerationHandler（输入转换、模型请求、工具、流式处理）
  → ai Provider
  → ConversationRepository / Room（正式保存）
```

核心概念：Assistant 是助手配置；Conversation 是持久会话；MessageNode 持有可切换的备选消息；UIMessage 是含文本、图片、reasoning、tool 等 part 的消息。修改可见分支时，不能误把所有备选消息当作当前模型上下文。

聊天页通过 `ConversationRepository.openHistory` 先读末尾 64 个节点，向上滚动时由 `ChatService.loadHistory` 在会话锁内补页。旧分支和工具结果随所属节点一起加载。`historyStart` 只表示尚未读取的前缀，不写入备份；生成、编辑和全历史操作先补齐，生成快照和正式保存均拒绝部分历史。`GenerationMessageSnapshot` 以请求内消息 ID 定位，流式界面合并在 `ChatVM.displayedConversation`，不能在此截断请求或延迟工具检查点。

`ConversationNodeWriter` 将节点、布局和对应的全文索引与会话主表在同一事务内更新。最近提交的节点列表只保留弱引用；没有可用基线时分批比对数据库。切换备选消息只改选择位置，索引仍覆盖全部版本。

底部和深度提示词注入、选中的历史引用由 `data/ai/PromptContextTimeline.kt` 保存为随原消息持久化的不可变快照。内容未变时复用首次位置，不在每轮重复追加；内容或启用状态改变时，在当前轮前追加替换或停用说明，保留此前已发送的前缀。深度注入仅在该上下文首次建立快照时按配置定位，后续固定原锚点；会话中途启用则追加到当前轮，工具续跑时追加到已记录的 part 边界之后。动态占位符先解析再比较，旧快照不重新替换。快照按助手、会话、原消息前缀和压缩块校验，分支或原文改变后不复用失效快照，压缩后重新建立当前状态。元数据写入现有 UIMessage JSON，随原消息在 Provider 请求前提交，不作为独立聊天消息展示，也不传入协议正文；不改变 Room 结构。时间提醒使用原消息时间和稳定 ID，首条或间隔超过一小时才生成，重复转换不会再插入同一提醒。系统提示、当前工作目录及工作区规则的实际展开结果由 `SystemPromptTimeline.kt` 保存首个系统快照；后续变化追加完整配置更新，明确使旧配置作废，系统前缀保持不变。工作区访问权限仍由客户端当前状态校验。`ContextInsertions.kt` 为提示词快照和记忆补丁共用的投影入口，记录工具消息的 part 边界与追加顺序，工具续跑增长时保留旧更新的位置。工具协议定义改变及压缩重建仍可能产生正常缓存失效。回归入口为 `PromptContextTimelineTest`、`SystemPromptTimelineTest`、`TimeReminderTransformerTest` 和 `PromptContextGenerationInstrumentedTest`。

聚合模型由 `data/ai/AggregateGeneration.kt` 规划候选、识别超时切换并在上下文提交时保留半截回复。候选优先使用当前分支上次完成回复的模型，其余按配置顺序排列；本轮候选不重复包含优先模型，全部失败后停止。`AggregateGenerationTest` 覆盖优先模型位于不同位置时的失败顺序及成功模型沿用。`Settings.aggregateModelTimeoutSeconds` 随 DataStore 和完整设置备份保存，旧设置默认 300 秒；常规页通过 `AggregateModelTimeoutSetting.kt` 编辑，与普通自动重试开关独立。`ai/provider/GenerationIdleTimeout.kt` 仅在 Provider 请求期间按单调时钟监控新载荷，正文、思考、工具参数或图片更新重置计时，用量、空分片与 SSE 心跳不重置；收到完成事件后停止监控，工具执行与本地上下文准备不计时。超时跳过同模型普通重试，交给聚合顺序切换；传输层 `partialResponseMessages` 复用断点续写，保留正文和已执行工具结果、丢弃未完成调用，并将续写要求追加到请求尾部。`GenerationIdleTimeoutTest`、`StreamIdleTimeoutIntegrationTest`、`AggregateTimeoutTest` 与 `AggregateModelSettingsTest` 覆盖计时、真实本地 HTTP、续写和设置兼容，界面回归为 `AggregateModelTimeoutInstrumentedTest`，真实生成链路回归为 `AggregateTimeoutGenerationInstrumentedTest`。

聊天模型由 `data/datastore/ConversationModel.kt` 统一按会话选择、所属助手默认、全局默认的顺序解析，使用会话所属助手而非全局当前助手。聊天页换模型通过 `ChatService.setChatModel` 和 Repository 的专列更新保存 `Conversation.chatModelId` 至 `ConversationEntity.chat_model_id`，成功后通过 `SettingsStore.updateAssistantModel` 将该模型记为所属助手的新会话默认值；选择后即使尚未发消息也会持久化。切回旧会话只读取其选择，不修改新会话默认值。普通保存及生成检查点保留数据库中的模型选择；选择保存与生成保存共用会话锁，页面离开不取消保存。已删除模型保留失效状态，重新选择后再发送；聚合重试及工具续跑保留原有显式模型优先级。分叉继承来源会话模型，聊天导出及完整备份携带该选择。回归入口为 `ConversationModelTest`、`ConversationModelSelectionTest`、`ConversationRegularUpdateMergeTest`、设备 `ConversationModelPersistenceTest` 和 `Migration_32_33_Test`。

### 本机 Token 统计

侧栏“统计”包含“Token 用量”和原有“聊天统计”页签。`ProviderManager` 的可选装饰入口在应用 DI 中安装 `data/usage/UsageTrackingProvider.kt`，覆盖统一 Provider 入口的流式与非流式文本调用，每次调用终结保存一条记录；流式 usage 先合并再记账，失败或取消时保留已收到的计数，外部重试和工具续跑独立累计，Claude 内部暂停续跑沿用 Provider 已累计的用量。首字计时使用单调时钟，从收集流开始到首次非空正文、思考、工具或图片响应；非流式不计首字样本。

`TokenUsageDatabase` 是 `noBackupFilesDir/token_usage.db` 中的独立 Room 数据库，结构导出在 `app/schemas/me.rerere.rikkahub.data.usage.TokenUsageDatabase/`，不修改聊天库版本或备份 schema gate。统计不随聊天删除、日志开关/清理或备份恢复变化，也不随备份迁移。原用量表只含供应商/模型标识及名称、请求开始时间、Token 和计时；2 版新增独立的 `cache_request` 表并通过 Room 1→2 自动迁移保留原记录；3 版通过 2→3 自动迁移为缓存样本增加可空的 `reusableInputTokens`，旧记录保持未知，不回填或影响原中位数。缓存样本另存请求类型、可信等级、采样判定、完成时间及间隔，不保存正文或凭据。写入在不可取消的 IO 段内完成，写入失败提示统计可能不完整，不阻止聊天。

`TokenUsageDao` 按请求开始时间的左闭右开区间做 SQL 聚合，再由 `UsageStatsVM` 组合供应商/模型筛选与分组。默认选择“24小时”，按当前时间向前推 24 小时，并在页面订阅期间每分钟更新范围；近 7 天、近 30 天及自定义日期继续使用本地时区的整日边界。缓存总量为缓存读取量，已含在输入中；“缓存命中率”按所选日期、供应商和模型范围内缓存读取 Token 总和除以全部输入 Token 总和，未上报缓存读取的请求输入仍计入分母，缺失读取量不估算；全部未上报时显示“未上报”，累计 Token 优先采用上报总量。供应商选项由 `usageProviderOptions` 使用日期范围内的全部分组汇总排序，不受当前供应商或模型选择影响；仅显示仍在配置中的供应商（包括无用量的供应商），已移除的供应商不再出现在选择列表，历史用量记录与汇总保留。`UsageOptionSheet.kt` 提供可搜索选择面板，`UsageMetrics.kt` 的用量汇总和明细卡片以紧凑三列同排显示累计 Token、缓存命中率和平均首字响应，均使用筛选后的 `UsageTotals`；下方显示“缓存复用效率”和有效请求数，使用同范围的 `CacheReuseTotals`，折叠明细时仍显示。Token 用量页达到 1,000 Token 即使用 `k` 单位，最多保留两位小数，例如 76,813 显示为 `76.81k`；不足 1,000 保留完整数字，达到 10 万使用 `m`，超过 10 亿沿用 `B`；请求与上报次数保持整数显示。展开明细可查看输入、输出、缓存读取 Token 及请求、上报与计时次数，首字响应不重复展示。统计口径集中在 `UsageStatsContent.kt` 的说明弹窗。无记录使用独立空状态，未上报显示“未上报”，已上报且为零的计数正常显示 0，无有效命中率或首字计时样本显示“暂无样本”。采集和筛选回归位于 app `data/usage/` 单元测试，展示回归为 `UsagePresentationTest`；Room 日期与排序设备测试为 `TokenUsageDatabaseTest`，Compose 操作回归为 `UsageStatsInstrumentedTest`。


缓存采样与用量账目独立；统计页订阅缓存样本的全量聚合，展示“缓存复用效率”和有效请求数，不展示单次命中率中位数。生成入口仅为聊天设置 `cacheSamplingContext`，标题、摘要等辅助生成不进入采样。统一装饰器通过 `CacheUsageStore` 为一次上层调用安装观测器；各协议在最终请求体构造后调用 `beginCacheRequest`，逐个实际协议请求结束时形成样本，在上层调用结束的不可取消 IO 段批量入库。HTTP 客户端内部重连和重定向不另计数。采集独立于运行日志，原有 Token 账目不重复累计。

`CacheSamplingTracker` 以会话、实际供应商、模型及接口维护最多 64 个已成功完成的请求参照；无论是否命中过缓存、是否上报缓存计数，成功请求均可更新参照。失败、取消不替换参照，较早开始但较晚完成的请求不覆盖新参照。重启或淘汰后显式记录重新建立基准。系统提示、工具定义和参与比较的配置相同，历史消息原样保留且仅追加或完全相同，才确认前缀关系。前缀采样忽略各协议的最大输出 Token 设置：Chat Completions 的 `max_tokens` / `max_completion_tokens`、Responses 的 `max_output_tokens`、Claude 的 `max_tokens` 和 Gemini 的 `generationConfig.maxOutputTokens`。同名的工具参数、历史内容及 Gemini 的其他生成配置仍参与比较。Claude 协议允许位置的缓存标记先移除后比较，工具参数内同名字段仍按内容比较；规范化与现有缓存诊断共用 `CachePromptEncoding.kt`。进程内指纹不落库；服务端托管历史、无法解析的提示布局或超过 2048 条实际消息时归入 C，明确缓存关闭时不估算前缀；这些记录的有效用量仍参与中位数。更换端点、API 模型或缓存策略形成独立配置分段；客户端凭据变化时不确认当次前缀。

A级要求前缀已确认且前次实际总输入计数已知；B级保留前缀已确认但前次计数未知的请求。采集不再按模型名称、接口或预设缓存门槛决定 A/B，自定义模型别名与短输入同样可成为 A 级。旧版 `BELOW_THRESHOLD` 记录按 B 保留在宽松计算中，不改写原记录。无法确认前缀的 C 类不参与前缀复用效率，但只要本次计数有效即可参与中位数。采样不改变请求或启用后台调用。缺失用量、缺失读取计数、异常输入或读取计数分别记录；负数、零输入和读取大于输入不作为命中样本。

`CacheSampleDao` 先按日期、供应商、模型及用途筛选，为每个供应商/本地模型/API 模型/接口/配置分段固定最近 100 次候选连续请求，按开始时间及本地记录编号降序稳定排序；随后按指标要求筛选有效计数，不向前补齐。`loadSummary` 固定普通聊天，合并各分段窗口内输入量和缓存读取量有效的请求计算“单次命中率中位数”，不依赖可信等级、前缀判定或前次输入量，不对分组中位数再取中位数。单次命中率为读取/完整输入，每次请求等权；偶数个有效样本取中间两个值的算术平均。明确零命中保留，缺失与异常不补零，无有效样本时中位数为空；严格与宽松模式使用相同候选窗口。整体“缓存命中率”仍取完整时间范围的 Token 账目，不受连续请求类型、可信模式或 100 条窗口影响。没有当前用户历史的普通首次请求仅预热；工具及内部续跑均为候选。采集继续保留原有判定及间隔字段，但不计算或展示平均值、零/高命中占比、覆盖率、间隔分组与采样详情。

底层 `loadSummary` 保留最近 100 次普通聊天候选窗口的前缀复用计算，供原采样接口使用。统计页的“缓存复用效率”使用 `CacheSampleDao.observeReuseGroups`：在完整日期范围内选取 candidate、ELIGIBLE、A 级且前次输入量已知的请求，包含普通聊天、工具和内部续跑，按有效缓存读取总和除以对应前次完整输入总和计算；通过 `CacheReuse.kt` 组合供应商、模型和汇总，按 Token 量加权，无 100 条窗口限制。`CacheSamplingTracker` 在完整前缀关系已确认、前次实际输入量为已知正数时，随请求样本保存前次输入量，不限制模型名称、接口或预设缓存门槛。页面聚合排除前次输入量超过本次输入、负数、缺失及缓存读取超过本次完整输入的记录；读取超过前次输入仍保留，因本次可能缓存上次输出等新增内容，比值可超过 100%，不截断。明确零命中保留，无有效样本显示“暂无样本”。历史中已存 `reusableInputTokens` 的有效记录自动纳入；更早记录缺少会话及前后请求关联，不能按相邻时间或固定增长量可靠回填。筛选使用本次请求开始时间，前次请求可位于日期范围外。该值以前次输入量为参照，不能单独判定客户端或服务端故障。

数据计算位于 `data/usage/CachePerformance.kt`、存储为 `CacheUsageStore.kt` 与 `CacheSampleDao.kt`。相关回归包括 ai `CacheSamplingTrackerTest`、`CacheOutputLimitTest`、`CacheRequestTransportTest`，app `CachePerformanceTest`、`CacheReuseTest`，设备 `CacheSampleDatabaseTest`、`CachePerformanceInstrumentedTest` 及原有用量测试。旧版用量无法可靠回填成缓存样本。

聊天生图通过 `generate_image`、`edit_image` 和 `list_chat_images` 工具接入。每个助手在“本地工具 → 聊天绘图”中独立开关，`Assistant.enableChatImages` 默认开启并随助手设置保存；关闭后不注册这三项工具，也不注入其系统说明，旧任务手动重试同样检查开关。独立生图页沿用全局模型设置。`generate_image` 仅接收必填 `prompt` 和可选 `size`、`count`，始终从文字创建图片；旧调用多带的图片编号或保留构图字段会被忽略，不查询参考图。`edit_image` 接收参考图编号，省略时使用当前分支最近的图片；保留人物或构图也使用该工具。按相同文字重画时，先用 `list_chat_images` 取得原提示词和尺寸，再显式传给 `generate_image`。`ChatImageTools.kt` 从当前选中原件解析图片编号与历史要求，`ChatImageExecution.kt` 在发送请求前及每张成图保存后同步提交任务状态，`ImageGenerationService.kt` 与独立生图页共用 OpenAI 兼容图片接口。任务要求、参考编号和状态存入工具 metadata，成图作为托管附件保存在工具输出中，随聊天导出与备份，无新增数据库表。文字模型接收图片编号，看图模型可接收成图；上下文摘要不影响工具从原件查找图片。生图模型及参考图能力在模型配置页设置。图片请求关闭连接失败自动重发，同一用户轮内相同请求复用任务记录；手动重试建立新工具调用并保留原要求。文生图省略尺寸时使用 `auto`；图生图省略尺寸时依次取 `previous_image_id` 的已存尺寸、第一张参考图的已存生成尺寸、`auto`，显式 `auto` 覆盖继承。参数定义限定标准像素格式，执行前兼容乘号、大写 X 与分隔符两侧空格。参数错误返回 `status=invalid_arguments`、`request_submitted=false`、字段及原值，并接入工具校验反馈；程序按已保存的失败工具组限制同一真实用户轮内最多纠正一次，再次失败后关闭工具调用并说明未完成部分。实际生图失败、取消和中断仍需用户明确要求重试。

### 视频观察

`read_video` 和 `list_chat_videos` 为 Code Mode 内置延迟工具，无须安装或启用 Skill。工具目录只发送用途摘要，完整参数及示例通过 `api(name)` 查询。用户上传的视频在模型请求副本中替换为稳定编号；原附件、消息及分支保持不变。编号按原消息与内容位置生成，在记忆时间线拆分消息前投影。`list_chat_videos` 从当前选中原件查询，能找回被摘要覆盖的视频，拒绝其他分支或合成消息的编号。模型不支持工具时保留原视频请求路径。

`read_video` 默认 `sheet`，一次返回视频信息及最多 16 帧的时间戳拼图；`probe` 仅返回信息；`frames` 按时间点或区间返回清晰画面；`changes` 返回相邻采样画面变化较大的候选区间。视觉操作要求当前模型支持图片输入，工具结果图片由现有 Codemode 链自动传给模型；脚本应显式输出时间信息。工具不分析音轨。返回时间来自实际解码帧，以首个视频样本为起点，按目标时刻已显示的画面取样，相同源帧只返回一次；抽样不能证明全程没有某事件。

`data/media/video/` 负责参数与采样预算、Android `MediaExtractor`/`MediaCodec` 解码、旋转、YUV 转换及时间戳拼图；`data/ai/tools/ChatVideoTools.kt` 负责工具与请求投影，`ChatVideoReader.kt` 负责附件和工作区访问。只处理本地 MP4，帧像素不超过 4K。聊天输入必须属于当前分支及托管附件目录；工作区输入沿用 `/workspace` 规范化、助手/会话归属校验及 Repository 导出校验，最多 512 MiB，暂存副本在调用结束后移除。

单次区间精查最多 60 个采样点，变化扫描最多 240 个；截断结果返回 `next_start_s`。解码全局串行、单次最多 120 秒，图片总量最多 24 MiB。同一生成过程复用最多 8 项未变化的输入及参数结果；返回图片作为托管附件参与聊天保存、导出和备份，无新增数据库结构。失败或取消时清理尚未交付的成图。回归入口为 `VideoReadRequestTest`、`ChatVideoToolsTest`、`VideoContextIntegrationTest` 及 `VideoObservationInstrumentedTest`，覆盖采样预算、分支/记忆投影、真实解码时间与旋转、图片传输及取消。

### 搜索结果

`data/ai/tools/WebSearchContent.kt` 在模型请求前，将内置 `search_web` / `scrape_web` 和 Tavily MCP 搜索、提取结果整理为标题、网址和正文列表。正文完整保留服务商返回的文本，优先使用 `raw_content` / `rawContent`；搜索服务只返回摘要时，需要通过网页读取工具获取页面内容。失败结果保留网址及错误信息，未知格式原样传递。

整理仅作用于模型请求副本，工具原始返回仍随会话保存，供界面、导出和备份使用，不依赖工作区，不修改数据库结构。历史摘要仍按模型配置生效。

搜索和网页读取详情仅在返回内容包含对象形式的结果列表时使用专用预览；字符串、空值、错误或格式不匹配的结果使用通用详情，保留原始输出。

回归测试：app `data/ai/tools/WebSearchContentTest.kt`、`data/ai/WebSearchPromptIntegrationTest.kt` 和 `ui/components/message/tools/WebToolPreviewTest.kt`。

### 工具调用校验与恢复

工具审批与执行前检查名称、JSON 对象、必填字段、类型及工具声明的参数约束。无效调用不执行，原始调用和失败原因随会话保存；模型请求副本同时移除该调用及结果，并在原工具组之后生成普通文本校验反馈。反馈附上已知工具名、遮盖凭据后的原参数及参数定义，未知工具名只反馈可用工具列表；要求逐条修正。同组正常调用和结果保留，不重复执行。反馈不写入系统提示或工具定义，位置和内容在后续请求中保持稳定；正常请求内容保持不变。Gemini 工具定义保留枚举允许值，与本地检查保持一致。

被校验拦截的调用在聊天步骤标题中标为“未执行”，展开后显示原因，详情使用通用预览。搜索关闭时，内置 `search_web` / `scrape_web` 不加入工具列表，普通调用和 Codemode 均按当前列表拒绝不可用工具。

每个真实用户轮最多提供 3 轮模型纠错，同一组并行失败只占一次记录；同一工具、参数和错误连续出现两组时提前结束纠错，比较时忽略 JSON 对象键顺序。次数由保存的失败工具记录恢复，审批续跑或重新进入会话不会重置。达到上限后，追加一次关闭工具调用的正文请求，保留已有结果，说明未完成部分；请求限制在自定义请求体合并后生效，Gemini 同时移除内置搜索和网页读取。收尾请求返回的新工具调用不执行，未返回正文时显示查询未完成。普通执行异常仍沿用工具错误结果，不按参数错误丢弃。

### Code Mode

`GenerationHandler` 在模型支持工具且存在可用工具时注册原生 `codemode(code)`，无需工作区或额外 skill。内部保留完整工具集；明确标记 `deferToCodemode` 的免审批 MCP、搜索和工作区工具只在 `codemode` 内提供。系统提示按工具名固定排序，默认仅发送名称、最多 160 字符的用途摘要及 `inputSchemaDeferred`；只有 `workspace_capabilities`、`workspace_list_files`、`workspace_read_file` 可以提前发送完整定义，且每项紧凑 JSON 不超过 3000 个 Unicode 字符。工具搜索和参数查询统一通过 `api()`：已知工具缺少完整参数时，用 `api(name)`；多个工具用 `api(...names)` 一并查询；不知道工具名时用 `api({query: "关键词", namespace: "workspace", limit: 6})`，其中 namespace 可省略、按工具名前缀筛选，limit 接受 1..20。返回数组中的每项保留完整参数约束，工作区工具同时返回操作示例，搜索后无需再次查询定义。`api()` 无参数时列出当前工具名称与摘要，无匹配时返回空数组；每次最多接受 20 个查询，批量结果按工具名去重。当前对话已有完整定义时直接复用。查询结果随工具消息向后追加，不改写系统目录或普通工具列表。图片、记忆、技能、提问和需要审批的工具保留普通入口；普通工具仅发送用途说明及正式参数表。`data/ai/codemode/` 负责目录、脚本选项、内部调度和执行记录；`AndroidCodemodeVm` 通过 JNI 使用 `workspace` 模块的独立 `libcodemode`。脚本辅助代码基于 Pi `@earendil-works/pi-codemode` 1.4.0 的 prelude，查询入口参考 Pi 1.9 的 `api()` 设计，原生引擎为 QuickJS-NG 0.18.0，来源与许可见 [UPSTREAM.md](../UPSTREAM.md)。
脚本支持顶层 `await` / `return`、`tools.<name>(args)`、`text()`、`console`、`image(base64DataUrl)` 和 `exit()`；`api()` 按当前助手的工具列表查找名称和实际参数定义，脚本只提供这一种查询入口。工具名称可使用方括号原名访问，避免标识符转换冲突。单个文本结果若为 JSON，交给脚本时转换成 JSON 值；其他文本保留字符串，混合内容使用内容数组。完整中间文本结果交给脚本，正常完成时模型收到脚本选择的输出；脚本失败、超时或取消时，程序将已成功调用的结果预览和各项状态补入输出并与终态一同保存，按输出预算为每项结果分配空间，截取内容标记 `resultTruncated`。文件工具返回的图片同时保留为模型可见图片。独立调用使用 `Promise.allSettled`。已完成的写入不会自动重试。`store` / `load` 仅在本次脚本内使用，不跨调用持久保存。

内部调用执行前使用普通工具的参数校验，并继续走原工具的路径、助手／会话归属及访问锁检查。需要审批的调用返回错误，要求模型从普通入口申请；记忆工具、技能、提问及聊天图片工具保留普通入口，避免绕过记忆模式投影及独立任务流程。MCP 的 `isError` 和连接失败在脚本中表现为可捕获的异常，优先使用 `structuredContent`，兼容仅返回结构化数据的工具。Codemode 内的 `tavily_search` 将结构化、JSON 文本和 Tavily 的纯文本搜索结果统一为带 `results` 数组的对象。独立的 `eval_javascript` 不向脚本开放，JavaScript 计算直接在当前 VM 中完成。显式允许并行的读取最多同时 4 项，其他操作等待前面的读取完成并保存结果后再执行。内部参数、结果预览、状态和错误写入现有 Codemode metadata，保存成功后才把结果交回脚本；最终输出与终态一同持久化，恢复不会自动重放已完成脚本。状态保存与消息发布分开：超时、取消和异常清理期间只保存，消息由生成协程发布；保存或发布失败直接停止生成，不再转为工具输出重发。执行详情沿用现有显示与导出，发送请求和生成摘要时去除本地 metadata。

每次执行创建新的 QuickJS VM，运行在专用后台线程，最多同时存在 2 个 VM，关闭后才释放名额。VM 堆上限 32 MiB、栈上限 512 KiB，不注册文件系统、网络、模块加载器或宿主对象，禁用阻塞式 `Atomics.wait`；对外操作通过工具完成。默认时限 60 秒，可用首行 `// @options: {"timeout_ms":60000,"max_output_tokens":2000}` 调整，时限范围 100～180000 毫秒，输出预算范围 1～16000 token，按每 token 4 个字符估算。每脚本最多 128 次工具／辅助函数调用，单次参数最多 256 KiB，工具结果最多 4 Mi 字符，脚本输出／返回值最多 256 KiB、1000 项；本地参数和结果预览各最多 8192 字符。输出预算超限会截取并标记，脚本总输出超限则失败。原生中断检查同时覆盖执行指令和分批处理的异步任务；取消时停止后续调用、等待正在运行的调用收尾，关闭 VM 后返回，已完成的外部操作保留。

日志 JSON 导出去掉缩进和可由默认值恢复的空字段，保留必需空字段、原始 JSON 中有意义的空值、零值、布尔值及全部错误记录；旧读取器继续使用 schema 7。

Code Mode 的 MCP 结果转换失败由 `data/ai/mcp/McpResultDiagnostics.kt` 附带调用输入与响应诊断交给 `NestedToolObservation`，`ChatLogStore` 通过 `data/log/McpResultDiagnostic.kt` 构造同一条 `ToolFailure`，保留原异常类型、实际执行参数及服务器编号，失败阶段为 `MCP_RESULT`。新增可选 `mcpResult` 字段属于 ERROR 类别，不依赖 CACHE／REASONING；关闭 ERROR 或调用成功时不采集响应。诊断保留 `isError` 的空值／真假、解析原因、全部内容块的类型计数、前 16 块的类型与文本片段、结构化返回片段，以及原始字符数、截断和省略块数。先遮盖输入及配置中已知凭据和常见敏感字段，再按每项 8192、合计 32768 字符限制片段；不保存非文本内容块的二进制数据。导出沿用错误条目的序列化，不需要任何请求日志。回归入口为 app `data/ai/mcp/McpResultDiagnosticsTest.kt`、`data/log/McpResultDiagnosticTest.kt` 和现有 `CodemodeMcpResultTest.kt`。

回归测试：app `data/ai/codemode/CodemodeApiTest.kt`、`data/ai/codemode/CodemodeToolRoutingTest.kt`、`data/ai/codemode/CodemodeRunnerTest.kt`、设备 `data/ai/codemode/CodemodeInstrumentedTest.kt`，以及现有 `CodemodeContextCompressionTest.kt`、`ToolInvocationExecutorTest.kt` 和 `CodemodeToolContentTest.kt`。

普通工具由 `GenerationHandler` 收尾，Code Mode 由 `observeNestedTool` 包住参数校验、执行及返回值转换。每个调用独享 `ToolCallInputContext`，MCP 在其中补齐服务编号、归一化参数、耗时及转成文本返回的错误。托管调用由外层记录一次终态，直连调用由 MCP 自行记录错误。`workspace_search` 只在 RE2 编译失败时给出转义或字面匹配提示，不重写查询。

`ChatLogStore` 在 ERROR 开启时异步合并工具统计。`ToolStatsFile` 保存按分钟归并的计数和毫秒直方图，读取最近 24 小时，启动压实，清空日志同步清除。统计单位为进入执行的工具，不计校验失败、取消、脚本外壳及辅助查询；冷却拦截计一次失败；一次调用中多次限流只计一次，重试按额外换钥次数、恢复按最终成功的调用数统计。P95 取第 ceil(0.95 × N) 个耗时。导出保留 schema 7 与原 `requestCount`（缓存样本数），增加 `cacheRequestCount`、`toolCallCount` 与 `toolStatistics`，不从旧错误推算成功率。测试入口：`ToolStatisticsTest`、`ToolInputLoggingInstrumentedTest`、`ToolStatisticsInstrumentedTest`、`WorkspaceSearchHintTest`。

### MCP 多密钥

`McpCommonOptions.keyPool` 保存最多 20 条 API 密钥、轮换方式、传递位置、参数名和值格式。`McpApiKeys.kt` 负责配置校验、批量解析及旧 URL / 请求头密钥迁移；OAuth 配置沿用原有授权流程，不迁入密钥列表。`McpApiKeyConfigure.kt` 提供基础设置卡片、独立管理页和连接检查。密钥异常后的重试由每个工具的 `retryOnKeyFailure` 控制，Tavily 搜索和提取默认开启。`TavilyToolError.kt` 仅识别这两个工具的顶层结构化／JSON 错误；即使 MCP 外层 `isError=false` 或缺失，也保留实际状态码与 `detail.error`，供 Code Mode 报错和密钥失败分类共用。正常结果正文不做额度关键词匹配，普通参数或服务器错误不触发换钥，错误响应不计成功次数并继续遮盖凭据。原始 `isError` 保留在诊断中，额度识别不改变逐次轮换／故障转移设置。回归入口为 `TavilyToolErrorTest.kt` 和 `McpKeySessionPoolTest.kt`。

`McpKeyRotation` 统一分配密钥；轮换位置、冷却截止时间、失效与额度状态存入本机 `mcp_key_runtime` 私有设置，只记录凭据绑定的 SHA-256 摘要，不重复保存密钥。密钥内容、地址或传递方式变化后，旧状态不再适用。密钥列表仍随主设置备份，运行状态单独保存在本机。

`McpKeySessionPool` 按密钥复用独立 MCP 会话，最多同时执行 4 项、按需缓存 20 个连接，闲置 5 分钟后由定时清理关闭。修改或删除凭据后，已开始的调用完成再关闭旧连接。一次调用最多选择 3 条不同密钥，总时限由常规页的“MCP 请求超时时间”设置，默认 30 秒；取消立即停止后续尝试。明确的认证、限流、额度错误更新密钥状态，网络、普通权限和参数错误不切换。HTTP `Retry-After` 支持秒数和日期；服务明确提供恢复时间时按时恢复，否则限流默认冷却 60 秒，失效与额度用尽需修改或补充后重新检查。

普通连接按服务配置在进程内冷却，多密钥按原有单钥状态轮换。两者识别 Parallel 免费层限流，优先遵循 HTTP `Retry-After`，否则免费层按 60～960 秒退避；普通连接无恢复时间的额度或密钥错误暂停 5 分钟，OAuth 授权仍走原流程。`McpServiceGuard` 在两次连续非排队超时后暂停服务 30 秒；更换配置清除旧状态，工具元数据变化不重置。`McpCallTrace` 使用单调时钟记录排队、传输启动、协议初始化与工具同步、等待响应和结果处理；复用连接不会重新计握手。失败记录的 `input.mcpTiming` 包含阶段、总耗时和每次尝试的分类，不含凭据。回归入口为 `McpServiceGuardTest` 与本地 HTTP/SSE 集成测试。

`Settings.mcpRequestTimeoutSeconds` 接入 DataStore 与完整设置备份，旧设置默认 30 秒。常规页的 `McpRequestTimeoutSetting.kt` 接受正整数秒数，保存后从下一次调用生效；`McpManager` 为密钥池提供最新设置，普通连接通过 `McpSessionRegistry` 读取同一值，两条路径的 SDK 请求时限同步使用该配置，MCP 传输不再使用固定的读取超时。Code Mode 仍独立执行脚本时限，不由此设置覆盖。`McpRequestTimeout.kt` 统一超时提示并保留父协程取消语义，多密钥尝试共用一次调用的总预算。相关回归为 `McpRequestSettingsTest`、`McpRequestTimeoutTest`、`McpKeySessionPoolTest` 和界面 `McpRequestTimeoutInstrumentedTest`。

`McpKeyClientFactory` 同时支持 Streamable HTTP 与 SSE；SSE 的后续消息请求也带上所选凭据。各凭据发现的工具名称与输入参数需一致，用户主动刷新工具时更新基准。连接检查只执行连接和工具发现；调用时继续根据实际结果更新额度和限流状态。

回归测试位于 app `data/ai/mcp/`，包括配置兼容、并发分配、连接释放、取消、HTTP / SSE 本地协议测试。

### 源码定位

以下路径相对 `app/src/main/java/me/rerere/rikkahub/`：

| 功能 | 入口 |
| --- | --- |
| 生成与会话服务 | `data/ai/GenerationHandler.kt`、`service/ChatService.kt` |
| 本机 Token 统计 | `data/usage/`、`ui/pages/stats/UsageStatsVM.kt`、`UsageStatsContent.kt`；DI 为 `DataSourceModule.kt` |
| 聊天生图与连续改图 | `data/ai/tools/ChatImageTools.kt`、`data/ai/ChatImageExecution.kt`、`data/ai/ImageGenerationService.kt` |
| 输入/输出转换 | `data/ai/transformers/Transformer.kt` |
| AI 文件与有限命令工具 | `data/ai/tools/WorkspaceTools.kt` |
| 历史参考工具 | `data/ai/tools/ConversationTools.kt` |
| 工作区与运行协调 | `data/repository/WorkspaceRepository.kt`、`data/workspace/` |
| 本地 Python 执行与工作进程 | `data/workspace/python/AndroidWorkspacePythonExecutor.kt`、`data/workspace/python/WorkspacePythonService.kt`、`app/src/main/python/workspace_runner.py` |
| 可携带备份 | `data/workspace/WorkspaceArchiveService.kt` |
| 会话编号、归属、持久化 | `data/repository/ConversationRepository.kt`、`data/db/dao/ConversationDAO.kt` |
| 总结内容选择、分块 | `data/summary/ConversationSummary.kt` |
| 记忆查询与仓储 | `data/db/dao/MemoryDAO.kt`、`data/repository/MemoryRepository.kt` |
| FTS 查询与索引 | `data/db/fts/MessageFtsManager.kt` |
| 数据库版本与迁移 | `data/db/AppDatabase.kt`、`data/db/migrations/` |
| 历史选择与聊天 UI | `ui/pages/history/`、`ui/pages/chat/` |
| 人工终端 | `ui/pages/extensions/workspace/WorkspaceTerminalPage.kt` |

工作区核心在 `workspace/src/main/java/me/rerere/workspace/`：`WorkspaceManager.kt`、`KotlinWorkspaceShellRunner.kt`、`PortableWorkspaceRuntime.kt`、`WorkspaceFileSystem.kt`。旧 PRoot/共享 Linux/apt 实现仍有源码，但不是默认运行链路，APK 打包排除 PRoot 与 termux native 库；QuickJS 和 `libworkspace` 保留。

## 5. 工作区与安全边界（当前实现）

### 文件工具

AI 文件读写、编辑只接受 `/workspace` 或其子路径，走工作区文件区 API。路径规范化须拒绝越界、空字节、相邻前缀目录和外部目录；授权还要核对助手/会话的工作区归属。不能把描述文字或用户审批当成路径检查的替代品。Android 内部物理路径仍被拒绝，错误反馈指引模型通过 `workspace_list_files` 获取逻辑路径；Python 临时产物需先保存到 `/workspace`，不通过剥离路径前缀自动映射或放宽访问边界。

### 工作区页面与文件操作

- 聊天输入框上方显示工作区名称和当前目录，可直接打开文件页、切换工作区或创建并绑定。绑定属于助手，切换时显示影响范围。聊天正文中用反引号标出的文件路径带下划线，可直接打开工作区文件或目录；`docs/面试指南.md` 等相对路径以会话当前目录为基准，`/workspace/...` 从工作区根目录定位。原生 Markdown 与 HTML 渲染共用 `ui/components/richtext/InlineCode.kt`，`ChatList`／`ChatMessage` 将当前目录传至 `rememberAppUriHandler`，通过 `SafeUriHandler` 校验后复用工作区导航。回归入口为 `WorkspacePathRenderingTest`、`SafeUriHandlerTest` 和设备 `ChatWorkspaceLinkInstrumentedTest`。
- “让 AI 处理”先核对助手与工作区归属，再把文件路径和任务带到聊天输入框。导航携带的文字和附件由 `ChatInputState.initializeFromNavigation` 在当前聊天页面的 ViewModel 生命周期内只初始化一次；发送、编辑草稿或移除附件后，从统计等页面返回不会重新回填或重复导入。回归入口为 `ui/hooks/ChatInputStateTest.kt`。
- 聊天输入的长文本转附件由 `ui/hooks/LongTextInputState.kt` 在输入变更阶段处理，`ui/components/ai/ChatInputContent.kt` 为普通输入框与全屏编辑器接入同一转换和后台文件保存；系统粘贴与输入法直接提交的大段文字都受现有开关和字符阈值控制。仅提取本次大段插入，保留周围草稿与选区替换语义，正常编辑已有长文不触发。保存期间暂停编辑与发送，失败恢复完整插入文字；清空或切换草稿使待处理结果失效，已创建但不再使用的附件清理。仅有附件的草稿也可发送。回归入口为 `ui/hooks/LongTextInputStateTest.kt` 和设备 `ui/components/ai/LongTextInputInstrumentedTest.kt`。
- 文件页按目录分页读取，显示总数，支持当前目录及所有子目录的名称搜索（不读取正文、不跟随符号链接），搜索结果显示相对当前目录的所在路径；未输入名称时仅列出当前目录。支持名称／修改时间／大小排序、新建、重命名、多选移动和删除。目录栏可直接跳转到上级目录，并保留各目录的滚动位置。
- 页面在前台时监听当前目录变化，AI 写入、编辑和命令生成文件后自动刷新；切换目录时取消旧请求并校验返回顺序。文件列表更新与空间统计分开，进入管理页时统计当前工作区的文件、HOME 和临时目录占用。管理页保留工作区信息、文件与运行文件占用及命令超时；工作区工具保留归属校验，执行时直接返回结果。
- 编辑器通过 ViewModel 保留草稿，显示未保存／保存中／已保存状态，离开前可保存、放弃或继续编辑。保存时在工作区写锁内核对原文件的 SHA-256，变化或删除时保留草稿并提供差异比较；用户比较后再次保存仍会核对最新版本。文本写入先写临时文件，再替换目标文件。
- Markdown 提供阅读与编辑切换，CSV／TSV 按表格预览，代码阅读支持高亮和行号，超过 512 KiB 的文本按页只读查看。查找范围为当前已载入的文件或页面。
- 新建、重命名失败时保留弹窗输入，导入文件夹显示已处理项数与当前路径，完成后显示实际保存路径。外部应用打开、导出和分享失败时显示错误。
- AI 文件写入结果显示内容摘要，编辑结果显示增删统计与差异，点击步骤可查看完整内容；命令与 Python 结果显示退出状态和输出摘要。文件结果保留本地 `workspace_id`／`workspace_path` 元数据，该元数据不改变发给模型的工具正文。
- 命令页显示并可切换 `/workspace` 内的执行目录，支持历史命令复用、输出选择复制、运行时长、完整日志入口和离开前取消确认。执行输出在命令完成后显示。

界面与状态代码位于 `ui/pages/extensions/workspace/`；聊天入口位于 `ui/components/ai/WorkspaceChatBar.kt`，文件工具摘要与详情位于 `ui/components/message/tools/WorkspaceToolUIs.kt`。目录观察、分页和保存检查通过 `WorkspaceRepository` 进入 `WorkspaceManager`／`WorkspaceFileSystem`，保持原有路径与工作区锁约束。

### 默认命令运行时与 Python

应用依赖注入在 `RepositoryModule.kt` 设置 `portableRuntime = true`，使用 `KotlinWorkspaceShellRunner`，不是 `WorkspaceManager` 构造器的默认值。支持有限命令、管道、重定向、`&&` 及 `python`/`python3`，不调用完整 Bash 或 apt，不提供任意 Linux 命令、交互式 PTY 或系统包管理器；Python 兼容 wheel 可按需在线安装。默认工作区页面无 Linux 安装、共享/私有切换和 apt 入口；终端为命令输入、执行、取消与结果历史。

`WorkspaceReminderTransformer.kt` 按全局、工作区根目录和当前目录读取 `AGENTS.md`；正文完全一致时只注入一次，并保留每个来源路径。去重后的正文保留最后出现的位置，维持不同规则的覆盖顺序；空白和换行不同的正文分别保留。

模型工作区常驻提示只保留路径边界、工具选择、分页、输出核对和临时文件规则；使用 Shell 或 Python 前，通过 `workspace_capabilities` 按需读取命令、依赖、操作符、路径和上限。循环、heredoc、通配符展开、命令替换、用户变量及 stderr 重定向不可用。`workspace_python(code 或 path, cwd, timeout)` 接受内联代码或工作区已有 `.py` 文件，两项必须且只能提供一项，源码上限均为 1 MiB。已有脚本直接传 `path` 执行；Android 内嵌 Python 环境不支持通过 `subprocess` 配合 `sys.executable` 再启动 Python。脚本路径经文件接口校验后执行，沿用工作区归属、独占锁、超时与进程终止检查，返回标准输出/错误、异常类型和源代码行号，以及 `createdFiles`、`modifiedFiles`、`movedFiles`、`deletedFiles`；兼容字段 `generatedFiles` 保留新建和修改文件，纯移动不列为产物。`workspace_list_files` 按页返回文件名、绝对路径、大小、修改时间和目录标记，每页最多 100 项；`workspace_read_file` 文本按从 0 开始的 UTF-16 字符位置分段读取，每页最多 12000 字符。两者的正整数 `limit` 超过上限时按上限取一页，使用 `nextOffset`/`hasMore` 继续读取。工作区写文件接受 `content` 作为 `text` 的别名，编辑文件接受 `oldText`、`newText`、`replaceAll` 作为 `old_text`、`new_text`、`replace_all` 的别名；同一字段存在不同值时在执行前拒绝。普通工具入口与 codemode 均在参数检查前执行相同的转换，历史调用保留原始参数。codemode 默认输出预算为 8000 字符，常用读取示例采用 `limit=1000`，每次返回一页及 `offset`、`nextOffset`、`hasMore`；JSON 转义和附加字段也计入输出预算。输出截断时先用原 `offset` 缩小页长或提高 `max_output_tokens` 重读，收到完整页后再推进；批量读取应先筛选或汇总再返回。`workspace_preview_csv` 通过 Kotlin 流式 CSV 解析器读取 UTF-8/BOM 表头、数据记录数和样本，不启动 Python，正确处理引号内换行，首条记录作为表头，后续空记录计入数据记录数。`workspace_preview_json` 支持 UTF-8/BOM 的 JSON 与 JSONL，返回顶层类型、准确记录数、顶层键、字段出现次数和类型计数及前 N 条样本；JSON 对象和标量计为一条，数组按元素计数，JSONL 忽略空行。字段摘要最多检查前 1000 条、保留 100 个字段，返回 `inspectedRecords`、`summaryComplete` 和截断标记，样本最多 20 条、合计 6000 字符。JSON 文件和 JSONL 单行各限制为 32 MiB、250000 个词元（键名、值和容器起始符），嵌套最多 64 级，JSONL 逐行读取，不启动 Python。`workspace_move_files` 接受最多 100 对绝对源/目标路径，先校验全部路径，再逐项移动文件或目录并返回 `movedFiles` 和 `failedMoves`；创建目标父目录，拒绝覆盖已有目标，取消时停止后续移动。Gemini 发送工作区工具的单个 JSON 对象结果时直接写入 `functionResponse.response`，避免再次包装为字符串；普通文本与其他工具的现有格式保持兼容。

常用文件处理优先调用 `WorkspaceNativeTools.kt` 中的内置工具，核心处理在 `data/workspace/WorkspaceNative*.kt`。工作区提示词要求模型先确认真实路径与字段，再按参数处理；预览、筛选、汇总、搜索、替换和去重示例随 `api(name)` 按工具返回。`WorkspaceNativeToolsTest` 从实际工具定义查询结果中提取示例，核对工具注册和能力清单、校验参数，并对真实测试文件执行所有示例、复核完整输出及原件。`workspace_csv` 支持筛选、选列、文本/数值排序，以及按列分组或整体 count/sum/mean/min/max；数字采用十进制计算，空白值单列为 missingCount，非法数字报错。CSV 转换要求表头唯一且非空、记录字段数一致，最多 100000 条记录、10000 组；预览流式计数，单条记录最多 1 MiB 字符、1000 列。`workspace_json` 支持对象记录筛选、顶层字段提取及 JSON 数组/JSONL 转换，保留缺失字段与 null 的差异，最多处理 100000 条记录。`workspace_text` 支持字面文本搜索、全部替换和保留首次出现顺序的逐行去重，输入最多 8 MiB，去重最多 100000 行。三个工具的输出最多 2 MiB，返回准确计数及有界样本；CSV/JSON 工具未给 outputPath 时只返回预览，交付完整结果须指定新文件。文本替换和去重必须给 outputPath。输入、处理和保存均在同一个工作区存储锁内执行，读写沿用助手/会话归属和路径校验，UTF-8 解码失败直接报错；内置文件处理共用一个后台执行线程，避免多个会话同时解析大文件。保存使用现有临时文件替换流程，拒绝覆盖已有文件，并返回 outputPath、createdFiles 和 generatedFiles；超限或功能未覆盖的任务由模型使用 Python。批量改名和归类使用 `workspace_move_files`。

跨文件检索使用只读原生工具 `workspace_search(path, query, regex, ignoreCase, recursive, excludeDirs, extensions, limit, contextLines, maxFileBytes)`，直接读取当前 UTF-8 文本，不建索引。默认递归、字面匹配、区分大小写，所有目录和扩展名均参与搜索；只有显式传入 `excludeDirs` 才按精确、区分大小写的目录名在各级跳过，同名子目录全部排除；参数拒绝相对路径和路径分隔符。`extensions` 可按后缀筛选。默认返回 50 条匹配行，每条前后各 2 行上下文，最多 100 条、前后各 5 行；路径为 `/workspace` 绝对路径，行列从 1 开始，列按 UTF-16 字符计数，同一匹配行只返回一次。`matches` 返回命中行列及从 0 开始的 `contextBlock` 引用，`contextBlocks` 将同文件重叠或相邻的上下文区间合并，区间内源文件每行只出现一次。每段摘录最多 500 字符并标出截断和起始列，命中信息与上下文合计最多 24000 个序列化字符。默认跳过超过 8 MiB 的单文件，`maxFileBytes` 最大 10 MiB；二进制、非 UTF-8、不可读文件和符号链接返回跳过原因；`skippedFilesCount` 统计跳过的文件/链接，`skippedDirectoriesCount` 统计排除或无法遍历的目录，目录内未遍历的文件不计入文件数。`scannedFiles` 统计已开始内容搜索的 UTF-8 文件，`examinedFilesCount` 还包含筛选后被跳过的候选文件。单次最多读取 64 MiB、访问 10000 个目录项、运行 10 秒，并限制正则读取字符次数。正则使用 RE2/J 的 RE2 语法，逐行匹配，拒绝回看、前瞻和反向引用；引擎直接读取带取消及时间检查的字符序列，Android 与 JVM 使用同一条检查路径。`scanComplete` 表示遍历是否完成，`coverageComplete` 和 `countsComplete` 还要求没有无法读取或不支持的文件，显式目录排除和非递归范围不计为覆盖缺失。`matchedLines`/`matchedFiles` 在完整计数时为准确值，否则为已经发现的数量；`truncated` 表示有匹配行未返回或扫描提前停止，摘录截断另在各摘录中标记。搜索沿用助手/会话归属校验、工作区只读存储锁、单后台线程和取消检查；`WorkspaceNativeSearchTest` 覆盖真实文件搜索、默认目录范围、显式排除、匹配模式、过滤、上下文、截断、跳过原因和路径边界。

Python 运行临时目录位于工作区外的本次执行目录，完成后自动清理，超时或取消时随工作进程会话目录清理。普通成功输出直接内联返回，不在工作区创建日志目录；失败、长输出或保存不完整时，仅将非空流副本保留在 `/workspace/.tmp/python-*`，供文件工具继续读取，已返回的路径不会随下一次执行删除。其他命令的长输出仍使用 `/workspace/.tmp/` 独立子目录，最终文件留在用户指定目录。Python 的单个流在内存保留 128 Ki 字符，在文件最多保存 8 MiB UTF-8 数据；`stdoutPath`/`stderrPath` 可由文件工具分段读取，`outputComplete=false` 标记保存不完整。文件变更列表比较大小、修改时间和文件标识；完整扫描时，依据同一设备和 inode 匹配唯一的源/目标路径以识别移动，移动且内容变化的目标同时列为修改。扫描最多 10000 个条目，各变更列表最多返回 500 项，超限设置 `fileListTruncated`，扫描不完整时不推断移动。生成编排中的长工具结果也保存在工作区内，并提供文件读取方法。绘图库在首次导入时配置，普通 CSV/JSON 脚本无需预加载 Matplotlib。交付前指引要求重新打开结果、核对记录和分组数量、区分字段缺失与数值为 0，并为计费和故障归因提供对应证据；统计与结论由模型按指引复核。

工作区保留独立文件区、HOME 和临时目录，命令路径映射为 `/workspace`、`/root`/`/home`、`/tmp`。Python 通过 Chaquopy 在同 UID、`exported=false` 的 `:workspace_python` 工作进程执行；正常完成、超时和取消后都终止整个进程并确认退出，未确认时保留终止待处理状态。该进程不是 Android isolatedProcess；路径映射与进程重建不构成安全隔离，不能声称阻止 Python 读取应用数据、调用原生能力或联网。AI 文件工具的 `/workspace` 路径边界和助手/会话归属检查不变。

普通工具调用由 `ToolInvocationExecutor.kt` 调度。`Tool.supportsParallelCalls` 默认关闭，内置搜索、网页读取、文件读取和历史查询显式开启；相邻只读调用每批最多并行 4 项，其他调用作为顺序屏障。结果在生成所在协程逐项持久化和发布，消息中的工具顺序保持模型原始顺序，持久化失败会停止后续调用。工作区只读权限检查和文件导出使用共享读锁，写入、命令、备份及权限变更使用独占锁；取消时保留已完成结果。旧执行记录的数据结构、显示、导出和中断恢复继续兼容。
### 旧 Linux 工作区迁移

- 迁移到独立 HOME，复制并核对旧私有 `linux/root`；已有独立 HOME 的工作区沿用其 HOME。
- HOME 文件、目录和父目录先持久化（fsync），再写入并持久化 runtime marker，完成后才删除对应旧 `linux`；迁移失败保留源数据，不靠删除目录解决冲突。
- 全部工作区迁移成功后才删除 `shared-linux`；任一工作区失败则保留公共源目录。
- 迁移与命令执行仍受工作区锁和运行协调约束；便携运行时不再使用公共 apt 审批链。

## 6. 记忆、检索、总结与数据库兼容

- 记忆 DAO 查询按 `id DESC`，页面、模型记忆正文及 `memory_tool` 返回仅使用编号与正文。模型编辑、删除操作校验当前助手或全局记忆归属。旧助手配置中的 `useLayeredMemory` 字段读取时忽略，已开启记忆的助手使用普通记忆；已有记录及数据库字段保留。
- 发送请求时按记忆开关过滤工具定义与历史调用；旧版分层工具调用及结果始终从请求中移除，并将旧 `memory_tool` 输入、结果收敛为普通字段。关闭记忆时移除历史记忆工具调用。原聊天记录保留。摘要格式 v3 不收录记忆工具输入与结果；旧摘要来源涉及当前模式不允许的记忆信息时回到原文重新处理。
- 普通记忆缓存优先保留会话前缀：初始基线固定在系统提示之后，修改和删除按编号在发生位置追加修订，后续工具调用与问答继续向后增长。记忆基线、修订及其来源校验随消息 JSON 保存，重启恢复同一排列；新生成的记忆块使用紧凑 JSON，修订仅附带简短应用规则，已有持久记忆块的正文逐字保留；取消按 4 KiB 自动合并，仅在上下文压缩建立新摘要时重建记忆基线。候选状态与请求原件一起提交成功后才发送，失败重试复用已保存状态。
- 历史参考与普通记忆是不同机制。FTS5 使用 `simple` tokenizer 与 jieba 查询，不是全库 Embedding。
- AI 历史搜索限当前助手、排除当前会话并控制同会话命中；App 消息搜索默认当前助手，可切换所有助手，同时匹配标题（包含匹配）与正文（FTS）。搜索结果的标题取自会话主表，时间展示与排序统一读取会话主表 `conversationentity.update_at`，不使用可能混有旧版文字时间戳的 FTS 时间列。索引可覆盖备选消息，不等同于总结的可见分支选择。
- 消息搜索输入超过 200 字时保留输入并提示缩短，查询失败可在原页面重试。命中备用回答时按节点与消息编号选择对应版本。重建索引使用整次 Room 事务，取消或失败回滚原索引，成功后自动刷新当前查询；索引写入与外层事务共用 Room 调度，避免跨线程嵌套事务。
- 标题包含匹配对 `%`、`_` 与反斜线按字面搜索。`data/db/fts/MessageSearchSnippet.kt` 将每次查询独立的 FTS 标记解析为原文及高亮范围；标题摘要按普通文本返回，界面不解析原文方括号。
- AI `conversation_read` 由 `data/repository/ConversationMessageWindow.kt` 按节点顺序读取有界窗口：命中节点返回指定消息，邻接节点只取当前选中版本，保留助手归属校验。`data/ai/tools/ConversationReadContent.kt` 优先保留命中消息，再按距离补邻接内容；每条最多 4000 字符，正文总量最多 12000 字符。搜索返回实际命中文字 `match_text`，读取时传入可围绕命中位置截取；返回 `offset`、`total_characters` 和 `truncated`，命中消息有后续正文时返回 `next_offset`，可用原编号及 `offset` 继续读取。旧调用可省略新增参数。回归入口为 `ConversationReadContentTest`、`MessageSearchSnippetTest`、`ConversationSearchSelectionTest`、`MessageFtsManagerQueryTest`，设备测试为 `MessageSearchContentInstrumentedTest`、`MessageSearchRecoveryInstrumentedTest`、`SearchResultItemInstrumentedTest` 和 `SearchPageInstrumentedTest`。
- 永久会话编号由 Repository 事务分配，全局唯一且删除不回收；新增/导入不能绕过分配路径。
- 总结来源 ID 必须属于来源助手；用户可以另选总结助手。仅整理当前可见分支的 user/assistant 文本和附件名，排除 system、隐藏 reasoning、工具输出与附件正文。
- 来源作为 user 权限的附加上下文放在最新用户要求之前，不创建隐藏消息节点。**`summaryContext` 会作为会话元数据持久缓存**，不能声称完全不落库。
- 大来源需要分块归并、上限、进度与取消；先检查来源规模，不能一次加载所有历史再假装实现了内存上限。

数据库版本为 **33**，以 `APP_DATABASE_VERSION` 为准。32→33 为会话增加可空的 `chat_model_id`，旧会话未选模型时沿用助手／全局默认；备份校验分别接受 31、32、33 的精确结构，旧版只在暂存副本迁移。修改 Room 结构要同步 entity、版本、迁移注册、`app/schemas/` 与迁移测试；恢复逻辑中的 schema gate 也要检查。保留编号、助手归属、消息节点和总结元数据。旧 JSON 中普通未知字段可兼容忽略，但旧多态工具类型需显式迁移测试，不做破坏性数据清理。

## 7. 备份恢复与隐私

当前备份与快照采用 v2：持久设置、可选数据库、工作区 TAR 与 manifest。每个工作区使用 `files.tar` 和 `home.tar`，不携带 Linux rootfs，不依赖源设备 ABI，也不恢复共享/私有 Linux 环境。旧“文件”选项只控制 upload/skills/fonts 等兼容项。

本地、WebDAV 和 S3 均使用可单独恢复的完整备份。包含附件目录时按备份内容整体替换，保留删除和空目录状态。恢复专用入口兼容旧 Linux v2 完整包：校验载荷后迁移聊天、设置、附件及工作区 files/HOME，丢弃 Linux 载荷并清空旧运行环境元数据。新导出与标准验证仍要求便携格式。

备份页依次为本地、WebDAV、S3、提醒，默认打开本地。`data/sync/LocalBackupExport.kt` 持有本地导出的进度与结果，`service/BackupExportService.kt` 在前台服务中执行打包、写入用户选择的目标及临时文件清理，期间使用独立常驻通知；页面离开不取消任务，成功、失败或取消后移除通知。目标文件关闭且临时归档清理完成后才更新备份时间；系统终止服务时取消当前任务，不自动重放。回归入口为 `ui/pages/backup/BackupExportInstrumentedTest.kt`。

已压缩附件采用 DEFLATE level 0，其他条目使用快速压缩；导出自检流式验证 TAR，不重复解压工作区。数据库快照遇忙重试，首次成功立即返回。

- **新导出不是加密包**，设置保留 API Key、URL、MCP token 和同步凭据。用户数据库与工作区也可能含敏感内容，禁止公开上传。
- 恢复入口拒绝增量备份、归档格式 v1、旧加密包和无 v2 manifest 的归档。旧加密辅助源码仍在，不代表当前入口支持旧加密包或自动加密。
- manifest 的长度与 SHA-256 校验解决完整性问题，不解决保密性或来源认证。
- 数据库备份涉及 WAL checkpoint；恢复有暂存、路径/符号链接校验、回滚记录，含数据库的恢复要求重启。
- 工作区源指纹只检测变更，不是冻结所有外部文件句柄的文件系统事务。备份时避免外部程序继续写入。
- 测试使用隔离 Debug 包或测试数据，不覆盖正式 App 用户数据库；失败不能靠删除用户工作区绕过。

模型、搜索、MCP 和同步调用会连接用户配置的远程服务；不要承诺完全离线或零数据外发。当前构建仍有 Firebase 相关依赖，是否启用以及运行行为需单独验证。日志或问题报告先脱敏。

## 8. 开发环境与首次构建

| 项目 | 当前配置 / 本机约定 |
| --- | --- |
| Gradle Wrapper | 9.5.0（`gradle/wrapper/gradle-wrapper.properties`） |
| AGP / Kotlin | 9.3.1 / 2.4.10（`gradle/libs.versions.toml`） |
| JDK | 本机推荐 21，示例 `C:/DevTools/jdk-21`；源码 JVM target 为 17，两者不是同一个概念 |
| Android SDK | compileSdk / targetSdk 37，minSdk 26；本机 `C:/Android/Sdk` |
| NDK | 28.2.13676358，当前 AGP 默认值，项目未显式指定 ndkVersion |
| CMake | 3.22.1（`workspace/build.gradle.kts`） |
| ABI | 默认 arm64-v8a；`-PtargetAbis=x86_64` 可单独构建模拟器包，两种架构可用逗号分隔 |
| App 版本 | `app/build.gradle.kts` 中的 `versionName` / `versionCode` |
| 本地 Python | Chaquopy 17.1.0；`.python-version` 固定 3.13.16，构建机完整版本必须一致 |
| Python 第三方依赖 | 默认不预装；通过 `python3 -m pip install` 在线安装兼容 wheel，所有工作区共享 |

1. 安装 JDK、SDK 平台 37、对应构建工具、NDK 与 CMake；将 `JAVA_HOME`、`ANDROID_HOME`/`ANDROID_SDK_ROOT` 指向实际目录。
2. 在仓库根建立 `local.properties`，它已被 Git 忽略。例如：

```properties
sdk.dir=C\:\\Android\\Sdk
```

3. 完整 APK 构建需要由项目维护者提供自己的 `app/google-services.json`，不要使用随机配置或提交私有配置。

构建会检查 `.python-version` 是否由当前 Chaquopy 提供，并核对本机解释器的完整版本；不匹配时停止。解释器按 `-PbuildPython`、`HEIMAO_BUILD_PYTHON`、`local.properties` 的 `python.executable`、默认 `python` 的顺序选择，验证后使用绝对路径。应用 Python 工作进程启动时再次核对完整版本。随包源码和标准库必须成功编译为 Python 字节码。CI 从同一 `.python-version` 配置解释器。

Python 默认仅提供解释器、标准库及 Chaquopy 运行所需组件，`app/requirements.txt` 为空，构建不安装第三方业务依赖。`workspace_packages.py` 在用户执行 `python3 -m pip install 包名[==版本]` 时首次在线下载 pip，并解析、下载兼容 wheel；安装源沿用清华 PyPI 与 Chaquopy Android wheel 仓库，不在设备编译源码；下载通过 Android 自带 HTTPS 连接并校验证书，pip 的依赖解析和下载复用同一连接适配。`python3 -m pip list` 列出当前依赖和已保留的其他环境；`--upgrade` 允许更新版本，`--force-reinstall` 用于修复。所有工作区共用 `Context.filesDir/python-packages`，与 HOME、缓存和执行临时目录分开；通过现有 Python 执行全局锁串行安装和运行。按 Python 兼容版本、运行时及设备架构区分环境，每个 wheel 写入独立目录，完整落盘后原子切换 `active.json`，重复安装复用已有依赖；安装包保存在当前兼容环境的共享 wheel 目录，后续增加依赖时复用下载结果，未指定升级时固定已有依赖版本。覆盖安装、升级、重启、结束执行及临时清理保留依赖；不兼容环境保留原文件并提示重新安装，安装失败保留原生效记录。共享依赖不随单个工作区删除，也不随工作区 HOME 备份迁移，换机后按需安装。`AndroidWorkspacePythonExecutorTest` 覆盖在线安装、跨工作区复用、临时清理、计算、中文绘图和 Excel 读写。Android 语言资源只打包应用已有的英语、日语、韩语、俄语和简繁中文。
4. 在仓库根执行：

```bash
./gradlew --version
./gradlew :app:assembleDebug
```

Git Bash 使用 `./gradlew`；PowerShell 使用 `.\gradlew.bat`。依赖来自 Google、Maven Central、JitPack 等，首次下载需要网络；不要因下载失败随意替换依赖来源。`mavenLocal()` 也在仓库配置中，比较构建结果时需留意本机工件影响。

产物位于 `app/build/outputs/apk/debug/`，Debug 包名 `me.rerere.rikkahub.debug`，可与正式包并存。如果机器资源不足可加 `--no-daemon --max-workers=1`，不把旧电脑的强制串行规则当作所有机器硬要求。

## 9. 验证阶梯与测试地图

所有命令从源码根目录执行；以下是操作指南，**不是本次执行结果**。

```bash
git diff --check
./gradlew :workspace:testDebugUnitTest --tests me.rerere.workspace.PortableWorkspaceTest
./gradlew :app:testDebugUnitTest --tests 'me.rerere.rikkahub.data.workspace.WorkspaceArchiveV2Test' -x :app:processDebugGoogleServices
python -m unittest discover -s app/src/androidTest/python -p 'test_workspace_*.py'
./gradlew :app:testDebugUnitTest -x :app:processDebugGoogleServices
./gradlew :ai:testDebugUnitTest
./gradlew :app:compileDebugAndroidTestKotlin -x :app:processDebugGoogleServices
./gradlew :workspace:compileDebugAndroidTestKotlin
```

`-x :app:processDebugGoogleServices` 仅用于绕开测试/编译任务的配置处理，不是完整 APK 或运行时 Firebase 配置方案。完整构建仍按第 8 节提供配置。

按需求扩大到 `:app:lintDebug`、其他模块单测与完整构建。旧报告提到 Lint、Windows `/bin/sh`、符号链接或网络测试基线失败；本次未复测，失败时依据实际日志区分环境、旧基线和新回归。

| 重点 | 测试入口（相对模块测试包） |
| --- | --- |
| 路径/工具边界 | app `data/ai/tools/WorkspaceToolsTest.kt` |
| 便携命令、HOME 迁移与故障恢复 | workspace `PortableWorkspaceTest.kt`；设备 `PortableWorkspaceInstrumentedTest.kt` |
| 内置 CSV/JSON/文本处理与路径 | app `data/workspace/WorkspaceNativeFilesTest.kt`、`data/ai/tools/WorkspaceNativeToolsTest.kt`、`data/ai/tools/WorkspaceToolsTest.kt`；workspace `WorkspaceNativeReaderTest.kt` |
| Python 路径、依赖共享与持久保存、进程终止与取消 | `app/src/androidTest/python/test_workspace_runner.py`、`test_workspace_packages.py`；app 设备 `data/workspace/python/AndroidWorkspacePythonExecutorTest.kt` |
| 工作区浏览、保存冲突与预览 | workspace `WorkspaceBrowserEditingTest.kt`、`WorkspaceRuntimeFilesTest.kt`；app `ui/pages/extensions/workspace/WorkspacePreviewTest.kt`；设备 `ui/pages/extensions/workspace/WorkspaceExperienceInstrumentedTest.kt` |
| 会话窗口、流式映射、增量保存和图片 | app `GenerationMessageSnapshotTest`、`LongConversationProbeTest`；设备 `GenerationConversationDeletionTest`、`AttachmentMemoryTest` |
| FTS 隔离 | app `data/db/fts/MessageFtsManagerQueryTest.kt` |
| 记忆与缓存 | app `data/ai/MemoryModeTest.kt`、`MemoryIsolationTest.kt`、`MemorySnapshotTest.kt`、`MemoryCacheContinuationTest.kt` |
| 总结与临时上下文 | app `data/summary/ConversationSummaryTest.kt`、`data/ai/GenerationHandlerContextTest.kt` |
| v2 备份/快照、安全、回滚、schema | app `data/workspace/WorkspaceArchiveV2Test.kt`、`data/workspace/WorkspaceArchive*Test.kt`、`data/workspace/WorkspaceSnapshotTest.kt`、`data/workspace/RoomSchema31Test.kt`、`data/workspace/SharedWorkspaceArchiveTest.kt`；设备 `data/workspace/PortableWorkspaceBackupInstrumentedTest.kt` |

上表 Kotlin JVM 测试分别位于 `app/src/test/java/me/rerere/rikkahub/` 和 `workspace/src/test/java/me/rerere/workspace/`；星号代表一组文件，不是一个文件名。

有已授权的测试设备/模拟器时：

```bash
adb devices
./gradlew :app:connectedDebugAndroidTest
./gradlew :workspace:connectedDebugAndroidTest
```

这会安装测试包并执行设备操作，先确认目标是可用测试设备。设备重点覆盖 `PortableWorkspaceInstrumentedTest`、`AndroidWorkspacePythonExecutorTest`、`PortableWorkspaceBackupInstrumentedTest`，以及 `MemoryDAOTest`、`ConversationSummaryDAOTest`、`Migration_30_31_Test`、旧版本迁移、FTS 和归档 schema gate。旧 PRoot/apt 测试仍用于遗留实现，不代表默认便携运行时验收；模拟器验证不等于正式 Release 发布。

通过 Kotlin 编译不等于设备验证，通过 JVM 测试也不等于 APK 与当前源码一致。没有设备或 Provider 凭据时明确记未执行，不能借用旧报告标“通过”。

## 10. 正式签名、发布与交付

仅在用户需要正式 APK 时执行；补文档不要求重打包。

`app/build.gradle.kts` 从根 `local.properties` 读取以下四项，均须配置：

```properties
storeFile=C\:/Users/jch/.android/heimao-ai-release.jks
storePassword=<仅本机填写>
keyAlias=heimao-ai
keyPassword=<仅本机填写>
```

密钥/口令只在安全本地位置和可信离线备份中保存，绝不写进说明、提交或随 APK 归档。缺字段不能认为已获得正确发布签名，也不能仅凭“构建成功”交付。

```bash
./gradlew :app:signingReport
./gradlew :app:assembleRelease
# 下列 Android SDK 工具需要在 PATH 中，或用其绝对路径
apksigner verify --print-certs app/build/outputs/apk/release/app-universal-release.apk
aapt2 dump badging app/build/outputs/apk/release/app-universal-release.apk
sha256sum app/build/outputs/apk/release/app-universal-release.apk
```

现有正式身份（证书指纹不是秘密）：

- 包名：`me.rerere.rikkahub`，显示名称：黑猫ai。
- 别名：`heimao-ai`。
- 证书 SHA-256：`a886a7c8dcb54e44df24ba8f79f14dd1325448b0614e329986c558f855bae2c7`。

每次核对签名连续性、版本、label、ABI、SHA-256；不同签名无法覆盖升级。不要为验证随意卸载用户正式应用。

交付前核对构建前后源码状态与时间戳。只比较 APK 与 `.kt` 文件时间并不充分；构建脚本、资源、native 文件、未跟踪源码也会影响产物。构建期间有影响 APK 的变更则重新构建，不交付错配包。

用户明确要求归档时才写 `../deliveries/`，按现有命名习惯附 `.sha256` 和 `.build.txt`，记录源码路径、commit、分支、脏工作树、版本、构建命令与结果、时间、大小、包名、签名校验以及设备安装/启动结果。没做的验收写“未执行”。

CI 位于 `.github/workflows/daily-build.yml`：每天或手动触发，使用 `KEY_BASE64`、`SIGNING_CONFIG`、`GOOGLE_SERVICES_JSON` secrets，生成 `nightly` 预发布。本次未验证远程 CI；当前 workflow 写 JDK 17，而本机推荐 JDK 21，后续升级应单独核对 CI 兼容性与签名身份，不直接承诺云端通过。

## 11. 常见问题

| 现象 | 检查与处理 |
| --- | --- |
| SDK 路径找不到 | 核对 local.properties 转义与 SDK 环境变量；不要复制整套 SDK |
| NDK 缺 source.properties / CXX1101 | 检查 28.2.13676358 是否为中断安装空壳，确认后正确重装；不要用 ndk.dir 绕版本 |
| sdkmanager 报代理 MalformedURLException | 检查 HTTP_PROXY/HTTPS_PROXY 是否为空字符串；只在该命令环境清除无效值，不改全局代理配置 |
| Google Services 任务失败 | 提供自己的正确配置；测试任务可按上文排除处理，完整 APK 不可据此跳过 |
| Windows Shell/链接相关测试失败 | 保存实际日志，在合适环境复测；不能当成本次改动自动免责 |
| 工作区 Python 无法运行 | 核对内置 Python、固定依赖、工作进程连接及终止状态；无需安装 Linux 或 apt |
| 便携迁移失败/工作区未就绪 | 检查 HOME 冲突、同步和 marker 状态，保留旧 linux/shared-linux，不删源绕过 |
| 备份恢复 schema 不一致 | 检查归档版本、迁移、schema gate 及实际错误；用隔离测试数据复现，不能删用户工作区 |
| APK 无法覆盖安装 | 比较包名、versionCode 和证书指纹；先备份，不自动卸载 |
| README/历史说明冲突 | 以当前源码、任务授权和对应版本的证据为准；旧路径/旧验收不作当前结论 |

## 12. 文档维护规则

变更功能时同步 README；变更模块、SDK、数据库、Shell/审批边界或备份格式时同步本指南及相关测试。发布结果放在对应构建记录，不把文档写成永久有效的“全通过”声明。新专题通过 [docs/README.md](README.md) 注册入口，历史报告保留并标记其适用范围。
