package gm.tieba.tabswitch.hooker.extra

import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.hooker.IHooker

/**
 * 禁用首楼 H5 长按点赞波纹。三版的 pbPage.pbFirstFloorLongPress 都由 e(String)
 * 处理，同时拦住 state=0 的显示和非 0 的收起，保留独立的点赞按钮交互。
 */
class ForbidLongPraise : XposedContext(), IHooker {

    override fun key(): String = "forbid_gesture"

    override fun hook() {
        val listener = findClass(
            "com.baidu.tieba.pb.pb.main.adapter.service.PbFirstFloorLongPraiseHelper" +
                "\$createListener\$1"
        )
        blockPostGesture(listener.getDeclaredMethod("e", String::class.java), "首楼长按点赞")
    }
}
