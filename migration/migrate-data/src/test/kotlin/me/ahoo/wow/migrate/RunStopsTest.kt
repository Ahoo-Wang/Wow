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
import me.ahoo.wow.migrate.example.NineXCompensationExample
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.nio.file.Files
import java.nio.file.Path

/**
 * What a pass's checkpoint and its progress promise: each pass, stopped by its stop signal, stops where it has settled
 * a page and recorded its checkpoint, says truthfully where it stood and where the next run resumes (`STOPPED`), and
 * ends with the stopped tail's exit code; the next run resumes there and completes. What it counts, it counts truly.
 */
internal class RunStopsTest : MigrateDataFixtures() {
    private val order = NineXAggregate("example-service", "order")
    private val checkpointFile: Path get() = directory.resolve("migrate-data.checkpoint.json")

    /** The ids of 9.x snapshots read one by one, as a comparison again reads them. */
    private val readOneByOne = mutableListOf<String>()

    /**
     * A row: [prepare] readies the stores and gives the configuration; [args] is the command the stop signal stops in
     * [stopIn]'s pass; the run prints [stopped] and records [atStop]; the next run, without the signal, ends with
     * [resumed] and prints [done].
     */
    class Case(
        val name: String,
        val prepare: suspend (RunStopsTest) -> String,
        val args: List<String>,
        val stopIn: StopIn?,
        val stopped: String,
        val atStop: suspend (RunStopsTest) -> Unit = {},
        val resumed: Int = MigrateData.OK,
        val done: String,
        val resumedFrom: suspend (RunStopsTest) -> Unit = {},
    ) {
        override fun toString(): String = name
    }

    /** A pass's code, by its class (and its lambdas) and, when given, its method: where its stop is asked. */
    class StopIn(private val type: String, private val method: String? = null) {
        /** Running until the stop is asked inside the pass. */
        fun running(): () -> Boolean = {
            Thread.currentThread().stackTrace.none { frame ->
                val name = "me.ahoo.wow.migrate.$type"
                val inType = frame.className == name || frame.className.startsWith("$name$")
                val inMethod = method == null ||
                    frame.methodName == method ||
                    frame.methodName.startsWith("$method$") ||
                    frame.className.startsWith("$name\$$method$")
                inType && inMethod
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `a pass stops at a settled page, says where the next run resumes, and the next run resumes there`(
        case: Case,
    ): Unit = runBlocking {
        val config = case.prepare(this@RunStopsTest)
        output.reset()
        val stop = case.stopIn
        if (stop != null) {
            run(*case.args.toTypedArray(), "--config", config, running = stop.running())
                .assert().describedAs(printed).isEqualTo(MigrateData.OK)
            printed.assert().contains("STOPPED ${case.stopped}").doesNotContain(case.done)
            case.atStop(this@RunStopsTest)
            output.reset()
            readOneByOne.clear()
        }
        run(*case.args.toTypedArray(), "--config", config).assert().describedAs(printed).isEqualTo(case.resumed)
        printed.assert().contains(case.done).doesNotContain("STOPPED")
        case.resumedFrom(this@RunStopsTest)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("messages")
    fun `a stop says where the next run resumes, as the options and what was recorded have it`(
        row: String,
        message: String,
        says: String,
    ) {
        message.assert().describedAs(row).contains(says)
    }

    private suspend fun checkpoints(): ImportCheckpoints = FileCheckpointRepository(checkpointFile).load()

    private fun imported(pageSize: Int = 1, map: String = NineXExample.MAP_TEXT): String =
        config(map, pageSize = pageSize).toString().also {
            run("import", "--config", it).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        }

    /** The map with the PrepareKey `order_no`, and its two keys, both owned by the order. */
    private fun withKeys(): String {
        val id = NineXExample.stream("order-stream-v1.json").aggregateId.id
        listOf("NO-1", "NO-2").forEach { key ->
            prepared.add(NineXPreparedKey("order_no", key, WowJson.mapper.readTree("""{"orderId":"$id"}"""), null))
        }
        return NineXExample.MAP_TEXT.replace(
            "\"to\": \"example.order\",",
            "\"to\": \"example.order\", \"reservations\": [ { \"from\": \"order_no\", \"namespace\": \"order.no\", " +
                "\"ownerId\": \"orderId\" } ],",
        )
    }

    /** The compensation example's configuration, a page of one. */
    private fun compensation(): String {
        nineXCompensation = InMemoryNineXCompensationSource(NineXCompensationExample.executions())
        Files.writeString(directory.resolve("migration-map.json"), NineXCompensationExample.mapText())
        Files.writeString(directory.resolve("manifest.json"), NineXCompensationExample.MANIFEST_TEXT)
        return directory.resolve("migrate-data.json").also {
            Files.writeString(
                it,
                """
                {
                  "map": "migration-map.json",
                  "manifests": ["manifest.json"],
                  "checkpoint": "migrate-data.checkpoint.json",
                  "source": { "uri": "mongodb://localhost:27017", "database": "example_db" },
                  "target": { "type": "postgres", "jdbcUrl": "jdbc:postgresql://localhost:5432/wow" },
                  "partitions": { "example": 4 },
                  "compensation": { "database": "compensation_db", "service": "example-service" },
                  "pageSize": 1
                }
                """.trimIndent(),
            )
        }.toString()
    }

    /** The order's instance [id] as 9.x committed its first [versions] streams, at [at] each, after the import. */
    private fun committed(id: String, versions: Int, vararg at: Long) {
        NineXExample.ORDER_STREAMS.take(versions).map(NineXExample::stream).forEachIndexed { index, stream ->
            source.add(
                stream.copy(
                    id = "${stream.id}-$id",
                    aggregateId = stream.aggregateId.copy(id = id),
                    createTime = at[index],
                ),
            )
        }
    }

    /**
     * Imported, the tail recorded as having read up to now, and an instance 9.x committed two streams of since, which
     * the log does not hold: a page of one puts each on a page of its own.
     */
    private suspend fun missingOnTwoPages(): String {
        val config = imported()
        val now = System.currentTimeMillis()
        val tailed = checkpoints().of(order)!!.copy(tailedTo = now, tailedAt = now)
        FileCheckpointRepository(checkpointFile).update { it.with(order, tailed) }
        committed("0VZmissing0001", 2, now - 240_000, now - 210_000)
        return config
    }

    /** A comparison completed, then two instances 9.x committed since, imported too: a comparison again of two pages. */
    private fun comparedThenChanged(): String {
        val config = imported()
        run("compare", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        val now = System.currentTimeMillis()
        committed("0VZchanged0001", 1, now)
        committed("0VZchanged0002", 1, now)
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        val snapshots = nineXSnapshots
        nineXSnapshots = object : NineXSnapshotSource by snapshots {
            override fun snapshot(aggregate: NineXAggregate, aggregateId: String): NineXSnapshot? {
                readOneByOne += aggregateId
                return snapshots.snapshot(aggregate, aggregateId)
            }
        }
        return config
    }

    /** Imported, and one instance 9.x committed since. */
    private fun importedThenCommitted(): String = imported().also {
        committed("0VZlater0001", 1, System.currentTimeMillis())
    }

    /** Imported, and one stream V10 wrote since, for the export to write back. */
    private fun importedThenWritten(): String = imported().also {
        val last = StreamConverter(NineXExample.plan).convert(NineXExample.stream("order-stream-v4.json"))
        runBlocking {
            log.append(
                last.copyWith(
                    version = 5,
                    commandId = "v10-receive",
                    requestId = "v10-receive",
                    events = listOf(EventRecord("example.order.OrderReceived", 1, "{}")),
                ),
            )
        }
    }

    companion object {
        @JvmStatic
        fun cases(): List<Case> = ROWS

        private val ORDER = NineXAggregate("example-service", "order")
        private val ID = NineXAggregateId("0VY3GwaK4OmV00E", "tenant")

        @JvmStatic
        fun messages(): List<Arguments> = listOf(
            Arguments.of("a run without --restart", resumes("export", false), "where the next export resumes"),
            Arguments.of(
                "a run given --restart",
                resumes("snapshot run", true),
                "unless it is given --restart again, which starts again from the first",
            ),
            Arguments.of(
                "a dry run of the import",
                importResumes(dryRun = true, again = false),
                "a dry run records nothing",
            ),
            Arguments.of("an import", importResumes(dryRun = false, again = false), "where the next import resumes"),
            Arguments.of(
                "an import --restart or --final",
                importResumes(dryRun = false, again = true),
                "run the same import again",
            ),
            Arguments.of(
                "a comparison again that recorded its page",
                againStopped(ORDER, "b", "b"),
                "compared again up to b, where the next compare resumes",
            ),
            Arguments.of(
                "a comparison again past its recording limit, after a page it recorded",
                againStopped(ORDER, "c", "a"),
                "past ${StateComparison.MAX_RECORDED} instances differing or failing, or with $NUL_UNRECORDED, it records no page, so the " +
                    "next compare resumes after a",
            ),
            Arguments.of(
                "a comparison again past its recording limit from its first page",
                againStopped(ORDER, "c", null),
                "so the next compare resumes from the first",
            ),
            Arguments.of(
                "a catch-up that wrote every instance",
                caughtUpNext(SnapshotProgress(ORDER, 1, 0, true, caughtUp = true)),
                "the next snapshot run goes on from there",
            ),
            Arguments.of(
                "a catch-up that could not write an instance",
                caughtUpNext(SnapshotProgress(ORDER, 1, 0, true, 1, true, listOf(ID))),
                "writes the 1 instances it could not write first",
            ),
            Arguments.of(
                "a catch-up that could not write too many to record",
                caughtUpNext(SnapshotProgress(ORDER, 1, 0, true, SnapshotWriter.MAX_FAILED + 1L, true, null)),
                "so the next snapshot run walks every instance again",
            ),
        )

        private val ROWS: List<Case> = listOf(
            Case(
                name = "import: the streams, at a range's settled page",
                prepare = { it.config(pageSize = 1).toString() },
                args = listOf("import"),
                stopIn = StopIn("EventStreamImporter"),
                stopped = "example-service.order's streams imported up to",
                atStop = { test ->
                    val saved = test.checkpoints().of(test.order)!!
                    saved.completed.assert().isFalse()
                    saved.ranges!!.mapNotNull { it.after }.assert().isNotEmpty()
                },
                done = "Import done.",
                // Resumed after the order, so it reads none of the order's streams again.
                resumedFrom = { test -> test.printed.assert().doesNotContain("were already in the log") },
            ),
            Case(
                name = "import --restart: the stop says to run it again as it was, which walks from the first",
                prepare = { it.imported() },
                args = listOf("import", "--restart"),
                stopIn = StopIn("EventStreamImporter"),
                stopped = "example-service.order's streams imported up to",
                atStop = { test ->
                    test.printed.assert().contains(
                        "this pass walks again from the first, so run the same import again (with --restart or " +
                            "--final): a plain import would resume this pass alone",
                    )
                },
                done = "Import done.",
            ),
            Case(
                name = "import: what 9.x committed since an earlier one (#10402)",
                prepare = { it.importedThenCommitted() },
                args = listOf("import"),
                stopIn = StopIn("EventStreamImporter", "catchUp"),
                stopped = "the import of what 9.x committed to example-service.order since",
                done = "example-service.order done: 1 instances, 1 streams imported",
            ),
            Case(
                name = "import: a PrepareKey's keys",
                prepare = { it.config(it.withKeys(), pageSize = 1).toString() },
                args = listOf("import"),
                stopIn = StopIn("ReservationImporter"),
                stopped = "the PrepareKey order_no imported up to the key NO-1, where the next import resumes",
                atStop = { test ->
                    test.checkpoints().reservationsOf("order_no")!!.let {
                        it.after.assert().isEqualTo("NO-1")
                        it.completed.assert().isFalse()
                    }
                },
                done = "PrepareKey order_no reservations done: 2 keys, 2 imported",
            ),
            Case(
                name = "import --restart: converging a PrepareKey's imported keys (#7986)",
                prepare = { it.imported(map = it.withKeys()) },
                args = listOf("import", "--restart"),
                stopIn = StopIn("ReservationImporter", "converge"),
                stopped = "converging PrepareKey order_no before key",
                done = "PrepareKey order_no reservations done: 2 keys, 0 imported, 2 already there",
            ),
            Case(
                name = "import: the 9.x compensation",
                prepare = { it.compensation() },
                args = listOf("import"),
                stopIn = StopIn("CompensationImporter"),
                stopped = "the 9.x compensation imported up to the execution",
                atStop = { test ->
                    test.checkpoints().compensation!!.let {
                        it.after.assert().isNotNull()
                        it.completed.assert().isFalse()
                    }
                },
                done = "9.x compensation done: 5 unresolved executions, 3 imported, 0 already parked, 2 not imported",
            ),
            Case(
                name = "import --restart: converging imported 9.x compensation entries (#7986)",
                prepare = { test ->
                    test.compensation().also {
                        test.run("import", "--config", it).assert().isEqualTo(MigrateData.OK)
                    }
                },
                args = listOf("import", "--restart"),
                stopIn = StopIn("CompensationImporter", "converge"),
                stopped = "converging 9.x compensation,",
                done = "9.x compensation done: 5 unresolved executions, 0 imported, 3 already parked, 2 not imported",
            ),
            Case(
                name = "compare: the states",
                prepare = { it.imported() },
                args = listOf("compare"),
                stopIn = StopIn("StateComparison", "compare"),
                stopped = "example-service.order compared up to",
                atStop = { test ->
                    test.checkpoints().comparisonOf(test.order)!!.let {
                        it.after.assert().isNotNull()
                        it.completed.assert().isFalse()
                    }
                },
                done = "Comparison done: every state compared equals its 9.x snapshot",
            ),
            Case(
                name = "compare again: by pages, resumed half-way (#7888)",
                prepare = { it.comparedThenChanged() },
                args = listOf("compare"),
                stopIn = StopIn("StateComparison", "again"),
                stopped = "example-service.order compared again up to 0VZchanged0001, where the next compare resumes",
                done = "example-service.order compared again: 2 instances changed",
                // The first page's instance is not read again.
                resumedFrom = { test -> test.readOneByOne.assert().containsExactly("0VZchanged0002") },
            ),
            Case(
                name = "compare: an instance missing on two pages is one instance missing (#7882)",
                prepare = { it.missingOnTwoPages() },
                args = listOf("compare"),
                stopIn = null,
                stopped = "",
                resumed = MigrateData.DIFFERS,
                done = "of 1 instances; 1 of them are missing from the log",
            ),
            Case(
                name = "compare: the imported streams' check",
                prepare = { it.missingOnTwoPages() },
                args = listOf("compare"),
                stopIn = StopIn("ImportCoverage"),
                stopped = "the check of example-service.order's imported streams at",
                resumed = MigrateData.DIFFERS,
                done = "1 of them are missing from the log",
            ),
            Case(
                name = "compare: a PrepareKey's keys",
                prepare = { it.imported(map = it.withKeys()) },
                args = listOf("compare"),
                stopIn = StopIn("ReservationComparison"),
                stopped = "the PrepareKey order_no compared up to the key NO-1: its comparison records no position, " +
                    "so the next compare compares it again from the first key",
                done = "PrepareKey order_no compared: 2 confirmed keys, 0 differ",
            ),
            Case(
                name = "compare: a PrepareKey's imported keys stale check (#7986)",
                prepare = { test ->
                    test.imported(map = test.withKeys()).also {
                        test.prepared.remove("order_no", "NO-1")
                        test.prepared.remove("order_no", "NO-2")
                    }
                },
                args = listOf("compare"),
                stopIn = StopIn("ReservationComparison"),
                stopped = "comparing imported keys of PrepareKey order_no before key",
                resumed = MigrateData.DIFFERS,
                done = "2 imported keys no longer confirmed to their owner in 9.x",
            ),
            Case(
                name = "compare: the 9.x compensation",
                prepare = { test ->
                    test.compensation().also {
                        test.run("import", "--config", it).assert().isEqualTo(MigrateData.OK)
                    }
                },
                args = listOf("compare"),
                stopIn = StopIn("CompensationComparison"),
                stopped = "the 9.x compensation compared up to the execution",
                done = "9.x compensation compared: 3 unresolved executions, 0 differ, 2 not imported",
            ),
            Case(
                name = "compare: imported 9.x compensation entries stale check (#7986)",
                prepare = { test ->
                    test.compensation().also {
                        test.run("import", "--config", it).assert().isEqualTo(MigrateData.OK)
                        test.nineXCompensation = InMemoryNineXCompensationSource(emptyList())
                    }
                },
                args = listOf("compare"),
                stopIn = StopIn("CompensationComparison"),
                stopped = "comparing imported 9.x compensation entries:",
                resumed = MigrateData.DIFFERS,
                done = "3 imported entries no longer unresolved in 9.x",
            ),
            Case(
                name = "snapshot: the walk",
                prepare = { it.imported() },
                args = listOf("snapshot"),
                stopIn = StopIn("SnapshotWriter"),
                stopped = "example-service.order's snapshots written up to",
                atStop = { test ->
                    test.checkpoints().snapshotsOf(test.order)!!.let {
                        it.after.assert().isNotNull()
                        it.completed.assert().isFalse()
                    }
                },
                done = "Snapshots done.",
            ),
            Case(
                name = "snapshot: a catch-up, recorded at its end",
                prepare = { test ->
                    test.imported().also {
                        test.run("snapshot", "--config", it).assert().isEqualTo(MigrateData.OK)
                    }
                },
                args = listOf("snapshot"),
                stopIn = StopIn("SnapshotWriter"),
                stopped = "example-service.order's snapshots caught up and recorded: the next snapshot run goes on " +
                    "from there",
                done = "Snapshots done.",
            ),
            Case(
                name = "export --dry-run: scanning a partition's page (#7986)",
                prepare = { it.importedThenWritten() },
                args = listOf("export", "--dry-run"),
                stopIn = StopIn("EventStreamExporter", "scan"),
                stopped = "scanning example at sequence",
                done = "Dry run done: 1 streams would be exported; nothing was written.",
            ),
            Case(
                name = "export: the scan comparing the ids of the streams 9.x lacks",
                prepare = { it.importedThenWritten() },
                args = listOf("export"),
                stopIn = StopIn("PendingStreamKeys"),
                stopped = "comparing the ids of the streams 9.x lacks in [example]: a scan records no checkpoint, so " +
                    "the next export scans from the first again",
                atStop = { test ->
                    test.exportTarget.written.assert().isEmpty()
                    test.checkpoints().exportOf(NineXExample.CONTEXT).assert().isNull()
                },
                done = "Export done: 9.x holds every stream V10 holds",
            ),
            Case(
                name = "export: a partition's page",
                prepare = { it.importedThenWritten() },
                args = listOf("export"),
                stopIn = StopIn("EventStreamExporter", "export"),
                stopped = "example exported up to",
                atStop = { test ->
                    test.checkpoints().exportOf(NineXExample.CONTEXT)!!.partitions.assert().isNotEmpty()
                },
                done = "Export done: 9.x holds every stream V10 holds",
                resumedFrom = { test -> test.exportTarget.written.size.assert().isEqualTo(1) },
            ),
            Case(
                name = "export: verifying exported counts (#7986)",
                prepare = { it.importedThenWritten() },
                args = listOf("export"),
                stopIn = StopIn("EventStreamExporter", "verify"),
                stopped = "verifying example before example-service.order:",
                done = "Export done: 9.x holds every stream V10 holds",
            ),
        )
    }
}
