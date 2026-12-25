package gm.tieba.tabswitch.hooker.eliminate

import gm.tieba.tabswitch.bridge.XC_MethodHook
import gm.tieba.tabswitch.bridge.XposedHelpers
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.dao.Preferences
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.logBoth
import gm.tieba.tabswitch.util.Logger
import java.util.concurrent.ConcurrentHashMap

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

        // 响应钩子: GetUserByTiebaUid 解析完成即写映射表(与请求发送方解耦,
        // 宿主自身同 cmd 的查询顺带入表亦无害, 只增不减且仅本地存储)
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
                Companion.putMapping(tbUid, internalId)
                Companion.onOneResolved()
            }
        }

        // ===== 解析弹卡静音(2026-12-24): 名单保存发起批量查询后, 宿主监听同 cmd
        // 的响应也走"分享贴吧号"资料卡展示链——几十个 ID 连环弹卡打断操作。
        // 展示链(23.0.1.0 实证): BdTokenController$h.onMessage → 调度器
        // me6.e(List) → h(逐项) → f(查 YunDialogManager) → l/k → 卡项 ke6.g()
        // → tz5.f().h(...) 真正弹窗; 22.15.5.0 同构(ge6.e→ee6.g), 22.15.1.1
        // 同构(de6.e→be6.g), 三版反编译逐一核对。
        // hook 点选调度器静态入口 e(List) 而非卡项 g(), 两个理由:
        // ① 时序: onOneResolved 在响应 decode 完成即计数收口, 而宿主 onMessage
        //   (含弹卡调度)发生在 decode 之后的另一回调——拦 g() 会在关窗后漏拦
        //   尾巴上的卡片(ee6.g 形态 22.15.5.0 用户机实测漏卡);
        // ② 悬挂: me6.k 先置"正在展示"WeakReference 再调 g(), no-op g() 会让
        //   引用永不释放, 后续宿主真分享卡全部进队列不展示。
        // e(List) 是全部卡进入调度器的唯一入口, before 整单丢弃 = 任务不进
        // 队列, 两个问题都不存在。映射写入挂在响应类 decodeInBackGround 的
        // after, 与展示链无关, 静音不影响入表。
        // 调度器类名逐版轮换(de6/ge6/me6), 形状同构: 静态 e(List) + 类内
        // PriorityQueue 字段(调度队列, 三版反编译逐一核对)。按静音窗口门控
        // ——只在本模块发起批量解析的窗口内生效, 宿主其它入口的卡片不受影响
        hookSafely("MuteResolveCard") {
            for (candidate in SCHEDULER_CLASS_CANDIDATES) {
                val schedCls = runCatching { findClass(candidate) }.getOrNull() ?: continue
                val eMethod = schedCls.declaredMethods.firstOrNull { m ->
                    m.parameterCount == 1 && java.util.List::class.java == m.parameterTypes[0] &&
                        m.returnType == Void.TYPE &&
                        java.lang.reflect.Modifier.isStatic(m.modifiers) && m.name == "e"
                } ?: continue
                // 形状校验: 方法体调 h(list,0) 的类才可绑(反编译三版同构实证);
                // 拿不到字节码细节, 以"类内声明 PriorityQueue 字段"为替代形状
                // 证据(调度队列是调度器独有结构, 同名异义类不会有)
                val hasQueueField = schedCls.declaredFields.any {
                    it.type == java.util.PriorityQueue::class.java
                }
                if (!hasQueueField) continue
                hookBeforeMethod(schedCls, "e", java.util.List::class.java) { param ->
                    if (Companion.sMuteCardWindow.get()) param.setResult(null)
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
        fun harvestUser(user: Any?) {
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
            if (tbUid != null) Companion.putMapping(tbUid, internalId)
            name?.let { Companion.putNameMapping(it, internalId) }
            if (nameShow != null && nameShow != name) {
                Companion.putNameMapping(nameShow, internalId)
            }
            portrait?.let { Companion.putNameMapping(it, internalId) }
        }

        // Profile 响应(宿主打开任意用户主页即触发)。宿主有两个 Profile 响应类走
        // 不同通道(Socket/Http), 22.14 实测别人主页走 Http, 两个都挂(类缺失只损失
        // 该通道)
        fun harvestProfileUser(param: XC_MethodHook.MethodHookParam) {
            val user = runCatching { XposedHelpers.callMethod(param.thisObject, "GetUser") }
                .getOrNull() ?: return
            harvestUser(user)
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
            runCatching {
                harvestUser(XposedHelpers.getObjectField(builder, "user"))
            }.onFailure { Logger.log("UserFilter: 楼主收割失败 $it") }
            val users = runCatching {
                @Suppress("UNCHECKED_CAST")
                XposedHelpers.getObjectField(builder, "user_list") as? List<*>
            }.getOrNull() ?: return
            for (user in users) {
                runCatching { harvestUser(user) }
                    .onFailure { Logger.log("UserFilter: user_list 收割单条失败 $it") }
            }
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
        // 多阶段链); 作者编号不在卡片信息 Map(字段 c)而在合成卡载荷内层 feed_head
        // 卡的 business_info 映射(键 user_id), 见 filterHomeFeed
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

        // 映射上限: 正常使用远达不到(等于名单数+宿主偶发 share 查询), 仅防无界增长
        private const val MAX_MAP_ENTRIES = 5000

        // 调度器类名候选表(新名置首, 旧名保序供低版本回退): 类名逐版轮换
        // (de6@22.15.1.1 → ge6@22.15.5.0 → me6@23.0.1.0, 各版反编译逐一核对),
        // 同名异义靠形状校验排除
        private val SCHEDULER_CLASS_CANDIDATES = arrayOf(
            "com.baidu.tieba.me6", "com.baidu.tieba.ge6", "com.baidu.tieba.de6"
        )

        // 批量解析进行中的静音窗口: resolveIds 发起查询时置位, 超时/全部到账后
        // 延迟一拍复位。窗口内宿主资料卡调度器 e(List) 入口被整单丢弃, 只影响
        // 本模块批量解析引发的连环弹卡, 宿主其它入口的卡片不受影响
        private val sMuteCardWindow = java.util.concurrent.atomic.AtomicBoolean(false)

        // 批量解析进度计数: dispatched=发起数, resolved=到账数(含此前未映射项
        // 之外的顺带入表), 完成时 toast 汇总。响应钩子线程写, 主线程读
        private val sProgressLock = Any()
        private var sProgressDispatched = 0
        private var sProgressResolved = 0

        // 解析批次号(每轮 resolveIds 递增): 完成收口/超时兜底两组定时器捕获
        // 自己的批次号, 触发时批次号已变即放弃——3s 内连续两轮保存时, 上一轮
        // 的收口定时器不得把新一轮的静音窗口提前关掉(跨批次串扰, 2026-12-25
        // 审查 P2)。计数/窗口归属一并由批次号仲裁
        @Volatile
        private var sBatchId = 0

        // 解析响应到账计数(每条调一次, 含宿主自身查询顺带入表的响应): 达到
        // 发起数即收口——延迟一拍复位静音窗口、toast 汇总、日志。不能立即复位:
        // 宿主 onMessage(含弹卡调度)在 decode 之后的另一回调, 立即关窗会漏拦
        // 尾巴上的卡片(22.15.5.0 用户机实测)
        fun onOneResolved() {
            val dispatched: Int
            val resolved: Int
            val batch: Int
            synchronized(sProgressLock) {
                if (sProgressDispatched == 0) return  // 非批量窗口(如宿主自身查询), 不计数
                sProgressResolved++
                dispatched = sProgressDispatched
                resolved = sProgressResolved
                if (resolved < dispatched) return
                // 批次号必须在锁内捕获: 计数清零与锁外捕获之间若开了新批次,
                // 会拿到新批次号把新窗口提前关掉(串扰复发)。捕获的是"刚完成
                // 计数所属批次", 新批次接管后本定时器自然作废
                batch = sBatchId
                sProgressDispatched = 0
                sProgressResolved = 0
            }
            Logger.log("过滤用户: 解析完成 $resolved/$dispatched")
            // showTbToast 自带主线程切换与异常吞噬(解析线程直呼安全), 找不到
            // toast 通道时静默放弃——进度提示是锦上添花。
            // duration 是宿主毫秒档位语义(LENGTH_SHORT=2000, 见 TbToast 常量注释),
            // 传 0 会让 toast 立即消失
            gm.tieba.tabswitch.widget.TbToast.showTbToast(
                "用户ID解析完成 $resolved/$dispatched", gm.tieba.tabswitch.widget.TbToast.LENGTH_SHORT
            )
            // 延迟一拍关窗: 展示回调晚于 decode 到达, 给尾巴上的 onMessage 留
            // 3s 余量(本机实测全链 decode→弹卡调度 <1s); 与超时兜底共用
            // closeMuteWindow 原子复位, 重复调用无害。带批次号: 3s 内已开新一轮
            // 解析时本定时器作废, 不许关掉新一轮的窗口
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                closeMuteWindow(batch, "完成收口")
            }, 3_000L)
        }

        // 静音窗口复位(幂等): 仅窗口开着时才落日志, 防超时兜底与完成收口双触发;
        // 批次号不符(期间又发起了新一轮解析)时直接放弃——窗口归属新批次
        private fun closeMuteWindow(batch: Int, reason: String) {
            if (batch != sBatchId) return
            if (!sMuteCardWindow.compareAndSet(true, false)) return
            Logger.log("过滤用户: 解析静音窗口$reason")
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
        // 作废——putMappingInto 以内存表为准整体写回持久层, 不作废会让恢复后的首次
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

        private fun putMappingInto(
            map: ConcurrentHashMap<String, String>,
            mapKey: String,
            key: String,
            internalId: String,
            logTag: String
        ) {
            // 全程持单锁: 内存表改动与快照落盘原子——此前的锁外 putString 让
            // "另一线程写盘触发的失效清空"插在本线程改动与快照之间, 快照变被
            // 清空的表回写持久层(截断根因, 见 sMapLock 注释)。apply 异步落盘,
            // 锁内只做串构建+内存提交, 持锁耗时可控
            synchronized(sMapLock) {
                loadMapIfNeeded()
                val normalized = key.lowercase()
                if (map[normalized] == internalId) return
                // 上限兜底防无界增长: 宿主 share 流程的同 cmd 查询也会顺带入表
                if (map.size >= MAX_MAP_ENTRIES && !map.containsKey(normalized)) return
                map[normalized] = internalId
                val snapshot = map.entries.joinToString("$MAP_SECTION") {
                    "${it.key}$MAP_PAIR${it.value}"
                }
                sLastWritten[mapKey] = snapshot
                Preferences.putString(mapKey, snapshot)
            }
            // 能走到这里即发生过写入(上方两处 return 已拦截未写场景)
            Logger.log("过滤用户: $logTag $key -> $internalId")
        }

        fun putMapping(tiebaUid: String, internalId: String) {
            putMappingInto(sIdMap, MAP_KEY, tiebaUid, internalId, "ID 解析成功")
        }

        // 名字表写入(用户名/昵称/portrait -> 内部编号): 三者全局唯一且可互查,
        // 由 Profile 响应/帖子页 user+user_list 被动收割建立, 模块零网络请求
        fun putNameMapping(name: String, internalId: String) {
            putMappingInto(sNameMap, NAME_MAP_KEY, name, internalId, "标识映射")
        }

        // 名单保存触发: 对未映射条目借宿主消息通道发起查询, 返回实际发起的
        // 数字腿数量(0=无数字腿或全部已映射; portrait 腿发起了但不计入——
        // 它的响应不产生 309702 计数, 混入会让完成收口永不触发)。两类通道:
        // - 统一 ID(纯数字) → GetUserByTiebaUid(cmd 309702)
        // - portrait(tb.1.开头) → Profile(cmd 303012) 的 friend_uid_portrait 查询,
        //   响应经既有 ProfileUserHttp/Socket 收割钩子入表(名字/昵称/portrait/
        //   tieba_uid→编号), 无分享卡产生(tz5.f() 调用方仅 309702 链, 反编译
        //   全量核实), 数量独立落日志
        // - 用户名/昵称无主动查询通道, 不发起(靠被动收割)
        // Titan 可拦截的宿主类按反射构造/调用, 不参与模块编译链接
        fun resolveIds(raw: String): Int {
            loadMapIfNeeded()
            // dispatched 只计数字腿: 309702 响应每条经 onOneResolved 计数,
            // 两侧口径必须一致——portrait 腿(303012)响应走 Profile 收割钩子
            // 入表但不计数, 混入 dispatched 会让 resolved 永远追不上,
            // 完成收口/进度 toast 永不触发, 静音窗口挂满 90s 超时兜底
            // (2026-12-25 混合批次审查发现)。portrait 数量独立落日志
            var dispatched = 0
            var portraitCount = 0
            for (entry in splitIds(raw)) {
                val normalized = entry.lowercase()
                if (normalized.all { it.isDigit() }) {
                    if (sIdMap.containsKey(normalized)) continue
                    dispatched += resolveTiebaUid(normalized)
                } else if (normalized.startsWith("tb.1.") && !sNameMap.containsKey(normalized)) {
                    resolveByPortrait(entry.trim())
                    portraitCount++
                }
                // 非数字非 portrait(用户名/昵称): 无主动查询通道, 跳过
            }
            if (dispatched > 0) {
                Logger.log("过滤用户: 已发起 $dispatched 个标识解析")
                if (portraitCount > 0) {
                    Logger.log("过滤用户: $portraitCount 个头像ID走收割通道, 后台静默入表")
                }
                // 开启静音窗口+进度计数。超时兜底防个别响应丢失把窗口卡死:
                // 90s 后无条件复位(正常 452 条 ~20s 内完成)。
                // 批次号在计数置位前递增: 上轮的两个定时器(完成 3s/超时 90s)
                // 立即失效, 计数与窗口原子归属新批次
                synchronized(sProgressLock) {
                    sBatchId++
                    sProgressDispatched = dispatched
                    sProgressResolved = 0
                }
                val batch = sBatchId
                sMuteCardWindow.set(true)
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    if (sMuteCardWindow.get()) {
                        closeMuteWindow(batch, "超时收口")
                        synchronized(sProgressLock) {
                            if (sProgressDispatched > 0 && batch == sBatchId) {
                                Logger.log("过滤用户: 解析窗口超时收口 ${sProgressResolved}/${sProgressDispatched}")
                                sProgressDispatched = 0
                                sProgressResolved = 0
                            }
                        }
                    }
                }, 90_000L)
            } else if (portraitCount > 0) {
                // 纯 portrait 批次: 无 309702 查询即无分享卡可静音, 不开窗口
                // 不计进度(没有 onOneResolved 来源, 开窗只会白挂 90s 吞真分享卡)
                Logger.log("过滤用户: $portraitCount 个头像ID走收割通道, 后台静默入表(无主动查询窗口)")
            }
            return dispatched
        }

        private fun resolveTiebaUid(tbUid: String): Int = runCatching {
            val holder = findClass("com.baidu.tbadk.BdToken.BdTokenController\$m")
                .getDeclaredConstructor().newInstance()
            XposedHelpers.setObjectField(holder, "b", tbUid)
            val req = findClass("com.baidu.tbadk.BdToken.TiebaUidCheckReqMsg")
                .getDeclaredConstructor().newInstance()
            XposedHelpers.callMethod(req, "setTiebaUid", holder)
            val manager = XposedHelpers.callStaticMethod(
                findClass("com.baidu.adp.framework.MessageManager"), "getInstance")
            XposedHelpers.callMethod(manager, "sendMessage", req)
            1
        }.onFailure {
            logBoth("UserFilter: ID 解析请求发起失败 $tbUid -- $it")
        }.getOrDefault(0)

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

        // 名单条目状态(确认框解析结果窗口展示用): entry 原始条目, kind 标识
        // 类型, mappedId 换算出的内部编号(未映射为 null)
        class EntryStatus(val entry: String, val kind: String, val mappedId: String?)

        // 逐条解析名单当前映射状态: 数字项查数字表(统一 ID), 其余查名字表
        // (用户名/昵称/portrait); 未映射项是否还能主动解析见 resolvable
        fun listEntryStatuses(raw: String): List<EntryStatus> {
            loadMapIfNeeded()
            return splitIds(raw).map { rawEntry ->
                val entry = rawEntry.lowercase()
                if (entry.all { it.isDigit() }) {
                    EntryStatus(rawEntry, "统一ID", sIdMap[entry])
                } else {
                    val kind = if (entry.startsWith("tb.1.")) "头像ID" else "用户名"
                    EntryStatus(rawEntry, kind, sNameMap[entry])
                }
            }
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
