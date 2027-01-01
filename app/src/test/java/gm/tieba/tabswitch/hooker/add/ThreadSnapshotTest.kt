package gm.tieba.tabswitch.hooker.add

import gm.tieba.tabswitch.dao.Registration
import gm.tieba.tabswitch.dao.SnapshotWriter
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException

class ThreadSnapshotTest {
    private fun bookmarks(vararg tids: Int): JSONObject {
        val rows = JSONArray()
        for (tid in tids) rows.put(JSONObject().put("thread_id", tid.toString()).put("is_deleted", 1))
        return JSONObject().put("error", JSONObject().put("errno", "0"))
            .put("error_code", 0).put("store_thread", rows)
    }

    @Test
    fun syncIncludesDeletedPostsAndChecksEveryPageBeforeConfirmingRemoval() {
        val requests = mutableListOf<Int>()
        val first = bookmarks(*(1..20).toList().toIntArray())
        val result = confirmedBookmarks(setOf("1", "21", "22")) { offset ->
            requests.add(offset)
            when (offset) {
                0 -> first
                20 -> bookmarks(21)
                else -> bookmarks()
            }
        }
        assertEquals(listOf(0, 20, 21, 0, 20, 21), requests)
        assertEquals((1..21).map { it.toString() }.toSet(), result)
    }

    @Test
    fun shortPageCannotProveThatLaterBookmarksAreGone() {
        val owned = setOf("42")
        assertNull(confirmedBookmarks(owned) { if (it == 0) bookmarks(1, 2) else null })
        val result = confirmedBookmarks(owned) { if (it == 0) bookmarks(1, 2) else bookmarks(42) }
        assertEquals(setOf("1", "2", "42"), result)
    }

    @Test
    fun syncRejectsFailedIncompleteOrRepeatedPages() {
        val first = bookmarks(*(1..20).toList().toIntArray())
        for (last in listOf(null, first, bookmarks(0), bookmarks(21, 21), JSONObject(),
            bookmarks().put("error_code", 1), bookmarks().put("error", JSONObject().put("errno", 4)))) {
            assertNull(confirmedBookmarks(setOf("21")) { offset -> if (offset == 0) first else last })
        }
    }

    @Test
    fun syncRequiresIndependentConfirmationEvenForEmptyCollections() {
        val owned = setOf("42")
        var calls = 0
        assertNull(confirmedBookmarks(owned) { if (++calls == 1) bookmarks() else bookmarks(42) })
        calls = 0
        assertNull(confirmedBookmarks(owned) { if (++calls == 1) bookmarks() else null })
        calls = 0
        val empty = confirmedBookmarks(owned) {
            calls++
            bookmarks()
        }
        assertEquals(emptySet<String>(), empty)
        assertEquals(2, calls)
    }

    private class Header(val errorno: Int)
    private class Page(val current_page: Int)
    private class Topic(
        val id: Long, val is_deleted: Int = 0, val first_post_id: Long = 11,
        val collect_status: Int = 0, val collect_mark_pid: String = "", val title: String = "标题"
    )
    private class Post(
        val id: Long = 11, val floor: Int = 1, val content: List<Any> = listOf("正文"),
        val pic_content: List<String> = emptyList(), val no_pic_content: List<String> = emptyList(),
        val arr_video: List<String> = emptyList(), val video_info: Any? = null
    )
    private class Request(private val tid: Long, val pn: Int? = null, val updateType: Int = 4) {
        fun get_kz() = tid
    }
    private class Data(
        val thread: Topic?, val page: Page? = Page(1), val post_list: List<Post> = listOf(Post()),
        val first_floor: Post? = null, val first_floor_post: Post? = null
    )
    private class Response(val data: Data?, val error: Header? = null) {
        fun toByteArray() = byteArrayOf(7)
    }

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
    fun onlyExplicitlySuccessfulLaterPagesSkipParsing() {
        val snapshot = ThreadSnapshot()
        val check = ThreadSnapshot::class.java.getDeclaredMethod("isSuccessfulLaterPage", Any::class.java)
        check.isAccessible = true
        fun skipsParsing(response: Any?) = check.invoke(snapshot, response) as Boolean

        val success = Header(0)
        val secondPage = Data(null, Page(2))
        assertTrue(skipsParsing(Response(secondPage, success)))
        assertFalse(skipsParsing(Response(secondPage, Header(4))))
        assertFalse(skipsParsing(Response(secondPage)))
        for (page in listOf(null, Page(-1), Page(0), Page(1))) {
            assertFalse(skipsParsing(Response(Data(null, page), success)))
        }
        assertFalse(skipsParsing(null))
        assertFalse(skipsParsing(Response(null, success)))
        assertFalse(skipsParsing(Any()))
        val wrongType = object {
            val data = object { val page = object { val current_page = 2L } }
            val error = success
        }
        assertFalse(skipsParsing(wrongType))
    }

    @Test
    fun missingResponseDataCannotReplaceHostResult() {
        assertNull(snapshotThread(null, "42"))
        assertNull(snapshotThread(Response(null), "42"))
        assertNull(snapshotThread(Response(Data(null)), "42"))
    }

    @Test
    fun deletedThreadUsesItsOwnOpeningRequestEvenWhenOnlyErrorRemains() {
        val deleted = Response(null, Header(4))
        val tid = 8_123_456_789L
        for (type in listOf(3, 4, 6)) {
            assertEquals(tid.toString(), snapshotRequestTid(deleted.data, Request(tid, updateType = type)))
        }
        assertEquals("42", snapshotRequestTid(Data(null), Request(42, 1)))
        assertEquals("42", snapshotRequestTid(Data(Topic(0)), Request(42, 0)))
        assertEquals("42", snapshotRequestTid(Data(Topic(42)), null))
        assertNull(snapshotRequestTid(null, null))
        assertNull(snapshotRequestTid(null, Request(0)))
        assertNull(snapshotThread(Response(Data(Topic(42, is_deleted = 1)), Header(0)), "42"))
    }

    @Test
    fun mismatchesAndPaginationCannotReplayTheFirstPage() {
        assertNull(snapshotRequestTid(Data(Topic(43)), Request(42)))
        assertNull(snapshotRequestTid(Data(null, Page(2)), Request(42)))
        assertNull(snapshotRequestTid(null, Request(42, 2)))
        assertNull(snapshotRequestTid(null, Request(42, -1)))
        assertNull(snapshotRequestTid(null, Request(42, updateType = 1)))
        assertNull(snapshotRequestTid(null, Request(42, updateType = 2)))
        assertNull(snapshotRequestTid(Data(Topic(42)), Request(42, pn = 1, updateType = 2)))
    }

    @Test
    fun onlyConfirmedDeletionCanReplay() {
        assertTrue(shouldReplaySnapshot(4, null))
        assertTrue(shouldReplaySnapshot(0, Topic(42, is_deleted = 1)))
        assertFalse(shouldReplaySnapshot(0, Topic(42)))
        for (code in listOf(110009, -1, 5, 403)) {
            assertFalse(shouldReplaySnapshot(code, null))
            assertFalse(shouldReplaySnapshot(code, Topic(42, is_deleted = 1)))
        }
    }

    private class MemoryStore : SnapshotWriter {
        val rows = mutableMapOf<String, ByteArray>()
        var pid = 0L
        var fail = false
        val images = mutableSetOf<String>()

        override fun register(tid: String, title: String, markPid: Long, data: ByteArray, account: String?): Registration {
            if (fail) return Registration.FAILED
            pid = markPid
            if (rows[tid]?.isNotEmpty() == true) return Registration.EXISTING
            rows[tid] = data.copyOf()
            return if (data.isEmpty()) Registration.PLACEHOLDER else Registration.SAVED
        }

        override fun complete(tid: String, data: ByteArray, preview: ByteArray?, imageKeys: Set<String>): Boolean {
            val current = rows[tid] ?: return false
            if (!current.contentEquals(preview ?: byteArrayOf())) return false
            if (preview != null) images.retainAll(imageKeys)
            rows[tid] = data.copyOf()
            return true
        }

        override fun delete(tid: String, account: String?) = rows.remove(tid) != null
    }

    private val store = MemoryStore()
    private val capture = SnapshotCapture(store)
    private val request = Request(42)
    private val preview = Response(Data(Topic(42)))
    private val complete = Response(Data(Topic(42), post_list = listOf(Post(), Post(12, 2))))

    @Test
    fun latestOpeningWinsEvenWhenOlderRequestFinishesLast() {
        val latest = Request(42)
        capture.begin("42", request)
        capture.begin("42", latest)
        capture.capture("42", preview, latest, byteArrayOf(2), full = false)
        capture.begin("42", request)
        capture.capture("42", complete, request, byteArrayOf(3), full = true)
        capture.mark("42", "标题", 11)
        assertArrayEquals(byteArrayOf(2), store.rows["42"])
        assertTrue(capture.capture("42", complete, latest, byteArrayOf(4), full = true))
        assertArrayEquals(byteArrayOf(4), store.rows["42"])
    }

    @Test
    fun reopeningInvalidatesOldContentBeforeNewBodyArrives() {
        capture.capture("42", complete, request, byteArrayOf(1), full = true)
        val next = Request(42)
        capture.begin("42", next)
        capture.capture("42", Response(null), next, byteArrayOf(2), full = false)
        assertEquals(Registration.PLACEHOLDER, capture.mark("42", "标题", 11))
        assertFalse(capture.capture("42", complete, request, byteArrayOf(3), full = true))
        assertTrue(capture.capture("42", complete, next, byteArrayOf(4), full = true))
        assertArrayEquals(byteArrayOf(4), store.rows["42"])
    }

    @Test
    fun markInFlightKeepsTheOpeningItStartedFrom() {
        val task = Any()
        capture.capture("42", preview, request, byteArrayOf(1), full = false)
        capture.beginMark(task, "42")
        capture.capture("42", complete, Request(42), byteArrayOf(2), full = true)
        capture.mark("42", "标题", 11, task)
        assertArrayEquals(byteArrayOf(1), store.rows["42"])
    }

    private class Picture(val origin_src: String, val type: Int = 3)

    @Test
    fun upgradingPreviewKeepsOnlyImagesReferencedByTheFullPage() {
        val url = "https://tiebapic.baidu.com/forum/pic/item/1.jpg"
        val key = SnapshotPicture(listOf(url)).key
        val first = Post(content = listOf(Picture(url)))
        val page = Response(Data(Topic(42), post_list = listOf(first, Post(12, 2))))
        capture.capture("42", preview, request, byteArrayOf(1), full = false)
        capture.mark("42", "标题", 11)
        store.images.addAll(listOf(key, "obsolete"))
        assertTrue(capture.capture("42", complete, request, byteArrayOf(2), full = true, rawResponse = page))
        assertEquals(setOf(key), store.images)
    }

    @Test
    fun legacyReplayEncodesConvertedListEvenWithoutPictures() {
        val original = byteArrayOf(1)
        val linked = mutableListOf<Any>()
        val bytes = legacyReplayBytes("42", original, Any(), { complete }) { page, _ -> linked.add(page); false }
        assertSame(complete, linked.single())
        assertArrayEquals(byteArrayOf(7), bytes)
        assertSame(original, legacyReplayBytes("42", original, preview, { it }) { _, _ -> false })
        assertArrayEquals(byteArrayOf(7), legacyReplayBytes("42", original, preview, { it }) { _, _ -> true })
        assertNull(legacyReplayBytes("43", original, Any(), { complete }) { _, _ -> error("跨帖") })
        assertNull(legacyReplayBytes("42", original, Any(), { null }) { _, _ -> error("转换失败") })
    }

    @Test
    fun markAfterLoadingSavesImmediatelyAndReplayRestoresTheActualFloor() {
        val bytes = byteArrayOf(1)
        capture.capture("42", complete, request, bytes, full = true)
        assertTrue(store.rows.isEmpty())
        bytes[0] = 9
        assertEquals(Registration.SAVED, capture.mark("42", "标题", 8_123_456_789L))
        assertArrayEquals(byteArrayOf(1), store.rows["42"])
        val restored = Topic(42)
        restoreSnapshotMark(restored, store.pid)
        assertEquals(1, restored.collect_status)
        assertEquals("8123456789", restored.collect_mark_pid)
        val old = Topic(42, collect_mark_pid = "111")
        restoreSnapshotMark(old, 0)
        assertEquals(1, old.collect_status)
        assertEquals("111", old.collect_mark_pid)
    }

    @Test
    fun markBeforeResponseFillsPlaceholderAndOnlyUpgradesThisOpening() {
        assertEquals(Registration.PLACEHOLDER, capture.mark("42", "标题", 12))
        assertArrayEquals(byteArrayOf(), store.rows["42"])
        assertTrue(capture.capture("42", preview, request, byteArrayOf(1), full = false))
        assertTrue(capture.capture("42", complete, request, byteArrayOf(2), full = true))
        assertFalse(capture.capture("42", complete, Request(42), byteArrayOf(3), full = true))
        assertArrayEquals(byteArrayOf(2), store.rows["42"])
        assertEquals(12L, store.pid)
    }

    @Test
    fun latePreviewCannotReplaceFullPageAndLateFullPageCanImproveSavedPreview() {
        capture.capture("42", complete, request, byteArrayOf(2), full = true)
        capture.capture("42", preview, request, byteArrayOf(1), full = false)
        capture.mark("42", "标题", 12)
        assertArrayEquals(byteArrayOf(2), store.rows["42"])
        capture.cancel("42")
        val next = Request(42)
        capture.capture("42", preview, next, byteArrayOf(3), full = false)
        capture.mark("42", "标题", 13)
        assertTrue(capture.capture("42", complete, next, byteArrayOf(4), full = true))
        assertEquals(13L, store.pid)
        assertArrayEquals(byteArrayOf(4), store.rows["42"])
    }

    @Test
    fun failedMarkRetriesWithTheBestPageAndPreservesTheMarkedFloor() {
        capture.capture("42", complete, request, byteArrayOf(2), full = true)
        store.fail = true
        assertEquals(Registration.FAILED, capture.mark("42", "标题", 123))
        store.fail = false
        assertTrue(capture.capture("42", preview, request, byteArrayOf(1), full = false))
        assertArrayEquals(byteArrayOf(2), store.rows["42"])
        assertEquals(123L, store.pid)
    }

    @Test
    fun sameSizedDifferentSnapshotCannotBeOverwrittenByDelayedFullPage() {
        capture.capture("42", preview, request, byteArrayOf(1), full = false)
        capture.mark("42", "标题", 12)
        store.rows["42"] = byteArrayOf(9)
        assertFalse(capture.capture("42", complete, request, byteArrayOf(2), full = true))
        assertArrayEquals(byteArrayOf(9), store.rows["42"])
        assertEquals(Registration.EXISTING, capture.mark("42", "标题", 99))
        assertEquals(99L, store.pid)
        assertArrayEquals(byteArrayOf(9), store.rows["42"])
    }

    @Test
    fun cancellationPreventsLateResponseOrFailedRegistrationFromRecreatingRow() {
        capture.mark("42", "标题", 12)
        assertTrue(capture.cancel("42"))
        assertFalse(capture.capture("42", preview, request, byteArrayOf(1), full = false))
        store.fail = true
        assertEquals(Registration.FAILED, capture.mark("42", "标题", 13))
        capture.cancel("42")
        store.fail = false
        capture.capture("42", complete, request, byteArrayOf(2), full = true)
        assertTrue(store.rows.isEmpty())
        capture.mark("42", "标题", 14)
        assertArrayEquals(byteArrayOf(2), store.rows["42"])
        assertEquals(14L, store.pid)
    }

    @Test
    fun rejectsFailedConversionMissingBodyAndWrongFloorBeforeSaving() {
        val invalid = listOf(null, Response(null), Response(Data(Topic(43))),
            Response(Data(Topic(42), Page(2))), Response(Data(Topic(42)), Header(110009)),
            Response(Data(Topic(42), post_list = emptyList())),
            Response(Data(Topic(42), post_list = listOf(Post(12, 2)))),
            Response(Data(Topic(42), post_list = listOf(Post(content = emptyList())))))
        capture.mark("42", "标题", 12)
        for (response in invalid) {
            assertFalse(capture.capture("42", response, request, byteArrayOf(1), full = true))
        }
        assertArrayEquals(byteArrayOf(), store.rows["42"])
        val image = Post(content = emptyList(), pic_content = listOf("image"))
        val photo = Response(Data(Topic(42), first_floor_post = image, post_list = emptyList()))
        assertTrue(capture.capture("42", photo, request, byteArrayOf(2), full = true))
        assertArrayEquals(byteArrayOf(2), store.rows["42"])
    }

    @Test
    fun preCollectionPagesAreBoundedAndIsolatedByThread() {
        val pages = SnapshotCapture(store, byteLimit = 4)
        fun load(id: Long, bytes: ByteArray) {
            pages.capture(id.toString(), Response(Data(Topic(id))), Request(id), bytes, full = true)
        }
        load(42, byteArrayOf(1, 2))
        load(43, byteArrayOf(3, 4))
        load(44, byteArrayOf(4))
        pages.mark("42", "", 12)
        pages.mark("43", "", 12)
        assertArrayEquals(byteArrayOf(), store.rows["42"])
        assertArrayEquals(byteArrayOf(3, 4), store.rows["43"])
        load(44, ByteArray(5))
        pages.mark("44", "", 12)
        assertArrayEquals(byteArrayOf(), store.rows["44"])
        val limited = SnapshotCapture(store)
        for (id in 45L..49L) {
            limited.capture(id.toString(), Response(Data(Topic(id))), Request(id), byteArrayOf(1), full = true)
        }
        limited.mark("45", "", 12)
        assertArrayEquals(byteArrayOf(), store.rows["45"])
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
