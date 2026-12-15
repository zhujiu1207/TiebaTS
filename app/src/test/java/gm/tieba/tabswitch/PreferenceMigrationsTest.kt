package gm.tieba.tabswitch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreferenceMigrationsTest {
    @Test
    fun repairsInvalidFontScalesOnceWithoutChangingValidLimits() {
        val prefs = mutableMapOf<String, Any>(
            "custom_font_first_scale" to 50L, "custom_font_title_scale" to 200,
            "custom_font_reply_scale" to 0, "custom_font_lzl_scale" to 201L,
            "other" to -1L
        )
        migrateFontScales(prefs) { key, value -> prefs[key] = value }
        assertEquals(50, prefs["custom_font_first_scale"])
        assertEquals(200, prefs["custom_font_title_scale"])
        assertEquals(100, prefs["custom_font_reply_scale"])
        assertEquals(100, prefs["custom_font_lzl_scale"])
        assertEquals(-1L, prefs["other"])
        migrateFontScales(prefs) { _, _ -> error("重复修复字号") }
    }

    @Test
    fun convertsPreviouslyRestoredLongFontScalesOnlyOnce() {
        val prefs = mutableMapOf<String, Any>(
            "custom_font_first_scale" to 125L, "custom_font_title_scale" to 115L,
            "custom_font_reply_scale" to 110L, "custom_font_lzl_scale" to 105L,
            "other" to 123L
        )
        migrateFontScales(prefs) { key, value -> prefs[key] = value }
        assertEquals(125, prefs["custom_font_first_scale"])
        assertEquals(115, prefs["custom_font_title_scale"])
        assertEquals(110, prefs["custom_font_reply_scale"])
        assertEquals(105, prefs["custom_font_lzl_scale"])
        assertEquals(123L, prefs["other"])
        migrateFontScales(prefs) { _, _ -> error("第二次启动不应重复迁移") }
    }

    @Test
    fun restoresMissingNamesAfterInterruptedTabMigration() {
        val prefs = mutableMapOf<String, Any>("home_top_tab_hide" to true, "hide_live" to true)
        migrateEnabledKeysToStringSet(
            prefs.toMap(), listOf("hide_live"), "home_top_tab_hide", "home_top_tab_hide_names",
            mapOf("hide_live" to "直播"), { _, _ -> error("保留现有开关") },
            { key, names -> prefs[key] = names }, prefs::remove
        )
        assertEquals(setOf("直播"), prefs["home_top_tab_hide_names"])
        assertFalse(prefs.containsKey("hide_live"))
    }

    @Test
    fun migratesLegacyValueAndRemovesOldKey() {
        val writes = mutableMapOf<String, Boolean>()
        val removed = mutableListOf<String>()

        val migrated = migrateBooleanPreference(
            mapOf("thread_snapshot" to true),
            "thread_snapshot",
            "collect_snapshot",
            { key, value -> writes[key] = value },
            removed::add
        )

        assertTrue(migrated)
        assertEquals(mapOf("collect_snapshot" to true), writes)
        assertEquals(listOf("thread_snapshot"), removed)
    }

    @Test
    fun preservesExistingNewValueAndRemovesLegacyKey() {
        val writes = mutableMapOf<String, Boolean>()
        val removed = mutableListOf<String>()

        val migrated = migrateBooleanPreference(
            mapOf("thread_snapshot" to true, "collect_snapshot" to false),
            "thread_snapshot",
            "collect_snapshot",
            { key, value -> writes[key] = value },
            removed::add
        )

        assertTrue(migrated)
        assertTrue(writes.isEmpty())
        assertEquals(listOf("thread_snapshot"), removed)
    }

    @Test
    fun secondRunIsIdempotent() {
        val writes = mutableMapOf<String, Boolean>()
        val removed = mutableListOf<String>()

        val migrated = migrateBooleanPreference(
            mapOf("collect_snapshot" to true),
            "thread_snapshot",
            "collect_snapshot",
            { key, value -> writes[key] = value },
            removed::add
        )

        assertFalse(migrated)
        assertTrue(writes.isEmpty())
        assertTrue(removed.isEmpty())
    }

    @Test
    fun migratesMissingSplitKeyWithoutOverwritingExistingValue() {
        val writes = mutableMapOf<String, Boolean>()
        val removed = mutableListOf<String>()

        val migrated = migrateEnabledBooleanToSplitPreferences(
            mapOf("home_top_bar" to true, "hide_sidebar" to false),
            "home_top_bar",
            listOf("hide_sidebar", "hide_gamepad"),
            { key, value -> writes[key] = value },
            removed::add
        )

        assertTrue(migrated)
        assertEquals(mapOf("hide_gamepad" to true), writes)
        assertEquals(listOf("home_top_bar"), removed)
    }

    @Test
    fun removesDisabledLegacySplitKeyWithoutEnablingNewKeys() {
        val writes = mutableMapOf<String, Boolean>()
        val removed = mutableListOf<String>()

        val migrated = migrateEnabledBooleanToSplitPreferences(
            mapOf("home_top_bar" to false),
            "home_top_bar",
            listOf("hide_sidebar", "hide_gamepad"),
            { key, value -> writes[key] = value },
            removed::add
        )

        assertTrue(migrated)
        assertTrue(writes.isEmpty())
        assertEquals(listOf("home_top_bar"), removed)
    }

    @Test
    fun preservesExistingMergedTabSettingWhenLegacyKeysRemain() {
        val booleanWrites = mutableMapOf<String, Boolean>()
        val setWrites = mutableMapOf<String, Set<String>>()
        val removed = mutableListOf<String>()
        val oldKeys = listOf("hide_live", "hide_material", "hide_follow")

        val migrated = migrateEnabledKeysToStringSet(
            mapOf(
                "hide_live" to true,
                "home_top_tab_hide" to false,
                "home_top_tab_hide_names" to setOf("关注")
            ),
            oldKeys,
            "home_top_tab_hide",
            "home_top_tab_hide_names",
            mapOf("hide_live" to "直播", "hide_material" to "有料", "hide_follow" to "关注"),
            { key, value -> booleanWrites[key] = value },
            { key, value -> setWrites[key] = value },
            removed::add
        )

        assertTrue(migrated)
        assertTrue(booleanWrites.isEmpty())
        assertTrue(setWrites.isEmpty())
        assertEquals(oldKeys, removed)
    }

    @Test
    fun enablesLegacyTabSelectionWhenOnlyNewNamesExist() {
        val booleanWrites = mutableMapOf<String, Boolean>()
        val setWrites = mutableMapOf<String, Set<String>>()
        val removed = mutableListOf<String>()
        val oldKeys = listOf("hide_live", "hide_material", "hide_follow")

        val migrated = migrateEnabledKeysToStringSet(
            mapOf(
                "hide_live" to true,
                "hide_material" to false,
                "home_top_tab_hide_names" to setOf("关注")
            ),
            oldKeys,
            "home_top_tab_hide",
            "home_top_tab_hide_names",
            mapOf("hide_live" to "直播", "hide_material" to "有料", "hide_follow" to "关注"),
            { key, value -> booleanWrites[key] = value },
            { key, value -> setWrites[key] = value },
            removed::add
        )

        assertTrue(migrated)
        assertEquals(mapOf("home_top_tab_hide" to true), booleanWrites)
        assertTrue(setWrites.isEmpty())
        assertEquals(oldKeys, removed)
    }

    @Test
    fun removesObsoleteSettingsButKeepsMigratableAndCurrentKeys() {
        val obsoleteKeys = setOf("check_xposed", "check_module", "check_stack_trace", "hide_native",
            "hide", "thread_snapshot_capacity", "auto_deobf_40092", "transition_animation",
            "purge_ad", "home_feed_filter", "purge_yun_dialog")
        val removed = mutableListOf<String>()
        val prefs = (obsoleteKeys + setOf("thread_snapshot", "collect_snapshot", "home_top_bar", "hide_live"))
            .associateWith { true }.toMutableMap()
        val removedKeys = removeObsoletePreferences(prefs) { removed.add(it); prefs.remove(it) }
        assertEquals(obsoleteKeys, removedKeys)
        assertEquals(obsoleteKeys.toList(), removed)
        assertTrue(removeObsoletePreferences(prefs) { error("不应重复清理") }.isEmpty())
    }

    @Test
    fun derivedHookerKeysCannotBeActivatedDirectlyFromPreferences() {
        val activeKeys = activePreferenceHookerKeys(
            mapOf(
                "purge_ad" to true,
                "purge_yun_dialog" to true,
                "home_feed_filter" to true,
                "purge" to false,
                "auto_sign" to true,
                "auto_refresh" to "false",
                "collect_snapshot" to 1,
            )
        )

        assertEquals(setOf("auto_sign"), activeKeys)
    }
}
