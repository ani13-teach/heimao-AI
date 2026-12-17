package me.rerere.ai.core

import java.math.BigDecimal
import kotlinx.serialization.json.*

/** Checks declared constraints without coercing arguments or exposing their values in errors. */
fun validateToolArguments(arguments: JsonElement, schema: InputSchema?): String? {
    if (arguments !is JsonObject) return "参数必须是 JSON 对象"
    val objectSchema = schema as? InputSchema.Obj ?: return null
    return validateValue(arguments, buildJsonObject {
        put("type", "object")
        put("properties", objectSchema.properties)
        objectSchema.required?.let { put("required", JsonArray(it.map(::JsonPrimitive))) }
    }, "参数", 0)
}

private fun fieldPath(parent: String, field: String): String =
    if (field.matches(Regex("[A-Za-z_][A-Za-z0-9_]{0,63}"))) "$parent.$field" else "$parent 的子字段"

private fun validateValue(value: JsonElement, schema: JsonElement, path: String, depth: Int): String? {
    if (depth > 64) return "$path 嵌套超过 64 层"
    if (schema == JsonPrimitive(false)) return "$path 不允许出现"
    val rules = schema as? JsonObject ?: return null
    fun children(key: String) = (rules[key] as? JsonArray).orEmpty()
    fun nested(v: JsonElement, s: JsonElement, p: String = path) = validateValue(v, s, p, depth + 1)
    children("allOf").forEach { nested(value, it)?.let { error -> return error } }
    for (key in listOf("anyOf", "oneOf")) {
        val branches = children(key)
        if (branches.isNotEmpty()) {
            val matches = branches.count { nested(value, it) == null }
            if (matches == 0 || key == "oneOf" && matches != 1) return "$path 不符合 $key 参数定义"
        }
    }
    val types = when (val type = rules["type"]) {
        is JsonPrimitive -> listOf(type.content)
        is JsonArray -> type.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        else -> emptyList()
    }
    if (types.isNotEmpty() && types.none { matchesType(value, it) }) {
        return "$path 需要 ${types.joinToString(" 或 ") } 类型"
    }
    (rules["enum"] as? JsonArray)?.let { allowed ->
        if (allowed.none { equivalent(value, it) }) return "$path 必须使用参数定义中的允许值"
    }
    if ("const" in rules && !equivalent(value, rules.getValue("const"))) return "$path 必须使用参数定义中的固定值"
    when (value) {
        is JsonObject -> {
            children("required").mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.forEach { field ->
                if (field !in value) return "缺少必填字段 ${fieldPath(path, field)}"
            }
            val properties = rules["properties"] as? JsonObject ?: JsonObject(emptyMap())
            val patterns = (rules["patternProperties"] as? JsonObject).orEmpty().mapNotNull { (pattern, rule) ->
                runCatching { Regex(pattern) }.getOrNull()?.let { it to rule }
            }
            value.forEach { (field, item) ->
                val fieldRules = listOfNotNull(properties[field]) + patterns.filter { it.first.containsMatchIn(field) }.map { it.second }
                fieldRules.forEach { nested(item, it, fieldPath(path, field))?.let { error -> return error } }
                if (fieldRules.isEmpty()) rules["additionalProperties"]?.let {
                    nested(item, it, fieldPath(path, field))?.let { error -> return error }
                }
            }
            sizeError(value.size, rules, "minProperties", "maxProperties", path)?.let { return it }
        }
        is JsonArray -> {
            sizeError(value.size, rules, "minItems", "maxItems", path)?.let { return it }
            if (rules["uniqueItems"] == JsonPrimitive(true) && value.indices.any { i ->
                    (0 until i).any { j -> equivalent(value[i], value[j]) }
                }) return "$path 不允许重复项"
            val prefix = rules["prefixItems"] as? JsonArray ?: rules["items"] as? JsonArray
            value.forEachIndexed { index, item ->
                val itemSchema = prefix?.getOrNull(index) ?: if (prefix != null) rules["additionalItems"] else rules["items"]
                if (itemSchema != null) nested(item, itemSchema, "$path[$index]")?.let { return it }
            }
        }
        is JsonPrimitive -> {
            if (value.isString) {
                sizeError(value.content.codePointCount(0, value.content.length), rules, "minLength", "maxLength", path)?.let { return it }
                (rules["pattern"] as? JsonPrimitive)?.contentOrNull?.let { pattern ->
                    val regex = runCatching { Regex(pattern) }.getOrNull()
                    if (regex != null && !regex.containsMatchIn(value.content)) return "$path 格式不符合参数定义"
                }
            } else number(value)?.let { n ->
                for ((key, invalid) in listOf<Pair<String, (BigDecimal) -> Boolean>>(
                    "minimum" to { n < it }, "maximum" to { n > it },
                    "exclusiveMinimum" to { n <= it }, "exclusiveMaximum" to { n >= it },
                )) {
                    number(rules[key])?.let { limit -> if (invalid(limit)) return "$path 超出 $key 允许范围" }
                }
                number(rules["multipleOf"])?.takeIf { it > BigDecimal.ZERO }?.let {
                    if (n.remainder(it).compareTo(BigDecimal.ZERO) != 0) return "$path 不符合 multipleOf 参数定义"
                }
            }
        }
    }
    return null
}

private fun matchesType(value: JsonElement, type: String): Boolean = when (type) {
    "object" -> value is JsonObject
    "array" -> value is JsonArray
    "null" -> value == JsonNull
    "string" -> value is JsonPrimitive && value.isString
    "boolean" -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
    "number" -> number(value) != null
    "integer" -> number(value)?.stripTrailingZeros()?.scale()?.let { it <= 0 } == true
    else -> true
}

private fun number(value: JsonElement?): BigDecimal? =
    (value as? JsonPrimitive)?.takeUnless { it.isString }?.contentOrNull?.toBigDecimalOrNull()

private fun equivalent(a: JsonElement, b: JsonElement): Boolean =
    if (number(a) != null && number(b) != null) number(a)!!.compareTo(number(b)!!) == 0 else a == b

private fun sizeError(size: Int, rules: JsonObject, min: String, max: String, path: String): String? {
    (rules[min] as? JsonPrimitive)?.intOrNull?.let { if (size < it) return "$path 至少需要 $it 项或字符" }
    (rules[max] as? JsonPrimitive)?.intOrNull?.let { if (size > it) return "$path 最多允许 $it 项或字符" }
    return null
}
