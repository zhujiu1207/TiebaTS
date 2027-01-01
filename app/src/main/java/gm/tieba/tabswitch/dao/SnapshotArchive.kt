package gm.tieba.tabswitch.dao

import gm.tieba.tabswitch.BuildConfig
import gm.tieba.tabswitch.dao.CollectionSnapshotCodec.BackupInfo
import gm.tieba.tabswitch.dao.CollectionSnapshotCodec.Entry
import gm.tieba.tabswitch.util.getExtension
import org.json.JSONObject
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

// SAF 可能返回无法定位的管道。ZIP 暂存到私有目录，预览和合并使用同一份文件，
// 用户取消或恢复结束即可删除。旧 JSON 继续走原有的限长解析和条目校验。
internal sealed class SnapshotImport(val info: BackupInfo) : Closeable {
    class Legacy(val backup: CollectionSnapshotCodec.DecodedBackup) : SnapshotImport(backup.info) {
        override fun close() = Unit
    }

    class Archive(val file: File) : SnapshotImport(SnapshotArchive.inspect(file)) {
        override fun close() {
            file.delete()
        }
    }

    companion object {
        fun prepare(input: InputStream, cacheDir: File, validate: (String, ByteArray) -> Boolean): SnapshotImport {
            var pending: File? = null
            try {
                return input.buffered().use { stream ->
                    stream.mark(2)
                    val zip = stream.read() == 'P'.code && stream.read() == 'K'.code
                    stream.reset()
                    if (!zip) return@use Legacy(CollectionSnapshotCodec.readBackup(stream, validate))
                    val file = File.createTempFile(".ts-snapshot-", ".zip", cacheDir)
                    pending = file
                    file.outputStream().use { stream.copyTo(it, 64 * 1024) }
                    Archive(file)
                }
            } catch (failure: Throwable) {
                pending?.delete()
                throw failure
            }
        }
    }
}

// snapshots.json 为清单，posts/<tid>.json 逐帖复用旧正文编码，图片以原始字节单独保存。
// 旧 JSON 的大小检查只作用于单帖正文，整包没有 64 MiB 限制。
internal object SnapshotArchive {
    private const val MANIFEST = "snapshots.json"
    private const val VERSION = 2
    private val postPath = Regex("posts/([1-9][0-9]{0,18})[.]json")
    private val imagePath = Regex("images/([1-9][0-9]{0,18})/([0-9a-f]{64})[.](jpeg|png|gif|webp|bmp)")

    fun write(
        output: OutputStream, entries: Sequence<Entry>, rowCount: Int,
        images: (Entry) -> Sequence<Pair<String, ByteArray>>
    ): Int {
        var posts = 0
        var pictures = 0L
        ZipOutputStream(output.buffered(64 * 1024)).use { zip ->
            for (entry in entries) {
                val path = "posts/${entry.tid}.json"
                require(postPath.matches(path) && entry.tid.toLongOrNull() != null) { "帖子编号无效" }
                zip.putNextEntry(ZipEntry(path))
                CollectionSnapshotCodec.writeBackup(zip, sequenceOf(entry), 1) { emptySequence() }
                zip.closeEntry()
                posts++
                val keys = HashSet<String>()
                for ((key, bytes) in images(entry)) {
                    require(entry.data.isNotEmpty() && keys.add(key) && keys.size <= MAX_SNAPSHOT_IMAGES) {
                        "帖子配图重复或超限"
                    }
                    require(bytes.size in 1..MAX_SNAPSHOT_IMAGE_BYTES) { "快照图片大小异常" }
                    val ext = getExtension(ByteBuffer.wrap(bytes))
                    val name = "images/${entry.tid}/$key.$ext"
                    require(imagePath.matches(name)) { "快照图片索引无效" }
                    val image = ZipEntry(name).apply {
                        method = ZipEntry.STORED
                        size = bytes.size.toLong()
                        crc = CRC32().apply { update(bytes) }.value
                    }
                    zip.putNextEntry(image)
                    zip.write(bytes)
                    zip.closeEntry()
                    pictures++
                }
            }
            check(posts == rowCount) { "快照条数在导出时发生变化" }
            // 清单最后写，发生读取或写入异常时，残缺包无法通过恢复预览。
            val header = JSONObject()
                .put("type", CollectionSnapshotCodec.MARKER)
                .put("version", VERSION)
                .put("module_version", BuildConfig.VERSION_NAME)
                .put("export_time", SimpleDateFormat("yyyyMMdd_HHmm", Locale.CHINA).format(Date()))
                .put("snapshot_count", posts)
                .put("image_count", pictures)
            zip.putNextEntry(ZipEntry(MANIFEST))
            zip.write(header.toString().toByteArray())
            zip.closeEntry()
        }
        return posts
    }

    fun inspect(file: File): BackupInfo = ZipFile(file).use { header(it) }

    private fun header(zip: ZipFile): BackupInfo {
        val manifest = requireNotNull(zip.getEntry(MANIFEST)) { "缺少快照清单" }
        val json = JSONObject(String(readBytes(zip, manifest, 16 * 1024), Charsets.UTF_8))
        require(json.getString("type") == CollectionSnapshotCodec.MARKER && json.getInt("version") == VERSION) {
            "快照备份格式不受支持"
        }
        val posts = json.getLong("snapshot_count")
        val pictures = json.getLong("image_count")
        require(posts in 0L..Int.MAX_VALUE.toLong() && pictures in 0L..posts * MAX_SNAPSHOT_IMAGES &&
            zip.size().toLong() == posts + pictures + 1) { "快照清单数量与文件不符" }
        return BackupInfo(json.getString("export_time"), json.getString("module_version"), posts.toInt())
    }

    // 只索引归档目录，逐帖交给数据库消费。正文冲突时可跳过整组图片，归档路径不落地。
    fun read(
        file: File, validate: (String, ByteArray) -> Boolean,
        consume: (Entry, Sequence<Pair<String, ByteArray>>) -> Unit
    ): Int = ZipFile(file).use { zip ->
        val info = header(zip)
        val posts = linkedMapOf<String, ZipEntry>()
        val images = mutableMapOf<String, MutableMap<String, ZipEntry>>()
        var seenManifest = false
        for (item in zip.entries()) {
            val name = item.name
            when {
                name == MANIFEST -> {
                    require(!seenManifest) { "快照清单重复" }
                    seenManifest = true
                }
                name.startsWith("posts/") -> {
                    val match = requireNotNull(postPath.matchEntire(name)) { "快照路径无效" }
                    require(posts.put(match.groupValues[1], item) == null) { "快照帖子重复" }
                }
                else -> {
                    val match = requireNotNull(imagePath.matchEntire(name)) { "快照图片路径无效" }
                    val (tid, key) = match.destructured
                    val pictures = images.getOrPut(tid) { linkedMapOf() }
                    require(pictures.size < MAX_SNAPSHOT_IMAGES && pictures.put(key, item) == null) { "快照图片重复或超限" }
                    require(item.size in 1L..MAX_SNAPSHOT_IMAGE_BYTES.toLong()) { "快照图片大小异常" }
                }
            }
        }
        require(posts.size == info.count && images.keys.all { it in posts }) { "快照和图片对应关系错误" }
        var failed = 0
        for ((tid, item) in posts) {
            val row = readPost(zip, item)
            val pictures = images.remove(tid).orEmpty()
            require(row.tid == tid && (row.data.isNotEmpty() || pictures.isEmpty())) { "快照内容与帖子不符" }
            if (row.data.isNotEmpty() && !validate(tid, row.data)) {
                failed++
                continue
            }
            consume(row, pictures.asSequence().map { (key, image) ->
                key to readBytes(zip, image, MAX_SNAPSHOT_IMAGE_BYTES)
            })
        }
        failed
    }

    private fun readPost(zip: ZipFile, item: ZipEntry): Entry {
        require(item.size in 1..CollectionSnapshotCodec.MAX_BACKUP_BYTES) { "单帖数据大小异常" }
        val crc = CRC32()
        val decoded = zip.getInputStream(item).use { input ->
            CollectionSnapshotCodec.readBackup(CheckedInputStream(input, crc))
        }
        require(crc.value == item.crc && decoded.info.count == 1) { "快照正文校验失败" }
        val row = requireNotNull(decoded.entries.singleOrNull()) { "帖子快照数据无效" }
        require(row.images.isEmpty()) { "图片应单独保存在快照中" }
        return row
    }

    private fun readBytes(zip: ZipFile, item: ZipEntry, limit: Int): ByteArray {
        require(item.size in 1L..limit.toLong()) { "快照文件大小异常" }
        val bytes = ByteArray(item.size.toInt())
        zip.getInputStream(item).use { input ->
            DataInputStream(input).readFully(bytes)
            require(input.read() == -1) { "快照文件大小不符" }
        }
        require(CRC32().apply { update(bytes) }.value == item.crc) { "快照文件校验失败" }
        return bytes
    }
}
