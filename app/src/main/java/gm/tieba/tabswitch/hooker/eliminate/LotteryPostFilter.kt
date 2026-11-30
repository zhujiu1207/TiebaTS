package gm.tieba.tabswitch.hooker.eliminate

import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.hooker.IHooker

// 屏蔽首页抽奖贴。22.15 新增功能, 仅按 22.15 形状取证设计, 不做旧版本兼容。
// 判定依据(22.15 实证): 抽奖贴在首页推荐流模板卡上不携带 ThreadData 级的
// is_activity/act_info 字段(首页模板卡数据链 ov9/bk9/go9 与 ThreadData 无关,
// 全工程检索排除), 唯一可见特征是服务端下发的 FeedHeadSymbol 头部标签:
//   - type=1 → 文本标签(EnableDegradeTextData, 22.15 混淆名 al9), 文本即
//     FeedHeadText.text, 实机形态为「抽奖进行中/抽奖未开始/抽奖已关闭/
//     抽奖已结束」(ThreadData 侧标签资源 0x7f0f0d31~34 的同源文案);
//   - type=4 → 双图标标签(EnableDegradeStackData, 22.15 混淆名 zk9)。
// 文案是服务端下发, APK 内无字面锚点(与打分卡同型), 故按标签文本「抽奖」
// 前缀判定——四态文案共享该前缀, 普通帖头部的「已采纳/楼主/时间」等标签
// 不含此字样。
// 实现走形状扫描而非按名绑定: CardHeadUiState 类名稳定(22.15 实证), 从它的
// 头部数据对象(fk9/CardHeadData, 经一层对象字段可达)的三个标签 List 字段
// (mainData/extraData/altExtraData)反射取标签元素, 对元素 String 字段做
// 「抽奖」前缀判定, 不绑定 al9/zk9 等轮换混淆名, 标签实现类名轮换不影响判定。
// 误伤边界: 只读不写, 不触碰 ScoringComponentView 等共享视图; 「抽奖」前缀不匹配
// heatTopicVote 热点话题卡(HotPostFilter 管辖)与 card_vote 投票卡
// (VotingPostFilter 管辖), 三者互不交叉。
// 两级拦截与列表入口同 GamePromoPostFilter(共享脚手架见 Fs9Api.filterTemplateList):
// headPredicate 判独立 feed_head 段, payloadPredicate 经 payloadHasHead 探
// 测合成卡载荷内的内层 head, payloadCheckAllOuter 与 GamePromo 同口径
// (抽奖标签可能出现在任意外壳卡的头部段内)。
class LotteryPostFilter : XposedContext(), IHooker {

    override fun key(): String {
        return "purge_lottery_post"
    }

    override fun hook() {
        // 列表入口 hook 统一走 FeedListPipeline(单 hook 多阶段链), 此处只注册阶段。
        // innerList 门控整列表置空(与 Score/GamePromo 口径一致): 外层入口命中时
        // 仅移除条目, 防未知形态把整页清空。setList 同时被 FeedTemplateAdapter.P/R
        // 转调(外层二跳), 需 owner 结构判定纠偏, 见 Fs9Api.isOuterFeedAdapter
        FeedListPipeline.register { list, owner, entry ->
            Fs9Api.filterTemplateList(
                list, entry == "setList" && !Fs9Api.isOuterFeedAdapter(owner), spec
            )
        }
    }

    // 抽奖文案统一前缀: 服务端四态标签(进行中/未开始/已关闭/已结束)共享
    private val LOTTERY_TEXT_PREFIX = "抽奖"

    private val spec = Fs9Api.TemplateFilterSpec(
        dropKeys = emptySet(),
        headPredicate = { head -> isLotteryHead(head) },
        payloadPredicate = { payload -> Fs9Api.payloadHasHead(payload) { isLotteryHead(it) } },
        // 原口径同 GamePromo: 对任意非 head/命中键的外层卡都做载荷内 head 探测
        payloadCheckAllOuter = true,
    )

    // feed_head 载荷(CardHeadUiState)是否含「抽奖」前缀标签。
    // 扫描路径(22.15 结构实证): CardHeadUiState 自身的 List 字段(s/z/A)是
    // StatData 统计条目(String 值为统计键名, 无标签文案)——标签元素(al9/zk9,
    // 携带「抽奖」文案)在头部数据对象 k(fk9/CardHeadData)的 mainData/extraData/
    // altExtraData 三个 List 字段内。故须先经一层对象字段深入到 fk9, 再扫其
    // List 字段元素的 String 字段(文本标签文案存 f 字段, 构造参数 text 直存;
    // 双图标标签无文案字段, 前缀扫描只可能命中真实携带文案的标签)。
    private fun isLotteryHead(head: Any): Boolean {
        // 第一层: CardHeadUiState 的对象字段(k=headData)与 List 字段(直接挂
        // 标签列表的形态兜底, 防结构变体)
        if (hasLotteryText(head, 1)) return true
        return false
    }

    // 元素 String 字段值是否以「抽奖」开头。depth=剩余可深入对象层数:
    // 1 层覆盖 CardHeadUiState→fk9(标签列表所在层), 标签元素(al9)直接可达;
    // 防未知引用链把扫描放大成全图遍历。命中即返回, 未命中代价 = 有限字段反射。
    private fun hasLotteryText(obj: Any, depth: Int): Boolean {
        for (field in Fs9Api.resolveStringFields(obj.javaClass)) {
            val value = runCatching { field.get(obj) as? String }.getOrNull() ?: continue
            if (value.startsWith(LOTTERY_TEXT_PREFIX)) return true
        }
        // List 字段: 标签元素/统计条目逐个判定(元素本身可能又是带 String 字段的
        // 数据对象, 交给下方的对象深入统一处理)
        for (field in Fs9Api.resolveListFields(obj.javaClass)) {
            val inner = runCatching { field.get(obj) as? List<*> }.getOrNull() ?: continue
            for (element in inner) {
                if (element == null || element is String) continue
                if (hasLotteryText(element, 0)) return true
            }
        }
        if (depth <= 0) return false
        // 对象字段深入(一层): CardHeadUiState→fk9(CardHeadData); Map/对象/嵌套
        // List 已由各自 resolve* 路径覆盖, 此处只走非容器对象字段
        for (field in Fs9Api.resolveObjectFields(obj.javaClass)) {
            val nested = runCatching { field.get(obj) }.getOrNull() ?: continue
            if (hasLotteryText(nested, depth - 1)) return true
        }
        return false
    }
}
