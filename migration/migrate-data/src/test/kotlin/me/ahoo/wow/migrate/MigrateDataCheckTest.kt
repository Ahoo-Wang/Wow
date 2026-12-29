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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.migrate.UnstorableTextsTest.Companion.order
import me.ahoo.wow.migrate.example.CartItem
import me.ahoo.wow.migrate.example.CartItemAdded
import me.ahoo.wow.migrate.example.CartItemRemoved
import me.ahoo.wow.migrate.example.CartState
import me.ahoo.wow.migrate.example.NineXCompensationExample
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.PrintStream
import java.nio.file.Files
import java.time.Instant
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

internal class MigrateDataCheckTest : MigrateDataFixtures() {
    @Test
    fun `draft-map replaces a map whole, forced to the disk before the move and its name after it`() {
        val config = config().toString()
        val map = directory.resolve("migration-map.json").toAbsolutePath()
        val forced = mutableListOf<String>()
        files = DurableFiles { at, channel ->
            forced += if (Files.isDirectory(at)) "directory $at" else "temporary"
            channel.force(true)
        }

        run("draft-map", "--config", config, "--force").assert().describedAs(printed).isEqualTo(MigrateData.OK)

        forced.assert().containsExactly("temporary", "directory ${map.parent}")
        MigrationMap.read(Files.readString(map)).aggregates.assert().isNotEmpty()
        directory.listDirectoryEntries().filter { it.name.endsWith(".tmp") }.assert().isEmpty()
    }

    @Test
    fun `draft-map drafts a map check accepts, and never replaces one without --force`() {
        val config = config().toString()
        val map = directory.resolve("migration-map.json")
        run("draft-map", "--config", config).assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains("$map exists: draft-map writes a new map, so pass --force to replace it, or --out.")
        Files.delete(map)

        run("draft-map", "--config", config, "--dry-run").assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert().contains("\"from\" : \"example-service.order\"").contains("Nothing was written.")
        Files.exists(map).assert().isFalse()

        run("draft-map", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert().contains("UNSOURCED example.order").contains("Draft written to $map: 2 aggregates")
        val draft = MigrationMap.read(Files.readString(map))
        draft.aggregates.map { it.to }.assert().containsExactly("example.cart", "example.order")
        draft.exceptions.assert().isNotEmpty()
        run("check", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert().contains("WARNING the draft's exception, for a person to resolve and delete: UNSOURCED")

        run("draft-map", "--config", config, "--force").assert().isEqualTo(MigrateData.OK)
        val elsewhere = directory.resolve("draft.json")
        run("draft-map", "--config", config, "--out", elsewhere.toString()).assert().isEqualTo(MigrateData.OK)
        MigrationMap.read(Files.readString(elsewhere)).assert().isEqualTo(draft)
        run("draft-map", "--config", config, "--out").assert().isEqualTo(MigrateData.USAGE_ERROR)
        run("draft-map", "--config", config, "--restart").assert().isEqualTo(MigrateData.USAGE_ERROR)
    }

    @Test
    fun `check reports and writes nothing`() {
        run("check", "--config", config().toString()).assert().isEqualTo(MigrateData.OK)
        printed.assert().contains("Mapping check passed.").doesNotContain("(createTime, _id)")
        closed.assert().isTrue()
        Files.exists(directory.resolve("migrate-data.checkpoint.json")).assert().isFalse()
    }

    @Test
    fun `draft-map and check should fail on a store without an event stream, naming the store`() {
        // What a misnamed database reads as: a store holding nothing.
        nineX = InMemoryNineXEventSource()
        val path = config().toString()
        run("draft-map", "--config", path, "--dry-run").assert().isEqualTo(MigrateData.FAILED)
        run("check", "--config", path).assert().isEqualTo(MigrateData.FAILED)
        printed.lines().filter { it.startsWith("FAILED") }.assert().containsOnly(
            "FAILED the in-memory store holds no 9.x event stream: check source.database, and the variable an env: " +
                "value names.",
        ).hasSize(2)
    }

    /** #10410: into MongoDB, `check` converted none, and `import` stopped at it with the order's streams in the log. */
    @ParameterizedTest(name = "into MongoDB: {0}")
    @ValueSource(booleans = [true, false])
    fun `check and import name each stream that does not convert before any is imported`(intoMongo: Boolean) {
        // The cart is mapped after the order.
        val renaming = NineXExample.MAP_TEXT.replace(
            "\"from\": \"cart_quantity_changed\",",
            "\"from\": \"cart_quantity_changed\", \"fields\": { \"changed\": \"both\" },",
        )
        renaming.assert().isNotEqualTo(NineXExample.MAP_TEXT)
        val quantity = NineXExample.streams().first { it.events.single().name == "cart_quantity_changed" }
        val body = WowJson.mapper.readTree("""{"changed":1,"both":2}""")
        listOf("cart-1", "cart-2").forEach { id ->
            source.add(
                quantity.copy(
                    id = "s-$id",
                    aggregateId = NineXAggregateId(id, "(0)"),
                    commandId = "c-$id",
                    requestId = "r-$id",
                    version = 1,
                    events = listOf(quantity.events.single().copy(body = body)),
                ),
            )
        }
        val config = config(renaming).let { if (intoMongo) mongo(it) else it.toString() }
        listOf("check", "import").forEach { command ->
            output.reset()
            run(command, "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.FAILED)
            val problems = listOf("cart-1", "cart-2").map {
                val stream = "9.x stream s-$it (example-service.cart/(0)/$it v1)"
                "PROBLEM $stream does not convert: $stream, event 0 (cart_quantity_changed): the 9.x fields both and " +
                    "changed both become both, and one would overwrite the other."
            }
            printed.lines().filter { it.startsWith("PROBLEM") }.assert().containsExactlyInAnyOrderElementsOf(problems)
            printed.assert().contains("Mapping check passed.")
                .contains("Conversion check failed: 2 9.x streams would stop the import, each named above.")
                .doesNotContain("streams imported")
        }
        runBlocking { log.read(NineXExample.orderModel.type.ref("(0)", "0VY3GwaK4OmV00E")).toList() }.assert().isEmpty()
    }

    @ParameterizedTest(name = "into MongoDB: {0}")
    @ValueSource(booleans = [true, false])
    fun `check names each key and each execution the import leaves out, whatever the target (#10685)`(
        intoMongo: Boolean,
    ) {
        val reasons = ownerlessKeys()
        source.add(order("left-out"))
        val orderId = NineXCompensationExample.ORDER_ID
        val until = System.currentTimeMillis() + 3_600_000
        prepare("NO-4", """{"orderId":"$orderId"}""", ttlAt = until)
        prepare("NO-5", """{"orderId":"left-out"}""")
        // Neither the expired key, which nothing holds any more, nor the one that is imported.
        prepare("NO-6", """{"orderId":"$orderId"}""", ttlAt = 1)
        prepare("NO-7", """{"orderId":"$orderId"}""")
        val leftOut = NineXCompensationExample.execution(2)
            .let { it.copy(aggregateId = it.aggregateId.copy(id = "left-out")) }
        nineXCompensation = InMemoryNineXCompensationSource(listOf(NineXCompensationExample.execution(1), leftOut))
        val map = excluding("left-out", reserving(NineXCompensationExample.mapText()))
        val config = config(map).let { if (intoMongo) mongo(it) else it.toString() }
        Files.writeString(directory.resolve("manifest.json"), NineXCompensationExample.MANIFEST_TEXT)

        run("check", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        val excluded = "the 9.x stream example-service.order \"left-out\", is excluded: A 9.x defect"
        printed.lines().filter { "will not be imported" in it }.assert().containsExactlyElementsOf(
            reasons.map { (key, reason) ->
                "WARNING the PrepareKey order_no/$key will not be imported: $reason; correct it in 9.x, or the map's " +
                    "ownerId, before the cut-over"
            } + listOf(
                "WARNING the PrepareKey order_no/NO-4 will not be imported: it is pending, its time to live not over " +
                    "until ${Instant.ofEpochMilli(until)}; let 9.x confirm or release it before the cut-over",
                "WARNING the PrepareKey order_no/NO-5 will not be imported: its owner, $excluded",
                "WARNING the 9.x execution $leftOut will not be imported: its instance, $excluded; retry or skip it " +
                    "in 9.x before the cut-over",
            ),
        )
    }

    @Test
    fun `check --decode reads every 9x event with the V10 models, and lists each that does not read`() {
        val config = config().toString()
        run("check", "--config", config, "--decode").assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert().contains("example-service.order decoded: 4 streams, 4 events, every one read")
            .contains("Decode check passed: the V10 models read every 9.x event.")
        NineXExample.cartRemoving("cart-null", "[null]").forEach(source::add)
        run("check", "--config", config, "--decode").assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains("PROBLEM decode: the 9.x event cart_item_removed@0.0.1 of 9.x stream ")
            .contains(
                "Decode check failed: 1 9.x events of 1 types do not read, and 0 streams do not convert. Give each " +
                    "type an @Upgrade that cleans its old shape.",
            )
        // Nothing is decoded on a map the check fails.
        val payment = NineXExample.stream("cart-stream-v1.json").let {
            it.copy(id = "payment-1", aggregate = NineXAggregate("example-service", "payment"))
        }
        source.add(payment)
        run("check", "--config", config, "--decode").assert().isEqualTo(MigrateData.FAILED)
        printed.assert().endsWith("Decode check not run: the mapping check failed.${System.lineSeparator()}")
    }

    @Test
    fun `check into MongoDB reads reserved keys and fails on one that does not read`() {
        val reservingMap = NineXExample.MAP_TEXT.replace(
            "\"to\": \"example.order\",",
            "\"to\": \"example.order\", \"reservations\": [{ \"from\": \"order_no\", \"namespace\": \"order.no\" }],",
        )
        prepared.add(
            NineXPreparedKey(
                "order_no",
                "no-1",
                WowJson.mapper.readTree("\"0VY3GwaK4OmV00E\""),
                NineXPreparedKey.TTL_FOREVER,
            ),
        )
        nineXReservations = object : NineXReservationSource by prepared {
            override fun keys(name: String, after: String?, limit: Int): List<NineXPreparedKey> =
                throw MigrationException("The 9.x PrepareKey $name/no-1 does not read.")
        }
        run(
            "check",
            "--config",
            mongo(config(reservingMap))
        ).assert().describedAs(printed).isEqualTo(MigrateData.FAILED)
        printed.assert().contains("FAILED The 9.x PrepareKey order_no/no-1 does not read.")
    }

    @Test
    fun `check --decode reads reserved keys and unresolved executions after decoding`() {
        val reservingMap = NineXCompensationExample.mapText().replace(
            "\"to\": \"example.order\",",
            "\"to\": \"example.order\", \"reservations\": [{ \"from\": \"order_no\", \"namespace\": \"order.no\" }],",
        )
        prepared.add(
            NineXPreparedKey(
                "order_no",
                "no\u00001",
                WowJson.mapper.readTree("\"0VY3GwaK4OmV00E\""),
                NineXPreparedKey.TTL_FOREVER,
            ),
        )
        val held = NineXCompensationExample.execution(1).copy(errorCode = "a\u0000b")
        nineXCompensation = InMemoryNineXCompensationSource(NineXCompensationExample.executions().drop(1) + held)
        val path = config(reservingMap)
        Files.writeString(directory.resolve("manifest.json"), NineXCompensationExample.MANIFEST_TEXT)

        run("check", "--config", path.toString(), "--decode").assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert()
            .contains("Decode check passed: the V10 models read every 9.x event.")
            .contains("WARNING the PrepareKey order_no/no\\u00001 will not be imported")
            .contains("WARNING the 9.x execution $held will not be imported")

        // An unreadable key or execution fails check --decode too.
        nineXReservations = object : NineXReservationSource by prepared {
            override fun keys(name: String, after: String?, limit: Int): List<NineXPreparedKey> =
                throw MigrationException("The 9.x PrepareKey $name/bad does not read.")
        }
        output.reset()
        run(
            "check",
            "--config",
            path.toString(),
            "--decode"
        ).assert().describedAs(printed).isEqualTo(MigrateData.FAILED)
        printed.assert().contains("FAILED The 9.x PrepareKey order_no/bad does not read.")

        nineXReservations = prepared
        val baseComp = checkNotNull(nineXCompensation)
        nineXCompensation = object : NineXCompensationSource by baseComp {
            override fun unresolved(after: String?, limit: Int): List<NineXExecutionFailed> =
                throw MigrationException("9.x execution bad does not read.")
        }
        output.reset()
        run(
            "check",
            "--config",
            path.toString(),
            "--decode"
        ).assert().describedAs(printed).isEqualTo(MigrateData.FAILED)
        printed.assert().contains("FAILED 9.x execution bad does not read.")
    }

    @Test
    fun `check --decode fails on fields no class reads with consequence wording, and passes once named`() {
        val config = config().toString()
        NineXExample.cartAs("cart-noted").map { stream ->
            val body = """{"changed":{"productId":"p","quantity":2,"note":"n"}}"""
            stream.copy(
                events = stream.events.map {
                    if (it.name == "cart_quantity_changed") it.copy(body = WowJson.mapper.readTree(body)) else it
                },
            )
        }.forEach(source::add)
        fun unreadProblems() = printed.lines().filter {
            it.startsWith("PROBLEM decode: no class") && "cart_quantity_changed@0.0.1" in it
        }

        run("check", "--config", config, "--decode").assert().describedAs(printed).isEqualTo(MigrateData.FAILED)
        printed.assert().contains(
            "Decode check failed: 0 9.x events of 0 types do not read, and 0 streams do not convert, and 1 event " +
                "types hold unread fields. Read each unread field or name it in @JsonIgnoreProperties on its class.",
        ).doesNotContain("Decode check passed").doesNotContain("loses their values without a word")
        unreadProblems().assert().hasSize(1)
        unreadProblems().single().assert()
            .contains("${CartItem::class.java.name}.note", "rebuilding", "@JsonIgnoreProperties")
            .doesNotContain("@Access")

        // Naming the field in @JsonIgnoreProperties resolves the failure and lets check --decode pass.
        @JsonIgnoreProperties("note")
        data class CartItemIgnoringNote(val productId: String, val quantity: Int)
        data class CartQuantityChangedIgnoringNote(val changed: CartItemIgnoringNote)
        val ignoringCart = aggregate<CartState>(NineXExample.CONTEXT, "cart") {
            initial { CartState(it.id) }
            evolve<CartItemAdded> { items = items + it.added }
            evolve<CartQuantityChangedIgnoringNote>("example.cart.CartQuantityChanged") { }
            evolve<CartItemRemoved> { }
        }
        output.reset()
        MigrateData(
            PrintStream(output, true),
            { _, _ -> connections },
            models = { MigrationModels(listOf(NineXExample.orderModel, ignoringCart)) },
        ).run(listOf("check", "--config", config, "--decode"))
            .assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert().contains("Decode check passed")

        // An event that does not read fails the check too, and unread fields are listed beside it.
        output.reset()
        NineXExample.cartRemoving("cart-null", "[null]").forEach(source::add)
        run("check", "--config", config, "--decode").assert().isEqualTo(MigrateData.FAILED)
        unreadProblems().assert().hasSize(1)
        printed.assert().contains(
            ", and 1 event types hold unread fields. Give each type an @Upgrade that cleans its old shape. Read each " +
                "unread field or name it in @JsonIgnoreProperties on its class.",
        )
    }

    @Test
    fun `check --decode tailors summary advice for @Upgrade leftovers and direct wow lifecycle mappings`() {
        val created = NineXExample.stream("order-stream-v1.json")
        val leftoverBody = (created.events.single().body as tools.jackson.databind.node.ObjectNode)
            .deepCopy().put("channel", "app")
        source.add(
            created.copy(
                id = "order-leftover",
                aggregateId = NineXAggregateId("order-leftover", "(0)"),
                commandId = "cmd-leftover",
                requestId = "req-leftover",
                events = listOf(created.events.single().copy(body = leftoverBody)),
            ),
        )
        val deleted = NineXExample.stream("order-stream-v4.json").let {
            it.copy(
                id = "order-deleted",
                version = it.version + 1,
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
        }
        source.add(deleted)
        val mapWithDelete = NineXExample.MAP_TEXT.replace(
            """{ "from": "order_received", "to": "OrderReceived" }""",
            """{ "from": "order_received", "to": "OrderReceived" }, { "from": "order_deleted", "to": "wow.lifecycle.AggregateDeleted" }""",
        )
        val cfg = config(mapWithDelete).toString()

        run("check", "--config", cfg, "--decode").assert().describedAs(printed).isEqualTo(MigrateData.FAILED)
        printed.assert()
            .contains("2 event types hold unread fields.")
            .contains("Remove each @Upgrade leftover in @Upgrade")
            .contains(
                "composed with lifecycle instead of directly to a wow.lifecycle.* event, " +
                    "and remove any extra entries from lifecycle.fields.",
            )
    }
}
