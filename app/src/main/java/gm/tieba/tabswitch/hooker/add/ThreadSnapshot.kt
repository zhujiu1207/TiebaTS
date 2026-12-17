package gm.tieba.tabswitch.hooker.add

import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.XposedContext.Companion.findClass
import gm.tieba.tabswitch.XposedContext.Companion.hookAfterMethod
import gm.tieba.tabswitch.XposedContext.Companion.runOnUiThread
import gm.tieba.tabswitch.bridge.XC_MethodHook
import gm.tieba.tabswitch.bridge.XposedHelpers
import gm.tieba.tabswitch.dao.Preferences.getBoolean
import gm.tieba.tabswitch.dao.ThreadSnapshotStore
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.hookSafely
import gm.tieba.tabswitch.util.Logger
import gm.tieba.tabswitch.widget.TbToast
import java.util.concurrent.atomic.AtomicBoolean

// 帖子收藏快照: 功能开启后, 用户**收藏帖子成功**时把该帖 PbPage 首屏响应的
// 完整原始字节落入 ThreadSnapshotStore(CollectionSnapshot.db); 帖子被删/失效后
// 再次打开时, 宿主响应 error!=0, 此时用快照字节重走宿主自己的解析转换管线——
// "旧帖还能看"只是数据来源从网络换成本地。**取消收藏成功时删除对应快照行**,
// 快照始终跟随收藏状态。
//
// 与旧版"帖子浏览缓存"的差异: 旧版按浏览自动落库+容量淘汰(数据是浏览痕迹);
// 新版完全由收藏动作驱动(数据是用户主动筛选), 永不自动删, 开关关闭保留数据,
// 并提供导出/恢复(见 TSPreference 帖子收藏快照行的行内按钮)。
//
// 收藏/取消收藏钩点(宿主锚点, 2026-12-13 三版本反编译取证 + dex 层方法名取证):
// com.baidu.tieba.myCollection.baseEditMark.MarkModel(稳定类名未混淆,
// 22.14/22.15.1.1/22.15.5.0 三版逐行同构)的内部 AsyncTask `MarkModel$a`:
// - 三版 DEX 均有 b/doInBackground 与 c/onPostExecute，实际只挂后台任务的非桥接实现；
// - Task 字段 b(boolean, 混淆名但三版一致)= 操作方向: true=addstore(收藏),
//   false=rmstore(取消), doInBackground 内 MARK_ADDSTORE "c/c/post/addstore" /
//   MARK_DELSTORE "c/c/post/rmstore" 分支实证;
// - MarkModel 字段 b(MarkData, com.baidu.tbadk.baseEditMark.MarkData) 经
//   getThreadId()(String)/getTitle()(String) 取 tid 与标题, getter 稳定名;
// - Result 类型 = MarkModel$Result 嵌套类, isSuccess() boolean 稳定名;
// - 形状探测而非硬编码混淆字段名: task 单 boolean 字段 + model 字段类型名校验,
//   漂移时 hookSafely 留痕、功能降级失效。
// 一期边界: "我的收藏"管理页批量取消收藏走另一条请求链, 不在本钩点覆盖内;
// Pb 页底栏收藏/取消(本钩点)是主路径, 与参考项目 ForbidAd4TieBa 同范围。
//
// 捕获机制: 收藏成功 → pendingTid 记账 → 该 tid 的下一条成功首屏响应补全占位行。
// 收藏时帖子页从未成功加载的边界: put 空数据占位行, 后续成功响应补全
// (captureFull 对占位行放行); 回放时 data 空的占位行视为无快照放行原错误流程。
//
// 回放机制(沿旧版): convert 的 after 钩子里, 响应 error!=0 且本地有该帖**非空**
// 快照 → 直接对同一 converter 以快照字节重调 convert。快照存的就是 PbListResIdl
// 完整响应字节(含 error 头)，只接受同帖的成功首屏结果。
//
// 快照语义: **收藏时刻的首屏定格, 后续响应不覆盖**——回放展示"收藏那一刻"
// 的内容。所有版本统一; 占位行在后续成功响应时补全(仅当库中 data 为空)。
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
        // 23.0.0.2 轮换为 lbe(kbe 基类取代 j6e/mvd, "PbFirstRequestModel" 同串,
        // URL c/f/pb/firstPage?cmd=309751&format=protobuf 逐字同构, convert 位于
        // 内部类 lbe$a, 内部类基类 hsb); 22.15.5.0 的 k6e 在 23.0.0.2 已同名异义
        // 为 PB 页数据/事件中心类(无 convert)。
        // 诊断实证: gud.b 有流量而 ajd$a.convert 零触发——请求模型是 lud 不是 ajd
        // (ajd 是同构的旧变体, 运行时不走)。mud 是 lud 的兄弟变体(重载/翻页),
        // 22.15.1.1 对应 ovd("PbFullRequestModel", URL c/f/pb/page), 22.15.5.0
        // 对应 l6e(j6e 基类, "PbFullRequestModel" 同串, convert 位于 l6e$a),
        // 23.0.0.2 对应 mbe(kbe 基类, "PbFullRequestModel" 同串,
        // URL c/f/pb/page?cmd=309751, convert 位于 mbe$a), 一并挂上。
        // 混淆类名随版本轮换, 漂移时 hookSafely 留痕、功能降级失效
        private val PB_FULL_CONVERTERS = arrayOf(
            "com.baidu.tieba.lbe\$a", "com.baidu.tieba.k6e\$a", "com.baidu.tieba.nvd\$a",
            "com.baidu.tieba.lud\$a"
        )
        private val PB_PAGE_CONVERTERS = arrayOf(
            "com.baidu.tieba.mbe\$a", "com.baidu.tieba.l6e\$a", "com.baidu.tieba.ovd\$a",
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

        // 回放重入守卫: 重调 convert 会再次进入 after 钩子, 标记位置使
        // 第二次不再触发回放判定(防递归)。get() 在 android.jar 桩里标了可空
        // (同 Fs9Api/CardParamsApi 的 get()!! 口径), 判定点用 == true 兜 null
        private val sInReplay = object : ThreadLocal<Boolean>() {
            override fun initialValue(): Boolean = false
        }

        // 收藏后待捕获记账按 tid 独立跟踪, 避免快速连续收藏时后一个 tid 覆盖前一个。
        private val sPendingCaptureTids = LinkedHashSet<String>()

        private fun rememberPendingCapture(tid: String) {
            if (sPendingCaptureTids.size >= 256 && tid !in sPendingCaptureTids) {
                sPendingCaptureTids.remove(sPendingCaptureTids.first())
            }
            sPendingCaptureTids.add(tid)
        }
    }

    override fun hook() {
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
        // tid/标题均从响应体 data.thread 字段直取(proto 公开字段无 getter,
        // 见 captureFull), 不依赖内部类的 synthetic 外部引用字段。
        // 类名按版本逐候选探测: 新名在前, 旧宿主自动落到旧名
        hookConverter("pb-full-convert", PB_FULL_CONVERTERS)
        hookConverter("pb-page-convert", PB_PAGE_CONVERTERS)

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

    private fun hookConverter(tag: String, candidates: Array<String>) {
        for (name in candidates) {
            val installed = runCatching {
                val converter = XposedHelpers.findClassIfExists(name, sClassLoader) ?: return@runCatching false
                val method = converter.getDeclaredMethod("convert", ByteArray::class.java, String::class.java)
                if (method.returnType != Any::class.java && method.returnType.name != "tbclient.PbPage.PbPageResIdl") {
                    return@runCatching false
                }
                hookAfterMethod(method, ::handleFullConvert)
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
            // MarkModel(Task).d = 外部 MarkModel 引用(jadx 22.15.5.0 L86: Task 字段
            // a=NetWork, b=方向boolean, c=yyc 响应解析器, d=synthetic 外部引用),
            // 外层 MarkModel.b(MarkData)=收藏条目数据(L33)。按类型探测而非硬编码
            // 字段名: Task 的非静态引用字段中唯一类型名==MarkModel 的即外层引用;
            // (2026-12-13 上机实证: 硬编码 getObjectField(task,"c") 取到 yyc,
            // 再取其 "b" 得 String → markData类型=java.lang.String)
            val taskFields = task.javaClass.declaredFields
            // d 字段是 javac 生成的外部引用(this$0), isSynthetic=true 是常态——
            // 不能排除 synthetic; 按类型名唯一性锁定即可(单 MarkModel 类型引用)
            val outerField = taskFields.filter {
                !it.type.isPrimitive && it.type.name == MARK_MODEL
            }.singleOrNull() ?: run {
                Logger.log("诊断mark: 外层引用字段探测失败 fields=" +
                    taskFields.joinToString { it.name + ":" + it.type.name })
                return
            }
            outerField.isAccessible = true
            val outer = outerField.get(task) ?: run {
                Logger.log("诊断mark: outerModel=null")
                return
            }
            val markDataField = outer.javaClass.declaredFields.filter {
                !it.isSynthetic && it.type.name == MARK_DATA
            }.singleOrNull() ?: run {
                Logger.log("诊断mark: markData字段探测失败 outerFields=" +
                    outer.javaClass.declaredFields.joinToString { it.name + ":" + it.type.name })
                return
            }
            markDataField.isAccessible = true
            val markData = markDataField.get(outer) ?: run {
                Logger.log("诊断mark: markData=null")
                return
            }
            val tid = (XposedHelpers.callMethod(markData, "getThreadId") as? String)
                ?.trim()?.takeIf { it.isNotEmpty() && it != "0" } ?: run {
                Logger.log("诊断mark: tid 空")
                return
            }
            if (!success) return
            if (direction) {
                // 收藏成功: 功能开启才登记(占位行), 记账待捕获
                if (!isEnabled()) return
                val title = (XposedHelpers.callMethod(markData, "getTitle") as? String) ?: ""
                val existing = ThreadSnapshotStore.dataSize(tid)
                if (existing == null) {
                    rememberPendingCapture(tid)
                    if (ThreadSnapshotStore.put(tid, title, ByteArray(0))) {
                        Logger.log("收藏登记(占位) tid=$tid")
                    }
                } else if (existing == 0) {
                    rememberPendingCapture(tid)
                } else {
                    Logger.log("收藏已有快照 tid=$tid 跳过登记")
                    sPendingCaptureTids.remove(tid)
                }
            } else {
                // 取消收藏成功: 无论开关状态都删除对应快照(一致性)
                sPendingCaptureTids.remove(tid)
                if (ThreadSnapshotStore.delete(tid)) {
                    Logger.log("取消收藏删除快照 tid=$tid")
                }
            }
        }.onFailure {
            Logger.log("收藏钩点处理失败: $it")
        }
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

    // ---------- 新栈钩点: k6e$a/nvd$a/lud$a、l6e$a/ovd$a/mud$a.convert ----------
    private fun handleFullConvert(param: XC_MethodHook.MethodHookParam) {
        if (sInReplay.get() == true || !isEnabled() || param.throwable != null) return
        runCatching {
            val rawBytes = param.args[0] as? ByteArray ?: return
            if (rawBytes.isEmpty()) return
            // parse 一次双用: errorno 判定(捕获 vs 回放) + 捕获路径的 tid/标题
            // 提取, 避免整包响应二次 parse(单帖响应百 KB 级)
            val idl = parsePbList(rawBytes)
            if (idl == null) {
                // parse 失败(类漂移/响应形状变化): 既不是成功也不是错误,
                // 放行宿主原结果, 不捕获也不回放——回放判定依赖 errorno,
                // 误判会把正常翻页响应配错快照
                return
            }
            val data = XposedHelpers.getObjectField(idl, "data") ?: return
            val page = XposedHelpers.getObjectField(data, "page")
            if (!isSnapshotFirstPage(XposedHelpers.getObjectField(page, "current_page"))) return
            val errorno = peekErrorno(idl) ?: return
            if (errorno == 0) {
                captureFull(rawBytes, idl)
            } else {
                replayIfNeeded(param, errorno, idl)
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

    // 捕获: 收藏驱动的定向落库。**仅当该 tid 在待捕获记账中**(收藏成功后宿主
    // 刷新收藏态/翻页产生的该 tid 成功响应)才落库——浏览过的普通帖子不再自动
    // 保存(与旧版"浏览即缓存"的根本区别)。占位行(size=0)在成功响应时补全。
    // tid 从响应体 data.thread.id 取(proto 字段直读, 无 getter——
    // ThreadInfo#getId 不存在, XposedHelpers.getObjectField 走字段); 标题同源。
    // 响应体是 tid 的权威来源(该页响应必对应其 thread), 不依赖内部类的
    // synthetic 外部引用字段(jadx 还原名 a/真实 dex 名可能漂移, 不可靠)
    @Synchronized
    private fun captureFull(rawBytes: ByteArray, idl: Any) {
        runCatching {
            val data = XposedHelpers.getObjectField(idl, "data") ?: return
            val thread = XposedHelpers.getObjectField(data, "thread")
            val realTid = thread?.let {
                XposedHelpers.getObjectField(it, "id")?.toString()
            }?.takeIf { it.isNotEmpty() && it != "0" } ?: return
            if (!isEnabled()) {
                sPendingCaptureTids.remove(realTid)
                return
            }
            val isPendingCapture = realTid in sPendingCaptureTids
            // 已有非空快照(收藏时刻已捕获) → 不覆盖首屏定格; 占位行补全放行
            val existing = ThreadSnapshotStore.dataSize(realTid)
            if (existing != 0 && !(existing == null && isPendingCapture)) return
            // thread 经 realTid 的空值守卫已证明非空, 直接取标题
            val title = XposedHelpers.getObjectField(thread, "title") as? String ?: ""
            val stored = ThreadSnapshotStore.put(realTid, title, rawBytes)
            if (!stored) return
            if (isPendingCapture) {
                sPendingCaptureTids.remove(realTid)
                Logger.log("收藏捕获(full) tid=$realTid size=${rawBytes.size}")
            } else {
                Logger.log("收藏占位补全(full) tid=$realTid size=${rawBytes.size}")
            }
        }.onFailure { Logger.log("快照捕获失败(full): $it") }
    }

    // 回放: 用快照字节重调 convert。快照存的就是完整 PbListResIdl 原始字节,
    // 直接喂回，转换后的结果再次核对帖子和页码。
    // tid 从当前响应体取(回放前提是能 parse 出 thread.id 定位快照——
    // 错误响应通常也带 thread 上下文; parse 不出则放行原错误流程)。
    // 占位行(data 空)视为无快照放行原错误流程。
    // idl 直接收 handleFullConvert 已 parse 的结果: 此前对同一 rawBytes 二次
    // parse(单帖响应百 KB 级), 纯属重复
    private fun replayIfNeeded(
        param: XC_MethodHook.MethodHookParam,
        errorno: Int,
        idl: Any
    ) {
        if (!isEnabled()) return
        val tid = runCatching {
            val data = XposedHelpers.getObjectField(idl, "data") ?: return
            val thread = XposedHelpers.getObjectField(data, "thread")
            thread?.let { XposedHelpers.getObjectField(it, "id")?.toString() }
                ?.takeIf { it.isNotEmpty() && it != "0" }
        }.getOrNull() ?: return
        val snapshot = ThreadSnapshotStore.get(tid) ?: return
        if (snapshot.size == 0 || snapshot.data.isEmpty()) return
        runCatching {
            sInReplay.set(true)
            try {
                val convert = param.thisObject.javaClass.getMethod(
                    "convert", ByteArray::class.java, String::class.java)
                val restored = convert.invoke(param.thisObject, snapshot.data, param.args[1]) ?: return
                snapshotThread(restored, tid) ?: return
                param.result = restored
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
            val tid = kz.toString()
            if (tid == "0") return
            val error = XposedHelpers.callMethod(msg, "getError") as? Int ?: return
            if (error != 0) {
                val snapshot = ThreadSnapshotStore.get(tid) ?: return
                if (snapshot.size == 0 || snapshot.data.isEmpty()) return
                snapshotThread(parseSnapshot(snapshot.data, PAGE_RESPONSE), tid) ?: return
                sInReplay.set(true)
                try {
                    if (!restoreLegacyResponse(msg, cmd, snapshot.data, isSocket)) return
                } finally {
                    sInReplay.set(false)
                }
                if (sReplayToastShown.compareAndSet(false, true)) {
                    runOnUiThread {
                        TbToast.showTbToast("帖子已失效，已展示收藏快照", TbToast.LENGTH_LONG)
                    }
                }
                Logger.log("快照回放(legacy) tid=$tid socket=$isSocket size=${snapshot.data.size}")
            } else {
                val isPendingCapture = tid in sPendingCaptureTids
                val existing = ThreadSnapshotStore.dataSize(tid)
                if (existing != 0 && !(existing == null && isPendingCapture)) return
                XposedHelpers.callMethod(msg, "getPbData") ?: return
                val thread = snapshotThread(parseSnapshot(rawBytes, PAGE_RESPONSE), tid) ?: return
                val title = XposedHelpers.getObjectField(thread, "title") as? String ?: ""
                val stored = ThreadSnapshotStore.put(tid, title, rawBytes)
                if (!stored) return
                if (isPendingCapture) sPendingCaptureTids.remove(tid)
                Logger.log("收藏捕获(legacy) tid=$tid socket=$isSocket size=${rawBytes.size}")
            }
        }.onFailure {
            Logger.log("快照钩点处理失败(legacy socket=$isSocket): $it")
        }
    }
}

private const val LIST_RESPONSE = "tbclient.PbList.PbListResIdl"
private const val PAGE_RESPONSE = "tbclient.PbPage.PbPageResIdl"

private val wireConstructor by lazy {
    runCatching {
        findClass("com.squareup.wire.Wire").getDeclaredConstructor(arrayOf<Class<*>>().javaClass)
    }.getOrNull()
}

private fun parseSnapshot(bytes: ByteArray, type: String): Any? = runCatching {
    val wire = wireConstructor?.newInstance(arrayOf<Class<*>>()) ?: return null
    XposedHelpers.callMethod(wire, "parseFrom", bytes, findClass(type))
}.getOrNull()

internal fun validImportedSnapshot(tid: String, bytes: ByteArray): Boolean =
    snapshotThread(parseSnapshot(bytes, LIST_RESPONSE), tid) != null ||
        snapshotThread(parseSnapshot(bytes, PAGE_RESPONSE), tid) != null

internal fun isSnapshotFirstPage(number: Any?): Boolean = number == null || number == 0 || number == 1

internal fun snapshotThread(response: Any?, tid: String): Any? {
    val error = XposedHelpers.getObjectField(response, "error")
    val code = XposedHelpers.getObjectField(error, "errorno")
    if (code != null && code != 0) return null
    val data = XposedHelpers.getObjectField(response, "data") ?: return null
    val page = XposedHelpers.getObjectField(data, "page")
    if (!isSnapshotFirstPage(XposedHelpers.getObjectField(page, "current_page"))) return null
    val thread = XposedHelpers.getObjectField(data, "thread") ?: return null
    val id = XposedHelpers.getObjectField(thread, "id") as? Long ?: return null
    return thread.takeIf { id > 0 && id.toString() == tid }
}

internal fun restoreLegacyResponse(message: Any, cmd: Int, bytes: ByteArray, socket: Boolean): Boolean {
    val type = message.javaClass
    val candidate = if (socket) type.getConstructor().newInstance()
        else type.getConstructor(Int::class.javaPrimitiveType).newInstance(cmd)
    type.getMethod("decodeInBackGround", Int::class.javaPrimitiveType, ByteArray::class.java)
        .invoke(candidate, cmd, bytes)
    if (XposedHelpers.callMethod(candidate, "getError") != 0 ||
        XposedHelpers.callMethod(candidate, "getPbData") == null) return false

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
