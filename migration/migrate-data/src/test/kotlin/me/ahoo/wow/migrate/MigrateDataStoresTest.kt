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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * The checkpoints name the stores they were made against (#9850): a run against other stores is refused, naming
 * `--restart` and a new checkpoint, rather than resuming from progress those stores do not hold.
 */
internal class MigrateDataStoresTest : MigrateDataFixtures() {
    private val order = NineXAggregate("example-service", "order")

    private val file: Path get() = directory.resolve("migrate-data.checkpoint.json")

    private fun stored(): ImportCheckpoints = ImportCheckpoints.read(Files.readString(file), "the test's checkpoints")

    /** The checkpoints as an earlier version of the tool wrote them: without `stores`. */
    private fun withoutStores() {
        val tree = WowJson.mapper.readTree(Files.readString(file)) as tools.jackson.databind.node.ObjectNode
        tree.remove("stores")
        Files.writeString(file, WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(tree))
    }

    /** The example's map without the aggregate mapped from [from]. */
    private fun mapWithout(from: String): String {
        val map = WowJson.mapper.readTree(NineXExample.MAP_TEXT) as tools.jackson.databind.node.ObjectNode
        val aggregates = map.get("aggregates") as tools.jackson.databind.node.ArrayNode
        aggregates.remove(aggregates.indexOfFirst { it.get("from").asString() == from })
        // Another V10 store takes it, as a map that names it not yet says.
        (map.get("excluded") as? tools.jackson.databind.node.ArrayNode ?: map.putArray("excluded"))
            .addObject().put("aggregate", from).put("reason", "Not migrated yet")
        return WowJson.mapper.writeValueAsString(map)
    }

    /** What the run prints from here on: a step's own lines, apart from an earlier run's. */
    private fun printedSince(start: Int): String = printed.substring(start)

    @Test
    fun `a second target with the first's checkpoint should be refused, naming --restart, and start over with it`() {
        val config = config().toString()
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        val first = stored().stores!!
        first.source.assert().containsEntry(ORDER_EVENTS, "uuid-$ORDER_EVENTS")
        first.target.assert().isEqualTo(checkpointTable.recordedIdentity)
        // Another target: its checkpoint table records an id of its own.
        checkpointTable.recordedIdentity = null
        var start = printed.length
        run("import", "--config", config).assert().isEqualTo(MigrateData.FAILED)
        printedSince(start).assert()
            .contains("The checkpoints in $file were made against other stores than this run's: the V10 target differ")
            .contains("Run the command with --restart (tail: import --restart) to start them over")
            .doesNotContain("the 9.x source")
            .doesNotContain("Import done.")
        stored().stores.assert().isEqualTo(first)
        start = printed.length
        run("import", "--config", config, "--restart").assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printedSince(start).assert()
            .contains("The checkpoints in $file were made against other stores: --restart starts them over")
            .contains("every command's progress dropped.")
            .contains("Import done.")
        stored().stores.assert().isEqualTo(first.copy(target = checkpointTable.recordedIdentity!!))
        stored().of(order)!!.completed.assert().isTrue()
    }

    @Test
    fun `a copy of the source restored without its collections' UUIDs should be refused, by every command`() {
        val config = config().toString()
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        val before = stored()
        source.uuids[ORDER_EVENTS] = "a copy restored without --preserveUUID"
        val commands = listOf(
            listOf("tail", "--once"),
            listOf("compare"),
            listOf("snapshot"),
            listOf("export"),
            listOf("import"),
        )
        commands.forEach { command ->
            val start = printed.length
            run(command.first(), "--config", config, *command.drop(1).toTypedArray())
                .assert().describedAs(command.joinToString(" ")).isEqualTo(MigrateData.FAILED)
            printedSince(start).assert().describedAs(command.joinToString(" "))
                .contains(
                    "were made against other stores than this run's: the 9.x source ($ORDER_EVENTS has another UUID) differ"
                )
                .doesNotContain("the V10 target")
        }
        stored().assert().isEqualTo(before)
        // A dry run keeps no checkpoint, and is not held to them.
        run("import", "--config", config, "--dry-run").assert().describedAs(printed).isEqualTo(MigrateData.OK)
        stored().assert().isEqualTo(before)
    }

    @Test
    fun `the same stores under other addresses should be the same, and resume`() {
        val config = config()
        run("import", "--config", config.toString()).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        val before = stored()
        // Renamed hosts: the identities come from the stores, not from their addresses.
        Files.writeString(config, Files.readString(config).replace("localhost", "db.internal.example"))
        val start = printed.length
        run("import", "--config", config.toString()).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printedSince(start).assert().contains("Import done.").doesNotContain("other stores")
        stored().stores.assert().isEqualTo(before.stores)
        checkpointTable.identitiesRecorded.assert().isEqualTo(1)
    }

    @Test
    fun `checkpoints that name no stores should be adopted with a warning, and record them`() {
        val config = config().toString()
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        // As an earlier version of the tool wrote them.
        withoutStores()
        stored().stores.assert().isNull()
        val start = printed.length
        run("tail", "--config", config, "--once").assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printedSince(start).assert().contains(
            "WARNING The checkpoints in $file name no stores (an earlier version of the tool wrote them): they are " +
                "taken as made against this run's 9.x source and V10 target, and record them from now on.",
        )
        stored().stores!!.source.assert().containsEntry(ORDER_EVENTS, "uuid-$ORDER_EVENTS")
        stored().stores!!.target.assert().isEqualTo(checkpointTable.recordedIdentity)
        stored().of(order)!!.completed.assert().isTrue()
        // Once recorded, a run against them warns no more.
        val again = printed.length
        run("tail", "--config", config, "--once").assert().isEqualTo(MigrateData.OK)
        printedSince(again).assert().doesNotContain("WARNING The checkpoints")
    }

    @Test
    fun `checkpoints kept in the target are held to the stores too`() {
        val config = config(checkpoint = "target:example").toString()
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        source.uuids[ORDER_EVENTS] = "another 9.x database"
        val start = printed.length
        run("import", "--config", config).assert().isEqualTo(MigrateData.FAILED)
        printedSince(start).assert()
            .contains("The checkpoints target:example were made against other stores than this run's: the 9.x")
    }

    @Test
    fun `a run started over against other stores meanwhile should stop at its next read`(): Unit =
        kotlinx.coroutines.runBlocking {
            val inner = InMemoryCheckpointRepository()
            val mine = StoreIdentities(mapOf(ORDER_EVENTS to "source"), "target")
            val checked = StoreCheckedCheckpoints(inner, mine.source, mine.target, "The checkpoints", false, {}).admit()
            checked.load().stores.assert().isEqualTo(mine)
            inner.save(ImportCheckpoints.EMPTY.copy(stores = mine.copy(target = "another target")))
            org.junit.jupiter.api.assertThrows<MigrationException> { checked.load() }
            org.junit.jupiter.api.assertThrows<MigrationException> { checked.update { it } }
                .message.assert().contains("the V10 target differ")
        }

    @Test
    fun `a run that found a collection absent goes on once another run records it, created since`(): Unit =
        kotlinx.coroutines.runBlocking {
            val inner = InMemoryCheckpointRepository()
            val early = StoreCheckedCheckpoints(
                inner,
                mapOf(ORDER_EVENTS to "uuid-order", CART_EVENTS to null),
                "target",
                "The checkpoints",
                false,
                {},
            ).admit()
            // A command started after the collection was created records it.
            StoreCheckedCheckpoints(
                inner,
                mapOf(ORDER_EVENTS to "uuid-order", CART_EVENTS to "uuid-cart"),
                "target",
                "The checkpoints",
                false,
                {},
            ).admit()
            early.update { it }.stores!!.source.assert().containsEntry(CART_EVENTS, "uuid-cart")
            early.load().stores!!.source.assert().containsEntry(ORDER_EVENTS, "uuid-order")
            // Started over by another run against a collection of another UUID: this run stops at its next read.
            StoreCheckedCheckpoints(
                inner,
                mapOf(ORDER_EVENTS to "uuid-order-2", CART_EVENTS to "uuid-cart"),
                "target",
                "The checkpoints",
                true,
                {},
            ).admit()
            org.junit.jupiter.api.assertThrows<MigrationException> { early.update { it } }.message.assert()
                .contains("were started over by another run since this run started")
                .contains("$ORDER_EVENTS has another UUID")
                .doesNotContain(CART_EVENTS)
            org.junit.jupiter.api.assertThrows<MigrationException> { early.load() }
        }

    @Test
    fun `a restart against another target forgets its recorded keys, against another source keeps them`(): Unit =
        kotlinx.coroutines.runBlocking {
            val key = ImportedKey(
                name = "order_no",
                context = "shop",
                tenantId = "t1",
                namespace = "order-no",
                key = "ORD-1",
                aggregate = "order",
                ownerTenantId = "t1",
                ownerId = "ord-1",
            )
            val made = StoreIdentities(mapOf(ORDER_EVENTS to "source"), "target")
            suspend fun restarted(stores: StoreIdentities): List<ImportedKey> {
                val keys = InMemoryImportedKeys().also { it.add(listOf(key)) }
                val inner = InMemoryCheckpointRepository(ImportCheckpoints.EMPTY.copy(stores = made))
                StoreCheckedCheckpoints(inner, stores.source, stores.target, "The checkpoints", true, {}, keys)
                    .admit().load().stores.assert().isEqualTo(stores)
                return keys.all
            }
            restarted(made.copy(target = "another target")).assert().isEmpty()
            restarted(made.copy(source = mapOf(ORDER_EVENTS to "another source"))).assert().containsExactly(key)
            restarted(made).assert().containsExactly(key)
        }

    @Test
    fun `the compensation database is part of the source's identity`(): Unit = kotlinx.coroutines.runBlocking {
        val aggregates = listOf(order)
        val without = connections.storeIdentities(aggregates)
        val compensation = InMemoryNineXCompensationSource()
        nineXCompensation = compensation
        val with = connections.storeIdentities(aggregates)
        with.source.assert().isNotEqualTo(without.source)
        with.target.assert().isEqualTo(without.target)
        compensation.uuid = "another compensation database"
        connections.storeIdentities(aggregates).source.assert().isNotEqualTo(with.source)
    }

    @Test
    fun `where the target's checkpoint table cannot be opened, a new run is refused, an earlier version's resume goes on`() {
        val config = config().toString()
        val refusal = "wow_migrate_checkpoint does not exist, and the store only validates its schema (ddl validate)."
        checkpointTable.identityRefusal = refusal
        run("import", "--config", config).assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains("FAILED $refusal").doesNotContain("Import done.")
        Files.exists(file).assert().isFalse()
        // A checkpoint an earlier version wrote, its target's table not created: the resume goes on as on main.
        checkpointTable.identityRefusal = null
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        withoutStores()
        checkpointTable.identityRefusal = refusal
        val start = printed.length
        run("tail", "--config", config, "--once").assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printedSince(start).assert().contains(
            "WARNING The checkpoints in $file name no stores, and the target's checkpoint collection cannot be " +
                "opened ($refusal): this resume goes on unchecked",
        )
        stored().stores.assert().isNull()
        stored().of(order)!!.tailedAt.assert().isNotNull()
    }

    @Test
    fun `the source growing should go on and be recorded, a recorded collection changed or gone be refused`() {
        val config = config().toString()
        // A mapped aggregate's first stream: its collection does not exist yet when the import starts.
        source.absent += CART_EVENTS
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        stored().stores!!.source.keys.assert().contains(ORDER_EVENTS).doesNotContain(CART_EVENTS)
        source.absent -= CART_EVENTS
        run("compare", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        stored().stores!!.source.assert().containsEntry(CART_EVENTS, "uuid-$CART_EVENTS")
        // A compensation section added to the configuration: its collection is recorded too.
        nineXCompensation = InMemoryNineXCompensationSource()
        run("snapshot", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        stored().stores!!.source.assert().containsKey("execution_failed_snapshot")
        run("tail", "--config", config, "--once").assert().describedAs(printed).isEqualTo(MigrateData.OK)
        stored().stores!!.source.assert().containsEntry("execution_failed_snapshot", "uuid-execution_failed_snapshot")
        val grown = stored().stores
        // A recorded collection with another UUID, or gone, is another store.
        source.uuids[CART_EVENTS] = "dropped and created again"
        var start = printed.length
        run("tail", "--config", config, "--once").assert().isEqualTo(MigrateData.FAILED)
        printedSince(start).assert().contains("the 9.x source ($CART_EVENTS has another UUID) differ")
        source.uuids -= CART_EVENTS
        source.absent += ORDER_EVENTS
        start = printed.length
        run("import", "--config", config).assert().isEqualTo(MigrateData.FAILED)
        printedSince(start).assert().contains("the 9.x source ($ORDER_EVENTS is gone) differ")
        stored().stores.assert().isEqualTo(grown)
    }

    @Test
    fun `an aggregate added to the map should go on and be recorded, one taken out keep its record`() {
        run("import", "--config", config(map = mapWithout("example-service.cart")).toString())
            .assert().describedAs(printed).isEqualTo(MigrateData.OK)
        stored().stores!!.source.keys.assert().doesNotContain(CART_EVENTS)
        run("import", "--config", config().toString()).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        stored().stores!!.source.assert().containsEntry(CART_EVENTS, "uuid-$CART_EVENTS")
        // Out of the map again, its collection is not read, and its record stays.
        run("import", "--config", config(map = mapWithout("example-service.cart")).toString())
            .assert().describedAs(printed).isEqualTo(MigrateData.OK)
        stored().stores!!.source.assert().containsEntry(CART_EVENTS, "uuid-$CART_EVENTS")
    }

    private companion object {
        const val ORDER_EVENTS = "order_event_stream"
        const val CART_EVENTS = "cart_event_stream"
    }
}
