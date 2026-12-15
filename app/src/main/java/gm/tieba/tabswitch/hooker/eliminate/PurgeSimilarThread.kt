package gm.tieba.tabswitch.hooker.eliminate

import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.XposedContext.Companion.findClass
import gm.tieba.tabswitch.XposedContext.Companion.hookReplaceMethod
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.hooker.eliminate.PurgeAdKeys.PB_LEGACY_HEADER_UTIL
import gm.tieba.tabswitch.logBoth
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 屏蔽帖子内「相似内容推荐」卡（楼主层与评论区之间的两张卡：相似标题卡 +
 * 相似帖子整楼卡）。
 *
 * 数据链（22.15.5.0 反编译实证，D:\tsbuild\jadx_22155origin）：
 *   服务端 PbPage.DataRes.similar_content (tbclient.PbPage.SimilarContent) →
 *   u7d(PbPage 数据类) 解析时存入字段 w0（u7d.java:1200），getter O0() 暴露 →
 *   v9e.java:670 判 `data.O0() != null && similar_thread != null && id > 0` 后调
 *   LegacyHeaderBusinessKt.B（元数据名 insertSimilarThread），B 在楼主层之后
 *   连插 z7d(标题卡) 与 y7d(相似帖子卡)；y7d 构造器对 similar_forum.id/
 *   similar_url/user_type 走 checkNotNullExpressionValue（y7d.java:82/90/93）。
 *
 * 钩点选数据层掐断（getter replace 恒 null）而非 hook B：
 *   - getter 为 null 时 v9e:670 条件不成立，整段插卡分支被跳过，与服务端
 *     未下发 similar_content 时的宿主原生路径完全一致；
 *   - hook B 本身不可行：B 返回值虽被调用方忽略，但调用方固定 `return x + 1`
 *     （三版本一致），replace 后位置补偿与实际未插卡错位，风险不可评估；
 *   - getter 消费方判空安全（2026-12-15 全树扫描三版本逐一核实）：v9e:670
 *     先判空；B 是唯一把 getter 结果送进 checkNotNullExpressionValue 的路径，
 *     其唯一调用方 v9e:676 处于 v9e:670 判空保护内；mhi/sgi 的 KV 导出链从
 *     proto 字段直接取值不经 getter（mhi:988/sgi:190 各自判空）。无 NPE 路径。
 *
 * 跨版本漂移（三版本对照，兼容窗口 = 最新 3 版）：
 *   - PbPage 数据类名轮换：22.14 jwc / 22.15.1.1 lxc / 22.15.5.0 u7d——不可
 *     硬编码，从锚点方法动态取得；
 *   - getter 名漂移：N0() → O0()（Kotlin 属性名 similarContent 与字段名 w0
 *     三版本一致，但按形状定位不依赖混淆名）；
 *   - 锚点：LegacyHeaderBusinessKt 类名未混淆三版本稳定（PurgeAdKeys 已有
 *     常量），insertSimilarThread 在三版本中均为字母 B、形状一致
 *     (PbData, ArrayList, int, PbFragment混淆类) 的静态 int 方法——同类静态
 *     int 方法中唯一（W 2 参且 [1]=List 非 ArrayList；f/s/x 均 3 参；q 8 参；
 *     A 形状同 4 参但返回 cg 非 primitive int）。从 B 的 params[0] 取得
 *     PbPage 数据类，类名轮换自动适配。
 *   候选不唯一时跳过并留痕（PurgeShareChatroom 同范式），单点 hooker 不做
 *   逐点隔离：此点漂移抛异常由注册循环按 hooker 级记入 exceptions（HideAiCard
 *   同范式）。
 */
class PurgeSimilarThread : XposedContext(), IHooker {

    override fun key(): String {
        return "purge_similar_thread"
    }

    override fun hook() {
        val protoClass = findClass(SIMILAR_CONTENT_CLASS)

        // 锚点: insertSimilarThread(B) 静态 int 方法, (PbData, ArrayList, int, X)
        // X 与 PbData 为混淆引用类型。同类静态 int 方法三版本逐一核对(W 2 参且
        // [1]=List 非 ArrayList / f,s,x 3 参 / q 8 参 / A 4 参但返回 cg 引用型),
        // 满足本过滤条件者仅 B, singleOrNull 实证唯一
        val legacyClass = findClass(PB_LEGACY_HEADER_UTIL)
        val anchors = legacyClass.declaredMethods.filter { method ->
            Modifier.isStatic(method.modifiers) &&
                method.returnType == Int::class.javaPrimitiveType &&
                method.parameterTypes.size == 4 &&
                method.parameterTypes[1] == java.util.ArrayList::class.java &&
                method.parameterTypes[2] == Int::class.javaPrimitiveType &&
                !method.parameterTypes[0].isPrimitive &&
                !method.parameterTypes[3].isPrimitive
        }
        val anchor = anchors.singleOrNull()
        if (anchor == null) {
            logBoth("PurgeSimilarThread: insertSimilarThread 锚点候选 ${anchors.size} 个(预期 1), 跳过")
            return
        }
        val pbDataClass = anchor.parameterTypes[0]

        // PbPage 数据类上找 SimilarContent 字段(持有关系验证锚点没找错类)
        val fields = pbDataClass.declaredFields.filter { it.type == protoClass }
        if (fields.singleOrNull() == null) {
            logBoth("PurgeSimilarThread: ${pbDataClass.name} 的 SimilarContent 字段候选 ${fields.size} 个(预期 1), 跳过")
            return
        }

        // getter 形状: 无参实例方法, 返回类型 = SimilarContent。22.14/22.15.1.1
        // 为 N0、22.15.5.0 为 O0, 混淆名轮换不依赖; 该类中此形状唯一（三版本核对）
        val getters: List<Method> = pbDataClass.declaredMethods.filter { method ->
            !Modifier.isStatic(method.modifiers) &&
                method.returnType == protoClass &&
                method.parameterTypes.isEmpty()
        }
        val getter = getters.singleOrNull()
        if (getter == null) {
            logBoth("PurgeSimilarThread: similarContent getter 候选 ${getters.size} 个(预期 1), 跳过")
            return
        }
        // 数据层掐断: getter 恒返回 null。消费方判空安全已全树核查（见类头注释）
        hookReplaceMethod(getter) { null }
    }

    companion object {
        // tbclient.PbPage.SimilarContent: proto 类未混淆（三版本同名同包）
        private const val SIMILAR_CONTENT_CLASS = "tbclient.PbPage.SimilarContent"
    }
}
