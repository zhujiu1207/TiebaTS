package gm.tieba.tabswitch.hooker.eliminate

import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.dao.PostFilterSetting
import gm.tieba.tabswitch.hookSafely
import gm.tieba.tabswitch.logBoth
import gm.tieba.tabswitch.util.Logger
import java.lang.reflect.Modifier

// 首页模板卡列表过滤阶段: list 为灌入适配器的列表, owner 为被 hook 方法的
// thisObject(FollowFilter 用它判别 HomeTemplateAdapter), entry 为入口名
// (L/P/R/setList/v0/j0/g0, ScorePostFilter 的整列表置空只对 setList 内层分段合法)。
// 返回 null 表示未修改, 保留上一阶段结果
private typealias FeedStage = (list: List<*>?, owner: Any?, entry: String) -> List<*>?

/**
 * 首页和吧内模板卡列表过滤管线。
 *
 * FeedTemplateAdapter L/P/R、TemplateAdapter.setList、HomeTemplateAdapter v0/j0/g0
 * 这批列表入口此前被各 PostFilter 逐一独立 hook(11 处注册): 同一页推荐数据要经历
 * 11 次 Xposed 桥派发与 11 轮逐卡反射扫描, 且各过滤器各自维护的反射缓存互不共享。
 * 各列表入口按注册顺序执行过滤阶段，首页优先挂 v0 或 j0，g0 仅作注册失败兜底。
 * 各阶段语义与原先独立过滤一致(复制式过滤、无命中返回 null), 判定逻辑仍留在
 * 各过滤器内, 管线只做汇聚。
 *
 * 首个 register 调用时安装 hook: 各过滤器的 hook() 仅在自身功能开关开启时执行,
 * 无任何净化功能开启时管线不注册任何 hook, 零开销。
 */
object FeedListPipeline : XposedContext() {

    // 注册发生在启动初始化(主线程), 阶段执行发生在主线程+后台解码线程:
    // 注册表读取须同步。执行走 stagesSnapshot(volatile 不可变快照):
    // applyStages 在热路径直接读取阶段快照，避免逐次加锁复制注册表。
    private val lock = Any()
    private val stages = ArrayList<FeedStage>(8)

    @Volatile
    private var stagesSnapshot: List<FeedStage> = emptyList()

    @Volatile
    private var installed = false

    // 只限定首页帖子屏蔽项的作用域。广告、关键词等共享入口的阶段各自决定生效范围。
    internal fun registerPostFilter(setting: PostFilterSetting, stage: FeedStage) {
        register { list, owner, entry ->
            if (PostFilterPage.forList(owner).allows(setting)) stage(list, owner, entry) else list
        }
    }

    fun register(stage: FeedStage) {
        synchronized(lock) {
            stages.add(stage)
            stagesSnapshot = stages.toList()
            if (!installed) {
                installed = true
                installHooks()
            }
        }
    }

    private fun applyStages(list: List<*>?, owner: Any?, entry: String): List<*>? {
        if (list == null || list.isEmpty()) return list
        return Fs9Api.withFilterPass {
            var current: List<*> = list
            for (stage in stagesSnapshot) {
                try {
                    stage(current, owner, entry)?.let { current = it }
                } catch (tr: Throwable) {
                    logHookError("FeedListPipeline:$entry", tr)
                }
            }
            current
        }
    }

    private fun installHooks() {
        val listType = java.util.List::class.java
        var forumAdapter: Class<*>? = null
        if (PostFilterSetting.entries.any { PostFilterPage.FORUM.allows(it) }) {
            hookSafely("FeedListPipeline", "吧内列表同步") {
                val adapter = findClass(PostFilterPage.FORUM_ADAPTER)
                installForumNotifications(adapter)
                forumAdapter = adapter
            }
        }
        // 注册点逐项隔离: 单个入口类缺失(版本漂移)只损失该入口,
        // 与原先各过滤器独立注册的隔离粒度一致
        val entries = listOf(
            Triple("com.baidu.tieba.feed.list.FeedTemplateAdapter", "L", arrayOf<Any?>(listType)),
            Triple("com.baidu.tieba.feed.list.FeedTemplateAdapter", "P", arrayOf<Any?>(listType)),
            Triple(
                "com.baidu.tieba.feed.list.FeedTemplateAdapter", "R",
                arrayOf<Any?>(listType, Boolean::class.javaPrimitiveType)
            ),
            Triple("com.baidu.tieba.feed.list.TemplateAdapter", "setList", arrayOf<Any?>(listType)),
        )
        for ((clazz, method, params) in entries) {
            try {
                hookBeforeMethod(findClass(clazz), method, *params) { param ->
                    val list = param.args[0] as? List<*> ?: return@hookBeforeMethod
                    val owner = param.thisObject
                    param.args[0] = if (forumAdapter?.isInstance(owner) == true) {
                        ForumFeedList.submit(list) { applyStages(it, owner, method) ?: it }
                    } else {
                        applyStages(list, owner, method)
                    }
                }
            } catch (tr: Throwable) {
                // 核心入口注册失败=全部净化失效, 属意外情况(类在 22.x 稳定存在),
                // 双写日志便于排查; g0/j0 的预期缺失走下方静默分支
                logBoth("FeedListPipeline: $clazz#$method 注册失败 -- $tr")
            }
        }
        try {
            val homeClass = findClass("com.baidu.tieba.homepage.personalize.HomeTemplateAdapter")
            // 23.1.1.0 s0(List,boolean) 转发到 v0，旧版 g0 转发到 j0。只挂最终分派点。
            val update = listOf("v0", "j0", "g0").firstNotNullOf { name ->
                runCatching {
                    homeClass.getDeclaredMethod(name, listType, Boolean::class.javaPrimitiveType)
                        .takeIf { it.returnType == Void.TYPE && !Modifier.isStatic(it.modifiers) }
                }.getOrNull()
            }
            hookBeforeMethod(update) { param ->
                param.args[0] = applyStages(param.args[0] as? List<*>, param.thisObject, update.name)
            }
        } catch (tr: Throwable) {
            Logger.log("FeedListPipeline: HomeTemplateAdapter v0/j0/g0 未挂载(旧版本正常) -- $tr")
        }
    }

    // 兼容窗口三版 FrsFeedFragment 都会原地修改模型列表后直接通知适配器。
    // TemplateAdapter 唯一的实例 List 是 setList/L 赋值、getItemCount 读取的展示列表。
    private fun installForumNotifications(forum: Class<*>) {
        val feed = findClass("com.baidu.tieba.feed.list.FeedTemplateAdapter")
        val template = findClass("com.baidu.tieba.feed.list.TemplateAdapter")
        check(forum.superclass == feed && feed.superclass == template)
        val displayed = template.declaredFields.single {
            it.type == List::class.java && !Modifier.isStatic(it.modifiers)
        }.apply { isAccessible = true }
        val notifyAllRows = template.getMethod("notifyDataSetChanged")
        check(notifyAllRows.declaringClass == template.superclass && notifyAllRows.returnType == Void.TYPE &&
            Modifier.isFinal(notifyAllRows.modifiers) && !Modifier.isStatic(notifyAllRows.modifiers))

        fun sync(owner: Any): Boolean {
            if (!forum.isInstance(owner)) return false
            val list = displayed.get(owner) as? ForumFeedList ?: return false
            return list.refresh { applyStages(it, owner, "setList") ?: it }
        }

        hookBeforeMethod(notifyAllRows) { param -> sync(param.thisObject) }
        hookSafely("FeedListPipeline", "吧内过滤空页") {
            installForumEmptyPage(forum, displayed)
        }
        // 三版 FeedTemplateAdapter 仅 M(批量删除后刷新)、O(插入) 是 public final void(int)。
        // 原始下标在过滤后会偏移，前后任一列表有隐藏项时改为整表通知。
        val candidates = feed.declaredMethods.filter {
            it.returnType == Void.TYPE && it.parameterTypes.singleOrNull() == Int::class.javaPrimitiveType &&
                Modifier.isPublic(it.modifiers) && Modifier.isFinal(it.modifiers) && !Modifier.isStatic(it.modifiers)
        }
        val notifications = if (candidates.size == 2) candidates else candidates.filter { it.name == "M" || it.name == "O" }
        if (notifications.size != 2) logBoth("FeedListPipeline: 吧内局部刷新入口仅匹配 ${notifications.size}/2")
        for (method in notifications) {
            hookSafely("FeedListPipeline", "吧内 ${method.name}") {
                hookBeforeMethod(method) { param ->
                    if (sync(param.thisObject)) {
                        notifyAllRows.invoke(param.thisObject)
                        param.setResult(null)
                    }
                }
            }
        }
    }
}
