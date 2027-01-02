package me.rerere.rikkahub.ui.pages.chatlog

import androidx.compose.runtime.Composable
import me.rerere.ai.provider.CacheReadAssessment
import me.rerere.ai.provider.CacheWireComparison
import me.rerere.rikkahub.data.log.ChatLogEntry
import me.rerere.rikkahub.utils.formatTokenCount

private fun tokenPair(first: Int?, second: Int?): String =
    "${first?.formatTokenCount() ?: "未报告"} / ${second?.formatTokenCount() ?: "未报告"}"

@Composable
internal fun CacheRequestBody(entry: ChatLogEntry.CacheRequest) {
    val request = entry.request
    val comparison = request.comparison
    DetailRow("请求模型", entry.modelId)
    request.responseModel?.let { DetailRow("服务端返回模型", it) }
    DetailRow("渠道", entry.providerName)
    DetailRow("会话", entry.sessionKey?.takeLast(10) ?: "辅助请求")
    DetailRow("缓存结果", request.assessment.label())
    DetailRow("请求编号", request.requestId)
    DetailRow("生成步骤", request.stepId.takeLast(10))
    DetailRow("尝试 / 步骤内请求", "${request.attempt} / ${request.requestIndex}")
    DetailRow("耗时", "${request.durationMillis} ms")
    comparison.credentialAlias?.let { DetailRow("凭据匿名编号", it.takeLast(12)) }
    comparison.routingAlias?.let { DetailRow("路由匿名编号", it.takeLast(12)) }
    request.httpStatus?.let { DetailRow("HTTP 状态", it.toString()) }
    request.serverRequestId?.let { DetailRow("服务端请求编号", it) }
    request.errorType?.let { DetailRow("错误类型", it) }
    request.usage?.let { usage ->
        DetailRow("输入", usage.promptTokens.formatTokenCount())
        DetailRow("缓存读取", if (usage.cacheUsageReported == true && usage.cacheReadReported != false) usage.cacheReadTokens.formatTokenCount() else "未报告")
        DetailRow("缓存写入", if (usage.cacheWriteReported == true || usage.cacheWriteTokens > 0) usage.cacheWriteTokens.formatTokenCount() else "未报告")
    }
    request.usageObservation?.let { observation ->
        if (observation.inputDecreaseCount > 0) {
            DetailRow("输入用量回落", "${observation.inputDecreaseCount} 次")
            DetailRow("首次 / 末次输入", tokenPair(observation.firstInputTokens, observation.lastInputTokens))
            DetailRow("最小 / 最大输入", tokenPair(observation.minInputTokens, observation.maxInputTokens))
            DetailRow("客户端采用输入", request.usage?.promptTokens?.formatTokenCount() ?: "未报告")
        }
    }
    request.assistantContext?.let { assistant ->
        DetailRow("助手编号", assistant.assistantId)
        DetailRow("对话编号", assistant.conversationId)
    }
    request.tools?.let { tools ->
        DetailRow("工具定义数", tools.definitionCount.toString())
        DetailRow("历史工具调用与结果数", tools.historyCount.toString())
        DetailRow("本次返回工具调用数", tools.responseCallCount.toString())
        tools.definitions.forEach { definition ->
            definition.parameterSchema?.let { schema ->
                DetailRow("工具参数 ${definition.name.orEmpty()}", "${schema.parameterCount} 项 / 必填 ${schema.requiredCount} 项")
                schema.parameters.forEach { parameter ->
                    DetailRow(parameter.name, buildString {
                        append(if (parameter.required) "必填" else "可选")
                        append(" / ").append(parameter.type ?: "类型未声明")
                        parameter.allowedValueCount?.let { append(" / 允许值 ").append(it).append(" 项") }
                        if (!parameter.descriptionPresent) append(" / 无字段说明")
                    })
                }
                if (schema.undefinedRequiredCount > 0) DetailRow("参数定义错误", "${schema.undefinedRequiredCount} 个必填字段没有定义")
                if (schema.truncated) DetailRow("参数清单", "保留前 128 项")
            }
        }
        tools.responseCalls.forEach { call ->
            DetailRow("工具调用 ${call.callId.takeLast(12)}", call.name.ifBlank { "工具名缺失" })
            DetailRow("参数大小 / 接收完成", "${call.inputBytes} 字节 / ${if (call.complete) "是" else "否"}")
            if (call.wireSequences.isNotEmpty()) DetailRow("对应服务端分段", call.wireSequences.joinToString("、"))
        }
        if (tools.truncated) DetailRow("工具记录", "部分明细超出保存上限")
    }
    RequestComparisonBody(comparison)
    request.successfulCacheReference?.let { reference ->
        DetailRow("最近有缓存的成功请求", reference.comparison.previousRequestId.orEmpty())
        DetailRow("距该请求完成", "${reference.elapsedSinceCompletionMillis} ms")
        DetailRow("该请求缓存读取 / 写入", tokenPair(reference.cacheReadTokens, reference.cacheWriteTokens))
        RequestComparisonBody(reference.comparison)
    }
    request.toolWireEvents.forEach { event ->
        DetailRow("工具分段 ${event.sequence}", "响应 ${event.eventIndex} / 位置 ${event.partIndex}")
        DetailRow("名称 / 参数", "${if (event.namePresent) "有" else "无"} / ${if (event.argumentsPresent) "有" else "无"} / ${event.argumentBytes} 字节")
        DetailRow("思考签名", if (event.thoughtSignaturePresent) "有" else "无")
        event.serviceCallAlias?.let { DetailRow("服务端调用匿名编号", it.takeLast(12)) }
        event.serviceIndex?.let { DetailRow("服务端调用位置", it.toString()) }
        event.willContinue?.let { DetailRow("还有后续分段", if (it) "是" else "否") }
    }
    if (request.toolWireEventsTruncated) DetailRow("工具分段记录", "共 ${request.toolWireEventCount} 段，保留前 128 段")
    request.usageEvents.forEach { event ->
        val source = when (event.source) {
            "MESSAGE_START" -> "响应开始"
            "MESSAGE_DELTA" -> "响应更新"
            "RESPONSE_COMPLETED" -> "响应完成"
            "RESPONSE_INCOMPLETE" -> "响应未完成"
            "RESPONSE_FAILED" -> "响应失败"
            "RESPONSE" -> "响应"
            else -> "用量更新"
        }
        DetailRow("用量上报 ${event.sequence}", "$source / ${event.elapsedMillis} ms")
        DetailRow("原始输入 / 输出", tokenPair(event.inputTokens, event.outputTokens))
        DetailRow("原始缓存读取 / 写入", tokenPair(event.cacheReadTokens, event.cacheWriteTokens))
        event.responseModel?.let { DetailRow("本次上报模型", it) }
    }
    if (request.usageEventsTruncated) DetailRow("用量上报记录", "共 ${request.usageEventCount} 次，保留最早 32 次和最新 32 次")
    comparison.sections.forEach { (section, size) -> DetailRow(section, "${size.bytes} 字节") }
    val policy = request.policy
    DetailRow("接口", policy.api.name)
    policy.claudeCachingEnabled?.let { DetailRow("Claude 缓存开关", if (it) "开启" else "关闭") }
    policy.claudeTtl?.let { DetailRow("配置缓存时长", it) }
    if (policy.claudeCachingEnabled != null) {
        DetailRow("客户端显式断点", when (policy.automaticBoundaryStatus) {
            "DISABLED" -> "缓存开关关闭"
            "CUSTOM_LAYOUT_SKIPPED" -> "自定义布局，已跳过"
            "NO_ELIGIBLE_BOUNDARY" -> "无可添加位置"
            else -> "已添加"
        })
        DetailRow("实际断点时长", policy.actualCacheTtls.joinToString("、").ifEmpty { "无" })
    }
    policy.automaticCacheControlPresent?.let { DetailRow("顶层自动缓存", if (it) "已配置" else "未配置") }
    policy.cacheControlCount?.let { DetailRow("配置断点数量（含顶层）", it.toString()) }
    if (policy.cacheControlLimitExceeded == true) DetailRow("断点数量错误", "超过 Claude 的 4 个断点上限")
    DetailRow("实际缓存断点", policy.cacheControlPaths.joinToString("、").ifEmpty { "无" })
    if (policy.cacheControlScanTruncated) DetailRow("断点记录", "超过 64 个，仅列出前 64 个")
    if (policy.customPromptLayout) DetailRow("提示词布局", "自定义请求体")
}

@Composable
private fun RequestComparisonBody(comparison: CacheWireComparison) {
    if (comparison.baseline) {
        DetailRow("请求比较", "新比较基准")
    } else {
        if (comparison.promptContentChanged != null) {
            DetailRow("提示词内容", if (comparison.promptContentChanged == true) "变化" else "未变化")
        } else {
            DetailRow("提示词（含缓存标记）", if (comparison.promptChanged == true) "变化" else "未变化")
        }
        comparison.toolDefinitionsChanged?.let { DetailRow("工具定义及顺序", if (it) "变化" else "未变化") }
        comparison.toolHistoryChanged?.let { DetailRow("历史工具调用与结果", if (it) "变化" else "未变化") }
        comparison.toolChoiceChanged?.let { DetailRow("工具选择参数", if (it) "变化" else "未变化") }
        comparison.assistantSettingsChanged?.let { DetailRow("助手设置", if (it) "变化" else "未变化") }
        comparison.cacheControlChanged?.let { DetailRow("缓存标记", if (it) "变化" else "未变化") }
        DetailRow("请求配置", if (comparison.configurationChanged == true) "变化" else "未变化")
        DetailRow("凭据", if (comparison.credentialChanged == true) "变化" else "未变化")
        DetailRow("客户端路由参数", if (comparison.routingChanged == true) "变化" else "未变化")
        DetailRow("相同前缀结构项", comparison.commonPrefixItems.toString())
        comparison.firstChangedPath?.let {
            DetailRow(if (comparison.promptContentChanged != null) "首个内容变化位置" else "首个变化位置（含缓存标记）", it)
        }
        if (comparison.prefixComparisonTruncated) DetailRow("前缀位置", "仅比较前 4096 个结构项，整体变化判断完整")
        comparison.intervalMillis?.let { DetailRow("距参照请求开始", "${it} ms") }
    }
    comparison.cacheBoundaries.forEach { boundary ->
        DetailRow("断点覆盖 ${boundary.path}", "${boundary.prefixBlocks} 个内容块 / ${boundary.prefixBytes} 规范化内容字节")
    }
    comparison.previousCacheBoundaries.forEach { boundary ->
        DetailRow("参照断点前缀 ${boundary.previousPath}", if (boundary.prefixChanged) "变化或缩短" else "保持一致")
        boundary.currentPrefixEndPath?.let { DetailRow("对应本次位置", it) }
        DetailRow("对应位置仍有断点", if (boundary.currentBoundaryAtPrefix) "是" else "否")
    }
}

internal fun CacheReadAssessment.label(): String = when (this) {
    CacheReadAssessment.HIT -> "有缓存读取"
    CacheReadAssessment.USAGE_NOT_REPORTED -> "服务商未报告用量"
    CacheReadAssessment.CACHE_USAGE_NOT_REPORTED -> "服务商未报告缓存用量"
    CacheReadAssessment.CACHE_READ_NOT_REPORTED -> "服务商未报告缓存读取量"
    CacheReadAssessment.NO_READ,
    CacheReadAssessment.BASELINE_NO_READ,
    CacheReadAssessment.CLIENT_PROMPT_CHANGED_NO_READ,
    CacheReadAssessment.CLIENT_CONFIGURATION_CHANGED_NO_READ,
    CacheReadAssessment.UNCHANGED_NO_READ -> "缓存读取为零"
    CacheReadAssessment.REQUEST_FAILED -> "请求失败"
    CacheReadAssessment.REQUEST_CANCELLED -> "请求已取消"
}
