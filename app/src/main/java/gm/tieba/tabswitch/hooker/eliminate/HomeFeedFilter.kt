package gm.tieba.tabswitch.hooker.eliminate

import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.dao.PostFilterSetting
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.util.Logger

class HomeFeedFilter : XposedContext(), IHooker {

    override fun key(): String {
        return "home_feed_filter"
    }

    override fun hook() {
        FeedListPipeline.register { list, owner, entry ->
            val page = PostFilterPage.forList(owner)
            val hideHelp = page.allows(PostFilterSetting.HELP)
            val hideReply = page.allows(PostFilterSetting.REPLY)
            if (!hideHelp && !hideReply) return@register list
            val spec = when {
                hideHelp && hideReply -> both
                hideHelp -> help
                else -> reply
            }
            if (!CardParamsApi.resolve() && !loggedUnresolved) {
                loggedUnresolved = true
                Logger.log("HomeFeedFilter: 外层卡参数接口解析失败，继续检查帖头")
            }
            Fs9Api.filterTemplateList(list, Fs9Api.isInnerList(owner, entry), spec)
        }
    }

    @Volatile
    private var loggedUnresolved = false

    internal val help = createSpec(hideHelp = true, hideReply = false)
    internal val reply = createSpec(hideHelp = false, hideReply = true)
    internal val both = createSpec(hideHelp = true, hideReply = true)

    // 三版 FeedHeadExtensionKt 都识别 question_good / question_feelyou。
    // CardHeadUiState 自身携带 businessInfoMap 和 logInfoMap，不继承外层卡参数基类。
    private fun createSpec(hideHelp: Boolean, hideReply: Boolean): Fs9Api.TemplateFilterSpec {
        // 三版 question_card 可直接下发问题条目，没有帖头或 card_type。
        val questionKeys = if (hideHelp) setOf("quest_card_item") else emptySet()
        fun matches(map: Map<*, *>?): Boolean {
            val type = map?.get("card_type") as? String ?: return false
            return (hideHelp && type.startsWith("question")) || (hideReply && type == "commentForwardCard")
        }
        fun matchesHead(head: Any): Boolean = Fs9Api.resolveMapFields(head.javaClass).any { field ->
            matches(runCatching { field.get(head) as? Map<*, *> }.getOrNull())
        }
        return Fs9Api.TemplateFilterSpec(
            dropKeys = questionKeys,
            cardPredicate = { item ->
                CardParamsApi.isParamItem(item) &&
                    (matches(CardParamsApi.fMap(item)) || matches(CardParamsApi.cHolderMap(item)))
            },
            headPredicate = ::matchesHead,
            payloadPredicate = { payload -> Fs9Api.payloadHasHead(payload, questionKeys, ::matchesHead) },
            payloadCheckAllOuter = true,
            flatPosts = true,
        )
    }
}
