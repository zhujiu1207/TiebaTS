package gm.tieba.tabswitch.hooker.auto

import java.lang.reflect.Method
import java.lang.reflect.Modifier

internal class LotteryTextConverter(
    private val converter: Any,
    private val marker: Any,
    private val method: Method
) {
    fun convert(message: Any): Any? = method.invoke(converter, marker, message)
}

// 同名异义的类可能也有 a/c，读取静态字段前先检查单例的声明类型。
private fun Class<*>.singleton(name: String): Any? {
    val field = getDeclaredField(name)
    if (!Modifier.isStatic(field.modifiers) || field.type != this) return null
    return field.get(null)
}

// 三版 dex 中 b(策略, Object): Object 是桥接方法，实际转换为
// lyb / p1c / r6c 的 d(策略, TbBaseMsg): ChatMsg。按签名选取并排除桥接方法。
private fun bindTextConverter(
    converter: Any, marker: Any, baseClass: Class<*>, sdkClass: Class<*>
): LotteryTextConverter? {
    val method = converter.javaClass.methods.singleOrNull { candidate ->
        val types = candidate.parameterTypes
        !candidate.isSynthetic && !Modifier.isStatic(candidate.modifiers) &&
            types.size == 2 && types[0].isInterface && types[0].isInstance(marker) &&
            types[1] == baseClass && sdkClass.isAssignableFrom(candidate.returnType)
    } ?: return null
    return LotteryTextConverter(converter, marker, method)
}

internal fun bindLearnedTextConverter(
    converter: Any, baseClass: Class<*>, sdkClass: Class<*>, findClass: (String) -> Class<*>
): LotteryTextConverter? {
    for ((_, markerName) in LOTTERY_GROUP_CONVERTERS) {
        val marker = runCatching { findClass(markerName).singleton("a") }.getOrNull() ?: continue
        bindTextConverter(converter, marker, baseClass, sdkClass)?.let { return it }
    }
    return null
}

internal fun resolveTextConverter(
    textClass: Class<*>, baseClass: Class<*>, sdkClass: Class<*>, findClass: (String) -> Class<*>
): LotteryTextConverter? {
    for ((registryName, markerName) in LOTTERY_GROUP_CONVERTERS) {
        val bound = runCatching {
            val registryClass = findClass(registryName)
            val lookup = registryClass.getMethod("b", Class::class.java)
            if (Modifier.isStatic(lookup.modifiers) || !lookup.returnType.isInterface) return@runCatching null
            val marker = findClass(markerName).singleton("a") ?: return@runCatching null
            val registry = registryClass.singleton("c") ?: return@runCatching null
            val converter = lookup.invoke(registry, textClass) ?: return@runCatching null
            bindTextConverter(converter, marker, baseClass, sdkClass)
        }.getOrNull()
        if (bound != null) return bound
    }
    return null
}

internal fun convertLegacyText(message: Any, sdkClass: Class<*>, findClass: (String) -> Class<*>): Any? {
    for ((registryName, callerName, markerName) in LOTTERY_LEGACY_CONVERTERS) {
        val result = runCatching {
            val registry = findClass(registryName).singleton("c") ?: return@runCatching null
            val lookup = registry.javaClass.getMethod("b", Class::class.java)
            if (Modifier.isStatic(lookup.modifiers)) return@runCatching null
            val marker = findClass(markerName).singleton("a") ?: return@runCatching null
            val converter = lookup.invoke(registry, message.javaClass) ?: return@runCatching null
            val call = findClass(callerName).methods.singleOrNull {
                val types = it.parameterTypes
                it.name == "a" && Modifier.isStatic(it.modifiers) && types.size == 3 &&
                    types[0].isInstance(converter) && types[1].isInstance(marker) && types[2].isInstance(message)
            } ?: return@runCatching null
            sdkClass.cast(call.invoke(null, converter, marker, message))
        }.getOrNull()
        if (result != null) return result
    }
    return null
}
