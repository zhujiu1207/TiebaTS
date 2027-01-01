package gm.tieba.tabswitch.hooker.add

import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.XposedContext.Companion.findClass
import gm.tieba.tabswitch.XposedContext.Companion.hookAfterMethod
import gm.tieba.tabswitch.XposedContext.Companion.hookBeforeMethod
import gm.tieba.tabswitch.XposedContext.Companion.runOnUiThread
import gm.tieba.tabswitch.bridge.XC_MethodHook
import gm.tieba.tabswitch.bridge.XposedHelpers
import gm.tieba.tabswitch.dao.Preferences.getBoolean
import gm.tieba.tabswitch.dao.Registration
import gm.tieba.tabswitch.dao.SnapshotWriter
import gm.tieba.tabswitch.dao.ThreadSnapshotStore
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.hookSafely
import gm.tieba.tabswitch.util.Logger
import gm.tieba.tabswitch.util.getObjectField
import gm.tieba.tabswitch.widget.TbToast
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

// 帖子收藏快照: 功能开启后, 用户**收藏帖子成功**时把该帖 PbPage 首屏响应的
// 完整原始字节落入 ThreadSnapshotStore(CollectionSnapshot.db); 帖子被删/失效后
// 再次打开时，宿主返回删帖错误码 4 或明确标记已删除，用快照字节重走宿主自己的解析转换管线——
// "旧帖还能看"只是数据来源从网络换成本地。**取消收藏成功时删除对应快照行**,
// 首屏配图在收藏成功后异步写入同一快照库，取消收藏时和正文一起删除。
//
// 与旧版"帖子浏览缓存"的差异: 旧版按浏览自动落库+容量淘汰(数据是浏览痕迹);
// 本机取消立即清理，功能开启时另由 SnapshotSync 核对同账号跨端取消，
// 并提供导出/恢复(见 TSPreference 帖子收藏快照行的行内按钮)。
//
// 收藏/取消收藏钩点(宿主锚点, 2026-12-13 三版本反编译取证 + dex 层方法名取证):
// com.baidu.tieba.myCollection.baseEditMark.MarkModel(稳定类名未混淆,
// 22.15.1.1/22.15.5.0/23.0.1.0 三版形状一致)的内部 AsyncTask `MarkModel$a`:
// - 三版 DEX 均有 b/doInBackground 与 c/onPostExecute，实际只挂后台任务的非桥接实现；
// - Task 字段 b(boolean, 混淆名但三版一致)= 操作方向: true=addstore(收藏),
//   false=rmstore(取消), doInBackground 内 MARK_ADDSTORE "c/c/post/addstore" /
//   MARK_DELSTORE "c/c/post/rmstore" 分支实证;
// - MarkModel.b 持有 MarkData，getThreadId()/getTitle()/getPostId() 分别返回帖子、标题和楼层字符串；
// - Result 类型 = MarkModel$Result 嵌套类, isSuccess() boolean 稳定名;
// - 形状探测而非硬编码混淆字段名: task 单 boolean 字段 + model 字段类型名校验,
//   漂移时 hookSafely 留痕、功能降级失效。
// 管理页取消走独立请求链，由收藏列表同步核对。
//
// 首屏通常早于收藏返回，先在内存短暂保留。收藏成功才按 tid 落库；没有首屏时
// 先占位，等同帖成功首屏补全。回放时空占位行放行原错误流程。
// 删帖错误可能只剩 error 头，按本次请求定位快照。用同一 converter 重调 convert，
// 只接受同帖的成功首屏结果。
//
// 快照定格在收藏时。只允许同一次打开的更完整响应补齐预览，或用成功首屏补全空占位。
//
// 模块不编译期依赖宿主类: 全部宿主类型经 XposedHelpers/findClass 反射操作,
// 与 PurgeAdPostPage 同口径。
class ThreadSnapshot : XposedContext(), IHooker {

    override fun key(): String {
        return "collect_snapshot"
    }

    companion object {
        // 宿主锚点(22.14 实证, 2026-11-25 模拟器联调三轮定位; 2026-11-25 反编译核对
        // 22.15.1.1, 2026-12-06 反编译核对 22.15.5.0):
        // 22.14 首屏 PbPage 数据链 = xtd(std 实现) → wtd → qud(聚合) →
        // lud(PbFull 首屏请求, kud 基类) → lud$a.convert(唯一解析点,
        // parse PbListResIdl → gud.b 转 PbPageResIdl); 22.15.1.1 同链路轮换为
        // nvd(mvd 基类, "PbFirstRequestModel", URL c/f/pb/firstPage 逐字同构);
        // 22.15.5.0 轮换为 k6e(j6e 基类, "PbFirstRequestModel" 同串, convert 位于
        // 内部类 k6e$a, convert(byte[],String) 形状逐字同构);
        // 23.0.0.2/23.0.1.0 轮换为 lbe(kbe 基类取代 j6e/mvd, "PbFirstRequestModel" 同串,
        // URL c/f/pb/firstPage?cmd=309751&format=protobuf 逐字同构, convert 位于
        // 内部类 lbe$a, 内部类基类 hsb); 22.15.5.0 的 k6e 在 23.0.0.2 已同名异义
        // 为 PB 页数据/事件中心类(无 convert)。
        // 诊断实证: gud.b 有流量而 ajd$a.convert 零触发——请求模型是 lud 不是 ajd
        // (ajd 是同构的旧变体, 运行时不走)。mud 是 lud 的兄弟变体(重载/翻页),
        // 22.15.1.1 对应 ovd("PbFullRequestModel", URL c/f/pb/page), 22.15.5.0
        // 对应 l6e(j6e 基类, "PbFullRequestModel" 同串, convert 位于 l6e$a),
        // 23.0.0.2/23.0.1.0 对应 mbe(kbe 基类, "PbFullRequestModel" 同串,
        // URL c/f/pb/page?cmd=309751, convert 位于 mbe$a), 一并挂上。
        // 混淆类名随版本轮换, 漂移时 hookSafely 留痕、功能降级失效
        private val PB_FULL_CONVERTERS = arrayOf(
            // 23.1.1.0 ybe / zbe 分别请求 firstPage / page，转换器仍在内部类 a。
            "com.baidu.tieba.ybe\$a", "com.baidu.tieba.lbe\$a", "com.baidu.tieba.k6e\$a", "com.baidu.tieba.nvd\$a",
            "com.baidu.tieba.lud\$a"
        )
        private val PB_PAGE_CONVERTERS = arrayOf(
            "com.baidu.tieba.zbe\$a", "com.baidu.tieba.mbe\$a", "com.baidu.tieba.l6e\$a", "com.baidu.tieba.ovd\$a",
            "com.baidu.tieba.mud\$a"
        )

        // 旧管道腿(22.14+ 仅承载少量流量, 兼容 12.x~22.13 老宿主全版本主链路):
        private const val PB_HTTP_RESPONSE = "com.baidu.tieba.pb.pb.main.pbPageHttpResponseMessage"
        private const val PB_SOCKET_BASE = "com.baidu.adp.framework.message.SocketResponsedMessage"
        private const val PB_PAGE_REQ = "com.baidu.tieba.pb.PbPageRequestMessage"
        private const val PB_PAGE_CMD = 302001

        // 收藏模型钩点(稳定类名, 2026-12-13 三版本取证): MarkModel 内部 AsyncTask
        private const val MARK_MODEL = "com.baidu.tieba.myCollection.baseEditMark.MarkModel"
        private const val MARK_MODEL_TASK = "com.baidu.tieba.myCollection.baseEditMark.MarkModel\$a"
        private const val MARK_MODEL_RESULT = "com.baidu.tieba.myCollection.baseEditMark.MarkModel\$Result"
        private const val MARK_DATA = "com.baidu.tbadk.baseEditMark.MarkData"

        // "已展示收藏快照"提示进程级单发: 翻页/重试不重复打扰
        private val sReplayToastShown = AtomicBoolean(false)
        private val sEmptySnapshotLogged = AtomicBoolean(false)

        // 回放重入守卫: 重调 convert 会再次进入 after 钩子, 标记位置使
        // 第二次不再触发回放判定(防递归)。get() 在 android.jar 桩里标了可空
        // (同 Fs9Api/CardParamsApi 的 get()!! 口径), 判定点用 == true 兜 null
        private val sInReplay = object : ThreadLocal<Boolean>() {
            override fun initialValue(): Boolean = false
        }
    }

    private val capture = SnapshotCapture(ThreadSnapshotStore)
    private val markAccounts = WeakHashMap<Any, String>()

    override fun hook() {
        SnapshotImages.hook()
        SnapshotSync.hook()
        // 三版 NetMessage 都在发出 HTTP / Socket 前调用 encode(boolean)。此时已设置帖子和翻页参数，
        // firstPage 与 page 共用请求对象，可以在任一响应到达前区分两次打开。
        hookSafely("collect_snapshot", "pb-open") {
            hookBeforeMethod(PB_PAGE_REQ, "encode", Boolean::class.javaPrimitiveType) { param ->
                val request = param.thisObject ?: return@hookBeforeMethod
                if (isEnabled()) snapshotRequestTid(null, request)?.let { capture.begin(it, request) }
            }
        }
        // ---------- 收藏/取消收藏监听(MarkModel$a.doInBackground after) ----------
        // 2026-12-13 上机两轮实证定钩点:
        // 1) 精确签名 findAndHookMethod(MarkModel$a, onPostExecute, MarkModel$Result)
        //    在 LSPatch 注入环境 NoSuchMethodError;
        // 2) 改形状探测 onPostExecute 后注册成功但收藏时零触发(20:30 收藏成功
        //    星标变橙, NetWork 探针同时命中 addstore URL 证请求已发);
        // 3) NetWork 探针的调用栈铁证执行链 = MarkModel$a.doInBackground ←
        //    BdAsyncTask$a.call —— doInBackground 在真实执行链上, onPostExecute
        //    (Titan Interceptable 代理)在 LSPatch 环境未被虚分发到。
        // 定案: hook doInBackground, after 时 param.result 即 Result——与
        // onPostExecute 同构(isSuccess/方向/MarkData 全部可取)。形状探测
        // (Boolean[] 单参)拿到 Method 后 hookMethod, 探测失败留痕降级
        hookSafely("collect_snapshot", "mark-model-post") {
            val taskClass = findClass(MARK_MODEL_TASK)
            // 2026-12-13 上机 dex/运行栈双实证: Titan 重写后 doInBackground 的
            // body 落在混淆方法 b(调用栈 MarkModel$a.b <- MarkModel$a.doInBackground),
            // 运行时 declaredMethods 里可能只有 b 没有 doInBackground 名——
            // 探测条件按"单参数组 + 非桥"圈定 b/doInBackground 两个候选, 数量
            // 必须=1(混名轮换只换字母不换形状); 参数类型放宽(泛型擦除
            // Object[]/Boolean[] 随版本漂移)
            val candidates = taskClass.declaredMethods.filter { method ->
                (method.name == "doInBackground" || method.name == "b") &&
                    method.parameterTypes.size == 1 &&
                    method.parameterTypes[0].isArray &&
                    !method.isSynthetic
            }
            val target = candidates.singleOrNull() ?: throw IllegalStateException(
                "MarkModel\$a doInBackground 形状探测 ${candidates.size} 命中: " +
                    candidates.joinToString { it.name + it.parameterTypes[0].name }
            )
            target.isAccessible = true
            // 只挂 doInBackground: 同一任务的 BdAsyncTask.finish 后续会再次带着
            // 相同 Result 回调; 双钩会重复登记/删除。独立类加载器的猜测未获证据,
            // 且基类钩在同一任务上重复触发的实机证据已证明是冗余路径。
            hookAfterMethod(target) { param ->
                handleMarkPost(param)
            }
            hookBeforeMethod(target) { param ->
                val task = param.thisObject ?: return@hookBeforeMethod
                SnapshotSync.currentAccount()?.let { account ->
                    synchronized(markAccounts) { markAccounts[task] = account }
                }
                if (!isEnabled() || findTaskDirection(task) != true) return@hookBeforeMethod
                val data = markData(task) ?: return@hookBeforeMethod
                val tid = XposedHelpers.callMethod(data, "getThreadId") as? String ?: return@hookBeforeMethod
                capture.beginMark(task, tid.trim())
            }
        }

        // ---------- 诊断探针(2026-12-13 收藏零日志排查, 已取证, 用完摘除) ----------
        // 探针结论沉淀: NetWork.<init>(String) 按收藏 URL 过滤留调用栈——
        // 22.15.5.0 收藏请求执行链 = MarkModel$a.doInBackground ← BdAsyncTask$a.call,
        // doInBackground 内部经 Titan 代理把 body 转移到混淆方法 b;
        // onPostExecute 的 Interceptable 代理在 LSPatch 环境未被虚分发到
        // (收藏成功星标变橙 + addstore URL 命中 + 子类 hook 零触发三重实证)。
        // 最终钩点 = doInBackground after(见上方 mark-model-post)。
        // 探针本体已摘除, 此注释块留作钩点选型证据。

        // ---------- 捕获 + 回放: 新栈转换器(22.14/22.15 首屏主链路) ----------
        // 对照请求和响应的帖子、页码，区分先到的预览与完整页。
        // 类名按版本逐候选探测: 新名在前, 旧宿主自动落到旧名
        hookConverter("pb-full-convert", PB_FULL_CONVERTERS, full = false)
        hookConverter("pb-page-convert", PB_PAGE_CONVERTERS, full = true)

        // ---------- 兼容腿: 旧管道 HTTP ----------
        hookSafely("collect_snapshot", "pb-http-decode") {
            hookAfterMethod(PB_HTTP_RESPONSE, "decodeInBackGround",
                Int::class.javaPrimitiveType, ByteArray::class.java) { param ->
                handleLegacyDecode(param, isSocket = false)
            }
        }

        // ---------- 兼容腿: 旧管道 Socket ----------
        // pbPageSocketResponseMessage 未覆写 decodeInBackGround(从基类继承),
        // hook 基类公共入口按 cmd 过滤; 子类按名 hook 会 NoSuchMethod 被吞
        // (2026-11-25 实证)
        hookSafely("collect_snapshot", "pb-socket-decode") {
            hookAfterMethod(PB_SOCKET_BASE, "decodeInBackGround",
                Int::class.javaPrimitiveType, ByteArray::class.java) { param ->
                handleLegacyDecode(param, isSocket = true)
            }
        }
    }

    private fun hookConverter(tag: String, candidates: Array<String>, full: Boolean) {
        for (name in candidates) {
            val installed = runCatching {
                val converter = XposedHelpers.findClassIfExists(name, sClassLoader) ?: return@runCatching false
                val method = converter.getDeclaredMethod("convert", ByteArray::class.java, String::class.java)
                if (method.returnType != Any::class.java && method.returnType.name != "tbclient.PbPage.PbPageResIdl") {
                    return@runCatching false
                }
                hookAfterMethod(method) { param -> handleFullConvert(param, full) }
                true
            }.onFailure { Logger.log("collect_snapshot: $tag $name 注册失败 -- $it") }.getOrDefault(false)
            if (installed) {
                Logger.log("collect_snapshot: $tag 已注册 $name")
                return
            }
        }
        Logger.log("collect_snapshot: $tag 未找到可用转换器")
    }

    private fun isEnabled(): Boolean = getBoolean("collect_snapshot")

    // ---------- 钩点 A: 收藏/取消收藏成败回调 ----------
    // 取消收藏的删除**不要求功能开启**(快照一致性
    // 优先——快照跟随收藏状态, 即使功能已关也不留孤儿行); 收藏登记要求开启
    // (关闭=停止采集, 数据保留)。
    @Synchronized
    private fun handleMarkPost(param: XC_MethodHook.MethodHookParam) {
        runCatching {
            val result = param.result ?: return
            if (result.javaClass.name != MARK_MODEL_RESULT) {
                Logger.log("诊断mark: result类型=${result.javaClass.name}")
                return
            }
            val success = XposedHelpers.callMethod(result, "isSuccess") as? Boolean ?: run {
                Logger.log("诊断mark: isSuccess=null")
                return
            }
            // task.b(boolean)=操作方向(三版本一致的混淆字段); 形状探测: 该字段
            // 唯一 boolean 实例字段, 漂移时取不到即放弃(不误删/误登记)
            val task = param.thisObject ?: run {
                Logger.log("诊断mark: task=null")
                return
            }
            val direction = findTaskDirection(task) ?: run {
                Logger.log("诊断mark: direction 探测失败 taskFields=" +
                    task.javaClass.declaredFields.joinToString { it.type.name })
                return
            }
            val markData = markData(task) ?: run {
                Logger.log("诊断mark: markData=null")
                return
            }
            val tid = (XposedHelpers.callMethod(markData, "getThreadId") as? String)
                ?.trim()?.takeIf { it.isNotEmpty() && it != "0" } ?: run {
                Logger.log("诊断mark: tid 空")
                return
            }
            if (!success) return
            val account = synchronized(markAccounts) { markAccounts.remove(task) }
            if (account != SnapshotSync.currentAccount()) return
            if (direction) {
                // 宿主收藏成功后可能不会再发首屏请求，优先保存刚展示的内容。
                if (!isEnabled()) return
                val title = (XposedHelpers.callMethod(markData, "getTitle") as? String) ?: ""
                val markPid = runCatching { XposedHelpers.callMethod(markData, "getPostId") as? String }
                    .getOrNull()?.toLongOrNull()?.takeIf { it > 0 } ?: 0L
                val result = capture.mark(tid, title, markPid, task, account)
                Logger.log("收藏快照登记 tid=$tid result=$result")
                if (result == Registration.SAVED || result == Registration.EXISTING) SnapshotImages.schedule(tid)
            } else {
                // 取消收藏成功: 无论开关状态都删除对应快照(一致性)
                if (capture.cancel(tid, account)) {
                    Logger.log("取消收藏删除快照 tid=$tid")
                }
            }
        }.onFailure {
            Logger.log("收藏钩点处理失败: $it")
        }
    }

    // 三版 Task.d 为 synthetic 外部引用，MarkModel.b 为 MarkData，分别按唯一实例字段类型查找。
    private fun markData(task: Any): Any? {
        val outer = task.javaClass.declaredFields.single {
            !Modifier.isStatic(it.modifiers) && it.type.name == MARK_MODEL
        }.apply { isAccessible = true }.get(task) ?: return null
        return outer.javaClass.declaredFields.single {
            !Modifier.isStatic(it.modifiers) && !it.isSynthetic && it.type.name == MARK_DATA
        }.apply { isAccessible = true }.get(outer)
    }

    // MarkModel$a 的方向字段: 单 boolean 实例字段(排除 synthetic this$0 等
    // 引用类型)。三版本同名 `b`, 用类型探测而非硬编码混淆名
    private fun findTaskDirection(task: Any): Boolean? {
        return runCatching {
            val fields = task.javaClass.declaredFields.filter {
                it.type == Boolean::class.javaPrimitiveType && !it.isSynthetic
            }
            if (fields.size != 1) return null
            fields[0].isAccessible = true
            fields[0].getBoolean(task)
        }.getOrNull()
    }

    // 三版 PbList → JSON → PbPage 均透传 error.errorno 和 data.page.current_page
    // (gbe/f6e/ivd，页码转换 dri/zfi/s3i)。仅跳过明确成功的非首页，
    // 缺字段、转换失败和错误响应仍走原始字节路径，保留首屏及回放判定。
    private fun isSuccessfulLaterPage(result: Any?): Boolean = runCatching {
        if (result == null) return false
        val data = XposedHelpers.getObjectField(result, "data") ?: return false
        val page = XposedHelpers.getObjectField(data, "page") ?: return false
        val number = XposedHelpers.getObjectField(page, "current_page") as? Int ?: return false
        if (number <= 1) return false
        val error = XposedHelpers.getObjectField(result, "error") ?: return false
        XposedHelpers.getObjectField(error, "errorno") == 0
    }.getOrDefault(false)

    private fun handleFullConvert(param: XC_MethodHook.MethodHookParam, full: Boolean) {
        if (sInReplay.get() == true || !isEnabled() || param.throwable != null) return
        runCatching {
            val rawBytes = param.args[0] as? ByteArray ?: return
            if (rawBytes.isEmpty() || isSuccessfulLaterPage(param.result)) return
            // 转换失败时仍可能拿到只有 error 头的删帖响应，回放判定先读原始头。
            val idl = parsePbList(rawBytes)
            if (idl == null) {
                // parse 失败(类漂移/响应形状变化): 既不是成功也不是错误,
                // 放行宿主原结果, 不捕获也不回放——回放判定依赖 errorno,
                // 误判会把正常翻页响应配错快照
                return
            }
            val errorno = peekErrorno(idl) ?: return
            val data = XposedHelpers.getObjectField(idl, "data")
            val thread = XposedHelpers.getObjectField(data, "thread")
            val replay = shouldReplaySnapshot(errorno, thread)
            if (!replay && (errorno != 0 || param.result == null)) return
            val request = pageRequest(param.thisObject)
            val tid = snapshotRequestTid(data, request) ?: return
            if (replay) {
                replayIfNeeded(param, errorno, tid)
            } else if (threadId(thread) == tid) {
                captureFirstPage(tid, param.result, request, rawBytes, full, idl)
            }
        }.onFailure {
            Logger.log("快照钩点处理失败(full): $it")
        }
    }

    private fun parsePbList(bytes: ByteArray): Any? = parseSnapshot(bytes, LIST_RESPONSE)

    // errorno 取自已 parse 的 PbListResIdl: error 缺失(部分响应无 error 字段)
    // 视为成功; errorno 字段缺失同样按 0(wire 默认值语义)
    private fun peekErrorno(idl: Any): Int? {
        return runCatching {
            val error = XposedHelpers.getObjectField(idl, "error") ?: return 0
            (XposedHelpers.getObjectField(error, "errorno") as? Int) ?: 0
        }.getOrNull()
    }

    // 三版首屏/完整页转换器各持有所属模型，基类 kbe/j6e/mvd 唯一 HttpMessage
    // 来自 NetMessage.getHttpMessage()，其中 setExtra(this) 保存了原始 PbPageRequestMessage。
    // 按类型取字段，避免依赖混淆名及 synthetic 外部引用的字段名。
    private fun pageRequest(converter: Any): Any? = runCatching {
        val model = getObjectField(converter, converter.javaClass.name.substringBeforeLast('$')) ?: return null
        val message = getObjectField(model, "com.baidu.adp.framework.message.HttpMessage") ?: return null
        XposedHelpers.callMethod(message, "getExtra")?.takeIf { it.javaClass.name == PB_PAGE_REQ }
    }.getOrNull()

    private fun captureFirstPage(
        tid: String, response: Any?, request: Any?, bytes: ByteArray, full: Boolean, rawResponse: Any? = response
    ) {
        if (!isEnabled()) return
        if (capture.capture(tid, response, request, bytes, full, rawResponse)) {
            Logger.log("收藏快照补全 tid=$tid size=${bytes.size}")
            SnapshotImages.schedule(tid)
        } else if (XposedHelpers.getObjectField(snapshotThread(response, tid), "collect_status") == 1 &&
            ThreadSnapshotStore.contains(tid)) {
            // 旧快照和下载中断的收藏，在再次打开时用已定格的正文补图。
            SnapshotImages.schedule(tid)
        }
    }

    private fun preparePictures(response: Any, tid: String): Boolean = runCatching {
        val keys = ThreadSnapshotStore.imageKeys(tid)
        val linked = linkSnapshotPictures(response, tid, keys)
        SnapshotImages.schedule(tid)
        linked > 0
    }.onFailure { Logger.log("快照图片关联失败 tid=$tid: $it") }.getOrDefault(false)

    private fun replayableSnapshot(tid: String): ThreadSnapshotStore.Snapshot? {
        val snapshot = ThreadSnapshotStore.get(tid) ?: return null
        if (snapshot.data.isNotEmpty()) return snapshot
        if (sEmptySnapshotLogged.compareAndSet(false, true)) {
            Logger.log("快照无法回放 tid=$tid：仅有收藏占位，未保存首屏内容")
        }
        return null
    }

    private fun replayIfNeeded(param: XC_MethodHook.MethodHookParam, errorno: Int, tid: String) {
        if (!isEnabled()) return
        val snapshot = replayableSnapshot(tid) ?: return
        runCatching {
            sInReplay.set(true)
            try {
                var result = param.method.invoke(param.thisObject, snapshot.data, param.args[1])
                // 老库或备份也可能直接保存 PbPageResIdl，两种格式的 thread/page 标签不同。
                val thread = snapshotThread(result, tid) ?: run {
                    result = parseSnapshot(snapshot.data, PAGE_RESPONSE)
                    snapshotThread(result, tid) ?: return
                }
                restoreSnapshotMark(thread, snapshot.markPid)
                preparePictures(result ?: return, tid)
                param.result = result
            } finally {
                sInReplay.set(false)
            }
            if (sReplayToastShown.compareAndSet(false, true)) {
                runOnUiThread {
                    TbToast.showTbToast("帖子已失效，已展示收藏快照", TbToast.LENGTH_LONG)
                }
            }
            Logger.log("快照回放(full) tid=$tid srvErr=$errorno size=${snapshot.data.size}")
        }.onFailure { tr ->
            // 重调失败: 保留宿主原解析结果(错误流程), 仅留痕
            Logger.log("快照回放失败(full) tid=$tid: $tr")
        }
    }

    // ---------- 兼容腿: 旧管道 decode(cmd 302001) ----------
    // 形状与主链路一致: 收藏记账驱动的定向落库/回放, 数据形状同为 PbPageResIdl。
    // 22.14+ 首屏不走此链, 但 12.x~22.13 老宿主全靠它
    @Synchronized
    private fun handleLegacyDecode(param: XC_MethodHook.MethodHookParam, isSocket: Boolean) {
        if (sInReplay.get() == true || param.throwable != null) return
        runCatching {
            val cmd = (param.args[0] as? Int) ?: return
            if (cmd != PB_PAGE_CMD || !isEnabled()) return
            val msg = param.thisObject ?: return
            if (isSocket && msg.javaClass.name != "com.baidu.tieba.pb.pb.main.pbPageSocketResponseMessage") return
            val original = XposedHelpers.callMethod(msg, "getOrginalMessage") ?: return
            val req = XposedHelpers.callMethod(original, "getExtra") ?: return
            if (req.javaClass.name != PB_PAGE_REQ) return
            if (!isSnapshotFirstPage(XposedHelpers.callMethod(req, "getPn"))) return
            val rawBytes = param.args[1] as? ByteArray ?: return
            val kz = XposedHelpers.callMethod(req, "get_kz") as? Long ?: return
            if (kz <= 0) return
            val tid = kz.toString()
            val error = XposedHelpers.callMethod(msg, "getError") as? Int ?: return
            val response = parseSnapshot(rawBytes, PAGE_RESPONSE)
            val data = XposedHelpers.getObjectField(response, "data")
            val responseThread = XposedHelpers.getObjectField(data, "thread")
            if (shouldReplaySnapshot(error, responseThread)) {
                if (!isFirstPageData(data)) return
                val responseTid = threadId(responseThread)
                if (responseTid != null && responseTid != tid) return
                val snapshot = replayableSnapshot(tid) ?: return
                val saved = parseSavedSnapshot(tid, snapshot.data) ?: return
                val replayBytes = legacyReplayBytes(tid, snapshot.data, saved, ::convertSavedList, ::preparePictures)
                    ?: return
                sInReplay.set(true)
                try {
                    if (!restoreLegacyResponse(msg, cmd, replayBytes, isSocket, snapshot.markPid)) return
                } finally {
                    sInReplay.set(false)
                }
                if (sReplayToastShown.compareAndSet(false, true)) {
                    runOnUiThread {
                        TbToast.showTbToast("帖子已失效，已展示收藏快照", TbToast.LENGTH_LONG)
                    }
                }
                Logger.log("快照回放(legacy) tid=$tid socket=$isSocket size=${snapshot.data.size}")
            } else if (error == 0) {
                XposedHelpers.callMethod(msg, "getPbData") ?: return
                captureFirstPage(tid, response, req, rawBytes, full = true)
            }
        }.onFailure {
            Logger.log("快照钩点处理失败(legacy socket=$isSocket): $it")
        }
    }
}

private const val LIST_RESPONSE = "tbclient.PbList.PbListResIdl"
private const val PAGE_RESPONSE = "tbclient.PbPage.PbPageResIdl"

// 23.1.1.0 / 23.0.1.0 / 22.15.5.0 / 22.15.1.1 的首屏转换器分别调用 sbe / gbe / f6e / ivd。
// 仅选静态 (PbListResIdl, int) -> PbPageResIdl，排除其它版本复用同名类的情形。
private val listAdapter by lazy {
    listOf("sbe", "gbe", "f6e", "ivd").firstNotNullOfOrNull { name ->
        runCatching {
            findClass("com.baidu.tieba.$name").declaredMethods.singleOrNull { method ->
                val types = method.parameterTypes
                Modifier.isStatic(method.modifiers) && method.returnType.name == PAGE_RESPONSE &&
                    types.size == 2 && types[0].name == LIST_RESPONSE && types[1] == Int::class.javaPrimitiveType
            }
        }.getOrNull()
    }
}

private fun convertSavedList(response: Any): Any? {
    if (response.javaClass.name == PAGE_RESPONSE) return response
    // 3 为初次打开。1、2 是翻页，宿主会跳过首楼注入。
    return listAdapter?.invoke(null, response, 3)
}

internal fun legacyReplayBytes(
    tid: String, original: ByteArray, saved: Any, convert: (Any) -> Any?, link: (Any, String) -> Boolean
): ByteArray? {
    val page = convert(saved) ?: return null
    snapshotThread(page, tid) ?: return null
    val linked = link(page, tid)
    if (page === saved && !linked) return original
    // 旧解码器只接受 PbPage 字节，转换后即使没有图片也要重新编码。
    return XposedHelpers.callMethod(page, "toByteArray") as? ByteArray
}

private val wireConstructor by lazy {
    runCatching {
        findClass("com.squareup.wire.Wire").getDeclaredConstructor(arrayOf<Class<*>>().javaClass)
    }.getOrNull()
}

private fun parseSnapshot(bytes: ByteArray, type: String): Any? = runCatching {
    val wire = wireConstructor?.newInstance(arrayOf<Class<*>>()) ?: return null
    XposedHelpers.callMethod(wire, "parseFrom", bytes, findClass(type))
}.getOrNull()

internal fun parseSavedSnapshot(tid: String, bytes: ByteArray): Any? =
    parseSnapshot(bytes, LIST_RESPONSE)?.takeIf { snapshotThread(it, tid) != null }
        ?: parseSnapshot(bytes, PAGE_RESPONSE)?.takeIf { snapshotThread(it, tid) != null }

internal fun validImportedSnapshot(tid: String, bytes: ByteArray): Boolean = parseSavedSnapshot(tid, bytes) != null

internal fun isSnapshotFirstPage(number: Any?): Boolean = number == null || number == 0 || number == 1

// 三版 PbFloorModel 将 110009 转成成功继续处理，其他业务错误同样交还宿主。
internal fun shouldReplaySnapshot(errorno: Int, thread: Any?): Boolean =
    errorno == 4 || (errorno == 0 && isDeletedThread(thread))

// 三版首屏转换会把 first_floor 放入 first_floor_post 和 post_list；旧管道也可单列 first_floor。
// 只给实际可展示的同帖首屏评分，避免只有标题或后续楼层的响应占用永久快照。
internal fun snapshotReplyCount(response: Any?, tid: String): Int? {
    val thread = snapshotThread(response, tid) ?: return null
    val data = XposedHelpers.getObjectField(response, "data")
    val posts = (XposedHelpers.getObjectField(data, "post_list") as? List<*>).orEmpty()
    val firstId = XposedHelpers.getObjectField(thread, "first_post_id") as? Long
    fun isFirst(post: Any?): Boolean {
        val id = XposedHelpers.getObjectField(post, "id") as? Long ?: return false
        if (id <= 0) return false
        if (firstId != null && firstId > 0) return id == firstId
        return XposedHelpers.getObjectField(post, "floor") == 1
    }
    val first = XposedHelpers.getObjectField(data, "first_floor_post")?.takeIf(::isFirst)
        ?: XposedHelpers.getObjectField(data, "first_floor")?.takeIf(::isFirst)
        ?: posts.firstOrNull(::isFirst) ?: return null
    val hasContent = listOf("content", "pic_content", "no_pic_content", "arr_video").any { name ->
        !(XposedHelpers.getObjectField(first, name) as? List<*>).isNullOrEmpty()
    }
    if (!hasContent && XposedHelpers.getObjectField(first, "video_info") == null) return null
    return posts.count { it != null && !isFirst(it) }
}

// 仅修改快照新解析出的对象。旧备份没有独立楼层 ID，沿用原响应中的位置。
internal fun restoreSnapshotMark(thread: Any, markPid: Long) {
    XposedHelpers.setObjectField(thread, "collect_status", 1)
    if (markPid > 0) XposedHelpers.setObjectField(thread, "collect_mark_pid", markPid.toString())
}

// 请求模型管理器为 firstPage 和 page 传入同一份 HttpMessage。只允许同一次打开中
// 内容更全的结果补写预览，后续重开同一 tid 仍保留收藏时的快照。
internal class SnapshotCapture(
    private val writer: SnapshotWriter,
    private val byteLimit: Int = 8 * 1024 * 1024
) {
    private class Opening(val tid: String, val identified: Boolean)

    private class Page(val bytes: ByteArray, val replies: Int, val full: Boolean) {
        var saved = false

        fun accepts(replyCount: Int, fullPage: Boolean): Boolean =
            replyCount > replies || (replyCount == replies && fullPage && !full)
    }

    private val current = LinkedHashMap<String, Opening>()
    private val requests = WeakHashMap<Any, Opening>()
    private val marks = WeakHashMap<Any, Opening>()
    private val pages = LinkedHashMap<Opening, Page>()
    private data class FailedMark(val pid: Long, val account: String?)
    private val failedMarks = LinkedHashMap<String, FailedMark>()

    // encode 可能在主线程执行，登记请求只拿短锁，不能等待大包备份或数据库写入。
    fun begin(tid: String, request: Any) {
        synchronized(current) { opening(tid, request) }
    }

    private fun opening(tid: String, request: Any?): Opening {
        if (request != null) requests[request]?.let { return it }
        current.remove(tid)
        if (current.size >= 256) current.remove(current.keys.first())
        val opened = Opening(tid, request != null)
        current[tid] = opened
        if (request != null) requests[request] = opened
        return opened
    }

    // 收藏网络请求返回前可能已重开同一帖子，按任务保留点击时的首屏归属。
    @Synchronized
    fun beginMark(task: Any, tid: String) {
        synchronized(current) { current[tid] }?.let { marks[task] = it }
    }

    @Synchronized
    fun mark(tid: String, title: String, markPid: Long, task: Any? = null, account: String? = null): Registration {
        val bound = task?.let { marks.remove(it) }
        val session = bound?.takeIf { it.tid == tid } ?: synchronized(current) { current[tid] }
        val page = pages[session]
        val result = writer.register(tid, title, markPid, page?.bytes ?: ByteArray(0), account)
        failedMarks.remove(tid)
        if (result == Registration.FAILED) {
            if (failedMarks.size >= 256) failedMarks.remove(failedMarks.keys.first())
            failedMarks[tid] = FailedMark(markPid, account)
        } else if (result == Registration.SAVED) {
            page?.saved = true
        }
        return result
    }

    @Synchronized
    fun cancel(tid: String, account: String? = null): Boolean {
        failedMarks.remove(tid)
        pages.forEach { (opening, page) -> if (opening.tid == tid) page.saved = false }
        return writer.delete(tid, account)
    }

    @Synchronized
    fun capture(
        tid: String, response: Any?, request: Any?, bytes: ByteArray, full: Boolean, rawResponse: Any? = response
    ): Boolean {
        val session = synchronized(current) {
            // 无请求对象时只能采用响应自身的 tid，不能冒充已经登记的请求。
            if (request == null && current[tid]?.identified == true) return false
            val opened = opening(tid, request)
            if (opened !== current[tid]) return false
            opened
        }
        if (bytes.isEmpty()) return false
        val replies = snapshotReplyCount(response, tid) ?: return false
        val previous = pages[session]
        val retained = previous?.takeUnless { it.accepts(replies, full) }
        val retry = failedMarks[tid]
        if (retained != null && retry == null) return false
        val saved = if (retry != null) {
            val thread = snapshotThread(response, tid)
            val title = XposedHelpers.getObjectField(thread, "title") as? String ?: ""
            val result = writer.register(tid, title, retry.pid, retained?.bytes ?: bytes, retry.account)
            if (result != Registration.FAILED) failedMarks.remove(tid)
            result == Registration.SAVED
        } else {
            val preview = previous?.takeIf { it.saved }?.bytes
            // 补图按落库的原始响应取 URL，清理时也用同一份数据，避免宿主转换丢字段。
            val keys = if (preview == null) emptySet() else buildSet {
                snapshotPictures(rawResponse ?: return false) { _, picture -> add(picture.key) }
            }
            writer.complete(tid, bytes, preview, keys)
        }
        if (retained != null) {
            retained.saved = saved
            return saved
        }
        pages.remove(session)
        if (bytes.size <= byteLimit) {
            while (pages.size >= 4 || pages.values.sumOf { it.bytes.size } + bytes.size > byteLimit) {
                pages.remove(pages.keys.first())
            }
            pages[session] = Page(bytes.copyOf(), replies, full).also { it.saved = saved }
        }
        return saved
    }
}

private fun threadId(thread: Any?): String? =
    (XposedHelpers.getObjectField(thread, "id") as? Long)?.takeIf { it > 0 }?.toString()

// 旧版 ThreadInfo 可能没有删除标志，仍可按 errorno 判断。
private fun isDeletedThread(thread: Any?): Boolean = runCatching {
    XposedHelpers.getObjectField(thread, "is_deleted") == 1
}.getOrDefault(false)

private fun isFirstPageData(data: Any?): Boolean {
    val page = XposedHelpers.getObjectField(data, "page")
    return isSnapshotFirstPage(XposedHelpers.getObjectField(page, "current_page"))
}

internal fun snapshotRequestTid(data: Any?, request: Any?): String? {
    if (!isFirstPageData(data)) return null
    val responseTid = threadId(XposedHelpers.getObjectField(data, "thread"))
    if (request == null) return responseTid
    val pn = XposedHelpers.callMethod(request, "getPn")
    if (!isSnapshotFirstPage(pn)) return null
    // 错误响应可能没有页码，翻页请求也可能只带楼层游标。三版 PbFloorModel
    // 初次打开用 3，收藏定位用 4，其他定位用 6（K1/I1）。
    val updateType = XposedHelpers.callMethod(request, "getUpdateType")
    if (updateType == 1 || updateType == 2) return null
    if (pn == null && updateType != 3 && updateType != 4 && updateType != 6) return null
    val kz = XposedHelpers.callMethod(request, "get_kz") as? Long ?: return null
    if (kz <= 0) return responseTid
    val requestTid = kz.toString()
    return requestTid.takeIf { responseTid == null || responseTid == it }
}

internal fun snapshotThread(response: Any?, tid: String): Any? {
    val error = XposedHelpers.getObjectField(response, "error")
    val code = XposedHelpers.getObjectField(error, "errorno")
    if (code != null && code != 0) return null
    val data = XposedHelpers.getObjectField(response, "data") ?: return null
    if (!isFirstPageData(data)) return null
    val thread = XposedHelpers.getObjectField(data, "thread") ?: return null
    return thread.takeIf { threadId(it) == tid && !isDeletedThread(it) }
}

internal fun restoreLegacyResponse(
    message: Any, cmd: Int, bytes: ByteArray, socket: Boolean, markPid: Long? = null
): Boolean {
    val type = message.javaClass
    val candidate = if (socket) type.getConstructor().newInstance()
        else type.getConstructor(Int::class.javaPrimitiveType).newInstance(cmd)
    type.getMethod("decodeInBackGround", Int::class.javaPrimitiveType, ByteArray::class.java)
        .invoke(candidate, cmd, bytes)
    if (XposedHelpers.callMethod(candidate, "getError") != 0) return false
    val pbData = XposedHelpers.callMethod(candidate, "getPbData") ?: return false
    if (markPid != null) {
        // 旧管道此时已经把 ThreadInfo 解析成业务对象，三版 wbd/u7d/lxc 均持有唯一 ThreadData。
        val thread = getObjectField(pbData, "com.baidu.tbadk.core.data.ThreadData") ?: return false
        XposedHelpers.callMethod(thread, "setIsMarked", 1)
        if (markPid > 0) XposedHelpers.callMethod(thread, "setMarkID", markPid.toString())
    }

    val fields = mutableListOf("pbData", "mAppealInfo", "mErrorString")
    if (socket) fields.add("decodeData")
    fields.add("mError")
    val changes = fields.map { name ->
        val field = XposedHelpers.findField(type, name)
        field to field.get(candidate)
    }
    changes.forEach { (field, value) -> field.set(message, value) }
    return true
}
