package gm.tieba.tabswitch.dao

import android.content.SharedPreferences
import gm.tieba.tabswitch.XposedInit
import gm.tieba.tabswitch.activePreferenceHookerKeys
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PreferencesRestoreTest {
    private val original = mapOf(
        "purge" to false, "content_filter" to "before", "custom_font_title_scale" to 90,
        "log_dir" to "local", "home_top_tab_hide_names" to setOf("直播")
    )
    private val backup = mapOf(
        "purge" to true, "save_images" to true, "custom_font_title_scale" to 125, "log_dir" to "other"
    )
    private val values = original.toMutableMap()

    private fun preferences(commit: () -> Boolean): SharedPreferences {
        val editor = SharedPreferences.Editor::class.java
        val preferences = SharedPreferences::class.java
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(preferences)) { _, method, arguments ->
            when (method.name) {
                "getAll" -> values.toMap()
                "getBoolean" -> values[arguments[0]] as? Boolean ?: arguments[1]
                "edit" -> {
                    val pending = mutableMapOf<String, Any?>()
                    Proxy.newProxyInstance(javaClass.classLoader, arrayOf(editor)) { proxy, operation, args ->
                        when (operation.name) {
                            "apply", "commit" -> {
                                pending.forEach { (key, value) ->
                                    if (value == null) values.remove(key) else values[key] = value
                                }
                                if (operation.name == "commit") commit() else null
                            }
                            else -> {
                                pending[args[0] as String] = args.getOrNull(1)
                                proxy
                            }
                        }
                    }
                }
                else -> error(method.name)
            }
        } as SharedPreferences
    }

    @Test
    fun legacySnapshotBackupSurvivesMigrationAndSecondStartup() {
        val field = Preferences::class.java.getDeclaredField("sTsPreferences").apply { isAccessible = true }
        val previous = field.get(null)
        val migrate = XposedInit::class.java.getDeclaredMethod("applyPreferenceMigrations", Map::class.java)
            .apply { isAccessible = true }
        try {
            for (explicitOff in listOf(false, true)) {
                field.set(null, preferences { true })
                val current = if (explicitOff) ""","collect_snapshot":{"t":"b","v":false}""" else ""
                val parsed = SettingsBackup.parseBackup("""
                    {"type":"TiebaTS_settings","version":1,"prefs":{
                      "thread_snapshot":{"t":"b","v":true},
                      "thread_snapshot_capacity":{"t":"n","v":500},
                      "log_dir":{"t":"s","v":"foreign"}$current}}
                """.trimIndent())
                SettingsBackup.restore(parsed.entries)
                assertEquals(true, values["thread_snapshot"])
                repeat(2) {
                    field.set(null, preferences { true })
                    migrate.invoke(XposedInit(), Preferences.getAll())
                    assertEquals(mapOf("collect_snapshot" to !explicitOff, "log_dir" to "local"), values)
                    assertEquals(!explicitOff, "collect_snapshot" in activePreferenceHookerKeys(Preferences.getAll()))
                }
            }
        } finally {
            field.set(null, previous)
        }
    }

    @Test
    fun successReplacesMissingKeysAndPreservesDeviceSettings() {
        Preferences.restorePreferences(preferences { true }, backup, setOf("log_dir"))
        assertEquals(backup + ("log_dir" to "local"), values)
    }

    @Test
    fun rejectedCommitRollsBackUpdatesRemovalsAndNewKeys() {
        assertThrows(IllegalStateException::class.java) {
            Preferences.restorePreferences(preferences { false }, backup, setOf("log_dir"))
        }
        assertEquals(original, values)
    }

    @Test
    fun exceptionPreservesEditsMadeWhileCommitWasPending() {
        val prefs = preferences {
            values["custom_font_title_scale"] = 115
            values["log_dir"] = "changed"
            values["auto_refresh"] = true
            throw IllegalArgumentException("write failed")
        }
        assertThrows(IllegalArgumentException::class.java) {
            Preferences.restorePreferences(prefs, backup, setOf("log_dir"))
        }
        assertEquals(original + mapOf("custom_font_title_scale" to 115, "log_dir" to "changed", "auto_refresh" to true), values)
    }
}
