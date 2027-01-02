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

package me.ahoo.wow.spring.boot

import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.admission.CommandValidator
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.CreationIds
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.id.AggregateIdGenerator
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spi.store.StoreResources
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import java.util.ServiceLoader
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * A creation whose id admission assigns, retried with its request id while its first attempt is still deciding
 * (#6518): the first attempt's decide is held past its wait's deadline, so its caller is answered `wow.wait.timeout`
 * and retries the same request; the retry finds nothing committed yet; then the first attempt is let go and appends.
 * The retry's own draw falls in another partition than the first attempt's, so MongoDB's request key, unique per
 * partition, would never meet the two: the request's claim keeps them to one aggregate, and one request commits once on
 * every store.
 *
 * The order is fixed by the test, not by timing: the retry is sent only once the first attempt is inside its decide
 * and its caller has its answer, the first attempt is let go only once the retry's caller has its own, and the
 * commits are counted once a later attempt of the request, run after both, is answered. The ids are chosen to fall
 * in the partitions each case needs (`generated`).
 *
 * A type whose generator aims, as Wow's default one does ([aims]), takes no claim on any store: each attempt's id is
 * aimed at the request's partition, so the retry commits under its own id there, and the first attempt's append meets
 * it at the request key.
 */
abstract class CreationRetrySpec {
    data class Place(val sku: String)
    data class Placed(val sku: String)

    class Order

    private val context = "retry_" + UUID.randomUUID().toString().replace("-", "").take(CONTEXT_SUFFIX)

    /** Completed once the first attempt is inside its decide. */
    private val deciding = CompletableDeferred<Unit>()

    /** Lets the first attempt's decide go on. */
    private val release = CompletableDeferred<Unit>()

    private val decides = AtomicInteger()
    private val model = aggregate<Order>(context, "order") {
        initial { Order() }
        decideSuspending<Place>(Creation.REQUIRED) { _, body ->
            if (decides.incrementAndGet() == 1) {
                deciding.complete(Unit)
                release.await()
            }
            Decision.events(Placed(body.sku))
        }
        evolve<Placed> { }
    }

    /** The log of [context] on this backend, its schema created, with [PARTITIONS] partitions. */
    protected abstract fun log(context: String): EventLog

    /**
     * Whether the type's generator aims at a partition, as Wow's default one does
     * ([AggregateIdGenerator.nextIn]): this one takes the next of its ids that falls in the partition asked.
     */
    protected open val aims: Boolean = false

    private val log by lazy { log(context) }

    /** Completed with the outcome of the first attempt's append. */
    private val firstAppended = CompletableDeferred<AppendOutcome>()

    /** The id the first attempt took, once its caller has its answer: the append [firstAppended] waits for. */
    @Volatile
    private var firstId: String? = null

    private val recorded by lazy {
        object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                log.append(stream, transport).also { outcome ->
                    if (stream.ref.id == firstId) firstAppended.complete(outcome)
                }
        }
    }

    /**
     * The first ids the type's generator gives, in order: the first attempt's draw, then one in another partition of
     * the log (the retry's draw); then any other ([generatedAt]), which an aimed id or a caller of another scope draws
     * from until one falls in the partition it needs.
     */
    private val generated: List<String> by lazy {
        val first = "order-0"
        val second = generateSequence(1) { it + 1 }.map { "order-$it" }.first { partitionOf(it) != partitionOf(first) }
        listOf(first, second)
    }

    private fun generatedAt(index: Int) = generated.getOrElse(index) { "order-x$it" }

    /**
     * The ids the first attempt and the retry take: the two drawn, or, when the generator aims, the first two it
     * generator gives in the request's partition, the first attempt drawing before the retry.
     */
    private val taken: List<String> by lazy {
        if (aims) {
            val partition = Partitioner.partitionOfRequest(model.type, TENANT, REQUEST, PARTITIONS)
            generateSequence(0) { it + 1 }.map(::generatedAt).filter { partitionOf(it) == partition }.take(2).toList()
        } else {
            generated
        }
    }
    private val drawn = CopyOnWriteArrayList<String>()

    /**
     * The type's generator: [generatedAt] in turn, and, when it [aims], the next of them in the partition asked (only
     * for [PARTITIONS], since [generatedAt] searches sequentially, exercising the partition-count fallback).
     */
    private val generator = object : AggregateIdGenerator {
        override fun next(type: AggregateType): String = generatedAt(drawn.size).also(drawn::add)

        override fun nextIn(type: AggregateType, tenantId: String, partition: Int, partitions: Int): String? =
            if (aims && partitions == PARTITIONS) {
                generateSequence { next(type) }
                    .first { Partitioner.partitionOf(type.ref(tenantId, it), partitions) == partition }
            } else {
                null
            }
    }

    private fun partitionOf(id: String) = Partitioner.partitionOf(model.type.ref(TENANT, id), PARTITIONS)

    private val gateway by lazy { gatewayWith() }

    /** The context's gateway once its rules changed: it refuses every command, those that committed among them. */
    private val refusing by lazy { gatewayWith(CommandValidator { listOf(VIOLATION) }) }

    private fun gatewayWith(vararg validators: CommandValidator): CommandGateway {
        val origin = Origin(context, "node-1")
        val registry = WaitRegistry()
        val coordinator = WaitCoordinator(
            Executor(Kernel(recorded), laneCapacity = 4),
            registry,
            SubscriptionDirectory.NONE,
            LocalSignalSender(origin.node, registry),
            origin,
            WaitOptions(maxTimeout = 30.seconds, defaultTimeout = WAIT),
        )
        return CommandGateway(
            ModelRegistry(listOf(model)),
            mapOf(context to coordinator),
            validators = validators.toList(),
            ids = IdGenerators(aggregates = generator),
            committed = CommittedRequests.of(recorded),
            policies = WritePolicies.NONE,
        )
    }

    private val alice = Caller(TENANT, Scope("alice"), subject = "alice")
    private val bob = Caller(TENANT, Scope("bob"), subject = "bob")
    private val service = Caller(subject = "service:checkout", service = true)

    private fun place(
        call: CallContext? = null,
        caller: Caller = alice,
        requestId: String = REQUEST,
    ) = ServerCommandRequest(
        context = context,
        aggregate = "order",
        command = "Place",
        body = CommandBody.of("""{"sku":"mug"}"""),
        caller = if (call == null) caller else service,
        aggregateId = null,
        requestId = requestId,
        call = call,
    )

    private fun call() = CallContext(
        commandId = "call-1",
        tenantId = TENANT,
        scope = Scope("alice"),
        causation = Causation("root-1", "checkout/t/alice@1"),
        operator = Operator("alice", TENANT),
    )

    /** The streams the request committed, among every id the generator gave: at most one. */
    private suspend fun commits(): List<EventStreamRecord> = drawn.distinct().flatMap { id ->
        log.read(model.type.ref(TENANT, id)).toList().filter { it.requestId == REQUEST }
    }

    /** The two attempts of one request, the first held past its wait's deadline, then a later one: their answers. */
    private suspend fun attempts(call: CallContext?): List<CommandResult> = coroutineScope {
        val first = async { gateway.execute(place(call = call)) }
        withTimeout(TIMEOUT) { deciding.await() }
        val timedOut = withTimeout(TIMEOUT) { first.await() }
        firstId = timedOut.ref.id
        val retried = withTimeout(TIMEOUT) { gateway.execute(place(call = call)) }
        release.complete(Unit)
        withTimeout(TIMEOUT) { firstAppended.await() }
        val later = withTimeout(TIMEOUT) { gateway.execute(place(call = call)) }
        listOf(timedOut, retried, later)
    }

    /** What this backend answers a retry sent while the first attempt decides, and the id the request keeps. */
    protected abstract fun assertRetry(retried: CommandResult, ids: List<String>): String

    /** The first attempt's append outcome on this backend, the retry's commit or claim before it. */
    protected abstract fun assertFirstAppend(outcome: AppendOutcome)

    private suspend fun assertOneCreation(call: CallContext?) {
        val (timedOut, retried, later) = attempts(call)
        timedOut.error!!.code.assert().describedAs(timedOut.toString()).isEqualTo(FrameworkCodes.WAIT_TIMEOUT)
        timedOut.ref.id.assert().isEqualTo(taken[0])
        val kept = assertRetry(retried, taken)
        assertFirstAppend(firstAppended.await())
        later.duplicate.assert().describedAs(later.toString()).isTrue()
        later.ref.id.assert().isEqualTo(kept)
        // The generator's first two ids fell in two partitions: without a claim or an aim, two aggregates.
        drawn.take(2).assert().isEqualTo(generated)
        commits().map { it.ref.id }.assert().containsExactly(kept)
    }

    @Test
    fun `a retry through the public port while the first attempt decides commits one aggregate`(): Unit =
        runBlocking { assertOneCreation(call = null) }

    @Test
    fun `a retry of a saga's call while the first attempt decides commits one aggregate`(): Unit =
        runBlocking { assertOneCreation(call = call()) }

    @Test
    fun `a caller of another scope reusing the request is answered not found, and commits nothing`(): Unit =
        runBlocking {
            release.complete(Unit)
            val opened = gateway.execute(place())
            opened.status.assert().describedAs(opened.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            opened.ref.id.assert().isEqualTo(taken[0])
            val stranger = gateway.execute(place(caller = bob))
            stranger.error!!.code.assert().describedAs(stranger.toString())
                .isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
            // An id of its own, so it learns nothing of alice's order, drawn in her order's partition.
            stranger.ref.id.assert().isNotEqualTo(taken[0])
            partitionOf(stranger.ref.id).assert().isEqualTo(partitionOf(taken[0]))
            commits().map { it.ref.id }.assert().containsExactly(taken[0])
        }

    /** #10852: the one lookup finds the commit under this backend's request key, whether or not the generator aims. */
    @Test
    fun `a committed creation the validators refuse by now is answered by its commit`(): Unit = runBlocking {
        release.complete(Unit)
        val opened = gateway.execute(place())
        opened.status.assert().describedAs(opened.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)

        val retried = refusing.execute(place())

        retried.status.assert().describedAs(retried.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        retried.duplicate.assert().isTrue()
        retried.ref.assert().isEqualTo(opened.ref)
        retried.version.assert().isEqualTo(opened.version)
        commits().map { it.ref.id }.assert().containsExactly(opened.ref.id)
        // A caller of another scope is told what it is told under a request nobody used.
        val stranger = refusing.execute(place(caller = bob))
        val unused = refusing.execute(place(caller = bob, requestId = "checkout-2"))
        stranger.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        stranger.error.assert().isEqualTo(unused.error)
        stranger.ref.assert().isEqualTo(unused.ref)
        stranger.status.assert().isEqualTo(unused.status)
    }

    protected companion object {
        val VIOLATION: Violation = Violation.of("sku", "Future", "It must be a time to come.")
        const val TENANT = "acme"
        const val REQUEST = "checkout-1"
        const val PARTITIONS = 4
        const val CONTEXT_SUFFIX = 12
        val WAIT = 1.seconds
        val TIMEOUT = 20.seconds
    }
}

/**
 * [CreationRetrySpec] on MongoDB: its request key is unique per partition, so the retry takes the id the first attempt
 * claimed, and waits behind it on the one aggregate; once the first commits, the retry is its duplicate.
 */
class MongoCreationRetryTest : CreationRetrySpec() {
    override fun assertRetry(retried: CommandResult, ids: List<String>): String {
        checkNotNull(retried.error).code.assert().describedAs(retried.toString()).isEqualTo(FrameworkCodes.WAIT_TIMEOUT)
        retried.ref.id.assert().isEqualTo(ids[0])
        return ids[0]
    }

    override fun assertFirstAppend(outcome: AppendOutcome) {
        outcome.assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    override fun log(context: String): EventLog = mongoLog(context, PARTITIONS)
}

/**
 * [CreationRetrySpec] on MongoDB with a generator that aims: each attempt's id is in the request's partition and nothing
 * is claimed, so the retry commits under its own id there, and the first attempt's append meets it at the request key.
 */
class MongoCreationAimedRetryTest : CreationRetrySpec() {
    override val aims = true

    private lateinit var context: String

    override fun assertRetry(retried: CommandResult, ids: List<String>): String {
        retried.status.assert().describedAs(retried.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        retried.duplicate.assert().isFalse()
        retried.ref.id.assert().isEqualTo(ids[1])
        mongoClient.getDatabase(MONGO_DATABASE).getCollection("wow_claim__${context}__order")
            .countDocuments().assert().isEqualTo(0)
        return ids[1]
    }

    override fun assertFirstAppend(outcome: AppendOutcome) {
        outcome.assert().isInstanceOf(AppendOutcome.AlreadyCommitted::class.java)
    }

    override fun log(context: String): EventLog = mongoLog(context, PARTITIONS).also { this.context = context }
}

private const val MONGO_DATABASE = "wow_creation_retry"
private val mongoClient: MongoClient by lazy { MongoClients.create(WowContainers.mongoUrl) }

private fun mongoLog(context: String, partitions: Int): EventLog =
    MongoEventLog(mongoClient, MONGO_DATABASE, context, partitions).also { it.createSchema() }

/**
 * [CreationRetrySpec] on PostgreSQL: its request key is unique per table, so it keeps no claims; the retry commits
 * under its own id, and the first attempt's append meets it there and is its duplicate.
 */
open class PostgresCreationRetryTest : CreationRetrySpec() {
    override fun assertRetry(retried: CommandResult, ids: List<String>): String {
        retried.status.assert().describedAs(retried.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        retried.duplicate.assert().isFalse()
        retried.ref.id.assert().isEqualTo(ids[1])
        return ids[1]
    }

    override fun assertFirstAppend(outcome: AppendOutcome) {
        outcome.assert().isInstanceOf(AppendOutcome.AlreadyCommitted::class.java)
    }

    override fun log(context: String): EventLog = store.log(context, PARTITIONS).also { store.createSchemas() }

    private companion object {
        val store: Store by lazy {
            val postgres = WowContainers.postgres
            val dataSource = HikariDataSource(
                HikariConfig().apply {
                    jdbcUrl = postgres.jdbcUrl
                    username = postgres.username
                    password = postgres.password
                    maximumPoolSize = 4
                },
            )
            ServiceLoader.load(StoreProvider::class.java).first { it.type == "postgres" }
                .open(StoreConfig.of("main", "postgres", resources = StoreResources.of(mapOf("data" to dataSource))))
        }
    }
}

/** [PostgresCreationRetryTest] with a generator that aims: the same answers, its ids in the request's partition. */
class PostgresCreationAimedRetryTest : PostgresCreationRetryTest() {
    override val aims = true
}

/**
 * Full-stop switch on MongoDB from a non-aiming generator (such as CosId) to an aiming generator (UUIDv7): once a
 * type holds creation claims, restarted nodes fall back to cross-partition lookup and claims so retries of committed,
 * claimed-but-uncommitted, saga-derived, and voided requests keep their identity while never-claimed types stay on
 * single-partition aimed lookup.
 */
class MongoCreationGeneratorSwitchTest {
    data class Place(val sku: String)
    data class Placed(val sku: String)

    class Order

    private val context = "switch_" + UUID.randomUUID().toString().replace("-", "").take(12)
    private val partitions = 4
    private val orderType = AggregateType(context, "order")
    private val invoiceType = AggregateType(context, "invoice")
    private val tenant = "acme"
    private val alice = Caller(tenant, Scope("alice"), subject = "alice")
    private val service = Caller(subject = "service:checkout", service = true)
    private val model = aggregate<Order>(context, "order") {
        initial { Order() }
        decide<Place>(Creation.REQUIRED) { _, body -> Decision.events(Placed(body.sku)) }
        evolve<Placed> { }
    }

    private fun idOutsideAimed(requestId: String, prefix: String): String {
        val aimed = Partitioner.partitionOfRequest(orderType, tenant, requestId, partitions)
        return generateSequence(1) { it + 1 }.map { "$prefix-$it" }
            .first { Partitioner.partitionOf(orderType.ref(tenant, it), partitions) != aimed }
    }

    private fun gatewayFor(log: EventLog, ids: IdGenerators): CommandGateway {
        val origin = Origin(context, "node-1")
        val registry = WaitRegistry()
        val coordinator = WaitCoordinator(
            Executor(Kernel(log), laneCapacity = 4),
            registry,
            SubscriptionDirectory.NONE,
            LocalSignalSender(origin.node, registry),
            origin,
            WaitOptions(maxTimeout = 30.seconds, defaultTimeout = 5.seconds),
        )
        return CommandGateway(
            ModelRegistry(listOf(model)),
            mapOf(context to coordinator),
            ids = ids,
            committed = CommittedRequests.of(log),
            policies = WritePolicies.NONE,
        )
    }

    private fun place(requestId: String, call: CallContext? = null) = ServerCommandRequest(
        context = context,
        aggregate = "order",
        command = "Place",
        body = CommandBody.of("""{"sku":"mug"}"""),
        caller = if (call == null) alice else service,
        aggregateId = null,
        requestId = requestId,
        call = call,
    )

    @Test
    fun `full-stop switch from non-aiming generator to UUIDv7 preserves committed, claimed, saga, and voided requests`(): Unit =
        runBlocking {
            val committedId = idOutsideAimed("req-committed", "cosid-committed")
            val pendingId = idOutsideAimed("req-pending", "cosid-pending")
            val sagaId = idOutsideAimed("wow:saga:checkout:1", "cosid-saga")
            val voidedId = idOutsideAimed("req-voided", "cosid-voided")
            val queued = ArrayDeque(listOf(committedId, pendingId, sagaId))
            val sagaCall = CallContext(
                commandId = "call-saga-1",
                tenantId = tenant,
                scope = Scope("alice"),
                causation = Causation("root-1", "checkout/acme/alice@1"),
                operator = Operator("alice", tenant),
            )

            // Phase 1: Running under a non-aiming generator (CosId-like).
            val beforeLog = mongoLog(context, partitions)
            val beforeIds = IdGenerators(aggregates = AggregateIdGenerator { queued.removeFirst() })
            val beforeGateway = gatewayFor(beforeLog, beforeIds)
            val committed = beforeGateway.execute(place("req-committed"))
            committed.status.assert().describedAs(committed.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            committed.ref.id.assert().isEqualTo(committedId)
            val beforeCreations = CreationIds(beforeIds, CommittedRequests.of(beforeLog))
            checkNotNull(beforeCreations.idOf(orderType, tenant, "req-pending", Scope("alice")))
                .assert().isEqualTo(pendingId)
            val sagaCommitted = beforeGateway.execute(place("wow:saga:checkout:1", call = sagaCall))
            sagaCommitted.status.assert().describedAs(sagaCommitted.toString())
                .isEqualTo(CommandResult.Status.SUCCEEDED)
            sagaCommitted.ref.id.assert().isEqualTo(sagaId)
            beforeLog.voidRequest(orderType.ref(tenant, voidedId), "req-voided", null)

            // Phase 2: Full-stop switch to default UUIDv7 (aiming generator) with a fresh log and gateway.
            val afterLog = mongoLog(context, partitions)
            val partitionLookups = AtomicInteger()
            val typeLookups = AtomicInteger()
            val countedLog = object : EventLog by afterLog {
                override suspend fun findByRequestId(ref: me.ahoo.wow.api.aggregate.AggregateRef, requestId: String) =
                    afterLog.findByRequestId(ref, requestId).also { partitionLookups.incrementAndGet() }

                override suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String) =
                    afterLog.findByRequestId(type, tenantId, requestId).also { typeLookups.incrementAndGet() }
            }
            val afterGateway = gatewayFor(countedLog, IdGenerators.DEFAULT)
            val afterCreations = CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(countedLog))

            val retried = afterGateway.execute(place("req-committed"))
            retried.duplicate.assert().describedAs(retried.toString()).isTrue()
            retried.ref.id.assert().isEqualTo(committedId)
            checkNotNull(afterCreations.idOf(orderType, tenant, "req-pending", Scope("alice")))
                .assert().isEqualTo(pendingId)
            val sagaRetried = afterGateway.execute(place("wow:saga:checkout:1", call = sagaCall))
            sagaRetried.duplicate.assert().describedAs(sagaRetried.toString()).isTrue()
            sagaRetried.ref.id.assert().isEqualTo(sagaId)
            afterGateway.execute(place("req-voided")).error?.code.assert()
                .isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)

            // Never-claimed type still checks only 1 partition and writes no claim.
            partitionLookups.set(0)
            typeLookups.set(0)
            val freshId = checkNotNull(afterCreations.idOf(invoiceType, tenant, "inv-1", Scope("alice")))
            Partitioner.partitionOf(invoiceType.ref(tenant, freshId), partitions).assert()
                .isEqualTo(Partitioner.partitionOfRequest(invoiceType, tenant, "inv-1", partitions))
            partitionLookups.get().assert().isEqualTo(1)
            typeLookups.get().assert().isEqualTo(0)
            mongoClient.getDatabase(MONGO_DATABASE).getCollection("wow_claim__${context}__invoice")
                .countDocuments().assert().isEqualTo(0L)
        }
}
