package gm.tieba.tabswitch.dao

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import gm.tieba.tabswitch.BuildConfig
import gm.tieba.tabswitch.util.Logger
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackReader
import java.io.Reader
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

// 帖子收藏快照库(CollectionSnapshot.db)。功能"帖子收藏快照"在用户收藏帖子成功后,
// 把随后宿主成功返回的 PbPage 首屏响应完整原始字节落库; 取消收藏时删除对应快照行
// (见 hooker/add/ThreadSnapshot.kt)。前一版"帖子浏览缓存"(ThreadSnapshot.db, 按浏览
// 自动落库+容量淘汰)整体弃用; 旧库数据升级时迁入新库, 不静默丢弃用户已有缓存。
//
// 与 AcRules 同款 framework SQLiteOpenHelper 手写范式: 单表少量操作, 不为它拖
// Room 整链。库文件独立于 Deobfs.db——快照体量大(单帖可达 MB 级), 与规则库
// 共库会让"清空规则"的破坏性重建误伤快照。
//
// 淘汰策略: 无——快照条数=收藏数, 收藏/取消收藏完全驱动增删, 永不自动删
// (用户主动筛选的数据不做静默清理)。
object ThreadSnapshotStore {
    private const val DB_NAME = "CollectionSnapshot.db"
    private const val DB_VERSION = 1

    // 上一代浏览缓存库文件名: 用于一次性数据迁移(migrateFromLegacy)
    private const val LEGACY_DB_NAME = "ThreadSnapshot.db"
    private const val BLOB_CHUNK_BYTES = 512 * 1024
    private const val SNAPSHOT_COLUMNS = "`tid`,`title`,length(`data`),`cached_at`"

    private lateinit var db: SQLiteDatabase

    private class OpenHelper(context: Context) : SQLiteOpenHelper(
        context.applicationContext, DB_NAME, null, DB_VERSION
    ) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `ThreadSnapshot` (" +
                    "`tid` TEXT PRIMARY KEY NOT NULL, " +
                    "`title` TEXT NOT NULL, " +
                    "`data` BLOB NOT NULL, " +
                    "`cached_at` INTEGER NOT NULL, " +
                    "`size` INTEGER NOT NULL)"
            )
            // cached_at 索引: 导出按 cached_at 升序(收藏顺序)输出
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_ThreadSnapshot_cached_at` " +
                    "ON `ThreadSnapshot`(`cached_at`)"
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // 破坏性重建: 快照是可重建缓存(再收藏一遍即重新落库), 升版本不做迁移
            db.execSQL("DROP TABLE IF EXISTS `ThreadSnapshot`")
            onCreate(db)
        }
    }

    @Synchronized
    fun init(context: Context) {
        // 幂等守卫: 与 AcRules.init 同口径, 初始化失败重试会重复 open 造泄漏
        if (::db.isInitialized) return
        try {
            db = OpenHelper(context).writableDatabase
        } catch (tr: Throwable) {
            // 库打不开(磁盘满等)只损失快照功能, 不拖垮模块初始化: 调用方按
            // isReady() 判定, 全部读写点走此守卫静默降级
            Logger.log("ThreadSnapshotStore 初始化失败: $tr")
        }
    }

    fun isReady(): Boolean = ::db.isInitialized

    // 一次性迁移上一代浏览缓存。两代表结构相同, 以 tid 合并并保留新库已有数据；
    // 只有事务成功提交后才删除旧库，失败时下次启动可重试。
    @Synchronized
    fun migrateFromLegacy(context: Context) {
        if (!isReady()) return
        try {
            val appContext = context.applicationContext
            val legacyPath = appContext.getDatabasePath(LEGACY_DB_NAME)
            if (!legacyPath.isFile) return
            val legacy = SQLiteDatabase.openDatabase(
                legacyPath.absolutePath, null, SQLiteDatabase.OPEN_READONLY
            )
            legacy.use { oldDb ->
                db.beginTransaction()
                try {
                    oldDb.rawQuery(
                        "SELECT $SNAPSHOT_COLUMNS FROM `ThreadSnapshot`", null
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            val row = readSnapshot(oldDb, cursor)
                            db.execSQL(
                                "INSERT OR IGNORE INTO `ThreadSnapshot`(`tid`,`title`,`data`,`cached_at`,`size`) " +
                                    "VALUES(?,?,?,?,?)",
                                arrayOf(row.tid, row.title, row.data, row.cachedAt, row.size)
                            )
                        }
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            if (!appContext.deleteDatabase(LEGACY_DB_NAME) && legacyPath.exists()) {
                throw IllegalStateException("旧快照库迁移完成但删除失败")
            }
            Logger.log("已迁移旧帖子浏览缓存库(ThreadSnapshot.db)")
        } catch (tr: Throwable) {
            Logger.log("旧帖子浏览缓存迁移失败，保留旧库供下次启动重试: $tr")
        }
    }

    // 快照行: data = 进帖首屏 PbPage 响应的完整原始字节(新栈为 PbListResIdl
    // 字节, 老宿主兼容腿为 PbPageResIdl 字节), 回放时原样喂回宿主 convert 管线。
    // 收藏登记时 data 可为空占位(帖子页尚未收到成功响应), 捕获链路成功后补全
    class Snapshot(
        val tid: String,
        val title: String,
        val data: ByteArray,
        val cachedAt: Long,
        val size: Int
    )

    private fun readSnapshot(source: SQLiteDatabase, cursor: android.database.Cursor): Snapshot {
        val tid = cursor.getString(0)
        val size = cursor.getInt(2)
        val data = if (size <= BLOB_CHUNK_BYTES) {
            if (size == 0) ByteArray(0) else readChunk(source, tid, 0, size)
        } else {
            ByteArray(size).also { bytes ->
                for (offset in 0 until size step BLOB_CHUNK_BYTES) {
                    val length = minOf(BLOB_CHUNK_BYTES, size - offset)
                    readChunk(source, tid, offset, length).copyInto(bytes, offset)
                }
            }
        }
        return Snapshot(tid, cursor.getString(1), data, cursor.getLong(3), size)
    }

    private fun readChunk(source: SQLiteDatabase, tid: String, offset: Int, length: Int): ByteArray =
        source.rawQuery(
            "SELECT substr(`data`, ?, ?) FROM `ThreadSnapshot` WHERE `tid`=?",
            arrayOf((offset + 1).toString(), length.toString(), tid)
        ).use { chunk ->
            check(chunk.moveToFirst()) { "快照读取中断" }
            chunk.getBlob(0).also { check(it.size == length) { "快照数据不完整" } }
        }

    @Synchronized
    fun dataSize(tid: String): Int? {
        if (!isReady() || tid.isEmpty()) return null
        return db.rawQuery(
            "SELECT length(`data`) FROM `ThreadSnapshot` WHERE `tid`=?", arrayOf(tid)
        ).use { if (it.moveToFirst()) it.getInt(0) else null }
    }

    // 收藏登记: data 允许为空(占位行, 等捕获链路补全); 已有非空快照的 tid 不覆盖
    // (收藏时可能已在库中——先收藏后取消再收藏等场景), 只刷新标题。
    // 不用 UPSERT(ON CONFLICT DO UPDATE 需 SQLite 3.24+, 老系统 WebView 之外的
    // framework SQLite 版本不齐), 在同一写事务内判定并写入，避免其他进程抢先补全后被覆盖
    @Synchronized
    fun put(tid: String, title: String, data: ByteArray): Boolean {
        if (!isReady() || tid.isEmpty()) return false
        try {
            db.beginTransactionNonExclusive()
            try {
                val existing = dataSize(tid)
                when {
                    existing == null -> db.execSQL(
                        "INSERT INTO `ThreadSnapshot`(`tid`,`title`,`data`,`cached_at`,`size`) VALUES(?,?,?,?,?)",
                        arrayOf(tid, title, data, System.currentTimeMillis(), data.size)
                    )
                    existing == 0 && data.isNotEmpty() -> db.execSQL(
                        "UPDATE `ThreadSnapshot` SET `title`=?,`data`=?,`cached_at`=?,`size`=? WHERE `tid`=?",
                        arrayOf(title, data, System.currentTimeMillis(), data.size, tid)
                    )
                    else -> db.execSQL(
                        "UPDATE `ThreadSnapshot` SET `title`=? WHERE `tid`=?",
                        arrayOf(title, tid)
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            return true
        } catch (tr: Throwable) {
            // 快照写入失败静默: 主流程(浏览)不能被旁路功能拖垮
            Logger.log("快照写入失败 tid=$tid: $tr")
            return false
        }
    }

    private inline fun <T> readConsistently(read: () -> T): T {
        if (Build.VERSION.SDK_INT >= 35) db.beginTransactionReadOnly()
        else db.beginTransactionNonExclusive()
        try {
            val result = read()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun get(tid: String): Snapshot? {
        if (!isReady() || tid.isEmpty()) return null
        return try {
            readConsistently {
                db.rawQuery(
                    "SELECT $SNAPSHOT_COLUMNS FROM `ThreadSnapshot` WHERE `tid`=?",
                    arrayOf(tid)
                ).use { cursor ->
                    if (cursor.moveToFirst()) readSnapshot(db, cursor) else null
                }
            }
        } catch (tr: Throwable) {
            Logger.log("快照读取失败 tid=$tid: $tr")
            null
        }
    }

    // 取消收藏时删除对应快照行: 收藏/取消收藏成对驱动, 与收藏状态严格一致
    @Synchronized
    fun delete(tid: String): Boolean {
        if (!isReady() || tid.isEmpty()) return false
        return try {
            db.delete("ThreadSnapshot", "`tid`=?", arrayOf(tid)) > 0
        } catch (tr: Throwable) {
            Logger.log("快照删除失败 tid=$tid: $tr")
            false
        }
    }

    // ---------- 导出/恢复(合并语义) ----------

    // 导出全部快照为备份 JSON 字节(按 cached_at 升序=收藏顺序)。
    // 编解码与校验逻辑在 CollectionSnapshotCodec(纯函数, JVM 单测覆盖),
    // 本方法只做 DB 读 + 委托编码
    @Synchronized
    fun exportAll(output: OutputStream): Int {
        if (!isReady()) throw IllegalStateException("快照库未就绪")
        return readConsistently { exportRows(output) }
    }

    private fun exportRows(output: OutputStream): Int {
        val rowCount = db.rawQuery(
            "SELECT COUNT(*), SUM(((length(`data`)+2)/3)*4) FROM `ThreadSnapshot`", null
        ).use {
            check(it.moveToFirst()) { "无法读取快照库行数" }
            CollectionSnapshotCodec.validateBackupSize(it.getLong(1))
            it.getInt(0)
        }
        return db.rawQuery(
            "SELECT $SNAPSHOT_COLUMNS FROM `ThreadSnapshot` ORDER BY `cached_at` ASC", null
        ).use { cursor ->
            val rows = sequence {
                while (cursor.moveToNext()) {
                    val row = readSnapshot(db, cursor)
                    yield(CollectionSnapshotCodec.Entry(row.tid, row.title, row.data, row.cachedAt))
                }
            }
            CollectionSnapshotCodec.writeBackup(output, rows, rowCount)
        }
    }

    // 合并导入: 文件里的快照逐条并入当前库, 已存在 tid(含占位行)跳过不覆盖。
    // 返回 (导入条数, 跳过条数); 解析/校验失败抛 IllegalArgumentException(中文消息)
    class ImportResult(val merged: Int, val skipped: Int, val failed: Int)

    fun importMerge(backup: CollectionSnapshotCodec.DecodedBackup): ImportResult {
        return mergeValidated(backup)
    }

    @Synchronized
    private fun mergeValidated(decoded: CollectionSnapshotCodec.DecodedBackup): ImportResult {
        var merged = 0
        var skipped = 0
        var failed = decoded.invalidCount
        check(isReady()) { "快照库未就绪" }
        db.compileStatement(
            "INSERT OR IGNORE INTO `ThreadSnapshot`(`tid`,`title`,`data`,`cached_at`,`size`) VALUES(?,?,?,?,?)"
        ).use { insert ->
            for (entry in decoded.entries) {
                try {
                    insert.bindString(1, entry.tid)
                    insert.bindString(2, entry.title)
                    insert.bindBlob(3, entry.data)
                    insert.bindLong(4, entry.cachedAt)
                    insert.bindLong(5, entry.data.size.toLong())
                    if (insert.executeInsert() == -1L) skipped++ else merged++
                } catch (failure: android.database.SQLException) {
                    failed++
                    if (failed == decoded.invalidCount + 1) Logger.log("快照导入失败: $failure")
                }
            }
        }
        return ImportResult(merged, skipped, failed)
    }

    // 当前快照条数(导出预览用)
    @Synchronized
    fun count(): Int {
        check(isReady()) { "快照库未就绪" }
        return db.rawQuery("SELECT COUNT(*) FROM `ThreadSnapshot`", null).use {
            check(it.moveToFirst()) { "无法读取快照库行数" }
            it.getInt(0)
        }
    }
}

// 收藏快照备份的编解码与校验(纯函数, 无 Android 依赖可 JVM 单测)。
// 文档格式: {"type":"TiebaTS_collection","version":1,"module_version":"...",
// "export_time":"yyyyMMdd_HHmm","snapshot_count":N,
// "snapshots":[{"tid","title","cached_at","data"(base64 家族标准编码)}]}
// 与 SettingsBackup 同款防御式解析: 顶层字段缺失/marker 不符/版本不支持/超限
// 抛 IllegalArgumentException(中文消息面向用户), 条目级坏数据跳过不中断。
object CollectionSnapshotCodec {
    const val MARKER = "TiebaTS_collection"
    const val FORMAT_VERSION = 1
    internal const val MAX_JSON_STRING_CHARS = 8 * 1024 * 1024
    private val ENTRY_FIELDS = setOf("tid", "title", "cached_at", "data")

    // 收藏快照单帖百 KB 级, 备份文件上限放宽到 64MB(千帖上限语义下的充裕冗余)
    const val MAX_BACKUP_BYTES = 64L * 1024 * 1024

    internal fun validateBackupSize(size: Long) {
        if (size > MAX_BACKUP_BYTES) {
            throw IllegalArgumentException("快照备份超过 64MB 上限，请减少收藏快照后重试")
        }
    }

    // 无 Android 依赖的 base64 仅编解码实现(JVM 单测可跑):
    // 与 android.util.Base64.NO_WRAP|DEFAULT 字节兼容(标准字母表, 无换行)
    fun encodeBase64(data: ByteArray): String = Base64.getEncoder().encodeToString(data)

    fun decodeBase64(text: String): ByteArray {
        if (text.isEmpty()) return ByteArray(0)
        if (text.length % 4 != 0) {
            throw IllegalArgumentException("备份数据格式损坏(base64 长度非法)")
        }
        val rev = IntArray(128) { -1 }
        val table = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        for (i in table.indices) rev[table[i].code] = i
        // 容忍 '=' 填充, 计算有效字节数
        var pad = 0
        while (pad < text.length && text[text.length - 1 - pad] == '=') pad++
        if (pad > 2) throw IllegalArgumentException("备份数据格式损坏(base64 填充非法)")
        val dataLength = text.length - pad
        if (text.indexOf('=').let { it >= 0 && it < dataLength } ||
            (pad == 2 && dataLength % 4 != 2) ||
            (pad == 1 && dataLength % 4 != 3)
        ) {
            throw IllegalArgumentException("备份数据格式损坏(base64 填充位置非法)")
        }
        if (pad > 0) {
            val lastDataChar = text[dataLength - 1]
            val lastValue = if (lastDataChar.code < 128) rev[lastDataChar.code] else -1
            if (lastValue < 0 ||
                (pad == 2 && lastValue and 0x0F != 0) ||
                (pad == 1 && lastValue and 0x03 != 0)
            ) {
                throw IllegalArgumentException("备份数据格式损坏(base64 尾位非法)")
            }
        }
        val out = ByteArray(text.length / 4 * 3 - pad)
        var o = 0
        var i = 0
        while (i < text.length) {
            var n = 0
            for (k in 0 until 4) {
                val c = text[i + k]
                val v = if (c == '=') 0 else {
                    if (c.code >= 128 || rev[c.code] < 0) {
                        throw IllegalArgumentException("备份数据格式损坏(base64 字符非法)")
                    }
                    rev[c.code]
                }
                n = n shl 6 or v
            }
            val b0 = (n shr 16) and 0xFF
            val b1 = (n shr 8) and 0xFF
            val b2 = n and 0xFF
            if (o < out.size) out[o++] = b0.toByte()
            if (o < out.size) out[o++] = b1.toByte()
            if (o < out.size) out[o++] = b2.toByte()
            i += 4
        }
        return out
    }

    class Entry(val tid: String, val title: String, val data: ByteArray, val cachedAt: Long)

    // 备份元信息(恢复确认弹窗展示用, 不动库)
    class BackupInfo(val exportTime: String, val moduleVersion: String, val count: Int)

    fun peekInfo(bytes: ByteArray): BackupInfo = readBackup(bytes.inputStream()).info

    fun encode(entries: List<Entry>): ByteArray {
        val output = ByteArrayOutputStream()
        writeBackup(output, entries.asSequence(), entries.size)
        return output.toByteArray()
    }

    internal fun writeBackup(output: OutputStream, entries: Sequence<Entry>, rowCount: Int): Int {
        val bounded = object : OutputStream() {
            private var total = 0L
            override fun write(value: Int) {
                validateBackupSize(++total)
                output.write(value)
            }
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                total += length
                validateBackupSize(total)
                output.write(bytes, offset, length)
            }
        }
        var count = 0
        val exportedAt = SimpleDateFormat("yyyyMMdd_HHmm", Locale.CHINA).format(Date())
        val encoder = Base64.getEncoder()
        bounded.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.write("""{"type":"$MARKER","version":$FORMAT_VERSION,""")
            writer.write(""""module_version":${JSONObject.quote(BuildConfig.VERSION_NAME)},"export_time":"$exportedAt","snapshots":[""")
            for (entry in entries) {
                validateBackupSize((entry.data.size.toLong() + 2) / 3 * 4)
                if (count > 0) writer.write(",")
                writer.write("""{"tid":${JSONObject.quote(entry.tid)},"title":${JSONObject.quote(entry.title)},""")
                writer.write("\"cached_at\":${entry.cachedAt},\"data\":\"")
                if (entry.data.isNotEmpty()) {
                    writer.flush()
                    encoder.wrap(bounded).use { encoded ->
                        val chunkSize = 48 * 1024
                        for (offset in entry.data.indices step chunkSize) {
                            encoded.write(entry.data, offset, minOf(chunkSize, entry.data.size - offset))
                        }
                    }
                }
                writer.write("\"}")
                count++
            }
            check(count == rowCount) { "快照备份行数在导出时发生变化" }
            writer.write("""],"snapshot_count":$count}""")
        }
        return count
    }

    class DecodedBackup(val info: BackupInfo, val entries: List<Entry>) {
        val invalidCount: Int get() = info.count - entries.size
    }

    fun decode(bytes: ByteArray): List<Entry> = decodeBackup(bytes).entries

    fun decodeBackup(bytes: ByteArray, validate: (String, ByteArray) -> Boolean = { _, _ -> true }): DecodedBackup {
        validateBackupSize(bytes.size.toLong())
        return readBackup(bytes.inputStream(), validate)
    }

    fun readBackup(input: InputStream, validate: (String, ByteArray) -> Boolean = { _, _ -> true }): DecodedBackup {
        val bounded = object : FilterInputStream(input) {
            private var total = 0L
            override fun read(): Int = super.read().also { if (it >= 0) validateBackupSize(++total) }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                val count = super.read(bytes, offset, length)
                if (count > 0) {
                    total += count
                    validateBackupSize(total)
                }
                return count
            }
        }
        return try {
            parseDocument(
                BackupJsonReader(java.io.InputStreamReader(bounded, Charsets.UTF_8.newDecoder())),
                validate
            )
        } catch (failure: java.io.IOException) {
            throw IllegalArgumentException("读取快照备份失败，请检查文件是否完整", failure)
        } catch (failure: IllegalStateException) {
            throw IllegalArgumentException("文件不是有效的快照备份", failure)
        }
    }

    private fun parseDocument(reader: BackupJsonReader, validate: (String, ByteArray) -> Boolean): DecodedBackup {
        val entries = ArrayList<Entry>()
        var count = 0
        var exported = ""
        var moduleVersion = ""
        var typeSeen = false
        var versionSeen = false
        var snapshotsSeen = false
        var moduleVersionSeen = false
        var exportTimeSeen = false
        reader.beginObject()
        while (reader.hasNext()) {
            val name = reader.nextName()
            when (name) {
                "type" -> {
                    require(!typeSeen && reader.readString() == MARKER) { "文件不是快照备份" }
                    typeSeen = true
                }
                "version" -> {
                    require(!versionSeen && reader.readNumber().toIntOrNull() == FORMAT_VERSION) {
                        "备份格式版本不受支持"
                    }
                    versionSeen = true
                }
                "module_version" -> {
                    require(!moduleVersionSeen) { "备份元数据重复" }
                    moduleVersionSeen = true
                    moduleVersion = reader.readStringOrNull().orEmpty()
                }
                "export_time" -> {
                    require(!exportTimeSeen) { "备份元数据重复" }
                    exportTimeSeen = true
                    exported = reader.readStringOrNull().orEmpty()
                }
                "snapshots" -> {
                    require(!snapshotsSeen) { "快照数据重复" }
                    snapshotsSeen = true
                    reader.beginArray()
                    while (reader.hasNext()) {
                        count++
                        readEntry(reader)?.let { entry ->
                            if (entry.data.isEmpty() || validate(entry.tid, entry.data)) entries.add(entry)
                        }
                    }
                    reader.endArray()
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        require(typeSeen && versionSeen && snapshotsSeen && reader.isAtEnd()) { "快照备份格式不完整或包含多余数据" }
        return DecodedBackup(BackupInfo(exported, moduleVersion, count), entries)
    }

    private fun readEntry(reader: BackupJsonReader): Entry? {
        if (!reader.beginObjectOrSkip()) {
            return null
        }
        var tid: String? = null
        var title = ""
        var cachedAt = 0L
        var data: ByteArray? = null
        var dataValid = true
        val seenFields = HashSet<String>()
        while (reader.hasNext()) {
            val name = reader.nextName()
            if (name in ENTRY_FIELDS && !seenFields.add(name)) {
                throw IOException("快照条目字段重复")
            }
            when (name) {
                "tid" -> tid = reader.readStringOrNull()
                "title" -> title = reader.readStringOrNull().orEmpty()
                "cached_at" -> cachedAt = reader.readLongOrString()?.toLongOrNull() ?: 0L
                "data" -> {
                    val decoded = reader.readBase64()
                    data = decoded.first
                    dataValid = decoded.second
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        val id = tid?.toLongOrNull() ?: return null
        if (id <= 0 || id.toString() != tid) return null
        if (!dataValid) return null
        return Entry(tid, title, data ?: return null, cachedAt)
    }

    internal class BackupJsonReader(reader: Reader) {
        private val input = PushbackReader(reader, 1)
        private var arrayHasValue = false
        private var objectHasValue = false
        private var nestingDepth = 0

        fun beginObject() { expect('{'); objectHasValue = false }
        fun endObject() { whitespace(); expect('}'); objectHasValue = true }
        fun beginArray() { expect('['); arrayHasValue = false }
        fun endArray() { whitespace(); expect(']'); arrayHasValue = true }
        fun isAtEnd(): Boolean { whitespace(); return input.read() == -1 }

        fun hasNext(): Boolean {
            whitespace()
            val next = input.read()
            if (next == '}'.code || next == ']'.code) {
                input.unread(next)
                return false
            }
            input.unread(next)
            return next != -1
        }

        fun nextName(): String {
            separator(if (objectHasValue) ',' else null)
            val name = readString(MAX_JSON_STRING_CHARS)
            whitespace()
            expect(':')
            objectHasValue = true
            return name
        }

        fun beginObjectOrSkip(): Boolean {
            separator(if (arrayHasValue) ',' else null)
            arrayHasValue = true
            whitespace()
            val first = input.read()
            if (first == '{'.code) {
                objectHasValue = false
                return true
            }
            skipValueAfterFirst(first)
            return false
        }

        fun readStringOrNull(): String? {
            whitespace()
            val first = input.read()
            if (first != '"'.code) {
                skipValueAfterFirst(first)
                return null
            }
            return readStringBody(MAX_JSON_STRING_CHARS)
        }

        fun readString(): String {
            whitespace()
            expect('"')
            return readStringBody(MAX_JSON_STRING_CHARS)
        }

        fun readNumber(): String {
            whitespace()
            val value = readPrimitiveToken(input.read())
            if (!JSON_NUMBER.matches(value)) throw IOException("Invalid JSON number")
            return value
        }

        fun readLongOrString(): String? {
            whitespace()
            val first = input.read()
            if (first == '"'.code) return readStringBody(MAX_JSON_STRING_CHARS)
            if (first >= 0) input.unread(first)
            return readNumber()
        }

        fun readBase64(): Pair<ByteArray?, Boolean> {
            whitespace()
            val first = input.read()
            if (first != '"'.code) {
                skipValueAfterFirst(first)
                return null to false
            }
            val output = ByteArrayOutputStream()
            val quartet = IntArray(4)
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
            val lookup = IntArray(128) { -1 }.also { table -> alphabet.forEachIndexed { index, char -> table[char.code] = index } }
            var used = 0
            var padded = false
            var valid = true
            while (true) {
                val char = readStringChar() ?: break
                val value = if (char == '=') -2 else if (char.code < lookup.size) lookup[char.code] else -1
                if (value < 0 && value != -2 || padded) {
                    valid = false
                    continue
                }
                quartet[used++] = value
                if (used == 4) {
                    if (quartet[0] < 0 || quartet[1] < 0 ||
                        quartet[2] == -2 && quartet[3] != -2 ||
                        quartet[2] == -2 && quartet[1] and 0x0F != 0 ||
                        quartet[3] == -2 && quartet[2] >= 0 && quartet[2] and 0x03 != 0
                    ) valid = false
                    if (quartet[0] >= 0 && quartet[1] >= 0) {
                        val combined = quartet[0] shl 18 or (quartet[1] shl 12) or
                            ((quartet[2].coerceAtLeast(0)) shl 6) or quartet[3].coerceAtLeast(0)
                        output.write(combined ushr 16)
                        if (quartet[2] != -2) output.write(combined ushr 8)
                        if (quartet[3] != -2 && quartet[2] != -2) output.write(combined)
                    }
                    padded = quartet[2] == -2 || quartet[3] == -2
                    used = 0
                }
            }
            if (used != 0) valid = false
            return (if (valid) output.toByteArray() else null) to valid
        }

        fun skipValue(checkUniqueNames: Boolean = false) {
            whitespace()
            skipValueAfterFirst(input.read(), checkUniqueNames)
        }

        private fun skipValueAfterFirst(first: Int, checkUniqueNames: Boolean = false) {
            when (first) {
                '"'.code -> {
                    var length = 0
                    while (readStringChar() != null) {
                        if (++length > MAX_JSON_STRING_CHARS) throw IOException("JSON string exceeds its memory limit")
                    }
                }
                '{'.code -> withNestedContainer {
                    var seen = false
                    val names = if (checkUniqueNames) HashSet<String>() else null
                    while (true) {
                        whitespace()
                        val next = input.read()
                        if (next == '}'.code) break
                        if (next >= 0) input.unread(next)
                        separator(if (seen) ',' else null)
                        val name = readString(MAX_JSON_STRING_CHARS)
                        if (names?.add(name) == false) throw IOException("Duplicate JSON name")
                        whitespace(); expect(':'); skipValue(checkUniqueNames); seen = true
                    }
                }
                '['.code -> withNestedContainer {
                    var seen = false
                    while (true) {
                        whitespace()
                        val next = input.read()
                        if (next == ']'.code) break
                        if (next >= 0) input.unread(next)
                        separator(if (seen) ',' else null); skipValue(checkUniqueNames); seen = true
                    }
                }
                -1 -> throw IOException("Unexpected end of JSON")
                else -> {
                    val value = readPrimitiveToken(first)
                    if (value != "true" && value != "false" && value != "null" &&
                        !JSON_NUMBER.matches(value)
                    ) throw IOException("Invalid JSON value")
                }
            }
        }

        private fun withNestedContainer(block: () -> Unit) {
            if (nestingDepth >= MAX_JSON_NESTING_DEPTH) throw IOException("JSON nesting is too deep")
            nestingDepth++
            try {
                block()
            } finally {
                nestingDepth--
            }
        }

        private fun readPrimitiveToken(first: Int): String {
            if (first < 0 || first.toChar() in ",]} \t\n\r") throw IOException("Missing JSON value")
            val value = StringBuilder().append(first.toChar())
            while (true) {
                val char = input.read()
                if (char < 0 || char.toChar() in ",]} \t\n\r") {
                    if (char >= 0) input.unread(char)
                    break
                }
                if (value.length >= 64) throw IOException("JSON primitive is too long")
                value.append(char.toChar())
            }
            return value.toString()
        }

        private fun readString(max: Int): String {
            whitespace()
            expect('"')
            return readStringBody(max)
        }

        private fun readStringBody(max: Int): String {
            val result = StringBuilder()
            while (true) {
                val char = readStringChar() ?: return result.toString()
                if (result.length >= max) throw IOException("JSON string exceeds its memory limit")
                result.append(char)
            }
        }

        private fun readStringChar(): Char? {
            val char = input.read()
            if (char < 0) throw IOException("Unterminated JSON string")
            if (char == '"'.code) return null
            if (char < 0x20) throw IOException("Control character in JSON string")
            if (char != '\\'.code) return char.toChar()
            return when (val escaped = input.read()) {
                '"'.code, '\\'.code, '/'.code -> escaped.toChar()
                'b'.code -> '\b'
                'f'.code -> '\u000C'
                'n'.code -> '\n'
                'r'.code -> '\r'
                't'.code -> '\t'
                'u'.code -> {
                    var code = 0
                    repeat(4) {
                        val digit = input.read()
                        if (digit !in 0..127) throw IOException("Bad Unicode escape")
                        code = code * 16 + (digit.toChar().digitToIntOrNull(16) ?: throw IOException("Bad Unicode escape"))
                    }
                    code.toChar()
                }
                else -> throw IOException("Bad JSON escape")
            }
        }

        private fun separator(expected: Char?) {
            whitespace()
            if (expected != null) {
                expect(expected)
                whitespace()
                val next = input.read()
                if (next == '}'.code || next == ']'.code) throw IOException("Trailing JSON comma")
                if (next >= 0) input.unread(next)
            }
        }

        private fun whitespace() {
            while (true) {
                val char = input.read()
                if (char < 0 || char.toChar() !in " \t\n\r") {
                    if (char >= 0) input.unread(char)
                    return
                }
            }
        }

        private fun expect(expected: Char) { whitespace(); if (input.read() != expected.code) throw IOException("Unexpected JSON token") }

        private companion object {
            const val MAX_JSON_NESTING_DEPTH = 128
            val JSON_NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
        }
    }
}
