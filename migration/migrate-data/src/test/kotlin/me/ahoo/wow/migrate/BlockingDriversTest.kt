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

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.migrate.example.NineXCompensationExample
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.io.BufferedReader
import java.io.FileInputStream
import java.io.FilterWriter
import java.io.PrintStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * #7887: a blocking driver runs inside [blocking], off the run's own thread. A command runs under one `runBlocking`
 * ([MigrateData.run]), on the thread that called it, which every coroutine of the run shares: a call that blocks there
 * holds every other one. Each row records the threads its blocking calls ran on, and none is the run's, the test's own.
 */
internal class BlockingDriversTest : MigrateDataFixtures() {
    /** The threads the row's blocking calls ran on. */
    private val blockedOn = CopyOnWriteArrayList<Thread>()

    private fun record() {
        blockedOn += Thread.currentThread()
    }

    @AfterEach
    fun unmock() {
        unmockkAll()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a blocking driver runs off the run's own thread`(case: String, row: suspend BlockingDriversTest.() -> Unit) {
        val run = Thread.currentThread()
        runBlocking { row() }
        blockedOn.assert().describedAs(case).isNotEmpty()
        blockedOn.assert().describedAs(case).doesNotContain(run)
    }

    /** A file checkpoint whose fsyncs are recorded. */
    private fun fileCheckpoints(): FileCheckpointRepository = FileCheckpointRepository(
        directory.resolve("checkpoint.json"),
        DurableFiles { _, channel ->
            record()
            channel.force(true)
        },
    )

    /**
     * Loads the file checkpoint from a named pipe, whose read blocks until another thread writes it: that thread
     * records the thread found reading it, then writes.
     */
    private suspend fun loadFromPipe() {
        assumeTrue(!System.getProperty("os.name").startsWith("Windows"), "a named pipe needs mkfifo")
        val file = directory.resolve("checkpoint.json")
        ProcessBuilder("mkfifo", file.toString()).start().waitFor().assert().isEqualTo(0)
        val writer = thread {
            readerOf(file)?.let { blockedOn += it }
            Files.writeString(file, """{"format":1}""")
        }
        FileCheckpointRepository(file).load().assert().isEqualTo(ImportCheckpoints.EMPTY)
        writer.join()
    }

    /**
     * The thread blocked opening [file] in the file checkpoint's read, waiting at most [PIPE_WAIT_MILLIS]: one whose
     * stack opens a file under [FileCheckpointRepository], not one only passing through it on its way to suspend.
     */
    private fun readerOf(file: Path): Thread? {
        val deadline = System.currentTimeMillis() + PIPE_WAIT_MILLIS
        while (System.currentTimeMillis() < deadline) {
            Thread.getAllStackTraces().entries.firstOrNull { (_, stack) ->
                stack.any { it.className == FileInputStream::class.java.name } &&
                    stack.any { it.className == FileCheckpointRepository::class.java.name }
            }?.let { return it.key }
            Thread.sleep(PIPE_POLL_MILLIS)
        }
        return null.also { println("No thread read $file") }
    }

    /** The target's checkpoints, their table's reads recorded. */
    private fun targetCheckpoints(): TargetCheckpointRepository {
        checkpointTable.beforeLoad = ::record
        return TargetCheckpointRepository(checkpointTable, "example", CheckpointLock.None)
    }

    /** A 9.x store that needs, and has, the commit-time index; its index's creation and check recorded. */
    private inner class IndexedSource(delegate: NineXEventSource) : NineXEventSource by delegate, CommitTimeIndexed {
        override fun missingCommitTimeIndexes(aggregates: Collection<NineXAggregate>): Map<String, String> =
            emptyMap<String, String>().also { record() }

        override fun ensureCommitTimeIndex(aggregate: NineXAggregate) {
            record()
        }
    }

    private fun imported(): String = config(createIndex = true).toString().also { config ->
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
    }

    /** Runs [args] with the default models, their loading recorded. */
    private fun runLoadingModels(vararg args: String): Int = MigrateData(
        PrintStream(output, true),
        { _, _ -> connections },
        models = { config ->
            record()
            MigrationModels.load(MigrationModels.classLoaderOf(config.classpath, MigrateData::class.java.classLoader))
        },
        files = files,
    ).run(args.toList())

    /** Appends to V10 a stream 9.x does not hold, which an export writes back. */
    private fun appendV10Stream() {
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

    /** The keys of pending streams that hold two in memory, each use of the files of the others recorded. */
    private fun spillingKeys(): PendingStreamKeys = PendingStreamKeys(2, directory) { path ->
        record()
        val file = FileChannel.open(
            path,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
            StandardOpenOption.DELETE_ON_CLOSE,
        )
        mockk<FileChannel>(relaxed = true).also { channel ->
            every { channel.write(any<ByteBuffer>(), any<Long>()) } answers {
                record()
                file.write(firstArg<ByteBuffer>(), secondArg<Long>())
            }
            every { channel.read(any<ByteBuffer>(), any<Long>()) } answers {
                record()
                file.read(firstArg<ByteBuffer>(), secondArg<Long>())
            }
            every { channel.close() } answers {
                record()
                file.close()
            }
        }
    }

    /** File checkpoint locks whose lock of a role is recorded, or, with [release], whose release is. */
    private fun fileLocks(release: Boolean = false): FileCheckpointLocks {
        val locks = spyk(
            FileCheckpointLocks(directory.resolve("checkpoint.json"), CheckpointHolder("test", "host", 1, "run")),
            recordPrivateCalls = true,
        )
        every { locks["lock"](any<CheckpointRole>()) } answers {
            val held = callOriginal() as Pair<*, *>
            val channel = held.first as FileChannel
            val lock = held.second as FileLock
            if (release) {
                channel to RecordedRelease(channel, lock)
            } else {
                record()
                channel to lock
            }
        }
        return locks
    }

    /** [lock], its release recorded. */
    private inner class RecordedRelease(channel: FileChannel, private val lock: FileLock) :
        FileLock(channel, lock.position(), lock.size(), lock.isShared) {
        override fun isValid(): Boolean = lock.isValid

        override fun release() {
            record()
            lock.release()
        }
    }

    /** The imported keys of [keys] keys of one name, at a file of the directory. */
    private suspend fun importedKeys(
        files: DurableFiles = DurableFiles(),
        reader: (Path) -> BufferedReader = Files::newBufferedReader,
        keys: Int = 1,
    ): FileImportedKeys {
        val owner = NineXExample.orderModel.type.ref("(0)", "o-1")
        val scope = ReservationScope.of(owner.type, "(0)", "order.no")
        val path = directory.resolve("checkpoint.json.reservations.jsonl")
        FileImportedKeys(path).add((1..keys).map { ImportedKey.of("order_no", "NO-$it", scope, owner) })
        return FileImportedKeys(path, files, reader)
    }

    /**
     * Durable files whose replacement's open, writes or close ([opened], [written], [closed]) are recorded: a retain
     * of imported keys replaces their file through it.
     */
    private fun replacingFiles(
        opened: Boolean = false,
        written: Boolean = false,
        closed: Boolean = false,
    ): DurableFiles {
        val files = spyk(DurableFiles())
        every { files.replacing(any()) } answers {
            if (opened) record()
            val replacement = spyk(callOriginal() as DurableFiles.Replacement)
            if (written) {
                val writer = replacement.writer
                every { replacement.writer } returns object : FilterWriter(writer) {
                    override fun write(text: String, offset: Int, length: Int) {
                        record()
                        super.write(text, offset, length)
                    }
                }
            }
            if (closed) {
                every { replacement.close() } answers {
                    record()
                    callOriginal()
                }
            }
            replacement
        }
        return files
    }

    /** A reader of the imported keys whose open, or with [closed] whose close, is recorded. */
    private fun keysReader(closed: Boolean = false): (Path) -> BufferedReader = { path ->
        if (!closed) record()
        object : BufferedReader(Files.newBufferedReader(path)) {
            override fun close() {
                if (closed) record()
                super.close()
            }
        }
    }

    private companion object {
        const val PIPE_WAIT_MILLIS = 10_000L
        const val PIPE_POLL_MILLIS = 10L

        /** Enough keys for a retain to write more than one chunk of them. */
        const val KEPT_KEYS = 200

        private val ROWS: List<Pair<String, suspend BlockingDriversTest.() -> Unit>> = listOf(
            "the file checkpoints: an update, its change under the lock and its fsyncs (#7887)" to {
                fileCheckpoints().update { checkpoints -> checkpoints.also { record() } }
            },
            "the file checkpoints: a save, its fsyncs (#7887)" to {
                fileCheckpoints().save(ImportCheckpoints.EMPTY)
            },
            "the file checkpoints: a load, its read (#7887)" to {
                loadFromPipe()
            },
            "the target's checkpoints: an update, its table's read and write" to {
                targetCheckpoints().update { checkpoints -> checkpoints.also { record() } }
            },
            "the target's checkpoints: a load, its table's read" to {
                targetCheckpoints().load()
            },
            "check: the mapping check's reads of the 9.x store" to {
                nineX = object : NineXEventSource by source {
                    override fun inventory(): List<NineXInventory> = source.inventory().also { record() }
                }
                run("check", "--config", config().toString()).assert().describedAs(printed).isEqualTo(MigrateData.OK)
            },
            "check: the reserved keys read (#10623)" to {
                val reservingMap = NineXExample.MAP_TEXT.replace(
                    "\"to\": \"example.order\",",
                    "\"to\": \"example.order\", " +
                        "\"reservations\": [{ \"from\": \"order_no\", \"namespace\": \"order.no\" }],",
                )
                nineXReservations = object : NineXReservationSource by prepared {
                    override fun keys(name: String, after: String?, limit: Int): List<NineXPreparedKey> =
                        prepared.keys(name, after, limit).also { record() }
                }
                run("check", "--config", config(reservingMap).toString()).assert().describedAs(printed)
                    .isEqualTo(MigrateData.OK)
            },
            "check: the unresolved executions read (#10623)" to {
                val baseComp = InMemoryNineXCompensationSource(NineXCompensationExample.executions())
                nineXCompensation = object : NineXCompensationSource by baseComp {
                    override fun unresolved(after: String?, limit: Int): List<NineXExecutionFailed> =
                        baseComp.unresolved(after, limit).also { record() }
                }
                val path = config(NineXCompensationExample.mapText())
                Files.writeString(directory.resolve("manifest.json"), NineXCompensationExample.MANIFEST_TEXT)
                run("check", "--config", path.toString()).assert().describedAs(printed).isEqualTo(MigrateData.OK)
            },
            "check: the versions the unresolved executions failed on, looked up in the 9.x store" to {
                nineXCompensation = InMemoryNineXCompensationSource(NineXCompensationExample.executions())
                nineX = object : NineXEventSource by source {
                    override fun tenantsAt(aggregate: NineXAggregate, keys: Collection<NineXStreamKey>) =
                        source.tenantsAt(aggregate, keys).also { record() }
                }
                val path = config(NineXCompensationExample.mapText())
                Files.writeString(directory.resolve("manifest.json"), NineXCompensationExample.MANIFEST_TEXT)
                run("check", "--config", path.toString()).assert().describedAs(printed).isEqualTo(MigrateData.OK)
            },
            "tail: the commit-time index, created and checked" to {
                val config = imported()
                nineX = IndexedSource(source)
                run("tail", "--config", config, "--once").assert().describedAs(printed).isEqualTo(MigrateData.OK)
            },
            "compare again: the commit-time index checked" to {
                val config = imported()
                run("compare", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
                nineX = IndexedSource(source)
                run("compare", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
                printed.assert().contains("example-service.order compared again")
            },
            "export: the count of the 9.x streams" to {
                val config = imported()
                exportTarget.counting = { record() }
                run("export", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
            },
            "export: a reverted stream's 9.x revisions, read for an event the map names none of (#7983)" to {
                val config = imported()
                appendV10Stream()
                exportTarget.revising = { record() }
                run("export", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
                printed.assert().contains("1 streams exported to 9.x")
            },
            "export --dry-run: a scanned stream's 9.x revisions, read for an event the map names none of" to {
                val config = imported()
                appendV10Stream()
                exportTarget.revising = { record() }
                run("export", "--config", config, "--dry-run").assert().describedAs(printed).isEqualTo(MigrateData.OK)
                printed.assert().contains("Dry run done: 1 streams would be exported")
            },
            "export: the keys of the streams 9.x lacks, their file opened, written, read and closed" to {
                blockingUse({ spillingKeys() }) { keys ->
                    (1L..3L).forEach { sequence ->
                        val stream = PendingStream(0, LogPosition(0, sequence))
                        keys.add("cart", listOf(NineXStreamKey("cart-1", 1) to stream))
                    }
                    keys.shared(MappingCheck.LISTED) { record() }.getValue(0).streams.assert().isEqualTo(3)
                }
                // A run of two keys and one of one, merged into a second file and read back: two files opened and closed,
                // the three keys written twice, two at a time, and read twice, one at a time, asked of at each merge.
                blockedOn.size.assert().isEqualTo(2 + 2 + 2 + 2 + 3 + 3 + 2)
            },
            "a run's holder of its file checkpoint: the host's name looked up (#7983)" to {
                mockkObject(CheckpointHolder.Companion)
                every { CheckpointHolder.of(any()) } answers {
                    record()
                    callOriginal()
                }
                imported()
            },
            "compare: the models loaded (#7983)" to {
                val config = imported()
                runLoadingModels("compare", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
            },
            "check --decode: the models loaded (#7983)" to {
                runLoadingModels("check", "--config", config().toString(), "--decode")
                    .assert().describedAs(printed).isEqualTo(MigrateData.OK)
            },
            "snapshot: the models loaded (#7983)" to {
                val config = imported()
                runLoadingModels("snapshot", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
            },
            "compare: its fingerprint, which reads the class path (#7983)" to {
                val config = imported()
                mockkObject(ComparisonFingerprint)
                every { ComparisonFingerprint.of(any(), any(), any(), any(), any()) } answers {
                    record()
                    callOriginal()
                }
                run("compare", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
            },
            "the file checkpoint locks: a role locked (#7983)" to {
                fileLocks().holding(setOf(CheckpointRole.IMPORT)) { }
            },
            "the file checkpoint locks: a role released (#7983)" to {
                fileLocks(release = true).holding(setOf(CheckpointRole.IMPORT)) { }
            },
            "imported keys, a retain: the record's replacement opened (#7983)" to {
                importedKeys(files = replacingFiles(opened = true)).retain("order_no") { true }
            },
            "imported keys, a retain: the kept keys written, a chunk at a time (#7983)" to {
                importedKeys(files = replacingFiles(written = true), keys = KEPT_KEYS).retain("order_no") { true }
                // One write a chunk and the rest with the commit, not every key at once.
                blockedOn.size.assert().isGreaterThan(1)
            },
            "imported keys, a retain: the replacement closed (#7983)" to {
                importedKeys(files = replacingFiles(closed = true)).retain("order_no") { true }
            },
            "imported keys, a read: the record opened (#7983)" to {
                importedKeys(reader = keysReader()).forEach("order_no") { }
            },
            "imported keys, a read: the record closed (#7983)" to {
                importedKeys(reader = keysReader(closed = true)).forEach("order_no") { }
            },
        )

        @JvmStatic
        fun rows(): List<Arguments> = ROWS.map { (case, row) -> Arguments.of(case, row) }
    }
}
