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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.manifest.Manifest
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * The command line of `wow-migrate-data`:
 *
 * ```text
 * migrate-data draft-map --config <file> [--out <file>] [--force] [--dry-run]
 * migrate-data check    --config <file> [--decode]            the mapping check: a dry run that writes nothing
 * migrate-data import   --config <file> [--dry-run] [--restart | --final] [--snapshots]
 * migrate-data tail     --config <file> [--once]
 * migrate-data compare  --config <file> [--sample <percent>] [--restart]
 * migrate-data snapshot --config <file> [--restart]
 * migrate-data export   --config <file> [--dry-run] [--restart]
 * migrate-data --help
 * ```
 *
 * - `draft-map` drafts `migration-map.json` from the event and command names the 9.x store holds and the V10 Manifest
 *   ([MapDrafter]): every name it matches mapped, every other listed in the draft's `exceptions` and printed, for a
 *   person to resolve. It writes the map the configuration names, or `--out`, and never over an existing file
 *   without `--force`; `--dry-run` prints the draft and writes nothing. `check` then reads the draft as any map.
 * - `check` scans the 9.x store and checks `migration-map.json` against it and the V10 Manifest; `--decode` then, once
 *   that passed, reads every 9.x event of the mapped aggregates with the V10 models ([DecodeCheck]), printing each that
 *   does not read, and fails when one does not.
 * - `import` checks first and does not start on a failed check; then imports every mapped 9.x aggregate, resuming from
 *   its checkpoint. `--dry-run` converts every stream and appends none; `--restart` walks every instance again, the
 *   final complete pass once 9.x has stopped writing; `--final` is the shorter final pass when the tail followed 9.x
 *   until it stopped: one tail pass from its checkpoint with the final look-back window
 *   ([MigrationConfig.final]), then the reservations and the compensation walked again, refused (nothing written)
 *   when an aggregate's tail did not run continuously; `--snapshots` then writes the V10 snapshots, as `snapshot` does.
 *   After the streams it imports the confirmed keys of every mapped 9.x `PrepareKey` as V10 reservations
 *   ([ReservationImporter]), and, when the configuration names the 9.x compensation database, the unresolved 9.x
 *   executions as parked entries of the V10 service's failure ledger ([CompensationImporter]), resuming from their
 *   checkpoints too. A walk of either from the first (the first run, or `--restart`) first undoes what an earlier run
 *   imported and 9.x has since released or resolved; the keys it confirmed are recorded
 *   beside the checkpoint file ([IMPORTED_KEYS]).
 * - `tail` follows what 9.x commits after the full import until it is stopped (or after one pass with `--once`), the
 *   increment until cut-over. It reads the 9.x store by commit time, which needs an index 9.x did not create: without
 *   it the tail refuses to start and prints the command that creates it, unless `source.createCommitTimeIndex` lets
 *   it create the index itself. It first checks the map's targets against the Manifests ([MappingCheck.mapProblems])
 *   and refuses to start on a problem, writing nothing. That index and the rollback `export`, which writes streams
 *   back, are the tool's only writes to a 9.x store.
 * - `compare` compares each 9.x snapshot with the V10 state rebuilt from the imported log at its version
 *   ([StateComparison]), resuming from its checkpoint; once that has completed, it compares again only the instances
 *   changed on either side since and those that differed, unless what the result depends on changed, which it says;
 *   `--sample` compares that percentage of the instances, the same ones on every run, and `--restart` compares from
 *   the first again. It first prints the time zone it runs in, the
 *   one a state that turns a date into an instant with the system's zone rebuilds in. It checks that the log holds
 *   every stream 9.x committed since the full import started, up to where the tail has read ([ImportCoverage]),
 *   which the snapshots cannot show after an instance's latest one. It then checks that every confirmed 9.x
 *   `PrepareKey` key is reserved in V10 for the same owner and every key it imported is still confirmed to that
 *   owner in 9.x ([ReservationComparison], every key on every run), and that every unresolved 9.x execution is
 *   parked in V10 and every entry it imported still stands for an unresolved execution ([CompensationComparison]). It prints each instance, key
 *   and execution that differs, and exits with [DIFFERS] when one does. An instance that does not compare (its 9.x
 *   snapshot does not read, its V10 state does not rebuild, or the state does not compare) it prints as `FAILED`; it
 *   compares the others, and exits with [FAILED] once it has compared every aggregate ([orFailed]).
 * - `snapshot` writes the V10 snapshot of every imported instance at its last version ([SnapshotWriter]), resuming
 *   from its checkpoint; once a walk has completed, it catches up instead: it writes the snapshots of the instances
 *   an earlier run could not write, then those the V10 log changed since, so a walk during the dual-run leaves the
 *   cut-over only those. `--restart` walks every instance again (the snapshots already written are skipped). Each
 *   instance whose snapshot it cannot write is printed, and it fails once it has walked every aggregate, naming them.
 *
 * - `export` writes back to the 9.x store what V10 wrote after the cut-over, for a rollback after V10 has written
 *   ([EventStreamExporter]): it scans each V10 context's log first and refuses, writing nothing, when a
 *   stream 9.x lacks holds a V10-only type (each named) or 9.x holds another stream at its version; then writes the
 *   streams 9.x lacks, resuming from its checkpoint, and checks that each 9.x aggregate holds as many streams as V10
 *   holds of its type. `--dry-run` only scans; `--restart` walks every partition from its first entry again.
 *
 * `compare` and `snapshot` rebuild states with the services' V10 models, found on the configuration's `classpath`
 * ([MigrationModels]).
 *
 * From the repository: `./gradlew :migrate-data:run --args="check --config /path/to/migrate-data.json"`.
 */
internal class MigrateData(
    private val out: PrintStream = System.out,
    /** Connects a run to the stores of [MigrationConfig], opening the V10 types the run's map imports into. */
    private val connect: (MigrationConfig, Collection<AggregateType>) -> MigrationConnections = { config, types ->
        ConfiguredConnections(config, types = types)
    },
    private val running: () -> Boolean = { true },
    private val models: (MigrationConfig) -> MigrationModels = { config ->
        MigrationModels.load(MigrationModels.classLoaderOf(config.classpath, MigrateData::class.java.classLoader))
    },
    /** Writes the map draft durably: replaced whole, forced to the disk. */
    private val files: DurableFiles = DurableFiles(),
) {
    /**
     * Runs [args]; returns the process exit code: 0 done, 1 the check, the import or another step failed, 2 a usage
     * error, 4 the comparison found differences, 5 a step stopped as a store or the network was unavailable
     * ([retryable]). An exception it throws `main` ends the process with as [exitCodeOf] says.
     */
    fun run(args: List<String>): Int {
        if (args.firstOrNull() in HELP) {
            out.println(USAGE)
            return OK
        }
        val command = args.firstOrNull()?.takeIf { it in COMMANDS }
        val options = args.drop(1)
        val configPath = valueOf(options, CONFIG)
        if (command == null || configPath == null) {
            out.println(USAGE)
            return USAGE_ERROR
        }
        val sample = valueOf(options, SAMPLE)?.toIntOrNull()
        usageProblem(command, options, sample)?.let { problem ->
            out.println("$problem\n$USAGE")
            return USAGE_ERROR
        }
        return reported {
            // Inside: a configuration that refuses a value is a FAILED line and a failed run, as an unset variable is.
            val config = MigrationConfig.read(Path.of(configPath))
            if (command == DRAFT_MAP) {
                val manifest = manifestOf(config, null)
                connect(config, emptyList()).use { draftMap(config, manifest, it, options) }
            } else {
                val map = MigrationMap.read(Path.of(config.map))
                val plan = MigrationPlan(map, manifestOf(config, map), config.tenants)
                val line = (listOf(command) + options.filter { it.startsWith("--") && it != CONFIG }).joinToString(" ")
                connect(config, plan.aggregates.values.map { it.target }.distinct()).use { connections ->
                    runBlocking {
                        val restart = RESTART in options
                        val checkpoints = Checkpoints(config, connections, line, restart, plan.aggregates.keys)
                        run(command, plan, config, checkpoints, options, sample)
                    }
                }
            }
        }
    }

    /**
     * The Manifests the configuration names, or, when it names none, those assembled from the fragments of the
     * modules on its class path ([classpathManifests]), which must hold every context [map] imports into.
     */
    private fun manifestOf(config: MigrationConfig, map: MigrationMap?): Manifest {
        if (config.manifests.isNotEmpty()) {
            return readManifests(config.manifests)
        }
        return classpathManifests(config.classpath, MigrateData::class.java.classLoader).also { manifest ->
            map?.let { requireContexts(manifest, it, config.classpath) }
        }
    }

    /**
     * Where a run of the command line [line] keeps its progress: the checkpoint file or the target
     * ([MigrationConfig.checkpoint]), and the keys its reservation import confirmed beside them. [holding] runs a
     * command that writes them holding its roles ([CheckpointRole]), so no other run of its roles writes them at once,
     * and held to the run's stores ([StoreCheckedCheckpoints]), started over against them when it is a [restart].
     */
    private inner class Checkpoints(
        val config: MigrationConfig,
        val connections: MigrationConnections,
        private val line: String,
        private val restart: Boolean,
        private val aggregates: Collection<NineXAggregate>,
    ) {
        suspend fun <T> holding(
            roles: Set<CheckpointRole>,
            block: suspend (CheckpointRepository, ImportedKeys) -> T
        ): T {
            // It looks the host's name up.
            val holder = blocking { CheckpointHolder.of(line) }
            val name = config.checkpointName
            if (name == null) {
                val file = Path.of(config.checkpoint)
                return FileCheckpointLocks(file, holder).holding(roles) {
                    val keys = FileImportedKeys(Path.of("${config.checkpoint}$IMPORTED_KEYS"))
                    block(checked(roles, FileCheckpointRepository(file), keys, "The checkpoints in $file"), keys)
                }
            }
            val table = connections.checkpointTable()
            return TargetCheckpointLeases(connections.leaseStore(), name, holder, report = out::println)
                .holding(roles) { lock ->
                    val keys = TargetImportedKeys(table, name, lock)
                    val repository = TargetCheckpointRepository(table, name, lock)
                    block(checked(roles, repository, keys, "The checkpoints target:$name"), keys)
                }
        }

        /** [repository] held to the run's stores; as it is for a run that holds no role, a dry run, which writes none. */
        private suspend fun checked(
            roles: Set<CheckpointRole>,
            repository: CheckpointRepository,
            keys: ImportedKeys,
            where: String,
        ): CheckpointRepository {
            if (roles.isEmpty()) {
                return repository
            }
            val source = connections.sourceIdentity(aggregates)
            val target = try {
                connections.targetIdentity()
            } catch (unopened: IllegalStateException) {
                // A resume of a checkpoint file an earlier version wrote goes on, as it did, where the target's
                // checkpoint table cannot be opened (ddl validate or none, without it): unchecked, recording nothing.
                val stored = repository.load()
                if (config.checkpointName != null || stored.stores != null || stored == ImportCheckpoints.EMPTY) {
                    throw unopened
                }
                out.println(
                    "WARNING $where name no stores, and the target's checkpoint collection cannot be opened " +
                        "(${unopened.message}): this resume goes on unchecked, and the target's identity and the " +
                        "stores are not recorded until ${PostgresCheckpointTable.CHECKPOINTS} exists.",
                )
                return repository
            }
            val stores = StoreIdentities(source, target)
            return StoreCheckedCheckpoints(repository, stores, where, restart, out::println, keys).admit()
        }
    }

    /** Runs [command], one that reads the map, with its [options]. */
    private suspend fun run(
        command: String,
        plan: MigrationPlan,
        config: MigrationConfig,
        checkpoints: Checkpoints,
        options: List<String>,
        sample: Int?,
    ): Int {
        val connections = checkpoints.connections
        val restart = RESTART in options
        if (checksModelsEagerly(command, options, config)) blocking { alignedModels(plan, config) }
        return when (command) {
            CHECK -> if (DECODE in options) decodeCheck(plan, config, connections) else check(plan, connections)
            IMPORT -> import(plan, checkpoints, options)
            TAIL -> if (!mapMatchesManifests(plan)) {
                FAILED
            } else {
                checkpoints.holding(setOf(CheckpointRole.IMPORT)) { repository, _ ->
                    ImportPasses(out, running).tail(plan, config, connections, repository, ONCE in options)
                }
            }
            COMPARE -> checkpoints.holding(setOf(CheckpointRole.COMPARE)) { repository, keys ->
                CompareCommand(out, { alignedModels(plan, it) }, running)
                    .compare(plan, config, connections, repository, keys, sample ?: CompareOptions.ALL, restart)
            }
            // The export writes into the 9.x store the import and the tail read, so it never runs beside them.
            EXPORT -> {
                val dryRun = DRY_RUN in options
                val roles = if (dryRun) emptySet() else setOf(CheckpointRole.EXPORT, CheckpointRole.IMPORT)
                checkpoints.holding(roles) { repository, _ ->
                    export(plan, config, connections, repository, dryRun, restart)
                }
            }
            else -> checkpoints.holding(setOf(CheckpointRole.SNAPSHOT)) { repository, _ ->
                snapshot(plan, config, connections, repository, restart)
            }
        }
    }

    private fun alignedModels(plan: MigrationPlan, config: MigrationConfig): MigrationModels =
        models(config).also { MigrationManifestCheck.requireAligned(plan.manifest, it) }

    private fun checksModelsEagerly(command: String, options: List<String>, config: MigrationConfig): Boolean =
        (config.classpath.isNotEmpty() || config.manifests.isEmpty()) &&
            command != COMPARE && command != SNAPSHOT &&
            (command != CHECK || DECODE !in options) && (command != IMPORT || SNAPSHOTS !in options)

    /**
     * Runs [step]; a [MigrationException] it throws is printed as `FAILED`, and fails the run: with [UNAVAILABLE] when
     * a store or the network caused it ([retryable]), such as an append whose outcome stayed unknown, else [FAILED]. A
     * stop at a settled page ([RunStopped]) is printed as `STOPPED`, where it stopped and where the next run resumes,
     * and answered as a stopped tail is.
     */
    private inline fun reported(step: () -> Int): Int = try {
        step()
    } catch (stopped: RunStopped) {
        out.println("STOPPED ${stopped.where}")
        OK
    } catch (failure: MigrationException) {
        out.println("FAILED ${failure.message}")
        if (retryable(failure)) UNAVAILABLE else FAILED
    }

    /**
     * Drafts the map ([MapDrafter]) to the file the configuration names, or `--out`: never over an existing one
     * without `--force`, and nowhere on `--dry-run`, which prints it. Each exception is printed with its marker.
     */
    private fun draftMap(
        config: MigrationConfig,
        manifest: Manifest,
        connections: MigrationConnections,
        options: List<String>,
    ): Int {
        val path = Path.of(valueOf(options, OUT) ?: config.map)
        val dryRun = DRY_RUN in options
        if (!dryRun && Files.exists(path) && FORCE !in options) {
            out.println("FAILED $path exists: draft-map writes a new map, so pass $FORCE to replace it, or $OUT.")
            return FAILED
        }
        val draft = MapDrafter(manifest).draft(
            inventoryOf(connections.source),
            connections.reservations.prepareKeys(),
            TagReader.of(connections.source, connections.snapshots)::tags,
        )
        draft.exceptions.forEach(out::println)
        if (dryRun) {
            out.println(draft.render())
            out.println("Dry run: ${draft.summary()} Nothing was written.")
        } else {
            // Over a map a person may have edited: a crash leaves the old map or the new one whole, never a partial one.
            files.write(path.toAbsolutePath(), draft.render())
            out.println("Draft written to $path: ${draft.summary()} Resolve them, then run check.")
        }
        return OK
    }

    /** What is wrong with [command]'s [options] ([sample] is the value of `--sample`); null when nothing is. */
    private fun usageProblem(command: String, options: List<String>, sample: Int?): String? {
        val unknown = options.filter { it.startsWith("--") } - KNOWN_OPTIONS.getValue(command)
        return when {
            unknown.isNotEmpty() -> "Unknown options $unknown."
            SAMPLE in options && (sample == null || sample !in 1..CompareOptions.ALL) ->
                "$SAMPLE takes a percentage from 1 to 100."

            DRY_RUN in options && SNAPSHOTS in options -> "A dry run writes no snapshots: $DRY_RUN or $SNAPSHOTS."
            FINAL in options && (RESTART in options || DRY_RUN in options) ->
                "The final pass is $FINAL alone: not with $RESTART or $DRY_RUN."
            OUT in options && valueOf(options, OUT)?.takeUnless { it.startsWith("--") } == null ->
                "$OUT takes the file to write the draft to."
            else -> null
        }
    }

    private fun valueOf(options: List<String>, name: String): String? =
        options.zipWithNext().firstOrNull { it.first == name }?.second

    /**
     * What [source] holds, for `draft-map` and `check`; a store without a single event stream fails, naming the database
     * it reads: one whose name is wrong reads as an empty store.
     */
    private fun inventoryOf(source: NineXEventSource): List<NineXInventory> = source.inventory().ifEmpty {
        throw MigrationException(
            "${source.store} holds no 9.x event stream: check source.database, and the variable an env: value names.",
        )
    }

    /**
     * Whether the map matches the Manifests ([MappingCheck.mapProblems]), which the tail asks before it writes: the
     * log is append-only, so an event mapped to a V10 event the model does not read would stay in it (#9852). The
     * store's part of the check is `import`'s: what 9.x holds changes while the tail follows it.
     */
    private fun mapMatchesManifests(plan: MigrationPlan): Boolean {
        val problems = MappingCheck(plan).mapProblems()
        problems.forEach { out.println("PROBLEM $it") }
        if (problems.isNotEmpty()) {
            out.println("The map does not match the Manifests: ${problems.size} problems. The tail wrote nothing.")
        }
        return problems.isEmpty()
    }

    /** The mapping check ([MappingCheck]): its reads of the 9.x store block, inside [blocking]. */
    private suspend fun check(plan: MigrationPlan, connections: MigrationConnections): Int {
        val report = blocking { mappingCheck(plan, connections) }
        out.println(report.render())
        return if (report.passed) OK else FAILED
    }

    private fun mappingCheck(plan: MigrationPlan, connections: MigrationConnections): MappingReport =
        MappingCheck(plan).check(
            inventoryOf(connections.source),
            connections.reservations.prepareKeys(),
            connections.compensation?.inventory(),
            connections.source::tenantsOf,
            (connections.source as? CommitTimeIndexed)?.missingCommitTimeIndexes(plan.aggregates.keys).orEmpty(),
            connections.snapshots::deleted,
            connections.source.missingWalkIndexes(plan.aggregates.keys),
            TagReader.of(connections.source, connections.snapshots),
            connections.source::ownersOtherThanIds,
            connections.source::instancesOwnedById,
            connections.source::instancesOutsideTenant,
        )

    /**
     * The mapping check, then, once it passed, every 9.x event of the mapped aggregates decoded by the V10 models
     * ([DecodeCheck]): each that does not read is printed, and the check fails.
     */
    private suspend fun decodeCheck(
        plan: MigrationPlan,
        config: MigrationConfig,
        connections: MigrationConnections
    ): Int {
        if (check(plan, connections) != OK) {
            out.println("Decode check not run: the mapping check failed.")
            return FAILED
        }
        val decoding = DecodeCheck(
            source = connections.source,
            plan = plan,
            models = blocking { alignedModels(plan, config) },
            options = config.options(),
            report = { out.println(it.render()) },
        )
        val reports = plan.aggregates.keys.map { decoding.check(it).also { report -> out.println(report.render()) } }
        val failed = reports.filterNot { it.passed }
        if (failed.isEmpty()) {
            out.println("Decode check passed: the V10 models read every 9.x event.")
            return OK
        }
        out.println(
            "Decode check failed: ${failed.sumOf { it.failed.values.sum() }} 9.x events of " +
                "${failed.flatMap { it.failed.keys }.distinct().size} types do not read, and " +
                "${failed.sumOf { it.unconverted }} streams do not convert. Give each type an @Upgrade that cleans " +
                "its old shape.",
        )
        return FAILED
    }

    /**
     * The import ([importAll]) or its final pass ([finalPass]), once the check passed, holding the import's role, and
     * the snapshot writing's too with `--snapshots`; a dry run holds none and keeps its checkpoints in memory.
     */
    private suspend fun import(plan: MigrationPlan, checkpoints: Checkpoints, options: List<String>): Int {
        val connections = checkpoints.connections
        val config = checkpoints.config
        val loaded = if (SNAPSHOTS in options) blocking { alignedModels(plan, config) } else null
        if (check(plan, connections) != OK) {
            return FAILED
        }
        val passes = ImportPasses(out, running)
        if (DRY_RUN in options) {
            return passes.importAll(
                plan,
                config,
                connections,
                options,
                InMemoryCheckpointRepository(),
                InMemoryImportedKeys()
            )
        }
        val roles = setOfNotNull(CheckpointRole.IMPORT, CheckpointRole.SNAPSHOT.takeIf { SNAPSHOTS in options })
        return checkpoints.holding(roles) { repository, keys ->
            val done = if (FINAL in options) {
                passes.finalPass(
                    plan,
                    config,
                    connections,
                    repository,
                    keys,
                    overwriteCompensation = OVERWRITE_COMPENSATION in options,
                )
            } else {
                passes.importAll(plan, config, connections, options, repository, keys)
            }
            if (done != OK || loaded == null) {
                done
            } else {
                snapshot(plan, config, connections, repository, RESTART in options, loaded)
            }
        }
    }

    private suspend fun snapshot(
        plan: MigrationPlan,
        config: MigrationConfig,
        connections: MigrationConnections,
        checkpoints: CheckpointRepository,
        restart: Boolean,
        loaded: MigrationModels? = null,
    ): Int {
        val writer = SnapshotWriter(
            source = connections.source,
            plan = plan,
            models = loaded ?: blocking { alignedModels(plan, config) },
            logOf = connections::logOf,
            storeOf = connections::snapshotStoreOf,
            checkpoints = checkpoints,
            options = config.options(restart = restart),
            progress = { out.println(it.render()) },
            report = out::println,
            running = running,
        )
        val written = plan.aggregates.keys.map { writer.writeAll(it) }
        writer.recordWalks(written)
        val failed = written.filter { it.failed > 0 }
        if (failed.isNotEmpty()) {
            out.println(
                "FAILED ${failed.sumOf { it.failed }} instances of ${failed.map { it.aggregate }} have no V10 " +
                    "snapshot, each printed above: fix them, then run snapshot again, which writes those instances " +
                    "first and then catches up on what the V10 log changed since (past ${SnapshotWriter.MAX_FAILED} " +
                    "of an aggregate, it walks every instance again), and passes over the snapshots written.",
            )
            return FAILED
        }
        out.println("Snapshots done.")
        return OK
    }

    /** Exports to 9.x what V10 wrote after the cut-over: scan, then write, then count. */
    private suspend fun export(
        plan: MigrationPlan,
        config: MigrationConfig,
        connections: MigrationConnections,
        checkpoints: CheckpointRepository,
        dryRun: Boolean,
        restart: Boolean,
    ): Int {
        val exporter = EventStreamExporter(
            plan = plan,
            logOf = connections::logOf,
            target = connections.nineXTarget,
            checkpoints = checkpoints,
            options = ExportOptions(config.pageSize, config.concurrency, dryRun, restart),
            progress = { out.println(it.render()) },
            running = running,
        )
        val scans = plan.contexts.map { exporter.scan(it).also { scan -> out.println(scan.render()) } }
        if (scans.any { !it.passed }) {
            out.println(
                "Export refused: 9.x cannot read the V10-only types above, or holds other streams where V10 wrote; " +
                    "nothing was written. An export covers only the event types 9.x already had.",
            )
            return FAILED
        }
        if (dryRun) {
            out.println("Dry run done: ${scans.sumOf { it.missing }} streams would be exported; nothing was written.")
            return OK
        }
        scans.forEach { exporter.export(it) }
        val counts = scans.flatMap { exporter.verify(it) }
        counts.forEach { out.println(it.render()) }
        if (counts.all { it.passed }) {
            out.println("Export done: 9.x holds every stream V10 holds; start 9.x again.")
            return OK
        }
        out.println("Export done, but 9.x and V10 hold different numbers of streams: see DIFFERS above.")
        return DIFFERS
    }

    companion object {
        const val OK = 0
        const val FAILED = 1
        const val USAGE_ERROR = 2

        /**
         * Not 3: HotSpot ends a run with 3 on an `OutOfMemoryError` under `-XX:+ExitOnOutOfMemoryError`, which the
         * image sets, and a Job runs that again from the checkpoint, where it fails at once on the tool's verdicts.
         */
        const val DIFFERS = 4

        /**
         * A store or the network was unavailable or timed out ([retryable]), such as a connection that dropped
         * mid-pass. Running the command again may end it, and resumes from the checkpoint, so a Job does. Any other
         * failure, the tool's verdict, a configuration it cannot read or a defect, is [FAILED], which a Job does not
         * retry.
         */
        const val UNAVAILABLE = 5
        private const val DRAFT_MAP = "draft-map"
        private const val CHECK = "check"
        private const val IMPORT = "import"
        private const val TAIL = "tail"
        private const val COMPARE = "compare"
        private const val SNAPSHOT = "snapshot"
        private const val EXPORT = "export"
        private const val CONFIG = "--config"
        internal const val DRY_RUN = "--dry-run"
        internal const val RESTART = "--restart"
        internal const val OVERWRITE_COMPENSATION = "--overwrite-compensation"
        private const val FINAL = "--final"
        private const val SNAPSHOTS = "--snapshots"
        private const val ONCE = "--once"
        private const val SAMPLE = "--sample"
        private const val FORCE = "--force"
        private const val OUT = "--out"
        private const val DECODE = "--decode"
        private val HELP = setOf("--help", "-h", "help")

        /** The suffix of the file of the keys the import confirmed, after the checkpoint file's name. */
        const val IMPORTED_KEYS = ".reservations.jsonl"
        private val COMMANDS = setOf(DRAFT_MAP, CHECK, IMPORT, TAIL, COMPARE, SNAPSHOT, EXPORT)
        private val KNOWN_OPTIONS = mapOf(
            DRAFT_MAP to setOf(CONFIG, OUT, FORCE, DRY_RUN),
            CHECK to setOf(CONFIG, DECODE),
            IMPORT to setOf(CONFIG, DRY_RUN, RESTART, FINAL, SNAPSHOTS, OVERWRITE_COMPENSATION),
            TAIL to setOf(CONFIG, ONCE),
            COMPARE to setOf(CONFIG, SAMPLE, RESTART),
            SNAPSHOT to setOf(CONFIG, RESTART),
            EXPORT to setOf(CONFIG, DRY_RUN, RESTART),
        )
        private val USAGE = """
            Usage: migrate-data <command> --config <file>
              draft-map [--out <file>] [--force] [--dry-run]  drafts migration-map.json from the names the 9.x store
                        holds and the V10 Manifest, listing what it cannot match as exceptions; never replaces a
                        file without --force; --dry-run prints the draft and writes nothing
              check     [--decode]  checks migration-map.json against the 9.x store and the V10 Manifest, then
                        with --decode reads every 9.x event with the V10 models, listing each that fails; writes
                        nothing
              import    [--dry-run] [--restart | --final] [--snapshots] [--overwrite-compensation]  imports the 9.x
                        event streams into the V10 log, then writes the V10 snapshots with --snapshots; --final is
                        the final pass after 9.x stops: the tail from its checkpoint, then the reservations and
                        compensation walked again; --overwrite-compensation overrides the guard that refuses to
                        overwrite V10 failure ledger marks once V10 is enabled or operators amended entries
              tail      [--once]  follows what 9.x commits after the import, until stopped; first checks
                                  the map's targets against the Manifests
              compare   [--sample <percent>] [--restart]  compares each 9.x snapshot with the V10 state rebuilt
                        from the log at its version, once done those changed since, and checks the log holds every
                        stream 9.x committed since the import; exits with 4 when one differs or is missing,
                        with 1 when an instance does not compare
              snapshot  [--restart]  writes the V10 snapshot of every imported instance; once done, of those the
                        V10 log changed since
              export    [--dry-run] [--restart]  writes back to the 9.x store what V10 wrote after the cut-over,
                        for a rollback; refuses V10-only types; exits with 4 when the stream counts differ
              --help    prints this
            Exit codes: 0 done, 1 failed, 2 usage error, 4 the comparison or the export's count found differences,
              5 a store or the network unavailable, which running it again may end; 3 is the JVM's, out of memory.
        """.trimIndent()
    }
}

/**
 * Runs the command line; a stop signal (Ctrl-C, a `SIGTERM`) ends a tail after its current pass, and `import`,
 * `compare`, `snapshot` and `export` at their next settled page, where their checkpoint is recorded. The JVM then ends
 * the process with the signal's code (143, 130), whatever the run answers.
 */
fun main(args: Array<String>) {
    val stopping = AtomicBoolean()
    val finished = CountDownLatch(1)
    Runtime.getRuntime().addShutdownHook(
        Thread {
            stopping.set(true)
            finished.await()
        },
    )
    val code = try {
        exitCodeOf(System.err) { MigrateData(running = { !stopping.get() }).run(args.toList()) }
    } finally {
        finished.countDown()
    }
    exitProcess(code)
}

/**
 * The exit code of [run], a command line: what it answers, or, for an exception it throws, [MigrateData.UNAVAILABLE]
 * when a store or the network caused it ([retryable]), which a Job runs again, and [MigrateData.FAILED] for any other,
 * which fails a Job at once: a [MigrationException] it did not answer itself, printed as `FAILED`, or another, with
 * its stack trace, as the JVM printed an uncaught one. Both go to [err].
 */
internal fun exitCodeOf(err: PrintStream, run: () -> Int): Int = try {
    run()
} catch (failure: MigrationException) {
    err.println("FAILED ${failure.message}")
    if (retryable(failure)) MigrateData.UNAVAILABLE else MigrateData.FAILED
} catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
    err.print(failure.stackTraceToString())
    if (retryable(failure)) MigrateData.UNAVAILABLE else MigrateData.FAILED
}
