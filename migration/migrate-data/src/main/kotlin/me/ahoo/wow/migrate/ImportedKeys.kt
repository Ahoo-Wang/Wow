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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.reservation.ReservationScope
import tools.jackson.core.JacksonException
import java.io.BufferedReader
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * A key of the 9.x `PrepareKey` [name] that the reservation import confirmed in V10: [key] in the
 * scope ([context] and [aggregate], the owner's type, [tenantId], [namespace]) for the instance ([ownerTenantId],
 * [ownerId]) of that type. The [key] is 9.x's own text, by which a later import asks 9.x for it again; V10 stores its
 * [digest] alone. The V10 reservation store keeps no origin, so the import records what it confirmed here, and a later
 * import releases what 9.x has released or given to another owner since, and nothing V10 took itself.
 */
internal data class ImportedKey(
    val name: String,
    val context: String,
    val tenantId: String,
    val namespace: String,
    val key: String,
    val aggregate: String,
    val ownerTenantId: String,
    val ownerId: String,
) {
    /** The scope the key is unique in: its owner's aggregate type, tenant and namespace. */
    fun scope(): ReservationScope = ReservationScope.of(AggregateType(context, aggregate), tenantId, namespace)

    fun owner(): AggregateRef = AggregateType(context, aggregate).ref(ownerTenantId, ownerId)

    /** The digest V10 stores the key as, in its [scope]. */
    fun digest(): String = scope().digestOf(key)

    override fun toString(): String = "$name/$key of ${owner()} ($tenantId/$namespace)"

    companion object {
        /** The key [text] holds, [what] it is, read strictly ([MigrationJson.stored]). */
        fun read(text: String, what: String): ImportedKey = MigrationJson.stored(text, ImportedKey::class.java, what)

        fun of(name: String, key: String, scope: ReservationScope, owner: AggregateRef): ImportedKey =
            ImportedKey(
                name,
                scope.type.context,
                scope.tenantId,
                scope.namespace,
                key,
                owner.type.name,
                owner.tenantId,
                owner.id
            )
    }
}

/**
 * The last keys seen, at most [capacity], to tell a key recorded again from a new one without holding every recorded
 * key (#9851): the record repeats a key only where a run walked a page again after it stopped, the last page or two it
 * recorded, so a window of a few pages finds every repeat a run makes, and memory follows the page, not the estate.
 */
internal class RecentKeys(private val capacity: Long) {
    init {
        require(capacity >= 1L) { "A window holds at least one key." }
    }

    // In access order: a key added again is the newest.
    private val keys = object : LinkedHashMap<ImportedKey, Unit>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ImportedKey, Unit>?): Boolean =
            size.toLong() > capacity
    }

    /** How many keys the window holds: never more than its capacity. */
    val size: Int get() = keys.size

    /** Whether [key] is not in the window; it is the newest in it from now on, the oldest dropped past [capacity]. */
    fun add(key: ImportedKey): Boolean = keys.put(key, Unit) == null

    companion object {
        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f

        /** The pages a run may walk again after it stopped, and some to spare. */
        private const val PAGES = 3

        /**
         * A window of [PAGES] pages of [pageSize] keys, counted as a `Long`: a checkpoint of an earlier version may hold
         * a page size whose pages overflow an `Int`.
         */
        fun ofPages(pageSize: Int): RecentKeys {
            require(pageSize >= 1) { "A page holds at least one key." }
            return RecentKeys(pageSize.toLong() * PAGES)
        }
    }
}

/** The keys the reservation import confirmed in V10 ([ImportedKey]), kept beside the checkpoints. */
internal interface ImportedKeys {
    /** Records [keys], before they are confirmed, so a key the import confirms is never unrecorded. */
    suspend fun add(keys: List<ImportedKey>)

    /** Calls [action] with each recorded key of the `PrepareKey` [name], in the order they were recorded. */
    suspend fun forEach(name: String, action: suspend (ImportedKey) -> Unit)

    /** Keeps the recorded keys of [name] for which [keep] is true, and every key of other names. */
    suspend fun retain(name: String, keep: suspend (ImportedKey) -> Boolean)

    /** Forgets every recorded key: they were confirmed in another target than this run's (#9850). */
    suspend fun clear()
}

/** In memory: a dry run's, which records nothing it would keep, and the tests'. */
internal class InMemoryImportedKeys : ImportedKeys {
    private val keys = mutableListOf<ImportedKey>()

    val all: List<ImportedKey> get() = synchronized(keys) { keys.toList() }

    override suspend fun add(keys: List<ImportedKey>) {
        synchronized(this.keys) { this.keys += keys }
    }

    override suspend fun forEach(name: String, action: suspend (ImportedKey) -> Unit) {
        all.filter { it.name == name }.forEach { action(it) }
    }

    override suspend fun retain(name: String, keep: suspend (ImportedKey) -> Boolean) {
        val kept = all.filter { it.name != name || keep(it) }
        synchronized(keys) {
            keys.clear()
            keys += kept
        }
    }

    override suspend fun clear() {
        synchronized(keys) { keys.clear() }
    }
}

/**
 * JSON lines at [path]: first the file's format mark, `{"format":1}` ([FORMAT]), then one key a line, each ended by a
 * line break: a line without one is the last, cut short by a run that stopped while appending it, and its keys were
 * never confirmed. A file whose first line is not the mark of this format refuses the run, and every line is read
 * strictly ([ImportedKey.read]), so an older tool never rewrites a newer one's keys without what it does not know. [add] first cuts that line off, then appends and
 * syncs before the keys are confirmed; the first [add] of the instance, and one that creates the file, also forces
 * the record's name into its directory ([DurableFiles.named]): a run that created it may have stopped before the
 * force, and a record removed since the first is created again. A read passes over a cut line; any other line that is not a key fails the read. [retain]
 * replaces the file with the kept keys through [files] ([DurableFiles]), forced to the disk before and after the
 * move, so a run or a machine stopped mid-write leaves the last one whole. Every file call runs off the run's own
 * thread, and what a read or [retain] opens is closed however the run ends ([blockingUse]).
 */
internal class FileImportedKeys(
    private val path: Path,
    private val files: DurableFiles = DurableFiles(),
    /** Opens the record for a read. */
    private val reader: (Path) -> BufferedReader = Files::newBufferedReader,
) : ImportedKeys {
    /** Whether this instance has forced the record's name into its directory: once, before it first confirms keys. */
    @Volatile
    private var named = false

    override suspend fun add(keys: List<ImportedKey>) {
        if (keys.isEmpty()) {
            return
        }
        val text = keys.joinToString("") { WowJson.mapper.writeValueAsString(it) + LINE_BREAK }
        blocking {
            val created = !Files.exists(path)
            FileChannel.open(
                path,
                StandardOpenOption.CREATE,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
                StandardOpenOption.DSYNC,
            ).use { channel ->
                var at = wholeLength(channel)
                channel.truncate(at)
                // A file without a whole line starts with its format mark.
                val lines = ByteBuffer.wrap(((if (at == 0L) MARK else "") + text).toByteArray(Charsets.UTF_8))
                while (lines.hasRemaining()) {
                    at += channel.write(lines, at)
                }
            }
            if (!named || created) {
                // Its lines are synced, and its name is durable once the directory is: a crash between the two
                // would leave keys confirmed that no record names. A run that created the file and stopped before
                // the force left the name unforced, so the first add of a run forces it, whoever created the file;
                // and one that creates it again, after it was removed, forces the new name.
                files.named(path)
                named = true
            }
        }
    }

    override suspend fun forEach(name: String, action: suspend (ImportedKey) -> Unit) {
        read { key -> if (key.name == name) action(key) }
    }

    override suspend fun retain(name: String, keep: suspend (ImportedKey) -> Boolean) {
        blockingUse({ if (Files.exists(path)) files.replacing(path) else null }) { replacement ->
            replacement ?: return@blockingUse
            // [keep] suspends, reading V10, so the loop is not one blocking call: the kept lines go to the file a
            // chunk at a time, each chunk written off the run's thread.
            val kept = StringBuilder(MARK)
            read { key ->
                if (key.name != name || keep(key)) {
                    kept.append(WowJson.mapper.writeValueAsString(key)).append(LINE_BREAK)
                    if (kept.length >= WRITE_CHUNK) {
                        val chunk = kept.toString()
                        kept.setLength(0)
                        blocking { replacement.writer.write(chunk) }
                    }
                }
            }
            blocking {
                replacement.writer.write(kept.toString())
                replacement.commit()
            }
        }
    }

    /** Replaces the record, when there is one, with its format mark alone, as [retain] replaces it. */
    override suspend fun clear() {
        blockingUse({ if (Files.exists(path)) files.replacing(path) else null }) { replacement ->
            replacement ?: return@blockingUse
            blocking {
                replacement.writer.write(MARK)
                replacement.commit()
            }
        }
    }

    private suspend fun read(action: suspend (ImportedKey) -> Unit) {
        val cut = blocking {
            if (Files.exists(path)) {
                FileChannel.open(path, StandardOpenOption.READ).use { wholeLength(it) < it.size() }
            } else {
                null
            }
        } ?: return
        blockingUse({ reader(path) }) { reader ->
            var line = blocking { reader.readLine() }
            var number = 0
            while (line != null) {
                number++
                val next = blocking { reader.readLine() }
                if (next == null && cut) {
                    return@blockingUse
                }
                if (number == 1) {
                    requireMark(line)
                } else {
                    action(keyOf(line, number))
                }
                line = next
            }
        }
    }

    /** Refuses a file whose first line, [line], is not the mark of the format this tool reads. */
    private fun requireMark(line: String) {
        val format = try {
            MigrationJson.strict.readValue(line, Mark::class.java).format
        } catch (_: JacksonException) {
            null
        }
        if (format != FORMAT) {
            throw MigrationException(
                "$path does not start with the format mark $MARK_TEXT this version of migrate-data reads" +
                    (format?.let { ": it is of format $it, a newer version's; run that version" } ?: "") + ".",
            )
        }
    }

    /** The key line [number], [line], holds. */
    private fun keyOf(line: String, number: Int): ImportedKey = ImportedKey.read(line, "Line $number of $path")

    /** A file's first line: its [format]. */
    private data class Mark(val format: Int)

    companion object {
        /** The format of the file's lines, which its first line marks. */
        const val FORMAT: Int = 1

        private const val MARK_TEXT = "{\"format\":$FORMAT}"
        private const val MARK = "$MARK_TEXT\n"

        private const val LINE_BREAK = "\n"

        /** The characters [retain] gathers before it writes them, about what the writer's 8 KiB byte buffer holds. */
        private const val WRITE_CHUNK = 8192
        private const val TAIL_CHUNK = 4096
        private const val LINE_BREAK_BYTE = '\n'.code.toByte()

        /** The length of [channel]'s whole lines: up to and with its last line break, 0 when it has none. */
        private fun wholeLength(channel: FileChannel): Long {
            val chunk = ByteBuffer.allocate(TAIL_CHUNK)
            var end = channel.size()
            while (end > 0) {
                val start = maxOf(0L, end - TAIL_CHUNK)
                chunk.clear().limit((end - start).toInt())
                while (chunk.hasRemaining()) {
                    if (channel.read(chunk, start + chunk.position()) < 0) {
                        break
                    }
                }
                for (index in chunk.position() - 1 downTo 0) {
                    if (chunk.get(index) == LINE_BREAK_BYTE) {
                        return start + index + 1
                    }
                }
                end = start
            }
            return 0
        }
    }
}
