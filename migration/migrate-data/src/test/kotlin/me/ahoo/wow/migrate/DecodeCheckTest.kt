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

package me.ahoo.wow.migrate

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.migrate.example.AddressChanged
import me.ahoo.wow.migrate.example.CartItem
import me.ahoo.wow.migrate.example.CartItemAdded
import me.ahoo.wow.migrate.example.CartQuantityChanged
import me.ahoo.wow.migrate.example.CartState
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.migrate.example.OrderCreated
import me.ahoo.wow.migrate.example.OrderPaid
import me.ahoo.wow.migrate.example.OrderReceived
import me.ahoo.wow.migrate.example.OrderShipped
import me.ahoo.wow.migrate.example.OrderState
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.function.ThrowingSupplier
import tools.jackson.databind.node.NullNode
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class DecodeCheckTest {
    private data class PinEvent(val pin: Int)

    private val order = NineXAggregate("example-service", "order")
    private val cart = NineXAggregate("example-service", "cart")
    private val models = MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel))
    private val reported = mutableListOf<DecodeFailure>()

    private fun decoding(
        source: NineXEventSource,
        plan: MigrationPlan = NineXExample.plan,
        models: MigrationModels = this.models,
    ) =
        DecodeCheck(
            source,
            plan,
            models,
            ImportOptions(pageSize = 1, streamBatch = 2, readParallelism = 1),
            { reported += it },
            codec = EventCodec(),
        )

    /** The event `CartItemRemoved` of a class that gives `note` up. */
    @JsonIgnoreProperties("note")
    private data class RemovedGiven(val productIds: Set<String>)

    /** That event of a class that names no field, whatever it holds. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class RemovedUnnamed(val productIds: Set<String>)

    /** The example's models, the cart's event `CartItemRemoved` read by [E]. */
    private inline fun <reified E : Any> removing(): MigrationModels {
        val model = aggregate<CartState>(NineXExample.CONTEXT, "cart") {
            initial { CartState(it.id) }
            evolve<CartItemAdded> { items = items + it.added }
            evolve<CartQuantityChanged> { }
            evolve<E>("example.cart.CartItemRemoved") { }
        }
        return MigrationModels(listOf(NineXExample.orderModel, model))
    }

    /** These streams, each 9.x event [type] holding [body] (JSON). */
    private fun List<NineXStream>.holding(type: String, body: String): List<NineXStream> = map { stream ->
        stream.copy(
            events = stream.events.map {
                if (it.name == type) it.copy(body = WowJson.mapper.readTree(body)) else it
            },
        )
    }

    /** What the report lists as unread fields, a line for each 9.x event type holding a field no class reads. */
    private val DecodeReport.unreadProblems: List<String>
        get() = render().lines().filter { it.startsWith("PROBLEM decode:") }

    @Test
    fun `every 9x event of the example should read with the V10 models`() = runTest {
        val decoding = decoding(InMemoryNineXEventSource(NineXExample.streams()))
        decoding.check(order).also {
            it.passed.assert().isTrue()
            it.streams.assert().isEqualTo(4)
            it.events.assert().isEqualTo(4)
            it.render().assert().isEqualTo("example-service.order decoded: 4 streams, 4 events, every one read")
        }
        decoding.check(cart).also {
            it.passed.assert().isTrue()
            it.render().assert().isEqualTo("example-service.cart decoded: 4 streams, 4 events, every one read")
        }
        reported.assert().isEmpty()
    }

    /** Unread fields fail check --decode so they are read or named in @JsonIgnoreProperties before the import. */
    @Test
    fun `the fields no class reads should fail decode check and be listed by event type, once each, with the class`() =
        runTest {
            val streams = listOf("cart-1", "cart-2", "cart-3").flatMap { NineXExample.cartAs(it) }
                .holding(
                    "cart_item_added",
                    """{"added":{"productId":"p","quantity":1,"gift":"secret-1"},"source":"secret-2"}""",
                )
                .holding("cart_quantity_changed", """{"changed":{"productId":"p","quantity":2,"note":"secret-3"}}""")
            val report = decoding(InMemoryNineXEventSource(streams)).check(cart)

            val item = CartItem::class.java.name
            report.unreadProblems.assert().hasSize(2)
            report.unreadProblems.single { "cart_item_added@0.0.1" in it }.assert()
                .containsOnlyOnce("$item.gift").containsOnlyOnce("${CartItemAdded::class.java.name}.source")
                .contains("rebuilding", "@JsonIgnoreProperties")
                .doesNotContain("$item.note", "@Access", "loses their values without a word")
            report.unreadProblems.single { "cart_quantity_changed@0.0.1" in it }.assert()
                .containsOnlyOnce("$item.note").doesNotContain("gift", "source")
            // The names alone, as a failure gives them (#8115).
            report.render().assert().startsWith(
                "example-service.cart decoded: 12 streams, 12 events, 0 events do not read; 2 event types hold unread " +
                    "fields\nPROBLEM decode: ",
            ).doesNotContain("secret", "cart_item_removed")
            report.passed.assert().isFalse()
            reported.assert().isEmpty()

            // A model declaring @Access attributes states that @Access derivation is also withheld.
            val regionManifest = NineXExample.manifest.copyWith(
                contexts = NineXExample.manifest.contexts.map { ctx ->
                    ctx.copyWith(
                        aggregates = ctx.aggregates.map { agg ->
                            if (agg.name != "cart") {
                                agg
                            } else {
                                agg.copyWith(
                                    access = listOf(
                                        AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING),
                                    ),
                                )
                            }
                        },
                    )
                },
            )
            val regionPlan = MigrationPlan(NineXExample.map, regionManifest)
            val regionModels = MigrationModels(
                listOf(NineXExample.orderModel, NineXExample.cartModelWithRegion { "east" }),
            )
            val regionReport = decoding(InMemoryNineXEventSource(streams), plan = regionPlan, models = regionModels)
                .check(cart)
            regionReport.passed.assert().isFalse()
            regionReport.unreadProblems.single { "cart_item_added@0.0.1" in it }.assert()
                .contains("rebuilding", "@Access", "@JsonIgnoreProperties")
        }

    @Test
    fun `a field its class gives up by name should not be listed`() = runTest {
        val source = InMemoryNineXEventSource(
            NineXExample.streams().holding("cart_item_removed", """{"productIds":["p"],"note":"n"}"""),
        )
        decoding(source, models = removing<RemovedGiven>()).check(cart).also {
            it.passed.assert().isTrue()
            it.render().assert().isEqualTo("example-service.cart decoded: 4 streams, 4 events, every one read")
        }
    }

    /** Only the name says that a value is given up: a blanket would pass over a field no one has thought of. */
    @Test
    fun `a field a class ignores with every other should fail decode check, as it names none`() = runTest {
        val source = InMemoryNineXEventSource(
            NineXExample.streams().holding("cart_item_removed", """{"productIds":["p"],"note":"n"}"""),
        )
        decoding(source, models = removing<RemovedUnnamed>()).check(cart).also {
            it.passed.assert().isFalse()
            it.unreadProblems.assert().hasSize(1)
            it.unreadProblems.single().assert()
                .contains("cart_item_removed@0.0.1", "${RemovedUnnamed::class.java.name}.note")
        }
    }

    /** `orderId` the upgrade takes out of the 9.x shape; `channel` it leaves over, and no class has it. */
    @Test
    fun `a field an event's upgrade leaves over should fail decode check, one it takes out not`() = runTest {
        val created = NineXExample.stream("order-stream-v1.json").events.single().body as ObjectNode
        created.has("orderId").assert().isTrue()
        val source = InMemoryNineXEventSource(
            NineXExample.streams().holding("order_created", created.deepCopy().put("channel", "app").toString()),
        )
        decoding(source).check(order).also {
            it.passed.assert().isFalse()
            it.unreadProblems.assert().hasSize(1)
            it.unreadProblems.single().assert()
                .contains(
                    "order_created@0.0.1",
                    "${OrderCreated::class.java.name}.channel",
                    "left over by @Upgrade",
                    "snapshots count as complete",
                    "silently drops",
                    "remove each in @Upgrade",
                )
                // `totalPrice` the item computes, as 9.x did; an upgraded record does not leave tables rebuilding.
                .doesNotContain("orderId", "totalPrice", "rebuilding", "@Access")
        }
    }

    @Test
    fun `a 9x event with extra fields mapped directly to a wow lifecycle event advises composing a domain event`() =
        runTest {
            val last = NineXExample.stream("order-stream-v4.json")
            val deleted = last.copy(
                id = "order-deleted-stream",
                version = last.version + 1,
                commandId = "cmd-del",
                requestId = "req-del",
                events = listOf(
                    NineXEvent(
                        "ev-del",
                        "order_deleted",
                        NineXStream.DEFAULT_REVISION,
                        WowJson.mapper.readTree("""{"reason":"spam"}"""),
                    ),
                ),
            )
            val map = NineXExample.map.copy(
                aggregates = NineXExample.map.aggregates.map { aggregate ->
                    if (aggregate.source() != order) {
                        aggregate
                    } else {
                        aggregate.copy(
                            events = aggregate.events + EventMapping("order_deleted", to = Lifecycle.AGGREGATE_DELETED),
                        )
                    }
                },
            )
            val plan = MigrationPlan(map, NineXExample.manifest)
            val source = InMemoryNineXEventSource(NineXExample.streams() + deleted)
            decoding(source, plan).check(order).also {
                it.passed.assert().isFalse()
                it.unreadProblems.assert().hasSize(1)
                it.unreadProblems.single().assert()
                    .contains(
                        "order_deleted@0.0.1",
                        Lifecycle.AGGREGATE_DELETED,
                        "reason",
                        "V10 domain event",
                        "\"lifecycle\": { \"to\": \"${Lifecycle.AGGREGATE_DELETED}\" }",
                    )
                    .doesNotContain("name it in @JsonIgnoreProperties on its class")
            }

            // No separate @JsonIgnoreProperties advice since lifecycle events are framework classes.
        }

    @Test
    fun `OwnerTransferred and SpaceTransferred extra fields include required lifecycle fields in advice`() = runTest {
        val last = NineXExample.stream("order-stream-v4.json")
        listOf(
            Triple("order_owner_moved", Lifecycle.OWNER_TRANSFERRED, "ownerId" to """{"ownerId":"u2","note":"x"}""") to
                """"lifecycle": { "to": "${Lifecycle.OWNER_TRANSFERRED}", "fields": { "<9.x field>": "ownerId" } }""",
            Triple("order_space_moved", Lifecycle.SPACE_TRANSFERRED, "spaceId" to """{"spaceId":"s2","note":"x"}""") to
                """"lifecycle": { "to": "${Lifecycle.SPACE_TRANSFERRED}", "fields": { "<9.x field>": "spaceId" } }""",
        ).forEach { (eventSpec, expectedSnippet) ->
            val (fromName, toLifecycle, fieldAndBody) = eventSpec
            val (requiredField, bodyJson) = fieldAndBody
            val transferred = last.copy(
                id = "$fromName-stream",
                version = last.version + 1,
                commandId = "cmd-$fromName",
                requestId = "req-$fromName",
                events = listOf(
                    NineXEvent(
                        "ev-$fromName",
                        fromName,
                        NineXStream.DEFAULT_REVISION,
                        WowJson.mapper.readTree(bodyJson),
                    ),
                ),
            )
            val transferMap = NineXExample.map.copy(
                aggregates = NineXExample.map.aggregates.map { aggregate ->
                    if (aggregate.source() != order) {
                        aggregate
                    } else {
                        aggregate.copy(
                            events = aggregate.events + EventMapping(
                                fromName,
                                to = toLifecycle,
                                fields = mapOf(requiredField to requiredField),
                            ),
                        )
                    }
                },
            )
            decoding(
                InMemoryNineXEventSource(NineXExample.streams() + transferred),
                MigrationPlan(transferMap, NineXExample.manifest),
            ).check(order).also {
                it.passed.assert().isFalse()
                it.unreadProblems.single().assert().contains(expectedSnippet)
            }
        }
    }

    @Test
    fun `a composed domain event mapping with extra entries in lifecycle fields advises removing them`() = runTest {
        val composedMap = NineXExample.map.copy(
            aggregates = NineXExample.map.aggregates.map { aggregate ->
                if (aggregate.source() != cart) {
                    aggregate
                } else {
                    aggregate.copy(
                        events = aggregate.events.map { event ->
                            if (event.from != "cart_item_removed") {
                                event
                            } else {
                                event.copy(
                                    lifecycle = LifecycleMapping(
                                        Lifecycle.AGGREGATE_DELETED,
                                        mapOf("productIds" to "productIds"),
                                    ),
                                )
                            }
                        },
                    )
                }
            },
        )
        val streams = NineXExample.cartAs("cart-composed")
            .holding("cart_item_removed", """{"productIds":["p1"]}""")
        decoding(
            InMemoryNineXEventSource(streams),
            MigrationPlan(composedMap, NineXExample.manifest),
        ).check(cart).also {
            it.passed.assert().isFalse()
            it.unreadProblems.single().assert().contains(
                Lifecycle.AGGREGATE_DELETED,
                "productIds",
                "lifecycle.fields",
            )
        }
    }

    /** A class that has the keys of a map as its fields leaves out as many names as the map has keys. */
    @Test
    fun `more fields than a person reads should be cut to the first by name, whatever was read first`() = runTest {
        val keys = (1..200).map { "k%03d".format(it) }.shuffled(Random(10338))
        val streams = keys.chunked(50).flatMapIndexed { index, some ->
            NineXExample.cartAs("cart-$index")
                .holding("cart_item_removed", """{"productIds":[],${some.joinToString { "\"$it\":1" }}}""")
        }
        decoding(InMemoryNineXEventSource(streams)).check(cart).also {
            it.passed.assert().isFalse()
            it.unreadProblems.single().assert().contains(".k001, ", ".k128 and more.").doesNotContain(".k129")
        }
    }

    @Test
    fun `an event that does not read should be reported beside the fields no class reads`() = runTest {
        val source = InMemoryNineXEventSource(
            NineXExample.streams().holding("cart_quantity_changed", """{"changed":{"productId":"p","quantity":2,"note":"n"}}""") +
                NineXExample.cartRemoving("cart-null", "[null]"),
        )
        decoding(source).check(cart).also {
            it.passed.assert().isFalse()
            it.failed.assert().isEqualTo(mapOf(NineXEventType("cart_item_removed", "0.0.1") to 1L))
            it.unreadProblems.assert().hasSize(1)
            it.unreadProblems.single().assert()
                .contains("cart_quantity_changed@0.0.1", "${CartItem::class.java.name}.note")
        }
    }

    @Test
    fun `ranges of ids walked at once should read every instance once`() = runTest {
        val source = InMemoryNineXEventSource(
            NineXExample.streams() + (1..9).flatMap { NineXExample.cartRemoving("cart-$it", "[null]") },
        )
        val options = ImportOptions(pageSize = 2, readParallelism = 4)
        val report = DecodeCheck(
            source,
            NineXExample.plan,
            models,
            options,
            { reported += it },
            codec = EventCodec()
        ).check(cart)
        report.streams.assert().isEqualTo(40)
        report.failed.values.assert().containsExactly(9L)
        reported.map { it.stream }.distinct().assert().hasSize(9)
    }

    @Test
    fun `the ranges are walked at once, and a stop in one ends the others`() = runTest {
        val inMemory = InMemoryNineXEventSource((1..8).flatMap { NineXExample.cartRemoving("cart-$it", "[]") })
        val walked = mutableListOf<IdRange>()
        // A read not yet begun when the other range stops never runs: each range's first waits for the other's.
        val bothStarted = CyclicBarrier(2)
        val source = object : NineXEventSource by inMemory {
            override fun instances(
                aggregate: NineXAggregate,
                range: IdRange,
                after: NineXAggregateId?,
                limit: Int,
                maxStreams: Int,
            ): List<NineXInstance> {
                val first = synchronized(walked) { (range !in walked).also { walked += range } }
                if (first) {
                    bothStarted.await(10, TimeUnit.SECONDS)
                }
                return inMemory.instances(aggregate, range, after, limit, maxStreams)
            }
        }
        val options = ImportOptions(pageSize = 1, readParallelism = 2)
        var pages = 0
        val stopping = DecodeCheck(
            source,
            NineXExample.plan,
            null,
            options,
            running = { ++pages < 2 },
            codec = EventCodec()
        )
        assertThrows<RunStopped> { stopping.check(cart) }.message.assert()
            .startsWith("example-service.cart's 9.x streams checked up to ")
        walked.distinct().assert().hasSize(2)
        walked.size.assert().isLessThan(8)
    }

    @Test
    fun `an instance its page read in part should be read on and decoded whole`() = runTest {
        val inMemory = InMemoryNineXEventSource(NineXExample.streams())
        val source = object : NineXEventSource by inMemory {
            override fun instances(aggregate: NineXAggregate, after: NineXAggregateId?, limit: Int, maxStreams: Int) =
                inMemory.instances(aggregate, after, limit, 1).onEach { it.complete.assert().isFalse() }
        }
        decoding(source).check(order).also {
            it.passed.assert().isTrue()
            it.streams.assert().isEqualTo(4)
        }
    }

    @Test
    fun `every event that does not read should be reported, and the walk go on`() = runTest {
        val source = InMemoryNineXEventSource(
            NineXExample.streams() +
                NineXExample.cartRemoving("cart-null", "[null]") +
                NineXExample.cartRemoving("cart-nulls", """["product-2",null]""") +
                NineXExample.cartRemoving("cart-excluded", "[null]"),
        )
        val excluding = MigrationPlan(
            NineXExample.map.copy(
                excluded = listOf(
                    Exclusion(aggregate = "example-service.cart", reason = "A 9.x defect", stream = "cart-excluded"),
                ),
            ),
            NineXExample.manifest,
        )
        val report = decoding(source, excluding).check(cart)
        report.passed.assert().isFalse()
        report.streams.assert().isEqualTo(12)
        report.failed.assert().isEqualTo(mapOf(NineXEventType("cart_item_removed", "0.0.1") to 2L))
        report.render().assert()
            .isEqualTo(
                "example-service.cart decoded: 12 streams, 12 events, 2 events do not read; cart_item_removed@0.0.1: 2"
            )
        reported.map { it.stream }.assert().containsExactly(
            "9.x stream 0VY3GwaC4OmV00C-cart-null (example-service.cart/(0)/cart-null v4)",
            "9.x stream 0VY3GwaC4OmV00C-cart-nulls (example-service.cart/(0)/cart-nulls v4)",
        )
        reported.first().render().assert().startsWith(
            "PROBLEM decode: the 9.x event cart_item_removed@0.0.1 of 9.x stream 0VY3GwaC4OmV00C-cart-null " +
                "(example-service.cart/(0)/cart-null v4), read as example.cart.CartItemRemoved revision 1: ",
        )
        // The Kotlin module refuses the null element a 9.x event stored, naming the path and expected type, never values.
        reported.first().reason.assert()
            .contains("productIds[0]", "String")
            .doesNotContain("null")
    }

    @Test
    fun `excluding the empty id should leave the instance whose id is its name decoded`() = runTest {
        val source = InMemoryNineXEventSource(
            NineXExample.cartRemoving("", "[null]") + NineXExample.cartRemoving(RefusedIds.EMPTY, "[null]"),
        )
        val exclusion = Exclusion(aggregate = "example-service.cart", reason = "No id", stream = RefusedIds.EMPTY)
        val plan = MigrationPlan(NineXExample.map.copy(excluded = listOf(exclusion)), NineXExample.manifest)
        decoding(source, plan).check(cart).streams.assert().isEqualTo(4)
        reported.single().stream.assert()
            .isEqualTo("9.x stream 0VY3GwaC4OmV00C-(empty) (example-service.cart/(0)/(empty) v4)")
    }

    @Test
    fun `an integer a payload stores as a double should be reported, its stream's version read all the same`() = runTest {
        // As the old mongo shell leaves a stream it saved: every number of it a double.
        val saved = NineXExample.resource("cart-stream-v1.json").replace("\"version\":1", "\"version\":1.0")
            .replace(Regex("\"quantity\":(\\d+)"), "\"quantity\":$1.0")
        saved.assert().contains("\"quantity\":")
        val report = decoding(InMemoryNineXEventSource(listOf(NineXStream.parse(saved)))).check(cart)
        report.streams.assert().isEqualTo(1)
        report.failed.values.assert().containsExactly(1L)
        reported.single().reason.assert().contains("quantity")
    }

    @Test
    fun `a stream that does not convert should be reported, and the walk go on`() = runTest {
        val unmapped = NineXExample.cartRemoving("cart-unmapped", "[]").map { stream ->
            if (stream.version == 4) {
                stream.copy(events = listOf(stream.events.single().copy(name = "cart_cleared")))
            } else {
                stream
            }
        }
        val report = decoding(InMemoryNineXEventSource(NineXExample.streams() + unmapped)).check(cart)
        report.unconverted.assert().isEqualTo(1)
        report.failed.assert().isEmpty()
        report.passed.assert().isFalse()
        report.render().assert().endsWith(", 0 events do not read; 1 streams do not convert")
        reported.single().render().assert().isEqualTo(
            "PROBLEM 9.x stream 0VY3GwaC4OmV00C-cart-unmapped (example-service.cart/(0)/cart-unmapped v4) " +
                "does not convert: the 9.x event cart_cleared@0.0.1 has no mapping.",
        )
    }

    @Test
    fun `an instance whose streams do not parse should be reported, and the walk go on`() = runTest {
        val broken = NineXExample.cartRemoving("cart-broken", "[null]")
        val source = object : NineXEventSource by InMemoryNineXEventSource(NineXExample.streams() + broken) {
            // A page reads each instance with streams below, as a store without a scan of its own does.
            override fun instances(aggregate: NineXAggregate, after: NineXAggregateId?, limit: Int, maxStreams: Int) =
                super<NineXEventSource>.instances(aggregate, after, limit, maxStreams)

            override fun streams(aggregate: NineXAggregate, id: NineXAggregateId, fromVersion: Int, limit: Int) =
                if (id.id == "cart-broken") {
                    throw MigrationException("9.x stream s-broken has no commandId.")
                } else {
                    InMemoryNineXEventSource(NineXExample.streams()).streams(aggregate, id, fromVersion, limit)
                }
        }
        val report = decoding(source).check(cart)
        report.unconverted.assert().isEqualTo(1)
        report.streams.assert().isEqualTo(4)
        reported.single().render().assert().isEqualTo(
            "PROBLEM the 9.x streams of example-service.cart/(0)/cart-broken from v1 does not convert: " +
                "9.x stream s-broken has no commandId.",
        )
    }

    @Test
    fun `a reason should be one line, its class when the failure says nothing`() {
        reasonOf(IllegalStateException("first\nsecond")).assert().isEqualTo("first")
        reasonOf(IllegalStateException()).assert().isEqualTo(IllegalStateException::class.java.name)
        // A failure whose causes loop (A caused by B caused by A, #7338): bounded on the test's side alone, so a walk
        // that does not end fails the test instead of hanging the suite.
        val first = IllegalStateException("looping")
        first.initCause(IllegalArgumentException("back", first))
        assertTimeoutPreemptively(Duration.ofSeconds(10), ThrowingSupplier { reasonOf(first) }).assert()
            .isEqualTo("looping")
    }

    @Test
    fun `a stream whose renamed field would overwrite another should be reported as not converting`() = runTest {
        val stream = NineXExample.stream("order-stream-v3.json")
        val body = WowJson.mapper.readTree("""{"oldAmount":10,"amount":25,"paid":true}""")
        val colliding = stream.copy(events = listOf(stream.events.single().copy(body = body)))
        val renaming = MigrationPlan(
            NineXExample.map.copy(
                aggregates = NineXExample.map.aggregates.map { aggregate ->
                    if (aggregate.source() != order) {
                        aggregate
                    } else {
                        aggregate.copy(
                            events = aggregate.events.map {
                                if (it.from == "order_paid") it.copy(fields = mapOf("oldAmount" to "amount")) else it
                            },
                        )
                    }
                },
            ),
            NineXExample.manifest,
        )
        val source = InMemoryNineXEventSource(NineXExample.streams().map { if (it.id == stream.id) colliding else it })
        decoding(source, renaming).check(order).also {
            it.passed.assert().isFalse()
            it.unconverted.assert().isEqualTo(1)
        }
        reported.single().reason.assert().contains("both become amount")
    }

    @Test
    fun `an event whose payload decodes as JSON null should fail check --decode`() = runTest {
        val model = aggregate<OrderState>(NineXExample.CONTEXT, "order") {
            initial { OrderState(it.id) }
            evolve<OrderCreated>(revision = 2) { }
            upgrade<OrderCreated>(1) { NullNode.instance }
            evolve<AddressChanged> { }
            evolve<OrderPaid> { }
            evolve<OrderShipped> { }
            evolve<OrderReceived> { }
            retired(NineXExample.ORDER_ARCHIVED)
        }
        val report = decoding(
            InMemoryNineXEventSource(NineXExample.streams()),
            models = MigrationModels(listOf(model, NineXExample.cartModel)),
        ).check(order)
        report.passed.assert().isFalse()
        report.failed.assert().isEqualTo(mapOf(NineXEventType("order_created", "0.0.1") to 1L))
        report.unreadProblems.assert().isEmpty()
        reported.assert().hasSize(1)
    }

    @Test
    fun `a decode failure names the path and expected type, never the event's value (#8115)`() {
        val secret = "12a4-secret-pin"
        val failure = runCatching {
            WowJson.mapper.readValue("""{"pin":"$secret"}""", PinEvent::class.java)
        }.exceptionOrNull()!!
        reasonOf(failure).assert().contains("pin", "int").doesNotContain(secret)
        val wrapped = IllegalStateException("wrapped $secret", failure)
        reasonOf(wrapped).assert().contains("pin", "int").doesNotContain(secret)

        val temp = java.nio.file.Files.createTempFile("imported-keys", ".ndjson")
        try {
            val line = """{"name":"k","key":"$secret","context":123}"""
            java.nio.file.Files.writeString(temp, """{"format":1}""" + "\n" + line + "\n")
            val ex = org.junit.jupiter.api.assertThrows<MigrationException> {
                kotlinx.coroutines.runBlocking { FileImportedKeys(temp).forEach("k") {} }
            }
            ex.message.assert().contains("Line 2 of").doesNotContain(secret)
        } finally {
            java.nio.file.Files.deleteIfExists(temp)
        }
    }
}
