package me.rerere.rikkahub.data.datastore

internal enum class SettingsItem(val id: String) {
    PROVIDERS("providers"),
    ASSISTANTS("assistants"),
    DEFAULT_MODEL("default_model"),
    GENERAL("general"),
    PREFERENCES("preferences"),
    COLOR_MODE("color_mode"),
    SEARCH("search"),
    EXTENSIONS("extensions"),
    MCP("mcp"),
    BACKUP("backup"),
    STORAGE("storage"),
    LOGS("logs"),
}

internal val DEFAULT_SETTINGS_ITEM_ORDER = SettingsItem.entries.map { it.id }

internal fun List<String>.normalizedSettingsItemOrder(): List<String> {
    val knownIds = DEFAULT_SETTINGS_ITEM_ORDER.toSet()
    val saved = filter { it in knownIds }.distinct()
    return saved + DEFAULT_SETTINGS_ITEM_ORDER.filterNot { it in saved }
}
