package gm.tieba.tabswitch.hooker.eliminate

import android.view.View
import gm.tieba.tabswitch.XposedContext.Companion.findClass
import gm.tieba.tabswitch.XposedContext.Companion.hookAfterMethod
import gm.tieba.tabswitch.logBoth
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Modifier

// 三版 FrsLoadMoreViewControl.f 都用模型的非空状态决定是否显示加载页脚。
// 过滤后没有可滚动的行，滚动到底的回调无法触发，改用宿主页脚的点击加载入口。
internal fun installForumEmptyPage(forum: Class<*>, displayed: Field) {
    val control = findClass("com.baidu.tieba.forum.tab.FrsLoadMoreViewControl")
    val recycler = findClass("com.baidu.adp.widget.ListView.BdRecyclerView")
    val wrapper = findClass("com.baidu.adp.widget.ListView.BdRecyclerAdapter")
    val footer = findClass("com.baidu.tbadk.core.view.PbListView")
    fun Class<*>.instanceField(type: Class<*>) = declaredFields.single {
        it.type == type && !Modifier.isStatic(it.modifiers)
    }.apply { isAccessible = true }

    val listView = control.instanceField(recycler)
    val pageView = control.instanceField(footer)
    val getAdapter = recycler.getMethod("getAdapter")
    // 三版 BdRecyclerView.setAdapter 均将真实适配器存到 BdRecyclerAdapter 唯一的 Adapter 字段。
    val innerAdapter = wrapper.instanceField(getAdapter.returnType)
    val update = control.declaredMethods.single {
        it.returnType == Void.TYPE && !Modifier.isStatic(it.modifiers) &&
            it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType))
    }
    // 23.0.1.0 P(String)，22.15.5.0 / 22.15.1.1 O(String)，均与 i() 配对结束加载。
    // 23.1.1.0 B(String) 设置文案，z 设点击，g 关闭进度。旧版 g 会清理状态。
    val message = footer.declaredMethods.single {
        it.name in setOf("B", "P", "O") && it.parameterTypes.singleOrNull() == String::class.java &&
            it.returnType == Void.TYPE && !Modifier.isStatic(it.modifiers)
    }
    val compact = message.name == "B"
    val stopLoading = footer.getDeclaredMethod(if (compact) "g" else "i")
    val setClick = footer.getDeclaredMethod(if (compact) "z" else "N", View.OnClickListener::class.java)
    val loadMore = control.getDeclaredMethod("e")
    check(listOf(stopLoading, setClick, loadMore).all { it.returnType == Void.TYPE && !Modifier.isStatic(it.modifiers) })

    hookAfterMethod(update) { param ->
        if (param.args[0] != true || param.args[1] != true) return@hookAfterMethod
        val owner = param.thisObject
        val adapter = getAdapter.invoke(listView.get(owner))
        if (!wrapper.isInstance(adapter)) return@hookAfterMethod
        val feed = innerAdapter.get(adapter)
        if (!forum.isInstance(feed)) return@hookAfterMethod
        val rows = displayed.get(feed) as? ForumFeedList ?: return@hookAfterMethod
        if (rows.isNotEmpty()) return@hookAfterMethod
        val view = pageView.get(owner)
        val weakOwner = WeakReference(owner)
        setClick.invoke(view, View.OnClickListener {
            weakOwner.get()?.let { target ->
                runCatching { loadMore.invoke(target) }.onFailure { logBoth("吧内继续加载失败: $it") }
            }
        })
        message.invoke(view, "本页帖子已全部屏蔽，点击加载更多")
        stopLoading.invoke(view)
    }
}
