package gm.tieba.tabswitch.hooker.eliminate

import gm.tieba.tabswitch.bridge.XposedHelpers
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.hooker.Obfuscated
import gm.tieba.tabswitch.hooker.deobfuscation.Matcher
import gm.tieba.tabswitch.dao.AcRules.findRule
import gm.tieba.tabswitch.logBoth
import org.luckypray.dexkit.query.matchers.ClassMatcher

class PurgeVideo : XposedContext(), IHooker, Obfuscated {

    override fun key(): String {
        return "purge_video"
    }

    override fun matchers(): List<Matcher> {
        return listOf(
            // 22.11+: 视频广告组件 wn9.b(FeedVideoAdComponent,...) 组装独立的视频广告卡。
            // 类内唯一组合特征为 "videoSchemaData"+"download_bar", 方法体含 "download_bar"
            object : Matcher("purge_video_ad_video_card") {
                override val methodMatcher =
                    org.luckypray.dexkit.query.matchers.MethodMatcher.create().usingStrings("download_bar")
            }.apply {
                classMatcher = ClassMatcher.create().usingStrings("videoSchemaData", "download_bar")
                requiredVersion = "22.11.0.0"
            }
        )
    }

    override fun hook() {
        // 22.11+: 首页推荐流为模板卡片体系, 一个帖子是合成卡(common_card), 其数据载荷内含
        // 内层卡列表(feed_head/title/video/social_bar...), 视频只是内层卡之一 (实测日志证实)。
        // 仅按 key 过滤会只删掉内层 video 卡、留下帖子骨架; 参照 ForbidAd4TieBa 的做法,
        // 须在列表入口检查合成卡载荷内的内层卡, 命中 video 键则整帖移除。
        // 注意: 不能再像旧实现那样把视频组件装配方法置空, 否则合成卡内没有 video 卡,
        // 整帖判定失去依据, 只会留下帖子骨架。
        // 列表入口 hook 统一走 FeedListPipeline(单 hook 多阶段链), 此处只注册阶段
        FeedListPipeline.register { list, _, _ -> filterTemplateList(list) }

        // 22.11+: 视频广告为独立顶层卡, 禁用其装配入口。
        // 规则库只存"类名+方法名", 命中的装配方法可能带参: findAndHookMethod 按名
        // 无参精确匹配带参方法抛 NoSuchMethodError 被吞, 装配层静默失效(仅剩
        // L/P/R 过滤层)。参照 Purge.kt 插屏分支: 枚举同名全部重载逐个替换;
        // 返回值按方法实际返回类型派发安全零值(基本类型返回 null 会拆箱崩溃)
        findRule("purge_video_ad_video_card") { _, clazz, method ->
            try {
                val targets = findClass(clazz).declaredMethods.filter { it.name == method }
                if (targets.isEmpty()) {
                    logBoth("PurgeVideo: 视频广告装配入口拦截失败 -- $clazz#$method 无可匹配方法")
                }
                targets.forEach { md ->
                    runCatching {
                        hookReplaceMethod(md) { safeConstantFor(md.returnType, 0, false) }
                    }.onFailure {
                        logBoth("PurgeVideo: 视频广告装配入口拦截失败 -- ${md.name}${md.parameterTypes.contentToString()} -- $it")
                    }
                }
            } catch (ignored: Throwable) {
            }
        }

        // 显示层兜底: 视频帖卡片组件(CardVideoView)挂载时隐藏整个列表项,
        // 卸载时恢复, 防止ViewHolder复用导致普通帖被误隐藏。
        // 隐藏必须同时归零高度: RecyclerView 的测量/布局链不检查子项 visibility,
        // 只 GONE 时条目仍按原尺寸占位、仅不绘制——数据层漏拦的视频卡落到此兜底
        // 后留下"高度固定、随滚动移动"的整卡空白(2026-12-17 用户反馈: 推荐流
        // 卡片间半屏空槽)。GONE(不绘制) + height=0(不占位) 合起来才是视觉消失;
        // 原高度记入 WeakHashMap, detach 恢复时取回, 跨 holder 复用不串
        try {
            val videoViewClass = findClass("com.baidu.tieba.feed.component.CardVideoView")
            hookAfterMethod(videoViewClass, "onAttachedToWindow") { param ->
                val v = param.thisObject as android.view.View
                if (v.visibility == android.view.View.VISIBLE) {
                    // 兜底触发=数据层漏拦(键表/载荷探测没接住的卡才会走到绑定层),
                    // 每进程限一条防滚动重挂刷屏; 卡型归档进 VIDEO_TEMPLATE_KEYS
                    // 后数据层接住, 本兜底退回纯保险
                    if (sFallbackLogged.compareAndSet(false, true)) {
                        logBoth("PurgeVideo: 视频卡显示层兜底触发(数据层漏拦, 卡型未入过滤键表)")
                    }
                    recyclerViewItemRoot(v)?.let { root ->
                        if (!sZeroedRootHeights.containsKey(root)) {
                            sZeroedRootHeights[root] = root.layoutParams?.height
                                ?: android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                        }
                        root.visibility = android.view.View.GONE
                        root.layoutParams?.let { lp ->
                            lp.height = 0
                            root.layoutParams = lp
                        }
                    }
                }
            }
            hookAfterMethod(videoViewClass, "onDetachedFromWindow") { param ->
                val v = param.thisObject as android.view.View
                recyclerViewItemRoot(v)?.let { root ->
                    if (root.visibility != android.view.View.VISIBLE) {
                        root.visibility = android.view.View.VISIBLE
                        sZeroedRootHeights.remove(root)?.let { restored ->
                            root.layoutParams?.let { lp ->
                                lp.height = restored
                                root.layoutParams = lp
                            }
                        }
                    }
                }
            }
        } catch (ignored: Throwable) {
        }

        // 显示层兜底(22.11 首页模板卡): 视频贴由 HomePageCardVideoViewHolder 渲染,
        // 其基类构造(CardViewHolder(tj8))时 itemView 即整个列表项, 直接隐藏。
        // 该 ViewHolder 只会复用于视频贴, 无误隐普通帖风险, 无需恢复
        try {
            val cardViewHolderClass = findClass("com.baidu.tieba.card.holder.CardViewHolder")
            val videoHolderClass =
                findClass("com.baidu.tieba.homepage.personalize.adapter.HomePageCardVideoViewHolder")
            // 构造参数类名随版本混淆轮换, 混淆字典跨版本漂移: 逐候选尝试挂构造钩子
            // (类存在但构造签名不符时继续下一个), 全部失败时静默放弃(兜底链前置的
            // CardVideoView 钩子仍在)。
            // CardViewHolder 泛型化为 <T extends 卡片视图基类>, 构造器擦除参数=该
            // 版本的泛型上界类(七版本实证 CardViewHolder.java:13):
            // 22.11=pj8 / 22.12=yk8 / 22.13=nl8 / 22.14=ol8 / 22.15.1.1=nm8 /
            // 22.15.5.0=uv8(public abstract class uv8<T extends BaseCardInfo>,
            // classes12.dex; 视频卡数据类上界 yv8 extends uv8<cx8>) /
            // 23.0.0.2=lx8(public abstract class lx8<T extends BaseCardInfo>
            // 与 uv8 逐字同构 5407 字节; 视频卡数据类上界 px8 extends lx8<ty8>,
            // HomePageCardVideoViewHolder.java:14 <T extends px8>; 22.15.5.0 的
            // uv8/yv8 在本版 ABSENT)。
            // 22.15.5.0 起候选必须前置当版新名: nm8 在 22.15.5.0 已同名异义为
            // 下载策略类(final class nm8 extends km8), 旧 candidate
            // 经形状校验自动落空。yv8/px8 为视频 holder 实际泛型上界
            // (HomePageCardVideoViewHolder.java:14), 构造器经擦除后接受
            // px8/lx8(yv8/uv8) 实参声明, 前置可覆盖类被显式泛型化的宿主变体。
            // 注意 lx8 在 22.15.5.0 是 uv8 的具体子类(extends uv8<kx8>), 而该版
            // CardViewHolder 构造器擦除参数=uv8——精确类型匹配命不中 lx8, 该
            // 候选在 22.15.5.0 落空到 uv8(行为不变); 23.0.0.2 的擦除参数恰为
            // lx8 才是命中版(2026-12-17 审查轮回核纠正, 此前"可提前命中"注释
            // 断言失实)
            for (name in listOf(
                "com.baidu.tieba.lx8", "com.baidu.tieba.px8",
                "com.baidu.tieba.uv8", "com.baidu.tieba.yv8",
                "com.baidu.tieba.nm8", "com.baidu.tieba.rm8",
                "com.baidu.tieba.ol8", "com.baidu.tieba.nl8",
                "com.baidu.tieba.yk8", "com.baidu.tieba.pj8", "com.baidu.tieba.tj8"
            )) {
                val paramClass = runCatching { findClass(name) }.getOrNull() ?: continue
                val hooked = runCatching {
                    hookAfterConstructor(cardViewHolderClass, paramClass) { param ->
                        if (videoHolderClass.isInstance(param.thisObject)) {
                            // 构造期 GONE 是无恢复的(该 ViewHolder 只复用于视频贴);
                            // 高度同样必须归零, 否则空槽同显示层兜底(见 attach 兜底注释)。
                            // itemView 的 LayoutParams 在构造时尚未挂到 RecyclerView,
                            // 高度记入零化表, 挂载后由 attach 兜底取原值——构造 GONE
                            // 的条目 attach 时 visibility 已非 VISIBLE, 不会重入零化段,
                            // 需在此单独零化; 原高度仍入 WeakHashMap 供 detach 还原
                            (XposedHelpers.getObjectField(param.thisObject, "itemView") as? android.view.View)
                                ?.let { itemView ->
                                    itemView.visibility = android.view.View.GONE
                                    itemView.layoutParams?.let { lp ->
                                        if (!sZeroedRootHeights.containsKey(itemView)) {
                                            sZeroedRootHeights[itemView] = lp.height
                                        }
                                        lp.height = 0
                                        itemView.layoutParams = lp
                                    }
                                }
                        }
                    }
                    true
                }.getOrDefault(false)
                if (hooked) break
            }
        } catch (ignored: Throwable) {
        }
    }

    // 22.11+: 模板键 → 视频贴判定
    // 七版 FeedVideoAdComponent 都能装配 video_ad。广告开关通过 PurgeAdKeys.AD_KEYS
    // 识别当前列表项，首次见键诊断在 isAdKey 判定前执行。视频开关另查合成卡的
    // 内层键，命中时移除整帖，避免只隐藏视频视图留下空槽。
    private val VIDEO_TEMPLATE_KEYS = setOf("video", "video_card", "staggered_video", "video_ad")

    // 在适配器列表入口处过滤视频模板卡; 返回原列表表示无需修改。
    // 骨架共享于 Fs9Api.filterByCardKeys(原手写主循环已收编):
    // 独立视频卡直接移除; 合成卡载荷内的内层卡含视频则整帖移除。
    // payloadCheckAllOuter=true 保持原实现对任意非命中键条目都探测载荷的口径
    // (home_delegate_card 等其它外壳合成卡内嵌视频时不可漏)
    private fun filterTemplateList(list: List<*>?): List<*>? =
        Fs9Api.filterByCardKeys(list, VIDEO_TEMPLATE_KEYS, payloadCheckAllOuter = true) { payload ->
            Fs9Api.payloadHasKey(payload, VIDEO_TEMPLATE_KEYS)
        }

    // RecyclerView 类按缓存复用: 视频卡 attach/detach(列表滚动时高频)的父链
    // 上每层都 findClass 属重复固定开销, 解析一次即可(解析失败由 lazy 重试)
    private val sRecyclerViewClass by lazy {
        runCatching { findClass("androidx.recyclerview.widget.RecyclerView") }.getOrNull()
    }

    // 显示层兜底零化高度的原值表: attach 零化时记录, detach 还原时取回。
    // WeakHashMap 键随列表项回收, 不钉住视图; 回调均在主线程, 无并发问题。
    // 只存被本兜底零化过的 root, 不与宿主普通视图交叉
    private val sZeroedRootHeights = java.util.WeakHashMap<android.view.View, Int>()

    // 兜底触发留痕去重: 每进程一条(2026-12-17 用户反馈空槽排查引入)
    private val sFallbackLogged = java.util.concurrent.atomic.AtomicBoolean(false)

    // 沿父链找到 RecyclerView 的直接子项(即列表项根视图)
    private fun recyclerViewItemRoot(view: android.view.View): android.view.View? {
        val recyclerViewClass = sRecyclerViewClass ?: return null
        var current = view.parent as? android.view.View ?: return null
        while (true) {
            val parent = current.parent ?: return null
            // isInstance 而非类名精确相等: 宿主常用 RecyclerView 自定义子类;
            // 经宿主 ClassLoader 解析(recyclerview 不在模块编译期 classpath)
            if (recyclerViewClass.isInstance(parent)) {
                return current
            }
            if (parent !is android.view.View) return null
            current = parent
        }
    }
}
