package gm.tieba.tabswitch.hooker.eliminate

import android.content.Context
import android.content.ContextWrapper
import android.view.View
import gm.tieba.tabswitch.dao.PostFilterSetting
import gm.tieba.tabswitch.hooker.MAIN_TAB_ACTIVITY
import gm.tieba.tabswitch.util.getObjectField

internal enum class PostFilterPage {
    HOME, FORUM, OTHER;

    fun allows(setting: PostFilterSetting, enabled: Set<String> = startupKeys): Boolean =
        when (this) {
            HOME -> setting.key in enabled
            FORUM -> setting.key in enabled && setting.forumKey in enabled
            OTHER -> false
        }

    companion object {
        const val FORUM_ADAPTER = "com.baidu.tieba.forum.template.FrsTemplateAdapter"

        @Volatile
        private var startupKeys: Set<String> = emptySet()

        fun captureSettings(enabled: Set<String>) {
            startupKeys = enabled.toSet()
        }

        // 三版 PersonalizePageView / FrsFeedFragment 分别创建这两个 final 子类。
        // P/R 转调 setList 时 this 仍是外层适配器，翻页 L 也按同一来源处理。
        internal fun fromAdapter(name: String?, boundPage: () -> PostFilterPage): PostFilterPage = when (name) {
            "com.baidu.tieba.homepage.personalize.HomeTemplateAdapter" -> HOME
            FORUM_ADAPTER -> FORUM
            // 首页关注流直接用 FeedTemplateAdapter，FeedCardView 内层用 TemplateAdapter。
            // 评论、个人页等其它子类也有 setList，不能把所有非首页列表都当作吧内。
            "com.baidu.tieba.feed.list.FeedTemplateAdapter",
            "com.baidu.tieba.feed.list.TemplateAdapter" -> boundPage()
            else -> OTHER
        }

        fun forList(owner: Any?): PostFilterPage {
            val pass = Fs9Api.currentPass()
            pass?.postPage?.let { return it }
            val page = fromAdapter(owner?.javaClass?.name) {
                // 兼容窗口三版均先绑定 RecyclerView 再灌入分段。按类型读取当前
                // 适配器声明的 RecyclerView，避免后台回调误用前台 Activity。
                val view = runCatching { getObjectField(owner, "androidx.recyclerview.widget.RecyclerView") as? View }
                    .getOrNull()
                fromContext(view?.context)
            }
            pass?.postPage = page
            return page
        }

        fun fromContext(context: Context?): PostFilterPage {
            var current = context
            repeat(8) {
                when (current?.javaClass?.name) {
                    MAIN_TAB_ACTIVITY -> return HOME
                    "com.baidu.tieba.forum.ForumActivity" -> return FORUM
                }
                current = (current as? ContextWrapper)?.baseContext ?: return OTHER
            }
            return OTHER
        }
    }
}
