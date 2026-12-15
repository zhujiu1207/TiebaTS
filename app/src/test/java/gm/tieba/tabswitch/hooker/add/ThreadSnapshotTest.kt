package gm.tieba.tabswitch.hooker.add

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException

class ThreadSnapshotTest {
    private class Header(val errorno: Int)
    private class Page(val current_page: Int)
    private class Topic(val id: Long)
    private class Data(val thread: Topic?, val page: Page? = Page(1))
    private class Response(val data: Data?, val error: Header? = null)

    @Test
    fun acceptsOnlyMatchingSuccessfulFirstPage() {
        val topic = Topic(42)
        assertSame(topic, snapshotThread(Response(Data(topic), Header(0)), "42"))
        assertSame(topic, snapshotThread(Response(Data(topic, null)), "42"))
        assertNull(snapshotThread(Response(Data(topic, Page(2))), "42"))
        assertNull(snapshotThread(Response(Data(topic), Header(4)), "42"))
        assertNull(snapshotThread(Response(Data(topic)), "43"))
        assertNull(snapshotThread(Response(Data(Topic(0))), "0"))
    }

    @Test
    fun firstPageRejectsNegativeAndUnexpectedPageNumbers() {
        assertTrue(isSnapshotFirstPage(null))
        assertTrue(isSnapshotFirstPage(0))
        assertTrue(isSnapshotFirstPage(1))
        for (number in listOf(Int.MIN_VALUE, -1, 2, Int.MAX_VALUE, 1L, "1")) {
            assertFalse(isSnapshotFirstPage(number))
        }
        val topic = Topic(42)
        assertSame(topic, snapshotThread(Response(Data(topic, Page(0))), "42"))
        assertNull(snapshotThread(Response(Data(topic, Page(-1))), "42"))
    }

    @Test
    fun missingResponseDataCannotReplaceHostResult() {
        assertNull(snapshotThread(null, "42"))
        assertNull(snapshotThread(Response(null), "42"))
        assertNull(snapshotThread(Response(Data(null)), "42"))
    }

    open class Http(val command: Int) {
        var mError = 4
        var mErrorString = "original"
        var mAppealInfo: String? = "appeal"
        var pbData: String? = null
        fun getError() = mError

        fun decodeInBackGround(cmd: Int, bytes: ByteArray) {
            require(cmd == 302001 && command == cmd)
            mErrorString = "decoded"
            mAppealInfo = null
            mError = 0
            when (bytes.single().toInt()) {
                1 -> mError = 5
                2 -> return
                3 -> error("partial decode")
            }
            pbData = "snapshot"
            if (this is Socket) decodeData = "socket"
        }
    }

    class Socket : Http(302001) {
        var decodeData = "unchanged"
    }

    @Test
    fun unsuccessfulOrThrowingDecodePreservesEveryOriginalField() {
        for (msg in listOf(Http(302001), Socket())) {
            msg.pbData = "original data"
            assertFalse(restoreLegacyResponse(msg, 302001, byteArrayOf(1), msg is Socket))
            assertFalse(restoreLegacyResponse(msg, 302001, byteArrayOf(2), msg is Socket))
            val failure = runCatching { restoreLegacyResponse(msg, 302001, byteArrayOf(3), msg is Socket) }
            assertTrue(failure.exceptionOrNull() is InvocationTargetException)
            assertEquals(4, msg.mError)
            assertEquals("original", msg.mErrorString)
            assertEquals("appeal", msg.mAppealInfo)
            assertEquals("original data", msg.pbData)
            if (msg is Socket) assertEquals("unchanged", msg.decodeData)
        }
    }

    @Test
    fun successfulDecodePublishesHttpAndSocketResults() {
        for (msg in listOf(Http(302001), Socket())) {
            assertTrue(restoreLegacyResponse(msg, 302001, byteArrayOf(0), msg is Socket))
            assertEquals(0, msg.mError)
            assertEquals("decoded", msg.mErrorString)
            assertNull(msg.mAppealInfo)
            assertEquals("snapshot", msg.pbData)
            if (msg is Socket) assertEquals("socket", msg.decodeData)
        }
    }
}
