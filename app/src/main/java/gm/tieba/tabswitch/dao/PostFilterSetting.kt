package gm.tieba.tabswitch.dao

// 声明顺序即屏蔽页的展示顺序。主键沿用旧设置，缺少子键时只过滤首页。
internal enum class PostFilterSetting(val key: String, val title: String) {
    VIDEO("purge_video", "屏蔽视频贴"),
    HELP("purge_help_post", "屏蔽求助贴"),
    REPLY("purge_reply_post", "屏蔽回复贴"),
    VOTE("purge_vote_post", "屏蔽投票贴"),
    LOTTERY("purge_lottery_post", "屏蔽抽奖贴"),
    LIVE("purge_live_post", "屏蔽直播贴"),
    BOUNTY("purge_bounty_post", "屏蔽悬赏贴"),
    GOODS("purge_goods_post", "屏蔽带货贴"),
    SCORE("purge_score_post", "屏蔽打分贴"),
    GAME_PROMO("purge_game_promo_post", "屏蔽游戏推广贴");

    val forumKey = "${key}_forum"
}
