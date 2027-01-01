package gm.tieba.tabswitch.hooker.add

import gm.tieba.tabswitch.dao.isSnapshotPlaceholder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapshotImagesTest {
    private val original = "https://tiebapic.baidu.com/forum/pic/item/123.jpg?sign=x%2Fy"
    private val preview = "http://imgsrc.baidu.com/forum/preview.jpg"

    private class Part(
        val type: Int, val origin_src: String, val cdn_src: String,
        val src: String = "", val big_cdn_src: String = "", val big_src: String = "", val cdn_src_active: String = ""
    )
    private class Post(val content: List<Part>, val pic_content: List<Part> = emptyList())
    private class Data(val first_floor: Post?, val post_list: List<Post>)
    private class Response(val data: Data)

    @Test
    fun restrictsDownloadsToTiebaImagesAndPreservesSignedQueries() {
        assertEquals(original, snapshotImageUrl(original + "#fragment"))
        assertEquals("https://imgsrc.baidu.com/forum/preview.jpg", snapshotImageUrl(preview))
        for (raw in listOf("file:///data/a.jpg", "http://127.0.0.1/x", "https://tiebapic.baidu.com.invalid/x",
            "https://user@tiebapic.baidu.com/a", "https://tiebapic.baidu.com:123/a", "https://baidu.com/a")) {
            assertNull(snapshotImageUrl(raw))
        }
    }

    @Test
    fun rewritesSavedPictureReferencesOnlyAndKeepsTheFallbackUrl() {
        val first = Part(3, original, preview)
        val copy = Part(3, original, preview)
        val emoji = Part(2, original, preview)
        val missing = Part(3, original + "2", preview + "2")
        val response = Response(Data(Post(listOf(first, emoji)), listOf(Post(listOf(missing), listOf(copy)))))
        val pictures = mutableListOf<SnapshotPicture>()
        snapshotPictures(response) { _, picture -> pictures.add(picture) }
        assertEquals(3, pictures.size)
        assertEquals(listOf(original, snapshotImageUrl(preview)), pictures.first().urls)
        val key = pictures.first().key
        assertEquals(64, key.length)
        assertEquals(2, linkSnapshotPictures(response, "42", setOf(key)))
        assertEquals(original, first.origin_src.substringBefore('#'))
        assertEquals("42" to key, snapshotImageRef(first.origin_src))
        assertEquals("42" to key, snapshotImageRef(copy.cdn_src))
        assertEquals("42" to key, snapshotImageRef(copy.big_cdn_src))
        assertEquals(preview, emoji.cdn_src)
        assertEquals(preview + "2", missing.cdn_src)
        assertNull(snapshotImageRef(original))
        assertNull(snapshotImageRef(first.origin_src + "bad"))
        assertNull(snapshotImageRef(first.origin_src.replace("-42-", "-0-")))
        assertEquals(original.lastIndexOf('/'), first.origin_src.lastIndexOf('/'))
    }

    @Test
    fun olderSnapshotsWithOnlyReplyPicturesCanFallBackToCdn() {
        val part = Part(3, "", preview, src = "width=720&pic=123")
        val response = Response(Data(null, listOf(Post(listOf(part)))))
        val keys = mutableSetOf<String>()
        snapshotPictures(response) { _, picture ->
            assertEquals(listOf(snapshotImageUrl(preview)), picture.urls)
            keys.add(picture.key)
        }
        assertEquals(0, linkSnapshotPictures(response, "81", emptySet()))
        assertEquals(1, linkSnapshotPictures(response, "81", keys))
        assertEquals("81" to keys.single(), snapshotImageRef(part.src))
        assertTrue(part.origin_src.isEmpty())
    }

    @Test
    fun placeholderDetectionPreservesOtherSmallPictures() {
        assertFalse(isSnapshotPlaceholder(ByteArray(4262)))
        assertFalse(isPlaceholderPreview(238, 238) { _, _ -> 0xffeeeeee.toInt() })
        assertFalse(isPlaceholderPreview(560, 315) { _, _ -> error("无需读像素") })
        val samples = mapOf(
            (60 to 60) to 0xf6deb0, (225 to 60) to 0xc8befb, (90 to 90) to 0x332e92,
            (150 to 90) to 0xef648e, (120 to 150) to 0x2eb6ff, (225 to 225) to 0xf5ccde
        )
        assertTrue(isPlaceholderPreview(238, 238) { x, y -> samples.getValue(x to y) })
    }

    @Test
    fun largeImagesAreSampledForDisplay() {
        assertEquals(1, snapshotSampleSize(1080, 1920))
        assertEquals(4, snapshotSampleSize(8000, 8000))
        assertEquals(8, snapshotSampleSize(1, 60000))
        assertTrue(snapshotSampleSize(Int.MAX_VALUE, Int.MAX_VALUE) > 1)
    }
}
