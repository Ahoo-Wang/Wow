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

import com.fasterxml.jackson.annotation.JsonInclude
import me.ahoo.wow.spi.json.WowJson
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Where the import of one 9.x aggregate stands, so a stopped run resumes:
 *
 * - [startedAt] is when its full import first started, by the tool's clock: the tail scans from there, less its
 *   look-back window, so nothing committed while the full import ran is missed;
 * - [ranges] are the ranges of ids the full import walks at once ([ImportOptions.readParallelism]), chosen when it
 *   first starts and kept until it completes, each with where it stands; [completed] is set once every range is;
 * - [tailedTo] is the latest commit time the tail has read, no later than its last pass started, and [tailedAt] when
 *   that pass ended, by the tool's clock: the final pass (`import --final`) takes the tail as continuous only when that
 *   pass is recent.
 *
 * Resuming repeats, in each range, at most the pages of instances the import had in flight (two, and the one it had
 * read ahead), whose streams the import finds already in the log and skips.
 */
internal data class AggregateCheckpoint(
    val startedAt: Long,
    val completed: Boolean = false,
    val tailedTo: Long? = null,
    val tailedAt: Long? = null,
    val ranges: List<RangeCheckpoint>? = null,
) {
    /**
     * The commit time up to which every stream 9.x committed was read, but for the look-back: [tailedTo], or [startedAt]
     * where no tail ran, or where [tailedTo] is later than [tailedAt]. An earlier version's tail recorded it so once it
     * had read a stream stamped ahead of its clock, and may have read nothing 9.x committed since (#10688).
     */
    fun tailFrom(): Long = tailedTo?.takeIf { it <= (tailedAt ?: it) } ?: startedAt

    /** This checkpoint with its range [index] moved to [range]. */
    fun withRange(index: Int, range: RangeCheckpoint): AggregateCheckpoint =
        copy(ranges = ranges!!.toMutableList().also { it[index] = range })
}

/**
 * Where one range of the full import's walk stands ([AggregateCheckpoint.ranges]): the ids from [from] to [until]
 * ([IdRange]), [after] the last instance of it whose streams are all imported, [completed] set once every one is.
 */
internal data class RangeCheckpoint(
    val from: String? = null,
    val until: String? = null,
    val after: NineXAggregateId? = null,
    val completed: Boolean = false,
) {
    val range: IdRange get() = IdRange(from, until)
}

/**
 * Where the state comparison of one 9.x aggregate stands (`compare`): [after] is the last instance whose 9.x snapshot
 * was compared, in snapshot order, [completed] is set once every one is, and the counts are those of every run since
 * it started, so a resumed comparison reports, and exits on, the differences an earlier run found. [sample] is the
 * percentage of the instances it compares; another sample starts it over.
 *
 * What a comparison again ([StateComparison]) compares since: [since], where the full comparison started, or the last
 * comparison again; and [differs], the instances found differing, by 9.x aggregate id, each with its kinds of
 * difference, null once more than [StateComparison.MAX_RECORDED] did. [again] is where a comparison again stopped
 * half-way stands, null once it completed.
 *
 * [failed] counts the instances that failed ([orFailed]: a 9.x snapshot that does not read, a V10 state that does not
 * rebuild, or a state that does not compare), which were not compared, and [failedInstances] names them by 9.x
 * aggregate id, a comparison again comparing them again; it is null once more than [StateComparison.MAX_RECORDED]
 * failed, too many to record, or one whose id the target cannot hold ([ImportCheckpoints.withoutNul]), and the next
 * comparison then compares in full.
 */
internal data class CompareCheckpoint(
    val since: ComparisonStart,
    val sample: Int = 100,
    val after: NineXAggregateId? = null,
    val completed: Boolean = false,
    val snapshots: Long = 0,
    val compared: Long = 0,
    val differing: Long = 0,
    val kinds: Map<String, Long> = emptyMap(),
    val differs: Map<String, List<String>>? = null,
    val failed: Long = 0,
    val failedInstances: List<String>? = emptyList(),
    val again: AgainCheckpoint? = null,
)

/**
 * Where a comparison again ([StateComparison]) stopped half-way stands: it started at [start], which the next one
 * compares again from once it completes; it compares the changed instances in id order, and has compared those up to
 * [after], [recompared] of them; [differs] and [failed] are the instances differing and failing as it stands, those of
 * the last comparison it has not compared yet included.
 */
internal data class AgainCheckpoint(
    val start: ComparisonStart,
    val after: String? = null,
    val recompared: Long = 0,
    val differs: Map<String, List<String>> = emptyMap(),
    val failed: List<String> = emptyList(),
) {
    /** Whether where it stands can be recorded: few enough differ and fail, and no id among those holds U+0000. */
    fun recordable(): Boolean = differs.size <= StateComparison.MAX_RECORDED &&
        failed.size <= StateComparison.MAX_RECORDED && failed.none { NineXBson.NUL in it }
}

/**
 * Where a comparison started ([CompareCheckpoint.since]): [heads], where the V10 log had settled by partition (its
 * frontiers, #8429); [at], the
 * tool's clock; and the [fingerprint] of what its result depends on ([ComparisonFingerprint]).
 */
internal data class ComparisonStart(val heads: Map<Int, Long>, val at: Long, val fingerprint: String)

/**
 * Where the snapshot writing of one 9.x aggregate stands (`snapshot`, `import --snapshots`): [after] is the last
 * instance the walk went past, in the import's id order, and [completed] is set once it has gone past every one,
 * whether or not each snapshot was written. [heads] is where the V10 log had settled, by partition: its frontiers when
 * the walk started (#8429), or the heads the last catch-up of a completed walk read through. What the log holds after
 * them is what a catch-up writes.
 *
 * [failed] counts the instances whose snapshot could not be written, and [failedInstances] names them, the next run
 * writing them first ([SnapshotWriter]); it is null once more than [SnapshotWriter.MAX_FAILED] failed, too many to
 * record, or one whose id the target cannot hold ([ImportCheckpoints.withoutNul]), and the next run then walks every instance again from the same [heads].
 *
 * [fingerprint] records the snapshot fingerprint ([ComparisonFingerprint.forSnapshots]) under which snapshots were
 * written, null in checkpoints written by earlier versions; when it changes on a later run, the matching snapshot
 * table is reclaimed at a higher epoch so V10 re-derives earlier snapshots (#11482).
 */
internal data class SnapshotCheckpoint(
    val heads: Map<Int, Long>,
    val after: NineXAggregateId? = null,
    val completed: Boolean = false,
    val written: Long = 0,
    val skipped: Long = 0,
    val failed: Long = 0,
    val failedInstances: List<NineXAggregateId>? = emptyList(),
    // Left out while unknown, so earlier checkpoint files keep their shape until a run records its fingerprint (#11482).
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val fingerprint: String? = null,
)

/**
 * Where the check of one 9.x aggregate's import stands ([ImportCoverage]): the log held every stream 9.x committed
 * since the full import started, up to [checkedTo], a commit time. It is the comparison's own entry, apart from the
 * import's, which the tail rewrites at each pass.
 */
internal data class CoverageCheckpoint(val checkedTo: Long)

/**
 * Where the reservation import of one 9.x `PrepareKey` stands ([ReservationImporter]): [after] is the last key
 * imported or skipped, in key order, [completed] is set once every key is, and the counts are those of every run
 * since it started; [released] counts the imported keys released before the walk started, 9.x no longer confirming
 * them to their owner. [pageSize] is the largest page size a run of the walk took, null in a checkpoint an earlier
 * version wrote: a resume with another finds the keys the interrupted page recorded by the larger of the two (#9851).
 */
internal data class ReservationCheckpoint(
    val after: String? = null,
    val completed: Boolean = false,
    val imported: Long = 0,
    val already: Long = 0,
    val pending: Long = 0,
    val expired: Long = 0,
    val unresolved: Long = 0,
    val released: Long = 0,
    // Left out while unknown, so a checkpoint an earlier version wrote keeps its shape until a walk starts or resumes.
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val pageSize: Int? = null,
)

/**
 * Where the import of the 9.x compensation service's unresolved executions stands ([CompensationImporter]): [after]
 * is the last execution imported or reported, in id order, [completed] is set once every one is, and the counts are
 * those of every run since it started; [resolved] counts the imported entries resolved before the walk started,
 * their executions no longer unresolved in 9.x, and [restated] those brought up to their executions' state in 9.x.
 */
internal data class CompensationCheckpoint(
    val after: String? = null,
    val completed: Boolean = false,
    val imported: Long = 0,
    val already: Long = 0,
    val unresolved: Long = 0,
    val others: Long = 0,
    val resolved: Long = 0,
    val restated: Long = 0,
)

/**
 * Where the rollback export of one V10 context stands ([EventStreamExporter]): [partitions] holds the
 * last log sequence exported of each partition, and the counts are those of every run since it started.
 */
internal data class ExportCheckpoint(
    val partitions: Map<Int, Long> = emptyMap(),
    val exported: Long = 0,
    val already: Long = 0,
)

/**
 * The checkpoints of a migration, by 9.x aggregate (`contextName.aggregateName`), in format [format]: the import's
 * ([aggregates]), the state comparison's ([compared]), the snapshot writing's ([snapshots]) and the import check's
 * ([coverage]); and the reservation import's by 9.x `PrepareKey` name ([reservations]); and the compensation import's
 * ([compensation]); and the rollback export's by V10 context ([exports]). [stores] names the 9.x source and the V10
 * target they were made against ([StoreIdentities]), null in checkpoints an earlier version wrote, which a run adopts
 * ([StoreCheckedCheckpoints]). It is read strictly ([read]): a property this version does not know, a newer version's,
 * refuses the run rather than being dropped when the file is written again, and so do checkpoints that name no
 * [format]. A migration starts from [EMPTY].
 */
internal data class ImportCheckpoints(
    val format: Int,
    val aggregates: Map<String, AggregateCheckpoint> = emptyMap(),
    val compared: Map<String, CompareCheckpoint> = emptyMap(),
    val snapshots: Map<String, SnapshotCheckpoint> = emptyMap(),
    val reservations: Map<String, ReservationCheckpoint> = emptyMap(),
    val compensation: CompensationCheckpoint? = null,
    val exports: Map<String, ExportCheckpoint> = emptyMap(),
    val coverage: Map<String, CoverageCheckpoint> = emptyMap(),
    // Left out while unknown, so the checkpoints change shape only once they name the stores.
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val stores: StoreIdentities? = null,
) {
    init {
        require(format == FORMAT) { "Checkpoint format $format is not supported; this tool reads format $FORMAT." }
    }

    fun of(aggregate: NineXAggregate): AggregateCheckpoint? = aggregates[aggregate.toString()]

    fun with(aggregate: NineXAggregate, checkpoint: AggregateCheckpoint): ImportCheckpoints =
        copy(aggregates = aggregates + (aggregate.toString() to checkpoint))

    fun comparisonOf(aggregate: NineXAggregate): CompareCheckpoint? = compared[aggregate.toString()]

    fun with(aggregate: NineXAggregate, checkpoint: CompareCheckpoint): ImportCheckpoints =
        copy(compared = compared + (aggregate.toString() to checkpoint))

    fun snapshotsOf(aggregate: NineXAggregate): SnapshotCheckpoint? = snapshots[aggregate.toString()]

    fun coverageOf(aggregate: NineXAggregate): CoverageCheckpoint? = coverage[aggregate.toString()]

    fun with(aggregate: NineXAggregate, checkpoint: CoverageCheckpoint): ImportCheckpoints =
        copy(coverage = coverage + (aggregate.toString() to checkpoint))

    fun with(aggregate: NineXAggregate, checkpoint: SnapshotCheckpoint): ImportCheckpoints =
        copy(snapshots = snapshots + (aggregate.toString() to checkpoint))

    fun reservationsOf(name: String): ReservationCheckpoint? = reservations[name]

    fun with(name: String, checkpoint: ReservationCheckpoint): ImportCheckpoints =
        copy(reservations = reservations + (name to checkpoint))

    fun with(checkpoint: CompensationCheckpoint): ImportCheckpoints = copy(compensation = checkpoint)

    fun exportOf(context: String): ExportCheckpoint? = exports[context]

    fun withExport(context: String, checkpoint: ExportCheckpoint): ImportCheckpoints =
        copy(exports = exports + (context to checkpoint))

    /**
     * These checkpoints with no text holding U+0000, as a PostgreSQL target records them, whose `jsonb` takes none: an
     * id or a key of 9.x's may hold one, and a walk stands at it whether or not it imported it.
     *
     * - A position is cut before the character ([cut]). That is a position no later in every order a walk reads in, so
     *   a resume skips nothing: it repeats what lies between the two, the ids and keys that begin alike and hold the
     *   character, and the later tenants of the id it was cut to, and goes on once its run gets past them. The counts
     *   kept beside the position take in what is repeated, so a run resumed there counts it again.
     * - Failed instances one of which holds it are recorded as too many are, null, so the next run walks every instance.
     *   A comparison again records no page with one ([AgainCheckpoint.recordable]).
     */
    fun withoutNul(): ImportCheckpoints = copy(
        aggregates = aggregates.mapValues { (_, at) ->
            at.copy(ranges = at.ranges?.map { it.copy(after = it.after?.cut()) })
        },
        compared = compared.mapValues { (_, at) ->
            at.copy(
                after = at.after?.cut(),
                failedInstances = at.failedInstances?.takeIf { ids -> ids.none { it != it.cut() } },
                again = at.again?.let { it.copy(after = it.after?.cut()) },
            )
        },
        snapshots = snapshots.mapValues { (_, at) ->
            at.copy(
                after = at.after?.cut(),
                failedInstances = at.failedInstances?.takeIf { ids -> ids.none { it != it.cut() } },
            )
        },
        reservations = reservations.mapValues { (_, at) -> at.copy(after = at.after?.cut()) },
        compensation = compensation?.let { it.copy(after = it.after?.cut()) },
    )

    companion object {
        const val FORMAT: Int = 1

        /** The checkpoints of a migration that has not started, at [FORMAT]. */
        val EMPTY: ImportCheckpoints = ImportCheckpoints(FORMAT)

        /** The checkpoints [text] holds, [what] they are, read strictly ([MigrationJson.stored]). */
        fun read(text: String, what: String): ImportCheckpoints =
            MigrationJson.stored(text, ImportCheckpoints::class.java, what)
    }
}

/** This id or key before its first U+0000; itself when it holds none. */
internal fun String.cut(): String = substringBefore(NineXBson.NUL)

private fun NineXAggregateId.cut(): NineXAggregateId = NineXAggregateId(id.cut(), tenantId.cut())

/**
 * The stores a migration's checkpoints were made against (#9850): the 9.x [source], the MongoDB UUID of each of its
 * collections the checkpoints were made from (the mapped aggregates' event stream collections, and the compensation's
 * executions when the configuration names them), by collection name, which a copy restored without them does not keep;
 * and the V10 [target], a random id written once into the target's checkpoint table ([CheckpointTable.identity]).
 * Neither depends on an address, so the same stores reached under another host name are the same.
 */
internal data class StoreIdentities(val source: Map<String, String>, val target: String) {
    companion object {
        /** The identities of the collections [found] (null for one that does not exist) and of [target]. */
        fun of(found: Map<String, String?>, target: String): StoreIdentities =
            StoreIdentities(found.mapNotNull { (name, uuid) -> uuid?.let { name to it } }.toMap().toSortedMap(), target)
    }
}

/**
 * The checkpoints [inner] keeps, held to the stores of this run (#9850): the 9.x collections it [found], each with
 * its UUID or null when it does not exist, and the V10 [target]. A run against other stores than those they were made
 * against would resume from progress that is not that store's (an import completed against another target imports
 * nothing and reports done). The checkpoints are another store's when their target differs, or when a collection they
 * recorded that this run reads has another UUID or is gone; a collection this run reads that they do not record (a
 * mapped aggregate's first stream, a compensation section or an aggregate added to the map) is recorded, and a recorded
 * one this run does not read (an aggregate taken out of the map) is kept as recorded. [admit] settles them once, before
 * the run reads them:
 *
 * - checkpoints that name no stores (an earlier version's, or none yet) are adopted, [report]ed when they hold
 *   progress, and record this run's;
 * - checkpoints made against other stores are refused, naming the collections that differ, `--restart` and a new
 *   checkpoint, unless the run is a [restart]: then they start over, every entry dropped, recording this run's stores;
 *   and when the target differs, the [keys] the reservation import recorded are forgotten too, confirmed in another
 *   target than this run's (those of the same target, against another source, stay: the walk from the first brings
 *   them to this source).
 *
 * Every later read and write is refused too once the checkpoints name other stores: another run started them over
 * against its own meanwhile.
 */
internal class StoreCheckedCheckpoints(
    private val inner: CheckpointRepository,
    private val found: Map<String, String?>,
    private val target: String,
    private val where: String,
    private val restart: Boolean,
    private val report: (String) -> Unit,
    private val keys: ImportedKeys? = null,
) : CheckpointRepository {
    private val stores = StoreIdentities.of(found, target)

    suspend fun admit(): StoreCheckedCheckpoints = apply {
        // Forgotten before the checkpoints name this run's stores: a run stopped between the two finds them still
        // naming the other target, and forgets them again.
        val recorded = inner.load().stores
        if (restart && recorded != null && recorded.target != target) {
            keys?.clear()
        }
        var adopted = false
        var restartedFrom: StoreIdentities? = null
        inner.update { stored ->
            adopted = false
            restartedFrom = null
            val made = stored.stores
            when {
                made == null -> stored.copy(stores = stores).also { adopted = stored != ImportCheckpoints.EMPTY }
                differences(made, admitting = true).isEmpty() -> stored.copy(stores = recording(made))
                restart -> {
                    restartedFrom = made
                    ImportCheckpoints.EMPTY.copy(stores = stores)
                }
                else -> throw refusal(made, admitting = true)
            }
        }
        if (adopted) {
            report(
                "WARNING $where name no stores (an earlier version of the tool wrote them): they are taken as made " +
                    "against this run's 9.x source and V10 target, and record them from now on.",
            )
        }
        if (restartedFrom != null) {
            report(
                "$where were made against other stores: --restart starts them over against this run's, every " +
                    "command's progress dropped.",
            )
        }
    }

    override suspend fun load(): ImportCheckpoints = checked(inner.load())

    override suspend fun save(checkpoints: ImportCheckpoints) {
        update { checkpoints }
    }

    override suspend fun update(change: (ImportCheckpoints) -> ImportCheckpoints): ImportCheckpoints =
        inner.update { stored -> change(checked(stored)).copy(stores = stored.stores?.let(::recording) ?: stores) }

    private fun checked(checkpoints: ImportCheckpoints): ImportCheckpoints {
        val recorded = checkpoints.stores
        if (recorded != null && differences(recorded, admitting = false).isNotEmpty()) {
            throw refusal(recorded, admitting = false)
        }
        return checkpoints
    }

    /** [recorded] with the collections this run found that it does not record yet, and none of its own changed. */
    private fun recording(recorded: StoreIdentities): StoreIdentities =
        recorded.copy(source = (stores.source + recorded.source).toSortedMap())

    /**
     * What of this run's stores differs from [recorded], each said as a message names it; none when they are its. A
     * collection this run found absent is gone only while [admitting]: once the run goes, another run may record it,
     * created since, and this run's reading of it at its start says nothing of it then.
     */
    private fun differences(recorded: StoreIdentities, admitting: Boolean): List<String> {
        val collections = recorded.source.mapNotNull { (name, uuid) ->
            when {
                name !in found -> null
                found[name] == null -> "$name is gone".takeIf { admitting }
                found[name] != uuid -> "$name has another UUID"
                else -> null
            }
        }
        return listOfNotNull(
            "the 9.x source (${collections.joinToString()})".takeIf { collections.isNotEmpty() },
            "the V10 target".takeIf { recorded.target != target },
        )
    }

    private fun refusal(recorded: StoreIdentities, admitting: Boolean): MigrationException {
        val differ = differences(recorded, admitting).joinToString(" and ")
        // Once admitted, only another run changes them: one that started them over, or recorded a collection since.
        return MigrationException(
            if (admitting) {
                "$where were made against other stores than this run's: $differ differ (another database, a copy " +
                    "restored without its collections' UUIDs, or a recorded collection dropped and created again). " +
                    "Resuming from them would skip what this run's stores lack. Run the command with --restart " +
                    "(tail: import --restart) to start them over against this run's stores, every command's " +
                    "progress dropped, or name a new checkpoint."
            } else {
                "$where were started over by another run since this run started: $differ differ from what this run " +
                    "read at its start. Run the command again: it reads its stores anew."
            },
        )
    }
}

/**
 * Keeps a migration's [ImportCheckpoints]. Each operation suspends: an implementation that blocks (a file's lock and
 * fsyncs, a table's synchronous driver) does so inside [blocking], never on the run's own thread, which every coroutine
 * of the run shares.
 */
internal interface CheckpointRepository {
    suspend fun load(): ImportCheckpoints

    suspend fun save(checkpoints: ImportCheckpoints)

    /**
     * Keeps [change] of the checkpoints kept, as one step against every other writer of them: the
     * tail, a comparison and a snapshot writing may run at once, each changing its own entries, and none loses
     * another's. Returns the checkpoints kept. [change] is a plain function: it may run on the thread the
     * implementation blocks on, and more than once where the implementation retries.
     */
    suspend fun update(change: (ImportCheckpoints) -> ImportCheckpoints): ImportCheckpoints {
        val changed = change(load())
        save(changed)
        return changed
    }
}

/** In memory: a dry run's, and the tests'. */
internal class InMemoryCheckpointRepository(private var checkpoints: ImportCheckpoints = ImportCheckpoints.EMPTY) :
    CheckpointRepository {
    private val lock = Any()

    override suspend fun load(): ImportCheckpoints = synchronized(lock) { checkpoints }

    override suspend fun save(checkpoints: ImportCheckpoints) {
        synchronized(lock) { this.checkpoints = checkpoints }
    }

    override suspend fun update(change: (ImportCheckpoints) -> ImportCheckpoints): ImportCheckpoints =
        synchronized(lock) { change(checkpoints).also { checkpoints = it } }
}

/**
 * A JSON file at [path], replaced atomically on each save, so a run stopped mid-write leaves the last one whole:
 *
 * - each save and [update] holds an exclusive lock on the sibling file `<file>.lock`, which other processes of the
 *   tool respect, and threads of one process wait for each other's, so that an [update] reads and writes the file as
 *   one step and two runs at once, the tail beside a comparison or a snapshot writing, never lose each other's;
 * - each replaces the file through [files] ([DurableFiles]): a temporary file of its own beside it
 *   (`<file>.<random>.tmp`), forced to the disk before it moves over the file, then the directory forced, so that a
 *   crash leaves the old checkpoints or the new ones, not an empty file.
 *
 * Each read and write, the lock it waits for included, runs inside [blocking]: off the run's own thread.
 *
 * The lock file stays: it is empty and the next run takes it again.
 */
internal class FileCheckpointRepository(
    path: Path,
    private val files: DurableFiles = DurableFiles(),
) : CheckpointRepository {
    private val file: Path = path.toAbsolutePath().normalize()
    private val lockFile: Path = file.resolveSibling("${file.fileName}.lock")

    override suspend fun load(): ImportCheckpoints = blocking { read() }

    override suspend fun save(checkpoints: ImportCheckpoints) {
        blocking { locked { write(checkpoints) } }
    }

    override suspend fun update(change: (ImportCheckpoints) -> ImportCheckpoints): ImportCheckpoints =
        blocking { locked { change(read()).also { write(it) } } }

    private fun read(): ImportCheckpoints = if (Files.exists(file)) {
        ImportCheckpoints.read(file.toFile().readText(), "The checkpoint file $file")
    } else {
        ImportCheckpoints.EMPTY
    }

    /** Runs [action] holding this file's lock: the process's threads one at a time, then the file lock. */
    private fun <T> locked(action: () -> T): T = synchronized(monitors.computeIfAbsent(lockFile) { Any() }) {
        FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use { action() }
        }
    }

    private fun write(checkpoints: ImportCheckpoints) {
        val text = WowJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(checkpoints)
        files.replacing(file).use { replacement ->
            replacement.writer.write(text)
            replacement.commit()
        }
    }

    private companion object {
        /** One monitor per lock file: a JVM holds a file lock once, so its threads take turns before it. */
        val monitors = ConcurrentHashMap<Path, Any>()
    }
}
