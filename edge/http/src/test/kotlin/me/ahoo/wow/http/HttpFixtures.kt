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

package me.ahoo.wow.http

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.problem.ProblemMapper
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.ErrorManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.JobManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.InFlightLimit
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.runtime.admission.CommandTransformer
import me.ahoo.wow.runtime.admission.CommandValidator
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.runtime.admission.ShardedJobs
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.manifest.checkManifest
import me.ahoo.wow.runtime.node.NodeRouteCommandNames
import me.ahoo.wow.runtime.snapshot.SnapshotRebuildModel
import me.ahoo.wow.runtime.state.KernelStateReads
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.wait.HeldDeadlines
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitDeadlines
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.wait.Origin
import org.springframework.http.HttpHeaders
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

const val CONTEXT = "shop"
const val TENANT = "acme"

data class OpenCart(val note: String = "")
data class AddItem(val sku: String, val quantity: Int = 1)

/** Formerly `CloseCart`, a former name [cartModel] and [cartManifest] record and a call may still name it by. */
data class Checkout(val note: String = "")

/** A command mounted under the cart (decision D182): a transformer turns it into [OpenCart]. */
data class ImportCart(val legacyNote: String = "")

class Cart {
    var items = 0
    var note = ""
}

data class CartOpened(val note: String)
data class ItemAdded(val sku: String, val quantity: Int)

/** The domain rejection the context's error table lists, with its own status. */
const val CART_EMPTY = "cart.empty"

/** A domain rejection no table lists: 422. */
const val CART_CLOSED = "cart.closed"

/** A rejection with an event: a checkout of a locked cart records the attempt. */
const val CART_LOCKED = "cart.locked"

val cartModel = cartModel(CopyOnWriteArrayList())

/**
 * The lifecycle commands [cartModel] and [cartManifest] enable for [ownership] and [idSource]: a tenant aggregate has no
 * owner to transfer, and one whose id is its owner's keeps it.
 */
fun cartLifecycle(
    ownership: Ownership = Ownership.OWNER,
    idSource: AggregateIdSource = AggregateIdSource.ASSIGNED,
): List<String> {
    val transfers = ownership == Ownership.OWNER && idSource == AggregateIdSource.ASSIGNED
    return Lifecycle.COMMANDS.keys.filter { transfers || it != Lifecycle.TRANSFER_OWNER }.sorted()
}

/**
 * The cart model, recording the commands it decides into [commands], with [ImportCart] mounted when [mounted], its id
 * from [idSource].
 */
fun cartModel(
    commands: MutableList<Command<*>>,
    mounted: Boolean = false,
    ownership: Ownership = Ownership.OWNER,
    idSource: AggregateIdSource = AggregateIdSource.ASSIGNED,
    lifecycle: Collection<String> = cartLifecycle(ownership, idSource),
    name: String = "cart",
) = aggregate<Cart>(CONTEXT, name) {
    ownership(ownership)
    id(idSource)
    lifecycle(*lifecycle.mapNotNull(Lifecycle.COMMANDS::get).toTypedArray())
    initial { Cart() }
    decide<OpenCart>(Creation.REQUIRED) { _, body ->
        commands += command
        putResult("opened", body.note)
        Decision.events(CartOpened(body.note))
    }
    decide<AddItem>(Creation.ALLOWED) { _, body ->
        commands += command
        Decision.events(ItemAdded(body.sku, body.quantity))
    }
    if (mounted) {
        mount<ImportCart>()
    }
    decide<Checkout> { state, body ->
        commands += command
        when {
            body.note == "closed" -> Decision.reject(CART_CLOSED, "The cart is closed.")
            body.note == "locked" ->
                Decision.reject(CART_LOCKED, "The cart is locked.", events = listOf(ItemAdded("attempt", 0)))
            body.note == "throw" -> throw UnsupportedOperationException("secret jdbc:postgresql://db-internal:5432")
            // A call the decision bounded that did not answer in time: a cancellation of its own, the caller waits.
            body.note == "cancelled" -> throw CancellationException("secret: the call timed out")
            state.items == 0 -> Decision.reject(CART_EMPTY, "The cart is empty.")
            else -> Decision.NoOp
        }
    }
    alias<Checkout>("$CONTEXT.$name.CloseCart")
    evolve<CartOpened> { note = it.note }
    evolve<ItemAdded> { items += it.quantity }
}

/** The cart's Manifest (`[cartModel]`), with [lifecycle], [mounted], [unaddressed], [internal], [ownership], [idSource]. */
private val CART_EVENTS = listOf("CartOpened", "ItemAdded")

fun cartManifest(
    lifecycle: List<String>? = null,
    mounted: Boolean = false,
    unaddressed: Set<String> = emptySet(),
    internal: Set<String> = emptySet(),
    ownership: Ownership = Ownership.OWNER,
    idSource: AggregateIdSource = AggregateIdSource.ASSIGNED,
): Manifest {
    val owned = idSource == AggregateIdSource.OWNER
    fun command(name: String, creation: Creation, aliases: List<String> = emptyList()) = CommandManifest(
        name = name,
        schema = Manifest.schemaRef(name),
        creation = creation,
        routes = CommandRoutes.of(CONTEXT, "cart", name, creation, owned || name in unaddressed),
        aliases = aliases,
        internal = name in internal,
    )
    return Manifest(
        service = ServiceInfo("shop-service"),
        contexts = listOf(
            ContextManifest(
                name = CONTEXT,
                aggregates = listOf(
                    AggregateManifest(
                        name = "cart",
                        state = StateManifest(Manifest.schemaRef("Cart")),
                        ownership = ownership,
                        commands = listOf(
                            command("AddItem", Creation.ALLOWED),
                            command("Checkout", Creation.NONE, aliases = listOf("CloseCart")),
                            command("OpenCart", Creation.REQUIRED),
                        ) + listOfNotNull(
                            CommandManifest(
                                name = "ImportCart",
                                schema = Manifest.schemaRef("ImportCart"),
                                routes = CommandRoutes.of(CONTEXT, "cart", "ImportCart", Creation.NONE, true),
                                mounted = true,
                                transformsTo = listOf("$CONTEXT.cart.OpenCart"),
                            ).takeIf { mounted },
                        ) + (lifecycle ?: cartLifecycle(ownership, idSource)).map {
                            SystemCommands.lifecycle(CONTEXT, "cart", it, owned)
                        } + SystemCommands.rebuild(CONTEXT, "cart"),
                        // The node's events, as a generated Manifest lists them: an event it does not know is masked
                        // whole on a read.
                        events = CART_EVENTS.map { EventManifest(it, schema = Manifest.schemaRef(it)) },
                        idSource = idSource,
                    ),
                ),
                errors = listOf(ErrorManifest(CART_EMPTY, 409, "The cart has no item.")),
            ),
        ),
        errors = FrameworkErrors.ALL,
        // The state's and the events' schemas, open: nothing in them is masked, and a payload is answered as stored.
        // A schema the Manifest names and does not hold is masked whole.
        defs = (listOf("Cart") + CART_EVENTS).associateWith { mapOf("type" to "object") },
    )
}

/**
 * Callers from test headers: `X-User` is the owner, in the spaces of `X-Spaces` (comma-separated), the one `Wow-Space`
 * names; `X-Admin` may act across scopes. Without `X-User`, no caller.
 */
val headerCallers = CallerResolver { request ->
    val user = request.headers().firstHeader("X-User") ?: return@CallerResolver null
    val spaces = request.headers().firstHeader("X-Spaces")?.split(',').orEmpty()
    val space = request.headers().firstHeader(WowHeaders.SPACE)?.takeIf { it in spaces }
    val tenantLevel = request.headers().firstHeader("X-Tenant-Level") != null
    Caller(
        tenantId = request.headers().firstHeader("X-Tenant") ?: TENANT,
        // A tenant-level caller (decision D189) has no owner: it reads and writes every aggregate of its tenant.
        scope = Scope(user.takeUnless { tenantLevel }, space),
        subject = user,
        crossScope = request.headers().firstHeader("X-Admin") != null,
        tenantLevel = tenantLevel,
    )
}

/** The operator [operatorsOnly] lets send Wow's operational commands. */
const val OPERATOR = "olivia"

/**
 * An application's authorizer of Wow's operational commands ([CommandAuthorizer.operational]): only [OPERATOR] sends
 * them. It has no objection to any other command.
 */
val operatorsOnly = CommandAuthorizer.operational { caller, action ->
    if (caller.subject != OPERATOR) {
        Authorization.Denied.of("Only an operator sends ${action.type.name}.")
    } else {
        Authorization.Allowed
    }
}

/**
 * An application's authorizer of another concern: it rules on one aggregate and has no objection to any other action,
 * operational ones included, so it decides none of them.
 */
val otherConcern = CommandAuthorizer { _, action ->
    if (action.ref.id == "forbidden") Authorization.Denied.of("No one acts on it.") else Authorization.Allowed
}

/** A projection that never signals: a wait for it times out. */
private val auditDirectory = object : SubscriptionDirectory {
    override fun kindOf(context: String, subscription: String): FunctionKind? =
        FunctionKind.PROJECT.takeIf { context == CONTEXT && subscription == "audit" }

    override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean = false
}

/**
 * A node in memory serving [cartModel] behind [wowRoutes], which records the commands it decides in [commands], with
 * [ImportCart] mounted when [mounted].
 */
class HttpNode(
    manifest: Manifest? = null,
    validators: List<CommandValidator> = emptyList(),
    transformers: List<CommandTransformer> = emptyList(),
    mounted: Boolean = false,
    callers: CallerResolver = headerCallers,
    options: WowHttpOptions = WowHttpOptions(),
    tenants: TenantPolicy = TenantPolicy.CALLERS,
    defaultWaitTimeout: kotlin.time.Duration = WaitPlan.DEFAULT_TIMEOUT,
    ids: IdGenerators = IdGenerators.DEFAULT,
    /** The jobs of the context (decision D198): with any, the node has the job aggregate and its routes. */
    jobs: List<ScheduleJob> = emptyList(),
    /** Whether the node keeps the cart's snapshots and so has the rebuild aggregate (decision D172). */
    rebuilds: Boolean = false,
    /** The node's bound on its commands in flight (decision D228 ②). */
    val inFlight: InFlightLimit = InFlightLimit(),
    /** How the state reads replay the log (review R4-Q, Q-1): at once, unless a test gates them. */
    replayGate: ReplayGate = ReplayGate.OPEN,
    /** The most streams a state read replays. */
    maxReplay: Int = KernelStateReads.DEFAULT_MAX_REPLAY,
    /** How long a state read of a minimum version waits for it (review R4-Q, Q-13). */
    minVersionWait: kotlin.time.Duration = KernelStateReads.DEFAULT_MIN_VERSION_WAIT,
    /** The node's service routes: their handlers and authorizers. */
    serviceRoutes: ServiceRoutes = ServiceRoutes.NONE,
    /** The node's aggregates besides the cart, which [manifest] then declares. */
    aggregates: List<AggregateModel<*>> = emptyList(),
    /** The node's authorizer; none by default, as a node without the application's. */
    authorizer: CommandAuthorizer? = null,
    /**
     * The deadlines of the node's waits, held until a test passes them; the runtime's deadline threads by default. While
     * held, the waits and their executions run on one thread of their own ([passDeadlinesAfter]).
     */
    private val deadlines: HeldDeadlines? = null,
    /** The application's problem mappers, in order (#6510). */
    mappers: List<ProblemMapper> = emptyList(),
    /** The subscriptions of the node's log, which [startSubscriptions] starts; with any, they are its waits' hops. */
    subscriptions: List<Subscription> = emptyList(),
    ownership: Ownership = Ownership.OWNER,
    lifecycle: Collection<String> = cartLifecycle(ownership),
    cart: ((MutableList<Command<*>>) -> AggregateModel<*>)? = null,
    /** The access policies the node's kernel holds each command to; none by default, the default rule deciding. */
    writePolicies: WritePolicies = WritePolicies.NONE,
    partitions: Int = 2,
    val log: InMemoryEventLog = InMemoryEventLog(partitions = partitions),
    router: CommandRouter? = null,
    queries: (EventLog) -> HttpQueries = { HttpQueries.NONE },
) {

    /** While set, a command's settlement reaches its wait only once it completes, after what a subscription signalled. */
    @Volatile
    var settleGate: CompletableDeferred<Unit>? = null

    /** While set, told of each signal of the node's subscriptions, once its wait took it. */
    @Volatile
    var signalTaken: ((WaitSignal) -> Unit)? = null

    /** While set, every append waits for it: the commands stay in flight, as on a store that slowed down. */
    @Volatile
    var appendGate: CompletableDeferred<Unit>? = null

    /** While set, every append answers [AppendOutcome.Unwritable] with it before touching [log]. */
    @Volatile
    var unwritable: Throwable? = null

    /** While set, completed once the next append is in [log]. */
    @Volatile
    var appended: CompletableDeferred<Unit>? = null

    /** While set, every read of [log] by the kernel, the state reads and the queries fails as a store that is down. */
    @Volatile
    var unavailable: Boolean = false

    /** While set, a version no read of [log] gives, as a log that lost that stream of each aggregate. */
    @Volatile
    var lost: Int? = null

    /** While set, a version every read of [log] yields twice, as a log that stored that stream twice. */
    @Volatile
    var twice: Int? = null

    /** While set, every read of [log] throws this failure before touching [log]. */
    @Volatile
    var readFailure: RuntimeException? = null

    /** The streams read from [log] by [EventLog.read], by the kernel, the state reads and the queries. */
    val streamsRead = AtomicInteger()

    /** [log] as the node reads it: unavailable while [unavailable] is set. */
    private val store: EventLog = object : EventLog by log {
        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
            ensureAvailable()
            readFailure?.let { throw it }
            return log.read(ref, fromVersion, toVersion)
                .filter { it.version != lost }
                .transform { stream ->
                    emit(stream)
                    if (stream.version == twice) emit(stream)
                }
                .onEach { streamsRead.incrementAndGet() }
        }

        override suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String) =
            ensureAvailable().let { log.findByRequestId(type, tenantId, requestId) }

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String) =
            ensureAvailable().let { log.findByRequestId(ref, requestId) }

        // The events model in memory scans the log by its partitions' heads.
        override suspend fun head(partition: Int): Long? = ensureAvailable().let { log.head(partition) }

        override suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> =
            ensureAvailable().let { log.heads(partitions) }

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            unwritable?.let { return AppendOutcome.Unwritable(it) }
            appendGate?.await()
            return log.append(stream, transport).also { appended?.complete(Unit) }
        }

        private fun ensureAvailable() {
            if (unavailable) throw StorageUnavailableException("The log is unavailable; retry later.")
        }
    }

    /** The commands the node decided, in order. */
    val commands: MutableList<Command<*>> = CopyOnWriteArrayList()

    /**
     * The kernel's executions that ended, whatever their outcome. A command answered before it runs (a wait that ends
     * at `accepted`, or one that times out before the commit) still holds its place among the node's commands in
     * flight ([inFlight]) after its answer: a test that needs the place waits for this count to pass the one it read
     * before the request, then for [inFlight] to be empty.
     */
    val executed = AtomicInteger()

    /** The commit times of the kernel: the system clock unless a test sets it. */
    var now: () -> Long = System::currentTimeMillis
    val kernel = Kernel(
        store,
        clock = { now() },
        policies = writePolicies,
        observer = object : Observer {
            override fun executing(command: Command<*>, commandType: String): Observation = object : Observation {
                override fun end() {
                    executed.incrementAndGet()
                }
            }
        },
    )
    val snapshots = InMemorySnapshotStore()

    /** The loads of [snapshots] by the state reads. */
    val snapshotsLoaded = AtomicInteger()

    /** The node's waits, which a test reads the count of. */
    val registry = WaitRegistry()
    private val origin = Origin("shop-service", "node-1")

    /** The one thread the waits and their executions run on while the [deadlines] are held. */
    private val waits: ExecutorService? = deadlines?.let {
        Executors.newSingleThreadExecutor { task -> Thread(task, "http-node-waits").apply { isDaemon = true } }
    }
    private val signals = LocalSignalSender(origin.node, registry).let { local ->
        SignalSender { to, signal, deadline ->
            local.send(to, signal, deadline)
            signalTaken?.invoke(signal)
        }
    }
    private val subscriptionRuntime = subscriptions.takeIf { it.isNotEmpty() }?.let {
        val group = testGroup(CONTEXT)
        SubscriptionRuntime(group, log, InMemoryCheckpointStore(), InMemoryFailureLedger(), it, signals = signals)
    }
    private val coordinator = WaitCoordinator(
        Executor(kernel, limit = inFlight),
        registry,
        subscriptionRuntime ?: auditDirectory,
        signals,
        origin,
        WaitOptions(maxTimeout = 30.seconds, defaultTimeout = defaultWaitTimeout),
        executionContext = waits?.asCoroutineDispatcher() ?: Dispatchers.Default,
        router = router ?: CommandRouter { _, _, _, local -> local().also { settleGate?.await() } },
        deadlines = deadlines ?: WaitDeadlines.SHARDED,
    )

    /** Starts the node's [subscriptions] on both partitions of its log; [stopSubscriptions] stops them. */
    suspend fun startSubscriptions() = checkNotNull(subscriptionRuntime).start(setOf(0, 1))

    suspend fun stopSubscriptions() = subscriptionRuntime?.stop()

    /**
     * Passes the held [deadlines] once [appended] completed and the command that appended has settled: on the waits'
     * thread, behind its waiter, which reaches the hop it settled at first. A command's answer then times out after
     * its commit, however long the commit took.
     */
    fun passDeadlinesAfter(appended: Deferred<Unit>) = runBlocking {
        withTimeout(10.seconds) {
            appended.await()
            coordinator.join()
        }
        checkNotNull(deadlines).passOn(checkNotNull(waits))
    }
    private val domainModels =
        listOf(cart?.invoke(commands) ?: cartModel(commands, mounted, ownership, lifecycle = lifecycle)) + aggregates
    private val models = ModelRegistry(
        domainModels +
            listOfNotNull(jobs.takeIf { it.isNotEmpty() }?.let { ScheduleJobModel.model(CONTEXT, it) }) +
            listOfNotNull(SnapshotRebuildModel.model(CONTEXT, setOf("cart")).takeIf { rebuilds }),
    )
    val gateway = CommandGateway(
        models,
        mapOf(CONTEXT to coordinator),
        authorizer = authorizer,
        transformers = transformers,
        validators = validators,
        ids = ids,
        tenants = tenants,
        // As a node's: a creation without an id looks its request up first, so its retry keeps the id it took.
        committed = CommittedRequests.of(store),
        policies = writePolicies,
        shardedJobs = ShardedJobs.of(mapOf(CONTEXT to jobs), mapOf(CONTEXT to log.partitions)),
    )
    val reads = KernelStateReads(
        models,
        mapOf(
            CONTEXT to KernelStateReads.ContextReads(
                kernel,
                object : SnapshotStore by snapshots {
                    override suspend fun load(ref: AggregateRef): SnapshotRecord? =
                        snapshots.load(ref).also { snapshotsLoaded.incrementAndGet() }
                },
            ),
        ),
        replayGate,
        maxReplay,
        minVersionWait,
    )

    /** The query models of the node's routes. */
    val httpQueries: HttpQueries = queries(store)

    /** The node's Manifest. */
    val manifest: Manifest =
        (manifest ?: cartManifest(lifecycle = lifecycle.sorted(), mounted = mounted, ownership = ownership))
            .withJobs(jobs)

    init { checkManifest(this.manifest, domainModels) }

    /** The node's public routes, which [client] calls and a test may serve on a real server. */
    val routes: RouterFunction<ServerResponse> = wowRoutes(
        this.manifest,
        gateway,
        reads,
        callers,
        options,
        httpQueries,
        routes = serviceRoutes,
        mappers = mappers,
        commandNames = NodeRouteCommandNames(models, ContractDirectory(this.manifest)),
    )
    val client: WebTestClient = WebTestClient
        .bindToRouterFunction(routes)
        .build()
        .mutate()
        .responseTimeout(Duration.ofSeconds(10))
        .build()
}

val json: JsonMapper = JsonMapper.builder().build()

/** This Manifest with a saga subscription of each of [jobs] in its first context, and its job commands (D198). */
private fun Manifest.withJobs(jobs: List<ScheduleJob>): Manifest {
    if (jobs.isEmpty()) {
        return this
    }
    val context = contexts.first()
    val subscriptions = jobs.map { job ->
        SubscriptionManifest(
            "Jobs.${job.name}",
            SubscriptionKind.SAGA,
            SubscriptionSource(context.name, listOf(ScheduleJobs.AGGREGATE)),
            FunctionManifest(FunctionKind.SAGA, context.name, "Jobs", job.name),
            job = JobManifest(job.name, job.rule.expression, job.rule.timeZone, job.scope),
        )
    }
    return copyWith(
        contexts = listOf(
            context.copyWith(
                subscriptions = context.subscriptions + subscriptions,
                commands = SystemCommands.jobs(context.name),
            ),
        ) + contexts.drop(1)
    )
}

/** The response: its status, content type and headers, and its body as JSON and as [text] (null when it has none). */
class Answer(
    val status: Int,
    val contentType: String?,
    val body: JsonNode?,
    val headers: HttpHeaders,
    val text: String? = null,
)

fun WebTestClient.RequestHeadersSpec<*>.answer(): Answer {
    val result = exchange().expectBody(String::class.java).returnResult()
    return Answer(
        status = result.status.value(),
        contentType = result.responseHeaders.contentType?.toString(),
        body = result.responseBody?.takeIf { it.isNotBlank() }?.let { json.readTree(it) },
        headers = result.responseHeaders,
        text = result.responseBody,
    )
}

/**
 * Sends `POST [path]` as [user] with [body] and the extra [headers], as `Content-Type` [type]: JSON, with a body or
 * none, as a client sends a POST (#7331); no type when [type] is null.
 */
fun HttpNode.post(
    path: String,
    body: String? = "{}",
    user: String? = "alice",
    headers: Map<String, String> = emptyMap(),
    type: String? = "application/json",
): Answer = client.post().uri(path).headers { http ->
    user?.let { http.set("X-User", it) }
    type?.let { http.set("Content-Type", it) }
    headers.forEach { (name, value) -> http.set(name, value) }
}.let { spec -> if (body == null) spec else spec.bodyValue(body) }.answer()

fun HttpNode.get(path: String, user: String? = "alice", headers: Map<String, String> = emptyMap()): Answer =
    client.get().uri(path).headers { http ->
        user?.let { http.set("X-User", it) }
        headers.forEach { (name, value) -> http.set(name, value) }
    }.answer()

/**
 * Bodies that do not read as a request's JSON, and what a route says of each after naming its body: where it goes wrong, never
 * with the client's own text (#8115) or a name of the JSON library's.
 */
val NOT_JSON: Map<String, String> = linkedMapOf(
    "{" to "is not JSON (line 1, column 2).",
    "secret12a4" to "is not JSON (line 1, column 1).",
    """{"a":secret12a4}""" to "is not JSON (line 1, column 6).",
    "[".repeat(DEEP) to TOO_LARGE,
    """{"a":${"9".repeat(DEEP)}}""" to TOO_LARGE,
    """{"secret12a4":1,"secret12a4":2}""" to "gives a property twice (line 1, column 29).",
)

/** Asserts an operator's route refused a body for [member], which it does not take: as malformed, naming it. */
fun Answer.assertUnknownMember(member: String) {
    status.assert().describedAs(member).isEqualTo(400)
    body!!["code"].asString().assert().describedAs(member).isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
    body["detail"].asString().assert().contains("'$member'")
    val violation = body["violations"].toList().single()
    violation["path"].asString().assert().isEqualTo(member)
    violation["code"].asString().assert().isEqualTo("unknown-property")
}

private const val TOO_LARGE = "nests too deep, or holds a number or a name that is too long."

/** Past what a request's JSON may nest, and past the digits one of its numbers may have. */
private const val DEEP = 1_001
