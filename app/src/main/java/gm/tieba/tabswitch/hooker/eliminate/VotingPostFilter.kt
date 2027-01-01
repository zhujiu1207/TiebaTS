package gm.tieba.tabswitch.hooker.eliminate

import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.dao.PostFilterSetting
import gm.tieba.tabswitch.hooker.IHooker

// 屏蔽首页投票贴, 移植自 ForbidAd4TieBa 的"屏蔽投票帖"(custom_post_filter.vote):
// 投票组件两条下发路径, 22.11~22.15 五版本反编译核对键字面量均存在:
// 1) 独立卡 card_vote(22.15=nh9/nz9, e0a 注册 nz9("card_vote"), PayloadData=
//    qn9 投票数据; 旧版本数据类 he9/pf9/gg9/og9 依次 implements fs9/nt9/eu9/
//    pu9, b() 恒返 "card_vote", 注册表 qw9/zx9/qy9/fz9 挂 CardVoteView 包装)
//    ——模板键直接命中移除;
// 2) 合成卡内嵌投票分段 card_multi_vote(22.15=pv9 包装 CardPollUiState, e0a
//    注册 ry9("card_multi_vote"), 数据源 ComponentFactory.feed_poll, 渲染
//    CardPollView; 旧版本注册表挂 dv9/mw9/dx9/sx9 同指 CardPollView)——
//    外层载荷内嵌命中则整帖移除; 内层分段列表命中且无外层合成卡时整列表置空。
// 键字面量五版本恒定, 卡数据接口轮换(fs9→nt9→eu9→pu9→ov9)由 Fs9Api
// INTERFACE_CANDIDATES 候选表覆盖; 与 ScorePostFilter 相同的两级拦截
// (共享脚手架见 Fs9Api.filterTemplateList)。列表入口走 FeedListPipeline
// 收敛注册; 模板卡数据项接口 b()=卡片键/d()=载荷共享 Fs9Api 解析。
// 误伤边界: 宿主 heatTopic 家族的 card_type 值 "heatTopicVote" 是热点投票
// 话题卡(HotPostFilter 管辖), 与本功能无关——此处只按模板键 b() 判定,
// 不读 card_type, 不会与热点过滤交叉。
class VotingPostFilter : XposedContext(), IHooker {

    private val setting = PostFilterSetting.VOTE
    override fun key(): String = setting.key

    override fun hook() {
        // 列表入口 hook 统一走 FeedListPipeline(单 hook 多阶段链), 此处只注册阶段。
        // innerList 门控整列表置空(与 ScorePostFilter 口径一致): 外层入口命中投票键时
        // 仅移除条目, 防未知形态把整页清空。setList 同时被 FeedTemplateAdapter.P/R
        // 转调(外层二跳), 需 owner 结构判定纠偏, 见 Fs9Api.isOuterFeedAdapter
        FeedListPipeline.registerPostFilter(setting) { list, owner, entry ->
            Fs9Api.filterTemplateList(
                list, Fs9Api.isInnerList(owner, entry), spec
            )
        }
    }

    // 投票组件分段/独立卡键: 独立卡 nh9.b()="card_vote"(22.15 实证),
    // 合成卡内嵌分段 pv9.b()="card_multi_vote"(FeedPollExtensionKt.a/b 构造,
    // e0a 注册表同位)。两个键均为内层可渲染分段, 命中即允许内层整列表置空
    private val VOTE_TEMPLATE_KEYS = setOf("card_vote", "card_multi_vote")

    internal val spec = Fs9Api.TemplateFilterSpec(
        flatPosts = true,
        payloadCheckAllOuter = true,
        dropKeys = VOTE_TEMPLATE_KEYS,
        innerKeys = VOTE_TEMPLATE_KEYS,
        payloadPredicate = { payload -> Fs9Api.payloadHasKey(payload, VOTE_TEMPLATE_KEYS) },
    )
}
