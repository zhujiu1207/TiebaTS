package gm.tieba.tabswitch.hooker.eliminate

import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.dao.PostFilterSetting
import gm.tieba.tabswitch.hooker.IHooker

// 三版组件注册表均有独立的 live_card 和 CardLiveView 对应的 live 分段。
// 不带直播组件的推荐仍按 feed_head 中的 recom_type 判断。
class LivePostFilter : XposedContext(), IHooker {
    private val setting = PostFilterSetting.LIVE
    override fun key(): String = setting.key

    override fun hook() {
        FeedListPipeline.registerPostFilter(setting) { list, owner, entry ->
            val filtered = Fs9Api.filterTemplateList(list, Fs9Api.isInnerList(owner, entry), spec)
            if (filtered !== list && gm.tieba.tabswitch.util.Logger.isEnabled()) {
                gm.tieba.tabswitch.util.Logger.log("live_post dropped")
            }
            filtered
        }
    }

    private val liveKeys = setOf("live", "live_card")
    internal val spec = Fs9Api.TemplateFilterSpec(
        dropKeys = liveKeys,
        innerKeys = setOf("live"),
        headPredicate = ::isLiveHead,
        payloadPredicate = { payload -> Fs9Api.payloadHasHead(payload, liveKeys, ::isLiveHead) },
        payloadCheckAllOuter = true,
        flatPosts = true,
    )

    private fun isLiveHead(head: Any): Boolean {
        for (field in Fs9Api.resolveMapFields(head.javaClass)) {
            val map = runCatching { field.get(head) as? Map<*, *> }.getOrNull() ?: continue
            if (map["recom_type"]?.toString()?.trim() == "3") return true
        }
        return false
    }
}
