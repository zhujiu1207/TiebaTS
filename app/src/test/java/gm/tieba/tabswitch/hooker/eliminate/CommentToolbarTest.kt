package gm.tieba.tabswitch.hooker.eliminate

import org.junit.Assert.assertEquals
import org.junit.Test

class CommentToolbarTest {
    @Test
    fun repeatedConfigCannotDuplicateAnIcon() {
        val items = mutableListOf("voice", "image", "emotion", "vip")
        reorderToolbarItems(items, listOf("image", "image", "voice", "emotion", "vip")) { it }
        assertEquals(listOf("image", "voice", "emotion", "vip"), items)
    }

    @Test
    fun repeatedDescriptionsPreserveDistinctItemsAndOtherSlots() {
        val items = mutableListOf("voice1", "other", "image1", "image2", "voice2")
        repeat(2) {
            reorderToolbarItems(items, listOf("image", "voice")) { it.dropLast(1) }
        }
        assertEquals(listOf("image1", "other", "image2", "voice1", "voice2"), items)
    }
}
