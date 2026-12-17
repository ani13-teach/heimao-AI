package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.*

internal const val WORKSPACE_READ_PAGE_MAX_CHARS = 12000
internal const val WORKSPACE_LIST_PAGE_MAX_ENTRIES = 100

internal val workspaceFileToolExamples: List<JsonObject> = listOf(
    """{"tool":"workspace_write_file","arguments":{"path":"/workspace/notes.txt","text":"初始内容"}}""",
    """{"tool":"workspace_read_file","arguments":{"path":"/workspace/notes.txt","offset":0,"limit":1000}}""",
    """{"tool":"workspace_edit_file","arguments":{"path":"/workspace/notes.txt","old_text":"初始内容","new_text":"更新内容"}}""",
    """{"tool":"workspace_list_files","arguments":{"path":"/workspace","offset":0,"limit":100}}""",
).map { Json.parseToJsonElement(it).jsonObject }

/** Normalize only known workspace aliases; conflicting write arguments must never pick a value. */
internal fun normalizeWorkspaceToolArguments(name: String, arguments: JsonElement): JsonElement {
    val original = arguments as? JsonObject ?: return arguments
    val aliases = when (name) {
        "workspace_write_file" -> mapOf("content" to "text")
        "workspace_edit_file" -> mapOf("oldText" to "old_text", "newText" to "new_text", "replaceAll" to "replace_all")
        else -> emptyMap()
    }
    val values = original.toMutableMap()
    aliases.forEach { (alias, field) ->
        if (alias in values) {
            require(field !in values || values[field] == values[alias]) {
                "参数.$field 与别名 $alias 的值冲突，请仅提供 $field"
            }
            values[field] = values.getValue(alias)
            values.remove(alias)
        }
    }
    val maximum = when (name) {
        "workspace_read_file" -> WORKSPACE_READ_PAGE_MAX_CHARS
        "workspace_list_files" -> WORKSPACE_LIST_PAGE_MAX_ENTRIES
        else -> null
    }
    if (maximum != null) {
        val limit = (values["limit"] as? JsonPrimitive)?.takeUnless { it.isString }
            ?.contentOrNull?.toBigDecimalOrNull()
        if (limit != null && limit.signum() > 0 && limit.stripTrailingZeros().scale() <= 0) {
            values["limit"] = JsonPrimitive(if (limit > maximum.toBigDecimal()) maximum else limit.intValueExact())
        }
    }
    return if (values == original) arguments else JsonObject(values)
}
