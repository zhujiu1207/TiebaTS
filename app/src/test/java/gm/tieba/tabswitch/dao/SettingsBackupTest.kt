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
    fun rejectsDamagedUtf8ButPreservesAnActualReplacementCharacter() {
        val text = SettingsBackup.buildBackupJson(mapOf("content_filter" to "贴\uFFFD"))
        val bytes = text.toByteArray()
        assertEquals("贴\uFFFD", SettingsBackup.parseBackupBytes(bytes).entries["content_filter"])
        bytes[bytes.indexOfFirst { it < 0 }] = 0xff.toByte()
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            SettingsBackup.parseBackupBytes(bytes)
        }
    }

    @Test
    fun rejectsMultipleDocumentsAndTrailingContentBeforeReplacement() {
        for (version in 1..2) {
            val empty = """{"type":"TiebaTS_settings","version":$version,"prefs":{}}"""
            val valid = SettingsBackup.buildBackupJson(mapOf("collect_snapshot" to true))
            for (text in listOf(empty + valid, valid + " garbage", empty + "\u0000")) {
                org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                    SettingsBackup.parseBackup(text)
                }
            }
            assertTrue(SettingsBackup.parseBackup("\uFEFF$empty\r\n").entries.isEmpty())
        }
    }

    @Test
    fun rejectsDuplicateNamesAfterUnescapingAtEveryLevel() {
        for (version in 1..2) {
            val header = """{"type":"TiebaTS_settings","version":$version,"prefs":"""
            val entry = """"collect_snapshot":{"t":"b","v":true}"""
            for (body in listOf(
                """{$entry},"prefs":{}""", """{$entry},"pr\u0065fs":{}""",
                """{$entry},"version":$version""", """{$entry,$entry}""",
                """{"collect_snapshot":{"t":"b","v":false,"v":true}}""",
                """{$entry},"extra":[{"key":0,"key":1}]"""
            )) {
                org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                    SettingsBackup.parseBackup("$header$body}")
                }
            }
        }
    }

    @Test
    fun validatesNestedMetadataWithoutMisreadingEscapedText() {
        val header = """{"type":"TiebaTS_settings","version":2,"prefs":{},"extra":"""
        for (extra in listOf("[0,]", """{"x":true,}""", "[01]", "\"\\u+123\"", "[".repeat(150) + "]".repeat(150))) {
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                SettingsBackup.parseBackup("$header$extra}")
            }
        }
        val value = "\"prefs\":{},\\\"\r\n\t贴吧🎉"
        val text = SettingsBackup.buildBackupJson(mapOf("content_filter" to value, "user_filter" to value))
        val result = SettingsBackup.parseBackup(text)
        assertEquals(value, result.entries["content_filter"])
        assertEquals(value, result.entries["user_filter"])
    }

    @Test
    fun obsoleteOnlyBackupCannotReplaceCurrentSettings() {
        for (version in 1..2) {
            val text = """{"type":"TiebaTS_settings","version":$version,"prefs":{
                "thread_snapshot_capacity":{"t":"s","v":"100"},"hide_native":{"t":"b","v":true},
                "purge_ad":{"t":"b","v":true},"transition_animation":{"t":"b","v":false}
            }}"""
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                SettingsBackup.parseBackup(text)
            }
            val mixed = JSONObject(text)
            mixed.getJSONObject("prefs").put("thread_snapshot", JSONObject().put("t", "b").put("v", true))
            assertEquals(mapOf("thread_snapshot" to true), SettingsBackup.parseBackup(mixed.toString()).entries)
        }
        val exported = SettingsBackup.buildBackupJson(mapOf("thread_snapshot_capacity" to "100", "collect_snapshot" to false))
        assertEquals(setOf("collect_snapshot"), JSONObject(exported).getJSONObject("prefs").keys().asSequence().toSet())
    }

    @Test
    fun exportUsesTheSameUtf8ByteLimitAsImport() {
        val overhead = SettingsBackup.buildBackupBytes(mapOf("content_filter" to "")).size
        val available = SettingsBackup.MAX_BACKUP_BYTES - overhead
        val text = "贴".repeat(available / 3) + "a".repeat(available % 3)
        val bytes = SettingsBackup.buildBackupBytes(mapOf("content_filter" to text))
        assertEquals(SettingsBackup.MAX_BACKUP_BYTES, bytes.size)
        assertEquals(text, SettingsBackup.parseBackupBytes(bytes).entries["content_filter"])
        try {
            SettingsBackup.buildBackupBytes(mapOf("content_filter" to text + "a"))
            fail("超出读取上限的备份不能导出")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("4 MiB"))
        }
    }

    @Test
    fun roundTripsAllValueTypes() {
        val prefs: Map<String, Any> = mapOf(
            "auto_refresh" to true,
            "purge" to false,
            "frs_page_filter" to "关键词A/关键词B",
            "home_top_tab_hide_names" to setOf("直播", "关注"),
            "custom_font_title_scale" to 120,
            "legacy_number" to 42L,
            "legacy_float" to 1.25f,
        )
        val backup = SettingsBackup.parseBackup(SettingsBackup.buildBackupJson(prefs))
        assertEquals(true, backup.entries["auto_refresh"])
        assertEquals(false, backup.entries["purge"])
        assertEquals("关键词A/关键词B", backup.entries["frs_page_filter"])
        assertEquals(setOf("直播", "关注"), backup.entries["home_top_tab_hide_names"])
        assertEquals(120, backup.entries["custom_font_title_scale"])
        assertEquals(42L, backup.entries["legacy_number"])
        assertEquals(1.25f, backup.entries["legacy_float"])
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
            "{\"type\":\"${SettingsBackup.MARKER}\",\"version\":${SettingsBackup.FORMAT_VERSION}}",
            "{\"type\":\"${SettingsBackup.MARKER}\",\"version\":99,\"prefs\":{}}",
        )) {
            try {
                SettingsBackup.parseBackup(text)
                fail("应拒绝: $text")
            } catch (expected: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun rejectsUnsupportedFormatVersion() {
        val json = """
            {
              "type": "${SettingsBackup.MARKER}",
              "version": ${SettingsBackup.FORMAT_VERSION + 1},
              "prefs": {}
            }
        """.trimIndent()
        try {
            SettingsBackup.parseBackup(json)
            fail("应拒绝不支持的格式版本")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("版本"))
        }
    }

    @Test
    fun rejectsNonIntegerOrOverflowingFormatVersion() {
        for (version in listOf("2.5", "\"2\"", "4294967298", "-4294967295")) {
            val json = """
                {"type":"${SettingsBackup.MARKER}","version":$version,"prefs":{"purge":{"t":"b","v":true}}}
            """.trimIndent()
            try {
                SettingsBackup.parseBackup(json)
                fail("应拒绝非整数格式版本: $version")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().contains("版本"))
            }
        }
    }

    @Test
    fun skipsOutOfRangeFontScalesInBothFormats() {
        for ((version, tag) in listOf(1 to "n", 2 to "i")) {
            val backup = SettingsBackup.parseBackup("""
                {"type":"${SettingsBackup.MARKER}","version":$version,"prefs":{
                   "custom_font_first_scale":{"t":"$tag","v":50},
                   "custom_font_title_scale":{"t":"$tag","v":200},
                   "custom_font_reply_scale":{"t":"$tag","v":0},
                   "custom_font_lzl_scale":{"t":"$tag","v":201}
                }}
            """.trimIndent())
            assertEquals(mapOf("custom_font_first_scale" to 50, "custom_font_title_scale" to 200), backup.entries)
        }
    }

    @Test
    fun restoresIntegerPreferenceFromLegacyNumberEntry() {
        val json = """
            {
              "type": "${SettingsBackup.MARKER}",
              "version": 1,
              "prefs": {
                "custom_font_title_scale": {"t": "n", "v": 120},
                "legacy_number": {"t": "n", "v": 120}
              }
            }
        """.trimIndent()
        val entries = SettingsBackup.parseBackup(json).entries
        assertEquals(120, entries["custom_font_title_scale"])
        assertEquals(120L, entries["legacy_number"])
    }

    @Test
    fun readsNewNumericTypesFromCurrentFormat() {
        val json = """
            {
              "type": "${SettingsBackup.MARKER}",
              "version": ${SettingsBackup.FORMAT_VERSION},
              "prefs": {
                "custom_font_title_scale": {"t": "i", "v": 125},
                "legacy_float": {"t": "f", "v": 1.25}
              }
            }
        """.trimIndent()
        val entries = SettingsBackup.parseBackup(json).entries
        assertEquals(125, entries["custom_font_title_scale"])
        assertEquals(1.25f, entries["legacy_float"])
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
                "missing_boolean": {"t": "b"},
                "invalid_set": {"t": "ss", "v": [1, "x"]},
                "missing_float": {"t": "f"},
                "custom_font_title_scale": {"t": "n", "v": 2147483648},
                "custom_font_first_scale": {"t": "s", "v": "110"},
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
    fun postFiltersRoundTripIndependentBooleanSwitches() {
        val main = PostFilterSetting.entries.associate { it.key to true }
        val forum = PostFilterSetting.entries.associate { it.forumKey to (it.ordinal % 2 == 0) }
        val prefs = main + forum
        assertEquals(20, prefs.size)
        assertEquals(prefs, SettingsBackup.parseBackup(SettingsBackup.buildBackupJson(prefs)).entries)
        val malformed = main + forum.mapValues { "true" }
        assertEquals(main, SettingsBackup.parseBackup(SettingsBackup.buildBackupJson(malformed)).entries)
    }

    @Test
    fun similarThreadSwitchRequiresABooleanInBothBackupFormats() {
        val key = "purge_similar_thread"
        for (version in 1..SettingsBackup.FORMAT_VERSION) {
            for (enabled in listOf(true, false)) {
                val json = JSONObject(SettingsBackup.buildBackupJson(mapOf(key to enabled)))
                json.put("version", version)
                assertEquals(mapOf(key to enabled), SettingsBackup.parseBackup(json.toString()).entries)

                json.getJSONObject("prefs").put(key, JSONObject().put("t", "s").put("v", enabled.toString()))
                org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                    SettingsBackup.parseBackup(json.toString())
                }
            }
        }
    }

    @Test
    fun rejectsWrongTypesEvenWhenTagsAgreeWithValues() {
        val prefs = mapOf(
            "purge" to "false", "auto_refresh" to 1, "home_top_tab_hide_names" to "直播",
            "user_filter" to true, "comment_toolbar_config" to 4L, "thread_snapshot" to "true",
            "custom_font_size" to false, "user_filter_id_map" to "mapping"
        )
        val restored = SettingsBackup.parseBackup(SettingsBackup.buildBackupJson(prefs))
        assertEquals(mapOf("custom_font_size" to false, "user_filter_id_map" to "mapping"), restored.entries)
    }

    @Test
    fun rejectsNonemptyBackupsWithoutAnyUsableSettings() {
        val backup = JSONObject(SettingsBackup.buildBackupJson(emptyMap<String, Any>()))
        assertTrue(SettingsBackup.parseBackup(backup.toString()).entries.isEmpty())
        backup.getJSONObject("prefs").put("broken", JSONObject().put("t", "unknown"))
        try {
            SettingsBackup.parseBackup(backup.toString())
            fail("损坏的备份不能作为空设置覆盖本地偏好")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("设置"))
        }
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
