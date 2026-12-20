package gm.tieba.tabswitch.hooker.extra

import gm.tieba.tabswitch.XposedContext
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
            val fragment = findClass("com.baidu.tieba.pb.pb.main.PbFragment")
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

        // PageBrowser 的 HEADER 将实际首楼双击收敛到 j1(rawX, rawY, false)，并在其中发送点赞。
        // 三版依次为 dhd / ocd / f2d，完整参数形状逐点验证后注册，避免仅凭混淆名挂错。
        hookSafely("ForbidDoubleClickPraise", "PageBrowser 首楼双击点赞") {
            val method = listOf("dhd", "ocd", "f2d").firstNotNullOfOrNull { name ->
                runCatching {
                    findClass("com.baidu.tieba.$name").getDeclaredMethod(
                        "j1",
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType
                    )
                }.getOrNull()
            } ?: error("三版 PageBrowser HEADER 均未找到 j1(int,int,boolean)")
            blockPostGesture(method, "PageBrowser 首楼双击点赞")
        }
    }
}
