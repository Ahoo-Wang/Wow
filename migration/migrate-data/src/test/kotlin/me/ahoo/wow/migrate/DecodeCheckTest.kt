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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.function.ThrowingSupplier
import java.time.Duration
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

class DecodeCheckTest {
    private data class PinEvent(val pin: Int)

    private val order = NineXAggregate("example-service", "order")
    private val cart = NineXAggregate("example-service", "cart")
    private val models = MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel))
    private val reported = mutableListOf<DecodeFailure>()

    private fun decoding(source: NineXEventSource, plan: MigrationPlan = NineXExample.plan) =
        DecodeCheck(
            source,
            plan,
            models,
            ImportOptions(pageSize = 1, streamBatch = 2, readParallelism = 1),
            { reported += it }
        )

    @Test
    fun `every 9x event of the example should read with the V10 models`() = runTest {
        val decoding = decoding(InMemoryNineXEventSource(NineXExample.streams()))
        decoding.check(order).also {
            it.passed.assert().isTrue()
            it.streams.assert().isEqualTo(4)
            it.events.assert().isEqualTo(4)
            it.render().assert().isEqualTo("example-service.order decoded: 4 streams, 4 events, every one read")
        }
        decoding.check(cart).passed.assert().isTrue()
        reported.assert().isEmpty()
    }

    @Test
    fun `ranges of ids walked at once should read every instance once`() = runTest {
        val source = InMemoryNineXEventSource(
            NineXExample.streams() + (1..9).flatMap { NineXExample.cartRemoving("cart-$it", "[null]") },
        )
        val options = ImportOptions(pageSize = 2, readParallelism = 4)
        val report = DecodeCheck(source, NineXExample.plan, models, options, { reported += it }).check(cart)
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
        val stopping = DecodeCheck(source, NineXExample.plan, null, options, running = { ++pages < 2 })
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
