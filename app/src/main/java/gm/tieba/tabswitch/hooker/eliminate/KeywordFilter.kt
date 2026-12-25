package gm.tieba.tabswitch.hooker.eliminate

import gm.tieba.tabswitch.dao.Preferences.getString
import java.util.concurrent.ConcurrentHashMap

// 关键词过滤: 设置项按 "/" 隔开多个关键词, 命中任一即过滤。
// 关键词为纯文本子串匹配(预转小写, 忽略大小写), 不支持正则元字符。
// UserFilter 亦复用本接口的切分+缓存机制做 ID 名单解析(纯数字 ID 不受小写化影响)
internal interface KeywordFilter {

    fun key(): String

    // 按 key 缓存切分结果, 设置值变更后首个回调重切; 空段(trim 后)忽略。
    // CHM + 键值快照原子比较(HistoryCache 的 Pair 快照同口径): 本钩点挂在
    // FrsPageFilter/ContentFilter/UserFilter 的 proto build 回调上(每条响应
    // 构建触发), 此前 synchronized(HashMap) 的命中路径也要拿锁, 改为无锁读
    fun getKeywords(): List<String> {
        val _keywords = getString(key()) ?: return emptyList()
        val cached = cache[key()]
        if (cached != null && cached.first == _keywords) return cached.second
        val keywords = _keywords.split('/').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        cache[key()] = _keywords to keywords
        return keywords
    }

    // 启用门控后的关键词(过滤回调统一入口): TYPE_DIALOG 文本过滤的开关只管
    // 启停(2026-12-23 起关闭保留名单文本), 启用状态存 "<key>_enabled" 布尔键。
    // 无键=true 兼容旧版升级: 旧版语义"有值即启用", 升级后未点过开关的用户
    // 行为不变; 显式 false 时返回空=不过滤, 名单文本原样保留
    fun getActiveKeywords(): List<String> {
        val enabledKey = gm.tieba.tabswitch.hooker.dialogEnabledKey(key())
        if (gm.tieba.tabswitch.dao.Preferences.getAll().containsKey(enabledKey) &&
            !gm.tieba.tabswitch.dao.Preferences.getBoolean(enabledKey)
        ) return emptyList()
        return getKeywords()
    }

    // 文本命中任一关键词; 文本侧整串转小写一次, 关键词已在缓存时预转小写
    fun matchesKeyword(keywords: List<String>, text: String?): Boolean {
        if (text.isNullOrEmpty()) return false
        val lower = text.lowercase()
        return keywords.any { lower.contains(it) }
    }

    companion object {
        // 按过滤器 key 分别缓存，避免多个过滤器共用同一槽位互相覆盖
        private val cache = ConcurrentHashMap<String, Pair<String, List<String>>>()
    }
}
