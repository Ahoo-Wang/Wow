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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.migrate.example.NineXCompensationExample
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.nio.file.Files

/**
 * A 9.x text holding U+0000 on its way into a PostgreSQL target, whose `text` and `jsonb` do not take one (#10299):
 * `check` names each stream that holds one before anything is imported, whatever field holds it, and `import` starts on
 * none. MongoDB keeps it, and nothing is refused there. What PostgreSQL itself refuses is the integration test's.
 */
internal class UnstorableTextsTest : MigrateDataFixtures() {
    /** The first stream of the example's cart, as the instance [id]'s. */
    private fun cart(id: String): NineXStream = NineXExample.stream("cart-stream-v1.json")
        .copy(id = "s-$id", aggregateId = NineXAggregateId(id, "(0)"), commandId = "c-$id", requestId = "r-$id")

    private fun held(id: String) = runBlocking { log.read(NineXExample.orderModel.type.ref("(0)", id)).toList() }

    private fun converter(keepsNul: Boolean) =
        StreamConverter(MigrationPlan(NineXExample.map, NineXExample.manifest, keepsNul = keepsNul))

    @ParameterizedTest(name = "{0}")
    @MethodSource("texts")
    fun `a stream holding it is refused by the field that does, and taken as it is where the target keeps it`(
        field: String,
        change: NineXStream.() -> NineXStream,
        written: (EventStreamRecord) -> String?,
    ) {
        val stream = order("nul", change)
        assertThrows<MigrationException> { converter(keepsNul = false).convert(stream) }.message.assert().isEqualTo(
            "9.x stream s-nul (example-service.order/(0)/nul v1): PostgreSQL keeps no text holding \\u0000, and this " +
                "stream's holds it in $field; correct it in the 9.x store, in the instance's streams and its " +
                "snapshot, or exclude it with {\"aggregate\": \"example-service.order\", \"stream\": \"nul\", " +
                "\"reason\": \"…\"}.",
        )
        written(converter(keepsNul = true).convert(stream)).assert().contains(NUL)
    }

    @Test
    fun `the refusal names the 9x fields, whatever the map makes of them`() {
        val transferred = EventMapping(
            "owner_transferred",
            to = Lifecycle.OWNER_TRANSFERRED,
            fields = mapOf("toOwnerId" to "ownerId"),
        )
        val map = NineXExample.map.copy(
            aggregates = NineXExample.map.aggregates.map { aggregate ->
                aggregate.copy(
                    events = aggregate.events.map {
                        if (it.from == "order_created") it.copy(fields = mapOf("address" to "shipTo")) else it
                    } + transferred,
                )
            },
        )
        val converter = StreamConverter(MigrationPlan(map, NineXExample.manifest, keepsNul = false))
        fun refused(stream: NineXStream) = assertThrows<MigrationException> { converter.convert(stream) }.message

        refused(order("nul") { detail("a${NUL}b") }).assert()
            .contains("this stream's holds it in event 0 (order_created) address.detail; correct it")
        val transfer = NineXEvent(
            "e-1",
            "owner_transferred",
            NineXStream.DEFAULT_REVISION,
            WowJson.mapper.readTree("{\"toOwnerId\":\"a\\u0000b\"}"),
        )
        refused(order("nul") { copy(events = listOf(transfer)) }).assert()
            .contains("this stream's holds it in event 0 (owner_transferred) toOwnerId; correct it")
        // The transfer replaces the stream's own owner, which reaches no column then.
        val clean = transfer.copy(body = WowJson.mapper.readTree("{\"toOwnerId\":\"customer-2\"}"))
        converter.convert(order("nul") { copy(ownerId = "a${NUL}b", events = listOf(clean)) })
            .scope.ownerId.assert().isEqualTo("customer-2")
        // The import writes it into the request id when another instance holds the request's.
        refused(order("nul") { copy(id = "s${NUL}1") }).assert()
            .startsWith("9.x stream s\\u00001 (").contains("holds it in _id; correct it")
    }

    @Test
    fun `a stream whose tenant holds it is refused, and one whose kept header does is not`() {
        val tenant = order("nul") { copy(aggregateId = aggregateId.copy(tenantId = "a${NUL}b")) }
        assertThrows<MigrationException> { converter(keepsNul = false).convert(tenant) }.message.assert()
            .contains(
                "its tenantId holds \\u0000, which PostgreSQL keeps in no text; correct it in the 9.x store, in the " +
                    "instance's streams and its snapshot, or exclude it with {\"aggregate\"",
            )
        // The log's headers are one JSON text in a text column, which holds the escape.
        val plan = MigrationPlan(
            NineXExample.map.copy(headers = mapOf("app_id" to "app_id")),
            NineXExample.manifest,
            keepsNul = false,
        )
        StreamConverter(plan).convert(order("nul") { copy(header = header + ("app_id" to "a${NUL}b")) })
            .headers["app_id"].assert().isEqualTo("a${NUL}b")
        // The text of the escape is no U+0000.
        val escape = order("escape") { detail("a\\u0000b") }
        converter(keepsNul = false).convert(escape).events.single().body.assert().contains("a\\\\u0000b")
    }

    @Test
    fun `check names every stream that holds it, and import writes nothing`() {
        // The cart is mapped after the order: one of each is named, so the first does not end the check.
        source.add(order("nul-1") { detail("a${NUL}b") })
        source.add(cart("nul-2").copy(ownerId = "a${NUL}b", commandId = "c$NUL"))
        source.add(order("plain"))
        val config = config().toString()

        run("check", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.FAILED)
        printed.lines().filter { it.startsWith("PROBLEM") }.assert().hasSize(2)
            .anyMatch { "example-service.order/(0)/nul-1 v1" in it && "event 0 (order_created) address.detail" in it }
            .anyMatch { "example-service.cart/(0)/nul-2 v1" in it && "it in commandId, ownerId;" in it }
        printed.assert().contains("Mapping check passed.")
            .contains("example-service.order converted: 6 streams, 1 do not convert")
            .contains("example-service.cart converted: 5 streams, 1 do not convert")
            .contains("Conversion check failed: 2 9.x streams would stop the import, each named above.")

        output.reset()
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.FAILED)
        printed.lines().count { it.startsWith("PROBLEM") }.assert().isEqualTo(2)
        printed.assert().doesNotContain("streams imported")
        listOf("plain", created.aggregateId.id).forEach { held(it).assert().isEmpty() }

        // A dry run converts the streams itself, once, and stops at the first the import could not take.
        output.reset()
        run("import", "--config", config, "--dry-run").assert().describedAs(printed).isEqualTo(MigrateData.FAILED)
        printed.assert().contains("FAILED 9.x stream s-nul-1 ").doesNotContain("Converting the 9.x streams")
    }

    @Test
    fun `check --decode names the streams that hold it beside the events that do not read`() {
        source.add(order("nul") { detail("a${NUL}b") })
        NineXExample.cartRemoving("cart-null", "[null]").forEach(source::add)
        run("check", "--config", config().toString(), "--decode").assert().isEqualTo(MigrateData.FAILED)
        // In one read of the store: each once, the stream it does not convert among them.
        printed.lines().filter { it.startsWith("PROBLEM") }.assert().hasSize(2)
            .anyMatch { it.startsWith("PROBLEM 9.x stream s-nul ") }
            .anyMatch { it.startsWith("PROBLEM decode: the 9.x event cart_item_removed") }
        printed.assert().doesNotContain("Converting the 9.x streams")
            .contains("Give each type an @Upgrade that cleans its old shape.")
    }

    @Test
    fun `check --decode advises no upgrade for a stream PostgreSQL cannot hold`() {
        source.add(order("nul") { detail("a${NUL}b") })
        run("check", "--config", config().toString(), "--decode").assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains("0 9.x events of 0 types do not read, and 1 streams do not convert.")
            .doesNotContain("@Upgrade")
    }

    @Test
    fun `an event the map drops stops nothing, whatever it holds`() {
        val noted = NineXEvent(
            "e-2",
            "order_noted",
            NineXStream.DEFAULT_REVISION,
            WowJson.mapper.readTree("{\"note\":\"a\\u0000b\"}"),
        )
        val map = NineXExample.map.copy(
            aggregates = NineXExample.map.aggregates.map {
                it.copy(events = it.events + EventMapping("order_noted", drop = true))
            },
        )
        StreamConverter(MigrationPlan(map, NineXExample.manifest, keepsNul = false))
            .convert(order("nul") { copy(events = events + noted) }).events.assert().hasSize(1)
    }

    @Test
    fun `a stream that does not read is a problem too, and the walk goes on`() {
        source.add(order("broken"))
        nineX = object : NineXEventSource by source {
            override fun instances(aggregate: NineXAggregate, after: NineXAggregateId?, limit: Int, maxStreams: Int) =
                super<NineXEventSource>.instances(aggregate, after, limit, maxStreams)

            override fun instances(
                aggregate: NineXAggregate,
                range: IdRange,
                after: NineXAggregateId?,
                limit: Int,
                maxStreams: Int,
            ) = super<NineXEventSource>.instances(aggregate, range, after, limit, maxStreams)

            override fun streams(aggregate: NineXAggregate, id: NineXAggregateId, fromVersion: Int, limit: Int) =
                if (id.id == "broken") {
                    throw MigrationException("9.x stream s-broken has no commandId.")
                } else {
                    source.streams(aggregate, id, fromVersion, limit)
                }
        }
        run("check", "--config", config().toString()).assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains(
            "PROBLEM the 9.x streams of example-service.order/(0)/broken from v1 does not convert: 9.x stream " +
                "s-broken has no commandId.",
        ).contains("example-service.order converted: 4 streams, 1 do not convert")
            .contains("example-service.cart converted: 4 streams, every one converts")
    }

    @Test
    fun `an instance the map excludes is passed over, and the rest imports`() {
        source.add(order("nul") { detail("a${NUL}b") })
        val config = config(excluding("nul")).toString()
        run("check", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert().contains(
            "Conversion check passed: every 9.x stream converts, and none holds a text PostgreSQL does not take.",
        )
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        held("nul").assert().isEmpty()
        held(created.aggregateId.id).assert().hasSize(4)
    }

    @Test
    fun `into MongoDB a stream that holds it converts, and is imported as it is`() {
        source.add(order("nul") { detail("a${NUL}b") })
        prepared.add(preparedKey("no${NUL}1"))
        val config = mongo(config(RESERVING))
        run("check", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.lines().assert().contains("Conversion check passed: every 9.x stream converts.")
        printed.assert().contains("example-service.order converted: 5 streams, every one converts")
            .doesNotContain("PostgreSQL").doesNotContain("will not be imported")
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        held("nul").single().events.single().body.assert().contains("a\\u0000b")
        printed.assert().contains("PrepareKey order_no reservations done: 1 keys, 1 imported")
            .doesNotContain("UNRESOLVED").doesNotContain("has begun")
        output.reset()
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert().contains("has begun, so their 9.x streams are not converted first again")
            .doesNotContain("Conversion check")
    }

    @Test
    fun `an import that has begun reads no stream for the check again`() {
        val config = config().toString()
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert().contains("Conversion check passed")
        output.reset()
        listOf(emptyArray(), arrayOf("--restart")).forEach { options ->
            run("import", "--config", config, *options).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        }
        printed.assert().doesNotContain("Conversion check").contains(
            "The import of [example-service.order, example-service.cart] has begun, so their 9.x streams are not " +
                "converted first again",
        )
    }

    @Test
    fun `an aggregate the map gained since is converted before its first stream`() {
        val cart = NineXAggregate("example-service", "cart")
        val without = NineXExample.map.copy(
            aggregates = NineXExample.map.aggregates.filterNot { it.source() == cart },
            excluded = listOf(Exclusion(aggregate = cart.toString(), reason = "Later")),
        )
        run("import", "--config", config(WowJson.mapper.writeValueAsString(without)).toString())
            .assert().describedAs(printed).isEqualTo(MigrateData.OK)
        output.reset()
        source.add(cart("nul").copy(spaceId = "a${NUL}b"))
        run("import", "--config", config().toString()).assert().describedAs(printed).isEqualTo(MigrateData.FAILED)
        printed.assert().contains("example-service.cart converted: 5 streams, 1 do not convert")
            .doesNotContain("example-service.order converted")
            .doesNotContain("streams imported")
    }

    @Test
    fun `the stop signal ends the read of the streams at its page`() {
        val config = config().toString()
        listOf("check", "import").forEach { command ->
            output.reset()
            run(command, "--config", config, running = { false }).assert().isEqualTo(MigrateData.OK)
            printed.assert().contains("STOPPED example-service.order's 9.x streams checked up to ")
                .doesNotContain("example-service.cart converted").doesNotContain("streams imported")
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("late")
    fun `one 9x writes after the import stops the tail by its name`(
        why: String,
        change: NineXStream.() -> NineXStream,
    ) {
        val config = config().toString()
        run("import", "--config", config).assert().isEqualTo(MigrateData.OK)
        source.add(order("late") { copy(createTime = System.currentTimeMillis()) }.change())
        run("tail", "--config", config, "--once").assert().isEqualTo(MigrateData.FAILED)
        printed.lines().single { it.startsWith("FAILED") }.assert()
            .startsWith("FAILED 9.x stream s-late ").contains(why)
    }

    @Test
    fun `a PrepareKey key that holds it is unresolved, by its name`() {
        listOf("no-1", "no${NUL}2", "no${NUL}3").forEach { prepared.add(preparedKey(it)) }
        prepared.add(preparedKey("expired$NUL").copy(ttlAt = 1))
        val config = config(RESERVING, pageSize = 1)
        run("check", "--config", config.toString()).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        // Not the expired key, which no target is given.
        printed.lines().filter { "will not be imported" in it }.assert().isEqualTo(
            listOf("2", "3").map {
                "WARNING the PrepareKey order_no/no\\u0000$it will not be imported: it holds \\u0000, which PostgreSQL " +
                    "keeps in no text; reserve another key for its owner in 9.x before the cut-over"
            },
        )
        run("import", "--config", config.toString()).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert().contains(
            "UNRESOLVED PrepareKey order_no/no\\u00002: it holds \\u0000, which PostgreSQL keeps in no text; the key is " +
                "not imported",
        ).contains("PrepareKey order_no reservations done: 4 keys, 1 imported")
        run("compare", "--config", config.toString()).assert().describedAs(printed).isEqualTo(MigrateData.DIFFERS)
        printed.lines().filter { it.startsWith("DIFFERS") }.assert().isEqualTo(
            listOf("2", "3").map {
                "DIFFERS PrepareKey order_no/no\\u0000$it: it holds \\u0000, which PostgreSQL keeps in no text"
            },
        )
        printed.assert().contains(
            "PrepareKey order_no compared: 3 confirmed keys, 2 differ, 2 of them without an owner; ",
        )
    }

    @Test
    fun `a 9x execution that holds it is unresolved, by the text that does`(): Unit = runBlocking {
        val execution = NineXCompensationExample.execution(1)
        val plans = listOf(true, false).associateWith {
            MigrationPlan(NineXCompensationExample.map, NineXCompensationExample.manifest, keepsNul = it).compensation
        }
        listOf(
            execution.copy(id = "a${NUL}b"),
            execution.copy(errorCode = "a${NUL}b"),
            execution.copy(aggregateId = execution.aggregateId.copy(id = "a${NUL}b")),
            execution.copy(aggregateId = execution.aggregateId.copy(tenantId = "a${NUL}b")),
        ).forEach {
            plans.getValue(true).parkedOf(it) { 0 }.assert().isInstanceOf(ParkedTarget.Parked::class.java)
            plans.getValue(false).parkedOf(it) { 0 }.assert().isEqualTo(
                ParkedTarget.Unresolved("its text \"a\\u0000b\" holds \\u0000, which PostgreSQL keeps in no text"),
            )
        }
        plans.getValue(false).parkedOf(execution) { 0 }.assert().isInstanceOf(ParkedTarget.Parked::class.java)
    }

    @Test
    fun `check warns of the unresolved executions that hold it`() {
        val held = NineXCompensationExample.execution(1).copy(errorCode = "a${NUL}b")
        nineXCompensation = InMemoryNineXCompensationSource(NineXCompensationExample.executions().drop(1) + held)
        val config = config(NineXCompensationExample.mapText())
        Files.writeString(directory.resolve("manifest.json"), NineXCompensationExample.MANIFEST_TEXT)
        run("check", "--config", config.toString()).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.lines().filter { "will not be imported: its text" in it }.assert().containsExactly(
            "WARNING the 9.x execution $held will not be imported: its text \"a\\u0000b\" holds \\u0000, which " +
                "PostgreSQL keeps in no text; retry or skip it in 9.x before the cut-over",
        )
    }

    @Test
    fun `check warns and import answers UNRESOLVED for an execution whose failure ledger index row exceeds 2600 bytes`() {
        // Tenant + aggregate id fit MAX_INDEXED (2580 <= 2600) so the stream passes check,
        // but adding the five ledger names (service, subscription_context, subscription, context, aggregate) exceeds 2600.
        val longTenant = OverlongIdsTest.text(2570)
        val execution = NineXCompensationExample.execution(1).let {
            it.copy(aggregateId = NineXAggregateId("order-long", longTenant))
        }
        source.add(order("order-long") { copy(aggregateId = NineXAggregateId("order-long", longTenant)) })
        nineXCompensation = InMemoryNineXCompensationSource(listOf(execution))
        val config = config(NineXCompensationExample.mapText())
        Files.writeString(directory.resolve("manifest.json"), NineXCompensationExample.MANIFEST_TEXT)

        run("check", "--config", config.toString()).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.lines().filter { "failure ledger index row" in it }.assert().hasSize(1)
            .allMatch { it.startsWith("WARNING the 9.x execution ") && "retry or skip it in 9.x before the cut-over" in it }

        output.reset()
        run("import", "--config", config.toString()).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert().contains("UNRESOLVED 9.x execution ${execution.id}")
            .contains("failure ledger index row")
            .contains("1 not imported")

        // MongoDB keeps index rows of any length and imports it cleanly.
        val mongoConfig = mongo(config)
        output.reset()
        run("check", "--config", mongoConfig).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert().doesNotContain("failure ledger index row")
    }

    @Test
    fun `tail warns once per run of each header the map does not keep, without stopping`() {
        val config = config().toString()
        run("import", "--config", config).assert().isEqualTo(MigrateData.OK)
        val now = System.currentTimeMillis()
        source.add(
            order("tail-1") {
                copy(createTime = now, header = header + mapOf("x_late" to "1", "x_other" to "2"))
            },
        )
        source.add(
            order("tail-2") {
                copy(createTime = now + 1, header = header + mapOf("x_late" to "3"))
            },
        )
        source.add(
            cart("tail-3").let {
                it.copy(createTime = now + 2, header = it.header + mapOf("x_late" to "4"))
            },
        )
        output.reset()
        run("tail", "--config", config, "--once").assert().describedAs(printed).isEqualTo(MigrateData.OK)
        val warnings = printed.lines().filter { it.startsWith("WARNING ") && "drops the header" in it }
        warnings.assert().hasSize(2)
            .anyMatch { "\"x_late\"" in it && ("s-tail-1" in it || "s-tail-2" in it) }
            .anyMatch { "\"x_other\"" in it && "s-tail-1" in it }
        held("tail-1").assert().hasSize(1)
        held("tail-2").assert().hasSize(1)

        // import --final also warns once per run for headers written after the tail stopped.
        source.add(
            order("final-1") {
                copy(createTime = now + 3, header = header + mapOf("x_final" to "1"))
            },
        )
        source.add(
            order("final-2") {
                copy(createTime = now + 4, header = header + mapOf("x_final" to "2"))
            },
        )
        output.reset()
        run("import", "--config", config, "--final").assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.lines().filter { it.startsWith("WARNING ") && "drops the header" in it }.assert().hasSize(1)
            .allMatch { "\"x_final\"" in it && ("s-final-1" in it || "s-final-2" in it) }
        held("final-1").assert().hasSize(1)
        held("final-2").assert().hasSize(1)
    }

    /** Where each walk stands, and what failed, with [id] and [key] in every place an id or a key of 9.x's goes. */
    private fun checkpoints(id: NineXAggregateId, key: String): ImportCheckpoints {
        val order = NineXAggregate("example-service", "order")
        val since = ComparisonStart(emptyMap(), 0, "f")
        val again = AgainCheckpoint(since, after = id.id)
        return ImportCheckpoints.EMPTY
            .with(order, AggregateCheckpoint(0, ranges = listOf(RangeCheckpoint("a", "z", after = id))))
            .with(order, CompareCheckpoint(since, after = id, failedInstances = listOf("x"), again = again))
            .with(
                order,
                SnapshotCheckpoint(emptyMap(), after = id, failedInstances = listOf(NineXAggregateId("x", "t")))
            )
            .with("order_no", ReservationCheckpoint(after = key))
            .with(CompensationCheckpoint(after = key))
    }

    @Test
    fun `a position that holds it is recorded cut before it, and every other checkpoint as it is`() {
        val plain = checkpoints(NineXAggregateId("o-1", "t-1"), "k-1")
        plain.withoutNul().assert().isEqualTo(plain)
        checkpoints(NineXAggregateId("o-1${NUL}b", "t-1"), "k-1$NUL").withoutNul().assert().isEqualTo(plain)
        checkpoints(NineXAggregateId("o-1", "t-1${NUL}b"), "k-1").withoutNul().assert().isEqualTo(plain)
    }

    @Test
    fun `failed instances one of which holds it are recorded as too many are`() {
        val order = NineXAggregate("example-service", "order")
        val since = ComparisonStart(emptyMap(), 0, "f")
        val nul = "o${NUL}1"
        val held = ImportCheckpoints.EMPTY
            .with(order, CompareCheckpoint(since, failed = 1, failedInstances = listOf("x", nul)))
            .with(
                order,
                SnapshotCheckpoint(emptyMap(), failed = 1, failedInstances = listOf(NineXAggregateId("x", nul)))
            )
            .withoutNul()
        held.comparisonOf(order)!!.also {
            it.failedInstances.assert().isNull()
            it.failed.assert().isEqualTo(1)
        }
        held.snapshotsOf(order)!!.failedInstances.assert().isNull()
        // A comparison again records no page with one, and says so when it is stopped there.
        AgainCheckpoint(since, failed = listOf("x")).recordable().assert().isTrue()
        AgainCheckpoint(since, failed = listOf("x", nul)).recordable().assert().isFalse()
    }

    @Test
    fun `a range's bound that holds it is cut before it`(): Unit = runBlocking {
        listOf("a", "m${NUL}1", "m${NUL}2", "z").forEach { source.add(order(it) { copy(id = "s-${it.length}-$it") }) }
        val sampled = object : NineXEventSource by source {
            override fun idBoundaries(aggregate: NineXAggregate, ranges: Int) =
                listOf("${NUL}0", "m${NUL}1", "m${NUL}2", "z")
        }
        val checkpoints = InMemoryCheckpointRepository()
        val excluded = listOf("m${NUL}1", "m${NUL}2").map {
            Exclusion(aggregate = "example-service.order", reason = "U+0000", stream = it)
        }
        val plan = MigrationPlan(NineXExample.map.copy(excluded = excluded), NineXExample.manifest)
        val aggregate = NineXAggregate("example-service", "order")
        EventStreamImporter(sampled, plan, { log }, checkpoints).importAll(aggregate)
        checkpoints.load().of(aggregate)!!.ranges!!.map { it.from to it.until }.assert()
            .containsExactly(null to "m", "m" to "z", "z" to null)
        listOf("a", "z", created.aggregateId.id).forEach { held(it).assert().isNotEmpty() }
    }

    /** A key 9.x holds for good for the example's order. */
    private fun preparedKey(key: String) = NineXPreparedKey(
        "order_no",
        key,
        WowJson.mapper.readTree("\"${created.aggregateId.id}\""),
        NineXPreparedKey.TTL_FOREVER,
    )

    companion object {
        private const val NUL = "\u0000"

        /** The example's map, its order's `PrepareKey` order_no mapped. */
        private val RESERVING = NineXExample.MAP_TEXT.replace(
            "\"to\": \"example.order\",",
            "\"to\": \"example.order\", \"reservations\": [{ \"from\": \"order_no\", \"namespace\": \"order.no\" }],",
        )
        private val created = NineXExample.stream("order-stream-v1.json")

        /** The example's order as the instance [id], changed by [change]. */
        fun order(id: String, change: NineXStream.() -> NineXStream = { this }): NineXStream = created.copy(
            id = "s-$id",
            aggregateId = created.aggregateId.copy(id = id),
            commandId = "c-$id",
            requestId = "r-$id",
            header = created.header - NineXHeaders.TRACE_ID,
        ).change()

        /** The stream with [text] as its order's address detail. */
        fun NineXStream.detail(text: String): NineXStream {
            val event = events.single()
            val body = WowJson.mapper.readTree(
                WowJson.mapper.writeValueAsString(event.body)
                    .replace("\"detail\":\"001\"", "\"detail\":${WowJson.mapper.writeValueAsString(text)}"),
            )
            return copy(events = listOf(event.copy(body = body)))
        }

        private fun row(
            field: String,
            change: NineXStream.() -> NineXStream,
            written: (EventStreamRecord) -> String?,
        ): Arguments = Arguments.of(field, change, written)

        /** Each text of a stream the log keeps in a column: how a message names it, and where it is written. */
        @JvmStatic
        fun texts(): List<Arguments> = listOf(
            row("event 0 (order_created) address.detail", { detail("a${NUL}b") }) {
                WowJson.mapper.readTree(it.events.single().body).at("/address/detail").asString()
            },
            row("commandId", { copy(commandId = "a${NUL}b") }) { it.commandId },
            row("requestId", { copy(requestId = "a${NUL}b") }) { it.requestId },
            row("ownerId", { copy(ownerId = "a${NUL}b") }) { it.scope.ownerId },
            row("spaceId", { copy(spaceId = "a${NUL}b") }) { it.scope.spaceId },
            row(
                "header.trace_id",
                { copy(header = header + ("trace_id" to "a${NUL}b")) }
            ) { it.causation?.correlationId },
            row("header.command_operator", { copy(header = header + ("command_operator" to "a${NUL}b")) }) {
                it.operator?.id
            },
        )

        /** What the tail meets first: a text of the stream, and the id or the tenant its first read of the log names. */
        @JvmStatic
        fun late(): List<Arguments> = listOf(
            Arguments.of("event 0 (order_created) address.detail", { s: NineXStream -> s.detail("a${NUL}b") }),
            Arguments.of(
                "V10 refuses its aggregate id",
                { s: NineXStream -> s.copy(aggregateId = s.aggregateId.copy(id = "a${NUL}b")) }
            ),
            Arguments.of(
                "its tenantId holds \\u0000",
                { s: NineXStream -> s.copy(aggregateId = s.aggregateId.copy(tenantId = "a${NUL}b")) }
            ),
            Arguments.of(
                "tenantId (3000 bytes)",
                { s: NineXStream -> s.copy(aggregateId = s.aggregateId.copy(tenantId = OverlongIdsTest.text(3000))) }
            ),
        )
    }
}
