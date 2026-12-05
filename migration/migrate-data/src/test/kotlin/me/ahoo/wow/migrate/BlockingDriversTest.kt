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
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.Path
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
            Files.writeString(file, "{}")
        }
        FileCheckpointRepository(file).load().assert().isEqualTo(ImportCheckpoints())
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

    private companion object {
        const val PIPE_WAIT_MILLIS = 10_000L
        const val PIPE_POLL_MILLIS = 10L

        private val ROWS: List<Pair<String, suspend BlockingDriversTest.() -> Unit>> = listOf(
            "the file checkpoints: an update, its change under the lock and its fsyncs (#7887)" to {
                fileCheckpoints().update { checkpoints -> checkpoints.also { record() } }
            },
            "the file checkpoints: a save, its fsyncs (#7887)" to {
                fileCheckpoints().save(ImportCheckpoints())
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
        )

        @JvmStatic
        fun rows(): List<Arguments> = ROWS.map { (case, row) -> Arguments.of(case, row) }
    }
}
