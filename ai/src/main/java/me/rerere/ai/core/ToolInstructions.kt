package me.rerere.ai.core

import kotlinx.serialization.json.JsonObject

fun Tool.invocationParameters(): InputSchema = parameters() ?: InputSchema.Obj(JsonObject(emptyMap()))

fun Tool.invocationDescription(): String = description.trim()
