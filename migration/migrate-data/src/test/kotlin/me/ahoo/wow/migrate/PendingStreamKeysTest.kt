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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.log.LogPosition
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.io.PrintStream
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

class PendingStreamKeysTest {
    @TempDir
    lateinit var directory: Path

    private val opened = CopyOnWriteArrayList<Path>()
    private val channels = CopyOnWriteArrayList<FileChannel>()

    /** A stream of the aggregate named [name] at [key], pending at [stream]. */
    private data class Entry(val name: String, val key: NineXStreamKey, val stream: PendingStream)

    /** Opens the file at [path] as the keys do themselves, and records it. */
    private fun opening(path: Path): FileChannel {
        opened.add(path)
        return FileChannel.open(
            path,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
            StandardOpenOption.DELETE_ON_CLOSE,
        ).also { channels.add(it) }
    }

    /** Keys holding [maxInMemory] in memory, the files they open recorded. */
    private fun keys(maxInMemory: Int) = PendingStreamKeys(maxInMemory, directory, ::opening)

    private suspend fun PendingStreamKeys.addAll(entries: List<Entry>, proceed: () -> Unit = {}) {
        entries.forEach { add(it.name, listOf(it.key to it.stream), proceed) }
    }

    /** [count] streams of [ids] ids in turn, each id at one version, in the partition 0 of the context 0. */
    private fun entries(count: Int, ids: Int): List<Entry> = (0 until count).map {
        Entry("cart", NineXStreamKey("id-${it % ids}", 1), PendingStream(0, LogPosition(0, it + 1L)))
    }

    /** [count] streams at random of two aggregates of [ids] ids each, in four partitions of three contexts. */
    private fun entries(random: Random, count: Int, ids: Int): List<Entry> = (1..count).map { sequence ->
        Entry(
            listOf("cart", "order").random(random),
            NineXStreamKey("id-${random.nextInt(ids)}", random.nextInt(1, 5)),
            PendingStream(random.nextInt(3), LogPosition(random.nextInt(4), sequence.toLong())),
        )
    }

    private fun files(): List<Path> = Files.list(directory).use { it.toList() }

    /** Every file opened is closed, and none is left: a system may unlink one as it opens it, so either alone is little. */
    private fun assertNoFileLeft() {
        channels.assert().isNotEmpty()
        channels.none { it.isOpen }.assert().isTrue()
        files().assert().isEmpty()
    }

    /** [found] is what a search of every pair of [entries] finds: each stream counted, and each id named once. */
    private fun assertFinds(found: Map<Int, SharedStreams>, entries: List<Entry>, about: String) {
        val byStream = entries.associateBy { it.stream }
        val shared = entries.groupBy { it.name to it.key }.values.filter { it.size > 1 }.flatten()
        found.mapValues { it.value.streams }.assert().describedAs(about)
            .isEqualTo(shared.groupingBy { it.stream.context }.eachCount().mapValues { it.value.toLong() })
        found.forEach { (context, streams) ->
            val named = streams.named.map { (stream, other) -> byStream.getValue(stream) to byStream.getValue(other) }
            named.forEach { (entry, other) ->
                entry.stream.context.assert().describedAs(about).isEqualTo(context)
                entry.stream.assert().describedAs(about).isNotEqualTo(other.stream)
                (entry.name to entry.key).assert().describedAs(about).isEqualTo(other.name to other.key)
            }
            // Each id is named once, however many versions of it are shared.
            named.map { (entry, _) -> entry.name to entry.key.aggregateId }.sortedBy { it.toString() }.assert()
                .describedAs(about).isEqualTo(
                    shared.filter { it.stream.context == context }.map { it.name to it.key.aggregateId }.distinct()
                        .sortedBy { it.toString() },
                )
        }
    }

    @Test
    fun `it finds what a search of every pair finds, whatever it holds in memory`(): Unit = runTest {
        repeat(300) { seed ->
            val random = Random(seed)
            val entries = entries(random, count = random.nextInt(1, 60), ids = 6)
            val maxInMemory = random.nextInt(2, 13)

            val found = blockingUse({ keys(maxInMemory) }) { keys ->
                keys.addAll(entries)
                val all = keys.shared(Int.MAX_VALUE) {}
                // The same again, and the first of the same when it names fewer.
                keys.shared(Int.MAX_VALUE) {}.assert().describedAs("seed $seed").isEqualTo(all)
                keys.shared(2) {}.assert().describedAs("seed $seed")
                    .isEqualTo(all.mapValues { (_, streams) -> streams.copy(named = streams.named.take(2)) })
                all
            }

            assertFinds(found, entries, "seed $seed")
            val inMemory = blockingUse({ PendingStreamKeys(maxOf(2, entries.size), directory) }) { keys ->
                keys.addAll(entries.shuffled(random))
                keys.shared(Int.MAX_VALUE) {}
            }
            found.assert().describedAs("seed $seed, $maxInMemory in memory").isEqualTo(inMemory)
        }
        assertNoFileLeft()
    }

    /** A file while it is open: the buffers its runs were written from, one a run, and those they are read into. */
    private class OpenFile {
        val runs: MutableSet<ByteBuffer> = Collections.newSetFromMap(IdentityHashMap())
        val readers: MutableSet<ByteBuffer> = Collections.newSetFromMap(IdentityHashMap())
    }

    /**
     * The files open now, and the most there was at once of them, of their runs, of their readers, of the keys those
     * hold ([readSlots]) and of the keys the buffer a run is written from holds ([writeSlots]).
     */
    private inner class Held {
        private val open = ArrayList<OpenFile>()
        private var writer: ByteBuffer? = null
        var files = 0
        var runs = 0
        var readers = 0
        var readSlots = 0
        var writeSlots = 0

        fun opening(path: Path): FileChannel {
            val file = OpenFile().also(open::add)
            return Watched(
                this@PendingStreamKeysTest.opening(path),
                onWrite = { buffer -> seen { writtenFrom(buffer, file) } },
                onRead = { buffer -> seen { file.readers.add(buffer) } },
                onClose = { open.remove(file) },
            )
        }

        private fun slots(buffer: ByteBuffer): Int = buffer.capacity() / PendingStreamKeys.RECORD_BYTES

        /** A key written alone, from a buffer of its own, is gone with that write: any other buffer holds its keys. */
        private fun writtenFrom(buffer: ByteBuffer, file: OpenFile) {
            file.runs.add(buffer)
            if (buffer === writer || slots(buffer) > 1) {
                writeSlots = maxOf(writeSlots, slots(buffer))
            }
            writer = buffer
        }

        private fun seen(use: () -> Unit) {
            use()
            files = maxOf(files, open.size)
            runs = maxOf(runs, open.sumOf { it.runs.size })
            readers = maxOf(readers, open.sumOf { it.readers.size })
            readSlots = maxOf(readSlots, open.sumOf { file -> file.readers.sumOf(::slots) })
        }
    }

    @Test
    fun `streams far more than it holds in memory are merged a few runs at a time, from a few files`(): Unit = runTest {
        // 1,500 runs of 2 keys and 1,000 of 3, merged by two; 750 of 4, by three; 47 of 64, by sixteen.
        listOf(
            Triple(2, 2, 11),
            Triple(3, 2, 10),
            Triple(4, 3, 7),
            Triple(64, 16, 2),
        ).forEach { (maxInMemory, fanIn, mostFiles) ->
            val entries = entries(Random(maxInMemory), count = 3_000, ids = 400)
            val held = Held()
            val found = blockingUse({ PendingStreamKeys(maxInMemory, directory, held::opening) }) { keys ->
                keys.addAll(entries)
                keys.shared(Int.MAX_VALUE) {}
            }
            assertFinds(found, entries, "$maxInMemory in memory")
            found.assert().isEqualTo(
                blockingUse({ PendingStreamKeys(entries.size, directory) }) { keys ->
                    keys.addAll(entries)
                    keys.shared(Int.MAX_VALUE) {}
                },
            )
            // Each most is reached, so what it counts is there to be counted.
            val about = "at once, $maxInMemory in memory"
            held.readers.assert().describedAs("readers $about").isEqualTo(fanIn)
            // A merge holds both: the keys it reads and those it is yet to write.
            (held.readSlots + held.writeSlots).assert().describedAs("keys buffered $about").isEqualTo(maxInMemory)
            held.files.assert().describedAs("files open $about").isBetween(2, mostFiles)
            // Of two keys in memory none is a run's buffer to be counted by: each is written alone.
            if (maxInMemory == 2) {
                held.writeSlots.assert().isEqualTo(0)
            } else {
                held.runs.assert().describedAs("runs known $about").isBetween(fanIn, fanIn * mostFiles)
            }
        }
        assertNoFileLeft()
    }

    @Test
    fun `a merge ended by a stop, a cancellation or a failure leaves no file`(): Unit = runTest {
        val many = entries(3_000, ids = 100)
        var asked = 0
        assertThrows<RunStopped> {
            blockingUse({ keys(4) }) { keys ->
                keys.addAll(many) { if (++asked == 100) throw RunStopped("here") }
            }
        }.where.assert().isEqualTo("here")
        asked.assert().isEqualTo(100)
        assertNoFileLeft()

        asked = 0
        assertThrows<CancellationException> {
            coroutineScope {
                val caller = currentCoroutineContext()
                blockingUse({ keys(4) }) { keys ->
                    keys.addAll(many) { if (++asked == 100) caller.cancel() }
                }
            }
        }
        asked.assert().isEqualTo(100)
        assertNoFileLeft()

        var files = 0
        assertThrows<MigrationException> {
            blockingUse(
                {
                    PendingStreamKeys(4, directory) { path ->
                        if (++files == 100) throw IOException("Too many open files") else opening(path)
                    }
                },
            ) { it.addAll(many) }
        }.message.assert().contains("Too many open files")
        assertNoFileLeft()
    }

    @Test
    fun `no file is opened up to what it holds in memory, and one alone past that, gone once it is closed`(): Unit = runTest {
        blockingUse({ keys(40) }) { keys ->
            keys.addAll(entries(40, ids = 20))
            keys.shared(20) {}.getValue(0).streams.assert().isEqualTo(40)
        }
        opened.assert().isEmpty()

        blockingUse({ keys(40) }) { keys ->
            keys.addAll(entries(41, ids = 20))
            opened.size.assert().isEqualTo(1)
            keys.addAll(entries(200, ids = 20).drop(41))
            keys.shared(20) {}.getValue(0).streams.assert().isEqualTo(200)
        }
        opened.single().parent.toString().assert().isEqualTo("$directory")
        opened.single().fileName.toString().assert().startsWith("wow-migrate-export-")
        assertNoFileLeft()
    }

    @Test
    fun `the file it opens itself is a new one in its directory, deleted when it is closed`(): Unit = runTest {
        val found = blockingUse({ PendingStreamKeys(2, directory) }) { keys ->
            keys.addAll(entries(3, ids = 1))
            keys.shared(20) {}
        }
        val (first, second) = listOf(1L, 2L).map { PendingStream(0, LogPosition(0, it)) }
        found.assert().isEqualTo(mapOf(0 to SharedStreams(3, listOf(first to second))))
        files().assert().isEmpty()
    }

    @Test
    fun `nothing added shares nothing and asks nothing, and ids no text tells apart are two`(): Unit = runTest {
        blockingUse({ PendingStreamKeys() }) { it.shared(20) { error("asked") } }.assert().isEmpty()
        listOf(
            // Two surrogates UTF-8 writes alike, then a name and an id that are one text put together.
            listOf("cart" to "\uD800", "cart" to "\uD801"),
            listOf("cart" to "a\u0000b", "cart\u0000a" to "b"),
        ).forEach { ids ->
            blockingUse({ keys(8) }) { keys ->
                keys.addAll(
                    ids.mapIndexed { index, (name, id) ->
                        Entry(name, NineXStreamKey(id, 1), PendingStream(0, LogPosition(0, index + 1L)))
                    },
                )
                keys.shared(20) {}
            }.assert().isEmpty()
        }
    }

    @Test
    fun `it holds two keys in memory at least, and no more than a buffer takes`() {
        val most = Int.MAX_VALUE / PendingStreamKeys.RECORD_BYTES
        listOf(-1, 0, 1, most + 1).forEach { maxInMemory ->
            assertThrows<IllegalArgumentException> { PendingStreamKeys(maxInMemory) }
                .message.assert().isEqualTo("2 to $most keys are held in memory, not $maxInMemory.")
        }
        listOf(2, most).forEach { PendingStreamKeys(it).close() }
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
        assertNoFileLeft()
    }

    @Test
    fun `a stop asked for during the search ends it, and the file is closed`(): Unit = runTest {
        assertThrows<RunStopped> {
            blockingUse({ keys(4) }) { keys ->
                keys.addAll(entries(5, ids = 2))
                keys.shared(20) { throw RunStopped("here") }
            }
        }.where.assert().isEqualTo("here")
        assertNoFileLeft()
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
        assertNoFileLeft()
    }

    /** Runs a search over a file that [open] makes fail, and gives the failure it ends with. */
    private suspend fun failureOf(open: (Path) -> FileChannel): MigrationException = assertThrows<MigrationException> {
        blockingUse({ PendingStreamKeys(2, directory, open) }) { keys ->
            keys.addAll(entries(3, ids = 1))
            keys.shared(20) {}
        }
    }

    /** [failure] ends the run for good, and names [cause] as what caused it. */
    private fun assertNoRetry(failure: MigrationException, cause: IOException) {
        generateSequence<Throwable>(failure) { it.cause }.any { it === cause }.assert().isTrue()
        retryable(failure).assert().isFalse()
        exitCodeOf(PrintStream(ByteArrayOutputStream())) { throw failure }.assert().isEqualTo(MigrateData.FAILED)
    }

    /** A file whose write, or else its read, throws [failure]. */
    private fun failing(failure: IOException, writing: Boolean): FileChannel = mockk<FileChannel>(relaxed = true).also {
        if (writing) {
            every { it.write(any<ByteBuffer>(), any<Long>()) } throws failure
        } else {
            every { it.write(any<ByteBuffer>(), any<Long>()) } answers { drained(firstArg()) }
            every { it.read(any<ByteBuffer>(), any<Long>()) } throws failure
        }
    }

    @Test
    fun `a file that cannot be used fails the run for good, naming its directory and how to give another`(): Unit = runTest {
        // A socket that timed out throws the last too, and there a retry may help.
        retryable(MigrationException("a socket").apply { initCause(InterruptedIOException()) }).assert().isTrue()
        listOf(IOException("No space left on device"), InterruptedIOException("interrupted")).forEach { cause ->
            val files = listOf(failing(cause, writing = true), failing(cause, writing = false))
            val opens = files.map<FileChannel, (Path) -> FileChannel> { file -> { file } } + { throw cause }
            opens.forEach { open ->
                val failure = failureOf(open)
                failure.message.assert().contains("${cause.message}", "$directory", "-Djava.io.tmpdir=<directory>")
                assertNoRetry(failure, cause)
            }
            files.forEach { file -> verify(exactly = 1) { file.close() } }
        }
    }

    @Test
    fun `a file cut short fails the run by where it ends`(): Unit = runTest {
        val truncated = mockk<FileChannel>(relaxed = true)
        every { truncated.write(any<ByteBuffer>(), any<Long>()) } answers { drained(firstArg()) }
        every { truncated.read(any<ByteBuffer>(), any<Long>()) } returns -1
        val failure = failureOf { truncated }
        failure.message.assert().contains("it ends at 0, before 104", "$directory")
        retryable(failure).assert().isFalse()
        verify(exactly = 1) { truncated.close() }
    }

    /** Opens the file at [path], whose close throws once it has closed it. */
    private fun closingBadly(path: Path): FileChannel {
        val file = opening(path)
        return mockk<FileChannel>(relaxed = true).also { channel ->
            every { channel.write(any<ByteBuffer>(), any<Long>()) } answers {
                file.write(firstArg<ByteBuffer>(), secondArg<Long>())
            }
            every { channel.read(any<ByteBuffer>(), any<Long>()) } answers {
                file.read(firstArg<ByteBuffer>(), secondArg<Long>())
            }
            every { channel.close() } answers {
                file.close()
                throw IOException("Stale file handle ${opened.indexOf(path)}")
            }
        }
    }

    @Test
    fun `a file that fails to close fails the run by name too, once every file is closed`(): Unit = runTest {
        // The merge of the first file closes it, and the second is closed with the keys.
        failureOf(::closingBadly).message.assert().contains("Stale file handle 0", "$directory")
        opened.size.assert().isEqualTo(2)
        assertNoFileLeft()

        // One spilled run in a file, and two merged in another, neither closed yet.
        opened.clear()
        var closing: (Path) -> FileChannel = ::opening
        val failure = assertThrows<MigrationException> {
            blockingUse({ PendingStreamKeys(2, directory) { closing(it) } }) { keys ->
                keys.addAll(entries(4, ids = 1))
                closing = ::closingBadly
                keys.addAll(entries(7, ids = 1).drop(4))
            }
        }
        opened.size.assert().isEqualTo(3)
        assertNoFileLeft()
        val failures = generateSequence<Throwable>(failure) { it.cause }.flatMap { listOf(it) + it.suppressed }
        failures.mapNotNull { it.message }.toList().toString().assert()
            .contains("Stale file handle 1", "Stale file handle 2")
        retryable(failure).assert().isFalse()
    }

    /** Takes all [buffer] holds, as a write of it does; returns how many bytes. */
    private fun drained(buffer: ByteBuffer): Int = buffer.remaining().also { buffer.position(buffer.limit()) }

    /** [file], telling of each buffer written and read at a position, and of its close: all the keys use of it. */
    private class Watched(
        private val file: FileChannel,
        private val onWrite: (ByteBuffer) -> Unit,
        private val onRead: (ByteBuffer) -> Unit,
        private val onClose: () -> Unit,
    ) : FileChannel() {
        override fun write(source: ByteBuffer, position: Long): Int {
            onWrite(source)
            return file.write(source, position)
        }

        override fun read(target: ByteBuffer, position: Long): Int {
            onRead(target)
            return file.read(target, position)
        }

        override fun implCloseChannel() {
            onClose()
            file.close()
        }

        private fun unused(): Nothing = error("The keys read and write a file at a position alone.")

        override fun write(source: ByteBuffer): Int = unused()

        override fun write(sources: Array<out ByteBuffer>, offset: Int, length: Int): Long = unused()

        override fun read(target: ByteBuffer): Int = unused()

        override fun read(targets: Array<out ByteBuffer>, offset: Int, length: Int): Long = unused()

        override fun position(): Long = unused()

        override fun position(position: Long): FileChannel = unused()

        override fun size(): Long = unused()

        override fun truncate(size: Long): FileChannel = unused()

        override fun force(metaData: Boolean) = unused()

        override fun transferTo(position: Long, count: Long, target: WritableByteChannel): Long = unused()

        override fun transferFrom(source: ReadableByteChannel, position: Long, count: Long): Long = unused()

        override fun map(mode: MapMode, position: Long, size: Long): MappedByteBuffer = unused()

        override fun lock(position: Long, size: Long, shared: Boolean): FileLock = unused()

        override fun tryLock(position: Long, size: Long, shared: Boolean): FileLock = unused()
    }
}
