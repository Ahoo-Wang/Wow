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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.subscription.CheckpointStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

internal class MigrateDataConfigurationTest : MigrateDataFixtures() {
    @Test
    fun `a migration failure ends the run with its message`() {
        run("tail", "--config", config().toString(), "--once").assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains("FAILED The full import of")
    }

    @Test
    fun `an invalid or missing migration-map prints one FAILED line naming the file (#7971)`() {
        val reservedHeaderMap = """{"format":1,"aggregates":[],"headers":{"x":"wow.migrate.owner"}}"""
        val cfg = config(map = reservedHeaderMap)
        run("tail", "--config", cfg.toString(), "--once").assert().isEqualTo(MigrateData.FAILED)
        printed.assert()
            .contains("FAILED ${directory.resolve("migration-map.json")} is not valid:")
            .contains("reserved framework namespace")
            .doesNotContain("JacksonException")
        output.reset()
        val duplicateKeyMap = """{"format":1,"aggregates":[],"headers":{"app_id":"a","app_id":"b"}}"""
        val dupCfg = config(map = duplicateKeyMap)
        run("check", "--config", dupCfg.toString()).assert().isEqualTo(MigrateData.FAILED)
        printed.assert()
            .contains("FAILED ${directory.resolve("migration-map.json")} is not valid:")
            .contains("Duplicate Object property")
        output.reset()
        Files.delete(directory.resolve("migration-map.json"))
        run("check", "--config", dupCfg.toString()).assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains("FAILED Could not read ${directory.resolve("migration-map.json")}:")
    }

    @Test
    fun `duplicate JSON keys in migrate-data configuration are refused (#7971)`() {
        val path = config()
        val dup = Files.readString(path).replace("\"pageSize\": 500", "\"pageSize\": 10, \"pageSize\": 20")
        Files.writeString(path, dup)
        assertThrows<MigrationException> { MigrationConfig.read(path) }.message.assert()
            .contains("Duplicate Object property")
    }

    @Test
    fun `invalid or unreadable migrate-data configuration prints one FAILED line without raw values (#8805)`() {
        val secret = "s3cret"
        val unparsed = "http://admin:$secret@[bad/"
        val cases = listOf(
            "\"pageSize\": 500" to ("\"pageSize\": \"$unparsed\"" to "pageSize"),
            "\"type\": \"postgres\"" to ("\"type\": \"$unparsed\"" to "target"),
            "\"type\": \"postgres\"" to ("\"type\": \"mongo\", \"uri\": \"mongodb://x\", \"database\": \"d\", \"ddl\": \"$unparsed\"" to "target"),
            "\"pageSize\": 500" to ("\"pageSize\": 500, \"mystery\": \"$unparsed\"" to "mystery"),
        )
        cases.forEach { (declared, replacement) ->
            val (written, expectedField) = replacement
            val path = config()
            Files.writeString(path, Files.readString(path).replace(declared, written))
            val readFailure = assertThrows<MigrationException> { MigrationConfig.read(path) }
            readFailure.message.assert()
                .contains("$path is not valid:")
                .contains(expectedField)
                .doesNotContain(secret)
            readFailure.stackTraceToString().assert().doesNotContain(secret)

            output.reset()
            val err = ByteArrayOutputStream()
            val exit = exitCodeOf(PrintStream(err, true)) { run("check", "--config", path.toString()) }
            val combined = printed + err.toString()
            exit.assert().isEqualTo(MigrateData.FAILED)
            combined.assert()
                .contains("FAILED $path is not valid:")
                .contains(expectedField)
                .doesNotContain(secret)
                .doesNotContain("\tat ")
        }
        output.reset()
        val missing = directory.resolve("missing-config.json")
        val err = ByteArrayOutputStream()
        val exit = exitCodeOf(PrintStream(err, true)) { run("check", "--config", missing.toString()) }
        exit.assert().isEqualTo(MigrateData.FAILED)
        (printed + err.toString()).assert()
            .contains("FAILED Could not read $missing:")
            .doesNotContain("\tat ")
    }

    @Test
    fun `a page size no import runs with ends every command as the configuration is read, before it opens a store`() {
        var opened = 0
        val opening = MigrateData(PrintStream(output, true), { _, _ -> connections.also { opened++ } })
        listOf(0, 100_001, 214_748_365).forEach { pageSize ->
            val path = config(pageSize = pageSize)
            val refusal = "$path is not valid: pageSize is from 1 to 100000, whose streams an Int still counts, not $pageSize."
            assertThrows<MigrationException> { MigrationConfig.read(path) }.also {
                it.message.assert().isEqualTo(refusal)
                it.cause.assert().isInstanceOf(IllegalArgumentException::class.java)
            }
            listOf("check", "import", "tail", "compare", "snapshot", "export").forEach { command ->
                output.reset()
                opening.run(listOf(command, "--config", path.toString())).assert().describedAs(command)
                    .isEqualTo(MigrateData.FAILED)
                printed.lines().filter { it.isNotEmpty() }.assert().describedAs(command)
                    .containsExactly("FAILED $refusal")
            }
        }
        opened.assert().isEqualTo(0)
        MigrationConfig.read(config(pageSize = ImportOptions.MAX_PAGE_SIZE)).pageSize.assert().isEqualTo(100_000)
    }

    @Test
    fun `more ranges read at once than an Int counts the samples of are refused as the configuration is read`() {
        val path = config()
        val text = Files.readString(path)
        fun reading(ranges: Int): MigrationConfig {
            Files.writeString(
                path,
                text.replace("\"pageSize\": 500", "\"pageSize\": 500, \"readParallelism\": $ranges")
            )
            return MigrationConfig.read(path)
        }
        reading(ImportOptions.MAX_READ_PARALLELISM).readParallelism.assert().isEqualTo(21_474_836)
        listOf(ImportOptions.MAX_READ_PARALLELISM + 1, Int.MAX_VALUE).forEach { ranges ->
            assertThrows<MigrationException> { reading(ranges) }.message.assert()
                .isEqualTo("$path is not valid: readParallelism is from 1 to 21474836, not $ranges.")
        }
    }

    @Test
    fun `a non-positive poll interval is refused on construction and as the configuration is read`() {
        val valid = MigrationConfig(
            map = "map.json",
            source = SourceConfig("mongodb://localhost:27017", "example_db"),
            target = TargetConfig(TargetConfig.POSTGRES, jdbcUrl = "jdbc:postgresql://localhost:5432/wow"),
        )
        valid.pollIntervalMillis.assert().isEqualTo(1_000L)
        valid.copy(pollIntervalMillis = 1L).pollIntervalMillis.assert().isEqualTo(1L)

        val path = config()
        val text = Files.readString(path)
        MigrationConfig.read(path).pollIntervalMillis.assert().isEqualTo(1L)
        Files.writeString(path, text.replace("\"pollIntervalMillis\": 1,", ""))
        MigrationConfig.read(path).pollIntervalMillis.assert().isEqualTo(1_000L)

        var opened = 0
        val opening = MigrateData(PrintStream(output, true), { _, _ -> connections.also { opened++ } })
        listOf(0L, -1L, Long.MIN_VALUE).forEach { interval ->
            assertThrows<IllegalArgumentException> { valid.copy(pollIntervalMillis = interval) }.message.assert()
                .isEqualTo("pollIntervalMillis is positive, not $interval.")

            Files.writeString(path, text.replace("\"pollIntervalMillis\": 1,", "\"pollIntervalMillis\": $interval,"))
            val refusal = "$path is not valid: pollIntervalMillis is positive, not $interval."
            assertThrows<MigrationException> { MigrationConfig.read(path) }.message.assert().isEqualTo(refusal)

            COMMANDS.keys.forEach { command ->
                val case = "$command pollIntervalMillis=$interval"
                output.reset()
                val err = ByteArrayOutputStream()
                val exit = exitCodeOf(PrintStream(err, true)) {
                    opening.run(listOf(command, "--config", path.toString()))
                }
                exit.assert().describedAs(case).isEqualTo(MigrateData.FAILED)
                printed.lines().filter { it.isNotEmpty() }.assert().describedAs(case).containsExactly("FAILED $refusal")
                err.toString().assert().describedAs(case).isEmpty()
            }
        }
        opened.assert().isEqualTo(0)
    }

    @Test
    fun `a string under the poll interval, or one another refusal quotes, is never in the reason (#8805)`() {
        val secret = "s3cret"
        val unparsed = "http://admin:$secret@[bad/"
        listOf(
            Triple("\"pollIntervalMillis\": 1", "\"pollIntervalMillis\": \"$unparsed\"", "pollIntervalMillis"),
            // The configuration refuses it as it does the poll interval, with a message that quotes the string.
            Triple(
                "\"migrate-data.checkpoint.json\"",
                "\"target:$unparsed\"",
                "ValueInstantiationException: unreadable; caused by java.lang.IllegalArgumentException",
            ),
        ).forEach { (declared, written, named) ->
            val path = config()
            Files.writeString(path, Files.readString(path).replace(declared, written))
            val failure = assertThrows<MigrationException> { MigrationConfig.read(path) }
            failure.message.assert()
                .startsWith("$path is not valid: ")
                .contains(named)
                .doesNotContain(secret)
            failure.stackTraceToString().assert().doesNotContain(secret)
        }
    }

    @Test
    fun `usage errors print the usage`() {
        run("--help").assert().isEqualTo(MigrateData.OK)
        printed.assert().startsWith("Usage: migrate-data <command> --config <file>").contains("--help    prints this")
        run().assert().isEqualTo(MigrateData.USAGE_ERROR)
        run("migrate", "--config", "x").assert().isEqualTo(MigrateData.USAGE_ERROR)
        run("check").assert().isEqualTo(MigrateData.USAGE_ERROR)
        run("check", "--config", "x", "--once").assert().isEqualTo(MigrateData.USAGE_ERROR)
        printed.assert().contains("Unknown options [--once]").contains("Usage: migrate-data")
        run("compare", "--config", "x", "--sample", "0").assert().isEqualTo(MigrateData.USAGE_ERROR)
        run("compare", "--config", "x", "--sample", "all").assert().isEqualTo(MigrateData.USAGE_ERROR)
        printed.assert().contains("--sample takes a percentage from 1 to 100.")
        run("import", "--config", "x", "--dry-run", "--snapshots").assert().isEqualTo(MigrateData.USAGE_ERROR)
        printed.assert().contains("A dry run writes no snapshots")
        // #10688: a word that is no option and no option's value is refused by every command, not dropped: the real run
        // started on a mistyped --dry-run. The configuration is a valid one, so a dropped word would show as a run.
        val config = config().toString()
        COMMANDS.forEach { (command, options) ->
            MISTYPED.forEach { word ->
                // Before the first option, after the configuration's file, and after the last option or its value.
                val given = listOf("--config", config)
                listOf(listOf(word) + given + options, given + word + options, given + options + word).forEach {
                    refused("Unknown options [$word].", command, *it.toTypedArray())
                }
            }
            // An option's name and value in one word is no option either.
            refused("Unknown options [--config=$config].", command, "--config=$config")
        }
        refused("Unknown options [--sample=10].", "compare", "--config", config, "--sample=10")
        refused("Unknown options [-dry-run, now].", "export", "--config", config, "-dry-run", "--restart", "now")
        // An unset variable, quoted: an empty word is named, not dropped.
        refused("Unknown options [\"\"].", "import", "--config", config, "")
    }

    @Test
    fun `an option without its value, or given two, is a usage error (#10688)`() {
        val config = config().toString()
        val out = "--out takes the file to write the draft to."
        refused("--config takes the configuration file.", "import", "--config")
        refused("--config takes the configuration file.", "import", "--config", "--dry-run")
        refused("--config takes the configuration file.", "export", "--config", "")
        refused("--config <file> is missing.", "import", "--dry-run")
        // A mistyped option is no option's value: the draft would be written to a file of that name.
        listOf(listOf("--out"), listOf("--out", "--force"), listOf("--out", "-dry-run"), listOf("--out", "")).forEach {
            refused(out, "draft-map", "--config", config, *it.toTypedArray())
        }
        listOf(listOf("--sample"), listOf("--sample", "--restart"), listOf("--sample", "-5")).forEach {
            refused("--sample takes a percentage from 1 to 100.", "compare", "--config", config, *it.toTypedArray())
        }
        refused("--config is given twice.", "import", "--config", config, "--config", "other.json")
        refused("--sample is given twice.", "compare", "--config", config, "--sample", "10", "--sample", "20")
        refused("--out is given twice.", "draft-map", "--config", config, "--out", "a.json", "--out", "b.json")
        Files.list(directory).use { files -> files.map { it.fileName.toString() }.toList() }.assert()
            .containsExactlyInAnyOrder("migration-map.json", "manifest.json", "migrate-data.json")
    }

    /** That [args] end as a usage error naming [problem], before the run opened anything or read its configuration. */
    private fun refused(problem: String, vararg args: String) {
        output.reset()
        closed = false
        run(*args).assert().describedAs("${args.toList()}: $printed").isEqualTo(MigrateData.USAGE_ERROR)
        printed.assert().describedAs("${args.toList()}").startsWith("$problem\nUsage: migrate-data")
        closed.assert().describedAs("${args.toList()} opened the stores").isFalse()
    }

    @Test
    fun `every connection string written env NAME should be read from the environment, the JDBC URL and user too`() {
        val environment = mapOf(
            "SOURCE_URI" to "mongodb://source:27017",
            "SOURCE_DB" to "example_db",
            "PG_URL" to "jdbc:postgresql://db:5432/wow",
            "PG_USER" to "wow",
            "PG_PASSWORD" to "secret",
            "LEDGER_DB" to "compensation_db",
            "LEDGER_URI" to "mongodb://ledger:27017",
        )
        val written = MigrationConfig(
            map = "map.json",
            manifests = emptyList(),
            source = SourceConfig("env:SOURCE_URI", "env:SOURCE_DB"),
            target = TargetConfig(
                TargetConfig.POSTGRES,
                jdbcUrl = "env:PG_URL",
                username = "env:PG_USER",
                password = "env:PG_PASSWORD",
            ),
            compensation = CompensationConfig("env:LEDGER_DB", "order-service", "env:LEDGER_URI"),
        )
        val resolved = written.resolved { environment[it] }
        resolved.source.assert().isEqualTo(SourceConfig("mongodb://source:27017", "example_db"))
        resolved.target.jdbcUrl.assert().isEqualTo("jdbc:postgresql://db:5432/wow")
        resolved.target.username.assert().isEqualTo("wow")
        resolved.target.password.assert().isEqualTo("secret")
        resolved.compensation.assert().isEqualTo(
            CompensationConfig("compensation_db", "order-service", "mongodb://ledger:27017")
        )
        // A string not written so stays as written, and an unset variable is named.
        written.copy(target = TargetConfig(TargetConfig.POSTGRES, jdbcUrl = "jdbc:postgresql://x/wow")).resolved {
            environment[it]
        }
            .target.jdbcUrl.assert().isEqualTo("jdbc:postgresql://x/wow")
        assertThrows<MigrationException> { written.resolved { null } }.message.assert().contains("SOURCE_URI")
    }

    @Test
    fun `the configuration resolves its paths and environment values`() {
        val config = MigrationConfig.read(config())
        config.map.assert().isEqualTo(directory.resolve("migration-map.json").toString())
        config.checkpoint.assert().isEqualTo(directory.resolve("migrate-data.checkpoint.json").toString())
        config.partitionsOf("example").assert().isEqualTo(4)
        assertThrows<MigrationException> { config.partitionsOf("other") }
        config.options(dryRun = true, restart = true).also {
            it.dryRun.assert().isTrue()
            it.restart.assert().isTrue()
            it.pageSize.assert().isEqualTo(500)
            it.readParallelism.assert().isEqualTo(ImportOptions.DEFAULT_READ_PARALLELISM)
        }
        config.copy(readParallelism = 4).options().readParallelism.assert().isEqualTo(4)
        MigrationConfig.resolve(null).assert().isNull()
        MigrationConfig.resolve("plain").assert().isEqualTo("plain")
        MigrationConfig.resolve(
            "env:PASSWORD"
        ) { if (it == "PASSWORD") "secret" else null }.assert().isEqualTo("secret")
        assertThrows<MigrationException> { MigrationConfig.resolve("env:MISSING") { null } }
        config.final.assert().isEqualTo(FinalPassConfig(lookbackMillis = 60_000, maxTailAgeMillis = 600_000))
        assertThrows<IllegalArgumentException> { FinalPassConfig(lookbackMillis = -1) }
        assertThrows<IllegalArgumentException> { FinalPassConfig(maxTailAgeMillis = 0) }
    }

    @Test
    fun `the class path of the models resolves against the configuration`() {
        val path = config()
        Files.writeString(path, Files.readString(path).replace("\"pollIntervalMillis\": 1", "\"classpath\": [\"lib\"]"))
        MigrationConfig.read(path).classpath.assert().containsExactly(directory.resolve("lib").toString())
    }

    @Test
    fun `backfill-tags is gone, the service stamps the access attributes itself`() {
        run("backfill-tags", "--config", config().toString()).assert().isEqualTo(MigrateData.USAGE_ERROR)
    }

    @Test
    fun `a target is PostgreSQL or MongoDB, with what it needs`() {
        TargetConfig("mongo", uri = "mongodb://localhost", database = "wow").type.assert().isEqualTo("mongo")
        assertThrows<IllegalArgumentException> { TargetConfig("redis") }
        assertThrows<IllegalArgumentException> { TargetConfig("postgres") }
        assertThrows<IllegalArgumentException> { TargetConfig("mongo", uri = "mongodb://localhost") }
        assertThrows<IllegalArgumentException> { TargetConfig("mongo", database = "wow") }
        TargetConfig("postgres", jdbcUrl = "jdbc:postgresql://localhost/wow").poolSize.assert()
            .isEqualTo(TargetConfig.DEFAULT_POOL_SIZE)
        assertThrows<IllegalArgumentException> { TargetConfig("postgres", jdbcUrl = "jdbc:x", poolSize = 0) }
    }

    @Test
    fun `a MongoDB target manages its collections as the nodes do, by auto unless it says otherwise`(): Unit = runBlocking {
        val mongo = TargetConfig("mongo", uri = "mongodb://localhost", database = "wow")
        mongo.ddl().assert().isEqualTo(Ddl.AUTO)
        mongo.sharding().assert().isEqualTo(MongoSharding.AUTO)
        mongo.copy(ddl = "validate", sharding = "none").also {
            it.ddl().assert().isEqualTo(Ddl.VALIDATE)
            it.sharding().assert().isEqualTo(MongoSharding.NONE)
        }
        mongo.copy(ddl = "none").ddl().assert().isEqualTo(Ddl.NONE)
        assertThrows<IllegalArgumentException> { mongo.copy(ddl = "VALIDATE") }.message.assert()
            .isEqualTo("A target's ddl is one of auto, validate, none, not VALIDATE.")
        assertThrows<IllegalArgumentException> { mongo.copy(sharding = "manual") }.message.assert()
            .isEqualTo("A target's sharding is one of auto, none, not manual.")
        // The nodes' choices of their MongoDB configuration: a PostgreSQL target refuses them.
        assertThrows<IllegalArgumentException> {
            TargetConfig("postgres", jdbcUrl = "jdbc:postgresql://localhost/wow", sharding = "none")
        }.message.assert().isEqualTo("ddl and sharding are choices of a mongo target, not of a postgres one.")
        assertThrows<IllegalArgumentException> {
            TargetConfig("postgres", jdbcUrl = "jdbc:postgresql://localhost/wow", ddl = "none")
        }
    }

    @Test
    fun `without a compensation database there is no failure ledger to write`(): Unit = runBlocking {
        ConfiguredConnections(MigrationConfig.read(config())).use { configured ->
            configured.compensation.assert().isNull()
            assertThrows<MigrationException> { configured.failureLedger() }
        }
        assertThrows<IllegalArgumentException> { CompensationConfig(" ", "s") }
        assertThrows<IllegalArgumentException> { CompensationConfig("compensation_db", " ") }
        val bare = object : MigrationConnections {
            override val source: NineXEventSource get() = nineX

            override val snapshots: NineXSnapshotSource get() = nineXSnapshots

            override suspend fun logOf(context: String): EventLog = log

            override suspend fun snapshotStoreOf(context: String): SnapshotStore = store

            override val reservations: NineXReservationSource get() = prepared

            override suspend fun reservationStore(): ReservationStore = reservationStore

            override suspend fun reservationBatchOps(): ReservationBatchOps =
                OneByOneReservationBatchOps(reservationStore())

            override suspend fun checkpointStore(): CheckpointStore = checkpointStore

            override fun close() = Unit
        }
        bare.compensation.assert().isNull()
        assertThrows<MigrationException> { bare.failureLedger() }
        assertThrows<MigrationException> { bare.nineXTarget }
    }

    @Test
    fun `several Manifests read as one`() {
        val path = directory.resolve("manifest.json")
        Files.writeString(path, NineXExample.MANIFEST_TEXT)
        readManifests(listOf(path.toString(), path.toString())).contexts.size.assert().isEqualTo(2)
    }

    @Test
    fun `without manifests, the Manifests should be the class path's fragments, which must hold every mapped context`() {
        val lib = Files.createDirectories(directory.resolve("lib/META-INF/wow/manifest")).also {
            Files.writeString(it.resolve("ninex-example.json"), NineXExample.MANIFEST_TEXT)
        }.parent.parent.parent
        val config = config(manifests = "\"classpath\": [\"lib\"],").toString()
        MigrationConfig.read(Path.of(config)).manifests.assert().isEmpty()
        run("check", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert().contains("Mapping check passed.")
        classpathManifests(listOf(lib.toString()), javaClass.classLoader).contexts.map { it.name }
            .assert().containsExactly(NineXExample.CONTEXT)

        // draft-map reads them the same way, with no map to hold them to.
        run("draft-map", "--config", config, "--dry-run").assert().describedAs(printed).isEqualTo(MigrateData.OK)

        Files.createDirectories(directory.resolve("empty"))
        val bare = config(manifests = "\"classpath\": [\"empty\"],").toString()
        run("check", "--config", bare).assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains(
            "FAILED The configuration names no manifests, and the Manifest fragments of the modules on the classpath " +
                "[${directory.resolve("empty")}] hold no context [example], which the map imports into: add the lib of " +
                "the service that hosts each to \"classpath\", or name its Manifest in \"manifests\".",
        )
    }

    @Test
    fun `a class path fragment that names a schema it does not hold should fail, naming the entry, as a node does`() {
        // A service lib whose module an earlier version of the Wow Gradle plugin completed, say: a schema is missing.
        val manifest = NineXExample.manifest
        val dropped = manifest.defs.keys.first { Manifest.schemaRef(it) in manifest.schemaRefs }
        val lib = Files.createDirectories(directory.resolve("lib/META-INF/wow/manifest")).also {
            val fragment = ManifestTree.write(manifest.copyWith(defs = manifest.defs - dropped))
            Files.writeString(it.resolve("ninex-example.json"), WowJson.mapper.writeValueAsString(fragment))
        }.parent.parent.parent
        val failure = assertThrows<MigrationException> {
            classpathManifests(listOf(lib.toString()), javaClass.classLoader)
        }
        failure.message.assert().startsWith(
            "The Manifest fragments of the modules in $lib do not assemble: The Manifest fragments could not be " +
                "read:\n- fragment META-INF/wow/manifest/ninex-example.json refers to schemas it does not hold: " +
                "${Manifest.schemaRef(dropped)}; ",
        )
        // The assembly's own failure is kept, so a read side's defect it carries keeps its cause and stack.
        failure.cause.assert().isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `without manifests or a classpath, the Manifests should be the tool's own modules', each fragment read`() {
        // The tool's own class path holds the 9.x example's module, whose fragment no resource holds here.
        val config = config(manifests = "").toString()
        run("check", "--config", config).assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains(
            "FAILED The Manifest fragments of the modules in the tool's class path do not assemble: The Manifest " +
                "fragments could not be read:\n- fragment META-INF/wow/manifest/ninex-example.json is not on the " +
                "class path",
        )
    }

    private companion object {
        /** Every command, with options it takes, those with a value among them. */
        val COMMANDS = mapOf(
            "draft-map" to listOf("--force", "--out", "draft.json"),
            "check" to listOf("--decode"),
            "import" to listOf("--restart", "--snapshots", "--overwrite-compensation"),
            "tail" to listOf("--once"),
            "compare" to listOf("--restart", "--sample", "10"),
            "snapshot" to listOf("--restart"),
            "export" to listOf("--restart"),
        )

        /** An option with one dash, none, and the dash a text editor makes of two; and a word that is none. */
        val MISTYPED = listOf("-dry-run", "dry-run", "–dry-run", "-restart", "stray")
    }
}
