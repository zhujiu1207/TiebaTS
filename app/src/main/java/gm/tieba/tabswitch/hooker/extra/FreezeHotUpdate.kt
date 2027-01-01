package gm.tieba.tabswitch.hooker.extra

import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.XposedContext.Companion.hookBeforeMethod
import gm.tieba.tabswitch.XposedContext.Companion.hookReplaceMethod
import gm.tieba.tabswitch.bridge.XC_MethodHook
import gm.tieba.tabswitch.bridge.XposedHelpers
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.hookSafely
import gm.tieba.tabswitch.logBoth

/**
 * 禁止云端热更新：钳死宿主三条云端热更下发通道，把宿主永久停在 APK 原生代码。
 *
 * 通道与钩点映射（22.15 实证，五版本 2211~2215 同路径核对通过）：
 *
 * 1. "132" Titan dex 热修（com.baidu.titan.patch）+ "116" NPS 插件 bundle（flutter/
 *    夜间模式/钱包/定位/TTS 等插件）+ "137" 资源包（libai-entry.so 等 FPS 监控）：
 *    三条通道的云端检查请求全部汇经 PMS 的 RequestTask.createPostData()（组包点，
 *    searchbox SDK 类未混淆）——before 时把 channelId ∈ {116,132,137} 的通道从
 *    RequestParams.channelList 剥除，云控 confsync 请求里不再包含热更检查项，
 *    服务端响应里也就不会有对应下发包（灰测命中与否均如此：命中只是服务端
 *    "决定给不给"，客户端组包里没有该项就不会请求）。该钩点同时覆盖两条触发
 *    路径：显式 PmsManagerImpl.execute（MainTab libai-entry 等）与
 *    CloudControlManager.requestCloudControl("0")（启动空闲任务/前后台切换，
 *    直连 ApsCloudControlProcessor.getPostData → RequestTask，不经过 execute）。
 *    22.15 的 IPmsContext 实现类是 xd、22.11~22.14 是 wd（类名轮换），故不在
 *    实现类组包点挂钩，选本单点。
 * 2. Titan 补丁下载落地（ze$b.onDownloadSuccess → cf.b → PatchManager.installPatch
 *    单一重载）：replace 吞掉，已漏网的补丁文件装不进补丁库。
 * 3. Titan 补丁加载（TiebaBaseApplication.onCreate → LoaderManager.load() 与
 *    UncaughtExceptionHandler 兜底路径 → loadInTime()，均委托 loadInternal）：
 *    replace 恒返回 -1（LOAD_STATE_ERROR_NOPATCH），存量已装补丁也不再加载。
 *
 * 有意不挂钩的点：
 * - PmsManagerImpl.download：RequestTask 剥通道后云端响应不会有下发包，显式
 *   download 调用点（ze$b.onReceiveData 等）只在云控响应存在对应包时触发，
 *   上游已断，无需再拦（多拦一层只是增加漂移面）。
 * - NPSPackageManager.installBundle：同时承载 APK 内置预置插件的本地安装
 *   （assets preset.json，不走网络），整吞会把夜间模式等本地预置插件也禁掉，
 *   过度屏蔽；剥通道后云端"告知新版本"已断，预置版本照常可用。
 * - CloudControlManager.fetchCloudControl 一刀切：会连带切断 config（整包更新
 *   检查，"禁用更新提示"已在 UI 层处理）/command/ubc 三服务（b0f.registerAll
 *   Processors 注册表），半径过大不做。
 * - Zeus T7 内核热更：22.15 上 KernelUpdateProxy.startUpdate 首行
 *   mKernelUpdate==null 即 return（setKernelUpdate 全反编译树零调用方），本就
 *   是死链。
 *
 * 用户已中招的存量热更清理（本 hooker 只防新增）：
 * - Titan：删 /data/data/com.baidu.tieba/titan/（head + patches/<hash>），
 *   head 缺失时 loadInternal 直接返回 NOPATCH。
 * - NPS：删 /data/data/com.baidu.tieba/app_nps 与 app_nps_download。
 * - 无 root：系统设置清除贴吧数据 / 卸载重装。
 */
class FreezeHotUpdate : XposedContext(), IHooker {

    override fun key(): String {
        return "freeze_hot_update"
    }

    /**
     * 灰测钳制名单：UbsABTestHelper 上的实验判定方法名（无参 static boolean）。
     * 首发记录：
     * - isCommentSectionRenovationA~D："22.13_楼层外露楼中楼改版"四实验
     *   （22.15 UbsABTestHelper.java:437-463 @Modify 注解：a=新样式外露1条/
     *   b=2条/c=3条/d=H5浮层与查看对话；dex_methods.js 实证 dex 真名）。
     *   命中链：m6d.g() 返回 1/2/3/4（22.15 m6d.java:107-123，轮换链
     *   22.13=d3d/22.14=k5d/22.15=m6d 同构）→ n6d.a(int) 对 1/2/3 返回 true
     *   （n6d.java:48-52）→ m6d.f() 在 SubUseCaseKt 等约 10 处消费点选新样式
     *   楼层卡（bbd）替代旧样式（y9d）。钳 false 后 g()=0，全消费点回落旧样式。
     *   实验 22.13 起存在，2211/2212 无此方法（全树零 "22.13_comment_section"
     *   引用），旧版本注册自动跳过零影响。
     * 加新实验的条件（审查工序约定）：①反编译目录确认 isXxx 方法名与 @Modify
     * 中文实验描述；②dex_methods.js 取证真名（防 renamed-from）；③确认消费方
     * 影响半径（全工程搜调用方，排除优化类实验误退）；④本名单加一行。
     */
    private val EXPERIMENT_BLOCKLIST = arrayOf(
        "isCommentSectionRenovationA",
        "isCommentSectionRenovationB",
        "isCommentSectionRenovationC",
        "isCommentSectionRenovationD"
    )

    // H5 离线包版本管理类轮换链(gh8 同型轮换): 钩点7(offline_download)与
    // 钩点8(purgeOfflineBundles)共用单一事实源(2026-12-07 收敛两份逐字
    // 重复数组)——新版本漂移改这一处即可。
    // 23.0.0.2=es8(g(Map<String,j5f>) 静态单例 o()/实例 l()/B()/s() 与
    // 309485 引用同位; 22.15.5.0 的 nq8 在本版消失, gh8 已同名异义为
    // BaseCardInfo 卡片类——无 g(Map), 形状过滤自动排除)
    private val OFFLINE_REPO_CLASSES = arrayOf(
        // 23.1.1.0 xu8.o() 单例仍提供 g(Map)、l()、B()、s()。
        "com.baidu.tieba.xu8",
        "com.baidu.tieba.es8",   // 23.0.0.2
        "com.baidu.tieba.nq8",   // 22.15.5.0
        "com.baidu.tieba.gh8",   // 22.15
        "com.baidu.tieba.kg8",   // 22.14
        "com.baidu.tieba.jg8",   // 22.13
        "com.baidu.tieba.uf8",   // 22.12
        "com.baidu.tieba.oe8"    // 22.11
    )

    override fun hook() {
        // 通道 ID（RequestParams.Channel.channelId 的原值，PMS 云控协议字符串常量：
        // ApsConstants.TYPE_ANDROID_PLUGIN="116" 与 ze/ke 构造器字面量实证；
        // 五版本核对一致）
        val blockedChannels = HashSet(listOf("116", "132", "137"))

        // 钩点1：PMS 组包点剥除热更通道。五版本 RequestTask 字段/方法形态一致
        // （public RequestParams requestParams + createPostData() 无参）。
        // 两条触发路径（execute 与云控直连）都构造 RequestTask 后调 createPostData，
        // 在 createPostData 里改字段即可同时覆盖；改的是同一份 RequestParams，
        // 后续 getChannelList 读到的是剥除后的列表。
        hookSafely("FreezeHotUpdate", "request_task") {
            hookBeforeMethod(
                "com.baidu.searchbox.pms.init.request.RequestTask",
                "createPostData"
            ) { param ->
                stripChannels(param, blockedChannels)
            }
        }

        // 钩点2：Titan 补丁安装吞掉（单一重载 Uri,Bundle,PatchInstallObserver，
        // 五版本一致）。返回 void，replace 直接吞。
        hookSafely("FreezeHotUpdate", "install_patch") {
            hookReplaceMethod(
                "com.baidu.titan.sdk.pm.PatchManager",
                "installPatch",
                "android.net.Uri",
                "android.os.Bundle",
                "com.baidu.titan.sdk.pm.PatchManager\$PatchInstallObserver"
            ) { null }
        }

        // 钩点3：Titan 直连请求旁路（审查轮补，独立于 PMS 的请求链）。
        // TitanDownloadService（崩溃兜底 UncaughtExceptionHandler → startServiceIfNeeded
        // → onStartCommand → 下载类.e）构造的补丁检查请求**不经过 RequestTask/PMS**：
        // 下载类.e 直拼 云控URL类.a() + "?runtype=aps_132&appname=tieba" POST 云控
        // （22.15 bf.java:339），响应内部类直调 安装转发类.b → installPatch。
        // 钩点1 覆盖不到，钩点2 只能吞安装端（检查请求与补丁下载流量照走）。
        // before 直接吞掉该静态方法（返回 void），请求源头关死。
        //
        // 类名/回调接口名双轮换（审查轮实证，gpb/fob 同型陷阱）：下载类
        // 22.11~22.14=af → 22.15=bf；回调接口 22.11~22.14=xe → 22.15=ye
        // （22.15 的 ye 同名异义为 132 通道类 super("132",...)，按名钩在
        // 22.11~22.14 必然 findMethodExact 失败——不能写单类名+单参数类型）。
        // 五版本 e 方法形态逐字同构：static void e(Context, String, 回调接口)，
        // 方法名 dex 层真名 e 无 renamed-from（dex_methods.js 实证）。用
        // hookAllMethods 按形状过滤（参数恰 3 个 + 首参 Context + 末参为接口），
        // 免疫同名异义：22.15 的 af 同名类（检查间隔 SP 存储类，long e() 无参）
        // 与 xe 同名类（se 实现类）均不满足形状自动跳过。误伤边界已核：
        // jbf.e(String)（abf/kf8 消费）签名不同不命中；bf.e 全工程唯一调用方
        // 是 TitanDownloadService:58。
        hookSafely("FreezeHotUpdate", "titan_requester") {
            // 23.1.1.0 mf.e(Context,String,jf) 对应 23.0.1.0 bf.e(Context,String,ye)。
            val titanRequesters = arrayOf("com.baidu.tieba.mf", "com.baidu.tieba.bf", "com.baidu.tieba.af")
            val titanCallbacks = arrayOf("com.baidu.tieba.jf", "com.baidu.tieba.ye", "com.baidu.tieba.xe")
            titanRequesters.forEach { className ->
                runCatching {
                    val clazz = findClass(className)
                    var hooked = 0
                    clazz.declaredMethods.filter { it.name == "e" }.forEach { m ->
                        val ps = m.parameterTypes
                        if (m.returnType == Void.TYPE && ps.size == 3 &&
                            ps[0] == android.content.Context::class.java && ps[1] == String::class.java &&
                            titanCallbacks.any { runCatching { findClass(it) }.getOrNull() === ps[2] }
                        ) {
                            hookReplaceMethod(m) { null }
                            hooked++
                        }
                    }
                    logBoth("FreezeHotUpdate: titan_requester[$className] 命中 $hooked 个")
                }.onFailure { logBoth("FreezeHotUpdate: [$className] 探测跳过 -- $it") }
            }
        }

        // 钩点4：Titan 补丁加载恒返回 -1。load()/loadInTime() 是仅有的两个公开
        // 加载入口（TiebaBaseApplication.onCreate 与 cf$a 补装路径），都委托
        // loadInternal，拦公开入口即拦全部。返回类型 int，硬编码 -1 与宿主
        // LOAD_STATE_ERROR_NOPATCH 语义一致（LoaderManager.java:42）。
        hookSafely("FreezeHotUpdate", "load_patch") {
            hookReplaceMethod(
                "com.baidu.titan.sdk.loader.LoaderManager",
                "load"
            ) { -1 }
            hookReplaceMethod(
                "com.baidu.titan.sdk.loader.LoaderManager",
                "loadInTime"
            ) { -1 }
        }

        // 钩点5：云控组包 null 条目清理（上机回归抓回的崩溃修复）。
        // 钩点1 把 aps 通道剥光后，ApsCloudControlProcessor.getPostData →
        // RequestTask.createPostData → getRequestInfo 对空通道列表返回 null
        // （RequestDataUtils.java:138-139），而 CloudControlManager.getPostData
        // 的 arrayList.add(postData) 无 null 守卫（五版本一致），null 条目进入
        // 共享列表后 BLCP 登录线程 CloudControlBlCPManager.getLoginRequest:109
        // 直接 NPE → elastic_lcp_login_cloud FATAL（2026-12-06 模拟器 4 会话
        // 4 崩溃，栈与剥除日志逐条对应）。after 把列表里的 null 元素滤掉：
        // BLCP 与云控其余服务（config/command/ubc）拿到的是不含 null 的列表，
        // 非 aps 服务不受影响。返回值是 ArrayList（非 Collections.emptyList
        // 常量），可就地迭代删除。
        // 注册形态：按名 hookAllMethods（方法名 dex 真名 getPostData，无参重载仅
        // String 一个）。不能用 hookAfterMethod(className, name) 无参形态——Kotlin
        // vararg 空数组 + trailing lambda 下 findMethodExact 以空 Class[] 匹配
        // getDeclaredMethod 失败（NoSuchMethodError，首版上机实证），显式传
        // String::class.java 指定唯一重载。
        hookSafely("FreezeHotUpdate", "post_data_null_guard") {
            hookAfterMethod(
                "com.baidu.searchbox.cloudcontrol.CloudControlManager",
                "getPostData",
                String::class.java
            ) { param ->
                val list = param.result as? MutableIterable<*> ?: return@hookAfterMethod
                val it = list.iterator()
                var removed = 0
                while (it.hasNext()) {
                    if (it.next() == null) {
                        it.remove()
                        removed++
                    }
                }
                if (removed > 0) {
                    logBoth("FreezeHotUpdate: 清理云控组包 null 条目 $removed 个")
                }
            }
        }

        // 钩点6：H5 离线包（Hybrid）检查请求关死（真机反馈"楼中楼样式回不去"
        // 的第四条热更通道——楼中楼 H5 模板来自服务端下发的离线包 zip，本地缓存
        // 持续生效，与前三条通道完全独立：走贴吧自有 HTTP 管线 cmd=1003365
        // (c/s/getWebviewCacheInfo)，不经过 PMS 也不经过 confsync，钩点1/2/3
        // 覆盖不到）。检查链：if8.f()/ReadRouterFileTask.e() →
        // OfflineResourceReqMsg（encode(boolean) 组 protobuf 请求体）→
        // WebViewCacheRes(Sock|Http)Msg 响应 → (22.15.5.0=nq8) gh8.G → g(Map) →
        // m() 比版本 → oh8.c 下载 zip。before 吞 encode（返回 null）：encode 是
        // TbHttpMessageTask 发包前取请求体的入口，null 体使检查请求发不出
        // 有效 protobuf，服务端无从返回版本清单。类名/方法名五版本稳定未混淆
        // （OfflineResourceReqMsg 类名未混淆，encode dex 真名，五版本
        // encode(boolean)=True）。
        hookSafely("FreezeHotUpdate", "offline_req") {
            hookReplaceMethod(
                "com.baidu.tieba.browser.core.webview.offline.message.OfflineResourceReqMsg",
                "encode",
                Boolean::class.javaPrimitiveType
            ) { null }
        }

        // 钩点7：H5 离线包下载触发关死（双保险）。gh8.g(Map) 是 309485 响应的
        // 版本比较下载循环（g → m → oh8.c 下载 zip），即使检查请求从其它入口
        // （gh8.z 自注册 task、长连接 socket 推送 WebViewCacheResSocketMsg）
        // 漏进响应，也在这里断掉下载。类名/泛型参数逐版轮换（gh8 同型轮换链：
        // 22.11 oe8/qbe → 22.12 uf8/aie → 22.13 jg8/hke → 22.14 kg8/ome →
        // 22.15 gh8/aoe → 22.15.5.0 nq8（309485 的短名类引用者之一(tieba 包内 5 处: OfflineResourceReqMsg/nq8/WebViewCacheResSocketMsg/QuickWebViewStatic/u36), g(Map)/
        // o()/l()/B()/s() 方法布局同构, 差异仅辅助类型名轮换 jh8→qq8 等 146 处），五版本方法形态同构
        // public final void g(Map)），
        // 泛型擦除后运行时只看名字 g + 参数 1 个 Map，五版本 dex 真名 g
        // （dex_methods.js 实证主 dex 方法表全含 g）。按形状 hookAllMethods：
        // 方法名 g + 唯一参数 Map。误伤边界：gh8 各版本主 dex 里 g 唯一
        // （a~z 单字母命名空间下 g 只此一处）。
        hookSafely("FreezeHotUpdate", "offline_download") {
            // 与 purgeOfflineBundles 共用同一份轮换表(OFFLINE_REPO_CLASSES
            // 单一事实源, 2026-12-07 收敛两份逐字重复)
            OFFLINE_REPO_CLASSES.forEach { className ->
                runCatching {
                    val clazz = findClass(className)
                    var hooked = 0
                    clazz.declaredMethods.filter { it.name == "g" }.forEach { m ->
                        if (m.returnType == Void.TYPE && m.parameterTypes.singleOrNull() == Map::class.java) {
                            hookReplaceMethod(m) { null }
                            hooked++
                        }
                    }
                    if (hooked > 0) {
                        logBoth("FreezeHotUpdate: offline_download[$className] 命中 $hooked 个")
                    }
                }.onFailure { logBoth("FreezeHotUpdate: [$className] 探测跳过 -- $it") }
            }
        }

        // 钩点9：灰测（UBS AB 实验）钳制表（灰测账号"样式回不去"的根修，并入本开关）。
        // 宿主灰测全部经 UbsABTestHelper.isExistSid(sid) 判定（22.15
        // UbsABTestHelper.java:527-543，读 UbsABTestDataManager 内存 HashMap，
        // 数据源=登录同步写入 settings.xml 的 ubs_abtest_config，设备级持久化——
        // 灰测账号登录一次后切回非灰测账号也不回退）。
        // 钩法按方法名钳制（非 isExistSid 全局钳死）：全量钳死会连优化类实验
        // （isColdNetDataOpt/memoryOpt/idleTaskOpt 等）一起退回，半径不可控。
        // 加新实验=往 EXPERIMENT_BLOCKLIST 加一行方法名，注册/隔离/首发日志自动；
        // 实验随宿主版本新增、旧版本方法不存在时 hookSafely 逐点吞掉留痕
        // （NoSuchMethodError 只损失该点注册，不影响名单内其余方法），零影响。
        for (methodName in EXPERIMENT_BLOCKLIST) {
            hookSafely("FreezeHotUpdate", "abtest_$methodName") {
                var logged = false
                hookReplaceMethod(
                    findClass("com.baidu.tbadk.abtest.UbsABTestHelper"), methodName
                ) {
                    if (!logged) {
                        logged = true
                        logBoth("FreezeHotUpdate: 灰测实验钳制 $methodName→false")
                    }
                    false
                }
            }
        }

        // 钩点8：存量离线包自动清理（解决"清数据才能回退"的死循环）。
        // 用户场景：设置页在"我的"Tab 需登录，登录后云端已下发新版离线包，
        // 开关开启前样式已更新——纯拦截回不去，手动清数据又丢登录态。
        // 开关开启时的每次冷启在主进程 hook 完成后清一次存量：
        // a) 删离线包文件目录 q66.a()="files/bdtbNWCache"（zip 解压产物，
        //    gh8.i 的删除目标）与 q66.c()="files/bdtbWCacheTemp"（下载临时）；
        // b) 调 gh8.l()（宿主自带清空入口：内存版本表 a.clear() +
        //    OfflineVersionHolder.a() 双 map 清空）；
        // c) 直写 SP 两个键置空（pref_key_quick_webview_versions /
        //    pref_key_quick_webview_local_versions，gh8.B()/s() 的持久化点，
        //    防止下次启动 s():521-537 从 SP 恢复版本表复活缓存寻址）。
        // 每次冷启空跑一次（目录不存在时 no-op，秒级）；清完后 H5 全部走
        // 网络加载 APK 内置的旧版模板——这正好是"回到旧样式"的语义。
        // Titan/NPS 存量不在此清理：Titan 补丁有钩点4 加载钳死（不生效即
        // 等价移除），NPS 预置插件删了会影响本地功能，均无需动文件。
        hookSafely("FreezeHotUpdate", "offline_purge") {
            purgeOfflineBundles()
        }
    }

    /**
     * 存量 H5 离线包清理（钩点8 本体）。每次冷启执行一次，目录缺失时秒级 no-op。
     * 清理对象：
     * - files/bdtbNWCache（q66.a()，解压产物，hh8.b():86 拼寻址前缀的根）
     * - files/bdtbWCacheTemp（q66.c()，下载 zip 临时目录）
     * - SP pref_key_quick_webview_versions / pref_key_quick_webview_local_versions
     *   （gh8.s():521/535 启动时恢复版本表的来源，置空防复活）
     * 内存态走 gh8.l()（版本表 clear + OfflineVersionHolder.a() 双 map 清空，
     * 宿主自有语义，五版本同名同签名——gh8 是 oe8/uf8/jg8/kg8/gh8 轮换链，
     * l() 在 dex_methods.js 五版本主方法表全部存在）。
     * SP 直写用宿主 SharedPrefHelper（q36/gh8 同款 API），在宿主进程内执行
     * 写的是宿主自己的偏好文件，无需 root。
     */
    private fun purgeOfflineBundles() {
        // b) 内存版本表清空（gh8 轮换链候选, 共享 OFFLINE_REPO_CLASSES）
        for (className in OFFLINE_REPO_CLASSES) {
            runCatching {
                val clazz = findClass(className)
                val inst = XposedHelpers.callStaticMethod(clazz, "o")
                if (inst != null) {
                    XposedHelpers.callMethod(inst, "l")
                    logBoth("FreezeHotUpdate: 存量离线包版本表已清空[$className]")
                    return@runCatching
                }
            }
        }
        // c) SP 两个版本键置空（防下次启动恢复复活）
        runCatching {
            val spClass = findClass("com.baidu.tbadk.core.sharedPref.SharedPrefHelper")
            val sp = XposedHelpers.callStaticMethod(spClass, "getInstance")
            XposedHelpers.callMethod(sp, "putString", "pref_key_quick_webview_versions", "")
            XposedHelpers.callMethod(sp, "putString", "pref_key_quick_webview_local_versions", "")
        }.onFailure { logBoth("FreezeHotUpdate: 离线包版本 SP 清空失败 -- $it") }
        // a) 文件目录删除（宿主 files 下，宿主进程内删自己的目录无需 root）
        runCatching {
            val filesDir = getContext().filesDir
            var removed = 0
            for (name in arrayOf("bdtbNWCache", "bdtbWCacheTemp")) {
                val dir = java.io.File(filesDir, name)
                if (dir.exists() && dir.deleteRecursively()) removed++
            }
            logBoth("FreezeHotUpdate: 存量离线包目录清理 $removed/2")
        }.onFailure { logBoth("FreezeHotUpdate: 离线包目录清理失败 -- $it") }
    }

    /**
     * 从 RequestTask.requestParams.channelList 里剥除目标通道。
     * channelList 声明类型 List（RequestParams.java:16，实际为 ArrayList），
     * 就地 remove 不需要重建。字段名 requestParams 是五版本稳定的 public 字段，
     * 反射读取失败（字段漂移）时静默跳过——组包点钩子只负责"剥"，剥不掉时
     * 仍有钩点2/3 兜底（补丁装不上/加载不生效），不抛异常打断宿主请求流程。
     */
    private fun stripChannels(param: XC_MethodHook.MethodHookParam, blocked: HashSet<String>) {
        val task = param.thisObject ?: return
        val rp = XposedHelpers.getObjectField(task, "requestParams") ?: return
        // channelList 声明类型 List（RequestParams.java:16），实际载体为 ArrayList
        // （addChannel 内 new ArrayList，RequestParams.java:35）——以 MutableIterable
        // 接收并在迭代器上就地 remove（Kotlin 的 List<*> 只读视图编译期禁 remove，
        // 正好防住对不可变载体的误删）
        val list = XposedHelpers.getObjectField(rp, "channelList") as? MutableIterable<*> ?: return
        val it = list.iterator()
        var removed = 0
        while (it.hasNext()) {
            val channel = it.next() ?: continue
            val id = XposedHelpers.getObjectField(channel, "channelId") as? String
            if (id != null && id in blocked) {
                it.remove()
                removed++
            }
        }
        if (removed > 0) {
            // 低频路径（启动空闲任务/前后台切换/显式拉取），逐条落盘无 IO 放大
            gm.tieba.tabswitch.logBoth("FreezeHotUpdate: 剥除热更通道 $removed 项")
        }
    }
}
