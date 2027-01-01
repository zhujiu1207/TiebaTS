package gm.tieba.tabswitch.hooker.eliminate

import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.dao.PostFilterSetting
import gm.tieba.tabswitch.hooker.IHooker

// 商品既可能是独立卡，也可能出现在合成卡内部或平铺帖子中。七版组件工厂
// 都能装配 feed_store（22.12 zo9.a、23.0.1.0 l2a.a），不能仅删商品分段。
class GoodsPostFilter : XposedContext(), IHooker {

    private val setting = PostFilterSetting.GOODS
    override fun key(): String = setting.key

    override fun hook() {
        FeedListPipeline.registerPostFilter(setting) { list, owner, entry ->
            filterGoodsFeedList(list, Fs9Api.isInnerList(owner, entry))
        }
    }

    private val spec = Fs9Api.TemplateFilterSpec(
        dropKeys = Fs9Api.GOODS_KEYS,
        innerKeys = Fs9Api.GOODS_KEYS,
        payloadPredicate = { Fs9Api.payloadHasKey(it, Fs9Api.GOODS_KEYS) },
        flatPosts = true,
        payloadCheckAllOuter = true,
    )

    internal fun filterGoodsFeedList(list: List<*>?, innerList: Boolean): List<*>? =
        Fs9Api.filterTemplateList(list, innerList, spec)
}
