package gm.tieba.tabswitch.hooker.deobfuscation

import gm.tieba.tabswitch.dao.AcRule
import gm.tieba.tabswitch.dao.AcRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 宿主版本区间判断语义固化: 它是"规则加载/静默降级/版本提示"三态分流的总判据,
 * 误判直接决定高版本宿主上的用户看到什么行为。既有语义: 位数不齐按缺失位为 0
 * 比较, 任何一位不可解析(带字母后缀等)整体判不满足。
 */
class DeobfuscationHelperTest {

    @Test
    fun emptyRuleStoreNeverCountsAsComplete() {
        for (expected in listOf(-1, 0, 53)) {
            assertFalse(DeobfuscationHelper.ruleCountMatches(expected, 0))
        }
    }

    @Test
    fun legacyStoresRequireRowsAndRecordedCountsMustMatch() {
        assertTrue(DeobfuscationHelper.ruleCountMatches(-1, 1))
        assertTrue(DeobfuscationHelper.ruleCountMatches(53, 53))
        assertFalse(DeobfuscationHelper.ruleCountMatches(53, 52))
        assertFalse(DeobfuscationHelper.ruleCountMatches(53, 54))
        assertFalse(DeobfuscationHelper.ruleCountMatches(0, 1))
    }

    @Test
    fun recognizesConstructorsWithoutAcceptingMissingMethods() {
        assertTrue(DeobfuscationHelper.hasRuleTarget(String::class.java, "<init>"))
        assertFalse(DeobfuscationHelper.hasRuleTarget(Runnable::class.java, "<init>"))
        assertTrue(DeobfuscationHelper.hasRuleTarget(String::class.java, "length"))
        assertFalse(DeobfuscationHelper.hasRuleTarget(String::class.java, "missingMethod"))
    }

    @Test
    fun tabControllerReadAndWriteRulesShareOneRegistration() {
        val matcher = "has_show_message_tab_tips"
        val rules = listOf(
            AcRule.create(matcher, "com.baidu.tieba.npf", "T"),
            AcRule.create(matcher, "com.baidu.tieba.npf", "c0"),
            AcRule.create(matcher, "com.baidu.tieba.ndf", "T")
        )
        assertEquals(listOf("com.baidu.tieba.npf", "com.baidu.tieba.ndf"), AcRules.distinctClasses(rules).toList())
    }

    @Before
    fun setUp() {
        // 每个用例先把当前版本复位为本模块的适配目标(2026-12-07 对齐当前基线
        // 22.15.5.0, 旧值 22.13.1.1 为历史适配版本残留), 需要其他版本的用例自行覆盖
        DeobfuscationHelper.sCurrentTbVersion = "22.15.5.0"
    }

    @Test
    fun satisfiesLowerBoundAndExactVersion() {
        assertTrue(DeobfuscationHelper.isTbSatisfyVersionRequirement("12.53.1.0"))
        assertTrue(DeobfuscationHelper.isTbSatisfyVersionRequirement("22.15.5.0"))
    }

    @Test
    fun doesNotSatisfyHigherVersion() {
        assertFalse(DeobfuscationHelper.isTbSatisfyVersionRequirement("22.16.0.0"))
    }

    @Test
    fun comparisonIsNumericNotLexicographic() {
        // 字符串序 "10" < "9", 数值序相反——这里必须是数值序
        DeobfuscationHelper.sCurrentTbVersion = "22.15.5.10"
        assertTrue(DeobfuscationHelper.isTbSatisfyVersionRequirement("22.15.5.9"))
    }

    @Test
    fun missingPartsCountAsZero() {
        DeobfuscationHelper.sCurrentTbVersion = "22.15"
        assertTrue(DeobfuscationHelper.isTbSatisfyVersionRequirement("22.15.0.0"))
        assertFalse(DeobfuscationHelper.isTbSatisfyVersionRequirement("22.15.0.1"))
    }

    @Test
    fun nonNumericRequiredPartNeverSatisfies() {
        assertFalse(DeobfuscationHelper.isTbSatisfyVersionRequirement("22.15.5.beta"))
    }

    @Test
    fun nonNumericCurrentPartNeverSatisfies() {
        DeobfuscationHelper.sCurrentTbVersion = "22.15.5.0-rc"
        assertFalse(DeobfuscationHelper.isTbSatisfyVersionRequirement("22.15.5.0"))
    }

    @Test
    fun betweenIsInclusiveOnBothEnds() {
        assertTrue(DeobfuscationHelper.isTbBetweenVersionRequirement("12.53.1.0", "22.15.5.0"))
    }

    @Test
    fun betweenExcludesOutsideRange() {
        // 上界之上
        assertFalse(DeobfuscationHelper.isTbBetweenVersionRequirement("12.53.1.0", "22.14.9.9"))
        // 下界之下
        assertFalse(DeobfuscationHelper.isTbBetweenVersionRequirement("22.16.0.0", "22.20.0.0"))
    }

    // ---- rootCauseOf: 失败弹窗"原因:"段的提炼语义(2026-12-16 用户反馈定案,
    // 决定性 linker 原文藏在 suppressed 链深处, 弹窗截断吞掉根因) ----

    // 32 位宿主场景的聚合异常形态, suppressed 链逐字取自 2026-12-16 用户日志
    @Test
    fun detects32BitHostFromSuppressedChain() {
        val path1 = UnsatisfiedLinkError("Failed to load native library: dexkit")
        path1.addSuppressed(UnsatisfiedLinkError(
            "dlopen failed: \"/data/app/~~x/base.apk!/lib/arm64-v8a/libdexkit.so\" is 64-bit instead of 32-bit"))
        val agg = IllegalStateException("libdexkit.so 全部 3 条加载路径均失败", path1)
        val reason = DeobfuscationHelper.rootCauseOf(agg)
        assertTrue(reason.contains("32 位"))
        assertTrue(reason.contains("64 位"))
    }

    // 深层嵌套(suppressed 的 suppressed)同样要命中: toString 递归含全链
    @Test
    fun detects32BitThroughDoubleNesting() {
        val leaf = UnsatisfiedLinkError(
            "dlopen failed: \"libdexkit.so.arm64-v8a.1013265.so\" is 64-bit instead of 32-bit")
        val mid = IllegalStateException("路径 3 失败", leaf)
        val agg = IllegalStateException("全部 3 条加载路径均失败")
        agg.addSuppressed(mid)
        assertTrue(DeobfuscationHelper.rootCauseOf(agg).contains("32 位"))
    }

    @Test
    fun unknownCauseFallsBackToExportHint() {
        val reason = DeobfuscationHelper.rootCauseOf(IllegalStateException("path 2 失败"))
        assertTrue(reason.contains("导出"))
        // 兜底文案不得暴露原始异常文本(完整堆栈由导出按钮承载)
        assertFalse(reason.contains("path 2"))
    }

    @Test
    fun nullMessageAndPlainRuntimeAlsoFallBack() {
        val noMsg = RuntimeException()
        assertTrue(DeobfuscationHelper.rootCauseOf(noMsg).contains("导出"))
        // 32-bit 判定对大小写不敏感(linker 消息大小写随系统版本可能变化)
        val upper = UnsatisfiedLinkError("IS 64-BIT INSTEAD OF 32-BIT")
        assertTrue(DeobfuscationHelper.rootCauseOf(upper).contains("32 位"))
    }
}
