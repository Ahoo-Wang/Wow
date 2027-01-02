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

import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.zaxxer.hikari.HikariDataSource
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.mongo.ledger.MongoFailureLedger
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoEventLogOptions
import me.ahoo.wow.mongo.reservation.MongoReservationStore
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.subscription.MongoCheckpointStore
import me.ahoo.wow.mongo.subscription.MongoLeaseStore
import me.ahoo.wow.postgres.PostgresEventLog
import me.ahoo.wow.postgres.ledger.PostgresFailureLedger
import me.ahoo.wow.postgres.reservation.PostgresReservationStore
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.postgres.subscription.PostgresCheckpointStore
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore
import me.ahoo.wow.runtime.manifest.ManifestLoader
import me.ahoo.wow.runtime.node.ServiceName
import me.ahoo.wow.spi.Closing
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseStore
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.core.exc.StreamReadException
import tools.jackson.databind.DeserializationFeature
import java.io.Closeable
import java.io.IOException
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * The configuration file of `wow-migrate-data`, JSON. Relative paths are relative to the file; a connection string
 * written `env:NAME` is read from the environment variable `NAME`, so a password need not be in the file ([resolved]).
 * Every other value is read as written, and one written `env:NAME` is refused ([read]).
 *
 * ```json
 * {
 *   "map": "migration-map.json",
 *   "manifests": ["build/wow/manifest.json"],
 *   "checkpoint": "migrate-data.checkpoint.json",
 *   "source": { "uri": "mongodb://localhost:27017", "database": "example_db" },
 *   "target": { "type": "postgres", "jdbcUrl": "jdbc:postgresql://localhost:5432/wow", "username": "wow",
 *               "password": "env:WOW_PG_PASSWORD", "poolSize": 16 },
 *   "partitions": { "example": 16 },
 *   "tenants": { "example.inventory": "acme" },
 *   "classpath": ["libs"],
 *   "compensation": { "database": "compensation_db", "service": "example-service" }
 * }
 * ```
 *
 * - [manifests] are the V10 Manifests of the services the streams go to (each a merged `wow-manifest.json`). Empty,
 *   they are assembled from the Manifest fragments of the modules on [classpath], as each service's node assembles
 *   its own at startup ([classpathManifests]).
 * - [classpath] holds the services' domain modules, each a jar or a directory (of classes, of jars, or both):
 *   `compare` and `snapshot` rebuild states with their V10 models ([MigrationModels]). Empty, the models are those on
 *   the tool's own class path.
 * - [checkpoint] is the checkpoint file, or `target:<name>` to keep the checkpoints in the V10 target under that name
 *   ([checkpointName], [TargetCheckpointRepository]), where a Pod that restarts finds them.
 * - [source] is the 9.x MongoDB event store ([SourceConfig]); [target] the V10 log ([TargetConfig]).
 * - [compensation], when given, is the 9.x compensation service's database, whose unresolved executions are imported
 *   into the V10 service's failure ledger ([CompensationConfig]).
 * - [partitions] gives each V10 context its partition count, which must be the services' own: a log refuses another.
 * - [tenants] gives each V10 aggregate type whose tenant the services fix its tenant, as the host's
 *   `wow.aggregates.[<context>.<aggregate>].tenant` states it: the check refuses the 9.x instances of such a type in
 *   another tenant, which V10 would serve to no caller ([MigrationPlan.fixedTenants]).
 * - [pageSize], [streamBatch], [concurrency], [readParallelism] and [lookbackMillis] are [ImportOptions];
 *   [pollIntervalMillis] is the pause between two tail passes.
 * - [final] is the final pass after 9.x stops (`import --final`, [FinalPassConfig]).
 */
internal data class MigrationConfig(
    val map: String,
    val manifests: List<String> = emptyList(),
    val checkpoint: String = "migrate-data.checkpoint.json",
    val source: SourceConfig,
    val target: TargetConfig,
    val partitions: Map<String, Int> = emptyMap(),
    val tenants: Map<String, String> = emptyMap(),
    val pageSize: Int = 500,
    val streamBatch: Int = 200,
    val concurrency: Int = 8,
    val readParallelism: Int = ImportOptions.DEFAULT_READ_PARALLELISM,
    val lookbackMillis: Long = 300_000,
    val pollIntervalMillis: Long = 1_000,
    val classpath: List<String> = emptyList(),
    val compensation: CompensationConfig? = null,
    val final: FinalPassConfig = FinalPassConfig(),
) {
    init {
        if (pollIntervalMillis <= 0) throw InvalidPollIntervalException(pollIntervalMillis)
        checkpointName?.let { name ->
            require(CHECKPOINT_NAME.matches(name)) {
                "A checkpoint kept in the target is named $TARGET_PREFIX<name>, the name of letters, digits, '.', '_' " +
                    "and '-', at most 128: not \"$checkpoint\"."
            }
        }
    }

    /** The name the checkpoints are kept under in the target (`target:<name>`); null when they are in a file. */
    val checkpointName: String? get() = checkpoint.takeIf { it.startsWith(TARGET_PREFIX) }?.removePrefix(TARGET_PREFIX)

    /** The options of an import, a dry run when [dryRun], a final complete pass when [restart]. */
    fun options(
        dryRun: Boolean = false,
        restart: Boolean = false,
        overwriteCompensation: Boolean = false,
    ): ImportOptions = ImportOptions(
        pageSize = pageSize,
        streamBatch = streamBatch,
        concurrency = concurrency,
        dryRun = dryRun,
        restart = restart,
        lookbackMillis = lookbackMillis,
        readParallelism = readParallelism,
        overwriteCompensation = overwriteCompensation,
    )

    /**
     * This configuration with every connection string written `env:NAME` read from the [environment] variable `NAME`:
     * the URIs, the database names, the target's JDBC URL, user name and password. An unset variable fails, naming it.
     */
    fun resolved(environment: (String) -> String? = System::getenv): MigrationConfig {
        fun read(value: String?): String? = resolve(value, environment)
        return copy(
            source = source.copy(uri = read(source.uri)!!, database = read(source.database)!!),
            target = target.copy(
                jdbcUrl = read(target.jdbcUrl),
                username = read(target.username),
                password = read(target.password),
                uri = read(target.uri),
                database = read(target.database),
            ),
            compensation = compensation?.let { it.copy(database = read(it.database)!!, uri = read(it.uri)) },
        )
    }

    /** The partition count of [context]. */
    fun partitionsOf(context: String): Int =
        partitions[context] ?: throw MigrationException("The configuration gives the V10 context $context no partitions.")

    companion object {
        private val READER = WowJson.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build()

        /**
         * Reads the configuration file at [path], resolving its relative paths against the file's directory. A value or
         * key read as written, not a connection string ([resolved]), that is written `env:NAME` is refused, each named:
         * it would name a file, a tenant or a context of that literal name. So is a compensation service no node can be
         * named, and a value [ImportOptions] does not take ([checked]).
         */
        fun read(path: Path): MigrationConfig {
            val config = parse(path).checked(path)
            val fromEnvironment = config.asWritten().filter { (_, value) -> value.startsWith(ENV_PREFIX) }
            if (fromEnvironment.isNotEmpty()) {
                val named = fromEnvironment.joinToString { (property, value) -> "\"$property\" is \"$value\"" }
                throw MigrationException(
                    "The configuration's $named, but only the connection strings are read from the environment " +
                        "($CONNECTION_STRINGS): write the value itself.",
                )
            }
            // A service no node can be named: the entries it imports would be in a ledger no node reads.
            config.compensation?.service?.takeUnless(ServiceName::isName)?.let { service ->
                throw MigrationException(
                    "The configuration's \"compensation.service\" is \"$service\", which no node can be named: a service's " +
                        "name is letters, digits, '.', '_' and '-' alone, starting with a letter or a digit, at most " +
                        "${ServiceName.MAX_LENGTH} characters.",
                )
            }
            val directory = path.toAbsolutePath().parent
            return config.copy(
                map = directory.resolve(config.map).toString(),
                manifests = config.manifests.map { directory.resolve(it).toString() },
                checkpoint = if (config.checkpointName != null) {
                    config.checkpoint
                } else {
                    directory.resolve(config.checkpoint).toString()
                },
                classpath = config.classpath.map { directory.resolve(it).toString() },
            )
        }

        private fun parse(path: Path): MigrationConfig = try {
            READER.readValue(Files.readString(path), MigrationConfig::class.java)
        } catch (failure: IOException) {
            throw MigrationException("Could not read $path: ${failure.message ?: failure.javaClass.simpleName}.")
                .apply { initCause(failure) }
        } catch (failure: JacksonException) {
            // Where in the file it does not read and as what, never the value its message quotes: a text that
            // failed to convert has any shape, and may hold a credential pasted under a key (#8805).
            throw MigrationException("$path is not valid: ${readReason(failure)}")
        }

        /** [value], or the environment variable it names when written `env:NAME`. */
        fun resolve(value: String?, environment: (String) -> String? = System::getenv): String? {
            if (value == null || !value.startsWith(ENV_PREFIX)) return value
            val name = value.removePrefix(ENV_PREFIX)
            return environment(name) ?: throw MigrationException("The environment variable $name is not set.")
        }

        /** Why [failure] refused the file: duplicate key, [InvalidPollIntervalException], or [FailureReasons]. */
        private fun readReason(failure: JacksonException): String =
            (failure as? StreamReadException)?.originalMessage?.takeIf { it.startsWith(DUPLICATE_PROPERTY) }
                ?: generateSequence<Throwable>(failure) { it.cause }.take(1 + FailureReasons.MAX_CAUSES)
                    .find { it is InvalidPollIntervalException }?.message
                ?: FailureReasons.DEFAULT.reasonOf(failure)

        private const val DUPLICATE_PROPERTY = "Duplicate Object property"
        private const val ENV_PREFIX = "env:"

        /** The values [resolved] reads from the environment when written `env:NAME`. */
        private const val CONNECTION_STRINGS = "source.uri, source.database, target.jdbcUrl, target.username, " +
            "target.password, target.uri, target.database, compensation.uri, compensation.database"

        /**
         * The strings of [MigrationConfig] read as written, by property, the connection strings left out: the values,
         * and the keys of `partitions` and `tenants`. The target's `type`, `ddl` and `sharding`, which take one of their
         * own words, refuse any other as they are read.
         */
        private fun MigrationConfig.asWritten(): List<Pair<String, String>> = buildList {
            add("map" to map)
            manifests.forEach { add("manifests" to it) }
            add("checkpoint" to checkpoint)
            classpath.forEach { add("classpath" to it) }
            partitions.keys.forEach { context -> add("partitions" to context) }
            tenants.forEach { (type, tenant) ->
                add("tenants" to type)
                add("tenants.$type" to tenant)
            }
            compensation?.let { add("compensation.service" to it.service) }
        }

        /** The prefix of a checkpoint kept in the target. */
        const val TARGET_PREFIX = "target:"
        private val CHECKPOINT_NAME = Regex("[A-Za-z0-9._-]{1,128}")

        /** Refusal of a poll interval; takes a number alone so its message may be printed (#8805). */
        private class InvalidPollIntervalException(value: Long) :
            IllegalArgumentException("pollIntervalMillis is positive, not $value.")
    }
}

/**
 * The final pass of the import once 9.x has stopped writing (`import --final`, step 3): one pass of the
 * tail from its checkpoint, then the reservations and the compensation executions walked again from the first, which
 * the tail does not follow, instead of walking every stream again as `import --restart` does.
 *
 * - [lookbackMillis] is how far before the tail's checkpoint the pass reads again (60 s by default): it covers the
 *   clocks of 9.x's nodes and the commits in flight when 9.x stopped, whose `createTime` is set before the write is
 *   visible. Size it as twice the larger of the measured clock skew and the slowest 9.x commit latency.
 * - [maxTailAgeMillis] is how recent the tail's last pass must be, when the command starts, for it to count as
 *   following 9.x continuously; an older one, or none, fails the pass: run `import --restart` then.
 */
internal data class FinalPassConfig(val lookbackMillis: Long = 60_000, val maxTailAgeMillis: Long = 600_000) {
    init {
        require(lookbackMillis >= 0) { "The final pass's look-back window is never negative." }
        require(maxTailAgeMillis > 0) { "The tail's age the final pass accepts is positive." }
    }
}

/**
 * The 9.x MongoDB event store: its connection [uri] and [database]. The tool writes to it only for a rollback
 * (`export`, which writes back what V10 wrote after the cut-over) and when [createCommitTimeIndex] is set: then the
 * tail creates the `(createTime, _id)` index it reads by where it is missing;
 * otherwise the tail refuses to start without it, naming the collections and the command that creates it, so the
 * operator decides when to build it on a large collection.
 */
internal data class SourceConfig(val uri: String, val database: String, val createCommitTimeIndex: Boolean = false)

/**
 * The V10 log: [type] `postgres` (with [jdbcUrl], [username] and [password], through a pool of at most [poolSize]
 * connections) or `mongo` (with [uri] and [database]: a replica set, or a sharded cluster's mongos routers).
 * Per-aggregate log stores are migrated by one run per store, each with a map of the aggregates that store holds.
 *
 * A `mongo` target manages its collections as the service's nodes do, by the choices of their MongoDB configuration:
 * [ddl] is `wow.ddl` (`auto` creates what is missing, `validate` only checks it, `none` neither) and [sharding] is
 * `wow.mongo.sharding` (`auto` shards the collections it creates on a mongos, `none` leaves them to the operator).
 * Both default to `auto`, as the nodes'.
 */
internal data class TargetConfig(
    val type: String,
    val jdbcUrl: String? = null,
    val username: String? = null,
    val password: String? = null,
    val uri: String? = null,
    val database: String? = null,
    val poolSize: Int = DEFAULT_POOL_SIZE,
    val ddl: String = AUTO,
    val sharding: String = AUTO,
) {
    init {
        require(poolSize >= 1) { "A target's pool holds at least one connection." }
        require(type == POSTGRES || type == MONGO) { "A target is of type $POSTGRES or $MONGO, not $type." }
        require(type != POSTGRES || jdbcUrl != null) { "A $POSTGRES target needs a jdbcUrl." }
        require(type != MONGO || (uri != null && database != null)) { "A $MONGO target needs a uri and a database." }
        require(ddl in DDLS) { "A target's ddl is one of ${DDLS.joinToString(", ")}, not $ddl." }
        require(sharding in SHARDINGS) {
            "A target's sharding is one of ${SHARDINGS.joinToString(", ")}, not $sharding."
        }
        require(type == MONGO || ddl == AUTO && sharding == AUTO) {
            "ddl and sharding are choices of a $MONGO target, not of a $type one."
        }
    }

    /** How the target's MongoDB stores manage their collections and indexes ([ddl]). */
    fun ddl(): Ddl = Ddl.valueOf(ddl.uppercase())

    /** Whether the target's MongoDB stores shard the collections they create ([sharding]). */
    fun sharding(): MongoSharding = MongoSharding.valueOf(sharding.uppercase())

    companion object {
        const val POSTGRES = "postgres"
        const val MONGO = "mongo"
        const val AUTO = "auto"
        private val DDLS = Ddl.entries.map { it.name.lowercase() }
        private val SHARDINGS = MongoSharding.entries.map { it.name.lowercase() }

        /** The default [poolSize]: as many connections as the default import and backfill concurrency needs, twice. */
        const val DEFAULT_POOL_SIZE = 16
    }
}

/** Reads the V10 Manifests at [paths] as one: their contexts together. */
internal fun readManifests(paths: List<String>): Manifest {
    val manifests = paths.map { path ->
        // The service's own Manifest, which the migration must read whole.
        ManifestTree.read(
            WowJson.mapper.readValue(Files.readString(Path.of(path)), Map::class.java),
            ManifestTree.ReadMode.Strict,
        )
    }
    val contexts: List<ContextManifest> = manifests.flatMap { it.contexts }
    return Manifest(contexts = contexts)
}

/**
 * The V10 Manifests of the services whose modules the [classpath] entries hold, read as one: each entry (a service's
 * `lib`, say) assembled by the node's own assembly ([ManifestLoader]) from the fragments of the modules whose fragment
 * the entry holds, over a class loader of that entry alone, so two services' entries that hold the same jars do not
 * meet. Without an entry, those of the modules on [parent], the tool's own class path. An entry without a module adds
 * nothing; a fragment that does not read, one that refers to a schema it does not hold (as a node refuses it at its
 * start: one an earlier version of the Wow Gradle plugin completed, whose module is rebuilt with this version), one
 * whose state or event body the read side refuses (the tool's stores bring the query side onto its class path, whose
 * compile the node's start asks, #7725), or fragments that conflict, fail, naming the entry.
 */
internal fun classpathManifests(
    classpath: List<String>,
    parent: ClassLoader,
    loaderOf: (List<String>, ClassLoader) -> ClassLoader = MigrationModels::classLoaderOf,
): Manifest {
    val contexts = classpath.ifEmpty { listOf(null) }.flatMap { entry ->
        val own = entry?.let { loaderOf(listOf(it), parent) as URLClassLoader }
        val loader = own ?: parent
        try {
            // An entry's modules are those whose fragment it holds itself, not one of the tool's.
            val providers = ModelProvider.load(loader).filter { own == null || own.findResource(it.fragment) != null }
            if (providers.isEmpty()) {
                return@flatMap emptyList()
            }
            val service = ServiceInfo(entry?.let { Path.of(it).fileName.toString() } ?: "migrate-data")
            try {
                ManifestLoader(loader).load(service, providers).contexts
            } catch (invalid: IllegalStateException) {
                throw MigrationException(
                    "The Manifest fragments of the modules in ${entry ?: "the tool's class path"} do not assemble: " +
                        invalid.message,
                ).apply { initCause(invalid) }
            }
        } finally {
            own?.close()
        }
    }
    return Manifest(contexts = contexts)
}

/**
 * Fails, naming them, when [manifest], assembled from the [classpath] modules' fragments, has none of the V10 contexts
 * [map] imports into: the service that hosts each is not on the class path.
 */
internal fun requireContexts(manifest: Manifest, map: MigrationMap, classpath: List<String>) {
    val present = manifest.contexts.map { it.name }.toSet()
    val missing = map.aggregates.map { it.to.substringBefore('.') }.distinct().filterNot { it in present }
    if (missing.isNotEmpty()) {
        throw MigrationException(
            "The configuration names no manifests, and the Manifest fragments of the modules on the classpath " +
                "${classpath.ifEmpty { listOf("(the tool's own)") }} hold no context $missing, which the map " +
                "imports into: add the lib of the service that hosts each to \"classpath\", or name its Manifest in " +
                "\"manifests\".",
        )
    }
}

/**
 * What a run connects to: the 9.x store (its event streams and snapshots), and the V10 log and snapshots of each context.
 * Each V10 store opens on its first use, which creates or checks its schema through a driver that blocks: the openers
 * suspend, and run that inside [blocking].
 */
internal interface MigrationConnections : Closeable {
    val source: NineXEventSource

    val snapshots: NineXSnapshotSource

    suspend fun logOf(context: String): EventLog

    suspend fun snapshotStoreOf(context: String): SnapshotStore

    /** The 9.x `PrepareKey`s. */
    val reservations: NineXReservationSource

    /** The V10 reservation store, one for every context, on the target backend; its schema created. */
    suspend fun reservationStore(): ReservationStore

    /** The batch reads and imports of the [reservationStore] on the target backend (#7954). */
    suspend fun reservationBatchOps(): ReservationBatchOps

    /** The V10 checkpoint store on the target backend, where the import's cut-over is kept; its schema created. */
    suspend fun checkpointStore(): CheckpointStore

    /** The 9.x compensation service's executions; null when the configuration names no compensation database. */
    val compensation: NineXCompensationSource? get() = null

    /** The V10 service's failure ledger on the target backend, its schema created; only with [compensation]. */
    suspend fun failureLedger(): FailureLedger =
        throw MigrationException("The configuration names no 9.x compensation.")

    /** The 9.x store the rollback export writes to: the source store. */
    val nineXTarget: NineXEventTarget get() = throw MigrationException("This run has no 9.x store to export to.")

    /** Where the target keeps the checkpoints named `target:<name>`, and its identity; its schema created. */
    suspend fun checkpointTable(): CheckpointTable =
        throw MigrationException("This run's target keeps no checkpoints: give \"checkpoint\" a file.")

    /**
     * The identities of the 9.x source, as [aggregates] and the compensation read it, and of the V10 target
     * ([StoreIdentities]) that the checkpoints record: the target's read from, or recorded once in, its checkpoint
     * table, whichever keeps the checkpoints (#9850).
     */
    suspend fun storeIdentities(aggregates: Collection<NineXAggregate>): StoreIdentities =
        StoreIdentities.of(sourceIdentity(aggregates), targetIdentity())

    /**
     * The 9.x source's part of [storeIdentities]: the UUID of each mapped event collection, and of the compensation's,
     * by collection name, null for one that does not exist.
     */
    suspend fun sourceIdentity(aggregates: Collection<NineXAggregate>): Map<String, String?> = blocking {
        source.identity(aggregates) + compensation?.identity().orEmpty()
    }

    /** The V10 target's part of [storeIdentities], read from or recorded in its checkpoint table. */
    suspend fun targetIdentity(): String {
        val table = checkpointTable()
        return blocking { table.identity() }
    }

    /** The target's lease store, where the runs of a checkpoint kept in the target take their roles; its schema created. */
    suspend fun leaseStore(): LeaseStore =
        throw MigrationException("This run's target keeps no checkpoints: give \"checkpoint\" a file.")
}

/**
 * The connections [configured] names: a 9.x MongoDB store, and a V10 log on PostgreSQL or MongoDB whose schema each
 * context's first use creates (with the configured partition count, which an existing log must already have), with
 * the snapshot store of each context and the reservation store on the same backend (their default names, as the
 * host's).
 */
internal class ConfiguredConnections(
    configured: MigrationConfig,
    /** The V10 types the run's map imports into: a MongoDB target opens their collections with its stores. */
    private val types: Collection<AggregateType> = emptyList(),
    private val mongoClient: (String) -> MongoClient = MongoClients::create,
    private val postgresDataSource: (() -> DataSource)? = null,
    private val openPostgresLeaseStore: (DataSource) -> LeaseStore = {
        PostgresLeaseStore(it).also { store -> store.createSchema() }
    },
    environment: (String) -> String? = System::getenv,
) : MigrationConnections {
    /** [configured] with its connection strings read from the environment where it says `env:NAME`: all it reads. */
    private val config: MigrationConfig = configured.resolved(environment)
    private val sourceClient: MongoClient = mongoClient(config.source.uri)
    private val targetClient: MongoClient? = Closing.onFailure(listOf(sourceClient)) {
        config.target.uri?.takeIf { config.target.type == TargetConfig.MONGO }?.let(mongoClient)
    }
    private val compensationClient: MongoClient? = Closing.onFailure(listOfNotNull(sourceClient, targetClient)) {
        config.compensation?.uri?.let(mongoClient)
    }
    private val openedClients: List<MongoClient> = listOfNotNull(sourceClient, targetClient, compensationClient)
    private val sourceDatabase = Closing.onFailure(openedClients) {
        sourceClient.getDatabase(config.source.database)
    }
    override val source: MongoNineXEventSource = Closing.onFailure(openedClients) {
        MongoNineXEventSource(sourceDatabase)
    }
    override val snapshots: NineXSnapshotSource = Closing.onFailure(openedClients) {
        MongoNineXSnapshotSource(sourceDatabase)
    }
    override val nineXTarget: NineXEventTarget = Closing.onFailure(openedClients) {
        MongoNineXEventTarget(sourceDatabase)
    }
    private val dataSource: Lazy<DataSource> = lazy {
        postgresDataSource?.invoke() ?: HikariDataSource().apply {
            jdbcUrl = config.target.jdbcUrl
            config.target.username?.let { username = it }
            config.target.password?.let { password = it }
            maximumPoolSize = config.target.poolSize
            poolName = "wow-migrate-data"
        }
    }
    private val logs = ConcurrentHashMap<String, EventLog>()

    /** A `mongo` target's database, which [TargetConfig] requires of it; unused by a `postgres` one. */
    private val targetDatabase: String = config.target.database.orEmpty()
    private val ddl: Ddl = config.target.ddl()
    private val sharding: MongoSharding = config.target.sharding()

    /**
     * Opens one of the target's stores with [open], which creates, checks or shards its schema as [ddl] and [sharding]
     * say: a refusal of the store's (a collection missing under `validate`, one recorded in another format, or sharded
     * by another key) ends the run as a [MigrationException] with the store's text, printed as `FAILED`. Each opener
     * runs it inside [blocking], on its first use: the schema's statements block, off the run's own thread; a later
     * use finds the store open and stays on its thread.
     */
    private fun <T> opened(open: () -> T): T = try {
        open()
    } catch (refused: MigrationException) {
        throw refused
    } catch (refused: IllegalStateException) {
        throw MigrationException("${refused.message}").apply { initCause(refused) }
    }

    /** [store], opened inside [blocking] on its first use; a later use finds it open and stays on its thread. */
    private suspend fun <T> openedOnce(store: Lazy<T>): T =
        if (store.isInitialized()) store.value else blocking { store.value }

    /** The names of the mapped V10 types of [context]. */
    private fun typesOf(context: String): List<String> = types.filter { it.context == context }.map { it.name }

    private fun openLog(context: String): EventLog = logs.computeIfAbsent(context) {
        val partitions = config.partitionsOf(context)
        opened {
            if (targetClient != null) {
                MongoEventLog(
                    targetClient,
                    targetDatabase,
                    context,
                    partitions,
                    options = MongoEventLogOptions(ddl = ddl, sharding = sharding),
                ).also { log ->
                    log.createSchema()
                    typesOf(context).forEach(log::createCollection)
                }
            } else {
                PostgresEventLog(dataSource.value, context, partitions).also { it.createSchema() }
            }
        }
    }

    override suspend fun logOf(context: String): EventLog = logs[context] ?: blocking { openLog(context) }

    private val snapshotStores = ConcurrentHashMap<String, SnapshotStore>()

    private fun openSnapshotStore(context: String): SnapshotStore = snapshotStores.computeIfAbsent(context) {
        opened {
            if (targetClient != null) {
                MongoSnapshotStore(targetClient, targetDatabase, context, ddl = ddl, sharding = sharding)
                    .also { store -> typesOf(context).forEach(store::createCollection) }
            } else {
                PostgresSnapshotStore(dataSource.value, context)
            }
        }
    }

    override suspend fun snapshotStoreOf(context: String): SnapshotStore =
        snapshotStores[context] ?: blocking { openSnapshotStore(context) }

    override val reservations: NineXReservationSource = Closing.onFailure(openedClients) {
        MongoNineXReservationSource(sourceDatabase)
    }

    private val reservationStore: Lazy<ReservationStore> = lazy {
        opened {
            if (targetClient != null) {
                MongoReservationStore(targetClient, targetDatabase, ddl = ddl, sharding = sharding)
                    .also { it.createSchema() }
            } else {
                PostgresReservationStore(dataSource.value).also { it.createSchema() }
            }
        }
    }

    override suspend fun reservationStore(): ReservationStore = openedOnce(reservationStore)

    private val reservationBatchOps: Lazy<ReservationBatchOps> = lazy {
        val store = reservationStore.value
        if (targetClient != null) {
            MongoReservationBatchOps(targetClient, targetDatabase, store)
        } else {
            PostgresReservationBatchOps(dataSource.value, store)
        }
    }

    override suspend fun reservationBatchOps(): ReservationBatchOps {
        reservationStore()
        return reservationBatchOps.value
    }

    private val checkpointStore: Lazy<CheckpointStore> = lazy {
        opened {
            if (targetClient != null) {
                MongoCheckpointStore(targetClient, targetDatabase, ddl = ddl).also { it.createSchema() }
            } else {
                PostgresCheckpointStore(dataSource.value).also { it.createSchema() }
            }
        }
    }

    override suspend fun checkpointStore(): CheckpointStore = openedOnce(checkpointStore)

    private val checkpointTable: Lazy<CheckpointTable> = lazy {
        opened {
            if (targetClient != null) {
                MongoCheckpointTable(targetClient, targetDatabase, ddl = ddl).also { it.createSchema() }
            } else {
                PostgresCheckpointTable(dataSource.value).also { it.createSchema() }
            }
        }
    }

    override suspend fun checkpointTable(): CheckpointTable = openedOnce(checkpointTable)

    private val leaseStore: Lazy<LeaseStore> = lazy {
        opened {
            if (targetClient != null) {
                MongoLeaseStore(targetClient, targetDatabase, ddl = ddl).also { it.createSchema() }
            } else {
                openPostgresLeaseStore(dataSource.value)
            }
        }
    }

    override suspend fun leaseStore(): LeaseStore = openedOnce(leaseStore)

    override val compensation: NineXCompensationSource? = Closing.onFailure(openedClients) {
        config.compensation?.let {
            MongoNineXCompensationSource((compensationClient ?: sourceClient).getDatabase(it.database))
        }
    }

    private val failureLedger: Lazy<FailureLedger> = lazy {
        val service = config.compensation?.service
            ?: throw MigrationException("The configuration names no 9.x compensation.")
        opened {
            if (targetClient != null) {
                MongoFailureLedger(targetClient, targetDatabase, service = service, ddl = ddl)
                    .also { it.createSchema() }
            } else {
                PostgresFailureLedger(dataSource.value, service = service).also { it.createSchema() }
            }
        }
    }

    override suspend fun failureLedger(): FailureLedger = openedOnce(failureLedger)

    override fun close() {
        val closeables = buildList<AutoCloseable> {
            add(sourceClient)
            targetClient?.let(::add)
            compensationClient?.let(::add)
            if (dataSource.isInitialized()) (dataSource.value as? AutoCloseable)?.let(::add)
            if (leaseStore.isInitialized()) (leaseStore.value as? AutoCloseable)?.let(::add)
        }
        Closing.inReverse(closeables)
    }
}
