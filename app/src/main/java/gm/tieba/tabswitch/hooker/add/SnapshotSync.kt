package gm.tieba.tabswitch.hooker.add

import android.os.SystemClock
import gm.tieba.tabswitch.XposedContext.Companion.findClass
import gm.tieba.tabswitch.XposedContext.Companion.hookAfterMethod
import gm.tieba.tabswitch.bridge.XposedHelpers
import gm.tieba.tabswitch.dao.Preferences.getBoolean
import gm.tieba.tabswitch.dao.ThreadSnapshotStore
import gm.tieba.tabswitch.hookSafely
import gm.tieba.tabswitch.hooker.MAIN_TAB_ACTIVITY
import gm.tieba.tabswitch.util.Logger
import org.json.JSONObject
import kotlin.concurrent.thread

private const val PAGE_SIZE = 20

// threadstore 没有总数。与宿主一致按 offset 分页，发现缺失项时要求两次完整结果一致。
// 缺失时必须读到明确的空数组，不能把不足 20 条当成结束。已删除的帖子也计入收藏。
internal fun confirmedBookmarks(
    owned: Set<String>,
    candidates: Set<String> = owned,
    fetch: (Int) -> JSONObject?
): Set<String>? {
    fun scan(): Set<String>? {
        val ids = mutableSetOf<String>()
        // 单轮请求设上限，达到上限的列表按不完整处理。
        repeat(100) {
            val page = fetch(ids.size) ?: return null
            if (page.optJSONObject("error")?.optString("errno") != "0" ||
                page.optString("error_code") != "0") return null
            val rows = page.optJSONArray("store_thread") ?: return null
            if (rows.length() > PAGE_SIZE) return null
            if (rows.length() == 0) return ids
            for (i in 0 until rows.length()) {
                val id = rows.optJSONObject(i)?.optString("thread_id") ?: return null
                val number = id.toLongOrNull() ?: return null
                if (number <= 0 || number.toString() != id || !ids.add(id)) return null
            }
            if (ids.containsAll(candidates)) return ids
            if (rows.length() < PAGE_SIZE && ids.containsAll(owned)) return ids
        }
        return null
    }
    val first = scan() ?: return null
    if (!first.containsAll(owned) && scan() != first) return null
    return first
}

internal object SnapshotSync {
    private const val COLLECTION = "com.baidu.tieba.myCollection.CollectTabActivity"
    private var running = false
    private const val HOME_INTERVAL_MS = 60_000L
    private const val COLLECTION_INTERVAL_MS = 2_000L
    private var lastSync = -HOME_INTERVAL_MS

    fun hook() {
        // 三版两个 Activity 都覆写了 onResume，收藏页退出后也核对管理页取消结果。
        hookSafely("collect_snapshot", "sync-home") {
            hookAfterMethod(MAIN_TAB_ACTIVITY, "onResume") { schedule(HOME_INTERVAL_MS) }
        }
        hookSafely("collect_snapshot", "sync-collection") {
            hookAfterMethod(COLLECTION, "onResume") { schedule(COLLECTION_INTERVAL_MS) }
        }
        hookSafely("collect_snapshot", "sync-exit") {
            hookAfterMethod(COLLECTION, "onDestroy") { schedule(COLLECTION_INTERVAL_MS) }
        }
    }

    @Synchronized
    private fun schedule(interval: Long) {
        val now = SystemClock.elapsedRealtime()
        if (running || now - lastSync < interval || !getBoolean("collect_snapshot")) return
        thread(name = "TiebaTS-SnapshotSync", isDaemon = true) {
            try {
                val account = currentAccount() ?: return@thread
                val candidates = ThreadSnapshotStore.syncCandidates(account)
                if (candidates.isEmpty()) return@thread
                val owned = candidates.filterValues { it > 0 }.keys
                val remote = confirmedBookmarks(owned, candidates.keys) { offset ->
                    if (active(account)) fetch(account, offset) else null
                } ?: return@thread
                if (!active(account)) return@thread
                val deleted = ThreadSnapshotStore.reconcile(account, candidates, remote)
                Logger.log("快照同步完成 已读取=${remote.size} 已关联=${owned.size} 删除=$deleted")
            } catch (t: Throwable) {
                Logger.log("快照同步跳过: ${t.javaClass.simpleName}")
            } finally {
                synchronized(this) { running = false }
            }
        }
        running = true
        lastSync = now
    }

    private fun active(account: String) = getBoolean("collect_snapshot") && currentAccount() == account

    fun currentAccount(): String? = runCatching {
        val app = findClass("com.baidu.tbadk.core.TbadkCoreApplication")
        if (XposedHelpers.callStaticMethod(app, "isLogin") != true) return null
        val id = XposedHelpers.callStaticMethod(app, "getCurrentAccount") as? String
        id?.takeIf { (it.toLongOrNull() ?: 0) > 0 }
    }.getOrNull()

    // 23.0.1.0 / 22.15.5.0 / 22.15.1.1 的收藏页均用 NetWork 读取 threadstore，
    // 传当前账号、从 0 开始的 offset 和每页 20 条。只读网络结果，跳过本地书签缓存。
    private fun fetch(account: String, offset: Int): JSONObject? {
        val config = findClass("com.baidu.tbadk.TbConfig")
        val base = XposedHelpers.getStaticObjectField(config, "SERVER_ADDRESS") as String
        val path = XposedHelpers.getStaticObjectField(config, "MARK_GETSTORE") as String
        val net = XposedHelpers.newInstance(findClass("com.baidu.tbadk.core.util.NetWork"), base + path)
        XposedHelpers.callMethod(net, "addPostData", "user_id", account)
        XposedHelpers.callMethod(net, "addPostData", "offset", offset.toString())
        XposedHelpers.callMethod(net, "addPostData", "rn", PAGE_SIZE.toString())
        val body = XposedHelpers.callMethod(net, "postNetData") as? String ?: return null
        val context = XposedHelpers.callMethod(net, "getNetContext")
        val response = XposedHelpers.callMethod(context, "getResponse")
        if (XposedHelpers.callMethod(response, "isRequestSuccess") != true) return null
        return JSONObject(body)
    }
}
