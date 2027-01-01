package gm.tieba.tabswitch.hooker.extra

import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.bridge.XposedHelpers
import gm.tieba.tabswitch.hookSafely
import gm.tieba.tabswitch.hooker.IHooker

/**
 * 禁用首楼双击点赞，同时保留独立点赞按钮。
 */
class ForbidDoubleClickPraise : XposedContext(), IHooker {

    override fun key(): String = "forbid_gesture"

    override fun hook() {
        hookSafely("ForbidDoubleClickPraise", "首楼双击动画通知") {
            val listener = findClass(
                "com.baidu.tieba.pb.pb.main.adapter.service.PbFirstFloorShowDoubleClickAnimationHelper" +
                    "\$createListener\$1"
            )
            blockPostGesture(listener.getDeclaredMethod("e", String::class.java), "首楼双击点赞动画")
        }

        hookSafely("ForbidDoubleClickPraise", "PbFragment 首楼双击通知") {
            // 23.1.1.0 已移除旧 PbFragment，首楼走下方 PageBrowser。
            val fragment = XposedHelpers.findClassIfExists("com.baidu.tieba.pb.pb.main.PbFragment", sClassLoader)
                ?: return@hookSafely
            for (name in listOf("ac", "Tb")) {
                val method = runCatching {
                    fragment.getDeclaredMethod(
                        name,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType
                    )
                }.getOrNull()
                if (method != null) blockPostGesture(method, "PbFragment 首楼双击通知")
            }

            val doubleClickEntry = runCatching {
                fragment.getDeclaredMethod("o4", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            }.getOrNull()
            if (doubleClickEntry != null) blockPostGesture(doubleClickEntry, "首楼双击动画通知")
        }

        // 23.1.1.0 wld.f3 与旧版 j1 都由双击传入屏幕坐标和 false，方法内执行点赞。
        hookSafely("ForbidDoubleClickPraise", "PageBrowser 首楼双击点赞") {
            val routes = listOf("wld" to "f3", "dhd" to "j1", "ocd" to "j1", "f2d" to "j1")
            val method = routes.firstNotNullOfOrNull { (name, entry) ->
                runCatching {
                    findClass("com.baidu.tieba.$name").getDeclaredMethod(
                        entry,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType
                    ).takeIf { it.returnType == Void.TYPE && !java.lang.reflect.Modifier.isStatic(it.modifiers) }
                }.getOrNull()
            } ?: error("PageBrowser HEADER 未找到 f3/j1(int,int,boolean)")
            blockPostGesture(method, "PageBrowser 首楼双击点赞")
        }
    }
}
