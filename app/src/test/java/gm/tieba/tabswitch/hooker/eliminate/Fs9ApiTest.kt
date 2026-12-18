package gm.tieba.tabswitch.hooker.eliminate

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

class Fs9ApiTest {
    class Card(val key: String, val payload: Any = emptyList<Card>())
    class Payload(val parts: List<Card>)
    class Head(val params: Map<String, String>)

    interface HostCard<T> {
        fun b(): String
        fun d(): T
    }

    class WrongClass {
        fun b(): String = "unrelated"
        fun d(): String = "unrelated"
    }

    interface WrongPayload {
        fun b(): String
        fun d(): String
    }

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

    @Test
    fun skips2212NameCollisionAndBindsGenericInterface() {
        assertNull(Fs9Api.cardMethods(WrongClass::class.java))
        assertNull(Fs9Api.cardMethods(WrongPayload::class.java))
        assertNull(Fs9Api.cardMethods(Card::class.java))
        val (key, payload) = checkNotNull(Fs9Api.cardMethods(HostCard::class.java))
        val card = object : HostCard<Int> {
            override fun b() = "card_vote"
            override fun d() = 42
        }
        assertEquals("card_vote", key.invoke(card))
        assertEquals(42, payload.invoke(card))
    }

    @Test
    fun goodsRemovesConsecutiveFlatPostsIncludingTheirFooters() {
        val normal = listOf(Card("feed_head"), Card("abstract"), Card("social_bar"))
        val first = listOf(Card("feed_head"), Card("title"), Card("feed_store"), Card("social_bar"))
        val second = listOf(Card("feed_head"), Card("pic"), Card("feed_link_store"), Card("card_interact_bar"))
        val source = normal + first + second + normal
        assertEquals(normal + normal, GoodsPostFilter().filterGoodsFeedList(source, false))
        assertEquals(normal + normal, GoodsPostFilter().filterGoodsFeedList(source, true))
        assertEquals(normal + first + second + normal, source)
    }

    @Test
    fun standaloneGoodsDoesNotConsumeAdjacentPostsOrUnknownCards() {
        val filter = GoodsPostFilter()
        val store = Card("feed_store")
        for (boundary in listOf(null, Card("new_type"), Card("social_bar"), Card("recommend_card_list"),
            Card("common_card"), Card("stagger_card"), Card("home_delegate_card"))) {
            val keep = listOf(Card("feed_head"), Card("abstract"), boundary)
            assertSame(keep, filter.filterGoodsFeedList(keep, false))
            assertEquals(keep, filter.filterGoodsFeedList(listOf(store) + keep + store, false))
            assertEquals(keep, filter.filterGoodsFeedList(listOf(store) + keep + store, true))
        }
    }

    @Test
    fun goodsRemovesNestedPostsAndOnlyClearsInnerLists() {
        val filter = GoodsPostFilter()
        for (key in listOf("feed_store", "feed_landmine_goods", "feed_link_store")) {
            val parts = listOf(Card("title"), Card(key), Card("social_bar"))
            assertEquals(emptyList<Card>(), filter.filterGoodsFeedList(parts, true))
            for (layout in listOf("common_card", "stagger_card")) {
                val hit = Card(layout, Payload(parts))
                val keep = Card(layout, Payload(listOf(Card("title"))))
                assertEquals(listOf(keep), filter.filterGoodsFeedList(listOf(hit, keep, Card(key)), false))
            }
        }
    }

    @Test
    fun mixedPostPartsBeforeAndAfterTargetsStayWithTheirPost() {
        val goods = GoodsPostFilter()
        val game = GamePromoPostFilter()
        val normal = listOf(Card("feed_head"), Card("abstract"), Card("social_bar"))
        val parts = listOf(
            "feed_voice", "card_multi_link", "card_single_link", "card_multi_link_mount",
            "feed_mount", "feed_mount_host", "feed_origin_mount"
        )
        for (part in parts) {
            for (target in listOf("feed_store", "feed_mount_book")) {
                val body = listOf(Card(part), Card(target))
                for (order in listOf(body, body.reversed())) {
                    val post = listOf(Card("feed_head"), Card("title")) + order + Card("social_bar")
                    val filter = if (target == "feed_store") goods::filterGoodsFeedList else game::filterGameFeedList
                    assertEquals(part, emptyList<Card>(), filter(post, true))
                    assertEquals(part, normal + normal, filter(normal + post + normal, false))
                }
            }
        }
    }

    @Test
    fun mixedBookingAndGoodsUseTheSameBoundaryInEitherOrder() {
        val goods = GoodsPostFilter()
        val game = GamePromoPostFilter()
        val keep = listOf(Card("feed_head"), Card("feed_voice"), Card("social_bar"))
        for (key in listOf("feed_store", "feed_link_store", "feed_landmine_goods")) {
            val targets = listOf(Card("feed_mount_book"), Card(key))
            for (order in listOf(targets, targets.reversed())) {
                val post = listOf(Card("feed_head"), Card("title")) + order + Card("card_interact_bar")
                val source = keep + post + keep
                for (inner in listOf(false, true)) {
                    val afterGame = game.filterGameFeedList(source, inner)
                    val afterGoods = goods.filterGoodsFeedList(source, inner)
                    assertEquals(keep + keep, afterGame)
                    assertEquals(keep + keep, afterGoods)
                    assertEquals(keep + keep, goods.filterGoodsFeedList(afterGame, inner))
                    assertEquals(keep + keep, game.filterGameFeedList(afterGoods, inner))
                }
                assertEquals(emptyList<Card>(), goods.filterGoodsFeedList(order, true))
                assertEquals(emptyList<Card>(), game.filterGameFeedList(order, true))
            }
        }
    }

    @Test
    fun sharedBoundariesKeepSwitchesIndependent() {
        val goods = GoodsPostFilter()
        val game = GamePromoPostFilter()
        val store = listOf(Card("feed_head"), Card("feed_store"), Card("social_bar"))
        val booking = listOf(Card("feed_head"), Card("feed_mount_book"), Card("social_bar"))
        val normal = listOf(Card("feed_head"), Card("card_single_link"), Card("social_bar"))
        for (inner in listOf(false, true)) {
            assertSame(store, game.filterGameFeedList(store, inner))
            assertSame(booking, goods.filterGoodsFeedList(booking, inner))
            assertSame(normal, goods.filterGoodsFeedList(normal, inner))
            assertSame(normal, game.filterGameFeedList(normal, inner))
            val mixed = store + normal + booking
            assertEquals(normal + booking, goods.filterGoodsFeedList(mixed, inner))
            assertEquals(store + normal, game.filterGameFeedList(mixed, inner))
        }
    }

    @Test
    fun bookingWithoutButtonAndButtonWithoutBookingBothBlockGamePosts() {
        val filter = GamePromoPostFilter()
        val booking = Card("feed_mount_book")
        val parts = listOf(Card("feed_head", Head(emptyMap())), booking, Card("social_bar"))
        val normal = Card("common_card", Payload(listOf(Card("title"))))
        val nested = Card("stagger_card", Payload(parts))
        val button = Card("feed_head", Head(mapOf("button_name" to "预约")))
        val source = listOf(normal, nested, button, Card("abstract")) + parts + normal
        assertEquals(listOf(normal, normal), filter.filterGameFeedList(source, false))
        assertEquals(emptyList<Card>(), filter.filterGameFeedList(parts, true))
        assertEquals(listOf(normal), filter.filterGameFeedList(listOf(normal, booking), false))
        val unrelated = Card("recommend_card_list")
        assertEquals(listOf(unrelated), filter.filterGameFeedList(listOf(unrelated, booking), true))
    }
}
