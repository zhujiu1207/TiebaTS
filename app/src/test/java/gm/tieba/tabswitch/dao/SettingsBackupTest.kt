package gm.tieba.tabswitch.dao

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.json.JSONObject

/**
 * 设置备份格式(SettingsBackup)的 JSON 互转回归防线。
 *
 * <p>依赖的 org.json 由 testImplementation 的 org.json:json 提供(android.jar
 * 桩在 JVM 上抛 not mocked, 见 build.gradle.kts 依赖注释)。Preferences 走
 * SharedPreferences 桩无法在 JVM 实例化, 因此只测纯变换层: buildBackupJson(Map)
 * 与 parseBackup(String) 及排除规则; 恢复落盘(restoreAll)属框架层, 由上机验证兜底。
 */
class SettingsBackupTest {

    @Test
    fun roundTripsAllValueTypes() {
        val prefs: Map<String, Any> = mapOf(
            "auto_refresh" to true,
            "purge" to false,
            "frs_page_filter" to "关键词A/关键词B",
            "home_top_tab_hide_names" to setOf("直播", "关注"),
            "legacy_number" to 42L,
        )
        val backup = SettingsBackup.parseBackup(SettingsBackup.buildBackupJson(prefs))
        assertEquals(true, backup.entries["auto_refresh"])
        assertEquals(false, backup.entries["purge"])
        assertEquals("关键词A/关键词B", backup.entries["frs_page_filter"])
        assertEquals(setOf("直播", "关注"), backup.entries["home_top_tab_hide_names"])
        assertEquals(42L, backup.entries["legacy_number"])
    }

    @Test
    fun embedsBackupMetadata() {
        val root = JSONObject(SettingsBackup.buildBackupJson(mapOf("purge" to true)))
        assertEquals(SettingsBackup.MARKER, root.getString("type"))
        assertEquals(SettingsBackup.FORMAT_VERSION, root.getInt("version"))
        assertTrue(root.getString("export_time").isNotEmpty())
        assertTrue(root.getString("module_version").isNotEmpty())
        assertTrue(root.has("prefs"))
    }

    @Test
    fun excludesDeviceLocalAndLegacyKeys() {
        val prefs: Map<String, Any> = mapOf(
            "log_dir" to "content://tree/primary%3ADownload",
            "log_file" to "content://document/primary%3ADownload/TiebaTS.txt",
            "auto_deobf_215" to "1",
            "purge" to true,
        )
        val backup = SettingsBackup.parseBackup(SettingsBackup.buildBackupJson(prefs))
        assertFalse(backup.entries.containsKey("log_dir"))
        assertFalse(backup.entries.containsKey("log_file"))
        assertFalse(backup.entries.containsKey("auto_deobf_215"))
        assertEquals(true, backup.entries["purge"])
    }

    @Test
    fun parseRejectsForeignContent() {
        for (text in listOf(
            "not json at all",
            "{\"type\":\"other\"}",
            // 有标记但缺 prefs
            "{\"type\":\"${SettingsBackup.MARKER}\"}",
        )) {
            try {
                SettingsBackup.parseBackup(text)
                fail("应拒绝: $text")
            } catch (expected: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun parseSkipsMalformedEntries() {
        // 手工构造含坏条目的备份: 无标签/未知标签/缺数组 → 条目跳过, 好条目保留
        val json = """
            {
              "type": "${SettingsBackup.MARKER}",
              "version": ${SettingsBackup.FORMAT_VERSION},
              "module_version": "test",
              "export_time": "2026-11-29 00:00:00",
              "prefs": {
                "good_switch": {"t": "b", "v": true},
                "no_tag": {"v": true},
                "unknown_tag": {"t": "x", "v": 1},
                "no_array": {"t": "ss"}
              }
            }
        """.trimIndent()
        val backup = SettingsBackup.parseBackup(json)
        assertEquals(setOf("good_switch"), backup.entries.keys)
        assertEquals(true, backup.entries["good_switch"])
        assertEquals("2026-11-29 00:00:00", backup.exportTime)
        assertEquals("test", backup.moduleVersion)
    }

    @Test
    fun parseIgnoresSmuggledDeviceKeys() {
        // 手工改出的备份携带设备本地键: 解析侧同样剔除, 恢复不会带入外部设备授权
        val json = """
            {
              "type": "${SettingsBackup.MARKER}",
              "version": ${SettingsBackup.FORMAT_VERSION},
              "prefs": {
                "log_dir": {"t": "s", "v": "content://tree/evil"},
                "purge": {"t": "b", "v": true}
              }
            }
        """.trimIndent()
        val backup = SettingsBackup.parseBackup(json)
        assertFalse(backup.entries.containsKey("log_dir"))
        assertEquals(true, backup.entries["purge"])
    }
}
