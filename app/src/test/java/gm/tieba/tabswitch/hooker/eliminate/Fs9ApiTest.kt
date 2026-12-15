package gm.tieba.tabswitch.hooker.eliminate

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

class Fs9ApiTest {
    class Card(val key: String, val payload: List<Card> = emptyList())

    private val keys = setOf("card_multi_vote", "feed_landmine_goods", "feed_score_mount")
    private val spec = Fs9Api.TemplateFilterSpec(keys, keys, payloadPredicate = { payload ->
        (payload as List<*>).any { Fs9Api.cardKey(it) in keys }
    })
    private val fields = listOf("keyMethod", "payloadMethod", "resolved").associateWith { name ->
        Fs9Api::class.java.getDeclaredField(name).apply { isAccessible = true }
    }
    private val previous = fields.mapValues { it.value.get(null) }

    @Before
    fun bindTestCard() {
        fields.getValue("keyMethod").set(null, Card::class.java.getMethod("getKey"))
        fields.getValue("payloadMethod").set(null, Card::class.java.getMethod("getPayload"))
        fields.getValue("resolved").set(null, true)
        Fs9Api.beginFilterPass()
    }

    @After
    fun restoreBindings() {
        fields.forEach { (name, field) -> field.set(null, previous[name]) }
        Fs9Api.beginFilterPass()
    }

    @Test
    fun removesOnlyMatchingCompositesInBothLayouts() {
        for (layout in listOf("common_card", "stagger_card")) {
            for (key in keys) {
                val normal = Card(layout, listOf(Card("${key}_similar")))
                val hit = Card(layout, listOf(Card("title"), Card(key)))
                val source = listOf(null, normal, hit, normal)
                assertEquals(listOf(null, normal, normal), Fs9Api.filterTemplateList(source, false, spec))
                assertSame(hit, source[2])
            }
        }
    }

    @Test
    fun clearsOnlyPureInnerSegments() {
        val title = Card("title")
        val vote = Card("card_multi_vote")
        val outer = Card("stagger_card")
        assertEquals(emptyList<Card>(), Fs9Api.filterTemplateList(listOf(title, vote), true, spec))
        assertEquals(listOf(title, outer), Fs9Api.filterTemplateList(listOf(title, vote, outer), true, spec))
        assertEquals(listOf(title), Fs9Api.filterTemplateList(listOf(title, vote), false, spec))
    }

    @Test
    fun returnsOriginalWhenNothingMatches() {
        val source = listOf(null, Card("stagger_card", listOf(Card("title"))), Card("normal"))
        assertSame(source, Fs9Api.filterTemplateList(source, false, spec))
    }
}
