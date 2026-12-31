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
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.log.LogPosition
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

class PendingStreamKeysTest {
    @TempDir
    lateinit var directory: Path

    private val opened = CopyOnWriteArrayList<Path>()
    private val channels = CopyOnWriteArrayList<FileChannel>()

    /** A stream of the aggregate named [name] at [key], pending at [stream]. */
    private data class Entry(val name: String, val key: NineXStreamKey, val stream: PendingStream)

    /** Keys holding [maxInMemory] in memory, the files they open recorded. */
    private fun keys(maxInMemory: Int) = PendingStreamKeys(maxInMemory, directory) { path ->
        opened.add(path)
        FileChannel.open(
            path,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
            StandardOpenOption.DELETE_ON_CLOSE,
        ).also { channels.add(it) }
    }

    private suspend fun PendingStreamKeys.addAll(entries: List<Entry>) {
        entries.forEach { add(it.name, listOf(it.key to it.stream)) }
    }

    /** [count] streams of [ids] ids in turn, each id at one version, in the partition 0 of the context 0. */
    private fun entries(count: Int, ids: Int): List<Entry> = (0 until count).map {
        Entry("cart", NineXStreamKey("id-${it % ids}", 1), PendingStream(0, LogPosition(0, it + 1L)))
    }

    private fun files(): List<Path> = Files.list(directory).use { it.toList() }

    @Test
    fun `it finds what a search of every pair finds, whatever it holds in memory`(): Unit = runTest {
        repeat(300) { seed ->
            val random = Random(seed)
            val entries = (1..random.nextInt(1, 60)).map { sequence ->
                Entry(
                    listOf("cart", "order").random(random),
                    NineXStreamKey("id-${random.nextInt(6)}", random.nextInt(1, 5)),
                    PendingStream(random.nextInt(3), LogPosition(random.nextInt(4), sequence.toLong())),
                )
            }
            val byStream = entries.associateBy { it.stream }
            val shared = entries.groupBy { it.name to it.key }.values.filter { it.size > 1 }.flatten()
            val maxInMemory = random.nextInt(1, 13)

            val found = blockingUse({ keys(maxInMemory) }) { keys ->
                keys.addAll(entries)
                val all = keys.shared(Int.MAX_VALUE) {}
                // The same again, and the first of the same when it names fewer.
                keys.shared(Int.MAX_VALUE) {}.assert().describedAs("seed $seed").isEqualTo(all)
                keys.shared(2) {}.assert().describedAs("seed $seed")
                    .isEqualTo(all.mapValues { (_, streams) -> streams.copy(named = streams.named.take(2)) })
                all
            }

            found.mapValues { it.value.streams }.assert().describedAs("seed $seed")
                .isEqualTo(shared.groupingBy { it.stream.context }.eachCount().mapValues { it.value.toLong() })
            found.forEach { (context, streams) ->
                val named = streams.named.map { (stream, other) -> byStream.getValue(stream) to byStream.getValue(other) }
                named.forEach { (entry, other) ->
                    entry.stream.context.assert().describedAs("seed $seed").isEqualTo(context)
                    entry.stream.assert().describedAs("seed $seed").isNotEqualTo(other.stream)
                    (entry.name to entry.key).assert().describedAs("seed $seed").isEqualTo(other.name to other.key)
                }
                // Each id is named once, however many versions of it are shared.
                named.map { (entry, _) -> entry.name to entry.key.aggregateId }.sortedBy { it.toString() }.assert()
                    .describedAs("seed $seed").isEqualTo(
                        shared.filter { it.stream.context == context }.map { it.name to it.key.aggregateId }.distinct()
                            .sortedBy { it.toString() },
                    )
            }
            val inMemory = blockingUse({ PendingStreamKeys(entries.size, directory) }) { keys ->
                keys.addAll(entries.shuffled(random))
                keys.shared(Int.MAX_VALUE) {}
            }
            found.assert().describedAs("seed $seed, $maxInMemory in memory").isEqualTo(inMemory)
        }
        channels.assert().isNotEmpty()
        channels.none { it.isOpen }.assert().isTrue()
        files().assert().isEmpty()
    }

    @Test
    fun `no file is opened up to what it holds in memory, and one alone past that, gone once it is closed`(): Unit = runTest {
        blockingUse({ keys(4) }) { keys ->
            keys.addAll(entries(4, ids = 2))
            keys.shared(20) {}.getValue(0).streams.assert().isEqualTo(4)
        }
        opened.assert().isEmpty()

        blockingUse({ keys(4) }) { keys ->
            keys.addAll(entries(5, ids = 2))
            opened.size.assert().isEqualTo(1)
            keys.addAll(entries(20, ids = 2).drop(5))
            keys.shared(20) {}.getValue(0).streams.assert().isEqualTo(20)
        }
        opened.single().parent.toString().assert().isEqualTo("$directory")
        opened.single().fileName.toString().assert().startsWith("wow-migrate-export-")
        channels.single().isOpen.assert().isFalse()
        files().assert().isEmpty()
    }

    @Test
    fun `the file it opens itself is a new one in its directory, deleted when it is closed`(): Unit = runTest {
        val found = blockingUse({ PendingStreamKeys(1, directory) }) { keys ->
            keys.addAll(entries(3, ids = 1))
            keys.shared(20) {}
        }
        val (first, second) = listOf(1L, 2L).map { PendingStream(0, LogPosition(0, it)) }
        found.assert().isEqualTo(mapOf(0 to SharedStreams(3, listOf(first to second))))
        files().assert().isEmpty()
    }

    @Test
    fun `nothing added shares nothing and asks nothing, and ids no text encoding tells apart are two`(): Unit = runTest {
        blockingUse({ PendingStreamKeys() }) { it.shared(20) { error("asked") } }.assert().isEmpty()
        blockingUse({ keys(8) }) { keys ->
            keys.addAll(
                listOf("\uD800", "\uD801").mapIndexed { index, id ->
                    Entry("cart", NineXStreamKey(id, 1), PendingStream(0, LogPosition(0, index + 1L)))
                },
            )
            keys.shared(20) {}
        }.assert().isEmpty()
        assertThrows<IllegalArgumentException> { PendingStreamKeys(0) }
    }

    @Test
    fun `coroutines that add at once lose no key`(): Unit = runTest {
        blockingUse({ keys(7) }) { keys ->
            coroutineScope {
                (0 until 8).forEach { partition ->
                    launch(Dispatchers.Default) {
                        (1..50).forEach { id ->
                            val stream = PendingStream(0, LogPosition(partition, id.toLong()))
                            keys.add("cart", listOf(NineXStreamKey("id-$id", 1) to stream))
                        }
                    }
                }
            }
            keys.shared(Int.MAX_VALUE) {}.getValue(0).also {
                it.streams.assert().isEqualTo(400)
                it.named.size.assert().isEqualTo(50)
            }
        }
        opened.size.assert().isEqualTo(1)
    }

    @Test
    fun `a stop asked for during the search ends it, and the file is closed`(): Unit = runTest {
        assertThrows<RunStopped> {
            blockingUse({ keys(2) }) { keys ->
                keys.addAll(entries(5, ids = 2))
                keys.shared(20) { throw RunStopped("here") }
            }
        }.where.assert().isEqualTo("here")
        channels.single().isOpen.assert().isFalse()
        files().assert().isEmpty()
    }

    @Test
    fun `the search asks whether to go on as it reads, and a cancelled one ends there, its file closed`(): Unit = runTest {
        val many = entries(PendingStreamKeys.PROCEED_KEYS + 1, ids = 1_000)
        var asked = 0
        blockingUse({ keys(20_000) }) { keys ->
            keys.add("cart", many.map { it.key to it.stream })
            keys.shared(1) { asked++ }
        }
        asked.assert().isEqualTo(2)

        asked = 0
        lateinit var searching: Job
        searching = launch {
            blockingUse({ keys(20_000) }) { keys ->
                keys.add("cart", many.map { it.key to it.stream })
                keys.shared(1) {
                    asked++
                    searching.cancel()
                }
            }
        }
        searching.join()
        searching.isCancelled.assert().isTrue()
        asked.assert().isEqualTo(1)
        channels.size.assert().isEqualTo(2)
        channels.none { it.isOpen }.assert().isTrue()
        files().assert().isEmpty()
    }

    /** Runs a search over a file that [failing] makes fail, and gives the failure it ends with. */
    private suspend fun failureOf(open: (Path) -> FileChannel): MigrationException = assertThrows<MigrationException> {
        blockingUse({ PendingStreamKeys(1, directory, open) }) { keys ->
            keys.addAll(entries(3, ids = 1))
            keys.shared(20) {}
        }
    }

    @Test
    fun `a file that cannot be used fails the run for good, naming its directory and how to give another`(): Unit = runTest {
        val full = mockk<FileChannel>(relaxed = true)
        every { full.write(any<ByteBuffer>(), any<Long>()) } throws IOException("No space left on device")
        val unreadable = mockk<FileChannel>(relaxed = true)
        every { unreadable.write(any<ByteBuffer>(), any<Long>()) } answers { drained(firstArg()) }
        every { unreadable.read(any<ByteBuffer>(), any<Long>()) } throws IOException("Input/output error")
        val truncated = mockk<FileChannel>(relaxed = true)
        every { truncated.write(any<ByteBuffer>(), any<Long>()) } answers { drained(firstArg()) }
        every { truncated.read(any<ByteBuffer>(), any<Long>()) } returns -1

        val cases = listOf<Pair<(Path) -> FileChannel, String>>(
            { _: Path -> full } to "No space left on device",
            { _: Path -> unreadable } to "Input/output error",
            { _: Path -> truncated } to "it ends at 0, before",
            { _: Path -> throw IOException("Read-only file system") } to "Read-only file system",
        )
        cases.forEach { (open, reason) ->
            val failure = failureOf(open)
            failure.message.assert().contains(reason, "$directory", "-Djava.io.tmpdir=<directory>")
            generateSequence<Throwable>(failure) { it.cause }.any { it is IOException }.assert().isTrue()
            retryable(failure).assert().isFalse()
            exitCodeOf(PrintStream(ByteArrayOutputStream())) { throw failure }.assert().isEqualTo(MigrateData.FAILED)
        }
        listOf(full, unreadable, truncated).forEach { channel -> verify(exactly = 1) { channel.close() } }
    }

    @Test
    fun `a file that fails to close fails the run by name too`(): Unit = runTest {
        failureOf { path ->
            val file = FileChannel.open(
                path,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
            )
            mockk<FileChannel>(relaxed = true).also { channel ->
                every { channel.write(any<ByteBuffer>(), any<Long>()) } answers {
                    file.write(firstArg<ByteBuffer>(), secondArg<Long>())
                }
                every { channel.read(any<ByteBuffer>(), any<Long>()) } answers {
                    file.read(firstArg<ByteBuffer>(), secondArg<Long>())
                }
                every { channel.close() } answers {
                    file.close()
                    throw IOException("Stale file handle")
                }
            }
        }.message.assert().contains("Stale file handle", "$directory")
    }

    /** Takes all [buffer] holds, as a write of it does; returns how many bytes. */
    private fun drained(buffer: ByteBuffer): Int = buffer.remaining().also { buffer.position(buffer.limit()) }
}
