package me.rerere.rikkahub.data.ai.mcp

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

internal class McpKeyRuntimeStore(context: Context) {
    private val preferences = context.getSharedPreferences("mcp_key_runtime", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): Map<Uuid, McpKeyServerRuntime> = runCatching {
        json.decodeFromString<Map<Uuid, McpKeyServerRuntime>>(preferences.getString("state", "{}") ?: "{}")
    }.getOrDefault(emptyMap())

    suspend fun save(state: Map<Uuid, McpKeyServerRuntime>) = withContext(Dispatchers.IO) {
        check(preferences.edit().putString("state", json.encodeToString(state)).commit()) { "密钥状态保存失败" }
    }
}
