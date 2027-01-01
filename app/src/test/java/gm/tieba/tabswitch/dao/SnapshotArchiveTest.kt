package gm.tieba.tabswitch.dao

import gm.tieba.tabswitch.dao.CollectionSnapshotCodec.Entry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class SnapshotArchiveTest {
    @get:Rule val temp = TemporaryFolder()
    private val key = "b".repeat(64)
    private val photo = "GIF89a-test".toByteArray()
    private val row = Entry("42", "图文帖子", byteArrayOf(1, 2), 123, 8_123_456_789L)
    private val placeholder = Entry("43", "占位", byteArrayOf(), 456)

    private fun sample(): File = temp.newFile().also { file ->
        file.outputStream().use { output ->
            SnapshotArchive.write(output, sequenceOf(row, placeholder), 2) { entry ->
                if (entry === row) sequenceOf(key to photo) else emptySequence()
            }
        }
    }

    @Test
    fun streamsSeventyTwoMiBAcrossNinePostsAndKeepsTheirImagesSeparate() {
        val file = temp.newFile()
        val rows = (1..9).asSequence().map { id ->
            Entry(id.toString(), "帖子$id", byteArrayOf(id.toByte()), id.toLong(), 9_000_000_000L + id)
        }
        file.outputStream().use { output ->
            val count = SnapshotArchive.write(output, rows, 9) { entry ->
                sequenceOf(key to ByteArray(MAX_SNAPSHOT_IMAGE_BYTES) { entry.data.first() })
            }
            assertEquals(9, count)
        }
        assertTrue(file.length() > CollectionSnapshotCodec.MAX_BACKUP_BYTES)
        ZipFile(file).use { zip ->
            assertEquals(19, zip.size())
            val image = zip.getEntry("images/1/$key.jpeg")
            assertEquals(ZipEntry.STORED, image.method)
            assertEquals(MAX_SNAPSHOT_IMAGE_BYTES.toLong(), image.size)
        }
        val prepared = file.inputStream().use { SnapshotImport.prepare(it, temp.root) { _, _ -> true } }
        val staged = (prepared as SnapshotImport.Archive).file
        prepared.use {
            assertEquals(9, it.info.count)
            var seen = 0
            val invalid = SnapshotArchive.read(staged, { id, data -> id.toInt() == data.single().toInt() }) { entry, images ->
                val id = ++seen
                assertEquals(id.toString(), entry.tid)
                assertEquals("帖子$id", entry.title)
                assertEquals(9_000_000_000L + id, entry.markPid)
                assertTrue(entry.images.isEmpty())
                val (storedKey, bytes) = images.single()
                assertEquals(key, storedKey)
                assertEquals(MAX_SNAPSHOT_IMAGE_BYTES, bytes.size)
                assertTrue(bytes.all { value -> value == id.toByte() })
            }
            assertEquals(0, invalid)
            assertEquals(9, seen)
        }
        assertFalse(staged.exists())
    }

    @Test
    fun noImageExportCanExceedTheLegacyLimitWithPostDataAlone() {
        val file = temp.newFile()
        val random = java.util.Random(42)
        val rows = (1..17).asSequence().map { id ->
            val data = ByteArray(4 * 1024 * 1024).also { random.nextBytes(it) }
            Entry(id.toString(), "快照", data, 7)
        }
        file.outputStream().use { output -> SnapshotArchive.write(output, rows, 17) { emptySequence() } }
        assertTrue(file.length() > CollectionSnapshotCodec.MAX_BACKUP_BYTES)
        var restored = 0
        SnapshotArchive.read(file, { _, _ -> true }) { entry, images ->
            assertEquals(4 * 1024 * 1024, entry.data.size)
            assertFalse(images.iterator().hasNext())
            restored++
        }
        assertEquals(17, restored)
    }

    @Test
    fun rejectsInvalidPostButRetainsEmptyPlaceholderAndReleasesCancelledPreview() {
        val file = sample()
        val prepared = file.inputStream().use { SnapshotImport.prepare(it, temp.root) { _, _ -> true } }
        val staged = (prepared as SnapshotImport.Archive).file
        prepared.close()
        assertFalse(staged.exists())
        val restored = mutableListOf<String>()
        val invalid = SnapshotArchive.read(file, { _, _ -> false }) { entry, images ->
            restored.add(entry.tid)
            assertFalse(images.iterator().hasNext())
        }
        assertEquals(1, invalid)
        assertEquals(listOf("43"), restored)
    }

    @Test
    fun identifiesLegacyJsonWithAndWithoutEmbeddedPictures() {
        val withImage = Entry("42", "图文", row.data, 123, row.markPid, mapOf(key to photo))
        val data = CollectionSnapshotCodec.encode(listOf(withImage, placeholder))
        SnapshotImport.prepare(data.inputStream(), temp.root) { tid, _ -> tid == "42" }.use { backup ->
            val entries = (backup as SnapshotImport.Legacy).backup.entries
            assertEquals(2, entries.size)
            assertArrayEquals(photo, entries.first().images[key])
            assertTrue(entries.last().images.isEmpty())
        }
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test
    fun rejectsTruncationAndCleansPartialCopies() {
        val file = sample()
        RandomAccessFile(file, "rw").use { it.setLength(it.length() - 22) }
        assertThrows(IOException::class.java) {
            file.inputStream().use { SnapshotImport.prepare(it, temp.root) { _, _ -> true } }
        }
        assertEquals(listOf(file), temp.root.listFiles()!!.toList())
    }

    @Test
    fun detectsCorruptImageAndRejectsWrongFolderOrThread() {
        val file = sample()
        val bytes = file.readBytes()
        val index = bytes.toString(Charsets.ISO_8859_1).indexOf("GIF89a-test")
        assertTrue(index >= 0)
        bytes[index] = 0
        file.writeBytes(bytes)
        assertThrows(IllegalArgumentException::class.java) {
            SnapshotArchive.read(file, { _, _ -> true }) { _, images -> images.toList() }
        }
        val intact = sample()
        for (replacement in listOf("../image.gif", "images/87/$key.gif", "posts/87.json")) {
            val changed = temp.newFile()
            ZipFile(intact).use { source ->
                ZipOutputStream(changed.outputStream()).use { output ->
                    for (item in source.entries()) {
                        val change = if (replacement.startsWith("posts/")) item.name == "posts/42.json"
                            else item.name.startsWith("images/")
                        output.putNextEntry(ZipEntry(if (change) replacement else item.name))
                        source.getInputStream(item).use { it.copyTo(output) }
                        output.closeEntry()
                    }
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                SnapshotArchive.read(changed, { _, _ -> true }) { _, images -> images.toList() }
            }
        }
    }

    @Test
    fun failedExportHasNoUsableManifest() {
        val output = ByteArrayOutputStream()
        assertThrows(IOException::class.java) {
            SnapshotArchive.write(output, sequenceOf(row), 1) { throw IOException("图片读取失败") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SnapshotImport.prepare(output.toByteArray().inputStream(), temp.root) { _, _ -> true }
        }
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }
}
