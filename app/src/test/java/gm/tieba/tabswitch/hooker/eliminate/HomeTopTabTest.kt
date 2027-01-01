package gm.tieba.tabswitch.hooker.eliminate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeTopTabTest {
    private val recommend = HomeTab(Any(), 1, "推荐")
    private val live = HomeTab(Any(), 6, "直播")
    private val follow = HomeTab(Any(), 0, "关注")

    @Test
    fun allHiddenRestoresOriginalRecommendEvenWhenItIsNotFirst() {
        val entries = listOf(live, recommend, HomeTab(Any(), -1, "无效"), HomeTab(Any(), 5, ""))
        val result = visibleHomeTabs(entries, setOf("推荐", "直播", "关注")) { error("关注已隐藏") }
        assertSame(recommend, result.single())
    }

    @Test
    fun missingRecommendRestoresFirstValidTab() {
        val entries = listOf(HomeTab(Any(), 5, null), live, follow)
        assertSame(live, visibleHomeTabs(entries, setOf("直播", "关注")) { null }.single())
    }

    @Test
    fun refreshUsesSameRulesAndDoesNotMutateCachedList() {
        val cached = listOf(recommend, live)
        val result = visibleHomeTabs(cached, setOf("直播")) { follow.value }
        assertEquals(listOf(recommend.value, follow.value), result.map { it.value })
        assertEquals(listOf(recommend, live), cached)
        assertEquals(result, visibleHomeTabs(result, setOf("直播")) { error("重复注入") })
    }

    @Test
    fun hiddenFollowAlsoMatchesServerAliasAndHiddenRecommendStaysHidden() {
        val entries = listOf(recommend, HomeTab(Any(), 0, "我的关注"), live)
        val result = visibleHomeTabs(entries, setOf("推荐", "关注")) { error("关注已隐藏") }
        assertSame(live, result.single())
    }

    @Test
    fun emptyCacheDoesNotCreateAnUpdate() {
        assertTrue(visibleHomeTabs(emptyList(), emptySet()) { error("无数据") }.isEmpty())
    }

    @Test
    fun failedFollowCreationCannotEmptyTheList() {
        val result = visibleHomeTabs(listOf(recommend), setOf("推荐")) { null }
        assertSame(recommend, result.single())
    }
}
