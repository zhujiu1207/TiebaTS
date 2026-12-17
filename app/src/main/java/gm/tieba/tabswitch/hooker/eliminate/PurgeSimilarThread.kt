package gm.tieba.tabswitch.hooker.eliminate

import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.XposedContext.Companion.findClass
import gm.tieba.tabswitch.XposedContext.Companion.hookReplaceMethod
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.hooker.eliminate.PurgeAdKeys.PB_LEGACY_HEADER_UTIL
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 屏蔽帖子内「相似内容推荐」卡（楼主层与评论区之间的两张卡：相似标题卡 +
 * 相似帖子整楼卡）。
 *
 * 数据链（22.15.5.0 反编译实证，D:\tsbuild\jadx_22155origin；23.0.0.2 对照见
 * 下文漂移节，23.0.0.2 反编译目录已删、漂移结论沉淀于模块源注释与
 * D:\tsbuild\混淆名轮换索引.md）：
 *   服务端 PbPage.DataRes.similar_content (tbclient.PbPage.SimilarContent) →
 *   u7d 在尾部推荐列表为空时存入字段 w0（u7d.java:1176/1199），getter O0() 暴露。
 *   两条路径在首楼条件成立、相似帖子存在且 id > 0 时调用
 *   LegacyHeaderBusinessKt.B（元数据名 insertSimilarThread），B 在楼主层之后
 *   连插 z7d(标题卡) 与 y7d(相似帖子卡)；y7d 构造器对 similar_forum.id/
 *   similar_url/user_type 走 checkNotNullExpressionValue（y7d.java:82/90/93）。
 *
 * B 的两条调用链（按 22.14.1.0 / 22.15.1.1 / 22.15.5.0 排列）：
 *   - PbAdapterManager.M（:834）→ wxd / yyd / v9e 的 s（:670-676）→ B。
 *   - c1d / e2d / ncd 的 o（:587）→ LegacyHeaderBusinessKt.q（:951）→ B。
 *     三版 JADX 均未反编译出 q 的方法体，需核对原始 dex。两条链的 s 和 q
 *     均在指令区字节偏移 158 调 getter，166 处遇 null 跳到 254，绕过 242
 *     处的 B 调用，因此不会触发 B 内对 data.similarContent 的非空断言。
 *   选择让 getter 返回 null，沿用宿主缺少相似内容时的后续分支（含其他推荐）。
 *   直接跳过 B 仍会让 s/q 提前返回，上层 M/o 均未使用该整数返回值。
 *
 * 跨版本漂移（版本对照，兼容窗口 = 最新 3 版）：
 *   - PbPage 数据类名轮换：22.14 jwc / 22.15.1.1 lxc / 22.15.5.0 u7d /
 *     23.0.0.2 wbd（wbd.A0 为唯一 SimilarContent 字段）——不可
 *     硬编码，从锚点方法动态取得；
 *   - getter 名漂移：N0() → O0() → S0()（Kotlin 属性名 similarContent 与字段名
 *     三版本一致，但按形状定位不依赖混淆名）；
 *   - 锚点字母漂移：LegacyHeaderBusinessKt 类名未混淆各版本稳定（PurgeAdKeys
 *     已有常量），insertSimilarThread 22.14~22.15.5.0 为字母 B、形状一致
 *     (PbData, ArrayList, int, PbFragment混淆类) 的静态 int 方法——同类静态
 *     int 方法中唯一（W 2 参且 [1]=List 非 ArrayList；f/s/x 均 3 参；q 8 参；
 *     A 同为 4 参但返回引用类型）。23.0.0.2 起 4 参 B 已被重写为 3 参
 *     (AI 卡插入语义)，新的唯一形状锚点是字母 K(wbd, ArrayList<cg>, int, ffd)
 *     (LegacyHeaderBusinessKt.java:592, [1]=ArrayList+[2]=int 形状过滤下唯一；
 *     第四参类型 22.15.5.0=dbd → 23.0.0.2=ffd 同代轮换)，从 K 的 params[0]
 *     取得 PbPage 数据类，类名轮换自动适配。
 *   本功能只有一个钩点，匹配失败交给 XposedInit 记入 exceptions，供设置页展示。
 */
class PurgeSimilarThread : XposedContext(), IHooker {

    override fun key(): String {
        return "purge_similar_thread"
    }

    override fun hook() {
        val protoClass = findClass(SIMILAR_CONTENT_CLASS)
        val getter = resolveGetter(findClass(PB_LEGACY_HEADER_UTIL), protoClass)
        hookReplaceMethod(getter) { null }
    }

    internal fun resolveGetter(legacyClass: Class<*>, protoClass: Class<*>): Method {
        val anchors = legacyClass.declaredMethods.filter { method ->
            Modifier.isStatic(method.modifiers) &&
                method.returnType == Int::class.javaPrimitiveType &&
                method.parameterTypes.size == 4 &&
                method.parameterTypes[1] == java.util.ArrayList::class.java &&
                method.parameterTypes[2] == Int::class.javaPrimitiveType &&
                !method.parameterTypes[0].isPrimitive &&
                !method.parameterTypes[3].isPrimitive
        }
        val anchor = checkNotNull(anchors.singleOrNull()) {
            "PurgeSimilarThread: insertSimilarThread 锚点候选 ${anchors.size} 个(预期 1)"
        }
        val pbDataClass = anchor.parameterTypes[0]

        // PbPage 数据类上找 SimilarContent 字段(持有关系验证锚点没找错类)
        val fieldCount = pbDataClass.declaredFields.count { it.type == protoClass }
        check(fieldCount == 1) {
            "PurgeSimilarThread: ${pbDataClass.name} 的 SimilarContent 字段候选 $fieldCount 个(预期 1)"
        }

        // getter 形状: 无参实例方法, 返回类型 = SimilarContent。22.14/22.15.1.1
        // 为 N0、22.15.5.0 为 O0, 混淆名轮换不依赖; 该类中此形状唯一（三版本核对）
        val getters = pbDataClass.declaredMethods.filter { method ->
            !Modifier.isStatic(method.modifiers) &&
                method.returnType == protoClass &&
                method.parameterTypes.isEmpty()
        }
        return checkNotNull(getters.singleOrNull()) {
            "PurgeSimilarThread: ${pbDataClass.name} 的 similarContent getter 候选 ${getters.size} 个(预期 1)"
        }
    }

    companion object {
        // tbclient.PbPage.SimilarContent: proto 类未混淆（三版本同名同包）
        private const val SIMILAR_CONTENT_CLASS = "tbclient.PbPage.SimilarContent"
    }
}
