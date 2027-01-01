package gm.tieba.tabswitch.hooker.eliminate

import gm.tieba.tabswitch.bridge.XC_MethodHook
import gm.tieba.tabswitch.bridge.XposedHelpers
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.dao.Preferences
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.logBoth
import gm.tieba.tabswitch.util.Logger
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

// 调用方持有映射锁。满表只允许名单项挤出非名单缓存，已有键始终可更新。
internal fun mergeUserMappings(
    map: MutableMap<String, String>,
    updates: Map<String, String>,
    protectedKeys: () -> Set<String>
): Boolean {
    var changed = false
    var victims: Iterator<String>? = null
    for ((key, value) in updates) {
        if (key == value || map[key] == value) continue
        if (map.size >= 5000 && key !in map) {
            val protected = protectedKeys()
            if (key !in protected) continue
            // 先取快照，避免在普通 Map 上边遍历边修改。
            val candidates = victims ?: map.keys.filterNot { it in protected }.iterator().also { victims = it }
            if (!candidates.hasNext()) continue
            map.remove(candidates.next())
        }
        map[key] = value
        changed = true
    }
    return changed
}

// 每次保存独立建批，响应和超时都回主线程结算。
internal class ResolveBatch(ids: Set<String>) {
    val total = ids.size
    private val pending = ids.toMutableSet()
    val processed: Int get() = total - pending.size
    var saved = 0
        private set

    fun record(id: String, stored: Boolean): Boolean {
        if (!pending.remove(id)) return false
        if (stored) saved++
        return pending.isEmpty()
    }
}

// 屏蔽指定用户: 名单填个人主页展示的"ID"(User.tieba_uid, 新版统一用户 ID),
// 按 "/" 隔开, 覆盖首页推荐/吧内帖子/楼层/楼中楼/楼层回复, 全部入口按内部
// 编号(User.id/Post.author_id)精确匹配。
//
// 两套编号不互通(22.14 实测: 同一用户 tieba_uid=329706749 而 author_id=3799067486),
// feed 各入口(吧内 business_info.uid/首页卡片 feed_head.business_info.user_id/
// Post/SubPost/SubPostList.author_id)只携带内部编号, 因此名单须换算:
// tieba_uid -> 内部 id 的映射表见下。
//
// 映射的建立(三条通道, 模块不自行发起网络请求):
// ① 数字 ID 主动解析: 用户保存名单时对未映射项借宿主自带通道发起一次
//    GetUserByTiebaUid 查询(TiebaUidCheckReqMsg, cmd 309702, 用户明确触发);
//    响应由 TiebaUidCheckHttpResMsg.decodeInBackGround 的 after 钩子读出
//    (UserData 同时携带两套编号), 写表并持久化(Preferences)。宿主自身同 cmd
//    查询顺带入表。
// ② Profile 响应被动收割: 宿主打开任意用户主页的 Profile 响应(Socket/Http
//    两个响应类)的 proto User 携带全部标识与内部编号, after 钩子收表。
// ③ 帖子详情页 user_list 被动收割: PbPage.DataRes.user_list(List<User>)对
//    本帖出现的每个用户都带完整 User——打开含目标用户回复的帖子即建立其
//    全部标识(name/name_show/portrait/tieba_uid)→编号映射, 是无统一 ID 用户
//    (主页不显示数字 ID)的主要映射来源。
// 未映射(未解析/未路过其内容)的名单项不参与匹配——宁可漏过不误删。
class UserFilter : XposedContext(), IHooker, KeywordFilter {

    override fun key(): String {
        return "user_filter"
    }

    override fun hook() {
        // 注册映射缓存失效监听: SP 内部弱引用持有监听器, companion 属性强引用
        // 防 GC 后缓存永不失效(与 CommentToolbar 同款)
        try {
            gm.tieba.tabswitch.dao.Preferences.registerOnSharedPreferenceChangeListener(sMapPrefsListener)
        } catch (ignored: Throwable) {
        }

        // 逐点隔离: 单个 proto Builder 类缺失(版本漂移)只损失该入口,
        // 不让其余钩点一并失效(与 Purge 的 hookSafely 范式一致)
        fun hookSafely(tag: String, register: () -> Unit) {
            gm.tieba.tabswitch.hookSafely("UserFilter", tag, register)
        }

        // HttpClient 三版均先 setOrginalMessage 再 decode。宿主查询仍可补表，
        // 仅本模块请求携带的原始 holder 可用于结算。
        hookSafely("TiebaUidCheck") {
            hookAfterMethod(
                "com.baidu.tbadk.BdToken.TiebaUidCheckHttpResMsg",
                "decodeInBackGround", Int::class.javaPrimitiveType, ByteArray::class.java
            ) { param ->
                val userData = runCatching { XposedHelpers.callMethod(param.thisObject, "getUserData") }
                    .getOrNull() ?: return@hookAfterMethod
                val tbUid = runCatching { XposedHelpers.getObjectField(userData, "mTiebaUid") as? String }
                    .getOrNull()?.trim().takeUnless { it.isNullOrEmpty() } ?: return@hookAfterMethod
                val internalId = runCatching { XposedHelpers.getObjectField(userData, "userId") as? String }
                    .getOrNull()?.trim().takeUnless { it.isNullOrEmpty() } ?: return@hookAfterMethod
                val stored = saveMappings(mapOf(tbUid to internalId), emptyMap())
                val target = requestTarget(param.thisObject) ?: return@hookAfterMethod
                if (target.id == tbUid) mainHandler.post { record(target, stored) }
            }
        }

        // 三版 BdTokenController$h 都监听 309702。onMessage 先复位分享状态，
        // 再经 x() 清理剪贴板、tz5.f().e() 关闭已有卡，最后才把新卡交给调度器。
        // 消息已在后台解码入表。这里只跳过本模块请求的分享监听，保留宿主自己的响应。
        hookSafely("ResolveResponse") {
            val listener = findClass("com.baidu.tbadk.BdToken.BdTokenController\$h")
            check(listener.superclass == findClass("com.baidu.adp.framework.listener.NetMessageListener"))
            val response = findClass("com.baidu.adp.framework.message.ResponsedMessage")
            val onMessage = listener.getDeclaredMethod("onMessage", response)
            check(onMessage.returnType == Void.TYPE && !java.lang.reflect.Modifier.isStatic(onMessage.modifiers))
            hookBeforeMethod(onMessage) { param ->
                if (requestTarget(param.args[0]) != null) param.setResult(null)
            }
            Logger.log("UserFilter: 解析响应隔离已挂载")
        }

        hookSafely("MuteResolveCard") {
            // 过滤用户开启时同时静音宿主的贴吧号卡。保留宿主分享状态复位及其它类型卡片。
            val holderType = findClass(HOLDER_CLASS)
            for (candidate in SCHEDULER_CLASS_CANDIDATES) {
                val schedCls = runCatching { findClass(candidate) }.getOrNull() ?: continue
                val hasEntry = schedCls.declaredMethods.any { m ->
                    m.parameterCount == 1 && java.util.List::class.java == m.parameterTypes[0] &&
                        m.returnType == Void.TYPE &&
                        java.lang.reflect.Modifier.isStatic(m.modifiers) && m.name == "e"
                }
                if (!hasEntry) continue
                // 形状校验: 方法体调 h(list,0) 的类才可绑(反编译三版同构实证);
                // 拿不到字节码细节, 以"类内声明 PriorityQueue 字段"为替代形状
                // 证据(调度队列是调度器独有结构, 同名异义类不会有)
                val hasQueueField = schedCls.declaredFields.any {
                    it.type == java.util.PriorityQueue::class.java
                }
                if (!hasQueueField) continue
                hookBeforeMethod(schedCls, "e", java.util.List::class.java) { param ->
                    val cards = param.args[0] as? List<*> ?: return@hookBeforeMethod
                    val muteShares = getActiveKeywords().isNotEmpty()
                    if (!muteShares && requests.isEmpty()) return@hookBeforeMethod
                    val kept = cards.filterNot { card ->
                        if (card == null) return@filterNot false
                        val holder = runCatching {
                            card.javaClass.declaredFields.singleOrNull {
                                it.type == holderType && !java.lang.reflect.Modifier.isStatic(it.modifiers)
                            }?.apply { isAccessible = true }?.get(card)
                        }.getOrNull()
                        holder != null && (muteShares || requests.containsKey(holder))
                    }
                    if (kept.size == cards.size) return@hookBeforeMethod
                    if (kept.isEmpty()) param.setResult(null) else param.args[0] = kept
                }
                Logger.log("UserFilter: 解析弹卡静音挂载 $candidate")
                return@hookSafely
            }
            // 全候选落空(类名轮换/形状漂移): 静音失效但过滤与映射不受影响,
            // 双写留痕供未来适配时定位(单写日志文件易被会话头淹没)
            logBoth("UserFilter: 解析弹卡静音未挂载 -- 全候选形状不符")
        }

        // ===== 被动收割: User proto 的全部唯一标识→内部编号入表 =====
        // name/name_show/portrait 全局唯一且可互查(与官方拉黑同源), 入名字表;
        // tieba_uid 入数字表。Profile 响应与帖子页 user_list 两个来源共用本逻辑
        class PageMappings {
            val ids = LinkedHashMap<String, String>()
            val names = LinkedHashMap<String, String>()
        }
        fun PageMappings.harvestUser(user: Any?) {
            if (user == null) return
            val internalId = runCatching { XposedHelpers.getObjectField(user, "id") as? Long }
                .getOrNull()?.takeIf { it != 0L }?.toString() ?: return
            val name = runCatching { XposedHelpers.getObjectField(user, "name") as? String }
                .getOrNull()?.trim().takeUnless { it.isNullOrEmpty() }
            val nameShow = runCatching { XposedHelpers.getObjectField(user, "name_show") as? String }
                .getOrNull()?.trim().takeUnless { it.isNullOrEmpty() }
            val portrait = runCatching { XposedHelpers.getObjectField(user, "portrait") as? String }
                .getOrNull()?.trim().takeUnless { it.isNullOrEmpty() }
                // portrait 字段值可能携带头像缓存参数后缀("tb.1.xxx?t=123", 22.14
                // 实测新旧两条共存), 与名单里手填的纯 portrait 不一致会永不匹配,
                // 统一裁掉 "?" 起的后缀归一化
                ?.substringBefore('?')
            val tbUid = runCatching { XposedHelpers.getObjectField(user, "tieba_uid") as? String }
                .getOrNull()?.trim().takeUnless { it.isNullOrEmpty() }
            if (tbUid != null) ids[tbUid.lowercase()] = internalId
            name?.let { names[it.lowercase()] = internalId }
            nameShow?.let { names[it.lowercase()] = internalId }
            if (!portrait.isNullOrEmpty()) names[portrait.lowercase()] = internalId
        }

        // Profile 响应(宿主打开任意用户主页即触发)。宿主有两个 Profile 响应类走
        // 不同通道(Socket/Http), 22.14 实测别人主页走 Http, 两个都挂(类缺失只损失
        // 该通道)
        fun harvestProfileUser(param: XC_MethodHook.MethodHookParam) {
            val user = runCatching { XposedHelpers.callMethod(param.thisObject, "GetUser") }
                .getOrNull() ?: return
            val page = PageMappings()
            page.harvestUser(user)
            saveMappings(page.ids, page.names)
        }
        hookSafely("ProfileUserHttp") {
            hookAfterMethod(
                "com.baidu.tieba.person.ProfileHttpResponseMessage",
                "decodeInBackGround", Int::class.javaPrimitiveType, ByteArray::class.java
            ) { param -> harvestProfileUser(param) }
        }
        hookSafely("ProfileUserSocket") {
            hookAfterMethod(
                "com.baidu.tieba.person.ProfileSocketResponseMessage",
                "decodeInBackGroundNeedResult",
                Int::class.javaPrimitiveType, ByteArray::class.java
            ) { param -> harvestProfileUser(param) }
        }

        // 帖子详情页收割: user(楼主, 单 User) + user_list(楼层用户)——对本帖出现的
        // 每个用户都带完整 User, 打开目标用户发布/回复过的帖子即建立映射, 是无
        // 统一 ID 用户的主要映射来源。单条收割失败只跳过该用户, 不影响其余收割
        // 与当轮过滤
        fun harvestPbPageUsers(builder: Any?) {
            val page = PageMappings()
            runCatching {
                page.harvestUser(XposedHelpers.getObjectField(builder, "user"))
            }.onFailure { Logger.log("UserFilter: 楼主收割失败 $it") }
            val users = runCatching {
                @Suppress("UNCHECKED_CAST")
                XposedHelpers.getObjectField(builder, "user_list") as? List<*>
            }.getOrNull().orEmpty()
            for (user in users) {
                runCatching { page.harvestUser(user) }
                    .onFailure { Logger.log("UserFilter: user_list 收割单条失败 $it") }
            }
            saveMappings(page.ids, page.names)
        }

        // 吧内帖子(吧页/吧内翻页): 作者内部编号存于 FeedLayout.business_info 键
        // "uid"(回退 "user_id")——宿主长按删帖流程即从该 map 取 uid
        hookSafely("FrsPage") {
            hookBeforeMethod("tbclient.FrsPage.PageData\$Builder",
                "build", Boolean::class.javaPrimitiveType) { param ->
                filterPageData(param.thisObject)
            }
        }
        hookSafely("ThreadList") {
            hookBeforeMethod("tbclient.ThreadList.PageData\$Builder",
                "build", Boolean::class.javaPrimitiveType) { param ->
                filterPageData(param.thisObject)
            }
        }

        // 楼层(过滤前先收割 user_list, 新映射当轮生效)
        hookSafely("PbPage") {
            hookBeforeMethod("tbclient.PbPage.DataRes\$Builder",
                "build", Boolean::class.javaPrimitiveType) { param ->
                harvestPbPageUsers(param.thisObject)
                val ids = blockedIds() ?: return@hookBeforeMethod
                filterProtoBuilderList(param.thisObject, "post_list") { post ->
                    post != null && runCatching {
                        // 主楼豁免与 content_filter 同口径: floor 未下发(null)或为 1 不删。
                        // 块内直接给"命中"原始值, 取反只在外层做一次——曾在块内预取反
                        // (`!blocked`)再被谓词反回去, 净效果变成"命中者留、无辜者删"
                        val floorValue = XposedHelpers.getObjectField(post, "floor") as? Int
                        floorValue != null && floorValue != 1 &&
                            idIn(XposedHelpers.getObjectField(post, "author_id"), ids)
                    }.getOrDefault(false)
                }
            }
        }

        // 楼中楼
        hookSafely("SubPost") {
            hookBeforeMethod("tbclient.SubPost\$Builder",
                "build", Boolean::class.javaPrimitiveType) { param ->
                val ids = blockedIds() ?: return@hookBeforeMethod
                filterProtoBuilderList(param.thisObject, "sub_post_list") { subPost ->
                    subPost != null && runCatching {
                        idIn(XposedHelpers.getObjectField(subPost, "author_id"), ids)
                    }.getOrDefault(false)
                }
            }
        }

        // 楼层回复
        hookSafely("PbFloor") {
            hookBeforeMethod("tbclient.PbFloor.DataRes\$Builder",
                "build", Boolean::class.javaPrimitiveType) { param ->
                val ids = blockedIds() ?: return@hookBeforeMethod
                filterProtoBuilderList(param.thisObject, "subpost_list") { subPost ->
                    subPost != null && runCatching {
                        idIn(XposedHelpers.getObjectField(subPost, "author_id"), ids)
                    }.getOrDefault(false)
                }
            }
        }

        // 首页推荐 feed: 与屏蔽首页求助/回复贴共用 FeedListPipeline 管线(单 hook
        // 多阶段链); 作者编号先查卡片自身 Map(字段 f), 取不到再下探合成卡载荷
        // 内层 feed_head 卡的 Map(键 user_id/uid), 逐级回退见 homeAuthorId
        FeedListPipeline.register { list, _, _ -> filterHomeFeed(list) }
    }

    // ===== 名单换算与映射表 =====

    companion object {
        // 映射持久化键: "tiebaUid:internalId;..." 串(数字键=统一 ID)与
        // "name:internalId;..." 串(非数字键=用户名/昵称/portrait,
        // 来自 Profile 响应与帖子页 user/user_list 被动收割)
        private const val MAP_KEY = "user_filter_id_map"
        private const val NAME_MAP_KEY = "user_filter_name_map"
        private const val MAP_SECTION = ';'
        private const val MAP_PAIR = ':'

        // 调度器类名候选表(新名置首, 旧名保序供低版本回退): 类名逐版轮换
        // (de6@22.15.1.1 → ge6@22.15.5.0 → me6@23.0.1.0, 各版反编译逐一核对),
        // 同名异义靠形状校验排除
        private val SCHEDULER_CLASS_CANDIDATES = arrayOf(
            // 23.1.1.0 lf6.e(List) 调用 h(list, 0)，类内仍有 PriorityQueue。
            "com.baidu.tieba.lf6",
            "com.baidu.tieba.me6", "com.baidu.tieba.ge6", "com.baidu.tieba.de6"
        )

        private const val HOLDER_CLASS = "com.baidu.tbadk.BdToken.BdTokenController\$m"
        private class Target(val batch: ResolveBatch, val id: String)
        // holder 在三版均使用对象身份相等。响应后卡片仍可能排队，随 holder 回收标识。
        private val requests = Collections.synchronizedMap(WeakHashMap<Any, Target>())
        private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
        private var currentBatch: ResolveBatch? = null
        private var onProgress: ((String, Int, Int, Boolean) -> Unit)? = null
        private var refreshPending = false
        private val refreshProgress = Runnable {
            refreshPending = false
            currentBatch?.let { showProgress("解析中 ${it.processed}/${it.total}", it) }
        }
        private val timeoutBatch = Runnable { currentBatch?.let { finish(it, true) } }

        private fun showProgress(text: String, batch: ResolveBatch? = null, finished: Boolean = false) {
            val update = onProgress ?: return
            if (finished) onProgress = null
            runCatching { update(text, batch?.processed ?: 0, batch?.total ?: 0, finished) }.onFailure {
                onProgress = null
                Logger.log("更新解析进度失败 $it")
            }
        }

        fun cancelResolution() {
            currentBatch = null
            refreshPending = false
            mainHandler.removeCallbacksAndMessages(PROGRESS_TOKEN)
            onProgress = null
        }

        private val PROGRESS_TOKEN = Any()

        // 同一 ID 可同时由分享和名单请求。两处回调均按原始 holder 区分来源，
        // 解码后不移除标记，分享监听在解码结束之后才读取它。
        private fun requestTarget(response: Any?): Target? {
            if (response == null || requests.isEmpty()) return null
            return runCatching {
                val original = XposedHelpers.callMethod(response, "getOrginalMessage") ?: return null
                val request = XposedHelpers.callMethod(original, "getExtra") ?: return null
                val holder = XposedHelpers.getObjectField(request, "mTiebaUidData") ?: return null
                requests[holder]
            }.getOrNull()
        }

        private fun record(target: Target, stored: Boolean) {
            val batch = target.batch
            if (batch !== currentBatch) return
            if (batch.record(target.id, stored)) {
                finish(batch, false)
            } else if (!refreshPending) {
                refreshPending = true
                mainHandler.postDelayed(refreshProgress, PROGRESS_TOKEN, 120L)
            }
        }

        private fun finish(batch: ResolveBatch, timeout: Boolean) {
            if (batch !== currentBatch) return
            currentBatch = null
            mainHandler.removeCallbacksAndMessages(PROGRESS_TOKEN)
            val status = when {
                timeout -> "超时"
                batch.saved == batch.total -> "完成"
                else -> "部分失败"
            }
            val message = "解析$status ${batch.saved}/${batch.total}"
            showProgress(message, batch, finished = true)
            Logger.log("用户ID$message")
        }

        // 进程内缓存; Preferences 为唯一持久层, 读取惰性一次。
        // 写方(解析响应钩子线程)与读方(feed 回调的主线程+解码线程)
        // 并发, 必须用并发集合——同原版 mIds 名单的教训, 普通 Map 并发 get 遇扩容
        // 有数据错乱乃至死循环风险
        private val sIdMap = ConcurrentHashMap<String, String>()

        private val sNameMap = ConcurrentHashMap<String, String>()

        @Volatile
        private var sLoaded = false

        // 映射生命周期单锁(2026-12-23 截断事故修复): load/写表/快照落盘/失效清空
        // 全部收进同一把锁。此前失效监听持 sIdMap 锁清两表、写者在锁外 putString,
        // "自写触发监听清空 + 在途写者只带自己一条回写持久层"的竞态把 576 条解析
        // 的映射在同一进程内反复截断(20:55 发起 576 个解析、20:56 重发 279/540 个、
        // 20:58 确认框全"未解析", pid 未变)——在途写者过闸门(loadMapIfNeeded)后,
        // 快照前被监听清空, 写回的即被清空的表。synchronized 可重入: 写者临界区
        // 内调 loadMapIfNeeded 直接通过, 无死锁风险
        private val sMapLock = Any()

        // 各映射键最近一次由本进程写入的完整串: 失效监听比对 SP 当前值, 相同即
        // 自身写回(putString→apply→listener 回调), 跳过清空——既消掉解析突发期
        // "每条写盘触发一次全表清空"的主线程 churn, 也是截断修复的第二道闸:
        // 在途写者串行持锁后, 清空只发生在"真·外部改写"(设置恢复/跨进程), 此时
        // 必须失效重读。值不同才清, 保住监听器原有的防覆写防护
        private val sLastWritten = HashMap<String, String>(2)

        // 映射键被外部改写(设置恢复: 跨设备迁移会带入备份里的映射)时进程内缓存必须
        // 作废——saveMappings 以内存表为准整体写回持久层, 不作废会让恢复后的首次
        // 收割用恢复前的旧表覆写刚写入的 prefs, 备份里的映射数据静默永久丢失。
        // 失效窗口内查不到映射按"宁漏过不误删" fail-open。其他进程的 SP 变更本就
        // 不可见, 与"重启贴吧后生效"整体语义一致
        private val sMapPrefsListener =
            android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == MAP_KEY || key == NAME_MAP_KEY) {
                    synchronized(sMapLock) {
                        val current = Preferences.getString(key)
                        // 自身写回: SP 值与本进程最后写入值一致, 内存表仍与持久层同步, 免失效
                        if (sLastWritten[key] == current) return@synchronized
                        sIdMap.clear()
                        sNameMap.clear()
                        sLoaded = false
                    }
                }
            }

        private fun parseMapInto(target: ConcurrentHashMap<String, String>, raw: String?) {
            raw?.takeIf { it.isNotEmpty() }?.split(MAP_SECTION)?.forEach { pair ->
                val idx = pair.indexOf(MAP_PAIR)
                if (idx > 0) {
                    val k = pair.substring(0, idx)
                    val v = pair.substring(idx + 1)
                    // 兼容清理: 旧版主页按钮曾把统一ID自映射入表(key==value),
                    // 这类条目换算出的"编号"与 author_id 永不相等, 视为未解析
                    if (k == v) return@forEach
                    target[k] = v
                }
            }
        }

        fun loadMapIfNeeded() {
            if (sLoaded) return
            synchronized(sMapLock) {
                if (sLoaded) return
                parseMapInto(sIdMap, Preferences.getString(MAP_KEY))
                parseMapInto(sNameMap, Preferences.getString(NAME_MAP_KEY))
                sLoaded = true
            }
        }

        // 每个响应先在本地去重，在同一把锁下每张变化表只生成一次快照。
        // 返回数字映射是否全部入表，供主动查询的进度结算。
        private fun saveMappings(ids: Map<String, String>, names: Map<String, String>): Boolean {
            if (ids.isEmpty() && names.isEmpty()) return true
            synchronized(sMapLock) {
                loadMapIfNeeded()
                val protected by lazy(LazyThreadSafetyMode.NONE) {
                    splitIds(Preferences.getString("user_filter").orEmpty()).mapTo(HashSet()) { it.lowercase() }
                }
                fun save(map: ConcurrentHashMap<String, String>, key: String, updates: Map<String, String>) {
                    if (!mergeUserMappings(map, updates) { protected }) return
                    val snapshot = map.entries.joinToString("$MAP_SECTION") {
                        "${it.key}$MAP_PAIR${it.value}"
                    }
                    sLastWritten[key] = snapshot
                    Preferences.putString(key, snapshot)
                }
                save(sIdMap, MAP_KEY, ids)
                save(sNameMap, NAME_MAP_KEY, names)
                return ids.all { (id, value) -> sIdMap[id] == value }
            }
        }

        // 数字 ID 用 309702 的响应计进度。头像 ID 用独立的 Profile 通道，用户名靠浏览补表。
        fun resolveIds(raw: String, progress: ((String, Int, Int, Boolean) -> Unit)?) {
            cancelResolution()
            onProgress = progress
            runCatching {
                loadMapIfNeeded()
                val entries = splitIds(raw).distinctBy { it.lowercase() }
                val ids = entries.filterTo(LinkedHashSet()) { entry ->
                    entry.all { it.isDigit() } && !sIdMap.containsKey(entry)
                }
                val portraits = entries.filter { it.startsWith("tb.1.", ignoreCase = true) && !sNameMap.containsKey(it.lowercase()) }
                val batch = ResolveBatch(ids)
                if (ids.isNotEmpty()) {
                    currentBatch = batch
                    refreshProgress.run()
                } else if (portraits.isEmpty()) {
                    showProgress("名单已保存，无需发起查询", finished = true)
                    return
                } else {
                    showProgress("头像ID查询中")
                }
                dispatch(batch, ids.iterator(), portraits.iterator())
            }.onFailure {
                showProgress("解析失败", finished = true)
                cancelResolution()
                Logger.log("用户ID解析失败 ${it.javaClass.simpleName}")
            }
        }

        // 大名单分段派发，让主线程有机会绘制进度、处理取消和已到达的响应。
        private fun dispatch(batch: ResolveBatch, ids: Iterator<String>, portraits: Iterator<String>) {
            var sent = 0
            val step = object : Runnable {
                override fun run() {
                    for (index in 1..6) {
                        when {
                            portraits.hasNext() -> resolveByPortrait(portraits.next())
                            ids.hasNext() -> {
                                val target = Target(batch, ids.next())
                                if (resolveTiebaUid(target)) sent++ else record(target, false)
                            }
                            else -> break
                        }
                    }
                    if (ids.hasNext() || portraits.hasNext()) {
                        mainHandler.postDelayed(this, PROGRESS_TOKEN, 16L)
                    } else if (batch.total == 0) {
                        showProgress("名单已保存，头像ID查询已发起", finished = true)
                    } else if (batch === currentBatch) {
                        Logger.log("过滤用户: 已发起 $sent 个标识解析")
                        mainHandler.postDelayed(timeoutBatch, PROGRESS_TOKEN, 90_000L)
                    }
                }
            }
            mainHandler.postDelayed(step, PROGRESS_TOKEN, 16L)
        }

        private fun resolveTiebaUid(target: Target): Boolean = runCatching {
            val tbUid = target.id
            val holder = findClass(HOLDER_CLASS)
                .getDeclaredConstructor().newInstance()
            XposedHelpers.setObjectField(holder, "b", tbUid)
            val req = findClass("com.baidu.tbadk.BdToken.TiebaUidCheckReqMsg")
                .getDeclaredConstructor().newInstance()
            XposedHelpers.callMethod(req, "setTiebaUid", holder)
            val manager = XposedHelpers.callStaticMethod(
                findClass("com.baidu.adp.framework.MessageManager"), "getInstance")
            requests[holder] = target
            XposedHelpers.callMethod(manager, "sendMessage", req)
        }.onFailure {
            logBoth("UserFilter: ID 解析请求发起失败 -- $it")
        }.isSuccess

        // portrait 查询: ProfileRequestMessage(cmd 303012) 置 friend_uid_portrait,
        // uid 置 0(查别人非自己)。响应走 ProfileHttpResponseMessage(22.14 主通道),
        // 既有收割钩子入表; 309702 那条分享卡展示链(BdTokenController$h)只监听
        // TiebaUidCheck, portrait 查询不产生用户卡(2026-12-25 全量检索 tz5.f()
        // 调用方核实)。is_guest 置 false 避免访客态分支。
        // 无返回值: 发起成功与否不影响计数(portrait 腿不计数, 2026-12-25 起),
        // 失败走 logBoth 留痕即可
        private fun resolveByPortrait(portrait: String) {
            runCatching {
                val req = findClass("com.baidu.tieba.person.ProfileRequestMessage")
                    .getDeclaredConstructor().newInstance()
                XposedHelpers.callMethod(req, "set_friend_uid_portrait", portrait)
                XposedHelpers.callMethod(req, "set_uid", 0L)
                XposedHelpers.callMethod(req, "set_is_guest", 0)
                val manager = XposedHelpers.callStaticMethod(
                    findClass("com.baidu.adp.framework.MessageManager"), "getInstance")
                XposedHelpers.callMethod(manager, "sendMessage", req)
            }.onFailure {
                logBoth("UserFilter: portrait 解析请求发起失败 $portrait -- $it")
            }
        }

        // 名单(统一 ID/用户名/昵称/portrait)换算为内部 id 集合;
        // 全部未映射时返回 null=不过滤
        fun mappedInternalIds(rawKeywords: List<String>): Set<String>? {
            loadMapIfNeeded()
            val mapped = rawKeywords.mapNotNull { sIdMap[it] ?: sNameMap[it] }.toSet()
            return mapped.ifEmpty { null }
        }

        // 设置值 "/" 切分为 ID 名单(纯文本, trim 忽略空段)
        fun splitIds(raw: String): List<String> =
            raw.split('/').map { it.trim() }.filter { it.isNotEmpty() }

        // 按用户名/昵称查其 portrait(获取ID按钮展示用); 未收割过返回 null。
        // 两跳: 名字→编号→portrait
        fun lookupPortraitByName(name: String): String? {
            loadMapIfNeeded()
            val id = sNameMap[name.trim().lowercase()] ?: return null
            var result: String? = null
            sNameMap.entries.firstOrNull {
                it.value == id && it.key.startsWith("tb.1.")
            }?.let { result = it.key }
            return result
        }

    }

    // 名单换算为内部 id 集合; 开关关闭或无有效映射时返回 null=不过滤
    private fun blockedIds(): Set<String>? {
        val keywords = getActiveKeywords()
        if (keywords.isEmpty()) return null
        return Companion.mappedInternalIds(keywords)
    }

    // author_id 源头是 proto int64 装箱(Int/Long 均可能), 统一 toString 后精确比较;
    // 未设置/0 视为无 ID 不命中
    private fun idIn(value: Any?, ids: Set<String>): Boolean {
        if (value == null) return false
        if (value is Number && value.toLong() == 0L) return false
        return value.toString() in ids
    }

    // 首页 feed 卡: 作者内部编号在合成卡(common_card)载荷的内层 feed_head 卡
    // (CardHeadUiState) 的 business_info 映射里(键 user_id, 回退旧约定 uid),
    // 22.14 实测见适配记录; 复制式过滤, 返回 null=未修改
    private fun filterHomeFeed(list: List<*>?): List<*>? {
        if (list == null || list.isEmpty()) return null
        val ids = blockedIds() ?: return null
        if (!Fs9Api.resolve()) return null
        // 主循环走 Fs9Api.filterCopy 共享骨架: 无命中返回原列表引用, 管线按
        // 引用回写与旧的"返回 null=未修改"等价; null 条目保留, 口径同旧实现
        return Fs9Api.filterCopy(list) { item ->
            item != null && runCatching {
                val uid = homeAuthorId(item)
                uid != null && idIn(uid, ids)
            }.getOrDefault(false)
        }
    }

    // 首页卡作者编号: 卡自身 Map → 合成卡载荷内层 feed_head 卡的 Map, 逐级取
    // user_id/uid; 全部取不到返回 null=不过该条(宁可漏过不误删)。
    // 独立 feed_head 卡(不经 common_card 合成)同样经卡自身 Map 命中
    private fun homeAuthorId(item: Any): String? {
        for (field in Fs9Api.resolveMapFields(item.javaClass)) {
            val map = runCatching { field.get(item) as? Map<*, *> }.getOrNull() ?: continue
            homeUid(map)?.let { return it }
        }
        val payload = runCatching { Fs9Api.cardPayload(item) }.getOrNull() ?: return null
        val head = Fs9Api.payloadHeadElement(payload) ?: return null
        for (mapField in Fs9Api.resolveMapFields(head.javaClass)) {
            val map = runCatching { mapField.get(head) as? Map<*, *> }.getOrNull() ?: continue
            homeUid(map)?.let { return it }
        }
        return null
    }

    // 作者编号: 22.14 首页 business_info 键为 user_id; uid 为旧约定回退。
    // "get_uid"/"0" 等占位/空值不采信
    private fun homeUid(map: Map<*, *>): String? {
        val value = (map["user_id"] ?: map["uid"])?.toString()?.trim()
        return value?.takeIf { it.isNotEmpty() && it != "0" && it != "get_uid" }
    }

    // 吧页 feed 卡: 作者内部编号存于 FeedLayout.business_info 键 "uid"(回退 "user_id")
    private fun filterPageData(pageData: Any) {
        val ids = blockedIds() ?: return
        filterBusinessInfoFeedList(pageData) { key, value ->
            when (key) {
                "uid", "user_id" -> idIn(value.trim(), ids)
                else -> false
            }
        }
    }
}
