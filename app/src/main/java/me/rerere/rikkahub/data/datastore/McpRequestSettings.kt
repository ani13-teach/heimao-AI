package me.rerere.rikkahub.data.datastore

const val DEFAULT_MCP_REQUEST_TIMEOUT_SECONDS = 30

val Settings.mcpRequestTimeoutMillis: Long
    get() = mcpRequestTimeoutSeconds.coerceAtLeast(1).toLong() * 1_000L
