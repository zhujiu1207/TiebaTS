package gm.tieba.tabswitch.dao

import gm.tieba.tabswitch.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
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
 * - auto_deobf_* 前缀: 历史版本遗留的自愈记录键(XposedInit 迁移会清理), 非设置。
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
    const val FORMAT_VERSION = 1

    /** 设备本地键: 不导出, 恢复时保留当前设备现值(不参与整体替换)。 */
    private val DEVICE_LOCAL_KEYS = setOf("log_dir", "log_file")

    /** 前缀排除: 历史遗留的非设置键。 */
    private val EXCLUDE_PREFIXES = listOf("auto_deobf_")

    /** 解析结果: 设置条目 + 备份元信息(恢复确认弹窗展示用)。 */
    class BackupData(
        val entries: Map<String, Any>,
        val exportTime: String,
        val moduleVersion: String,
    )

    fun isExcluded(key: String): Boolean =
        key in DEVICE_LOCAL_KEYS || EXCLUDE_PREFIXES.any { key.startsWith(it) }

    /** 当前快照中会进备份的设置项数(UI 提示用)。 */
    fun snapshotCount(): Int = Preferences.getAll().count { !isExcluded(it.key) }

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

    /**
     * 解析备份文本为条目映射, 内容非法时抛 IllegalArgumentException
     * (message 面向用户提示)。条目级异常(缺标签/未知类型)跳过不中断,
     * 不让单个坏条目毁掉整份恢复。
     */
    fun parseBackup(text: String): BackupData {
        val root = try {
            JSONObject(text)
        } catch (tr: Throwable) {
            throw IllegalArgumentException("文件内容不是有效的设置备份")
        }
        if (root.optString("type") != MARKER) {
            throw IllegalArgumentException("所选文件不是贴吧TS设置备份文件")
        }
        val prefsJson = root.optJSONObject("prefs")
            ?: throw IllegalArgumentException("备份文件缺少设置数据")
        val entries = HashMap<String, Any>()
        for (key in prefsJson.keys()) {
            if (isExcluded(key)) continue
            val entry = prefsJson.optJSONObject(key) ?: continue
            when (entry.optString("t")) {
                "b" -> entries[key] = entry.optBoolean("v")
                "s" -> entries[key] = entry.optString("v")
                "ss" -> {
                    val array = entry.optJSONArray("v") ?: continue
                    entries[key] = (0 until array.length())
                        .mapNotNull { array.optString(it) }
                        .toSet()
                }
                "n" -> entries[key] = entry.optLong("v")
            }
        }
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
