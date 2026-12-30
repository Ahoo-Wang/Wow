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

package me.ahoo.wow.postgres

import kotlinx.coroutines.Dispatchers
import me.ahoo.wow.postgres.ledger.PostgresFailureLedger
import me.ahoo.wow.postgres.query.PostgresPool
import me.ahoo.wow.postgres.query.PostgresQueries
import me.ahoo.wow.postgres.reservation.PostgresReservationStore
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.postgres.subscription.PostgresCheckpointStore
import me.ahoo.wow.postgres.subscription.PostgresDatabaseLife
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore
import me.ahoo.wow.postgres.timer.PostgresTimerStore
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.spi.config.ProviderOption
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.SnapshotTailReader
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.store.CoveredSnapshots
import me.ahoo.wow.spi.store.CoveringCheckpoints
import me.ahoo.wow.spi.store.HeldLogs
import me.ahoo.wow.spi.store.Opened
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StorePool
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.timer.TimerStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The PostgreSQL stores (`wow.stores.<name>.type: postgres`), each over the application's `DataSource`
 * that its `data-source` option names, else the only one, and its queries over the one its `query-data-source` option
 * names, else the same; its `append-timeout` option bounds an append, its statement and the locks it waits for
 * ([PostgresEventLogOptions.DEFAULT_APPEND_TIMEOUT] when not set), and its `operation-timeout` option each of its other
 * calls ([PostgresTimeouts.OPERATION] when not set). The wait for a connection counts against the append's bound, but
 * only the pool ends it. Found by `ServiceLoader`.
 */
internal class PostgresStoreProvider : StoreProvider {
    override val type: String = TYPE

    override val requirement: String = "wow-postgres on the classpath and a DataSource bean"

    override fun available(config: StoreConfig): Boolean = config.resources.has(DataSource::class.java)

    override val options: List<ProviderOption<*>> =
        listOf(DATA_SOURCE, QUERY_DATA_SOURCE, APPEND_TIMEOUT, OPERATION_TIMEOUT)

    override fun open(config: StoreConfig): Store {
        val dataSource = config.resources.resource(
            DataSource::class.java,
            config.settings.option(DATA_SOURCE),
            "${config.key}.${DATA_SOURCE.key}",
        )
        val queries = config.settings.option(QUERY_DATA_SOURCE)?.let { name ->
            config.resources.resource(DataSource::class.java, name, "${config.key}.${QUERY_DATA_SOURCE.key}")
        }
        val timeout = config.settings.option(OPERATION_TIMEOUT)
        // JDBC's network timeout is whole milliseconds in an Int, and 0 is none: a bound past it, or none, is refused.
        configCheck(
            timeout.inWholeMilliseconds in 1..Int.MAX_VALUE,
            "${config.key}.${OPERATION_TIMEOUT.key}",
            timeout,
            "Set it (or wow.$TYPE.${OPERATION_TIMEOUT.key}) to at least a millisecond and at most " +
                "${Int.MAX_VALUE.milliseconds}: a call of the store waits that long for a reply at most.",
        ) { "The operation timeout of the PostgreSQL store ${config.name} cannot be $timeout." }
        val append = config.settings.option(APPEND_TIMEOUT)
        // Its network timeout and its statement_timeout are whole milliseconds in an Int, as the operation timeout's.
        configCheck(
            append.inWholeMilliseconds in 1..Int.MAX_VALUE,
            "${config.key}.${APPEND_TIMEOUT.key}",
            append,
            "Set it (or wow.$TYPE.${APPEND_TIMEOUT.key}) to at least a millisecond and at most " +
                "${Int.MAX_VALUE.milliseconds}: an append takes that long at most. Its wait for a connection counts, " +
                "but only the pool ends that wait: spring.datasource.hikari.connection-timeout should not exceed it.",
        ) { "The append timeout of the PostgreSQL store ${config.name} cannot be $append." }
        return PostgresStore(config, dataSource, queries ?: dataSource, timeout, append)
    }

    companion object {
        const val TYPE = "postgres"

        /** The option naming the store's `DataSource` bean. */
        val DATA_SOURCE = ProviderOption.string(
            "data-source",
            "the name of the DataSource bean the store opens over; the only one when not set.",
        ).perInstance()

        /**
         * The option naming the `DataSource` bean the store's snapshot and `events` queries read through:
         * a pool of their own, so a query never holds a connection the appends wait for, or a read replica's.
         */
        val QUERY_DATA_SOURCE = ProviderOption.string(
            "query-data-source",
            "the name of the DataSource bean the store's snapshot and events queries read through, so they do not " +
                "take the appends' connections; the store's data-source when not set.",
        ).perInstance()

        /**
         * The option bounding an append: its statements and their locks, from the call's start. Its wait for a
         * connection counts against the bound, but the pool alone bounds that wait.
         */
        val APPEND_TIMEOUT = ProviderOption.duration(
            "append-timeout",
            "how long an append may take, its statement and the locks it waits for: below the default wait timeout, " +
                "so a command appending while the database is stalled is answered before its wait ends. The server " +
                "cancels the statement at the bound, so it commits nothing. The wait for a connection counts against " +
                "it, but only the pool ends that wait: spring.datasource.hikari.connection-timeout should not exceed " +
                "it.",
            PostgresEventLogOptions.DEFAULT_APPEND_TIMEOUT,
        )

        /** The option bounding each of the store's calls besides the schema's, the appends' and the queries'. */
        val OPERATION_TIMEOUT = ProviderOption.duration(
            "operation-timeout",
            "how long each call of a PostgreSQL store may wait for a reply besides the schema's statements " +
                "(5 minutes), the appends (append-timeout) and the queries (their own statement_timeout): a reply lost on the way fails the call, " +
                "and its connection, instead of blocking it forever.",
            PostgresTimeouts.OPERATION,
        )
    }
}

/**
 * A store on PostgreSQL over [dataSource]: each context its own log, snapshot and timer tables; the checkpoints,
 * leases, failure ledger and reservations shared. Its log appends straight to the database: one
 * autocommit statement allocates the sequence; under load the node's append queue gathers a partition's appends
 * into one statement. Its queries read through
 * [queryDataSource], [dataSource] unless the store names another.
 */
internal class PostgresStore(
    config: StoreConfig,
    val dataSource: DataSource,
    val queryDataSource: DataSource = dataSource,
    val operationTimeout: Duration = PostgresTimeouts.OPERATION,
    appendTimeout: Duration = PostgresEventLogOptions.DEFAULT_APPEND_TIMEOUT,
) : Store(config) {
    private val ddl = config.ddl

    /** The settings of every log this store opens, bound once from its configuration. */
    private val logOptions = PostgresEventLogOptions(
        pollInterval = config.polling.interval,
        maxPollInterval = config.polling.maxInterval,
        ddl = ddl,
        appendTimeout = appendTimeout,
    )

    /** What this store does about asynchronous commits: nothing until it opens more than snapshots ([facts]). */
    private val commits = CommitCheck(name, config.development, holdsFacts = false)

    /**
     * [dataSource] for the stores: each connection bounded by the operation timeout ([PostgresTimeouts]) and judged by
     * [commits]. One instance for them all: the log and the snapshots answer tails together only over the same one.
     */
    private val timed = PostgresTimeouts.timed(dataSource, operationTimeout, commits)

    private val pool = PostgresPool(dataSource, queryDataSource)
    private val queries = PostgresQueries(this)

    override val location: Any get() = dataSource

    override val durable: Boolean get() = true

    private val heldLogs = PostgresHeldLogs(timed)

    /**
     * Its pools ([PostgresPool]), its queries ([PostgresQueries]), its covered snapshot writes ([covered]) and the logs
     * it holds ([PostgresHeldLogs]).
     */
    override fun <F : Any> facet(type: Class<F>): F? = when (type) {
        StorePool::class.java -> type.cast(pool)
        StoreQueries::class.java -> type.cast(queries)
        CoveredSnapshots::class.java -> type.cast(covering)
        HeldLogs::class.java -> type.cast(heldLogs)
        else -> null
    }

    /** The contexts whose snapshot writes the node covered ([CoveredSnapshots]): their batches commit asynchronously. */
    private val covered: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val covering = CoveredSnapshots { context ->
        // Its checkpoints are facts, whether or not the store opened them as a port of their own ([facts]).
        commits.requireDurable()
        covered += context
        snapshotStores[context]?.covered = true
        coveringCheckpoints
    }

    private val checkpointStore = PostgresCheckpointStore(timed, ddl = ddl)
    private val databaseLife = PostgresDatabaseLife(timed, ddl = ddl)

    /** The covering checkpoints: the store's own, each batch saved in the crash-life it names alone. */
    private val coveringCheckpoints = object : CoveringCheckpoints {
        override suspend fun life(): String = databaseLife.life()

        override suspend fun saveAll(life: String, group: CheckpointGroup, checkpoints: List<Checkpoint>): Boolean =
            checkpointStore.saveAllWhile(group, checkpoints) { databaseLife.isCurrent(it, life) }
    }

    private val versionChecked = AtomicBoolean(false)

    internal fun checkServerVersionOnce() {
        PostgresServerVersion.checkOnce(versionChecked, timed, name, config.observer)
    }

    private fun <P : Any> opened(port: P, createSchema: () -> Unit): Opened<P> = Opened.of(port) {
        checkServerVersionOnce()
        createSchema()
    }

    /** [opened] for what nothing builds again once it is lost, as a log does a snapshot: [commits] judges from here on. */
    private fun <P : Any> facts(port: P, createSchema: () -> Unit): Opened<P> {
        commits.requireDurable()
        return opened(port, createSchema)
    }

    override fun openCheckpoints(): Opened<CheckpointStore> =
        facts(checkpointStore, checkpointStore::createSchema)

    override fun openLeases(): Opened<LeaseStore> =
        PostgresLeaseStore(
            timed,
            clock = config.clock,
            ddl = ddl,
            operationTimeout = operationTimeout,
            observer = config.observer,
        ).let { facts(it, it::createSchema) }

    override fun openLedger(): Opened<FailureLedger> =
        PostgresFailureLedger(timed, service = config.service, ddl = ddl).let { facts(it, it::createSchema) }

    override fun openReservations(): Opened<ReservationStore> =
        PostgresReservationStore(timed, ddl = ddl).let { facts(it, it::createSchema) }

    private val logs = ConcurrentHashMap<String, PostgresEventLog>()
    private val snapshotStores = ConcurrentHashMap<String, PostgresSnapshotStore>()

    /** A pooled connection that is valid within a second: the store answers. */
    override suspend fun probe() {
        val valid = Dispatchers.IO.jdbcRead { dataSource.connection.use { it.isValid(PROBE_TIMEOUT_SECONDS) } }
        check(valid) { "$this answered no valid connection." }
    }

    /** One statement over this store's log and snapshots of [context], which share its database. */
    override fun openSnapshotTails(context: String): SnapshotTailReader? {
        val log = logs[context] ?: return null
        val snapshots = snapshotStores[context] ?: return null
        return log.snapshotTailsWith(snapshots)
    }

    override fun openLog(context: String, partitions: Int): Opened<EventLog> =
        PostgresEventLog(timed, context, partitions, options = logOptions, observer = config.observer)
            .also { logs[context] = it }.let { facts(it, it::createSchema) }

    /** The table that tells a crash is made with the snapshots a crash may lose: a store that covers none has none. */
    override fun openSnapshots(context: String): Opened<SnapshotStore> =
        PostgresSnapshotStore(timed, context, ddl = ddl, store = name).also {
            it.covered = context in covered
            snapshotStores[context] = it
        }.let { store ->
            opened(store) {
                store.createSchema()
                if (store.covered) databaseLife.createSchema()
            }
        }

    override fun openTimers(context: String, partitions: Int): Opened<TimerStore> =
        PostgresTimerStore(timed, context, ddl = ddl).let { facts(it, it::createSchema) }

    private companion object {
        /** How long a probe's connection has to prove valid, in seconds. */
        const val PROBE_TIMEOUT_SECONDS = 1
    }
}
