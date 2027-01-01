package gm.tieba.tabswitch.hooker.eliminate

/** 只由吧内适配器持有。保留模型列表以跟随增删，独立展示列表让翻页 L 能读到追加前的行数。 */
internal class ForumFeedList private constructor(
    private val source: List<*>,
    private var submitted: List<*>,
    visible: List<*>,
) : ArrayList<Any?>(visible) {
    companion object {
        fun submit(list: List<*>, filter: (List<*>) -> List<*>): ForumFeedList {
            // R → L、L → P → setList 等转调必须保留最初的模型列表。
            if (list is ForumFeedList) return list
            val snapshot = list.toList()
            return ForumFeedList(list, snapshot, filter(snapshot))
        }
    }

    /** 返回原始位置是否可能与展示位置不同，供局部刷新判断。 */
    fun refresh(filter: (List<*>) -> List<*>): Boolean {
        val wasFiltered = size != submitted.size
        // setList 后的常规通知无需再次扫描卡片。相同长度的替换和重排也要按对象身份识别。
        if (source.size == submitted.size && source.indices.all { source[it] === submitted[it] }) {
            return wasFiltered
        }
        val snapshot = source.toList()
        val visible = filter(snapshot)
        clear()
        addAll(visible)
        submitted = snapshot
        return wasFiltered || visible.size != snapshot.size
    }
}
