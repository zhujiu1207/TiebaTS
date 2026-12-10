package gm.tieba.tabswitch.hooker.eliminate

import android.view.View
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.logBoth
import java.lang.reflect.Modifier

/**
 * 隐藏帖子页第一楼正文下方的互动计数栏（转发数/评论数/点赞数一行）。
 *
 * 目标视图 = PbThreadCommentAndPraiseInfoLayout（Pb 页专用子类），由
 * PbFirstFloorCommentAndPraiseAdapter（第一楼 footer adapter）渲染。全 pb 包仅该 adapter
 * 引用此子类；回复楼层的赞/计数走 CommentFloorInfoView 等另一套视图，因此隐藏本子类
 * 不会波及下方回复区（22.15.5.0 反编译全树检索证据）。
 *
 * 兼容窗口三版本（22.15.5.0 / 22.15.1.1 / 22.14.1.0）对照结论：
 * - 三个类全名（本子类/基类/adapter）未混淆、包路径一致，是稳定锚点；
 * - 短方法名每版轮换：显示入口 J↔I、填充入口 d0↔c0、ViewHolder 填充 a(m8d)↔a(dyc)↔a(bxc)，
 *   基类 inflate l↔k、分享填充 P↔O、评论填充 M↔L——钩点一律避开短名；
 * - 唯一稳定的填充长名是基类 setData(ThreadData)，每次绑定尾部宿主据此把整栏重新
 *   setVisibility(VISIBLE)，必须在其后压回 GONE。
 */
class HidePbInteractBar : XposedContext(), IHooker {

    override fun key(): String {
        return "hide_pb_interact_bar"
    }

    override fun hook() {
        // 注册点隔离: 类名漂移时只损失本功能并留痕, 与其余 hooker 的逐点隔离风格一致
        runCatching {
            val layoutClass = findClass("com.baidu.tbadk.core.view.PbThreadCommentAndPraiseInfoLayout")
            val baseClass = findClass("com.baidu.tbadk.core.view.ThreadCommentAndPraiseInfoLayout")
            val threadDataClass = findClass("com.baidu.tbadk.core.data.ThreadData")
            val holderClass = findClass(
                "com.baidu.tieba.pb.pb.main.adapter.PbFirstFloorCommentAndPraiseAdapter" +
                    "\$PbFirstFloorCommentAndPraiseViewHolder"
            )

            // 1) ViewHolder 构造器 after: 按字段声明类型形状定位计数栏与分隔线, 不硬编码混淆字段名。
            //    分隔线(viewHolder 的 View 字段)在每次绑定时会被宿主 setVisibility 翻回,
            //    但绑定链不改其高度, 高度钝化为 0 后即使 visibility 被翻回也渲染不出来。
            runCatching {
                hookAfterConstructor(holderClass, View::class.java) { param ->
                    holderClass.declaredFields.forEach { field ->
                        when (field.type) {
                            layoutClass -> {
                                field.isAccessible = true
                                (field.get(param.thisObject) as? View)?.visibility = View.GONE
                            }
                            View::class.java -> {
                                field.isAccessible = true
                                (field.get(param.thisObject) as? View)?.let { divider ->
                                    divider.layoutParams?.height = 0
                                    divider.visibility = View.GONE
                                }
                            }
                        }
                    }
                }
            }.onFailure { logBoth("HidePbInteractBar: ViewHolder 构造器注册失败 -- $it") }

            // 2) 基类 setData(ThreadData) after: 数据绑定把整栏重新置 VISIBLE 的最终路径
            //    （adapter 先直接 setVisibility(0) 再经填充转发到基类 setData 尾行）。
            //    instanceof 过滤: 基类同时被 frs 等列表页复用, 不能全局隐藏。
            //    短名过滤风险: setData 为稳定长名, 按名+单参 ThreadData 匹配不依赖返回类型。
            runCatching {
                val setDataMethods = baseClass.declaredMethods.filter { method ->
                    !Modifier.isStatic(method.modifiers) &&
                        method.name == "setData" &&
                        method.parameterTypes.size == 1 &&
                        method.parameterTypes[0] == threadDataClass
                }
                // 零命中留痕: 构造钩子仍在(首次渲染即隐藏), 但绑定后再隐藏链路丢失——
                // 形状漂移时表现为"第一楼互动栏复现", 无日志无从排查
                if (setDataMethods.isEmpty()) {
                    logBoth("HidePbInteractBar: 基类 setData(ThreadData) 零命中, 再隐藏链路缺失")
                }
                setDataMethods.forEach { method ->
                    hookAfterMethod(method) { param ->
                        if (layoutClass.isInstance(param.thisObject)) {
                            (param.thisObject as? View)?.visibility = View.GONE
                        }
                    }
                }
            }.onFailure { logBoth("HidePbInteractBar: setData 注册失败 -- $it") }
        }.onFailure {
            logBoth("HidePbInteractBar: 注册失败 -- $it")
        }
    }
}
