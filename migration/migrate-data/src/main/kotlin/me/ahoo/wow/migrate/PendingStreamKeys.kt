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

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.spi.log.LogPosition
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Arrays
import java.util.PriorityQueue
import java.util.UUID

/** A stream the export would write, by where the scan read it: at [position] in the log of the context it numbers [context]. */
internal data class PendingStream(val context: Int, val position: LogPosition)

/**
 * The pending streams of one context that share their 9.x key with another one: how many there are ([streams]), and
 * the first ids they share ([named]), each as one of these streams and another of its key, of this context or not.
 */
internal data class SharedStreams(val streams: Long, val named: List<Pair<PendingStream, PendingStream>>)

/**
 * The 9.x keys of the streams an export would write, to find those 9.x holds one of alone: its store keeps the streams
 * of every aggregate of one name in one collection, unique by `(aggregateId, version)`, whatever their tenant or
 * context, while V10 keeps an id apart in each tenant and context, and so in partitions of its own. No lookup in 9.x
 * finds them, as it holds neither.
 *
 * The keys are sorted, equal ones side by side, in bounded memory: up to [maxInMemory] of them (about 20 MB) are held
 * and no file is opened; past that, each [maxInMemory] of them are sorted and appended to one temporary file in
 * [directory], opened by [open], and [shared] merges those runs. A key is [RECORD_BYTES] bytes there, a digest and a
 * position: no id and no payload. The file is gone once this is closed, or the process ends.
 *
 * Coroutines may [add] at once; every read and write of the file runs off the run's thread ([blocking]), and one that
 * fails is a [MigrationException] naming [directory]: a full disk is the machine's, which a retry does not end.
 */
internal class PendingStreamKeys(
    private val maxInMemory: Int = MAX_IN_MEMORY,
    private val directory: Path = Path.of(System.getProperty("java.io.tmpdir")),
    private val open: (Path) -> FileChannel = ::openTemporary,
) : Closeable {
    init {
        require(maxInMemory >= 1) { "At least one key is held in memory, not $maxInMemory." }
    }

    private val mutex = Mutex()
    private val held = ArrayList<ByteArray>()
    private val runs = ArrayList<SortedRun>()
    private var file: FileChannel? = null

    /** Adds [streams], each with its 9.x key, which 9.x would hold among those of the aggregates named [aggregateName]. */
    suspend fun add(aggregateName: String, streams: List<Pair<NineXStreamKey, PendingStream>>) {
        val records = streams.map { (key, stream) -> recordOf(aggregateName, key, stream) }
        mutex.withLock {
            records.forEach { record ->
                if (held.size == maxInMemory) {
                    spill()
                }
                held.add(record)
            }
        }
    }

    /**
     * The streams added that share their key with another, by the number of their context, up to [named] ids named in
     * each: the same ones, in the same order, on every run. [proceed] is asked before the first key and every
     * [PROCEED_KEYS] keys, and ends the search by throwing.
     */
    suspend fun shared(named: Int, proceed: () -> Unit): Map<Int, SharedStreams> = mutex.withLock {
        if (runs.isNotEmpty() && held.isNotEmpty()) {
            spill()
        }
        val caller = currentCoroutineContext()
        blocking {
            onFile {
                val found = SharedKeys(named)
                var read = 0L
                for (record in sorted()) {
                    if (read % PROCEED_KEYS == 0L) {
                        caller.ensureActive()
                        proceed()
                    }
                    found.add(record)
                    read++
                }
                found.byContext()
            }
        }
    }

    /** Closes the file, which deletes it. */
    override fun close() {
        onFile { file?.close() }
    }

    /** Sorts the keys held and appends them to the file as a run of its own. */
    private suspend fun spill() {
        blocking {
            onFile {
                val channel = file ?: open(directory.resolve("wow-migrate-export-${UUID.randomUUID()}.tmp"))
                    .also { file = it }
                held.sortWith(BY_BYTES)
                val start = runs.lastOrNull()?.end ?: 0L
                var end = start
                val buffer = ByteBuffer.allocate(minOf(held.size, WRITTEN_KEYS) * RECORD_BYTES)
                held.forEachIndexed { index, record ->
                    buffer.put(record)
                    if (!buffer.hasRemaining() || index == held.lastIndex) {
                        buffer.flip()
                        while (buffer.hasRemaining()) {
                            end += channel.write(buffer, end)
                        }
                        buffer.clear()
                    }
                }
                runs.add(SortedRun(start, end))
            }
        }
        held.clear()
    }

    /** Every key added, in order: those held, or the file's runs merged, read through buffers of [maxInMemory] keys in all. */
    private fun sorted(): Sequence<ByteArray> {
        val channel = file
        if (channel == null) {
            held.sortWith(BY_BYTES)
            return held.asSequence()
        }
        val buffered = maxOf(1, maxInMemory / runs.size)
        val readers = PriorityQueue<RunReader>(compareBy<RunReader, ByteArray>(BY_BYTES) { it.head })
        runs.forEach { run ->
            val reader = RunReader(channel, run, buffered)
            if (reader.advance()) {
                readers.add(reader)
            }
        }
        return generateSequence {
            val reader = readers.poll()
            if (reader == null) {
                null
            } else {
                val record = reader.head
                if (reader.advance()) {
                    readers.add(reader)
                }
                record
            }
        }
    }

    private inline fun <T> onFile(work: () -> T): T = try {
        work()
    } catch (failure: IOException) {
        val reason = failure.message ?: failure.javaClass.simpleName
        throw MigrationException(
            "The export's scan sorts the keys of more than $maxInMemory pending streams in a temporary file of " +
                "$directory, $RECORD_BYTES bytes each, and could not use it ($reason): free room there, or name " +
                "another directory with -Djava.io.tmpdir=<directory>, then export again.",
        ).apply { initCause(failure) }
    }

    companion object {
        /** The most keys held in memory. */
        const val MAX_IN_MEMORY = 1 shl 18

        /** How many keys [shared] reads between two asks of whether to go on. */
        const val PROCEED_KEYS = 1 shl 16

        /** A key and its stream: the id's digest, the version, then the context, the partition and the sequence. */
        const val RECORD_BYTES = 52

        /** The most keys written to the file at once. */
        private const val WRITTEN_KEYS = 1 shl 10
    }
}

/** The bytes of a record that are its id's digest; two of one id share them. */
private const val ID_BYTES = 32

/** The bytes of a record that are its 9.x key, the id's digest and the version; two that 9.x holds one of share them. */
private const val KEY_BYTES = ID_BYTES + Int.SIZE_BYTES

/** Records in the order of their fields, each of them positive and written big-endian. */
private val BY_BYTES: Comparator<ByteArray> = Comparator { left, right -> Arrays.compareUnsigned(left, right) }

/** Opens [file], a new one that is deleted when it is closed. */
private fun openTemporary(file: Path): FileChannel = FileChannel.open(
    file,
    StandardOpenOption.CREATE_NEW,
    StandardOpenOption.READ,
    StandardOpenOption.WRITE,
    StandardOpenOption.DELETE_ON_CLOSE,
)

/** [stream] at [key] as its record. The id is digested by its UTF-16 units, so no two ids are read as one text. */
private fun recordOf(aggregateName: String, key: NineXStreamKey, stream: PendingStream): ByteArray {
    val id = "$aggregateName\u0000${key.aggregateId}"
    val units = ByteBuffer.allocate(id.length * Char.SIZE_BYTES)
    units.asCharBuffer().put(id)
    return ByteBuffer.allocate(PendingStreamKeys.RECORD_BYTES)
        .put(MessageDigest.getInstance("SHA-256").digest(units.array()))
        .putInt(key.version)
        .putInt(stream.context)
        .putInt(stream.position.partition)
        .putLong(stream.position.sequence)
        .array()
}

/** The stream [record] is of. */
private fun streamOf(record: ByteArray): PendingStream {
    val fields = ByteBuffer.wrap(record, KEY_BYTES, record.size - KEY_BYTES)
    return PendingStream(context = fields.getInt(), position = LogPosition(fields.getInt(), fields.getLong()))
}

/** Whether [left] and [right] begin with the same [bytes] bytes. */
private fun sameStart(left: ByteArray, right: ByteArray, bytes: Int): Boolean =
    Arrays.equals(left, 0, bytes, right, 0, bytes)

/** Records in order in the file, from [start] to [end], exclusive. */
private class SortedRun(val start: Long, val end: Long)

/** Reads [run] of [channel] in order, [buffered] records at a time. */
private class RunReader(private val channel: FileChannel, private val run: SortedRun, buffered: Int) {
    private val buffer = ByteBuffer.allocate(buffered * PendingStreamKeys.RECORD_BYTES).limit(0)
    private var position = run.start

    /** The record last read. */
    var head: ByteArray = ByteArray(0)
        private set

    /** Reads the next record into [head]; false after the last. */
    fun advance(): Boolean {
        if (!buffer.hasRemaining()) {
            if (position == run.end) {
                return false
            }
            fill()
        }
        val record = ByteArray(PendingStreamKeys.RECORD_BYTES)
        buffer.get(record)
        head = record
        return true
    }

    private fun fill() {
        buffer.clear().limit(minOf(buffer.capacity().toLong(), run.end - position).toInt())
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer, position)
            if (read < 0) {
                throw EOFException("it ends at $position, before ${run.end}")
            }
            position += read
        }
        buffer.flip()
    }
}

/**
 * Finds the records that share their 9.x key among records [add] gets in order, naming up to [named] ids of each
 * context. However many share one key, it keeps the first alone.
 */
private class SharedKeys(private val named: Int) {
    private var first: ByteArray? = null
    private var alone = true
    private val found = HashMap<Int, Found>()

    /** What it found of one context, and the last record it named an id by. */
    private class Found {
        var streams = 0L
        var last: ByteArray? = null
        val named = ArrayList<Pair<PendingStream, PendingStream>>()
    }

    fun add(record: ByteArray) {
        val before = first
        if (before == null || !sameStart(before, record, KEY_BYTES)) {
            first = record
            alone = true
            return
        }
        if (alone) {
            alone = false
            share(before, record)
        }
        share(record, before)
    }

    fun byContext(): Map<Int, SharedStreams> =
        found.mapValues { (_, context) -> SharedStreams(context.streams, context.named) }

    private fun share(record: ByteArray, other: ByteArray) {
        val stream = streamOf(record)
        val context = found.getOrPut(stream.context) { Found() }
        context.streams++
        val last = context.last
        // An id's versions come one after another: it is named once, by the first it shares.
        if (context.named.size < named && (last == null || !sameStart(last, record, ID_BYTES))) {
            context.last = record
            context.named.add(stream to streamOf(other))
        }
    }
}
