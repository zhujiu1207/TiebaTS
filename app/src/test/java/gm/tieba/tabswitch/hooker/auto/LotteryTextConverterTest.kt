package gm.tieba.tabswitch.hooker.auto

import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class LotteryTextConverterTest {
    open class BaseMessage
    class Text : BaseMessage()
    interface Strategy
    class Group : Strategy {
        companion object { @JvmField val a = Group() }
    }
    class Unrelated {
        companion object { @JvmField val a = Unrelated() }
    }
    class SdkMessage(val strategy: Strategy, val message: BaseMessage)
    interface Converter<T, R> {
        fun b(strategy: Strategy, message: T): R
    }
    open class RegistryBase {
        fun b(type: Class<*>): Converter<*, *>? = if (type == Text::class.java) HostConverter() else null
    }
    class HostConverter : Converter<Any, Any> {
        override fun b(strategy: Strategy, message: Any): Any = error("误选擦除桥接方法")
        fun d(strategy: Strategy, message: BaseMessage) = SdkMessage(strategy, message)
    }
    class Registry : RegistryBase() {
        companion object { @JvmField val c = Registry() }
    }
    class WrongRegistry : RegistryBase() {
        companion object { @JvmField val c = Any() }
    }

    private fun resolve(classes: Map<String, Class<*>>) = resolveTextConverter(
        Text::class.java, BaseMessage::class.java, SdkMessage::class.java
    ) { classes.getValue(it.removePrefix("com.baidu.tieba.")) }

    @Test
    fun groupTextConversionWorksWithoutTrafficAcrossAllThreeVersions() {
        for ((registry, marker) in listOf("q6c" to "a7c", "o1c" to "y1c", "kyb" to "uyb")) {
            val chain = resolve(mapOf(registry to Registry::class.java, marker to Group::class.java))
            val message = Text()
            val result = chain?.convert(message) as SdkMessage
            assertSame(Group.a, result.strategy)
            assertSame(message, result.message)
        }
    }

    @Test
    fun rejectsReusedNamesAndMismatchedGenerations() {
        assertNull(resolve(mapOf("q6c" to WrongRegistry::class.java, "a7c" to Group::class.java)))
        assertNull(resolve(mapOf("q6c" to Registry::class.java, "a7c" to Unrelated::class.java)))
        assertNull(resolve(mapOf("q6c" to Registry::class.java, "y1c" to Group::class.java)))
    }

    @Test
    fun incompatibleCandidateDoesNotBlockOlderRegistry() {
        val classes = mapOf(
            "q6c" to WrongRegistry::class.java, "a7c" to Group::class.java,
            "o1c" to Registry::class.java, "y1c" to Group::class.java
        )
        assertSame(Group.a, (resolve(classes)?.convert(Text()) as SdkMessage).strategy)
    }

    @Test
    fun learnedConverterRequiresACompatibleGroupStrategy() {
        fun bind(marker: Class<*>) = bindLearnedTextConverter(
            HostConverter(), BaseMessage::class.java, SdkMessage::class.java
        ) { marker }
        assertNull(bind(Unrelated::class.java))
        assertSame(Group.a, (bind(Group::class.java)?.convert(Text()) as SdkMessage).strategy)
    }
}
