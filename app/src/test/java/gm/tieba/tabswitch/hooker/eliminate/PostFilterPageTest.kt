package gm.tieba.tabswitch.hooker.eliminate

import gm.tieba.tabswitch.dao.PostFilterSetting
import gm.tieba.tabswitch.hooker.eliminate.PostFilterPage.FORUM
import gm.tieba.tabswitch.hooker.eliminate.PostFilterPage.HOME
import gm.tieba.tabswitch.hooker.eliminate.PostFilterPage.OTHER
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PostFilterPageTest {
    @Test
    fun forumSwitchesAreIndependentAndRequireTheirOwnMainSwitch() {
        val settings = PostFilterSetting.entries
        val enabled = settings.mapTo(mutableSetOf()) { it.key }
        assertEquals(10, enabled.size)
        for (setting in settings) {
            assertTrue(HOME.allows(setting, enabled))
            assertFalse(FORUM.allows(setting, enabled))
            enabled.add(setting.forumKey)
            assertEquals(listOf(setting), settings.filter { FORUM.allows(it, enabled) })
            assertFalse(OTHER.allows(setting, enabled))
            enabled.remove(setting.key)
            assertFalse(HOME.allows(setting, enabled))
            assertFalse(FORUM.allows(setting, enabled))
            enabled.add(setting.key)
            enabled.remove(setting.forumKey)
        }
    }

    @Test
    fun changingSettingsBetweenPagesTakesEffectOnNextStartup() {
        val video = PostFilterSetting.VIDEO
        val help = PostFilterSetting.HELP
        val enabled = mutableSetOf(video.key, video.forumKey, help.key)
        try {
            PostFilterPage.captureSettings(enabled)
            enabled.remove(video.key)
            enabled.add(help.forumKey)
            assertTrue(HOME.allows(video))
            assertTrue(FORUM.allows(video))
            assertFalse(FORUM.allows(help))

            PostFilterPage.captureSettings(enabled)
            assertFalse(HOME.allows(video))
            assertFalse(FORUM.allows(video))
            assertTrue(FORUM.allows(help))
        } finally {
            PostFilterPage.captureSettings(emptySet())
        }
    }

    @Test
    fun sharedAdaptersUseTheirBoundPageAndUnrelatedAdaptersPassThrough() {
        val home = "com.baidu.tieba.homepage.personalize.HomeTemplateAdapter"
        val forum = "com.baidu.tieba.forum.template.FrsTemplateAdapter"
        assertEquals(HOME, PostFilterPage.fromAdapter(home) { OTHER })
        assertEquals(FORUM, PostFilterPage.fromAdapter(forum) { HOME })
        for (page in PostFilterPage.entries) {
            assertEquals(page, PostFilterPage.fromAdapter("com.baidu.tieba.feed.list.TemplateAdapter") { page })
            assertEquals(page, PostFilterPage.fromAdapter("com.baidu.tieba.feed.list.FeedTemplateAdapter") { page })
            assertEquals(OTHER, PostFilterPage.fromAdapter("other.CommentTemplateAdapter") { page })
            assertEquals(OTHER, PostFilterPage.fromAdapter(null) { page })
        }
    }
}
