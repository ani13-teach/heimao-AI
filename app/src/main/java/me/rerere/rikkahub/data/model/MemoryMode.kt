package me.rerere.rikkahub.data.model

internal enum class MemoryMode(val toolNames: Set<String>) {
    OFF(emptySet()),
    ORDINARY(setOf("memory_tool"));
}

internal val Assistant.memoryMode: MemoryMode
    get() = when {
        !enableMemory -> MemoryMode.OFF
        else -> MemoryMode.ORDINARY
    }
