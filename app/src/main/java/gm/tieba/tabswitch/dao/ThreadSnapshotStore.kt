package gm.tieba.tabswitch.dao

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import gm.tieba.tabswitch.util.Logger

// 帖子浏览缓存库(ThreadSnapshot.db)。功能"帖子浏览缓存"把进帖时宿主成功返回的 PbPage
// 响应完整原始字节落库(22.14 新栈 = PbListResIdl 字节; 老宿主兼容腿 =
// PbPageResIdl 字节, 以进帖首屏响应为准), 帖子被删/失效后用缓存字节回放
// (重走宿主自己的解析转换管线, 见 hooker/add/ThreadSnapshot.kt)。
//
// 与 AcRules 同款 framework SQLiteOpenHelper 手写范式: 单表少量操作, 不为它拖
// Room 整链。库文件独立于 Deobfs.db——快照体量大(单帖可达 MB 级), 与规则库
// 共库会让"清空规则"的破坏性重建误伤快照。
//
// 淘汰策略: 按 cached_at 升序(即插入序)逐出最旧——快照是"首屏定格"语义,
// 同帖不会重复写入(captureFull 的 contains 短路), cached_at 顺序就是
// 首次浏览顺序, 最旧的帖子最可能不再需要。
object ThreadSnapshotStore {
    private const val DB_NAME = "ThreadSnapshot.db"
    private const val DB_VERSION = 1

    // 进程内已落库 tid 的有界短路集(2026-12-07): contains 在每个 Pb 响应上触发
    // (含正常翻页), 单帖浏览翻 N 页即 N 次 DB 点查。put 成功后登记、clearAll 清空,
    // 首道短路让"已落库"路径零 DB 访问; miss 仍走 DB(进程重启后集为空, 语义与
    // 原实现一致)。LinkedHashMap accessOrder=true 淘汰最久未用, 上限 SEEN_TID_MAX
    // 固定 4096 有界(与 capacity 无关: 短路集只做"已落库"加速, 被淘汰出库的 tid
    // 留在集内不影响 contains 正确性——库被 evictOverflow 删行后该 tid 的 contains
    // 仍会误报 true, 与"快照永不覆盖首屏"的语义一致: 旧 tid 不会再触发 put)。
    // 全部访问在 @Synchronized put/get/clearAll 内或 contains 自身的
    // synchronized 块中, 无并发容器需求
    private const val SEEN_TID_MAX = 4096
    private val sSeenTids = object : LinkedHashMap<String, Unit>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>): Boolean =
            size > SEEN_TID_MAX
    }

    // 快照条数硬上限(用户设置的最大值, 功能开启时由设置界面写入): 淘汰在写入
    // 路径内做, 超限时按 cached_at 升序逐出最旧的直到回到上限内
    @Volatile
    var capacity: Int = 100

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
            // cached_at 索引: evictOverflow 的"最旧条目"查询按 cached_at 排序,
            // 无索引时 capacity=1000 下每次进帖写入都付一次 O(n log n) 全表排序
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_ThreadSnapshot_cached_at` " +
                    "ON `ThreadSnapshot`(`cached_at`)"
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // 破坏性重建: 快照是可重建缓存(再浏览一遍即重新落库), 升版本不做迁移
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

    // 快照行: data = 进帖首屏 PbPage 响应的完整原始字节(新栈为 PbListResIdl
    // 字节, 老宿主兼容腿为 PbPageResIdl 字节), 回放时原样喂回宿主 convert 管线
    class Snapshot(
        val tid: String,
        val title: String,
        val data: ByteArray,
        val cachedAt: Long,
        val size: Int
    )

    @Synchronized
    fun put(tid: String, title: String, data: ByteArray) {
        if (!isReady() || tid.isEmpty() || data.isEmpty()) return
        try {
            val now = System.currentTimeMillis()
            db.execSQL(
                "INSERT OR REPLACE INTO `ThreadSnapshot`(`tid`,`title`,`data`,`cached_at`,`size`) VALUES(?,?,?,?,?)",
                arrayOf(tid, title, data, now, data.size)
            )
            sSeenTids[tid] = Unit
            evictOverflow()
        } catch (tr: Throwable) {
            // 快照写入失败静默: 主流程(浏览)不能被旁路功能拖垮
            Logger.log("缓存写入失败 tid=$tid: $tr")
        }
    }

    @Synchronized
    fun get(tid: String): Snapshot? {
        if (!isReady() || tid.isEmpty()) return null
        return try {
            db.rawQuery(
                "SELECT `tid`,`title`,`data`,`cached_at`,`size` FROM `ThreadSnapshot` WHERE `tid`=?",
                arrayOf(tid)
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    Snapshot(
                        cursor.getString(0),
                        cursor.getString(1),
                        cursor.getBlob(2),
                        cursor.getLong(3),
                        cursor.getInt(4)
                    )
                } else null
            }
        } catch (tr: Throwable) {
            Logger.log("缓存读取失败 tid=$tid: $tr")
            null
        }
    }

    // 帖子是否存在(回放判定走轻查询, 避免无谓读出整块 BLOB)。
    // 进程内短路集首查(命中零 DB 访问), miss 才落 DB; contains 的语义 =
    // "库里有该 tid", 短路集只是库内超集的缓存, 不改变判定结果
    @Synchronized
    fun contains(tid: String): Boolean {
        if (!isReady() || tid.isEmpty()) return false
        if (sSeenTids.containsKey(tid)) return true
        return try {
            val found = db.rawQuery(
                "SELECT 1 FROM `ThreadSnapshot` WHERE `tid`=? LIMIT 1", arrayOf(tid)
            ).use { it.moveToFirst() }
            if (found) sSeenTids[tid] = Unit
            found
        } catch (ignored: Throwable) {
            false
        }
    }

    // 超限逐出: 按 cached_at 升序删除最旧直到条数回到 capacity 内。
    // 单条 DELETE 自带原子性, 无需显式事务。
    // cached_at 单调递增(System.currentTimeMillis 同拍写入), 第 capacity 新的
    // cached_at 即分界点——按阈值比较替代"全表排序 + OFFSET 子查询"(2026-12-07,
    // 配合 cached_at 索引: 阈值走索引点查, 旧写法每次写入全表 O(n log n))
    private fun evictOverflow() {
        if (capacity <= 0) capacity = 100
        try {
            db.execSQL(
                "DELETE FROM `ThreadSnapshot` WHERE `cached_at` < " +
                    "(SELECT `cached_at` FROM `ThreadSnapshot` " +
                    "ORDER BY `cached_at` DESC LIMIT 1 OFFSET ?)",
                arrayOf(capacity - 1)
            )
        } catch (tr: Throwable) {
            Logger.log("缓存超限清理失败: $tr")
        }
    }

    // 清空全部缓存(功能关闭时调用——"关闭即清缓存"语义, 不留磁盘残留)
    @Synchronized
    fun clearAll() {
        if (!isReady()) return
        try {
            db.execSQL("DELETE FROM `ThreadSnapshot`")
            sSeenTids.clear()
        } catch (tr: Throwable) {
            Logger.log("缓存清空失败: $tr")
        }
    }
}
