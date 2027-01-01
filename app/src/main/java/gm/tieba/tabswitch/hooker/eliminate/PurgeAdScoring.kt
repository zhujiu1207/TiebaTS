package gm.tieba.tabswitch.hooker.eliminate

import gm.tieba.tabswitch.XposedContext.Companion.findClass
import gm.tieba.tabswitch.XposedContext.Companion.hookBeforeMethod
import gm.tieba.tabswitch.XposedContext.Companion.safeZeroValueFor
import gm.tieba.tabswitch.hookSafely
import gm.tieba.tabswitch.util.Logger
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

// 满意度打分卡屏蔽(NPS 调研的列表内嵌形态)。从 Purge 的全局 NPS 悬浮卡 hook
// 分裂出来: GlobalNpsCardManager.K 只掐"悬浮挂载态"(底部悬浮的 AgileCard 卡),
// 服务端另把同款打分卡作为模板卡直接下发进信息流列表——两条内嵌通道旧实现
// 均未覆盖, 22.15 用户实测"帖子内评论区氛围打分卡(图1)与吧内热门核心吧友专属
// (图2)漏拦"。本模块封三条渲染通道, 全部按未混淆的稳定键/类名定位:
//
//   1. 信息流模板卡(首页/吧内热门): 键 bawu_score_card(22.15 qe9/kia/
//      CardBawuScoreView, LayoutFactory 分发键 bawu_feedback_card 经 gm9 表
//      → ao9 解析; 22.11~22.14 同键异类), 走 FeedListPipeline 按键过滤,
//      合成卡(common_card/stagger_card)载荷内嵌时整帖移除(同 feed_banner 口径);
//   2. 帖子内评论区: 在 PbNpsCardParser 生成楼层区块前拦截问卷，
//      CommentTemplateAdapter 全量和增量入口再按 nps_card 和 comment_scoring 过滤。
//   3. 仅用评论区专用的 PbCommentScoringView 兜底。ScoringComponentView
//      也供图片查看器的 StarBottomView 使用，全局隐藏会误伤图片评分条。
//
// 各通道逐点隔离, 单通道失效只降级该通道; 键/类名均为宿主未混淆字面量,
// 漂移风险仅在宿主结构性重写打分卡时出现(届时需重新反编译核对)。
internal object PurgeAdScoring {

    // ---------- 通道1: 信息流模板卡(首页/吧内热门) ----------

    internal fun blockFeedScoringCards() {
        FeedListPipeline.register { list, _, _ -> filterScoringFeedList(list) }
    }

    private fun isScoringKey(key: String): Boolean =
        key in PurgeAdKeys.SCORING_TEMPLATE_KEYS || PurgeAdKeys.isDynamicNpsCardKey(key)

    private fun payloadHasScoringCard(payload: Any): Boolean =
        Fs9Api.payloadHasCardKey(payload, ::isScoringKey)

    // 列表入口处过滤打分模板卡; 独立卡移除条目, 合成卡内嵌移除整帖。
    // 骨架共享于 Fs9Api.filterByCardKeys(原手写主循环已收编); 合成卡键取
    // Fs9Api.COMPOSITE_CARD_KEYS 单点(原 SCORING_COMPOSITE_KEYS 字面量已并入)
    private fun filterScoringFeedList(list: List<*>?): List<*>? =
        Fs9Api.filterByCardKeys(
            list,
            PurgeAdKeys.SCORING_TEMPLATE_KEYS,
            payloadPredicate = ::payloadHasScoringCard,
            dropKeyPredicate = PurgeAdKeys::isDynamicNpsCardKey,
        )

    // ---------- 通道2: 评论区楼层问卷和评论列表模板 ----------

    internal fun blockPbNpsCard() {
        hookSafely("PurgeAdScoring", "PbNpsCardParser") {
            hookPbNpsParser(findClass(PurgeAdKeys.PB_NPS_CARD_PARSER), findClass(PurgeAdKeys.POST_PROTO))
        }
    }

    internal fun hookPbNpsParser(parser: Class<*>, post: Class<*>) {
        // 三版唯一静态 (Post, Map) → 区块方法。调用方已判定该 Post 是问卷，
        // 返回 null 会跳过该区块。若改写前面的布尔判定，问卷会落入普通楼层解析。
        val params = arrayOf(post, Map::class.java)
        val buildBlock = parser.declaredMethods.single { method ->
            Modifier.isStatic(method.modifiers) && !method.returnType.isPrimitive &&
                method.parameterTypes.contentEquals(params)
        }
        val logged = AtomicBoolean()
        hookBeforeMethod(buildBlock) { param ->
            // 直接写 result 字段为 null 不会设置桥接层的提前返回标志。
            param.setResult(safeZeroValueFor(buildBlock.returnType))
            if (Logger.isEnabled() && logged.compareAndSet(false, true)) {
                Logger.log("PurgeAdScoring: 已拦截评论区 NPS 问卷区块")
            }
        }
    }

    private fun isCommentScoringKey(key: String): Boolean =
        key == PurgeAdKeys.PB_NPS_CARD_KEY || isScoringKey(key)

    internal fun isCommentScoringCard(item: Any, key: String): Boolean {
        if (isCommentScoringKey(key)) return true
        if (key !in Fs9Api.COMPOSITE_CARD_KEYS) return false
        val payload = Fs9Api.cardPayload(item) ?: return false
        return Fs9Api.payloadHasCardKey(payload, ::isCommentScoringKey)
    }

    // ---------- 通道3: 评论区打分卡视图兜底(PbCommentScoringView) ----------

    internal fun blockPbScoringComponent() {
        // 三版模板的 b() 均调用 view.k(data)，参数类型随版本轮换，按单参 void 定位。
        try {
            val viewClass = findClass(PurgeAdKeys.PB_COMMENT_SCORING_VIEW)
            val candidates = viewClass.declaredMethods.filter { md ->
                !Modifier.isStatic(md.modifiers) &&
                    md.returnType == Void.TYPE &&
                    md.parameterTypes.size == 1 &&
                    md.name == "k"
            }
            if (candidates.size == 1) {
                hookBeforeMethod(candidates[0]) { param ->
                    val view = param.thisObject as? android.view.View ?: return@hookBeforeMethod
                    param.setResult(null)
                    view.visibility = android.view.View.GONE
                }
            }
        } catch (ignored: Throwable) {
        }
        // 22.15 实证通道2对评论区打分卡生效后, k() 不会被走到(列表灌入前条目已被
        // 移除); 本通道保留作防漂移兜底: 列表入口若因宿主重构失效, 卡片仍无法渲染
    }
}
