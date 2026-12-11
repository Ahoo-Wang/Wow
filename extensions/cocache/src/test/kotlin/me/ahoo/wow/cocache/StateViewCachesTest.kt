/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.cocache

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.read.StateView
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.test.query.MemoryQueries
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

/**
 * The state view caches on CoCache's memory backend, an owner and a reader on two nodes: the owner's writes at their
 * versions, a reader's misses read from the owner at theirs, and the two meeting on one key.
 */
class StateViewCachesTest {
    private val backend = InMemoryBackend()
    private val owner = runtimeOn(backend)
    private val reader = runtimeOn(backend)
    private val snapshots = mockk<TenantSnapshotQueries<ObjectNode>>()
    private val api = queryApiOf(snapshots)
    private val readers = StateViewCaches(CoCacheFactory(reader)) { api }
    private val owners = StateViewCaches(CoCacheFactory(owner)) { api }
    private val writer = owners.writerOf(OrderView::class.java)
    private val key = StateKey("t", "o-1")

    @AfterEach
    fun close() {
        owner.close()
        reader.close()
    }

    @Test
    fun `a cache should be named after the aggregate its view views`() {
        readers.of<OrderView>().name.assert().isEqualTo("wow.shop.order")
        StateViewCaches.nameOf(ORDER).assert().isEqualTo("wow.shop.order")
        readers.of<OrderView>().toString().assert().isEqualTo("StateViewCache(wow.shop.order)")
    }

    @Test
    fun `a cache should read a view, and only a view of one aggregate`() {
        assertThrownBy<IllegalArgumentException> { readers.of<String>() }
        readers.of<OrderView>()
        assertThrownBy<IllegalStateException> { readers.of<OtherOrderView>() }
        readers.declare(listOf(OrderView::class.java))
        readers.of<OrderView>().assert().isSameAs(readers.of<OrderView>())
    }

    @Test
    fun `a miss should read the owner's state once, then the cache`() = runBlocking<Unit> {
        coEvery { snapshots.state("o-1") } returns stateOf("o-1", 3, "book")
        val cache = readers.of<OrderView>()
        cache.get(key).assert().isEqualTo(OrderView("book"))
        cache.get("t", "o-1").assert().isEqualTo(OrderView("book"))
        coVerify(exactly = 1) { snapshots.state("o-1") }
    }

    @Test
    fun `a slash in a tenant or an id should not make two aggregates share one entry`() = runBlocking<Unit> {
        // Joined as they are, tenant `a/b` with id `c` and tenant `a` with id `b/c` were one entry, `a/b/c`.
        writer.write(StateKey("a/b", "c"), OrderView("book"), 1).assert().isTrue()
        coEvery { snapshots.state("b/c") } returns null
        readers.of<OrderView>().get(StateKey("a", "b/c")).assert().isNull()
        readers.of<OrderView>().get(StateKey("a/b", "c")).assert().isEqualTo(OrderView("book"))
        coVerify(exactly = 1) { snapshots.state("b/c") }
    }

    @Test
    fun `slash and percent-encoded tenant keys stay isolated across getAll reads and deletes`() = runBlocking<Unit> {
        val slashTenant = StateKey("a/b", "c")
        val slashId = StateKey("a", "b/c")
        val encodedTenant = StateKey("a%2Fb", "c")
        val encodedId = StateKey("a", "b%2Fc")

        writer.write(slashTenant, OrderView("from-slash-tenant"), 1).assert().isTrue()
        writer.write(slashId, OrderView("from-slash-id"), 1).assert().isTrue()
        writer.write(encodedTenant, OrderView("from-encoded-tenant"), 1).assert().isTrue()
        writer.write(encodedId, OrderView("from-encoded-id"), 1).assert().isTrue()

        val cache = readers.of<OrderView>()
        cache.getAll(listOf(slashTenant, slashId, encodedTenant, encodedId)).assert().isEqualTo(
            mapOf(
                slashTenant to OrderView("from-slash-tenant"),
                slashId to OrderView("from-slash-id"),
                encodedTenant to OrderView("from-encoded-tenant"),
                encodedId to OrderView("from-encoded-id"),
            ),
        )

        // Deleting one key leaves its slash/percent neighbours untouched.
        writer.delete(slashTenant, 2).assert().isTrue()
        cache.get(slashTenant).assert().isNull()
        cache.get(slashId).assert().isEqualTo(OrderView("from-slash-id"))
        cache.get(encodedTenant).assert().isEqualTo(OrderView("from-encoded-tenant"))
        cache.get(encodedId).assert().isEqualTo(OrderView("from-encoded-id"))
    }

    @Test
    fun `a key should be stored as the aggregate ref escapes its tenant and its id`() {
        StateViewCaches.textOf(key).assert().isEqualTo("t/o-1")
        StateViewCaches.textOf(StateKey("a/b", "c")).assert().isEqualTo("a%2Fb/c")
        StateViewCaches.textOf(StateKey("a", "b/c")).assert().isEqualTo("a/b%2Fc")
        StateViewCaches.textOf(StateKey("50%", "c")).assert().isEqualTo("50%25/c")
        // The key's text is the part of its ref's text after the type, whatever its tenant and id hold.
        listOf(key, StateKey("a/b", "c"), StateKey("a", "b/c"), StateKey("%2F", "/%")).forEach {
            ORDER.ref(it.tenantId, it.id).toString().assert().isEqualTo("$ORDER/${StateViewCaches.textOf(it)}")
        }
    }

    @Test
    fun `an absent aggregate should be cached as absent, a deleted one read as absent`() = runBlocking<Unit> {
        coEvery { snapshots.state("o-1") } returns null
        coEvery { snapshots.state("o-2") } returns stateOf("o-2", 4, "pen", deleted = true)
        val cache = readers.of<OrderView>()
        cache.get(key).assert().isNull()
        cache.get(key).assert().isNull()
        cache.get("t", "o-2").assert().isNull()
        coVerify(exactly = 1) { snapshots.state("o-1") }
    }

    /** The owner's queries as a node serves them: the real query engine over snapshots in memory. */
    private fun ownerQueries(): MemoryQueries {
        val manifest = shopManifest()
        val shop = manifest.contexts.single()
        // The order's snapshots are queried, as a context that serves its state views lists them.
        val order = shop.aggregates.single().copyWith(queries = listOf(QueryManifest(QueryRoutes.SNAPSHOT)))
        return MemoryQueries(
            manifest.copyWith(contexts = listOf(shop.copyWith(aggregates = listOf(order)))),
            mapOf(ORDER to OrderView::class.java),
        )
    }

    @Test
    fun `a batch of misses should read deleted aggregates as tombstones, as the owner's gateway answers`() =
        runBlocking<Unit> {
            val gateway = ownerQueries()
                .snapshot(ORDER, "o-1", OrderView("book"), tenantId = "t", version = 2)
                .snapshot(ORDER, "deleted", OrderView("gone"), tenantId = "t", version = 4, deleted = true)
                .snapshot(ORDER, "o-9", OrderView("pen"), tenantId = "u", version = 1)
            val cache = StateViewCaches(CoCacheFactory(reader)) { gateway }.of<OrderView>()
            val deleted = StateKey("t", "deleted")
            val keys = listOf(key, deleted, StateKey("t", "absent"), StateKey("u", "o-9"))
            cache.getAll(keys).assert().isEqualTo(
                mapOf(key to OrderView("book"), StateKey("u", "o-9") to OrderView("pen")),
            )
            // The deleted aggregate is a tombstone at its version: a replayed older write does not resurrect it.
            writer.write(deleted, OrderView("replayed"), 3).assert().isFalse()
            cache.get(deleted).assert().isNull()
            writer.write(deleted, OrderView("recreated"), 5).assert().isTrue()
            cache.get(deleted).assert().isEqualTo(OrderView("recreated"))
        }

    @Test
    fun `a batch of misses past the query budget should be read in several queries, deleted ones included`() =
        runBlocking<Unit> {
            val queries = mutableListOf<ListQuery>()
            every { snapshots.list(capture(queries)) } returns flowOf()
            val ids = (1..StateViewLoader.MAX_BATCH + 1).map { "o-$it" }
            readers.of<OrderView>().getAll(ids.map { StateKey("t", it) }).assert().isEmpty()
            queries.map { query ->
                val filters = (query.filter as AndFilter).operands
                Triple(
                    filters.filterIsInstance<IdsFilter>().single().values.size,
                    filters.filterIsInstance<DeletionFilter>().single().deletionState,
                    query.limit,
                )
            }.assert().containsExactly(
                Triple(StateViewLoader.MAX_BATCH, DeletionState.ALL, StateViewLoader.MAX_BATCH),
                Triple(1, DeletionState.ALL, 1),
            )
        }

    @Test
    fun `the owner's write should be read by every reader, with no read of the owner`() = runBlocking<Unit> {
        writer.write(key, OrderView("book"), 2).assert().isTrue()
        readers.of<OrderView>().get(key).assert().isEqualTo(OrderView("book"))
        coVerify(exactly = 0) { snapshots.state(any<String>()) }
        writer.toString().assert().isEqualTo("StateViewWriter(wow.shop.order)")
    }

    @Test
    fun `a replayed older or repeated version should be refused`() = runBlocking<Unit> {
        writer.write(key, OrderView("v2"), 2).assert().isTrue()
        writer.write(key, OrderView("v1"), 1).assert().isFalse()
        writer.write(key, OrderView("again"), 2).assert().isFalse()
        readers.of<OrderView>().get(key).assert().isEqualTo(OrderView("v2"))
        writer.write(key, OrderView("v3"), 3).assert().isTrue()
        readers.of<OrderView>().get(key).assert().isEqualTo(OrderView("v3"))
    }

    @Test
    fun `a deletion should be a tombstone that no older version resurrects`() = runBlocking<Unit> {
        writer.write(key, OrderView("v2"), 2).assert().isTrue()
        writer.delete(key, 3).assert().isTrue()
        readers.of<OrderView>().get(key).assert().isNull()
        writer.write(key, OrderView("v2"), 2).assert().isFalse()
        writer.delete(key, 3).assert().isFalse()
        readers.of<OrderView>().get(key).assert().isNull()
        coVerify(exactly = 0) { snapshots.state(any<String>()) }
    }

    @Test
    fun `a deleted aggregate read on a miss should be a tombstone at its version`() = runBlocking<Unit> {
        coEvery { snapshots.state("o-1") } returns stateOf("o-1", 4, "gone", deleted = true)
        readers.of<OrderView>().get(key).assert().isNull()
        writer.write(key, OrderView("replayed"), 3).assert().isFalse()
        readers.of<OrderView>().get(key).assert().isNull()
        writer.write(key, OrderView("recreated"), 5).assert().isTrue()
        readers.of<OrderView>().get(key).assert().isEqualTo(OrderView("recreated"))
    }

    @Test
    fun `a fill's version should be refused by no later write, and refuse an earlier one`() = runBlocking<Unit> {
        coEvery { snapshots.state("o-1") } returns stateOf("o-1", 4, "filled")
        readers.of<OrderView>().get(key).assert().isEqualTo(OrderView("filled"))
        writer.write(key, OrderView("older"), 4).assert().isFalse()
        writer.write(key, OrderView("newer"), 5).assert().isTrue()
        readers.of<OrderView>().get(key).assert().isEqualTo(OrderView("newer"))
    }

    @Test
    fun `the owner's write should win over a reader's fill in flight, and the stale fill be refused`() =
        runBlocking<Unit> {
            val loading = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            coEvery { snapshots.state("o-1") } coAnswers {
                loading.complete(Unit)
                release.await()
                stateOf("o-1", 1, "stale")
            }
            val fill = async { readers.of<OrderView>().get(key) }
            // The reader holds the key's lease: the owner's versioned write takes it over.
            loading.await()
            writer.write(key, OrderView("fresh"), 5).assert().isTrue()
            release.complete(Unit)
            fill.await()
            readers.of<OrderView>().get(key).assert().isEqualTo(OrderView("fresh"))
            runtimeOn(backend).use { other ->
                StateViewCaches(CoCacheFactory(other)) { api }.of<OrderView>().get(key)
                    .assert().isEqualTo(OrderView("fresh"))
            }
            coVerify(exactly = 1) { snapshots.state("o-1") }
        }

    @Test
    fun `a view should be stored as its JSON, read past a field it does not know`() {
        val codec = StateViewCodec(OrderView::class.java)
        String(codec.encode(OrderView("book", 2))).assert().isEqualTo("""{"item":"book","quantity":2}""")
        codec.decode("""{"item":"pen","added":true}""".toByteArray()).assert().isEqualTo(OrderView("pen"))
        codec.toString().assert().contains(OrderView::class.java.name)
    }

    /** How an order is paid: a polymorphic value, its kind written as a type id. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(Card::class, name = "card"), JsonSubTypes.Type(Wire::class, name = "wire"))
    sealed interface Payment

    data class Card(val last4: String) : Payment

    data class Wire(val iban: String, val reference: String) : Payment

    /** A view whose fields hold polymorphic values, alone and in a list and a map. */
    @StateView("shop.payment")
    data class PaymentView(val payment: Payment, val attempts: List<Payment>, val byMethod: Map<String, Payment>)

    @Test
    fun `a view's polymorphic fields should be read by another node with their types and every field`() =
        runBlocking<Unit> {
            val view = PaymentView(
                payment = Wire("DE89", "o-1"),
                attempts = listOf(Card("4242"), Wire("DE89", "o-1")),
                byMethod = mapOf("card" to Card("4242"), "wire" to Wire("DE89", "o-1")),
            )
            owners.writerOf(PaymentView::class.java).write(key, view, 1).assert().isTrue()
            readers.of<PaymentView>().get(key).assert().isEqualTo(view)
            String(StateViewCodec(PaymentView::class.java).encode(view)).assert()
                .contains("""{"kind":"card","last4":"4242"}""")
                .contains("""{"kind":"wire","iban":"DE89","reference":"o-1"}""")
        }

    /** A view of a state that holds its lines in a getter-only set, filled by sourcing. */
    class BasketView {
        val lines = sortedSetOf<String>()
    }

    @Test
    fun `a view's getter-only collection should be filled from its JSON and from the owner's state`() {
        val codec = StateViewCodec(BasketView::class.java)
        codec.decode("""{"lines":["pear","apple"]}""".toByteArray()).lines.assert().containsExactly("apple", "pear")
        codec.viewOf(WowJson.mapper.readTree("""{"lines":["pen"],"total":1}""")).lines.assert().containsExactly("pen")
    }

    /** A 10.1 view of `shop.order` with an additive optional field unknown to 10.0's [OrderView]. */
    @StateView("shop.order")
    data class OrderViewV11(val item: String, val quantity: Int? = null, val couponCode: String? = null)

    @Test
    fun `a 10_0 miss filling from a 10_1 owner preserves 10_1 fields in the shared cache for 10_1 readers`() =
        runBlocking<Unit> {
            coEvery { snapshots.state("o-1") } returns rawStateOf(
                "o-1",
                5,
                """{"item":"book","quantity":2,"couponCode":"SAVE10"}""",
            )
            // 10.0 reader misses and fills the shared cache from the 10.1 owner.
            readers.of<OrderView>().get(key).assert().isEqualTo(OrderView("book", 2))
            // A 10.1 reader on another node hits the same shared cache at version 5 with zero field loss and zero
            // additional reads of the owner.
            runtimeOn(backend).use { reader11 ->
                val v11 = StateViewCaches(CoCacheFactory(reader11)) { api }.of<OrderViewV11>()
                v11.get(key).assert().isEqualTo(OrderViewV11("book", 2, "SAVE10"))
            }
            coVerify(exactly = 1) { snapshots.state("o-1") }
        }

    @Test
    fun `a 10_0 batch miss filling from a 10_1 owner preserves 10_1 fields in the shared cache`() = runBlocking<Unit> {
        val secondKey = StateKey("t", "o-2")
        every { snapshots.list(any()) } returns flowOf(
            rawStateOf("o-1", 5, """{"item":"book","couponCode":"SAVE10"}"""),
            rawStateOf("o-2", 3, """{"item":"pen","couponCode":"VIP20"}"""),
        )
        readers.of<OrderView>().getAll(listOf(key, secondKey)).assert().isEqualTo(
            mapOf(key to OrderView("book"), secondKey to OrderView("pen")),
        )
        runtimeOn(backend).use { reader11 ->
            val v11 = StateViewCaches(CoCacheFactory(reader11)) { api }.of<OrderViewV11>()
            v11.getAll(listOf(key, secondKey)).assert().isEqualTo(
                mapOf(
                    key to OrderViewV11("book", couponCode = "SAVE10"),
                    secondKey to OrderViewV11("pen", couponCode = "VIP20"),
                ),
            )
        }
        coVerify(exactly = 0) { snapshots.state(any<String>()) }
    }

    /** A domain enum on 10.0 declaring a default fallback for constants added in 10.1. */
    enum class OrderStatusV10 {
        CREATED,
        PAID,

        @JsonEnumDefaultValue
        UNKNOWN,
    }

    /** The same domain enum on 10.1 with an added constant. */
    enum class OrderStatusV11 {
        CREATED,
        PAID,
        PARTIALLY_REFUNDED,

        @JsonEnumDefaultValue
        UNKNOWN,
    }

    @StateView("shop.order")
    data class DefaultEnumOrderViewV10(val item: String, val status: OrderStatusV10)

    @StateView("shop.order")
    data class DefaultEnumOrderViewV11(val item: String, val status: OrderStatusV11)

    @Test
    fun `an unknown domain enum with JsonEnumDefaultValue degrades gracefully while preserving the raw value in cache`() =
        runBlocking<Unit> {
            coEvery { snapshots.state("o-1") } returns rawStateOf(
                "o-1",
                7,
                """{"item":"book","status":"PARTIALLY_REFUNDED"}""",
            )
            // Direct codec check: unknown constant maps to @JsonEnumDefaultValue, known constants unchanged.
            val codec = StateViewCodec(DefaultEnumOrderViewV10::class.java)
            codec.decode("""{"item":"book","status":"PARTIALLY_REFUNDED"}""".toByteArray()).assert()
                .isEqualTo(DefaultEnumOrderViewV10("book", OrderStatusV10.UNKNOWN))
            codec.decode("""{"item":"book","status":"PAID"}""".toByteArray()).assert()
                .isEqualTo(DefaultEnumOrderViewV10("book", OrderStatusV10.PAID))

            // 10.0 reader misses and fills the shared cache; it degrades to UNKNOWN locally.
            runtimeOn(backend).use { reader10 ->
                StateViewCaches(CoCacheFactory(reader10)) { api }.of<DefaultEnumOrderViewV10>().get(key)
                    .assert().isEqualTo(DefaultEnumOrderViewV10("book", OrderStatusV10.UNKNOWN))
            }
            // 10.1 reader hits the shared cache and still sees the exact PARTIALLY_REFUNDED value, with no owner read.
            runtimeOn(backend).use { reader11 ->
                StateViewCaches(CoCacheFactory(reader11)) { api }.of<DefaultEnumOrderViewV11>().get(key)
                    .assert().isEqualTo(DefaultEnumOrderViewV11("book", OrderStatusV11.PARTIALLY_REFUNDED))
            }
            coVerify(exactly = 1) { snapshots.state("o-1") }
        }

    @Test
    fun `public specOf remains usable and RawStateCodec rejects empty or null payloads`() = runBlocking<Unit> {
        coEvery { snapshots.state("o-1") } returns stateOf("o-1", 2, "notebook")
        coEvery { snapshots.state("o-missing") } returns null
        coEvery { snapshots.state("o-deleted") } returns stateOf("o-deleted", 3, "gone", deleted = true)
        every { snapshots.list(any()) } returns flowOf(
            stateOf("b-1", 4, "batch-item"),
            stateOf("b-2", 5, "batch-gone", deleted = true),
        )
        val spec = StateViewCaches.specOf(OrderView::class.java) { api }
        val typedCache = CoCacheFactory(reader).create(spec).suspending()
        typedCache.get(key).assert().isEqualTo(OrderView("notebook"))
        typedCache.get(StateKey("t", "o-missing")).assert().isNull()
        typedCache.get(StateKey("t", "o-deleted")).assert().isNull()
        val batch = typedCache.getAll(listOf(StateKey("t", "b-1"), StateKey("t", "b-2")))
        batch[StateKey("t", "b-1")].assert().isEqualTo(OrderView("batch-item"))
        batch[StateKey("t", "b-2")].assert().isNull()
        assertThrownBy<IllegalArgumentException> { RawStateCodec.decode(ByteArray(0)) }
        assertThrownBy<IllegalArgumentException> { RawStateCodec.decode("null".toByteArray()) }
        RawStateCodec.toString().assert().isEqualTo("RawStateCodec")
        val loader = StateViewLoader(AggregateType("shop", "order")) { api }
        loader.toString().assert().isEqualTo("StateViewLoader(shop.order)")
    }
}
