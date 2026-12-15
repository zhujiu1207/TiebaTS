package gm.tieba.tabswitch

import gm.tieba.tabswitch.dao.FontScale
import gm.tieba.tabswitch.dao.SettingsBackup

internal fun migrateFontScales(snapshot: Map<String, *>, putInt: (String, Int) -> Unit) {
    for (key in SettingsBackup.FONT_SCALE_KEYS) {
        val value = snapshot[key]
        val scale = when (value) {
            is Long -> FontScale.normalize(value)
            is Int -> FontScale.normalize(value.toLong())
            else -> continue
        }
        if (value != scale) putInt(key, scale)
    }
}

internal fun migrateBooleanPreference(
    snapshot: Map<String, *>,
    oldKey: String,
    newKey: String,
    putBoolean: (String, Boolean) -> Unit,
    remove: (String) -> Unit
): Boolean {
    if (!snapshot.containsKey(oldKey)) return false
    if (!snapshot.containsKey(newKey)) {
        putBoolean(newKey, snapshot[oldKey] as? Boolean ?: false)
    }
    remove(oldKey)
    return true
}

internal fun migrateEnabledBooleanToSplitPreferences(
    snapshot: Map<String, *>,
    oldKey: String,
    newKeys: List<String>,
    putBoolean: (String, Boolean) -> Unit,
    remove: (String) -> Unit
): Boolean {
    if (!snapshot.containsKey(oldKey)) return false
    if (snapshot[oldKey] == true) {
        for (newKey in newKeys) {
            if (!snapshot.containsKey(newKey)) putBoolean(newKey, true)
        }
    }
    remove(oldKey)
    return true
}

internal fun migrateEnabledKeysToStringSet(
    snapshot: Map<String, *>,
    oldKeys: List<String>,
    newBooleanKey: String,
    newSetKey: String,
    migratedValues: Map<String, String>,
    putBoolean: (String, Boolean) -> Unit,
    putStringSet: (String, Set<String>) -> Unit,
    remove: (String) -> Unit
): Boolean {
    if (oldKeys.none(snapshot::containsKey)) return false
    if (snapshot[newBooleanKey] != false) {
        val selected = oldKeys
            .filter { snapshot[it] == true }
            .mapNotNull(migratedValues::get)
            .toSet()
        if (selected.isNotEmpty()) {
            if (!snapshot.containsKey(newSetKey)) putStringSet(newSetKey, selected)
            if (!snapshot.containsKey(newBooleanKey)) putBoolean(newBooleanKey, true)
        }
    }
    oldKeys.forEach(remove)
    return true
}

private val OBSOLETE_PREFERENCES = setOf(
    "thread_snapshot_capacity", "hide", "hide_native", "transition_animation",
    "check_xposed", "check_module", "check_stack_trace",
    "home_feed_filter", "purge_ad", "purge_yun_dialog"
)

internal fun isObsoletePreference(key: String): Boolean =
    key in OBSOLETE_PREFERENCES || key.startsWith("auto_deobf_")

internal fun removeObsoletePreferences(snapshot: Map<String, *>, remove: (String) -> Unit): Set<String> {
    val removedKeys = snapshot.keys.filterTo(mutableSetOf(), ::isObsoletePreference)
    removedKeys.forEach(remove)
    return removedKeys
}

internal fun activePreferenceHookerKeys(snapshot: Map<String, *>): Set<String> =
    snapshot.entries
        .filter { (key, value) -> value == true && !isObsoletePreference(key) }
        .mapTo(mutableSetOf()) { it.key }
