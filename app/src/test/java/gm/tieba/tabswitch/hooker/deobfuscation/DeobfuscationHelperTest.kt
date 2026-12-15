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
}
