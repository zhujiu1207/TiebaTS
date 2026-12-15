package gm.tieba.tabswitch.hooker.auto

import gm.tieba.tabswitch.bridge.XposedHelpers
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.hooker.MSG_CENTER_CONTAINER_VIEW

internal fun initialMessageTab(requested: Long?): Long =
    if (requested == null || requested == 0L) -1L else requested

class MsgCenterTab : XposedContext(), IHooker {

    override fun key(): String {
        return "msg_center_tab"
    }

    override fun hook() {
        XposedHelpers.findAndHookConstructor(
            findClass(MSG_CENTER_CONTAINER_VIEW),
            findClass("com.baidu.tbadk.core.BaseFragmentActivity"),
            findClass("com.baidu.tieba.immessagecenter.msgtab.ui.frag.MsgCenterContainerFragment"),
            Long::class.javaObjectType,
            beforeCallback { param ->
                param.args[2] = initialMessageTab(param.args[2] as Long?)
            }
        )
    }
}
