package gm.tieba.tabswitch.hooker.eliminate

import android.view.View
import android.view.ViewGroup
import gm.tieba.tabswitch.bridge.XposedHelpers
import gm.tieba.tabswitch.bridge.XposedHelpers.ClassNotFoundError
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.dao.Preferences.getBoolean
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.hooker.Obfuscated
import gm.tieba.tabswitch.hooker.deobfuscation.Matcher
import gm.tieba.tabswitch.logBoth
import gm.tieba.tabswitch.util.findFirstMethodByExactReturnType
import gm.tieba.tabswitch.util.getAssetFileContent

class PurgeEnter : XposedContext(), IHooker, Obfuscated {

    private val mHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var mPollRunnable: Runnable? = null

    override fun key(): String {
        return "purge_enter"
    }

    override fun matchers(): List<Matcher> {
        // 22.11 移除了 enterForum.recforum 推荐体系和 enter_forum_login_tip 字符串，规则不再可用
        return emptyList()
    }

    override fun hook() {
        val purge = getBoolean("purge_enter")
        if (purge) try {
            hookReplaceMethod(
                findFirstMethodByExactReturnType(
                    "com.baidu.tieba.enterForum.helper.HybridEnterForumHelper",
                    Boolean::class.javaPrimitiveType!!
                )
            ) { false }
            // 捕 Throwable 而非仅 ClassNotFound/NoSuchMethod: 反射框架抛出的其它
            // RuntimeException 会中断其后 purgeEnterWebView 的注册(单点漂移
            // 不得拖垮整个 hooker, 理由同 HomeTopBar 开头的注册隔离注释)
        } catch (tr: Throwable) {
            // 失败留痕: "hook 注册成功: purge_enter" 只代表 hook() 未抛异常,
            // 内部任一钩点静默漂移时无日志可查(2026-11-24 真机 22.14 净化失效
            // 排查困境的直接教训)。限频由 XposedContext.logHookError 统一处理
            logBoth("PurgeEnter: HybridEnterForumHelper 禁用注册失败 -- $tr")
        }

        try {   // 22.11+ 进吧页整体迁移为WebView(HomeBottomWebFragment), 注入JS净化H5页面
            // (22.14 形状核实: onPrimary 为类上自有声明 enterforum/home/
            // EnterForumTabFragment.java:381, 非混淆名, 四版本同名)
            if (XposedHelpers.findClassIfExists(
                    "com.baidu.tieba.enterforum.home.EnterForumTabFragment", sClassLoader
                ) != null
            ) {
                purgeEnterWebView(purge)
            } else {
                // 静默漂移会让"hook 注册成功"表象下净化整体无生效路径, 留痕
                logBoth("PurgeEnter: EnterForumTabFragment 类不存在(包名/混淆漂移), H5 净化放弃")
            }
        } catch (tr: Throwable) {
            logBoth("PurgeEnter: H5 净化注册失败 -- $tr")
        }
    }

    // 22.11+: 进吧Tab渲染于TbWebView, 页面加载完成后注入脚本净化。
    // H5加载时机不定且久不进Tab后贴吧会重载H5(净化脚本随旧文档消失,
    // 且文档更换后 observer 失效), 故注入不能是一次性短窗口: onPrimary后
    // 持续轮询注入(前10秒250ms快拍覆盖加载/重载窗口, 之后1秒慢拍), 脚本
    // 幂等(动作扫描每轮执行, 标记只拦 observer 注册), 页面任何时刻重载
    // 完成都会在下一拍被重新驱动。
    // 只收集Fragment自身视图子树内的WebView并要求isShown, 不影响其它Tab;
    // Fragment视图不可见(切走)即休眠, onPrimary/应用恢复回进吧时重新拉起。
    private fun purgeEnterWebView(purge: Boolean) {
        val enterFragmentClass = findClass("com.baidu.tieba.enterforum.home.EnterForumTabFragment")
        // 隐藏首页后原生读不到访问足迹(脚本说明见 companion 注释), 进吧页注入兜底脚本。
        // 两个脚本逐字迁自本文件原内嵌常量至 assets(2026-11-17)。与旧内嵌常量的
        // 行为差异: assets 读取失败(模块路径异常等极端场景)时 purgeScript 为 null,
        // 此处留痕后仅放弃 JS 净化, 下方的 loadUrl 双tab根治钩点(2026-12-07 前置于
        // 脚本判空)仍注册——loadUrl 钩点与 JS 脚本无依赖关系, 函数结构不应放大降级
        // 范围(2026-12-07 修正: 旧实现 assets 失败时整函数 return, 根治钩点随之
        // 静默消失, 降级口径与注释声明不一致)
        val purgeScript = if (purge) getAssetFileContent("PurgeEnter.js") else null
        if (purge && purgeScript == null) {
            logBoth("PurgeEnter: PurgeEnter.js assets 读取失败, H5 净化放弃(assets 路径异常?)")
        }
        val footFixScript = if (getBoolean("home_recommend")) {
            getAssetFileContent("PurgeEnterFootFix.js")
        } else null
        // 双tab页纠正脚本(方案A, 2026-12-02): 云端下发 forum_enter_url 指向
        // forumConcern 时进吧直接落"我的吧/吧广场"双tab页。H5 层兜底按页面
        // 路径判定, 不受下发 URL 参数形态影响(Java 层 loadUrl 拦截因形态
        // 不匹配失效的教训); 脚本自身按路径短路, mainPage 上零开销。
        // 脚本读取失败(null)仅该 H5 兜底不注入, Java 层钩点照常注册
        val forumFixScript = if (purge) getAssetFileContent("PurgeEnterForumFix.js") else null
        val scripts = listOfNotNull(forumFixScript, footFixScript, purgeScript)
        fun startPolling(fragment: Any) {
            if (scripts.isEmpty()) return
            mPollRunnable?.let { mHandler.removeCallbacks(it) }
            val poll = object : Runnable {
                // 连续不可见上限改按时间差计(2026-12-13): 前10秒250ms快拍下若仍
                // 按拍数计, 15拍会从15秒缩水成3.75秒, 切走瞬间误停注入窗口;
                // 两端同用 elapsedRealtime 单一时钟源, 避免混用时钟下溢
                private var lastSeenMs = android.os.SystemClock.elapsedRealtime()
                // 兜底上限同样按墙钟计
                private val startMs = lastSeenMs
                override fun run() {
                    var viewVisible = false
                    try {
                        val view = XposedHelpers.callMethod(fragment, "getView") as? View
                        if (view != null) {
                            viewVisible = view.isShown
                            if (viewVisible) {
                                lastSeenMs = android.os.SystemClock.elapsedRealtime()
                                val webs = ArrayList<android.webkit.WebView>()
                                collectWebViews(view, webs)
                                for (web in webs) {
                                    if (!web.isShown) continue
                                    scripts.forEach { web.evaluateJavascript(it, null) }
                                }
                            }
                        }
                    } catch (ignored: Throwable) {
                    }
                    // 进吧Tab可见期间持续补注入; 连续不可见超15秒或运行超1小时
                    // 兜底上限后停止, 下次 onPrimary/恢复 会重新拉起
                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    if (nowMs - lastSeenMs < MAX_INVISIBLE_STREAK_MS &&
                        nowMs - startMs < MAX_POLL_DURATION_MS
                    ) {
                        // 前10秒250ms快拍: 覆盖加载/文档重载窗口, H5重载完成后
                        // 至多250ms即被重新驱动净化; 之后回1秒慢拍降开销
                        val interval = if (nowMs - startMs < FAST_POLL_WINDOW_MS) FAST_POLL_INTERVAL_MS else POLL_INTERVAL_MS
                        mHandler.postDelayed(this, interval)
                    } else if (mPollRunnable === this) {
                        // 自停时解除自引用: 停止后的 Runnable 仍强持有 fragment 及其
                        // 视图树, hooker 实例进程级存活会让该 Fragment 永久无法回收
                        mPollRunnable = null
                    }
                }
            }
            mPollRunnable = poll
            mHandler.postDelayed(poll, FIRST_POLL_DELAY_MS)
        }
        // EnterForumTabFragment 未重写 onResume, 用其声明的 onPrimary(Tab选中时触发)。
        // 独立隔离: onPrimary 被混淆改名时不应连带放弃下方 onResume 兜底
        try {
            hookAfterMethod(enterFragmentClass, "onPrimary") { param ->
                startPolling(param.thisObject)
            }
        } catch (tr: Throwable) {
            logBoth("PurgeEnter: onPrimary 注册失败 -- $tr")
        }
        // 应用切后台再回来时若停在进吧Tab, onPrimary不会重触发, 用基类 onResume 兜底
        try {
            hookAfterMethod("androidx.fragment.app.Fragment", "onResume") { param ->
                if (enterFragmentClass.isInstance(param.thisObject)) {
                    startPolling(param.thisObject)
                }
            }
        } catch (tr: Throwable) {
            logBoth("PurgeEnter: onResume 兜底注册失败 -- $tr")
        }
        if (!purge) return
        // 双tab页 Java 层根治(2026-12-05): 宿主 schema 重写器链(hs6→n66)会把
        // 白名单模块(hybrid-main-forumtab 等 15 个)的 H5 URL 无差别追加
        // "/hybrid" 段。/hybrid 页面按 AB 实验 22.13_forumentry_new_a 渲染双tab页
        // (实验名自带版本号, 与"22.13 起出现/22.12 正常"吻合)。H5 层
        // location.replace 回 mainPage 无效——再次导航仍过宿主 loadUrl 被再
        // 追加 /hybrid, 死循环(真机实证"还是双tab"的根因)。
        // 剥离层位(2026-12-07 注释纠偏, 反编译实证): TbWebView.loadUrl(String)
        // 体内 ht8.i(str)→q66.a 会在本 before 改参"之后"对已剥离的 mainPage
        // 重新追加 /hybrid(q66 白名单守卫只挡"已含 /hybrid"的 URL), 单参层
        // 改参对重写器是自撤消的 no-op——旧注释"before 改参可夺回"不成立。
        // 实际收口在 MonitorWebView.loadUrl(String,Map) 双参层(覆写体直调
        // super, 体内无重写器): 无论入口在哪, 最终以双参形态到达真实 WebView
        // 时剥离即最终生效。单参钩点保留作探针留痕(命中日志可佐证双tab问题
        // 是否存在), 真正兜底靠下方双参钩点。只动 mainPage 的 /hybrid 段,
        // 其它模块的 /hybrid 重写(官方语义, 离线包寻址等)不受影响。
        try {
            hookBeforeMethod("com.baidu.tieba.browser.TbWebView", "loadUrl", String::class.java) { param ->
                val url = param.args[0] as? String ?: return@hookBeforeMethod
                val idx = url.indexOf("/mo/q/hybrid-main-forumtab/mainPage/hybrid")
                if (idx >= 0) {
                    val fixed = url.substring(0, idx + "/mo/q/hybrid-main-forumtab/mainPage".length) +
                        url.substring(idx + "/mo/q/hybrid-main-forumtab/mainPage/hybrid".length)
                    param.args[0] = fixed
                    logBoth("PurgeEnter: 双tab页根治 loadUrl 剥 /hybrid -> $fixed")
                }
            }
        } catch (tr: Throwable) {
            logBoth("PurgeEnter: TbWebView.loadUrl 双tab根治注册失败 -- $tr")
        }
        // 2026-12-05 真机二次实锤: 用户(hidden home, 冷启直落进吧)设备上进吧
        // WebView 加载了 mainPage/hybrid 却全程未触发上面的单参钩点(20:55 会话
        // 2005018 补派发完成后零模块活动, 页面双tab)——宿主存在不经过
        // TbWebView.loadUrl(String) 的加载路径。下移一层钩 MonitorWebView(所有
        // 宿主 WebView 的最终汇合点, extends NestedScrollingWebView extends
        // android.webkit.WebView; 单参 loadUrl 未覆写、双参 loadUrl(String,Map)
        // 覆写后直调 super)的双参重载, 无论入口在哪最终都过此处。单参未覆写
        // 无法按名钩(调用的是系统 WebView.loadUrl(String)), 双参覆盖双参入口;
        // H5 内部跳转走 shouldOverrideUrlLoading→上层再调回 loadUrl, 亦汇合。
        try {
            hookBeforeMethod(
                "com.baidu.tieba.browser.webview.monitor.MonitorWebView", "loadUrl",
                String::class.java, Map::class.java
            ) { param ->
                val url = param.args[0] as? String ?: return@hookBeforeMethod
                val idx = url.indexOf("/mo/q/hybrid-main-forumtab/mainPage/hybrid")
                if (idx >= 0) {
                    val fixed = url.substring(0, idx + "/mo/q/hybrid-main-forumtab/mainPage".length) +
                        url.substring(idx + "/mo/q/hybrid-main-forumtab/mainPage/hybrid".length)
                    param.args[0] = fixed
                    logBoth("PurgeEnter: 双tab页根治 MonitorWebView.loadUrl 剥 /hybrid -> $fixed")
                }
            }
        } catch (tr: Throwable) {
            logBoth("PurgeEnter: MonitorWebView.loadUrl 双tab根治注册失败 -- $tr")
        }
    }

    private fun collectWebViews(view: View, out: MutableList<android.webkit.WebView>) {
        if (view is android.webkit.WebView) {
            out.add(view)
            return
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                collectWebViews(view.getChildAt(i), out)
            }
        }
    }

    companion object {
        private const val FIRST_POLL_DELAY_MS = 100L
        private const val POLL_INTERVAL_MS = 1000L
        // 快拍窗口与间隔(2026-12-13): 进吧后前10秒每250ms注入一拍, H5加载
        // 慢或文档重载时净化至多滞后一拍(250ms)而非1秒; 10秒后回慢拍,
        // 稳态开销与旧版相同
        private const val FAST_POLL_WINDOW_MS = 10000L
        private const val FAST_POLL_INTERVAL_MS = 250L
        // 1小时兜底上限(墙钟计, 快慢拍混跑下不再等价于拍数)
        private const val MAX_POLL_DURATION_MS = 3600_000L
        // 连续 15 秒不可见即停止轮询(防 fragment 强引用长持 + 每秒空转)
        private const val MAX_INVISIBLE_STREAK_MS = 15000L

        // 进吧页 H5 净化脚本已迁至 assets/PurgeEnter.js、足迹兜底脚本迁至
        // assets/PurgeEnterFootFix.js(2026-11-17, 行为不变):
        // PurgeEnter.js —— 进吧页 H5 内容(吧单横幅/标签均为图片素材, 无法按文案
        // 匹配), 分三步执行: 步骤1: "一键签到"→白底灰圆环深色字的圆形小图标"签",
        // 保留在搜索栏右侧原位; 步骤2: 文本精确为"展开"的按钮(首次加载/下拉刷新后)
        // 自动点击展开; 步骤3: 列表展开完成(forum-list 带 unfold 类且高度>500)并
        // 稳定200ms后, 以"我关注的吧"区块为锚点隐藏其后兄弟区块(吧单来袭等),
        // 并按文案隐藏"创建吧"单元格(40~400px)。收起状态下屏蔽会破坏H5展开时的
        // 高度计算导致整页塌陷白屏, 故必须门控。关注吧不足一屏时列表默认全显、
        // 无展开键, 走"无展开/收起键且 forum-list 可见"的旁路直接屏蔽(同样稳定200ms)。
        // 脚本幂等: 动作扫描(改写/隐藏均为幂等操作)每次注入都执行; window 标记
        // 只短路 observer/心跳注册防重复挂载(2026-11-24 短路收窄, 见 JS 文件头)。
        // PurgeEnterFootFix.js —— 隐藏首页修复: 隐藏底栏"首页"Tab后, 贴吧原生侧
        // 进吧H5读取本机访问足迹的 JSAPI(system.getHistoryForumData)返回空, H5以
        // 空列表(history=[])请求 /c/f/forum/gethistoryforum, 服务端不返回足迹数据,
        // "我的足迹"整块消失。原生读写存储分离且写入不受影响, 无从原生侧修复,
        // 只能在H5层兜底: 1. 用localStorage做足迹备份: 从forumTab.forumData缓存或
        // __tsFootBackup取最近一次非空足迹列表; 2. 拦截XHR, 请求体中history=[]时
        // 改写为备份列表, 服务端即可正常返回; 3. 拦截localStorage写入, 空结果不许
        // 覆盖forumTab.forumData中的非空足迹。开启隐藏首页前若从未显示过足迹
        // (无备份可取), 无法凭空补数据, 维持原样。
        // 首屏补偿(2026-12-06): H5 在组件 setup 时立即发起首次足迹拉取, 早于
        // 本 hooker 的注入首拍(onPrimary 后 100ms, WebView 加载快时页面 setup
        // 先完成), 首次请求带空 history 出去 → 首屏无足迹("刷新才显示"根因)。
        // 脚本在 XHR 拦截就位后镜像宿主 native→H5 中继(so8.c 的 Event(
        // naNotify)+document.dispatchEvent)补发 forumTab.didAppear, 该 key
        // 在 main-page 的 notify 处理里非用户点击时精确只重拉足迹(w), 无列表
        // 刷新副作用; 3 次退避、足迹块渲染出即停, 详见 JS 内注释。
        // 双tab页纠正脚本 PurgeEnterForumFix.js —— 进吧 WebView 落双tab页
        // ("我的吧/吧广场")的两条来源路径(forumConcern 下发页 / mainPage 被
        // 服务端追加 /hybrid 子路由, 详见该文件头注释)统一在 H5 层按页面
        // 路径命中并 replace 回标准 mainPage。脚本按 location.pathname 判定,
        // mainPage 上短路返回不产生任何副作用; replace 无返回栈条目, 返回
        // 行为不变。
        // 注入顺序: 先于净化脚本执行——净化脚本的动作选择器在双tab页上没有
        // 匹配目标(无"一键签到"/"展开"), 先 replace 换页可让净化脚本在换页
        // 完成后的 mainPage 上一轮就位。
    }
}
