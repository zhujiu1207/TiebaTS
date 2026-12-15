package gm.tieba.tabswitch.hooker.eliminate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PurgeSimilarThreadTest {
    private class Content

    private class Page {
        private val content: Content? = null
        fun current(): Content? = content
        fun other(index: Int): Content? = if (index == 0) content else null
    }

    private class AmbiguousPage {
        val content: Content? = null
        fun other(): Content? = content
    }

    @Suppress("UNUSED_PARAMETER")
    private object Header {
        @JvmStatic fun insert(page: Page, list: ArrayList<*>, index: Int, fragment: Any): Int = index
        @JvmStatic fun unrelated(page: Page, list: List<*>, index: Int, fragment: Any): Int = index
    }

    @Suppress("UNUSED_PARAMETER")
    private object AmbiguousHeader {
        @JvmStatic fun insert(page: AmbiguousPage, list: ArrayList<*>, index: Int, fragment: Any): Int = index
    }

    private val hooker = PurgeSimilarThread()

    @Test
    fun resolvesOnlyTheNoArgGetterFromTheArrayListAnchor() {
        val getter = hooker.resolveGetter(Header::class.java, Content::class.java)
        assertEquals(Page::class.java.getDeclaredMethod("current"), getter)
    }

    @Test
    fun missingAnchorFailsRegistration() {
        val failure = assertThrows(IllegalStateException::class.java) {
            hooker.resolveGetter(Page::class.java, Content::class.java)
        }
        assertTrue(failure.message.orEmpty().contains("锚点候选 0"))
    }

    @Test
    fun missingFieldFailsRegistration() {
        val failure = assertThrows(IllegalStateException::class.java) {
            hooker.resolveGetter(Header::class.java, String::class.java)
        }
        assertTrue(failure.message.orEmpty().contains("字段候选 0"))
    }

    @Test
    fun multipleGettersFailRegistration() {
        val failure = assertThrows(IllegalStateException::class.java) {
            hooker.resolveGetter(AmbiguousHeader::class.java, Content::class.java)
        }
        assertTrue(failure.message.orEmpty().contains("getter 候选 2"))
    }
}
