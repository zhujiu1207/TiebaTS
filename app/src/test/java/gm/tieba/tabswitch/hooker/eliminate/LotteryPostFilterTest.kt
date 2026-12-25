package gm.tieba.tabswitch.hooker.eliminate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LotteryPostFilterTest {

    private val filter = LotteryPostFilter()

    @Test
    fun matchesLotteryLabelAcrossCharSequenceForms() {
        assertTrue(filter.hasLotteryLabel("抽奖进行中"))
        assertTrue(filter.hasLotteryLabel(StringBuilder("抽奖未开始")))
        // 蓝框组件文本起点不可假设: 图标占位/空白/前缀符号不阻断匹配
        assertTrue(filter.hasLotteryLabel(" 【抽奖】"))
        assertFalse(filter.hasLotteryLabel("活动进行中"))
        assertFalse(filter.hasLotteryLabel("   "))
        assertFalse(filter.hasLotteryLabel(null))
    }

    @Test
    fun matchesLotteryTitleByPrefixOnly() {
        // title 腿按 startsWith: 服务端前缀标签命中。
        // 注: JVM 单测无 Android runtime, 用 StringBuilder 子类模拟
        // SpannableStringBuilder 字段类型判定不可行, 故经 CharSequence 通路覆盖
        // startsWith 语义的输入; 字段类型过滤逻辑由上机验证兜底
        assertTrue(filter.startsWithLotteryPrefix("抽奖【送iPhoneDuo】公测"))
        assertTrue(filter.startsWithLotteryPrefix("抽奖进行中"))
        // 标题正文含"抽奖"但不以它开头的普通讨论帖不命中(误伤边界)
        assertFalse(filter.startsWithLotteryPrefix("晒一下抽奖结果"))
        assertFalse(filter.startsWithLotteryPrefix("吧内活动: 抽奖送好礼"))
    }

    @Test
    fun readsLotteryLabelOnlyFromCharSequenceFields() {
        assertTrue(filter.isLotteryTag(FeedTagLabel("抽奖")))
        assertTrue(filter.isLotteryTag(FeedTagLabel("抽奖已结束")))
        assertFalse(filter.isLotteryTag(FeedTagLabel("官方社区")))
        assertFalse(filter.isLotteryTag(OtherText("抽奖")))
    }

    // 模拟标题 UI 态的字段类型判定走 JVM 不可行(SpannableStringBuilder not mocked),
    // 前缀语义经 startsWithLotteryPrefix 覆盖; 字段类型过滤由上机验证兜底
    private class FeedTagLabel(label: String) {
        val contentSpan: CharSequence = StringBuilder(label)
    }

    private class OtherText(private val label: String) {
        fun text(): String = label
    }

}
