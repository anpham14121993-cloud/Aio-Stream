package com.nuvio.tv.ui.screens.settings

internal enum class SettingsRailGroup {
    FIND,
    YOU,
    LOOK,
    WATCH,
    SERVICES,
    SYSTEM
}

internal enum class SettingsCategory(val group: SettingsRailGroup) {
    ACCOUNT(SettingsRailGroup.YOU),
    APPEARANCE(SettingsRailGroup.LOOK),
    INTEGRATION(SettingsRailGroup.SERVICES),
    PLAYBACK(SettingsRailGroup.WATCH),
    ADVANCED(SettingsRailGroup.SYSTEM),
    REPORT(SettingsRailGroup.SYSTEM),
    ABOUT(SettingsRailGroup.SYSTEM),
    DEBUG(SettingsRailGroup.SYSTEM),
    // Legacy categories kept for search-index/jump compatibility (merged into the 6 main categories above).
    SEARCH(SettingsRailGroup.FIND),
    PROFILES(SettingsRailGroup.YOU),
    LAYOUT(SettingsRailGroup.LOOK),
    CONTENT_DISCOVERY(SettingsRailGroup.WATCH),
    SCOUT(SettingsRailGroup.WATCH),
    TRACKING(SettingsRailGroup.SERVICES),
    BACKUP(SettingsRailGroup.SYSTEM),
    EXPERIENCE(SettingsRailGroup.SYSTEM)
}

internal fun visibleSettingsCategories(
    isPrimaryProfile: Boolean,
    isEssentialMode: Boolean,
    isDebugBuild: Boolean,
    reportsAvailable: Boolean = false
): List<SettingsCategory> = SettingsCategory.entries.filter { category ->
    when (category) {
        SettingsCategory.PLAYBACK,
        SettingsCategory.INTEGRATION,
        SettingsCategory.APPEARANCE,
        SettingsCategory.ADVANCED,
        SettingsCategory.ABOUT -> true
        SettingsCategory.ACCOUNT -> isPrimaryProfile
        SettingsCategory.REPORT -> reportsAvailable
        SettingsCategory.DEBUG -> isDebugBuild && !isEssentialMode
        else -> false
    }
}

internal fun List<SettingsCategory>.startsNewGroup(index: Int): Boolean =
    index > 0 && this[index - 1].group != this[index].group
