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

package me.ahoo.wow.runtime.admission

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.RecordingObserver
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.runtime.wait.failed
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A service's synchronous call at admission (decision D193): its root command's tenant, scope, operator and causation
 * are taken from a service identity only, and the command is then a derived one (decision D199), executed with the
 * call's wait context and answered at COMMITTED.
 */
class CallAdmissionTest {
    data class AddItem(val sku: String)
    data class ItemAdded(val sku: String)

    class Cart

    private val commands = CopyOnWriteArrayList<Command<*>>()
    private val model = aggregate<Cart>(CONTEXT, "cart") {
        initial { Cart() }
        decide<AddItem>(Creation.ALLOWED) { _, body ->
            commands += command
            Decision.events(ItemAdded(body.sku))
        }
        evolve<ItemAdded> { }
    }
    private val origin = Origin("shop", "node-1")
    private val registry = WaitRegistry()
    private val log = InMemoryEventLog(partitions = 2)

    /** The signals sent to other nodes: the origins of the calls' waits. */
    private val remote = CopyOnWriteArrayList<WaitSignal>()

    /** Holds every command back until it completes, when set: an execution that outlasts its caller. */
    @Volatile
    private var hold: CompletableDeferred<Unit>? = null

    /** Completed once a command reached the router. */
    private val routed = CompletableDeferred<Unit>()

    /** Fails every command's routing with it, when set, after [hold]: a forward that throws. */
    @Volatile
    private var failure: Exception? = null

    /** Settles every routed command FAILED after it ran, when set: an outcome with an error. */
    @Volatile
    private var failLate: Boolean = false

    private fun coordinator(
        defaultTimeout: Duration = WaitPlan.DEFAULT_TIMEOUT,
        policies: WritePolicies = WritePolicies.NONE,
    ) = WaitCoordinator(
        Executor(Kernel(log, policies = policies), laneCapacity = 4),
        registry,
        SubscriptionDirectory.NONE,
        LocalSignalSender(origin.node, registry, remote = SignalSender { _, signal, _ -> remote += signal }),
        origin,
        WaitOptions(maxTimeout = 30.seconds, defaultTimeout = defaultTimeout),
        router = CommandRouter { _, _, _, local ->
            routed.complete(Unit)
            hold?.await()
            failure?.let { throw it }
            local().let { if (failLate) Settlement(it.committed.failed(ResultCodes.FAILED, "Late.")) else it }
        },
    )

    private val coordinator = coordinator()

    private fun gateway(observer: Observer = Observer.NONE, coordinator: WaitCoordinator = this.coordinator) =
        CommandGateway(
            ModelRegistry(listOf(model)),
            mapOf(CONTEXT to coordinator),
            committed = CommittedRequests.of(log),
            observer = observer,
            policies = WritePolicies.NONE,
        )

    private val service = Caller(subject = "service:basket", service = true)
    private val buyer = Caller(TENANT, Scope("mallory"), subject = "mallory")
    private val root = Causation("root-1", "basket/t/alice@2")

    private fun call(
        commandId: String = "call-1",
        owner: String = "alice",
        wait: WaitContext? = null,
        facts: Map<String, String> = emptyMap(),
    ) = CallContext(
        commandId = commandId,
        tenantId = TENANT,
        scope = Scope(owner),
        causation = root,
        operator = Operator(owner, TENANT),
        wait = wait,
        facts = facts,
    )

    private fun request(
        caller: Caller,
        call: CallContext?,
        aggregateId: String? = "cart-1",
        requestId: String? = "request-1",
        target: TargetScope? = null,
        headers: Map<String, String> = emptyMap(),
    ) = ServerCommandRequest(
        context = CONTEXT,
        aggregate = "cart",
        command = "AddItem",
        body = CommandBody.of("""{"sku":"mug"}"""),
        caller = caller,
        aggregateId = aggregateId,
        targetScope = target,
        requestId = requestId,
        headers = headers,
        call = call,
    )

    @Test
    fun `a caller that is not a service identity should not assert a call`(): Unit = runBlocking {
        val result = gateway().execute(request(buyer, call()))
        result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        result.error!!.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        // Its claimed command id is not taken either.
        result.commandId.assert().isNotEqualTo("call-1")
        commands.assert().isEmpty()
    }

    @Test
    fun `a call should name its scope in the call alone`(): Unit = runBlocking {
        val result = gateway().execute(request(service, call(), target = TargetScope(TENANT, Scope("bob"))))
        result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        commands.assert().isEmpty()
    }

    @Test
    fun `a service's call should be the root command's derived command, answered at COMMITTED`(): Unit = runBlocking {
        val result = gateway().execute(request(service, call()))
        result.status.assert().describedAs(result.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        result.hop.stage.assert().isEqualTo(Stage.COMMITTED)
        result.commandId.assert().isEqualTo("call-1")
        val command = commands.single()
        command.id.assert().isEqualTo("call-1")
        command.requestId.assert().isEqualTo("request-1")
        command.ref.tenantId.assert().isEqualTo(TENANT)
        command.scope.assert().isEqualTo(Scope("alice"))
        command.operator.assert().isEqualTo(Operator("alice", TENANT))
        command.causation.assert().isEqualTo(root)

        // A derived command is not checked against its scope on an existing target (decision D199): the root
        // command was authorized where it was admitted.
        val other = gateway().execute(request(service, call("call-2", owner = "bob"), requestId = "request-2"))
        other.status.assert().describedAs(other.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    /**
     * #7509: a saga's call (no request) acts for a root command its own service admitted, so it names any scope and is
     * the service's own derived command; the same root made for a caller's request is that caller's, admitted by this
     * node's rules: it names another scope only with the caller's reach, and records the caller acting elsewhere.
     */
    @Test
    fun `a saga's call should stay trusted, and a call made for a caller's request be admitted as that caller's`(): Unit =
        runBlocking {
            fun rooted(id: String, request: CallRequest?) = CallContext(
                commandId = id,
                tenantId = TENANT,
                scope = Scope("alice"),
                // A caller's request names no causation (#7692).
                causation = root.takeIf { request == null },
                operator = Operator("alice", TENANT),
                request = request,
            )
            val elsewhere = TargetScope("other", Scope("bob"))
            // A saga's call names another tenant's scope as its root's, trusted.
            val saga = CallContext("call-1", "other", Scope("bob"), root, Operator("alice", TENANT))
            gateway().execute(request(service, saga)).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            commands.last().ref.tenantId.assert().isEqualTo("other")
            // A caller's request naming it without the reach to: refused, as its own request would be.
            val refused = gateway().execute(
                request(service, rooted("call-2", CallRequest(false, elsewhere)), requestId = "request-2"),
            )
            refused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            refused.error!!.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            refused.error!!.message.assert().isEqualTo("The caller may not act in another scope.")
            // With the reach: admitted there, recorded as the caller acting elsewhere.
            val admitted = gateway().execute(
                request(service, rooted("call-3", CallRequest(true, elsewhere)), requestId = "request-3"),
            )
            admitted.status.assert().describedAs(admitted.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            commands.last().ref.tenantId.assert().isEqualTo("other")
            commands.last().scope.assert().isEqualTo(Scope("bob"))
            commands.last().operator.assert().isEqualTo(Operator("alice", TENANT, actedElsewhere = true))
            commands.assert().hasSize(2)
        }

    @Test
    fun `a call made for a caller's request naming its own tenant and scope should carry no target (#7498)`(): Unit =
        runBlocking {
            val own = CallContext(
                commandId = "call-4",
                tenantId = TENANT,
                scope = Scope("alice"),
                // A caller's request names no causation (#7692).
                causation = null,
                operator = Operator("alice", TENANT),
                request = CallRequest(false, TargetScope(TENANT, Scope("alice"))),
            )
            // No target: admitted though the caller may not act elsewhere, and recorded as not acting elsewhere.
            val admitted = gateway().execute(request(service, own, requestId = "request-4"))
            admitted.status.assert().describedAs(admitted.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            commands.last().operator.assert().isEqualTo(Operator("alice", TENANT))
        }

    /** A call made for alice's request, naming no causation. */
    private fun requested(id: String) =
        CallContext(id, TENANT, Scope("alice"), null, Operator("alice", TENANT), request = CallRequest())

    /**
     * #7692: the caller a service-mode request is made for is its principal. Its command records that caller, as a
     * request at the public port does, and no causation, so it is no derived command: the kernel's owner and space
     * guard and the access policies decide it for that caller. A saga's call stays the service's own, derived.
     */
    @Test
    fun `a call made for a caller's request should record that caller and no causation, a saga's call neither`(): Unit =
        runBlocking {
            val request = requested("call-1")
            gateway().execute(request(service, request)).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            // A call carries no roles: what a policy asks of them, it cannot know.
            commands.single().caller.assert()
                .isEqualTo(Caller(TENANT, Scope("alice"), subject = "alice", rolesKnown = false))
            commands.single().causation.assert().isNull()
            gateway().execute(request(service, call("call-2"), requestId = "request-2")).status.assert()
                .isEqualTo(CommandResult.Status.SUCCEEDED)
            commands.last().caller.assert().isNull()
            commands.last().causation.assert().isEqualTo(root)
        }

    @Test
    fun `the authorizer should be asked about the caller a request is made for, and about the service for its own call`(): Unit =
        runBlocking {
            val asked = CopyOnWriteArrayList<Caller>()
            val gateway = CommandGateway(
                ModelRegistry(listOf(model)),
                mapOf(CONTEXT to coordinator),
                committed = CommittedRequests.of(log),
                authorizer = CommandAuthorizer { caller, _ ->
                    asked += caller
                    Authorization.Allowed
                },
                policies = WritePolicies.NONE,
            )
            val request = requested("call-1")
            gateway.execute(request(service, request))
            gateway.execute(request(service, call("call-2"), requestId = "request-2"))
            asked.assert()
                .containsExactly(Caller(TENANT, Scope("alice"), subject = "alice", rolesKnown = false), service)
        }

    /**
     * #7692: the aggregate's access policy decides a call made for a caller's request for that caller, as at the public
     * port, where a saga's call, the service's own derived command, is trusted.
     */
    @Test
    fun `an access policy should decide a call made for a caller's request, and trust a saga's call`(): Unit =
        runBlocking {
            val alicesOnly = accessPolicy(Cart::class.java) {
                readWrite { caller -> allowIf(caller.subject == "alice") }
            }
            val gateway = gateway(
                coordinator = coordinator(policies = { if (it == model.type) alicesOnly else null }),
            )
            fun mallorys(id: String) =
                CallContext(id, TENANT, Scope("mallory"), null, Operator("mallory", TENANT), request = CallRequest())
            gateway.execute(request(service, requested("call-1"))).status.assert()
                .isEqualTo(CommandResult.Status.SUCCEEDED)
            val refused = gateway.execute(request(service, mallorys("call-2"), requestId = "request-2"))
            refused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            refused.error!!.code.assert().isIn(FrameworkCodes.AGGREGATE_FORBIDDEN, FrameworkCodes.AGGREGATE_NOT_FOUND)
            // The same caller's root as a saga's call, with its causation and no request.
            val saga = CallContext("call-3", TENANT, Scope("mallory"), root, Operator("mallory", TENANT))
            gateway.execute(request(service, saga, requestId = "request-3")).status.assert()
                .isEqualTo(CommandResult.Status.SUCCEEDED)
            commands.map { it.id }.assert().containsExactly("call-1", "call-3")
        }

    /**
     * #7692: a call a service makes as another service's identity is that identity's request: its subject is one the
     * framework reserves and not the calling service's own, so the called node refuses it, as its public port does.
     */
    @Test
    fun `a call made as another service's identity should be refused as a reserved subject`(): Unit = runBlocking {
        val payment = CallContext(
            "call-1",
            TENANT,
            Scope.NONE,
            null,
            Operator("service:payment", TENANT),
            request = CallRequest(),
        )
        val refused = gateway().execute(request(service, payment))
        refused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        refused.error!!.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        refused.error!!.message.assert().startsWith("The caller's subject service:payment starts with service:")
        commands.assert().isEmpty()
    }

    /**
     * #7064: `wow:` starts the request ids the framework gives its own commands, which anyone can compute. Admission
     * refuses it from a caller's request, one through a call too (#7692), and takes it on the service's own call and on
     * an id the framework derived, which a decide function's call carries marked: the in-process client's, and a
     * caller's request through a call whose root marks it.
     */
    @Test
    fun `a request id the framework's prefix starts should be refused, but on the service's own call or the framework's own`(): Unit =
        runBlocking {
            val framework = "wow:call-of-request-1"
            val refused = gateway().execute(request(buyer, null, requestId = framework))
            refused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            refused.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            refused.error!!.message.assert().isEqualTo(
                "A request id never starts with wow:: the framework gives those to its own commands.",
            )
            commands.assert().isEmpty()

            val called = gateway().execute(request(service, call(), requestId = framework))
            called.status.assert().describedAs(called.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            val derived = gateway().execute(
                request(buyer, null, aggregateId = "cart-2", requestId = "wow:derived-1").copyWith(
                    frameworkRequestId = true,
                ),
            )
            derived.status.assert().describedAs(derived.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            val requested = gateway().execute(request(service, requested("call-2"), "cart-3", "wow:named-1"))
            requested.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            requested.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            val marked = gateway().execute(
                request(service, requested("call-3"), "cart-3", "wow:derived-2").copyWith(frameworkRequestId = true),
            )
            marked.status.assert().describedAs(marked.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            commands.map { it.requestId }.assert().containsExactly(framework, "wow:derived-1", "wow:derived-2")
        }

    /** A service's own call to the cart [aggregateId] as a saga makes one: its command id the request id, both [id]. */
    private fun sourced(
        id: String,
        source: String?,
        aggregateId: String? = "cart-1",
        requestId: String? = id,
        caller: Caller = service,
        vouched: Boolean = false,
    ) = request(
        caller,
        CallContext(
            commandId = id,
            tenantId = TENANT,
            scope = Scope("alice"),
            causation = root.takeIf { !vouched },
            operator = Operator("alice", TENANT),
            request = CallRequest(frameworkRequestId = true).takeIf { vouched },
            sourceAppendId = source,
        ),
        aggregateId,
        requestId,
    )

    /** Only what a saga derives is compared by its source: whoever else names one is admitted as if it named none. */
    @Test
    fun `a call keeps the source commit it names only under a request id the framework derived, its command's own`(): Unit =
        runBlocking {
            gateway().execute(sourced("wow:own", SENT)).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            commands.single().sourceAppendId.assert().isEqualTo(SENT)
            // Omitting Wow-Request-Id falls back to commandId, so a framework commandId still admits the source.
            gateway().execute(sourced("wow:omitted", SENT, requestId = null))
                .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            commands.last().run { requestId to sourceAppendId }.assert().isEqualTo("wow:omitted" to SENT)

            val others = mapOf(
                "a plain id" to sourced("own", SENT),
                "an omitted request id with a plain command id" to sourced("plain-omitted", SENT, requestId = null),
                "a request id that is not its command's" to sourced("wow:c", SENT, requestId = "wow:r"),
                "no source" to sourced("wow:none", null),
                "a caller's request" to sourced("wow:vouched", SENT, vouched = true).copyWith(frameworkRequestId = true),
            )
            others.forEach { (case, request) ->
                val result = gateway().execute(request)
                result.status.assert().describedAs("$case: $result").isEqualTo(CommandResult.Status.SUCCEEDED)
                val expectedId = request.requestId ?: request.call!!.commandId
                commands.last().run { requestId to sourceAppendId }.assert().describedAs(case)
                    .isEqualTo(expectedId to null)
            }

            // One whose sender is no service is refused, and its command id is not taken, so neither is its source.
            val stranger = sourced("wow:stranger", SENT, caller = buyer)
            gateway().execute(stranger).error!!.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            stranger.admittedSource("given-by-admission", "wow:stranger").assert().isNull()
        }

    @Test
    fun `a call sent again is its repeat from the same source, and a conflict from another or where none is stored`():
        Unit = runBlocking {
        for (cart in listOf("cart-1", null)) {
            gateway().execute(sourced("wow:sourced-$cart", SENT, cart))
            gateway().execute(sourced("wow:unsourced-$cart", null, cart))
            commands.clear()

            gateway().execute(sourced("wow:sourced-$cart", SENT, cart)).duplicate.assert().isTrue()
            // A call that names none is compared with nothing, as one of an older service.
            gateway().execute(sourced("wow:sourced-$cart", null, cart)).duplicate.assert().isTrue()
            mapOf("wow:sourced-$cart" to SENT, "wow:unsourced-$cart" to null).forEach { (id, stored) ->
                val conflict = assertThrows<SourceCommitConflictException> {
                    gateway().execute(sourced(id, OTHER, cart))
                }
                conflict.run { listOf(requestId, sent, this.stored) }.assert().isEqualTo(listOf(id, OTHER, stored))
            }
            commands.assert().isEmpty()
        }
    }

    @Test
    fun `a call should carry its root request's propagating facts, not the calling service's`(): Unit = runBlocking {
        // The edge recorded the calling service's own application; the call carries the root request's.
        val serviceFacts = mapOf(RequestFacts.APP_ID to "basket-service", "X-Trace" to "t-1")
        val result = gateway().execute(
            request(service, call(facts = mapOf(RequestFacts.APP_ID to "console")), headers = serviceFacts),
        )
        result.status.assert().describedAs(result.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        commands.single().headers.assert().isEqualTo(mapOf("X-Trace" to "t-1", RequestFacts.APP_ID to "console"))

        // A root request without an application leaves the call without one: never the calling service's.
        val bare = gateway().execute(request(service, call("call-2"), requestId = "request-2", headers = serviceFacts))
        bare.status.assert().describedAs(bare.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        commands.last().headers.assert().isEqualTo(mapOf("X-Trace" to "t-1"))
    }

    @Test
    fun `a call that creates without an id should keep its aggregate when it is called again`(): Unit = runBlocking {
        val first = gateway().execute(request(service, call(), aggregateId = null))
        first.status.assert().describedAs(first.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        val again = gateway().execute(request(service, call(), aggregateId = null))
        again.ref.assert().isEqualTo(first.ref)
        again.duplicate.assert().isTrue()
        commands.assert().hasSize(1)
    }

    @Test
    fun `a call should signal the hops of the wait it carries to the wait's origin`(): Unit = runBlocking {
        val wait = WaitContext(
            "wait-1",
            Origin("basket", "basket-1"),
            listOf(Hop.committed(CONTEXT)),
            System.currentTimeMillis() + 60_000,
        )
        val observer = RecordingObserver()
        val result = gateway(observer).execute(request(service, call(wait = wait)))
        result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        val signal = remote.single()
        signal.waitId.assert().isEqualTo("wait-1")
        signal.result.commandId.assert().isEqualTo("call-1")
        signal.result.hop.assert().isEqualTo(Hop.committed(CONTEXT))
        // Admitted in a trace of its own, which its execution continues (decision D174).
        observer.seen.assert().containsExactly("admit <- null")
    }

    @Test
    fun `a call whose outcome is not known within its timeout should answer a timeout and go on`(): Unit =
        runBlocking {
            val slow = coordinator(defaultTimeout = 100.milliseconds)
            val held = CompletableDeferred<Unit>().also { hold = it }
            val result = gateway(coordinator = slow).execute(request(service, call()))
            result.status.assert().describedAs(result.toString()).isEqualTo(CommandResult.Status.FAILED)
            result.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
            result.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
            result.commandId.assert().isEqualTo("call-1")
            commands.assert().isEmpty()

            // The execution goes on apart from the caller; a stopping node joins it.
            held.complete(Unit)
            slow.join()
            commands.single().id.assert().isEqualTo("call-1")
            // Retried with the same request id, the call finds what the first one committed (decision D191).
            val again = gateway(coordinator = slow).execute(request(service, call()))
            again.status.assert().describedAs(again.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            again.duplicate.assert().isTrue()
        }

    @Test
    fun `a call whose forward throws should fail its caller with the failure`(): Unit = runBlocking {
        failure = IllegalStateException("The route failed.")
        assertThrownBy<IllegalStateException> { runBlocking { gateway().execute(request(service, call())) } }
            .hasMessage("The route failed.")
        commands.assert().isEmpty()
    }

    @Test
    fun `a call whose forward throws after its timeout should only be logged`(): Unit = runBlocking {
        val slow = coordinator(defaultTimeout = 100.milliseconds)
        val held = CompletableDeferred<Unit>().also { hold = it }
        val result = gateway(coordinator = slow).execute(request(service, call()))
        result.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
        failure = IllegalStateException("The route failed late.")
        held.complete(Unit)
        slow.join()
        slow.executing.assert().isEqualTo(0)
        commands.assert().isEmpty()
    }

    @Test
    fun `a call that fails after its timeout should only be logged`(): Unit = runBlocking {
        val slow = coordinator(defaultTimeout = 100.milliseconds)
        val held = CompletableDeferred<Unit>().also { hold = it }
        failLate = true
        val result = gateway(coordinator = slow).execute(request(service, call()))
        result.error!!.code.assert().isEqualTo(ResultCodes.WAIT_TIMEOUT)
        held.complete(Unit)
        slow.join()
        slow.executing.assert().isEqualTo(0)
    }

    @Test
    fun `a call should end with its execution when its stopping coordinator cancels it`(): Unit = runBlocking {
        val stopping = coordinator()
        hold = CompletableDeferred()
        val caller = async(Dispatchers.Default) {
            runCatching { gateway(coordinator = stopping).execute(request(service, call())) }
        }
        // Cancelled while it routes, not before it starts.
        routed.await()
        // A node that stops cancels what still executes once it has joined it for long enough.
        stopping.close()
        caller.await().exceptionOrNull().assert().isInstanceOf(CancellationException::class.java)
        commands.assert().isEmpty()
    }

    @Test
    fun `a call should not be cancelled with its caller`(): Unit = runBlocking {
        val held = CompletableDeferred<Unit>().also { hold = it }
        val caller = launch(Dispatchers.Default) { gateway().execute(request(service, call())) }
        while (coordinator.executing == 0) {
            yield()
        }
        // The HTTP request that carried the call is cancelled: its client gave up or its connection closed.
        caller.cancelAndJoin()
        held.complete(Unit)
        coordinator.join()
        commands.single().id.assert().isEqualTo("call-1")
    }

    @Test
    fun `a call should name its command and its tenant`() {
        assertThrownBy<IllegalArgumentException> { call(commandId = " ") }
        assertThrownBy<IllegalArgumentException> { CallContext("c", " ", Scope.NONE, root) }
    }

    private companion object {
        const val CONTEXT = "shop"
        const val TENANT = "t1"
        const val SENT = "019a00d8-cc18-7c5e-9b3a-4f1d2e6a8c07"
        const val OTHER = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07"
    }
}
