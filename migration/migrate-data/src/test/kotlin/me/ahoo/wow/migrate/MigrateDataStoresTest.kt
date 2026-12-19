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

    /** What the run prints from here on: a step's own lines, apart from an earlier run's. */
    private fun printedSince(start: Int): String = printed.substring(start)

    @Test
    fun `a second target with the first's checkpoint should be refused, naming --restart, and start over with it`() {
        val config = config().toString()
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        val first = stored().stores!!
        first.assert().isEqualTo(StoreIdentities(source.identity, checkpointTable.recordedIdentity!!))
        // Another target: its checkpoint table records an id of its own.
        checkpointTable.recordedIdentity = null
        var start = printed.length
        run("import", "--config", config).assert().isEqualTo(MigrateData.FAILED)
        printedSince(start).assert()
            .contains("The checkpoints in $file were made against other stores than this run's: the V10 target differ")
            .contains("Run with --restart to start them over against this run's stores, or name a new checkpoint.")
            .doesNotContain("the 9.x source")
            .doesNotContain("Import done.")
        stored().stores.assert().isEqualTo(first)
        start = printed.length
        run("import", "--config", config, "--restart").assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printedSince(start).assert()
            .contains("The checkpoints in $file were made against other stores: --restart starts them over")
            .contains("Import done.")
        stored().stores.assert().isEqualTo(first.copy(target = checkpointTable.recordedIdentity!!))
        stored().of(order)!!.completed.assert().isTrue()
    }

    @Test
    fun `a copy of the source restored without its collections' UUIDs should be refused, by every command`() {
        val config = config().toString()
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        val before = stored()
        source.identity = "a copy restored without --preserveUUID"
        listOf(listOf("tail", "--once"), listOf("compare"), listOf("snapshot"), listOf("import")).forEach { command ->
            val start = printed.length
            run(command.first(), "--config", config, *command.drop(1).toTypedArray())
                .assert().describedAs(command.joinToString(" ")).isEqualTo(MigrateData.FAILED)
            printedSince(start).assert().describedAs(command.joinToString(" "))
                .contains("were made against other stores than this run's: the 9.x source differ")
                .doesNotContain("the V10 target")
        }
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
        Files.writeString(file, Files.readString(file).replace(Regex(""",\s*"stores"\s*:\s*\{[^}]*}"""), ""))
        stored().stores.assert().isNull()
        val start = printed.length
        run("tail", "--config", config, "--once").assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printedSince(start).assert().contains(
            "WARNING The checkpoints in $file name no stores (an earlier version of the tool wrote them): they are " +
                "taken as made against this run's 9.x source and V10 target, and record them from now on.",
        )
        stored().stores.assert().isEqualTo(StoreIdentities(source.identity, checkpointTable.recordedIdentity!!))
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
        source.identity = "another 9.x database"
        val start = printed.length
        run("import", "--config", config).assert().isEqualTo(MigrateData.FAILED)
        printedSince(start).assert()
            .contains("The checkpoints target:example were made against other stores than this run's: the 9.x source")
        checkpointTable.load(CheckpointTable.IDENTITY).assert().isNull()
    }

    @Test
    fun `a run started over against other stores meanwhile should stop at its next read`(): Unit =
        kotlinx.coroutines.runBlocking {
            val inner = InMemoryCheckpointRepository()
            val mine = StoreIdentities("source", "target")
            val checked = StoreCheckedCheckpoints(inner, mine, "The checkpoints", restart = false, report = {}).admit()
            checked.load().stores.assert().isEqualTo(mine)
            inner.save(ImportCheckpoints.EMPTY.copy(stores = StoreIdentities("source", "another target")))
            org.junit.jupiter.api.assertThrows<MigrationException> { checked.load() }
            org.junit.jupiter.api.assertThrows<MigrationException> { checked.update { it } }
                .message.assert().contains("the V10 target differ")
        }
}
