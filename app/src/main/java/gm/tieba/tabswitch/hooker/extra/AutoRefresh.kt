package gm.tieba.tabswitch.hooker.extra

import gm.tieba.tabswitch.bridge.XposedHelpers
import gm.tieba.tabswitch.XposedContext
import gm.tieba.tabswitch.dao.AcRules.findRule
import gm.tieba.tabswitch.hooker.IHooker
import gm.tieba.tabswitch.hooker.Obfuscated
import gm.tieba.tabswitch.hooker.deobfuscation.Matcher
import gm.tieba.tabswitch.hooker.deobfuscation.StringMatcher

class AutoRefresh : XposedContext(), IHooker, Obfuscated {

    override fun key(): String {
        return "auto_refresh"
    }

    override fun matchers(): List<Matcher> {
        return listOf(
            StringMatcher("recommend_frs_refresh_time")
        )
    }

    override fun hook() {
        findRule(matchers()) { _, clazz, method ->
            val targetClass = findClass(clazz)
            // 同一刷新时间字符串也出现在缓存过期判断(无参 boolean 方法)中；
            // 只能替换 x0(boolean) 这一刷新判定，不能把缓存有效期判断一并钉死。
            val md = XposedHelpers.findMethodExactIfExists(
                targetClass,
                method,
                Boolean::class.javaPrimitiveType
            )?.takeIf {
                it.returnType == Boolean::class.javaPrimitiveType
            }
            md?.let { hookReplaceMethod(it) { param ->
                false
            } }
        }
    }
}
