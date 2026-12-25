package gm.tieba.tabswitch.dao

import gm.tieba.tabswitch.BuildConfig
import gm.tieba.tabswitch.dao.CollectionSnapshotCodec.BackupJsonReader
import gm.tieba.tabswitch.isObsoletePreference
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.CharacterCodingException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * TS 设置备份/恢复的数据层: TS_preferences 全量快照与 JSON 文本的互转。
 * SAF 文件选择与 UI 交互在 TSPreference 侧, 本类只做纯数据变换。
 *
 * 导出范围 = TS_preferences 全部键(排除项见 [isExcluded])。TS_config 不进备份:
 * EULA/自动签到风险确认/反混淆状态/签到日标记等是设备侧状态而非设置, 恢复时
 * 不触碰, 避免跨设备带入授权与反混淆计数等本机状态。
 *
 * 排除两类键:
 * - 设备本地键(log_dir/log_file): SAF 授权 uri 换设备/换目录必失效, 备份不带走、
 *   恢复不覆写——当前设备的运行日志目录在恢复后原样可用;
 * - 已废弃的设置和内部派生键，与启动清理共用名单；需迁移的旧开关仍保留。
 *
 * 值按类型标签序列化("b"=Boolean/"s"=String/"ss"=StringSet/"n"=Number):
 * 字符串集合与"值为数组的键"在 JSON 里无歧义, 必须带标签才能在恢复侧还原
 * 正确类型。恢复语义 = 整体替换为备份时刻的快照(备份中不存在的设置项随
 * [Preferences.restoreAll] 的清除回退默认值)。
 */
object SettingsBackup {

    /** 备份格式标记: 恢复侧据此识别本模块的备份文件, 防误选任意 JSON。 */
    const val MARKER = "TiebaTS_settings"

    /** 备份格式版本: 解析行为随格式演进分叉时按版本区分。 */
    const val FORMAT_VERSION = 2
    internal const val MAX_BACKUP_BYTES = 4 * 1024 * 1024
    private const val LEGACY_FORMAT_VERSION = 1

    /** 设备本地键: 不导出, 恢复时保留当前设备现值(不参与整体替换)。 */
    private val DEVICE_LOCAL_KEYS = setOf("log_dir", "log_file")
    internal val FONT_SCALE_KEYS = setOf(
        "custom_font_title_scale",
        "custom_font_first_scale",
        "custom_font_reply_scale",
        "custom_font_lzl_scale",
    )
    private val TEXT_KEYS = setOf(
        "content_filter", "frs_page_filter", "user_filter", "user_filter_id_map", "user_filter_name_map",
        "comment_toolbar_config", "sub_pb_latest_sort_default"
    )
    private val SWITCH_KEYS = setOf(
        "purge", "log", "low_spec_mode", "low_spec_image", "low_spec_anim", "low_spec_gif",
        "low_spec_video", "low_spec_video_preload", "low_spec_host_low_end", "purge_enter", "purge_my",
        "home_recommend", "enter_forum", "write_thread", "im_message", "hide_ai_card", "hide_sidebar",
        "home_top_tab_hide", "hide_gamepad", "hide_pb_interact_bar", "purge_chat_float", "hide_sign_popup",
        "fold_top_card_view", "follow_filter", "home_search_icon", "one_key_lottery", "auto_sign",
        "auto_open_sign", "red_tip", "origin_src_only_wifi", "origin_src", "collect_snapshot",
        "select_clipboard", "sub_pb_latest_sort", "comment_toolbar", "history_cache", "frs_tab",
        "msg_center_tab", "save_images", "emo_image_viewer", "remove_update", "forbid_gesture", "freeze_hot_update",
        "auto_refresh", "notification_detect", "retail_store", "purge_video", "purge_help_post",
        "purge_reply_post", "purge_vote_post", "purge_lottery_post", "purge_live_post", "purge_bounty_post",
        "purge_goods_post", "purge_score_post", "purge_game_promo_post", "purge_hot_post",
        "purge_recommend_forum", "msg_center_purge", "purge_share_chatroom", "purge_similar_thread",
        "custom_font_size",
        "get_user_id", "thread_snapshot", "home_top_bar", "hide_live", "hide_material", "hide_follow",
        "hide_delta", "hide_s16"
    )

    /** 解析结果: 设置条目 + 备份元信息(恢复确认弹窗展示用)。 */
    class BackupData(
        val entries: Map<String, Any>,
        val exportTime: String,
        val moduleVersion: String,
    )

    fun isExcluded(key: String): Boolean =
        key in DEVICE_LOCAL_KEYS || isObsoletePreference(key)

    fun buildBackupBytes(prefs: Map<String, *>): ByteArray {
        val bytes = buildBackupJson(prefs).toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_BACKUP_BYTES) { "设置备份超过 4 MiB，无法恢复，请精简设置后重试" }
        return bytes
    }

    /**
     * 把偏好快照序列化为备份 JSON(带缩进, 便于用户肉眼核查备份内容)。
     * 未知值类型跳过(当前写入端只产生 Boolean/String/StringSet, Number 分支是
     * 对潜在历史 int/long/float 值的兜底), 不让单条坏值毁掉整份备份。
     */
    fun buildBackupJson(prefs: Map<String, *>): String {
        val entries = JSONObject()
        for ((key, value) in prefs) {
            if (isExcluded(key)) continue
            val entry = JSONObject()
            when (value) {
                is Boolean -> entry.put("t", "b").put("v", value)
                is String -> entry.put("t", "s").put("v", value)
                is Set<*> -> entry.put("t", "ss").put("v", JSONArray(value.filterIsInstance<String>()))
                is Int -> entry.put("t", "i").put("v", value)
                is Long -> entry.put("t", "n").put("v", value)
                is Float -> entry.put("t", "f").put("v", value.toDouble())
                is Number -> entry.put("t", "n").put("v", value.toLong())
                else -> continue
            }
            entries.put(key, entry)
        }
        return JSONObject()
            .put("type", MARKER)
            .put("version", FORMAT_VERSION)
            .put("module_version", BuildConfig.VERSION_NAME)
            .put("export_time", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date()))
            .put("prefs", entries)
            .toString(2)
    }

    fun parseBackupBytes(bytes: ByteArray): BackupData {
        require(bytes.size <= MAX_BACKUP_BYTES) { "设置备份超过 4 MiB" }
        val text = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (failure: CharacterCodingException) {
            throw IllegalArgumentException("设置备份不是有效的 UTF-8 文本", failure)
        }
        return parseBackup(text)
    }

    /**
     * 解析备份文本为条目映射, 内容非法时抛 IllegalArgumentException
     * (message 面向用户提示)。条目级异常(缺标签/未知类型)跳过不中断,
     * 不让单个坏条目毁掉整份恢复。
     */
    fun parseBackup(text: String): BackupData {
        val document = text.removePrefix("\uFEFF")
        val root = try {
            val reader = BackupJsonReader(document.reader())
            reader.skipValue(checkUniqueNames = true)
            require(reader.isAtEnd())
            JSONObject(document)
        } catch (failure: Exception) {
            throw IllegalArgumentException("文件内容不是有效的设置备份", failure)
        }
        if (root.optString("type") != MARKER) {
            throw IllegalArgumentException("所选文件不是贴吧TS设置备份文件")
        }
        val formatVersion = (root.opt("version") as? Number)
            ?.toString()
            ?.toIntOrNull()
            ?: -1
        if (formatVersion !in LEGACY_FORMAT_VERSION..FORMAT_VERSION) {
            throw IllegalArgumentException("不支持的设置备份格式版本")
        }
        val prefsJson = root.optJSONObject("prefs")
            ?: throw IllegalArgumentException("备份文件缺少设置数据")
        val entries = HashMap<String, Any>()
        for (key in prefsJson.keys()) {
            if (isExcluded(key)) continue
            val entry = prefsJson.optJSONObject(key) ?: continue
            val tag = entry.optString("t")
            val value = entry.opt("v")
            if (key in SWITCH_KEYS && tag != "b") continue
            if (key in TEXT_KEYS && tag != "s") continue
            if (key == "home_top_tab_hide_names" && tag != "ss") continue
            if (key in FONT_SCALE_KEYS && tag != "i" && tag != "n") continue
            when (tag) {
                "b" -> if (value is Boolean) entries[key] = value
                "s" -> if (value is String) entries[key] = value
                "ss" -> {
                    val array = value as? JSONArray ?: continue
                    if ((0 until array.length()).any { array.opt(it) !is String }) continue
                    entries[key] = (0 until array.length()).map { array.getString(it) }.toSet()
                }
                "i", "n" -> {
                    if (tag == "i" && formatVersion < 2) continue
                    val number = (value as? Number)?.toString()?.toLongOrNull() ?: continue
                    if (key in FONT_SCALE_KEYS) {
                        if (number in FontScale.MIN..FontScale.MAX) entries[key] = number.toInt()
                    } else if (tag == "i") {
                        if (number in Int.MIN_VALUE..Int.MAX_VALUE) entries[key] = number.toInt()
                    } else entries[key] = number
                }
                "f" -> if (formatVersion >= 2 && value is Number) {
                    val number = value.toFloat()
                    if (number.isFinite()) entries[key] = number
                }
            }
        }
        require(prefsJson.length() == 0 || entries.isNotEmpty()) { "备份中没有可恢复的设置" }
        return BackupData(
            entries,
            root.optString("export_time"),
            root.optString("module_version"),
        )
    }

    /** 恢复执行: 整体替换 TS_preferences, 设备本地键保留现值。 */
    fun restore(entries: Map<String, Any>) {
        Preferences.restoreAll(entries, DEVICE_LOCAL_KEYS)
    }
}

internal object FontScale {
    const val MIN = 50
    const val MAX = 200
    const val DEFAULT = 100

    fun normalize(value: Long): Int = if (value in MIN..MAX) value.toInt() else DEFAULT
}
