package gm.tieba.tabswitch.hooker.eliminate

import gm.tieba.tabswitch.XposedContext
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 首页模板卡数据项接口的共享解析, b()=卡片键, d()=载荷。
 * 22.11 fs9 → 22.12 nt9 → 22.13 eu9 → 22.14 pu9 → 22.15.1.1 ov9 →
 * 22.15.5.0 l5a → 23.0.0.2 起 f7a。七版留档（截至 23.0.1.0）DEX 均为
 * 泛型接口，零参 b() 返回 String、d() 擦除为 Object，CardHeadUiState 实现该接口。
 * 22.12 的 f7a 是另一业务的具体类，b()/d() 均返回 String。误绑后会缓存成功，
 * 对真实卡片的 invoke 却全部失败，必须在发布两个 Method 前一起校验。
 */
object Fs9Api : XposedContext() {

    private val INTERFACE_CANDIDATES = arrayOf(
        "com.baidu.tieba.f7a", "com.baidu.tieba.l5a", "com.baidu.tieba.ov9",
        "com.baidu.tieba.pu9", "com.baidu.tieba.eu9", "com.baidu.tieba.nt9",
        "com.baidu.tieba.fs9"
    )

    @Volatile
    private var resolved = false

    @Volatile
    private var keyMethod: Method? = null

    @Volatile
    private var payloadMethod: Method? = null

    // 跨过滤器共享的反射缓存, 此前 HotPostFilter/GoodsPostFilter/LivePostFilter/
    // BountyPostFilter/GamePromoPostFilter/ScorePostFilter/FollowFilter/
    // RecommendForumFilter 各持一份相同实现的 dataListFields/mapAccessors,
    // 同一载荷类被各过滤器首遇时重复扫描继承链。钩点可能来自后台解码线程,
    // 与主线程并发, 必须用并发容器
    private val dataListFields = java.util.concurrent.ConcurrentHashMap<Class<*>, List<Field>>(16)

    private val mapAccessors =
        java.util.concurrent.ConcurrentHashMap<Class<*>, List<(Any) -> Map<*, *>?>>(16)

    // "类中声明的首个 String 返回方法"按类缓存(2026-12-07 单点化): Purge 的
    // sidewayMethodCache(synchronized+HashMap)与 PurgeAdFeedCards 的
    // fallbackKeyMethods(CHM+哨兵)逐行同构, 收敛为 CHM+哨兵单份(免锁热路径);
    // 两调用方语义完全一致(首个 String 无参方法, 解析失败负缓存)
    private val firstStringMethods = java.util.concurrent.ConcurrentHashMap<Class<*>, Any>(16)
    private val NO_METHOD = Any()

    internal fun firstStringMethod(clazz: Class<*>): Method? {
        firstStringMethods[clazz]?.let { cached ->
            return if (cached === NO_METHOD) null else cached as Method
        }
        val md = runCatching {
            clazz.declaredMethods.firstOrNull { it.returnType == String::class.java }
        }.getOrNull()?.apply { isAccessible = true }
        firstStringMethods[clazz] = md ?: NO_METHOD
        return md
    }

    fun resolveListFields(clazz: Class<*>): List<Field> {
        dataListFields[clazz]?.let { return it }
        val out = ArrayList<Field>(4)
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (!java.util.List::class.java.isAssignableFrom(field.type)) continue
                field.isAccessible = true
                out.add(field)
            }
            current = current.superclass
        }
        dataListFields[clazz] = out
        return out
    }

    // 对象上无参 Map 返回值方法取值器(含一级对象字段的方法), 按类缓存;
    // gs9/bg 族卡参数不经字段直接暴露, 只能从这些方法拿
    fun resolveMapAccessors(clazz: Class<*>): List<(Any) -> Map<*, *>?> {
        mapAccessors[clazz]?.let { return it }
        val out = ArrayList<(Any) -> Map<*, *>?>(4)
        for (method in clazz.methods) {
            if (method.parameterCount != 0) continue
            if (!Map::class.java.isAssignableFrom(method.returnType)) continue
            method.isAccessible = true
            out.add { obj -> runCatching { method.invoke(obj) as? Map<*, *> }.getOrNull() }
        }
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (field.type.isPrimitive || field.type == String::class.java) continue
                try {
                    field.isAccessible = true
                } catch (ignored: Throwable) {
                    continue
                }
                for (method in field.type.methods) {
                    if (method.parameterCount != 0) continue
                    if (!Map::class.java.isAssignableFrom(method.returnType)) continue
                    method.isAccessible = true
                    out.add { obj ->
                        runCatching {
                            val inner = field.get(obj) ?: return@runCatching null
                            method.invoke(inner) as? Map<*, *>
                        }.getOrNull()
                    }
                }
            }
            current = current.superclass
        }
        mapAccessors[clazz] = out
        return out
    }

    // 快路径先行: resolved 为 volatile, 已解析时零锁直返——本方法挂在每页列表
    // 过滤的入口上(管线 10 阶段 × 每页多列表), @Synchronized 全方法锁在
    // resolved 后的每次调用都是纯白付。仅未解析的首调进锁
    fun resolve(): Boolean {
        if (resolved) return keyMethod != null
        return resolveLocked()
    }

    internal fun cardMethods(clazz: Class<*>): Pair<Method, Method>? {
        if (!clazz.isInterface) return null
        return runCatching {
            val key = clazz.getMethod("b")
            val payload = clazz.getMethod("d")
            if (key.returnType != String::class.java || payload.returnType != Any::class.java ||
                Modifier.isStatic(key.modifiers) || Modifier.isStatic(payload.modifiers)
            ) return null
            key.isAccessible = true
            payload.isAccessible = true
            key to payload
        }.getOrNull()
    }

    @Synchronized
    private fun resolveLocked(): Boolean {
        if (resolved) return keyMethod != null
        return try {
            for (name in INTERFACE_CANDIDATES) {
                val clazz = runCatching { findClass(name) }.getOrNull() ?: continue
                val (key, payload) = cardMethods(clazz) ?: continue
                keyMethod = key
                payloadMethod = payload
                break
            }
            resolved = true
            keyMethod != null
        } catch (ignored: Throwable) {
            // 失败也置 resolved: 接口不存在的旧版本上, 不置位会让 7 个 PostFilter
            // 每次 filterTemplateList 都重跳 findClass 并构造异常,热路径放大
            resolved = true
            false
        }
    }

    fun cardKey(item: Any?): String? {
        if (item == null) return null
        val method = keyMethod ?: return null
        val memo = passMemo().also { it.maybeReset(sPassGeneration.get()) }
        if (memo.keys.containsKey(item)) return memo.keys[item]
        val key = runCatching { method.invoke(item) as? String }.getOrNull()
        memo.keys[item] = key
        return key
    }

    fun cardPayload(item: Any?): Any? {
        if (item == null) return null
        val method = payloadMethod ?: return null
        val memo = passMemo().also { it.maybeReset(sPassGeneration.get()) }
        if (memo.payloads.containsKey(item)) return memo.payloads[item]
        val payload = runCatching { method.invoke(item) }.getOrNull()
        memo.payloads[item] = payload
        return payload
    }

    // ===== 跨过滤阶段的 per-item memo =====
    // FeedListPipeline 收敛为单 hook 后, 同一批条目仍被 9-10 个过滤阶段逐个
    // cardKey/cardPayload 反射 invoke(每页数百次重复调用, 而两个结果对同一
    // 条目对象恒定——各阶段均为只读判定, 不改写卡片内部状态)。以"代"为单位
    // 缓存: 管线每轮 applyStages 前递增代数, 各线程 memo 检测到代数变化即整体
    // 作废。按调用线程分桶免锁(管线执行在主线程+后台解码线程); 条目对象随页
    // 释放, memo 至多钉住单线程上一页的条目, 该线程下次过管线时清空, 有界
    // 缓存安全性完全依赖"各阶段对同一 card 只读"这一约定, 代数自增必须原子:
    // 主线程与后台解码线程并发过管线时, @Volatile 上的 ++ 是读-改-写竞态,
    // 会丢失递增使某线程 memo 跨代未作废(残留脏缓存)
    private val sPassGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    private class PassMemo {
        var generation = -1L
        val keys = java.util.IdentityHashMap<Any, String?>()
        val payloads = java.util.IdentityHashMap<Any, Any?>()

        fun maybeReset(current: Long) {
            if (generation != current) {
                generation = current
                keys.clear()
                payloads.clear()
            }
        }
    }

    private val sPassMemo = object : ThreadLocal<PassMemo>() {
        override fun initialValue(): PassMemo = PassMemo()
    }

    private fun passMemo(): PassMemo = sPassMemo.get() ?: PassMemo().also { sPassMemo.set(it) }

    // FeedListPipeline 每轮过滤前调用: 递增代数使所有线程的 memo 逐次失效
    fun beginFilterPass() {
        sPassGeneration.incrementAndGet()
    }

    // 当前管线代数: CardParamsApi 的双槽位 memo 以同一代数失效, 与本对象
    // (b()/d() memo)在每轮 applyStages 一起作废, 见 CardParamsApi.ParamMemo
    fun currentPassGeneration(): Long = sPassGeneration.get()

    // ===== 模板卡过滤器共享脚手架 =====
    // 此前 Bounty/GamePromo/Goods/Score 四个 PostFilter 各持一份逐行相同的
    // filterTemplateList 两级拦截主循环(反编译实测互相克隆 100-160 行)与
    // CardHeadUiState/Map 字段反射工具, 收敛于此: 各过滤器只声明自己的
    // 键表与判定谓词(TemplateFilterSpec), 语义与各文件原实现一一对应

    // 模板卡键: 内层 head 分段与外层合成卡(口径与 ForbidAd4TieBa 一致)
    private const val FEED_HEAD_KEY = "feed_head"

    // 外层合成卡键集合(横幅/视频/打分/推荐吧等载荷过滤共用): "common_card" +
    // "stagger_card" 此前在 Purge.BANNER_COMPOSITE_KEYS 与 PurgeAdKeys.
    // SCORING_COMPOSITE_KEYS 各持一份字面量, 收敛为单一事实源
    internal val COMPOSITE_CARD_KEYS = setOf("common_card", "stagger_card")

    // feed_head 卡的 UI 态类(类名稳定), 仅作候选判定; 类名混淆时 head 由
    // 模板键兜底。失败置位不重试(旧版本宿主上避免热路径反复构造异常),
    // volatile 发布顺序同各过滤器原实现: 结果先写, resolved 后置
    @Volatile
    private var headStateClass: Class<*>? = null

    @Volatile
    private var headStateResolved = false
    private val headStateLock = Any()

    fun resolveHeadState(): Class<*>? {
        if (headStateResolved) return headStateClass
        synchronized(headStateLock) {
            if (headStateResolved) return headStateClass
            headStateClass = runCatching {
                findClass("com.baidu.tieba.feed.component.uistate.CardHeadUiState")
            }.getOrNull()
            headStateResolved = true
            return headStateClass
        }
    }

    // 类的全部 Map 实例字段(含继承), 按类缓存
    private val elementMapFields = java.util.concurrent.ConcurrentHashMap<Class<*>, List<Field>>(16)

    fun resolveMapFields(clazz: Class<*>): List<Field> {
        elementMapFields[clazz]?.let { return it }
        val out = ArrayList<Field>(2)
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (!Map::class.java.isAssignableFrom(field.type)) continue
                field.isAccessible = true
                out.add(field)
            }
            current = current.superclass
        }
        elementMapFields[clazz] = out
        return out
    }

    // 类的全部 String 实例字段(含继承), 按类缓存。跳转 schema/标签文案等
    // 都存在数据类 final String 字段上(有专用 getter 但名字随版本轮换),
    // 按字段值判定可免疫 getter 名漂移(HotPostFilter 同型实现收编)
    private val elementStringFields = java.util.concurrent.ConcurrentHashMap<Class<*>, List<Field>>(16)

    fun resolveStringFields(clazz: Class<*>): List<Field> {
        elementStringFields[clazz]?.let { return it }
        val out = ArrayList<Field>(4)
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (field.type != String::class.java) continue
                field.isAccessible = true
                out.add(field)
            }
            current = current.superclass
        }
        elementStringFields[clazz] = out
        return out
    }

    // 文本组件可能使用 SpannableStringBuilder 等 CharSequence 实现, 不能只看
    // String 字段。按字段形状读取可覆盖 feed_tag 的富文本内容并避开混淆字段名。
    private val elementCharSequenceFields =
        java.util.concurrent.ConcurrentHashMap<Class<*>, List<Field>>(16)

    fun resolveCharSequenceFields(clazz: Class<*>): List<Field> {
        elementCharSequenceFields[clazz]?.let { return it }
        val out = ArrayList<Field>(2)
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (!CharSequence::class.java.isAssignableFrom(field.type)) continue
                field.isAccessible = true
                out.add(field)
            }
            current = current.superclass
        }
        elementCharSequenceFields[clazz] = out
        return out
    }

    // 类的全部非基本数据对象实例字段(含继承), 按类缓存; String/Map/List 及
    // 基本类型排除——调用方用于一层嵌套深入, 容器类型自会被各自的 resolve* 遍历
    private val elementObjectFields = java.util.concurrent.ConcurrentHashMap<Class<*>, List<Field>>(16)

    fun resolveObjectFields(clazz: Class<*>): List<Field> {
        elementObjectFields[clazz]?.let { return it }
        val out = ArrayList<Field>(2)
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                val type = field.type
                if (type.isPrimitive) continue
                if (type == String::class.java) continue
                if (Map::class.java.isAssignableFrom(type)) continue
                if (List::class.java.isAssignableFrom(type)) continue
                field.isAccessible = true
                out.add(field)
            }
            current = current.superclass
        }
        elementObjectFields[clazz] = out
        return out
    }

    // 合成卡载荷内的内层卡是否含给定模板键(Goods/Score 同构实现收编)
    fun payloadHasKey(payload: Any, keys: Set<String>): Boolean {
        return payloadHasCardKey(payload) { it in keys }
    }

    fun payloadHasCardKey(payload: Any, predicate: (String) -> Boolean): Boolean {
        for (field in resolveListFields(payload.javaClass)) {
            val inner = runCatching { field.get(payload) as? List<*> }.getOrNull() ?: continue
            for (element in inner) {
                if (element == null) continue
                val key = cardKey(element)
                if (key != null && predicate(key)) return true
            }
        }
        return false
    }

    // 合成卡载荷内的内层卡是否含 feed_head 且命中谓词(Bounty/GamePromo 同构
    // 实现收编): 经 CardHeadUiState 实例(类名稳定)或内层卡键 feed_head 双路定位
    fun payloadHasHead(
        payload: Any,
        alternativeKeys: Set<String> = emptySet(),
        predicate: (Any) -> Boolean,
    ): Boolean {
        val headClass = resolveHeadState()
        for (field in resolveListFields(payload.javaClass)) {
            val inner = runCatching { field.get(payload) as? List<*> }.getOrNull() ?: continue
            for (element in inner) {
                if (element == null) continue
                val viaClass = headClass?.isInstance(element) == true
                if (!viaClass) {
                    val key = cardKey(element) ?: continue
                    if (key in alternativeKeys) return true
                    if (key != FEED_HEAD_KEY) continue
                }
                if (predicate(element)) return true
            }
        }
        return false
    }

    // 合成卡载荷内的内层 feed_head 元素(CardHeadUiState, 卡片作者栏); 无则 null。
    // 双路定位口径与 payloadHasHead 一致
    fun payloadHeadElement(payload: Any): Any? {
        val headClass = resolveHeadState()
        for (field in resolveListFields(payload.javaClass)) {
            val inner = runCatching { field.get(payload) as? List<*> }.getOrNull() ?: continue
            for (element in inner) {
                if (element == null) continue
                val viaClass = headClass?.isInstance(element) == true
                if (!viaClass && cardKey(element) != FEED_HEAD_KEY) continue
                return element
            }
        }
        return null
    }

    // 过滤规格: 各 PostFilter 声明自己的键表与判定谓词
    // - dropKeys: 独立卡直接移除的模板键
    // - innerKeys: dropKeys 中属于内层分段组件的键, 命中才允许整列表置空
    //   (独立卡直接移除即可, 否则不含合成卡的列表会被误整页清空)
    // - headPredicate: feed_head 载荷(CardHeadUiState)直接判定, 命中标记 innerBlocked
    // - payloadPredicate: 外层合成卡载荷判定, 命中整帖移除
    // - payloadCheckAllOuter: 对任意非 head/命中键的外层卡也做载荷探测
    // - flatPosts: 遇到 feed_head 时按连续的已知分段判定整帖
    // - segmentPredicate: 平铺帖分段判定(不设 dropKeys 键的组件也参与): 外层
    //   flatPosts 扫描中对 POST_PARTS 内每个已知分段卡取载荷判定, 命中标记
    //   innerBlocked(整帖边界与 headPredicate 命中共用 blockedPostEnd 的
    //   "连到 social_bar/card_interact_bar 为止"口径)。与 headPredicate 的差异:
    //   headPredicate 只看 feed_head, segmentPredicate 看全部已知分段——抽奖蓝框
    //   (feed_tag)是帖内独立分段而非头部符号, 不设它则平铺形态永远漏拦
    class TemplateFilterSpec(
        val dropKeys: Set<String>,
        val innerKeys: Set<String> = emptySet(),
        val headPredicate: ((Any) -> Boolean)? = null,
        val payloadPredicate: ((Any) -> Boolean)? = null,
        val payloadCheckAllOuter: Boolean = false,
        val flatPosts: Boolean = false,
        val segmentPredicate: ((String, Any) -> Boolean)? = null,
    )

    // 入口名推断"是否内层分段列表"的 owner 纠偏。TemplateAdapter.setList 不只被
    // 内层分段适配器调用: FeedTemplateAdapter 的 P/R/L 内部转调 setList
    // (jadx_2214origin 实证, FeedTemplateAdapter extends TemplateAdapter), 外层
    // 首页列表必以 "setList" 二跳过管线。仅凭入口名会把外层误判为内层——
    // Bounty/GamePromo 的 feed_head 命中项在外层第一跳只标记不移除, 存活进二跳
    // 后经"整列表置空"分支可把整套适配器数据清空(首页条件性整页白屏)。
    // owner 结构判定纠偏: FeedTemplateAdapter 及其子类按外层处理(置空分支失效
    // 方向为 fail-open, 最坏只是内层置空兜底不生效, 不会误清页); 真内层分段
    // 适配器(CommentTemplateAdapter/PersonPageTemplateAdapter/CommentFloorView
    // 匿名子类, 22.14 全量检索实证)均非其子类, 内层行为不变
    @Volatile
    private var outerAdapterClass: Class<*>? = null

    @Volatile
    private var outerAdapterResolved = false

    fun isOuterFeedAdapter(owner: Any?): Boolean {
        if (owner == null) return false
        if (!outerAdapterResolved) {
            outerAdapterClass = runCatching {
                findClass("com.baidu.tieba.feed.list.FeedTemplateAdapter")
            }.getOrNull()
            outerAdapterResolved = true
        }
        return outerAdapterClass?.isInstance(owner) ?: false
    }

    /**
     * 复制式过滤公共骨架(收编自 PurgeAd/MsgCenterPurge/Purge/HotPostFilter/
     * FollowFilter/RecommendForumFilter/PurgeVideo/LivePostFilter 逐字同构的
     * 手写主循环): 不原地 removeIf(入参可能为不可变列表, 原地删会抛异常击穿
     * 宿主), 命中时才复制新列表, 无命中返回原列表引用零分配。
     *
     * @param isDrop 条目移除谓词(纯 item 驱动); null 条目口径由谓词决定
     *               —— 多数调用点按 fail-open 惯例保留, MsgCenterPurge 的
     *               广播/频道两处与各自旧实现一致选择剔除
     */
    fun filterCopy(list: List<*>, isDrop: (Any?) -> Boolean): List<*> {
        var out: MutableList<Any?>? = null
        for (i in list.indices) {
            val item = list[i]
            val drop = isDrop(item)
            if (drop && out == null) {
                out = ArrayList(list.size)
                for (j in 0 until i) out.add(list[j])
            } else if (!drop && out != null) {
                out.add(item)
            }
        }
        return out ?: list
    }

    internal val GOODS_KEYS = setOf("feed_link_store", "feed_landmine_goods", "feed_store")
    internal val BOOKING_KEYS = setOf("feed_mount_book")

    // 七版注册表 qw9/zx9/qy9/fz9/e0a/baa/uba 均有这些键。商品和预约可混排，
    // 无论哪个开关开启，都要走到同一帖尾。是否屏蔽只由当前过滤规格决定。
    private val POST_PARTS = setOf(
        "title", "abstract", "pic", "multi_pic", "multi_pic_grid", "img_text", "feed_mix",
        "feed_pic_content", "feed_pic_single", "feed_tag", "feed_forum_tag", "feed_tips",
        "feed_interaction", "feed_discuss", "feed_voice", "card_single_link", "card_multi_link",
        "card_multi_link_mount", "card_reply_mount", "feed_mount", "feed_mount_host",
        "feed_origin_mount", "feed_download", "card_multi_vote", "feed_score", "feed_score_mount"
    ) + GOODS_KEYS + BOOKING_KEYS

    // 返回帖尾后一位。只跨过已知帖内组件，下一帖头、独立卡、未知键和 null 留给外层处理。
    private inline fun scanPostParts(list: List<*>, from: Int, visit: (String) -> Unit): Int {
        for (i in from until list.size) {
            val key = cardKey(list[i]) ?: return i
            if (key == "social_bar" || key == "card_interact_bar") return i + 1
            if (key !in POST_PARTS) return i
            visit(key)
        }
        return list.size
    }

    private fun isSinglePost(list: List<*>): Boolean {
        // 内层 setList 也可能只有正文分段，没有帖头。
        val from = if (cardKey(list[0]) == FEED_HEAD_KEY) 1 else 0
        return scanPostParts(list, from) {} == list.size
    }

    // 从头段向后找边界，整段判完再复制，连续命中也只使用原列表坐标。
    // segmentPredicate: 平铺帖已知分段(feed_tag 等 POST_PARTS 组件)的载荷判定,
    // 命中与 headPredicate 命中等价——整帖按 blockedPostEnd 边界整体移除
    private fun blockedPostEnd(list: List<*>, start: Int, spec: TemplateFilterSpec): Int {
        var blocked = spec.headPredicate?.let { predicate ->
            cardPayload(list[start])?.let(predicate)
        } == true
        var end = list.size
        for (index in start + 1 until list.size) {
            val key = cardKey(list[index])
            if (key == null) {
                end = index
                break
            }
            if (key == "social_bar" || key == "card_interact_bar") {
                return if (blocked) index + 1 else start
            }
            if (key !in POST_PARTS) {
                end = index
                break
            }
            if (key in spec.innerKeys) blocked = true
            if (!blocked && spec.segmentPredicate != null) {
                val payload = runCatching { cardPayload(list[index]) }.getOrNull()
                if (payload != null && spec.segmentPredicate.invoke(key, payload)) blocked = true
            }
        }
        return if (blocked) end else start
    }

    // 两级拦截主循环(收编自 Bounty/GamePromo/Goods/Score 的逐字同构实现),
    // 返回原列表表示无需修改:
    // - 内层分段列表(feed_head/title/... 渲染必经 TemplateAdapter.setList):
    //   内层键/head 命中且该列表无外层合成卡时整列表置空, 该帖无内容可渲染;
    // - 外层入口(g0/j0/L/P/R): 只移除命中卡或已确定边界的平铺帖
    fun filterTemplateList(list: List<*>?, innerList: Boolean, spec: TemplateFilterSpec): List<*>? {
        if (list == null || list.isEmpty()) return list
        if (!resolve()) return list
        var out: MutableList<Any?>? = null
        var innerBlocked = false
        var hasOuterComposite = false
        // setList 也被推荐列表复用。仅在单帖分段列表中允许按商品/预约键清空，
        // 混排的独立卡、未知卡和多个帖头一律按外层边界处理。
        val singlePost = innerList && (!spec.flatPosts || isSinglePost(list))
        var skipUntil = 0
        for (i in list.indices) {
            if (i < skipUntil) continue
            val item = list[i]
            var drop = false
            if (item != null) {
                val key = cardKey(item)
                if (key == FEED_HEAD_KEY && spec.flatPosts && !singlePost) {
                    skipUntil = blockedPostEnd(list, i, spec)
                    drop = skipUntil > i
                } else if (spec.flatPosts && !singlePost && key != null && key in POST_PARTS &&
                    spec.segmentPredicate != null
                ) {
                    // 无头段平铺帖兜底: 首页推荐流存在不以 feed_head 开头的条目形态
                    // (头段被服务端折叠或列表切片导致), feed_tag 等分段卡直挂外层时
                    // 不会被上面 feed_head 分支扫到。命中即回溯移除本帖已扫过的
                    // 连续分段(从当前 i 回到上一未知键/null 键之后), 边界口径与
                    // blockedPostEnd 一致: 只吃 POST_PARTS 已知分段, 未知键与 null
                    // 保留给下一轮判定, 防跨帖误删
                    val payload = runCatching { cardPayload(item) }.getOrNull()
                    if (payload != null && spec.segmentPredicate.invoke(key, payload)) {
                        drop = true
                        var back = i - 1
                        while (back >= 0) {
                            val backKey = cardKey(list[back])
                            if (backKey == null || backKey !in POST_PARTS) break
                            if (backKey in COMPOSITE_CARD_KEYS) break
                            if (out == null) {
                                out = ArrayList(list.size)
                                for (j in 0 until back) out.add(list[j])
                            } else {
                                // out 已建(前段有 drop): 回溯段仍需从 out 尾部弹出
                                while (out.size > back) out.removeAt(out.size - 1)
                            }
                            back--
                        }
                        skipUntil = i + 1
                    }
                } else if (key in COMPOSITE_CARD_KEYS) {
                    hasOuterComposite = true
                    val payload = runCatching { cardPayload(item) }.getOrNull()
                    if (payload != null && spec.payloadPredicate?.invoke(payload) == true) drop = true
                } else if (key != null && key in spec.dropKeys) {
                    drop = true
                    if (key in spec.innerKeys) innerBlocked = true
                } else if (key == FEED_HEAD_KEY && spec.headPredicate != null) {
                    // 内层分段列表: feed_head 的载荷即 CardHeadUiState, 直接判定
                    val head = runCatching { cardPayload(item) }.getOrNull()
                    if (head != null && spec.headPredicate.invoke(head)) innerBlocked = true
                } else if (spec.payloadCheckAllOuter && spec.payloadPredicate != null) {
                    // Bounty/GamePromo 口径: 任意其他外层卡键也做载荷内 head 探测
                    val payload = runCatching { cardPayload(item) }.getOrNull()
                    if (payload != null && spec.payloadPredicate.invoke(payload)) drop = true
                }
            }
            if (drop && out == null) {
                out = ArrayList(list.size)
                for (j in 0 until i) out.add(list[j])
            } else if (!drop) {
                out?.add(item)
            }
        }
        if (singlePost && innerBlocked && !hasOuterComposite) {
            return ArrayList<Any?>()
        }
        return out ?: list
    }

    // 独立卡+合成卡两级键过滤(收编自 Purge 横幅/PurgeVideo/PurgeAdScoring/
    // RecommendForumFilter/LivePostFilter 五处手写主循环): 独立模板卡命中
    // dropKeys 移除条目; 合成卡(compositeKeys)取载荷交 payloadPredicate 判定,
    // 命中整帖移除。复制式过滤, 无命中返回原列表; Fs9Api 未解析(旧版本宿主)
    // 时跳过不拦。判定谓词返回 false = 不移除该帖。
    // payloadCheckAllOuter=false(收编自 Purge 横幅/PurgeAdScoring 口径):
    // 仅 compositeKeys 的卡探测载荷——banner/打分卡服务端只以
    // common_card/stagger_card 外壳下发;
    // =true(收编自 PurgeVideo/RecommendForum/LivePost 原实现口径):
    // 对任意非 dropKeys 命中的条目都探测载荷——宿主还存在其它形态的合成卡
    // (如 home_delegate_card, 实时热点卡以它为外壳内嵌 BaseCardInfo 列表,
    // 见 HotPostFilter 头注释), 该形态内嵌视频/直播/推荐吧时不探测即漏拦。
    // LivePostFilter 无独立模板键, dropKeys 传空集、谓词表达"载荷含直播 head 即删"
    fun filterByCardKeys(
        list: List<*>?,
        dropKeys: Set<String>,
        compositeKeys: Set<String> = COMPOSITE_CARD_KEYS,
        payloadCheckAllOuter: Boolean = false,
        dropKeyPredicate: (String) -> Boolean = { false },
        payloadPredicate: (Any) -> Boolean,
    ): List<*>? {
        if (list == null || list.isEmpty()) return list
        if (!resolve()) return list
        return filterCopy(list) { item ->
            if (item == null) return@filterCopy false
            val key = cardKey(item)
            if (key != null && (key in dropKeys || dropKeyPredicate(key))) return@filterCopy true
            // 宽口径(payloadCheckAllOuter=true)对任意未命中键(含 null 键)探测载荷;
            // 窄口径仅合成键探测, null 键/其它键保持原样——与五份原实现逐一对应
            if (payloadCheckAllOuter || (key != null && key in compositeKeys)) {
                val payload = runCatching { cardPayload(item) }.getOrNull()
                payload != null && payloadPredicate(payload)
            } else {
                false
            }
        }
    }
}
