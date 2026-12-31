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
import java.util.TreeMap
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
 * and no file is opened; past that, each [maxInMemory] of them are a sorted run in a temporary file of [directory],
 * opened by [open], and [shared] merges the runs. A merge reads a few runs ([MAX_FAN_IN]) and writes one, through
 * buffers of [maxInMemory] keys in all; whenever a file has as many, they become one run of the next file, and it is
 * closed. So the runs known and the files open are as many as the keys' logarithm. A key is [RECORD_BYTES] bytes there,
 * a digest and a position: no id and no payload. The files are gone once this is closed, or the process ends.
 *
 * Coroutines may [add] at once; every read and write of a file runs off the run's thread ([blocking]), and one that
 * fails is a [NonRetryableMigrationException] naming [directory]: a full disk is the machine's, which no retry ends.
 */
internal class PendingStreamKeys(
    private val maxInMemory: Int = MAX_IN_MEMORY,
    private val directory: Path = Path.of(System.getProperty("java.io.tmpdir")),
    private val open: (Path) -> FileChannel = ::openTemporary,
) : Closeable {
    init {
        require(maxInMemory in 2..Int.MAX_VALUE / RECORD_BYTES) {
            "2 to ${Int.MAX_VALUE / RECORD_BYTES} keys are held in memory, not $maxInMemory."
        }
    }

    /** How many keys of [maxInMemory] a run is written through, a merge reading through the rest; at 0, one by one. */
    private val writeSlots = minOf(WRITTEN_KEYS, maxOf(1, maxInMemory / 4), maxInMemory - 2)
    private val readSlots = maxInMemory - writeSlots

    /** The most runs a merge reads, and as many as a level is merged into the next at. */
    private val fanIn = minOf(readSlots, MAX_FAN_IN)
    private val mutex = Mutex()
    private val held = ArrayList<ByteArray>()

    /** The files by level, each with fewer than [fanIn] runs: [held] sorted at level 0, then [fanIn] of the one below. */
    private val levels = TreeMap<Int, RunFile>()

    /**
     * Adds [streams], each with its 9.x key, which 9.x would hold among those of the aggregates named [aggregateName];
     * [proceed] is asked during a merge, as [shared] asks it.
     */
    suspend fun add(
        aggregateName: String,
        streams: List<Pair<NineXStreamKey, PendingStream>>,
        proceed: () -> Unit = {},
    ): Unit = mutex.withLock {
        streams.forEach { (key, stream) ->
            if (held.size == maxInMemory) {
                onFiles(proceed, ::spill)
            }
            held.add(recordOf(aggregateName, key, stream))
        }
    }

    /**
     * The streams added that share their key with another, by the number of their context, up to [named] ids named in
     * each: the same ones, in the same order, on every run. [proceed] is asked before the first key of a merge and every
     * [PROCEED_KEYS] keys, and ends the search by throwing.
     */
    suspend fun shared(named: Int, proceed: () -> Unit): Map<Int, SharedStreams> = mutex.withLock {
        onFiles(proceed) { goOn ->
            if (levels.isNotEmpty() && held.isNotEmpty()) {
                spill(goOn)
            }
            while (levels.values.sumOf { it.runs.size } >= fanIn) {
                raise(levels.firstKey(), goOn)
            }
            held.sortWith(BY_BYTES)
            val sorted = if (levels.isEmpty()) asked(held.asSequence(), goOn) else merged(levels.values, goOn)
            SharedKeys(named).also { sorted.forEach(it::add) }.byContext()
        }
    }

    /** Closes every file, which deletes it, whether or not another fails to close. */
    override fun close() {
        val failures = levels.values.mapNotNull { file ->
            runCatching { onFile { file.channel.close() } }.exceptionOrNull()
        }
        levels.clear()
        failures.reduceOrNull { first, other -> first.apply { addSuppressed(other) } }?.let { throw it }
    }

    /** Sorts the keys held into a run of level 0, then merges each level that is full into the next. */
    private fun spill(goOn: () -> Unit) {
        held.sortWith(BY_BYTES)
        append(0, held.asSequence())
        held.clear()
        var level = 0
        while (levels.getValue(level).runs.size == fanIn) {
            raise(level++, goOn)
        }
    }

    /** Merges the runs of [level] into one of the next, and closes their file. */
    private fun raise(level: Int, goOn: () -> Unit) {
        val file = levels.getValue(level)
        append(level + 1, merged(listOf(file), goOn))
        levels.remove(level)
        file.channel.close()
    }

    /** Appends [records], in order, to the file of [level] as a run of its own. */
    private fun append(level: Int, records: Sequence<ByteArray>) {
        val file = levels.getOrPut(level) {
            RunFile(open(directory.resolve("wow-migrate-export-${UUID.randomUUID()}.tmp")))
        }
        val start = file.runs.lastOrNull()?.end ?: 0L
        var end = start
        val buffer = ByteBuffer.allocate(writeSlots * RECORD_BYTES)
        fun write(keys: ByteBuffer) {
            while (keys.hasRemaining()) {
                end += file.channel.write(keys, end)
            }
            keys.clear()
        }
        records.forEach { record ->
            if (!buffer.hasRemaining()) {
                write(buffer.flip())
            }
            if (writeSlots == 0) write(ByteBuffer.wrap(record)) else buffer.put(record)
        }
        write(buffer.flip())
        file.runs.add(SortedRun(start, end))
    }

    /** The records of the runs of [files], [fanIn] at most, in order. */
    private fun merged(files: Collection<RunFile>, goOn: () -> Unit): Sequence<ByteArray> {
        val readers = files.flatMap { file -> file.runs.map { RunReader(file.channel, it, readSlots / fanIn) } }
            .filterTo(PriorityQueue()) { it.ready() }
        val records = generateSequence {
            readers.poll()?.let { reader -> reader.next().also { if (reader.ready()) readers.add(reader) } }
        }
        return asked(records, goOn)
    }

    /** [records], [goOn] asked before the first and every [PROCEED_KEYS] of them. */
    private fun asked(records: Sequence<ByteArray>, goOn: () -> Unit): Sequence<ByteArray> {
        var read = 0L
        return records.onEach { if (read++ % PROCEED_KEYS == 0L) goOn() }
    }

    /** Runs [work] off the run's thread, given what ends it by throwing: the caller's cancellation, or [proceed]. */
    private suspend fun <T> onFiles(proceed: () -> Unit, work: (goOn: () -> Unit) -> T): T {
        val caller = currentCoroutineContext()
        return blocking {
            onFile {
                work {
                    caller.ensureActive()
                    proceed()
                }
            }
        }
    }

    private inline fun <T> onFile(work: () -> T): T = try {
        work()
    } catch (failure: IOException) {
        val reason = failure.message ?: failure.javaClass.simpleName
        throw NonRetryableMigrationException(
            "The export's scan sorts the keys of more than $maxInMemory pending streams in temporary files of " +
                "$directory, $RECORD_BYTES bytes each, and could not use them ($reason): free room there, or name " +
                "another directory with -Djava.io.tmpdir=<directory>, then export again.",
            failure,
        )
    }

    companion object {
        /** The most keys held in memory. */
        const val MAX_IN_MEMORY = 1 shl 18

        /** The most runs one merge reads. */
        const val MAX_FAN_IN = 16

        /** How many keys a merge reads between two asks of whether to go on. */
        const val PROCEED_KEYS = 1 shl 16

        /** A key and its stream: the id's digest, the version, then the context, the partition and the sequence. */
        const val RECORD_BYTES = 52

        /** The most keys written to a file at once. */
        private const val WRITTEN_KEYS = 1 shl 10
    }
}

/** The bytes of a record that are its id's digest; two of one id share them. */
private const val ID_BYTES = 32

/** The bytes of a record that are its 9.x key, the id's digest and the version; two that 9.x holds one of share them. */
private const val KEY_BYTES = ID_BYTES + Int.SIZE_BYTES

/** Records in the order of their fields, each of them non-negative and written big-endian. */
private val BY_BYTES: Comparator<ByteArray> = Comparator { left, right -> Arrays.compareUnsigned(left, right) }

/** Opens [file], a new one that is deleted when it is closed. */
private fun openTemporary(file: Path): FileChannel = FileChannel.open(
    file,
    StandardOpenOption.CREATE_NEW,
    StandardOpenOption.READ,
    StandardOpenOption.WRITE,
    StandardOpenOption.DELETE_ON_CLOSE,
)

/**
 * [stream] at [key] as its record. The name, its length first, and the id are digested by their UTF-16 units, so no two
 * ids are read as one text, nor one of two names.
 */
private fun recordOf(aggregateName: String, key: NineXStreamKey, stream: PendingStream): ByteArray {
    val id = "${aggregateName.length}:$aggregateName\u0000${key.aggregateId}"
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

/** Records in order in a file, from [start] to [end], exclusive. */
private class SortedRun(val start: Long, val end: Long)

/** The temporary file [channel] and its runs, one after another. */
private class RunFile(val channel: FileChannel) {
    val runs = ArrayList<SortedRun>()
}

/** Reads [run] of [channel] in order, [buffered] records at a time and no other held; ordered by the one it is at. */
private class RunReader(private val channel: FileChannel, private val run: SortedRun, buffered: Int) :
    Comparable<RunReader> {
    private val buffer = ByteBuffer.allocate(buffered * PendingStreamKeys.RECORD_BYTES).limit(0)
    private var position = run.start

    /** Whether it is at a record, read if need be; false after the last. */
    fun ready(): Boolean {
        if (!buffer.hasRemaining() && position < run.end) {
            fill()
        }
        return buffer.hasRemaining()
    }

    /** The record it is at, which it passes. */
    fun next(): ByteArray = ByteArray(PendingStreamKeys.RECORD_BYTES).also(buffer::get)

    override fun compareTo(other: RunReader): Int {
        val (at, others) = buffer.position() to other.buffer.position()
        val bytes = PendingStreamKeys.RECORD_BYTES
        return Arrays.compareUnsigned(buffer.array(), at, at + bytes, other.buffer.array(), others, others + bytes)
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
