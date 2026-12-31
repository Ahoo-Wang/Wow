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

package me.ahoo.wow.query.tck

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.store.QueryIndexNames
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.query.store.StoreQueryBindings
import me.ahoo.wow.query.store.StoreQueryIndexes
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The contract of a store's index capability ([StoreQueryIndexes], #8435), held for every store — both snapshot
 * ([SnapshotQueryIndexManagementSpec]) and event-log ([EventQueryIndexManagementSpec]) queries — with the same cases:
 * a planned index is built once and never again; a changed definition is another index, built beside the one it
 * replaces, which stays valid until it is dropped, and is dropped only once the plan is valid; a build another manager
 * runs is answered as building, at once, never waited for; an interrupted build is built again; no index of a name
 * the store does not manage is dropped; and no build or drop holds back the reads and writes of the table or
 * collection, behind a transaction that holds it for long: a build or a drop there waits, building, or is put off
 * until the transaction ends, as the store does it.
 *
 * A store's test gives its queries under each `ddl` ([queries]), and the fixtures only a store can make: a build
 * held while it runs ([holdBuild]), a long transaction that holds its table ([holdWrites]), an index whose build was
 * interrupted ([interrupt]), an index of its operator's own ([operatorIndex]), the names of every index the table
 * holds ([indexNames]) and an index's identity, which a build gives anew ([identity]).
 */
@WowSpi
abstract class QueryIndexManagementSpec {
    /** The aggregate type of this test: a fresh context, so each test has its own table or collection. */
    protected val type: AggregateType =
        AggregateType("tck_" + UUID.randomUUID().toString().replace("-", "").take(CONTEXT_SUFFIX), "order")

    /** The store's queries, opened with [ddl] as its `ddl`. */
    protected abstract fun queries(ddl: Ddl = Ddl.AUTO): StoreQueryBindings

    /** The index capability of [queries] under [ddl], failing clearly if absent. */
    protected fun indexes(ddl: Ddl = Ddl.AUTO): StoreQueryIndexes =
        checkNotNull(queries(ddl).indexes) { "Store queries under ddl=$ddl returned null indexes." }

    /** Stores the initial records of [type] that an index is built over. */
    protected abstract suspend fun seedRecords()

    /** Reads existing records of [type] (asserting non-empty) and writes one new record identified by [id]. */
    protected abstract suspend fun readAndWriteRecord(id: String)

    /** Builds a [QueryIndexPlan] for [indexes] on [type]'s query model schema. */
    protected abstract suspend fun indexPlan(vararg indexes: Pair<String, List<String>>): QueryIndexPlan

    /** The first logical key planned by the contract tests. */
    protected open val firstKey: String = STATUS

    /** The second logical key planned alongside or in place of [firstKey]. */
    protected open val secondKey: String = AMOUNT_PATH

    /**
     * Holds each index build that starts on [type]'s table or collection until the handle closes, as a long writer the
     * build waits for does: the build is under way, answered as building, and reads and writes go by it.
     */
    protected abstract fun holdBuild(): AutoCloseable

    /**
     * Opens a transaction that holds [type]'s table or collection as a long writer does, uncommitted, until the handle
     * closes: reads and other writes go by it, and a build or a drop waits for it to end, or is put off until then.
     */
    protected abstract fun holdWrites(): AutoCloseable

    /**
     * Leaves the index [name] of [type], built, as an interrupted build leaves it: there and not usable, or gone, where
     * the store keeps nothing of a build that did not finish.
     */
    protected abstract fun interrupt(name: String)

    /** Creates an index of the operator's own on [type]'s table or collection, under a name no store manages. */
    protected abstract fun operatorIndex(): String

    /** The names of every index [type]'s table or collection holds, the store's own included. */
    protected abstract fun indexNames(): Set<String>

    /** The identity of the index [name], which a build gives anew: equal before and after means not built again. */
    protected abstract fun identity(name: String): Any

    /**
     * Where the store holds one index of one specification: replaces the index [name] of [type] by one exactly as it,
     * under a name of the operator's own, and answers that name. Null, by default, for a store that holds several.
     */
    protected open fun sameSpecification(name: String): String? = null

    /**
     * The longest a read or a write may take behind a long transaction while a build or a drop meets it: the store's
     * own bound on how long a step holds them back, with room for the read and the write themselves.
     */
    protected open val heldWritesBound: Duration = ANSWER_BOUND

    private suspend fun plan(vararg keys: String): QueryIndexPlan = indexPlan(INDEX to keys.toList())

    /** Two indexes, each of one key, built one after the other. */
    private suspend fun two(): QueryIndexPlan = indexPlan(INDEX to listOf(firstKey), SECOND to listOf(secondKey))

    /** Stores the records an index is built over, and the table or collection they are in. */
    protected fun seeded() = runBlocking {
        seedRecords()
        indexes().prepare(type)
    }

    @Test
    fun `indexes capability is exposed under every ddl`() {
        Ddl.entries.forEach { ddl ->
            queries(ddl).indexes.assert().describedAs("ddl=$ddl").isNotNull()
        }
    }

    @Test
    fun `prepare under validate and none creates no storage`() {
        runCatching { indexes(Ddl.VALIDATE).prepare(type) }
            .exceptionOrNull()
            ?.let { it.assert().isInstanceOf(IllegalStateException::class.java) }
        indexes(Ddl.NONE).prepare(type)
        indexNames().assert().isEmpty()
    }

    @Test
    fun `a planned index should be built once, under a managed name, and never again`() {
        seeded()
        val plan = runBlocking { plan(firstKey) }
        val built = indexes().manage(type, plan)
        val name = built.created.single()
        built.assert().isEqualTo(report(created = listOf(name), missing = listOf(name)))
        QueryIndexNames.isManaged(name).assert().isTrue()
        indexNames().assert().contains(name)
        val identity = identity(name)
        indexes().manage(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
        identity(name).assert().isEqualTo(identity)
        indexes().inspect(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
    }

    @Test
    fun `validate should answer what is missing, building and dropping nothing`() {
        seeded()
        val plan = runBlocking { plan(firstKey) }
        val before = indexNames()
        val missing = indexes(Ddl.VALIDATE).manage(type, plan)
        missing.assert().isEqualTo(report(missing = listOf(missing.missing.single())))
        indexes(Ddl.VALIDATE).inspect(type, plan).assert().isEqualTo(missing)
        indexes(Ddl.VALIDATE).dropUnplanned(type, plan).assert().isEmpty()
        indexNames().assert().isEqualTo(before)
        indexes(Ddl.NONE).manage(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
        indexes(Ddl.NONE).inspect(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
        indexes(Ddl.NONE).dropUnplanned(type, plan).assert().isEmpty()
        // With an unplanned index standing beside a valid plan, validate and none still drop nothing.
        val old = indexes().manage(type, plan).created.single()
        val later = runBlocking { plan(secondKey) }
        indexes().manage(type, later).unplanned.assert().containsExactly(old)
        indexes(Ddl.VALIDATE).dropUnplanned(type, later).assert().isEmpty()
        indexes(Ddl.NONE).dropUnplanned(type, later).assert().isEmpty()
        indexNames().assert().contains(old)
    }

    @Test
    fun `a changed definition should be built beside the index it replaces, which goes only once it stands`() {
        seeded()
        val earlier = runBlocking { plan(firstKey) }
        val old = indexes().manage(type, earlier).created.single()
        val later = runBlocking { plan(firstKey, secondKey) }
        val replacement = indexes().inspect(type, later)
        val new = replacement.missing.single()
        replacement.assert().isEqualTo(report(missing = listOf(new), unplanned = listOf(old)))
        // Nothing is dropped while the plan is not valid.
        indexes().dropUnplanned(type, later).assert().isEmpty()
        val identity = identity(old)
        withHeldBuild(later, new) {
            val held = indexes().inspect(type, later)
            held.building.map { it.name }.assert().containsExactly(new)
            held.unplanned.assert().containsExactly(old)
            indexes().dropUnplanned(type, later).assert().isEmpty()
            identity(old).assert().isEqualTo(identity)
        }.assert().isEqualTo(report(created = listOf(new), missing = listOf(new), unplanned = listOf(old)))
        indexes().dropUnplanned(type, later).assert().containsExactly(old)
        indexNames().assert().doesNotContain(old)
        indexes().inspect(type, later).assert().isEqualTo(QueryIndexReport.NONE)
    }

    @Test
    fun `a build another manager runs should be answered as building at once, its progress with it`() {
        seeded()
        val plan = runBlocking { plan(firstKey) }
        val name = indexes().inspect(type, plan).missing.single()
        withHeldBuild(plan, name) {
            val other = atOnce { indexes().manage(type, plan) }
            other.created.assert().isEmpty()
            val build = other.building.single()
            build.name.assert().isEqualTo(name)
            build.builder.assert().isNotNull()
            build.phase.assert().isNotNull()
        }
    }

    @Test
    fun `every planned index another manager's build keeps from a manager should be answered as building at once`() {
        seeded()
        val plan = runBlocking { two() }
        val (first, second) = indexes().inspect(type, plan).missing
        withHeldBuild(plan, first) {
            // The first one builds; the second waits for the same manager: neither is this one's to build.
            val other = atOnce { indexes().manage(type, plan) }
            other.created.assert().isEmpty()
            other.building.map { it.name }.assert().containsExactlyInAnyOrder(first, second)
            other.building.forEach { it.builder.assert().isNotNull() }
        }.created.assert().containsExactly(first, second)
    }

    @Test
    fun `a build of an index the plan does not name should be no reason to wait, nor a reason to drop`() {
        seeded()
        val earlier = runBlocking { plan(firstKey) }
        val old = indexes().manage(type, earlier).created.single()
        val later = runBlocking { plan(firstKey, secondKey) }
        val new = indexes().inspect(type, later).missing.single()
        withHeldBuild(later, new) {
            // A node of the earlier plan: its index stands, and another plan's build is only unplanned.
            atOnce { indexes().manage(type, earlier) }.assert().isEqualTo(report(unplanned = listOf(new)))
            atOnce { indexes().dropUnplanned(type, earlier) }.assert().isEmpty()
            indexNames().assert().contains(old, new)
        }
    }

    @Test
    fun `a held build should keep building, however long it is held`() {
        seeded()
        val plan = runBlocking { plan(firstKey) }
        val name = indexes().inspect(type, plan).missing.single()
        withHeldBuild(plan, name) {
            // Longer than any lock wait a schema step takes: the build is not given up and taken again.
            val started = TimeSource.Monotonic.markNow()
            while (started.elapsedNow() < LONG_HOLD) {
                indexes().inspect(type, plan).building.map { it.name }.assert().containsExactly(name)
                Thread.sleep(POLL.inWholeMilliseconds)
            }
        }.created.assert().containsExactly(name)
    }

    @Test
    fun `an interrupted build should be built again`() {
        seeded()
        val plan = runBlocking { plan(firstKey) }
        val name = indexes().manage(type, plan).created.single()
        interrupt(name)
        // Invalid where the store keeps what an interrupted build left, missing where it keeps nothing of it.
        val left = indexes(Ddl.VALIDATE).manage(type, plan)
        left.assert().isIn(report(invalid = listOf(name)), report(missing = listOf(name)))
        indexes().manage(type, plan)
            .assert().isEqualTo(report(created = listOf(name), missing = left.missing, invalid = left.invalid))
        // Built again, and valid.
        indexes().inspect(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
    }

    @Test
    fun `an index exactly as planned should be the planned one whatever its name, where a store holds one of each`() {
        seeded()
        val earlier = runBlocking { plan(firstKey) }
        val name = indexes().manage(type, earlier).created.single()
        val twin = sameSpecification(name)
        assumeTrue(twin != null, "The store holds several indexes of one specification.")
        indexNames().assert().contains(twin).doesNotContain(name)
        // It stands as the planned index: nothing is built, missing or unplanned.
        indexes().manage(type, earlier).assert().isEqualTo(QueryIndexReport.NONE)
        indexes().inspect(type, earlier).assert().isEqualTo(QueryIndexReport.NONE)
        // Another plan's drop leaves it alone: its name is the operator's.
        val later = runBlocking { plan(secondKey) }
        indexes().manage(type, later).unplanned.assert().isEmpty()
        indexes().dropUnplanned(type, later).assert().isEmpty()
        indexNames().assert().contains(twin)
    }

    @Test
    fun `no index of a name the store does not manage should be dropped`() {
        seeded()
        val earlier = runBlocking { plan(firstKey) }
        val own = indexNames()
        val operator = operatorIndex()
        val old = indexes().manage(type, earlier).created.single()
        val later = runBlocking { plan(secondKey) }
        indexes().manage(type, later).unplanned.assert().containsExactly(old)
        indexes().dropUnplanned(type, later).assert().containsExactly(old)
        indexNames().assert().contains(operator).containsAll(own)
    }

    @Test
    fun `no build or drop should hold back the table's reads and writes behind a long transaction`() {
        seeded()
        val earlier = runBlocking { plan(firstKey) }
        val old = indexes().manage(type, earlier).created.single()
        val later = runBlocking { plan(firstKey, secondKey) }
        val new = indexes().inspect(type, later).missing.single()
        // The build waits for the long transaction, or is put off until it ends, or, where the store cannot see its
        // step wait, waits as long as the store's own bound on the transaction: a read and a write go by it.
        behindWrites("built", { indexes().manage(type, later) }) { answer ->
            answer?.let { new in it.created || it.building.any { build -> build.name == new } }
                ?: indexes().inspect(type, later).building.any { it.name == new }
        }
        settled(later).assert().isEqualTo(report(unplanned = listOf(old)))
        // The drop, in a call of its own, waits for it too, or gives up until it ends, while a read and a write go by.
        val dropped = behindWrites("dropped", { indexes().dropUnplanned(type, later) }) { true }
        dropped.ifEmpty { indexes().dropUnplanned(type, later) }.assert().containsExactly(old)
        indexes().inspect(type, later).assert().isEqualTo(QueryIndexReport.NONE)
    }

    private fun report(
        created: List<String> = emptyList(),
        missing: List<String> = emptyList(),
        invalid: List<String> = emptyList(),
        unplanned: List<String> = emptyList(),
    ) = QueryIndexReport(created, missing, invalid, emptyList(), unplanned)

    /**
     * [block], answered within [ANSWER_BOUND] on a thread of its own, or a [java.util.concurrent.TimeoutException]: a
     * call that waited for a build would answer only once the build ended, which the test holds back meanwhile.
     */
    private fun <T> atOnce(block: suspend () -> T): T =
        CompletableFuture.supplyAsync { runBlocking { block() } }.get(
            ANSWER_BOUND.inWholeMilliseconds,
            TimeUnit.MILLISECONDS,
        )

    /** Reads [type]'s records and writes one within [heldWritesBound]: neither waits behind a build or a drop. */
    private fun readAndWrite(id: String) = runBlocking {
        withTimeout(heldWritesBound) {
            withContext(Dispatchers.IO) {
                readAndWriteRecord(id)
            }
        }
    }

    /**
     * Runs [call] behind a long transaction ([holdWrites]): a read and a write ([readAndWrite], [id]) go by once it
     * waits, then, once [started] says of its answer (null while there is none) that the call met the transaction,
     * the transaction ends; answers what the call answered.
     */
    private fun <T> behindWrites(id: String, call: suspend () -> T, started: (answer: T?) -> Boolean): T {
        val holder = holdWrites()
        return runBlocking {
            val answer = async(Dispatchers.IO) { call() }
            try {
                delay(SETTLE)
                readAndWrite(id)
                withTimeout(ANSWER_BOUND) {
                    while (!started(if (answer.isCompleted) answer.await() else null)) {
                        delay(POLL)
                    }
                }
            } finally {
                holder.close()
            }
            answer.await()
        }
    }

    /** What stands of [plan] once each of its builds ended, asked again until none is missing or building. */
    private fun settled(plan: QueryIndexPlan): QueryIndexReport = runBlocking {
        withTimeout(ANSWER_BOUND) {
            while (indexes().manage(type, plan).let { it.building.isNotEmpty() || it.missing != it.created }) {
                delay(POLL)
            }
        }
        indexes().inspect(type, plan)
    }

    /**
     * Runs a build of [plan] held while it runs ([holdBuild]): [during] once [name] is building, then lets the build
     * go and answers what it then left.
     */
    private fun withHeldBuild(plan: QueryIndexPlan, name: String, during: () -> Unit): QueryIndexReport {
        val holder = holdBuild()
        return runBlocking {
            val building = async(Dispatchers.IO) { indexes().manage(type, plan) }
            try {
                withTimeout(ANSWER_BOUND) {
                    while (indexes().inspect(type, plan).building.none { it.name == name }) {
                        delay(POLL)
                    }
                }
                during()
            } finally {
                holder.close()
            }
            building.await()
        }
    }

    private companion object {
        const val CONTEXT_SUFFIX = 12
        const val INDEX = "ix_tck_status"
        const val SECOND = "ix_tck_amount"
        const val STATUS = "state.status"
        const val AMOUNT_PATH = "state.amount"
        val POLL: Duration = 20.milliseconds
        val SETTLE: Duration = 300.milliseconds

        /** Past the store's lock wait of a schema step (5 s): what a build behind a long transaction outlasts. */
        val LONG_HOLD: Duration = 6.seconds

        /** Within a store's one lock wait: an answer that came after waiting for a build would take longer. */
        val ANSWER_BOUND: Duration = 4.seconds
    }
}

/**
 * The [QueryIndexManagementSpec] contract wired over a store's snapshot queries ([me.ahoo.wow.query.store.StoreQueries.snapshots]).
 */
@WowSpi
abstract class SnapshotQueryIndexManagementSpec : QueryIndexManagementSpec() {
    /** Stores [snapshots], all of [type], where the backend under test reads them. */
    protected abstract suspend fun store(snapshots: List<SnapshotRecord>)

    /** The query backend of [type]'s snapshots, with its storage adapter. */
    protected abstract fun binding(type: AggregateType): QueryBackendBinding<QueryBackend>

    protected fun snapshot(id: String, state: String): SnapshotRecord = SnapshotRecord(
        ref = type.ref(QueryBackendSpec.TENANT, id),
        version = 1,
        schemaFingerprint = "tck",
        state = state,
        scope = Scope("owner-1"),
        deleted = false,
        firstEventTime = QueryBackendSpec.T0 - QueryBackendSpec.DAY,
        lastEventTime = QueryBackendSpec.T0,
        appendId = "append-1",
    )

    protected fun orders(): List<SnapshotRecord> = listOf(
        snapshot("o1", """{"name":"Alpha","status":"PAID","amount":10.5}"""),
        snapshot("o2", """{"name":"Beta","status":"PAID","amount":20}"""),
        snapshot("o3", """{"name":"Gamma","status":"NEW","amount":30}"""),
    )

    override suspend fun seedRecords() {
        store(orders())
    }

    override suspend fun readAndWriteRecord(id: String) {
        val binding = binding(type)
        val schema = schemaOf(binding)
        binding.backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter, limit = 10), schema))
            .toList().assert().isNotEmpty()
        store(listOf(snapshot(id, """{"name":"$id","status":"NEW","amount":1}""")))
    }

    override suspend fun indexPlan(vararg indexes: Pair<String, List<String>>): QueryIndexPlan =
        QueryIndexPlan.of(schemaOf(binding(type)), indexes.map { (name, keys) -> QueryIndexDeclaration(name, keys) })

    private suspend fun schemaOf(binding: QueryBackendBinding<QueryBackend>): QueryModelSchema {
        val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
        return DefaultQueryModelSchemaProvider(
            context,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, QueryBackendSpec.DECLARATION)))),
            binding.storage,
        ).schema()
    }
}

/**
 * The [QueryIndexManagementSpec] contract wired over a store's event-log queries ([me.ahoo.wow.query.store.StoreQueries.events]),
 * verifying the same managed-index lifecycle for access-attribute indexes on the `events` model.
 */
@WowSpi
abstract class EventQueryIndexManagementSpec : QueryIndexManagementSpec() {
    override val firstKey: String get() = REGION

    override val secondKey: String get() = OWNER

    /** Stores [streams], all of [type], in the event log under test. */
    protected abstract suspend fun store(streams: List<Append>)

    /** The events query backend of [type], with its storage adapter. */
    protected abstract fun binding(type: AggregateType): QueryBackendBinding<QueryBackend>

    protected val manifest: Manifest by lazy {
        Manifest(
            contexts = listOf(
                ContextManifest(
                    type.context,
                    aggregates = listOf(
                        AggregateManifest(
                            type.name,
                            state = StateManifest(Manifest.schemaRef("tck.OrderState")),
                            access = listOf(
                                AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING),
                                AccessAttributeManifest("teams", AccessAttributeManifest.Type.STRING, multiple = true),
                            ),
                        ),
                    ),
                ),
            ),
            defs = mapOf("tck.OrderState" to mapOf("type" to "object")),
        )
    }

    protected fun stream(id: String, region: String = "east", owner: String = "owner-1"): EventStreamRecord {
        val scope = Scope(owner, "space-1")
        return EventStreamRecord(
            ref = type.ref(EventQueryBackendSpec.TENANT, id),
            version = 1,
            commandId = "cmd-$id",
            requestId = "req-$id",
            commandType = "${type.context}.${type.name}.Create",
            commitTime = EventQueryBackendSpec.T0,
            events = listOf(EventRecord("${type.context}.${type.name}.Created", 1, "{}")),
            scope = scope,
            access = AccessValues.ofStream(mapOf("region" to region, "teams" to listOf("a")), scope),
            appendId = "append-$id",
        )
    }

    protected fun streams(): List<Append> = listOf(
        Append.of(stream("e1", region = "east", owner = "owner-1")),
        Append.of(stream("e2", region = "west", owner = "owner-2")),
        Append.of(stream("e3", region = "east", owner = "owner-1")),
    )

    override suspend fun seedRecords() {
        store(streams())
    }

    override suspend fun readAndWriteRecord(id: String) {
        val binding = binding(type)
        val schema = schemaOf(binding)
        binding.backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter, limit = 10), schema))
            .toList().assert().isNotEmpty()
        store(listOf(Append.of(stream(id))))
    }

    override suspend fun indexPlan(vararg indexes: Pair<String, List<String>>): QueryIndexPlan =
        QueryIndexPlan.of(schemaOf(binding(type)), indexes.map { (name, keys) -> QueryIndexDeclaration(name, keys) })

    private suspend fun schemaOf(binding: QueryBackendBinding<QueryBackend>): QueryModelSchema =
        QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
            .compile(QuerySchemaContext(QueryModelRef.Events(type)), binding.storage)
            .schema()

    private companion object {
        const val REGION = "access.region"
        const val OWNER = "access.owner"
    }
}
