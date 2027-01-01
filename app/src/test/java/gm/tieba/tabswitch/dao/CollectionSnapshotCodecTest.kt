package gm.tieba.tabswitch.dao

import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Assert.fail
import org.junit.Test
import org.json.JSONObject

/**
 * 收藏快照备份编解码(CollectionSnapshotCodec)的回归防线。
 *
 * <p>同 SettingsBackupTest 口径: 依赖的 org.json 由 testImplementation 的
 * org.json:json 提供; ThreadSnapshotStore 的 DB 读写走 SQLiteDatabase 无法在
 * JVM 实例化, 因此只测纯编解码层(encode/decode/peekInfo/base64)与校验规则;
 * 导出/恢复落库路径由上机验证兜底。
 */
class CollectionSnapshotCodecTest {
    @Test
    fun imageBytesTravelWithTheirPostAcrossStreamingBackup() {
        val image = ByteArray(700_001) { it.toByte() }
        val keys = listOf("a".repeat(64), "b".repeat(64))
        val rows = listOf(
            CollectionSnapshotCodec.Entry("42", "图文", byteArrayOf(1), 7, 123,
                mapOf(keys[0] to image, keys[1] to byteArrayOf(4, 5))),
            entry("43", "旧快照", byteArrayOf(3), 8)
        )
        val restored = CollectionSnapshotCodec.decode(CollectionSnapshotCodec.encode(rows))
        assertEquals(2, restored.size)
        assertEquals(123L, restored[0].markPid)
        assertArrayEquals(image, restored[0].images[keys[0]])
        assertArrayEquals(byteArrayOf(4, 5), restored[0].images[keys[1]])
        assertTrue(restored[1].images.isEmpty())
        val output = java.io.ByteArrayOutputStream()
        CollectionSnapshotCodec.writeBackup(output, rows.asSequence(), 2) { emptySequence() }
        val textOnly = CollectionSnapshotCodec.decode(output.toByteArray())
        assertTrue(textOnly.all { it.images.isEmpty() })
        assertArrayEquals(rows.first().data, textOnly.first().data)
    }

    @Test
    fun rejectsMalformedAndDuplicateSnapshotImages() {
        val key = "1".repeat(64)
        for (images in listOf(""""x":"AA=="""", """"$key":"?"""", """"$key":"AA==","$key":"Ag=="""")) {
            val json = """{"type":"TiebaTS_collection","version":1,"snapshots":[{"tid":"42","images":{$images},"data":"AQ=="}]}"""
            assertThrows(IllegalArgumentException::class.java) { CollectionSnapshotCodec.decode(json.toByteArray()) }
        }
    }

    @Test
    fun preservesMarkedPostIdAndAcceptsBackupsWithoutIt() {
        val rows = listOf(
            CollectionSnapshotCodec.Entry("42", "标题", byteArrayOf(1), 7, 8_123_456_789L),
            entry("43", "旧备份", byteArrayOf(2), 8),
            CollectionSnapshotCodec.Entry("44", "占位", byteArrayOf(), 9, 123L)
        )
        val bytes = CollectionSnapshotCodec.encode(rows)
        val json = JSONObject(bytes.toString(Charsets.UTF_8)).getJSONArray("snapshots")
        assertEquals("8123456789", json.getJSONObject(0).getString("mark_pid"))
        assertTrue(!json.getJSONObject(1).has("mark_pid"))
        val restored = CollectionSnapshotCodec.decodeBackup(bytes).entries
        assertEquals(listOf(8_123_456_789L, 0L, 123L), restored.map { it.markPid })
        assertArrayEquals(rows.first().data, restored.first().data)
    }

    @Test
    fun exportsLargeSingleEntryWithoutBufferingEncodedPayload() {
        val data = ByteArray(47 * 1024 * 1024)
        var size = 0L
        val sink = object : java.io.OutputStream() {
            override fun write(value: Int) { size++ }
            override fun write(bytes: ByteArray, offset: Int, length: Int) { size += length }
        }
        assertEquals(1, CollectionSnapshotCodec.writeBackup(sink, sequenceOf(entry("52", "test", data, 888)), 1))
        val encoded = (data.size + 2L) / 3 * 4
        assertTrue(size in (encoded + 1)..(encoded + 512))
    }

    @Test
    fun streamsBase64AcrossChunkBoundariesAndEscapesTitles() {
        val entries = (0..3).map { index ->
            val data = ByteArray(48 * 1024 + index) { (it * 31).toByte() }
            entry((index + 1).toString(), "换行\r\n\"\\\t⭐", data, 7)
        }
        val json = JSONObject(CollectionSnapshotCodec.encode(entries).toString(Charsets.UTF_8))
        val rows = json.getJSONArray("snapshots")
        entries.forEachIndexed { index, source ->
            assertEquals(source.title, rows.getJSONObject(index).getString("title"))
            assertEquals(java.util.Base64.getEncoder().encodeToString(source.data), rows.getJSONObject(index).getString("data"))
        }
    }

    @Test
    fun propagatesPartialOutputFailureWithoutConsumingNextRow() {
        val sink = object : java.io.OutputStream() {
            var remaining = 8192
            override fun write(value: Int) {
                if (remaining-- <= 0) throw java.io.IOException("partial output")
            }
        }
        val rows = sequence {
            yield(entry("1", "", ByteArray(1024 * 64), 1))
            fail("写入失败后不应继续读下一行")
        }
        assertThrows(java.io.IOException::class.java) { CollectionSnapshotCodec.writeBackup(sink, rows, 2) }
    }

    @Test
    fun streamingReaderSupportsLegacyFieldOrderAndEscapedBase64() {
        val text = """{"snapshots":[false,{"data":"\/w==","title":"旧版","tid":"9","cached_at":123},
            {"tid":"10","data":null},{"tid":"11","data":""}],"export_time":"then",
            "snapshot_count":99,"version":1,"type":"TiebaTS_collection","extra":[{}]}"""
        val backup = CollectionSnapshotCodec.readBackup(text.byteInputStream())
        assertEquals(4, backup.info.count)
        assertEquals("then", backup.info.exportTime)
        assertEquals(2, backup.invalidCount)
        assertEquals(listOf("9", "11"), backup.entries.map { it.tid })
        assertEquals("旧版", backup.entries.first().title)
        assertEquals(123L, backup.entries.first().cachedAt)
        assertArrayEquals(byteArrayOf(-1), backup.entries.first().data)
    }

    @Test
    fun streamingReaderPreservesCarriageReturnAndAcceptsCrLfWhitespace() {
        val text = """{
  "type":"TiebaTS_collection",
  "version":1,
  "snapshots":[{"tid":"9","title":"before\rafter","data":""}]
}""".replace("\n", "\r\n")
        val backup = CollectionSnapshotCodec.readBackup(text.byteInputStream())
        assertEquals("before\rafter", backup.entries.single().title)
    }

    @Test
    fun streamingReaderRejectsIncompleteAndAmbiguousDocuments() {
        val text = """{"type":"TiebaTS_collection","version":1,"snapshots":[{"tid":"9","data":""}]}"""
        for (input in listOf(text.dropLast(1), text + "null", text.dropLast(1) + ",\"snapshots\":[]}",
            text.replace("\"version\":1", "\"version\":2"))) {
            assertThrows(IllegalArgumentException::class.java) {
                CollectionSnapshotCodec.readBackup(input.byteInputStream())
            }
        }
    }

    @Test
    fun streamingReaderRejectsInvalidPrimitiveInIgnoredField() {
        val template = """{"type":"TiebaTS_collection","version":1,"snapshots":[],"extra":VALUE}"""
        for (value in listOf("truth", "01", "1.", "nullx", "[tru]")) {
            assertThrows(IllegalArgumentException::class.java) {
                CollectionSnapshotCodec.readBackup(template.replace("VALUE", value).byteInputStream())
            }
        }
    }

    @Test
    fun streamingReaderRejectsTrailingCommasInContainers() {
        val documents = listOf(
            """{"type":"TiebaTS_collection","version":1,"snapshots":[],}""",
            """{"type":"TiebaTS_collection","version":1,"snapshots":[,]}""",
            """{"type":"TiebaTS_collection","version":1,"snapshots":[],"extra":{"value":1,}}""",
            """{"type":"TiebaTS_collection","version":1,"snapshots":[],"extra":[1,]}"""
        )
        for (document in documents) {
            assertThrows(IllegalArgumentException::class.java) {
                CollectionSnapshotCodec.readBackup(document.byteInputStream())
            }
        }
    }

    @Test
    fun streamingReaderRejectsExcessiveNestingWithoutOverflowingTheStack() {
        val nested = "[".repeat(10_000) + "0" + "]".repeat(10_000)
        val document = """{"type":"TiebaTS_collection","version":1,"snapshots":[],"extra":$nested}"""
        assertThrows(IllegalArgumentException::class.java) {
            CollectionSnapshotCodec.readBackup(document.byteInputStream())
        }
    }

    @Test
    fun streamingReaderRejectsDuplicateMetadataAndEntryFields() {
        val documents = listOf(
            """{"type":"TiebaTS_collection","version":1,"module_version":"a","module_version":"b","snapshots":[]}""",
            """{"type":"TiebaTS_collection","version":1,"export_time":"a","export_time":"b","snapshots":[]}""",
            """{"type":"TiebaTS_collection","version":1,"snapshots":[{"tid":"1","tid":"2","data":""}]}""",
            """{"type":"TiebaTS_collection","version":1,"snapshots":[{"tid":"1","data":"","data":""}]}"""
        )
        for (document in documents) {
            assertThrows(IllegalArgumentException::class.java) {
                CollectionSnapshotCodec.readBackup(document.byteInputStream())
            }
        }
    }

    @Test
    fun streamingReaderEnforcesByteLimitIncludingTrailingWhitespace() {
        val header = """{"type":"TiebaTS_collection","version":1,"snapshots":[]}""".toByteArray()
        fun padded(extra: Int) = object : java.io.InputStream() {
            private var position = 0
            private val size = CollectionSnapshotCodec.MAX_BACKUP_BYTES.toInt() + extra
            override fun read(): Int = error("只应批量读取")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (position == size) return -1
                val count = minOf(length, size - position)
                buffer.fill(32, offset, offset + count)
                if (position < header.size) header.copyInto(buffer, offset, position, minOf(position + count, header.size))
                position += count
                return count
            }
        }
        assertEquals(0, CollectionSnapshotCodec.readBackup(padded(0)).info.count)
        assertThrows(IllegalArgumentException::class.java) { CollectionSnapshotCodec.readBackup(padded(1)) }
    }

    @Test
    fun streamingReaderDecodesLargeBase64WithoutBufferingTheEncodedString() {
        val payload = ByteArray(2 * 1024 * 1024) { (it % 251).toByte() }
        val encoded = CollectionSnapshotCodec.encodeBase64(payload)
        val json = """{"type":"TiebaTS_collection","version":1,"snapshots":[{"tid":"1","data":"$encoded"}]}"""
        val decoded = CollectionSnapshotCodec.readBackup(json.byteInputStream()).entries.single().data
        assertArrayEquals(payload, decoded)
    }

    @Test
    fun streamingReaderDecodesSingleEntryNearBackupSizeLimit() {
        val payloadSize = ((CollectionSnapshotCodec.MAX_BACKUP_BYTES - 256) / 4 * 3).toInt()
        val prefix = """{"type":"TiebaTS_collection","version":1,"snapshots":[{"tid":"1","data":"""".toByteArray()
        val suffix = """"}]}""".toByteArray()
        val encodedSize = payloadSize / 3 * 4
        val input = object : java.io.InputStream() {
            private var position = 0
            private val encodedEnd = prefix.size + encodedSize
            private val inputSize = encodedEnd + suffix.size

            override fun read(): Int = error("只应批量读取")

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (position == inputSize) return -1
                val count = minOf(length, inputSize - position)
                for (index in 0 until count) {
                    val sourcePosition = position + index
                    buffer[offset + index] = when {
                        sourcePosition < prefix.size -> prefix[sourcePosition]
                        sourcePosition < encodedEnd -> 'A'.code.toByte()
                        else -> suffix[sourcePosition - encodedEnd]
                    }
                }
                position += count
                return count
            }
        }
        val backup = CollectionSnapshotCodec.readBackup(input)
        assertEquals(1, backup.info.count)
        assertEquals(0, backup.invalidCount)
        val decoded = backup.entries.single().data
        assertEquals(payloadSize, decoded.size)
        assertTrue(decoded.all { it == 0.toByte() })
    }

    @Test
    fun streamingReaderHandlesManySmallEntriesWithinBackupLimit() {
        val entryCount = 1_500_000
        val chunks = ArrayList<java.io.InputStream>()
        chunks.add(
            """{"type":"TiebaTS_collection","version":1,"snapshots":[""".byteInputStream()
        )
        var nextId = 1
        while (nextId <= entryCount) {
            val chunk = StringBuilder()
            val endId = minOf(nextId + 999, entryCount)
            while (nextId <= endId) {
                if (nextId > 1) chunk.append(',')
                chunk.append("{\"tid\":\"").append(nextId).append("\",\"data\":\"\"}")
                nextId++
            }
            chunks.add(chunk.toString().byteInputStream())
        }
        chunks.add("]}".byteInputStream())

        val backup = CollectionSnapshotCodec.readBackup(
            java.io.SequenceInputStream(java.util.Collections.enumeration(chunks))
        )
        assertEquals(entryCount, backup.info.count)
        assertEquals(entryCount, backup.entries.size)
        assertEquals("1", backup.entries.first().tid)
        assertEquals(entryCount.toString(), backup.entries.last().tid)
    }

    private fun entry(tid: String, title: String, data: ByteArray, at: Long) =
        CollectionSnapshotCodec.Entry(tid, title, data, at)

    @Test
    fun roundTripsEntriesWithBinaryData() {
        val entries = listOf(
            entry("111", "标题A", byteArrayOf(0, 1, 2, -1, -128, 127), 1700000000000L),
            entry("222", "", ByteArray(0), 1700000001000L),
            entry("333", "含\"引号\"与\\反斜杠\\与换行\n", ByteArray(64 * 1024) { (it % 251).toByte() }, 1700000002000L),
        )
        val bytes = CollectionSnapshotCodec.encode(entries)
        assertTrue(bytes.size <= CollectionSnapshotCodec.MAX_BACKUP_BYTES)
        val decoded = CollectionSnapshotCodec.decode(bytes)
        assertEquals(3, decoded.size)
        assertEquals("111", decoded[0].tid)
        assertEquals("标题A", decoded[0].title)
        assertArrayEquals(byteArrayOf(0, 1, 2, -1, -128, 127), decoded[0].data)
        assertEquals(1700000000000L, decoded[0].cachedAt)
        assertEquals("222", decoded[1].tid)
        assertEquals(0, decoded[1].data.size)
        assertEquals("333", decoded[2].tid)
        assertEquals(64 * 1024, decoded[2].data.size)
        for (i in 0 until 64 * 1024) {
            assertEquals((i % 251).toByte(), decoded[2].data[i])
        }
    }

    @Test
    fun embedsBackupMetadata() {
        val bytes = CollectionSnapshotCodec.encode(
            listOf(entry("1", "t", byteArrayOf(1), 5L))
        )
        val info = CollectionSnapshotCodec.peekInfo(bytes)
        assertEquals(CollectionSnapshotCodec.MARKER, "TiebaTS_collection")
        assertEquals(1, CollectionSnapshotCodec.FORMAT_VERSION)
        assertTrue(info.exportTime.isNotEmpty())
        assertTrue(info.moduleVersion.isNotEmpty())
        assertEquals(1, info.count)
    }

    @Test
    fun preservesLegacyExportFieldsAndSnapshotCount() {
        val bytes = CollectionSnapshotCodec.encode(listOf(entry("1", "标题", byteArrayOf(1), 2L)))
        val root = JSONObject(bytes.toString(Charsets.UTF_8))
        assertEquals(CollectionSnapshotCodec.MARKER, root.getString("type"))
        assertEquals(CollectionSnapshotCodec.FORMAT_VERSION, root.getInt("version"))
        assertEquals(1, root.getInt("snapshot_count"))
        assertEquals(1, root.getJSONArray("snapshots").length())
    }

    @Test
    fun skipsEntryLevelCorruption() {
        // 构造含一条坏 base64 条目的备份: 手工拼 JSON(条目级坏数据跳过不中断)
        val good = CollectionSnapshotCodec.encode(
            listOf(entry("42", "好条目", byteArrayOf(9, 9), 7L))
        ).toString(Charsets.UTF_8)
        // 在 snapshots 数组尾部追加一条坏 base64 条目
        val injected = JSONObject(good)
        injected.getJSONArray("snapshots")
            .put(JSONObject().put("tid", "99").put("data", "!!!!"))
            .put(JSONObject().put("tid", "100"))
            .put(JSONObject().put("tid", "101").put("data", JSONObject.NULL))
        val bytes = injected.toString().toByteArray(Charsets.UTF_8)
        assertEquals(4, CollectionSnapshotCodec.peekInfo(bytes).count)
        val decoded = CollectionSnapshotCodec.decodeBackup(bytes)
        assertEquals(3, decoded.invalidCount)
        assertEquals(1, decoded.entries.size)
        assertEquals("42", decoded.entries[0].tid)
    }

    @Test
    fun rejectsBadMarkerAndVersionAndJson() {
        // 完全不是 JSON
        try {
            CollectionSnapshotCodec.decode("不是JSON".toByteArray())
            fail("非 JSON 输入应抛 IllegalArgumentException")
        } catch (ignored: IllegalArgumentException) {
        }
        // type 不符(设置备份文件误选场景)
        try {
            CollectionSnapshotCodec.decode(
                """{"type":"TiebaTS_settings","version":1,"snapshots":[]}""".toByteArray()
            )
            fail("type 不符应抛 IllegalArgumentException")
        } catch (ignored: IllegalArgumentException) {
        }
        // 版本不支持
        try {
            CollectionSnapshotCodec.decode(
                """{"type":"TiebaTS_collection","version":99,"snapshots":[]}""".toByteArray()
            )
            fail("版本不支持应抛 IllegalArgumentException")
        } catch (ignored: IllegalArgumentException) {
        }
        // 缺 snapshots
        try {
            CollectionSnapshotCodec.decode("""{"type":"TiebaTS_collection","version":1}""".toByteArray())
            fail("缺 snapshots 应抛 IllegalArgumentException")
        } catch (ignored: IllegalArgumentException) {
        }
    }

    @Test
    fun enforcesImportSizeLimitOnExportedBackups() {
        CollectionSnapshotCodec.validateBackupSize(CollectionSnapshotCodec.MAX_BACKUP_BYTES)
        try {
            CollectionSnapshotCodec.validateBackupSize(CollectionSnapshotCodec.MAX_BACKUP_BYTES + 1)
            fail("超过导入上限的备份必须在导出侧拒绝")
        } catch (ignored: IllegalArgumentException) {
        }
    }

    @Test
    fun validatesNonemptyPayloadsBeforeTheyCanReserveThreadIds() {
        val bytes = CollectionSnapshotCodec.encode(listOf(
            entry("40", "占位", byteArrayOf(), 1L),
            entry("41", "错帖", byteArrayOf(42), 2L),
            entry("42", "首屏", byteArrayOf(42), 3L),
            entry("43", "损坏", byteArrayOf(-1), 4L)
        ))
        val validated = mutableListOf<String>()
        val result = CollectionSnapshotCodec.decodeBackup(bytes) { tid, data ->
            validated.add(tid)
            data.single().toString() == tid
        }
        assertEquals(listOf("41", "42", "43"), validated)
        assertEquals(listOf("40", "42"), result.entries.map { it.tid })
        assertEquals(2, result.invalidCount)
        val checks = mutableListOf<String>()
        val streamed = CollectionSnapshotCodec.readBackup(bytes.inputStream()) { tid, data ->
            checks.add(tid)
            data.single().toString() == tid
        }
        assertEquals(validated, checks)
        assertEquals(result.entries.map { it.tid }, streamed.entries.map { it.tid })
        assertEquals(result.invalidCount, streamed.invalidCount)
    }

    @Test
    fun onlyAcceptsCanonicalPositiveLongIds() {
        val ids = listOf("+1", " 1", "-1", "001", "x", "9223372036854775808", "1", Long.MAX_VALUE.toString())
        val bytes = CollectionSnapshotCodec.encode(ids.map { entry(it, "", byteArrayOf(), 1L) })
        val decoded = CollectionSnapshotCodec.decodeBackup(bytes)
        assertEquals(ids.takeLast(2), decoded.entries.map { it.tid })
        assertEquals(6, decoded.invalidCount)
    }

    @Test
    fun filtersInvalidTids() {
        // tid 空/"0" 的条目直接丢弃(无主快照没有回放意义)
        val text = """
            {"type":"TiebaTS_collection","version":1,"snapshots":[
              {"tid":"","title":"空tid","cached_at":1,"data":""},
              {"tid":"0","title":"零tid","cached_at":2,"data":""},
              {"tid":"55","title":"有效","cached_at":3,"data":""}
            ]}
        """.trimIndent()
        val decoded = CollectionSnapshotCodec.decode(text.toByteArray(Charsets.UTF_8))
        assertEquals(1, decoded.size)
        assertEquals("55", decoded[0].tid)
    }

    @Test
    fun base64MatchesStandardAlphabet() {
        // 与 android.util.Base64.NO_WRAP 字节兼容: RFC 4648 向量
        assertEquals("", CollectionSnapshotCodec.encodeBase64(ByteArray(0)))
        assertEquals("AA==", CollectionSnapshotCodec.encodeBase64(byteArrayOf(0)))
        assertEquals("AAA=", CollectionSnapshotCodec.encodeBase64(byteArrayOf(0, 0)))
        assertEquals("AAAA", CollectionSnapshotCodec.encodeBase64(byteArrayOf(0, 0, 0)))
        // "Man" -> TWFu (经典向量)
        assertEquals("TWFu", CollectionSnapshotCodec.encodeBase64("Man".toByteArray(Charsets.US_ASCII)))
        // "Ma" -> TWE= / "M" -> TQ==
        assertEquals("TWE=", CollectionSnapshotCodec.encodeBase64("Ma".toByteArray(Charsets.US_ASCII)))
        assertEquals("TQ==", CollectionSnapshotCodec.encodeBase64("M".toByteArray(Charsets.US_ASCII)))
        // 解码往返
        assertArrayEquals(
            "Man".toByteArray(Charsets.US_ASCII),
            CollectionSnapshotCodec.decodeBase64("TWFu")
        )
        // 解码损坏输入
        try {
            CollectionSnapshotCodec.decodeBase64("!!not-base64!!")
            fail("非法 base64 应抛 IllegalArgumentException")
        } catch (ignored: IllegalArgumentException) {
        }
        try {
            CollectionSnapshotCodec.decodeBase64("abc")
            fail("长度非 4 倍数应抛 IllegalArgumentException")
        } catch (ignored: IllegalArgumentException) {
        }
        for (invalid in listOf("AA=A", "=AAA", "A===", "AB==", "AAB=")) {
            try {
                CollectionSnapshotCodec.decodeBase64(invalid)
                fail("非法填充应抛 IllegalArgumentException: $invalid")
            } catch (ignored: IllegalArgumentException) {
            }
        }
    }
}
