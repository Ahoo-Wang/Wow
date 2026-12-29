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

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.query.PostgresQueryIndexes
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.Observer
import org.postgresql.util.PSQLException
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * The catalogue of a context's log on PostgreSQL: its partition counters and registry ([createSchema]), and the
 * table of each aggregate type, created and registered once in one transaction under an advisory lock when the log
 * first touches the type ([tableOf]), or only registered when the `ddl` creates nothing and the table exists, found in
 * the registry when another node created it ([existing], [register]), and made sure of again when it was dropped since
 * ([withTable]).
 */
internal class PostgresLogCatalog(
    private val dataSource: DataSource,
    private val context: String,
    private val partitions: Int,
    private val ddl: Ddl,
    private val tables: PostgresEventLogTables,
    /** The node's observer, told of a log table the start's check may not read. */
    private val observer: Observer = Observer.NONE,
) {
    /** The aggregate tables whose creation and registration this log has made sure of. */
    private val ensured = PostgresEnsuredTables<String, AggregateLogTable>()

    /** The aggregate tables whose format version this log has verified. */
    private val formatVerified: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The aggregate tables whose version and request unique keys this log has verified under `ddl: none`. */
    private val keysVerified: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Resolved non-default unique constraint names of this log's tables: `(table.base, constraint) -> key kind`. */
    private val uniqueKeys = ConcurrentHashMap<Pair<String, String>, LogUniqueKey>()

    /** The access schema the node serves for each aggregate, recorded as its walk when its table is created. */
    @Volatile
    var served: Map<String, String> = emptyMap()

    /** The aggregate tables of the context, as of the last read of the registry, in registry order. */
    @Volatile
    var registered: List<AggregateLogTable>? = null
        private set

    /**
     * See [PostgresEventLog.createSchema]. The counters are filled in the creation's transaction, under its lock
     * ([PostgresFormat.creating]): of two first starts, the second's insert runs once the first's has committed, finds
     * its counters and adds none, so the count after it is the stored one and the start of another count is refused
     * (#6750). Filled outside the lock, each start's insert could see the table empty and both counts open the log.
     */
    fun createSchema() {
        dataSource.autoCommitted { connection ->
            val structures = listOf(tables.partitionsBase, PostgresEventLogTables.REGISTRY)
                .map { it to PostgresEventLogTables.FORMAT }
            PostgresFormat.schema(connection, ddl, structures, tables.ddl()) {
                if (!hasPartitionCounters(connection)) {
                    checkNoSurvivingEntries(connection)
                    connection.createStatement().use { it.execute(tables.initializePartitions(partitions)) }
                }
            }
            if (ddl.creates) {
                // Read again on first use, with the tables created from now on.
                registered = null
            }
            verifyPartitionCounters(connection)
            verifyCountersGrant(connection)
            ensureServed(connection)
        }
    }

    /**
     * Verifies the context's partition counters cover exactly `0 until partitions` and that no log table holds
     * surviving entries in missing or higher partitions (#8746, #10550, #11138).
     */
    private fun verifyPartitionCounters(connection: Connection) {
        val existingIds = connection.prepareStatement("SELECT partition FROM ${tables.partitions} ORDER BY partition")
            .use { query -> query.executeQuery().use { rows -> rows.map { it.getInt(1) } } }
        if (existingIds.isEmpty()) {
            checkNoSurvivingEntries(connection)
            // None at all, under validate, is a schema applied without its counters, which auto writes: say
            // so, not that the count changed.
            error(
                "The log of $context has no partition counters (${tables.partitions} is empty): its schema " +
                    "was applied without them. ddl auto writes them at a start; where it refuses the tables for " +
                    "want of a format record, they were made by hand: let it make the whole schema in an " +
                    "empty one."
            )
        }
        check(existingIds.first() >= 0 && existingIds.last() < Partitioner.SLOTS) {
            "The log of $context has invalid partition counters $existingIds in ${tables.partitionsBase}. " +
                "Restore a complete backup, which holds ${tables.partitionsBase} and " +
                "${PostgresEventLogTables.REGISTRY} with the log's tables."
        }
        val expected = (0 until partitions).toList()
        if (existingIds == expected) {
            if (partitions < Partitioner.SLOTS) {
                checkNoSurvivingEntries(connection, missing = emptyList(), beyond = partitions)
            }
            return
        }
        val top = maxOf(partitions, existingIds.last() + 1)
        val existingSet = existingIds.toSet()
        val missing = (0 until top).filter { it !in existingSet }
        if (missing.isNotEmpty()) {
            checkNoSurvivingEntries(connection, missing = missing, beyond = top.takeIf { it < Partitioner.SLOTS })
        }
        val recorded = existingIds.last() + 1
        check(recorded == partitions) {
            "The log of $context has $recorded partitions, not $partitions: changing it is a repartition."
        }
        error(
            "The log of $context lacks partition counters $missing in ${tables.partitionsBase} " +
                "(expected 0..${partitions - 1}). Restore a complete backup, which holds ${tables.partitionsBase} and " +
                "${PostgresEventLogTables.REGISTRY} with the log's tables."
        )
    }

    /**
     * Verifies, taking no lock and writing nothing, that this store's account may `UPDATE` `sequence` on the context's
     * partition counters table, which every append bumps (#8756). Uses `has_column_privilege`, so both table-level
     * `UPDATE` and column-level `UPDATE (sequence)` satisfy it.
     */
    private fun verifyCountersGrant(connection: Connection) {
        val granted = connection.prepareStatement(CHECK_COUNTERS_UPDATE).use { query ->
            query.setString(1, tables.partitions)
            query.executeQuery().use { rows ->
                rows.next()
                rows.getBoolean(1)
            }
        }
        check(granted) {
            "This store's account may not update the partition counters table ${tables.partitionsBase} of $context, " +
                "which every append updates to allocate a sequence. Grant the store's account UPDATE on " +
                "${tables.partitionsBase}."
        }
    }

    private fun hasPartitionCounters(connection: Connection): Boolean =
        connection.prepareStatement("SELECT 1 FROM ${tables.partitions} LIMIT 1").use { query ->
            query.executeQuery().use { it.next() }
        }

    /**
     * Refuses to initialize or treat an empty counter table as a new log when any log table of [context] still holds
     * stream entries (#8746): filling counters at sequence 0 under surviving entries would leave every append
     * answering Unknown, head null and tails delivering nothing. The tables are those the database has ([logTables]),
     * not those the registry lists: a restore that lost the counters may have lost the registry's rows too (#10550).
     */
    private fun checkNoSurvivingEntries(connection: Connection) {
        for (table in logTables(connection)) {
            val (partition, sequence) = highestEntry(connection, table, minPartition = 0, skipDenied = false) { e ->
                val remedy = if (e.sqlState == INSUFFICIENT_PRIVILEGE) {
                    "refusing to initialize counters at sequence 0. Grant the store's account SELECT on $table."
                } else {
                    refusedCounters
                }
                "The log of $context has no partition counters (${tables.partitionsBase} is empty or missing), and " +
                    "$table, a log table of it by its name, could not be read for entries (${e.message}): $remedy"
            } ?: continue
            error(
                "The log of $context has no partition counters (${tables.partitionsBase} is empty or missing), while " +
                    "$table still holds entries (partition $partition up to sequence $sequence): $refusedCounters"
            )
        }
    }

    /**
     * Refuses to start with [partitions] partitions while any log table of [context] ([logTables]) still holds entries
     * in [missing] counters or at or above [beyond] (#11138). When [missing] is empty (all `0 until partitions`
     * counters are present), a `42501` privilege refusal on an individual table is told to [observer], logged as a
     * warning and skipped so per-type append-time grant refusals (#8088) keep working while readable tables are still
     * checked.
     */
    private fun checkNoSurvivingEntries(connection: Connection, missing: List<Int>, beyond: Int?) {
        val skipDenied = missing.isEmpty()
        for (table in logTables(connection)) {
            val unreadable: (SQLException) -> String = { failure ->
                val remedy = if (failure.sqlState == INSUFFICIENT_PRIVILEGE) {
                    "Grant the store's account SELECT on $table."
                } else {
                    "Restore a complete backup, which holds ${tables.partitionsBase} and " +
                        "${PostgresEventLogTables.REGISTRY} with the log's tables."
                }
                "The log of $context could not verify $table for surviving entries beyond or outside its counters " +
                    "in ${tables.partitionsBase} (${failure.message}): refusing to start with $partitions " +
                    "partitions. $remedy"
            }
            val found = missing.takeIf { it.isNotEmpty() }?.let {
                highestMissingEntry(connection, table, it, unreadable)
            } ?: beyond?.let {
                highestEntry(connection, table, minPartition = it, skipDenied = skipDenied, unreadable = unreadable)
            } ?: continue
            val (partition, sequence) = found
            error(
                "The log of $context has no counter of partition $partition (${tables.partitionsBase}), while " +
                    "$table still holds entries up to sequence $sequence: refusing to start with $partitions " +
                    "partitions. Restore a complete backup, which holds ${tables.partitionsBase} and " +
                    "${PostgresEventLogTables.REGISTRY} with the log's tables."
            )
        }
    }

    /**
     * The names of [context]'s log tables visible on `search_path`, found by their shape
     * ([PostgresIdentifiers.matchesContext]) whether or not the registry lists them (#10550, #11145). One it lists
     * for another context is left out: cut and hashed within the context, the names of two long contexts' tables are of
     * one shape. Without its row such a table cannot be told from this context's own, and counts as one.
     */
    private fun logTables(connection: Connection): List<String> {
        val named = connection.prepareStatement(TABLES_NAMED).use { query ->
            query.setString(1, PostgresIdentifiers.scanPrefix(PostgresEventLogTables.PREFIX, context))
            query.executeQuery().use { rows -> rows.map { it.getString(1) } }
        }.filter { PostgresIdentifiers.matchesContext(PostgresEventLogTables.PREFIX, context, it) }
        if (named.isEmpty() || !PostgresFormat.finds(connection, PostgresEventLogTables.REGISTRY)) return named
        return named.filter { table -> holderOf(connection, table).let { it == null || it.first == context } }
    }

    /**
     * The highest stream position in [table] at or above [minPartition], partition and sequence, null when it holds
     * none; voids (`partition = -1`) are ignored. A table PostgreSQL does not let this read as a log's, by its columns
     * or its grants (unless [skipDenied] warns and skips `42501`), is refused. Any other failure is thrown as it is
     * (retried when called inside the creation transaction, or propagated to the caller).
     */
    private fun highestEntry(
        connection: Connection,
        table: String,
        minPartition: Int,
        skipDenied: Boolean,
        unreadable: (SQLException) -> String,
    ): Pair<Int, Long>? = try {
        connection.prepareStatement(
            "SELECT partition, sequence FROM ${PostgresQueryIndexes.quoteIdentifier(table)} WHERE partition >= ? " +
                "ORDER BY partition DESC, sequence DESC LIMIT 1",
        ).use { query ->
            query.setInt(1, minPartition)
            query.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) to rows.getLong(2) else null }
        }
    } catch (failure: SQLException) {
        if (skipDenied && failure.sqlState == INSUFFICIENT_PRIVILEGE) {
            observer.observed(NodeStepFailed.of(NodeStepFailed.Step.LOG_CATALOG, table, failure))
            log.warn(
                "Skipped higher-partition entry check on {} for context {}: the store's account lacks SELECT on {} " +
                    "({}). Grant SELECT on {} so startup can verify no higher-partition entries survive.",
                table,
                context,
                table,
                failure.message,
                table,
            )
            return null
        }
        if (failure.sqlState?.startsWith(ACCESS_RULE_VIOLATION_CLASS) != true) throw failure
        throw IllegalStateException(unreadable(failure), failure)
    }

    /** The first surviving stream position in [table] among [missing] partitions (highest partition first), or null. */
    private fun highestMissingEntry(
        connection: Connection,
        table: String,
        missing: List<Int>,
        unreadable: (SQLException) -> String,
    ): Pair<Int, Long>? = try {
        val quoted = PostgresQueryIndexes.quoteIdentifier(table)
        connection.prepareStatement(
            "SELECT m.p, e.sequence FROM unnest(?::integer[]) AS m(p) " +
                "CROSS JOIN LATERAL (SELECT sequence FROM $quoted WHERE partition = m.p ORDER BY sequence DESC LIMIT 1) " +
                "AS e LIMIT 1",
        ).use { query ->
            query.setArray(1, connection.createArrayOf("integer", missing.sortedDescending().toTypedArray()))
            query.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) to rows.getLong(2) else null }
        }
    } catch (failure: SQLException) {
        if (failure.sqlState?.startsWith(ACCESS_RULE_VIOLATION_CLASS) != true) throw failure
        throw IllegalStateException(unreadable(failure), failure)
    }

    private val refusedCounters: String
        get() = "refusing to initialize counters at sequence 0. Restore a complete backup, which holds " +
            "${tables.partitionsBase} and ${PostgresEventLogTables.REGISTRY} with the log's tables."

    /**
     * Under a `ddl` that checks, makes sure of the table of each type the node serves ([served]) that the registry
     * lists, as its first use would ([tableOf]): what a log checks as it starts, so a key or an index of one that differs
     * refuses the start (#7686). A type the registry does not list yet has its table made sure of at its first use.
     */
    private fun ensureServed(connection: Connection) {
        if (!ddl.checks || served.isEmpty()) return
        val listed = register(connection).mapTo(HashSet()) { it.aggregate }
        served.keys.filter { it in listed }.forEach { tableOf(connection, it) }
    }

    /** See [PostgresEventLog.createTable]. */
    fun createTable(aggregateName: String) {
        dataSource.autoCommitted { tableOf(it, aggregateName) }
    }

    /** The table of [aggregate], created and registered when this log has not yet made sure it is. */
    fun tableOf(connection: Connection, aggregate: String): AggregateLogTable =
        ensured.getIfPresent(aggregate) { ensure(connection, tables.aggregate(aggregate)) }
            ?: tables.aggregate(aggregate)

    fun tableOf(connection: Connection, type: AggregateType): AggregateLogTable {
        require(type.context == context) { "$type is not in context $context." }
        return tableOf(connection, type.name)
    }

    /**
     * Runs [block] on [type]'s table. When the table is gone (`42P01`: dropped since this log made sure of it, by a
     * test or a migration), the statement ran nothing: it makes sure of the table again and runs [block] once more.
     * Being inline, [block] is compiled in twice at every call site, and its second copy runs only on that path, on the
     * table just made again, so a test reaches its rows with a writer between the making and the read
     * (`PostgresAggregateReadsTest`).
     */
    // Inline, as it was a private member of the log: every append and read runs through it, and a lambda passed to a
    // function that is not inline is an object per call. Being internal, it reaches the cache through [forget].
    internal inline fun <T> withTable(
        connection: Connection,
        type: AggregateType,
        block: (AggregateLogTable) -> T,
    ): T {
        val table = tableOf(connection, type)
        return try {
            block(table)
        } catch (failure: PSQLException) {
            if (failure.sqlState != UNDEFINED_TABLE) throw failure
            forget(type.name, table)
            block(tableOf(connection, type))
        }
    }

    /**
     * Claims [table]'s format, creates it and records it in the registry, in one transaction under an advisory lock,
     * so that nodes creating tables at once neither race the format record nor two aggregates take one table name.
     * A [ddl] that creates nothing still records an existing table ([ensureRecord]): the tails find a table only there.
     * Returns `null` when [ddl] creates nothing and [table] does not exist, so [ensured] never caches it.
     */
    private fun ensure(connection: Connection, table: AggregateLogTable): AggregateLogTable? {
        val checked = PostgresFormat.schemaCreated(
            connection,
            ddl,
            listOf(table.base to PostgresEventLogTables.FORMAT),
            listOf(table.ddl()),
        ) { created ->
            record(connection, table, created = table.base in created)
        }
        return table.takeIf { checked && (ddl.creates || ensureRecord(connection, table)) }
    }

    /**
     * Records [table] in the registry, keeping a record already there, and refuses a table name another aggregate
     * holds. The registry's keys, `(context, aggregate)` and the table name, make two nodes recording at once leave one
     * record, which the check then reads. Only a newly created table ([created]) records a completed access walk
     * (#8765): re-recording an already-existing table leaves `access_walk` null so the walk stamps any unstamped
     * history.
     */
    private fun record(connection: Connection, table: AggregateLogTable, created: Boolean) {
        connection.prepareStatement(tables.register).use { register ->
            register.setString(1, context)
            register.setString(2, table.aggregate)
            register.setString(3, table.base)
            val walk = if (created) {
                served[table.aggregate]?.let { PostgresAccessWalks.textOf(AccessWalk.created(it)) }
            } else {
                null
            }
            register.setString(4, walk)
            register.executeUpdate()
        }
        checkHeld(table, holderOf(connection, table.base))
    }

    /** Refuses [table] unless [holder], who the registry says holds its name, is its own aggregate. */
    private fun checkHeld(table: AggregateLogTable, holder: Pair<String, String>?) {
        checkNotNull(holder) {
            "The aggregate ${table.aggregate} of $context is recorded in ${PostgresEventLogTables.REGISTRY} with " +
                "another log table than ${table.base}."
        }
        check(holder == context to table.aggregate) {
            "The aggregate ${table.aggregate} of $context takes the log table ${table.base}, " +
                "which the aggregate ${holder.second} of ${holder.first} has."
        }
    }

    /**
     * Under a [ddl] that creates nothing, the registry record of [table], which the tails read to find it: written when
     * missing, since a record is data an account without DDL rights may still insert, as `auto` writes it when it
     * creates the table. A table that does not exist, which `none` lets pass, is not recorded: its first use fails on
     * it, where a record would fail every tail of the context. A record that cannot be written is refused, naming it,
     * rather than leaving the table's entries to no tail; a transient failure is thrown as it is.
     */
    private fun ensureRecord(connection: Connection, table: AggregateLogTable): Boolean {
        if (!PostgresSchema.exists(connection, table.log, PostgresSchema.Kind.TABLE)) return false
        val holder = holderOf(connection, table.base)
        if (holder != null) {
            checkHeld(table, holder)
            return true
        }
        try {
            record(connection, table, created = false)
        } catch (failure: SQLException) {
            if (PostgresFailures.isTransient(failure)) throw failure
            throw IllegalStateException(
                "The log table ${table.base} of ${table.aggregate} in $context has no record in " +
                    "${PostgresEventLogTables.REGISTRY}, where the tails find it, and ddl ${ddl.name.lowercase()} " +
                    "could not write it (${failure.message}). Grant the store's account INSERT on " +
                    "${PostgresEventLogTables.REGISTRY}: the store then writes the record itself.",
                failure,
            )
        }
        return true
    }

    /** Who holds the name [table] in the registry, context and aggregate; null when no record has it. */
    private fun holderOf(connection: Connection, table: String): Pair<String, String>? =
        connection.prepareStatement(tables.holder).use { query ->
            query.setString(1, table)
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) to rows.getString(2) else null }
        }

    /**
     * The table of [type] when it exists: one this log made sure of, or one the registry lists, read again when this
     * log does not know it; null before its first append. It creates nothing.
     */
    fun existing(connection: Connection, type: AggregateType): AggregateLogTable? {
        require(type.context == context) { "$type is not in context $context." }
        return ensured.values.firstOrNull { it.aggregate == type.name }
            ?: known(connection).firstOrNull { it.aggregate == type.name }
            ?: register(connection).firstOrNull { it.aggregate == type.name }
    }

    /**
     * The aggregate tables of the context as the registry was last read, read again while the format of one of them is
     * not checked for good: a table that did not exist then may be made in a format this version does not read.
     */
    fun known(connection: Connection): List<AggregateLogTable> =
        registered?.takeIf { listed -> listed.all { it.base in formatVerified } } ?: register(connection)

    /** Reads the registry again: the aggregate tables of the context, in registry order. */
    fun register(connection: Connection): List<AggregateLogTable> {
        val names = connection.prepareStatement(tables.registered).use { query ->
            query.setString(1, context)
            query.executeQuery().use { rows -> rows.map { it.getString(1) } }
        }
        val resolved = names.map { tables.aggregate(it) }
        val unverified = resolved.filter { it.base !in formatVerified }
        if (unverified.isNotEmpty()) {
            formatVerified += PostgresFormat.validateRegistered(
                connection,
                ddl,
                unverified.map { it.base to PostgresEventLogTables.FORMAT },
            )
        }
        return resolved.also { registered = it }
    }

    /**
     * Classifies [constraint] reported by PostgreSQL on a `23505` violation of [table] into its version key, its
     * request key, or another key. Wow's default names are recognized without touching PostgreSQL; any other name is
     * resolved once from `pg_index` on [connection] (which must be healthy and autocommit) and cached until [forget].
     */
    fun uniqueKeyOf(connection: Connection, table: AggregateLogTable, constraint: String): LogUniqueKey {
        if (constraint == table.versionKey) return LogUniqueKey.VERSION
        if (constraint == table.requestKey) return LogUniqueKey.REQUEST
        val cacheKey = table.base to constraint
        uniqueKeys[cacheKey]?.let { return it }
        val columns = PostgresKeys.uniqueKeyColumns(connection, table.log, constraint) ?: return LogUniqueKey.OTHER
        val kind = when (columns) {
            VERSION_KEY_COLUMNS -> LogUniqueKey.VERSION
            REQUEST_KEY_COLUMNS -> LogUniqueKey.REQUEST
            else -> LogUniqueKey.OTHER
        }
        uniqueKeys[cacheKey] = kind
        return kind
    }

    /**
     * Under a `ddl` that skips startup key checks, makes sure [table] has its version and request unique keys before
     * its first append or void in this process: one `pg_index` query per table, never remembered on refusal so a key
     * restored afterwards is taken without a restart. A table that does not resolve on `search_path` is left to the
     * write's `42P01` and missing-table refusal. Dropping or replacing a verified table's key while the node runs with
     * no `42P01` in between bypasses Wow and is outside the premise.
     */
    fun requireKeys(connection: Connection, table: AggregateLogTable) {
        if (ddl.checks || table.base in keysVerified) return
        val unique = PostgresKeys.uniqueKeys(connection, table.log) ?: return
        val missing = buildList {
            if (VERSION_KEY_COLUMNS !in unique) {
                add("${table.versionKey} on (${AggregateLogTable.VERSION_KEY.joinToString()})")
            }
            if (REQUEST_KEY_COLUMNS !in unique) {
                add("${table.requestKey} on (${AggregateLogTable.REQUEST_KEY.joinToString()})")
            }
        }
        check(missing.isEmpty()) {
            "${table.base} has no unique key for ${missing.joinToString(" and ")}; this version of Wow relies on " +
                "them to refuse a duplicate version or request. Restore each missing key as Wow's schema creates it, " +
                "or start from an empty store."
        }
        keysVerified += table.base
    }

    /** Forgets that [aggregate]'s [table] was made sure of: it is made sure of again on its next use. */
    fun forget(aggregate: String, table: AggregateLogTable) {
        ensured.forget(aggregate, table)
        formatVerified.remove(table.base)
        keysVerified.remove(table.base)
        uniqueKeys.keys.removeIf { it.first == table.base }
    }

    /** Forgets any ensured table of [aggregate] without re-ensuring it. */
    fun forget(aggregate: String) {
        ensured.forget(aggregate)
        val base = tables.aggregate(aggregate).base
        formatVerified.remove(base)
        keysVerified.remove(base)
        uniqueKeys.keys.removeIf { it.first == base }
    }

    internal companion object {
        private val log = LoggerFactory.getLogger(PostgresEventLog::class.java)

        /**
         * The partition count the log of [tables]' context was created with: the one its counters have. Null when there
         * is no log yet, and when its counters are of no valid count or the store's account may not read them: the
         * schema's creation ([createSchema]) then refuses the start, naming the cause. Any other failure is thrown, so
         * that a log out of reach is not taken for a new one. It writes nothing.
         */
        fun persistedPartitions(dataSource: DataSource, tables: PostgresEventLogTables): Int? {
            val counted = try {
                dataSource.autoCommitted(durable = false) { connection ->
                    if (!PostgresFormat.finds(connection, tables.partitionsBase)) return null
                    connection.prepareStatement("SELECT partition FROM ${tables.partitions} ORDER BY partition")
                        .use { query -> query.executeQuery().use { rows -> rows.map { it.getInt(1) } } }
                }
            } catch (failure: SQLException) {
                // Dropped since it was found, or not this account's to read.
                if (failure.sqlState != UNDEFINED_TABLE && failure.sqlState != INSUFFICIENT_PRIVILEGE) throw failure
                return null
            }
            if (counted.isEmpty() || counted.first() < 0 || counted.last() >= Partitioner.SLOTS) return null
            return (counted.last() + 1).takeIf(Partitioner::isValidPartitions)
        }

        /** SQLSTATE `42P01`: a table the statement names does not exist; the statement ran nothing. */
        const val UNDEFINED_TABLE = "42P01"

        /** SQLSTATE `23505`: a unique constraint or unique index refused a duplicate key. */
        const val UNIQUE_VIOLATION = "23505"

        /** SQLSTATE class `42`: a statement that does not fit the table it names, or that its grants do not allow. */
        private const val ACCESS_RULE_VIOLATION_CLASS = "42"

        /** SQLSTATE `42501`: the account lacks the privilege a statement asks for. */
        private const val INSUFFICIENT_PRIVILEGE = "42501"

        /** The tables visible on `search_path` whose names begin with a prefix, those the account may not read included. */
        private const val TABLES_NAMED =
            "SELECT c.relname FROM pg_class c " +
                "WHERE pg_table_is_visible(c.oid) AND c.relkind IN ('r', 'p') AND starts_with(c.relname, ?) " +
                "ORDER BY c.relname"

        private val VERSION_KEY_COLUMNS = AggregateLogTable.VERSION_KEY.toSet()
        private val REQUEST_KEY_COLUMNS = AggregateLogTable.REQUEST_KEY.toSet()

        private const val CHECK_COUNTERS_UPDATE =
            "SELECT has_column_privilege(to_regclass(?), 'sequence', 'UPDATE')"
    }
}

/** Which unique key of an [AggregateLogTable] PostgreSQL reported on a `23505` violation. */
internal enum class LogUniqueKey { VERSION, REQUEST, OTHER }
