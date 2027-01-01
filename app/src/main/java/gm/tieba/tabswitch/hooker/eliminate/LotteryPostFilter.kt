package gm.tieba.tabswitch.hooker.eliminate

import android.text.SpannableStringBuilder
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.dao.PostFilterSetting
import gm.tieba.tabswitch.hooker.IHooker

// 屏蔽首页抽奖贴。判定证据链(2026-12-24 上机取证, 探针 B/C 实测 23.0.1.0):
// 官方推广抽奖贴(三国志王道天下吧等)的「抽奖」蓝框不再是独立组件——uiautomator
// 证实标签文本拼在标题 TextView 内("抽奖【送iPhoneDuo】…"), 管线复检证实其
// 合成卡内层键序列为 feed_head/title/abstract/pic/recommend_info/social_bar,
// 无 feed_tag 分段; CardTagView 绑定钩子零触发。即服务端把抽奖标签改为
// 标题段前缀文本下发, feed_tag/CardTagUiState 链路(22.15 老形态)已废弃。
// 判定腿(两腿并存, 覆盖新旧两种下发形态):
// 1) title 分段腿: 标题 UI 态(23.0.1.0 rs9 / 22.15.5.0 yq9 / 22.15.1.1 gh9,
//    三版回核形状一致)的 SpannableStringBuilder 字段以「抽奖」开头 → 整帖移除。
//    只按 startsWith 判 title: 正文含"抽奖"字的普通讨论帖不受影响
//    (见误伤边界), 蓝框语义=服务端下发的前缀标签, 拼在标题最前。
// 2) feed_tag 腿: 合成卡载荷内 feed_tag 组件 CharSequence 字段含「抽奖」
//    (22.15 老宿主兼容窗口内蓝框仍可能以此形态下发, 三版 CardTagUiState
//    contentSpan 形状回核一致)。
// 匹配规则: title 腿 startsWith(前缀语义, 防误删标题正文含"抽奖"的普通帖);
// feed_tag 腿 contains(蓝框是独立组件, 文本就是标签本身)。
// 误伤边界: 抽奖四态文案(进行中/未开始/已关闭/已结束)与推广标题共享「抽奖」
// 前缀; 正文/摘要不参与匹配, 用户自发的抽奖讨论帖(标题不含前缀)不命中。
class LotteryPostFilter : XposedContext(), IHooker {

    private val setting = PostFilterSetting.LOTTERY
    override fun key(): String = setting.key

    override fun hook() {
        // 列表入口 hook 统一走 FeedListPipeline(单 hook 多阶段链), 此处只注册阶段。
        // innerList 门控整列表置空(与 Score/GamePromo 口径一致): 外层入口命中时
        // 仅移除条目, 防未知形态把整页清空。setList 同时被 FeedTemplateAdapter.P/R
        // 转调(外层二跳), 需 owner 结构判定纠偏, 见 Fs9Api.isOuterFeedAdapter
        FeedListPipeline.registerPostFilter(setting) { list, owner, entry ->
            Fs9Api.filterTemplateList(
                list, Fs9Api.isInnerList(owner, entry), spec
            )
        }
    }

    // 抽奖文案统一特征: 服务端四态标签(进行中/未开始/已关闭/已结束)共享"抽奖"字样
    private val LOTTERY_TEXT_PREFIX = "抽奖"

    internal val spec = Fs9Api.TemplateFilterSpec(
        dropKeys = emptySet(),
        payloadPredicate = { payload -> payloadHasLotteryTag(payload) },
        payloadCheckAllOuter = true,
        // 平铺腿: feed_tag/title 作为顶层分段(非合成卡内嵌)时载荷直接是
        // CardTagUiState/rs9, 不设 segmentPredicate 则该形态永远漏拦
        flatPosts = true,
        segmentPredicate = { key, payload ->
            when (key) {
                // title 腿: 标题 UI 态首个 SpannableStringBuilder 字段(三版回核
                // 形状一致)以「抽奖」开头
                TITLE_KEY -> isLotteryTitle(payload)
                FEED_TAG_KEY -> isLotteryTag(payload)
                else -> false
            }
        },
    )

    private companion object {
        const val FEED_TAG_KEY = "feed_tag"
        const val TITLE_KEY = "title"
    }

    internal fun isLotteryTag(tag: Any): Boolean =
        Fs9Api.resolveCharSequenceFields(tag.javaClass).any { field ->
            if (field.type == String::class.java) return@any false
            val value = runCatching { field.get(tag) as? CharSequence }.getOrNull()
            hasLotteryLabel(value)
        }

    // title 分段判定: 标题 UI 态(rs9/yq9/gh9 三版同形)的首个 SpannableStringBuilder
    // 实例字段即标题富文本。startsWith 语义: 蓝框是服务端下发的前缀标签,
    // 标题正文含"抽奖"二字的普通讨论帖(如"晒一下抽奖结果")不会以它开头
    internal fun isLotteryTitle(state: Any): Boolean {
        for (field in Fs9Api.resolveCharSequenceFields(state.javaClass)) {
            if (field.type != SpannableStringBuilder::class.java) continue
            val value = runCatching { field.get(state) as? CharSequence }.getOrNull() ?: continue
            if (startsWithLotteryPrefix(value)) return true
        }
        return false
    }

    // 前缀判定(去首尾空白后 startsWith; JVM 单测直接覆盖此语义)
    internal fun startsWithLotteryPrefix(value: CharSequence?): Boolean =
        value?.toString()?.trim()?.startsWith(LOTTERY_TEXT_PREFIX) == true

    // 合成卡载荷内的内层判定(供 payloadPredicate): 载荷 List 字段逐元素按
    // cardKey 定位 feed_tag/title 组件再判定其载荷
    // (2026-12 上机取证: 抽奖贴=合成卡, 标签拼在 title 分段文本前缀)
    private fun payloadHasLotteryTag(payload: Any): Boolean {
        for (field in Fs9Api.resolveListFields(payload.javaClass)) {
            val inner = runCatching { field.get(payload) as? List<*> }.getOrNull() ?: continue
            for (item in inner) {
                if (item == null) continue
                when (Fs9Api.cardKey(item)) {
                    FEED_TAG_KEY -> {
                        val component = Fs9Api.cardPayload(item) ?: continue
                        if (isLotteryTag(component)) return true
                    }
                    TITLE_KEY -> {
                        val component = Fs9Api.cardPayload(item) ?: continue
                        if (isLotteryTitle(component)) return true
                    }
                }
            }
        }
        return false
    }

    // feed_tag 蓝框组件判定(contains: 组件文本就是标签本身)
    internal fun hasLotteryLabel(value: CharSequence?): Boolean {
        if (value == null) return false
        val text = value.toString().trim()
        if (text.isEmpty()) return false
        return LOTTERY_TEXT_PREFIX in text
    }
}
