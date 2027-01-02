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

package me.ahoo.wow.runtime.command

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalCommand
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.CommandValidator
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.CreationIds
import me.ahoo.wow.runtime.admission.RequestAnswer
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.binding.AddItems
import me.ahoo.wow.runtime.binding.CART
import me.ahoo.wow.runtime.binding.SHOP
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.tenant.TenantPolicy
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.JsonNodeFactory
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #7739: a caller's request a relaying node marked as one (`CommandWire.relayed`) is authorized at the serving node's
 * intake by this node's own command authorizer, told that the caller is one a calling service vouches for
 * (`CommandAction.vouched`, as #7692 does for a synchronous call in service mode), in the tenant and scope this node's
 * caller admission decided. It is asked after that admission and before the body is read, the validators run and any
 * store is read; a refusal is answered as the port answers its authorizer's, and nothing is appended. A record no
 * relaying node marked is not asked, nor is an internal command, which is answered as one the context does not have
 * first.
 */
class IntakeRelayedAuthorizationTest {
    /** A parcel's packing, whose body records that it was built: its construction is the body's side effect. */
    data class Pack(val label: String) {
        init {
            steps += "body"
        }
    }

    data class Packed(val label: String)

    /** A parcel's shipping, mounted under it: no decide function of the parcel takes it. */
    data class Ship(val carrier: String)

    /** A box's seal, which only the service's own code sends. */
    @InternalCommand
    data class Seal(val reason: String)

    data class Sealed(val reason: String)

    class ParcelState

    private val parcel = AggregateType(SHOP, "parcel")
    private val box = AggregateType(SHOP, "box")

    private val parcelModel = aggregate<ParcelState>(SHOP, "parcel") {
        initial { ParcelState() }
        decide<Pack>(Creation.ALLOWED) { _, body -> Decision.events(Packed(body.label)) }
        mount<Ship>()
        evolve<Packed> { }
    }

    private val cart = cartModel()

    private val boxModel = aggregate<ParcelState>(SHOP, "box") {
        initial { ParcelState() }
        decide<Seal>(Creation.ALLOWED) { _, body -> Decision.events(Sealed(body.reason)) }
        evolve<Sealed> { }
    }

    init {
        steps.clear()
    }

    private val log = InMemoryEventLog()
    private val topics = InMemoryTopics(1)
    private val sourceTopics = SourceTopics(topics, "", topics, intake = true)

    /** What the authorizer was asked, in order. */
    private val asked = CopyOnWriteArrayList<Pair<Caller, CommandAction>>()

    /** Whether the authorizer allows what it is asked; it denies with [DENIAL] otherwise. */
    @Volatile
    private var allows = false

    /** What the authorizer throws instead of answering, if anything. */
    @Volatile
    private var failure: Throwable? = null

    /** What the authorizer waits for before it answers, if anything. */
    @Volatile
    private var gate: CompletableDeferred<Unit>? = null

    private val authorizer = CommandAuthorizer { caller, action ->
        asked += caller to action
        steps += "authorized"
        gate?.await()
        failure?.let { throw it }
        if (allows) Authorization.Allowed else DENIAL
    }

    /** The wait signals the intake sent, in order. */
    private val signalled = CopyOnWriteArrayList<WaitSignal>()

    /** What the store of the creations does before it answers a lookup. */
    @Volatile
    private var lookup: () -> Unit = {}

    /** The store a creation that names no aggregate looks its request up in: each lookup is a step. */
    private val committed = object : CommittedRequests {
        override suspend fun find(
            ref: AggregateRef,
            requestId: String,
            sourceAppendId: String?,
        ): RequestAnswer {
            steps += "store"
            lookup()
            return CommittedRequests.NONE.find(ref, requestId, sourceAppendId)
        }

        override suspend fun find(
            type: AggregateType,
            tenantId: String,
            requestId: String,
            sourceAppendId: String?,
        ): RequestAnswer {
            steps += "store"
            lookup()
            return CommittedRequests.NONE.find(type, tenantId, requestId, sourceAppendId)
        }

        override suspend fun claim(
            type: AggregateType,
            tenantId: String,
            requestId: String,
            claim: CreationClaim,
        ): CreationClaim {
            steps += "store"
            return CommittedRequests.NONE.claim(type, tenantId, requestId, claim)
        }

        override suspend fun hasCreationClaims(type: AggregateType): Boolean = false

        override fun partitions(type: AggregateType): Int = 1
    }

    private val validator = CommandValidator {
        steps += "validated"
        emptyList()
    }

    /** The shop's intake, of [tenants], asking [authorizer], then [validator]. */
    private fun intake(
        tenants: TenantPolicy = TenantPolicy.CALLERS,
        validator: CommandValidator = this.validator,
    ): CommandIntake {
        val registry = WaitRegistry()
        val coordinator = WaitCoordinator(
            Executor(Kernel(log)),
            registry,
            SubscriptionDirectory.NONE,
            SignalSender { _, signal, _ -> signalled += signal },
            Origin(SHOP_SERVICE, "node-1"),
            WaitOptions(),
        )
        return CommandIntake(
            SHOP,
            listOf(cart, parcelModel, boxModel),
            coordinator,
            sourceTopics,
            admissionOf(
                creations = CreationIds(IdGenerators.DEFAULT, committed),
                validators = listOf(validator),
                tenants = tenants,
                authorizer = authorizer,
            ),
        )
    }

    private val alice = Caller.of("acme", Scope("alice"), "alice")

    /**
     * [body], of the command type [type], to [ref], sent by [caller] for the [acting] tenant, naming [target], as a
     * relaying node of this release writes it, marked as a caller's request unless [marked] is false.
     */
    @Suppress("LongParameterList")
    private fun wire(
        type: String,
        body: Any,
        ref: AggregateRef,
        caller: Caller?,
        acting: String? = "acme",
        target: TargetScope? = null,
        marked: Boolean = true,
    ): CommandWire {
        val scope = caller?.let { target?.scopeFor(it.scope) ?: it.scope } ?: Scope.NONE
        val command = Command(
            "c-${ref.id}-${type.substringAfterLast('.')}",
            "r-${ref.id}",
            ref,
            body,
            scope = scope,
            operator = caller?.toOperator(actedElsewhere = target != null),
            caller = caller,
        )
        return ClusterCodec.wire(
            type,
            command,
            actingTenant = acting,
            target = target,
            relayed = marked,
        )
    }

    private fun pack(caller: Caller?, marked: Boolean = true, id: String = AggregateRef.UNASSIGNED) =
        wire("shop.parcel.Pack", Pack("fragile"), parcel.ref("acme", id), caller, marked = marked).also {
            // Building the record built a body: only what the intake does counts.
            steps.clear()
        }

    private fun addItems(caller: Caller, tenant: String = "acme", target: TargetScope? = null, acting: String? = "acme") =
        wire("shop.cart.AddItems", AddItems(listOf("apple")), CART.ref(tenant, "alice"), caller, acting, target)

    private fun refusals() = signalled.mapNotNull { it.result.error }

    /**
     * What this node's authorizer refuses at its port it refuses here, with the denial's own code and words, as the
     * port answers it; nothing is appended, and the request id is not taken: the same request, once allowed, commits.
     */
    @Test
    fun `a relayed caller's request this node's authorizer refuses is refused with its code and words`(): Unit =
        runBlocking {
            val intake = intake()
            val request = addItems(alice)
            intake.execute(request, waiting)
            refusals().single().let { it.code to it.message }.assert()
                .isEqualTo(DENIAL.code to DENIAL.message)
            log.read(CART.ref("acme", "alice")).toList().assert().isEmpty()
            allows = true
            intake.execute(request, null)
            log.read(CART.ref("acme", "alice")).toList().single().requestId.assert().isEqualTo(request.requestId)
        }

    /** A live wait of the relaying node's, for the command's COMMITTED. */
    private val waiting = WaitContext(
        "w-1",
        Origin("desk-service", "desk-1"),
        listOf(Hop.committed(SHOP)),
        System.currentTimeMillis() + 60_000,
    )

    /** A denial with a live wait is signalled to it, REJECTED at the command's ACCEPTED hop, as the port answers it. */
    @Test
    fun `a denial is signalled to a live wait, REJECTED at the command's ACCEPTED hop`(): Unit = runBlocking {
        intake().execute(addItems(alice), waiting)
        val result = signalled.single().result
        result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        result.hop.assert().isEqualTo(Hop.accepted(SHOP))
        result.error!!.let { it.code to it.message }.assert().isEqualTo(DENIAL.code to DENIAL.message)
    }

    /** That [intake] does not settle a relayed request of alice's: what `execute` fails with, nothing being answered. */
    private suspend fun unsettled(intake: CommandIntake): Throwable {
        val thrown = assertThrows<Throwable> { intake.execute(addItems(alice), waiting) }
        signalled.assert().describedAs(thrown.toString()).isEmpty()
        refusals().assert().describedAs(thrown.toString()).isEmpty()
        log.read(CART.ref("acme", "alice")).toList().assert().describedAs(thrown.toString()).isEmpty()
        return thrown
    }

    /**
     * An authorizer that gives no answer refuses nothing, so the entry is not settled: `execute` fails, for its
     * subscription to retry, pause or park by the failure's class, with nothing signalled, sent or appended. A store's
     * outage pauses the partition, a busy one pushes back, and anything else is retried and then parked; the message
     * names the failure's class alone. The same request commits once the authorizer answers.
     */
    @Test
    fun `an authorizer that gives no answer leaves the request unsettled, classified by what it failed with`(): Unit =
        runBlocking {
            val intake = intake()
            mapOf(
                StorageUnavailableException("secret-host is unavailable.") to FailureClass.SYSTEMIC,
                IllegalStateException("A check failed.", StorageUnavailableException("secret-host is down.")) to
                    FailureClass.SYSTEMIC,
                StorageBusyException("secret-host is busy.") to FailureClass.BACKPRESSURE,
                IllegalStateException("The policy service at secret-host:8443 is down.") to FailureClass.RECOVERABLE,
                NotImplementedError("The policy check at secret-host.") to FailureClass.RECOVERABLE,
                CancellationException("The policy check at secret-host timed out.") to FailureClass.RECOVERABLE,
                FrameworkErrors.problemOf(FrameworkCodes.AUTH_FORBIDDEN, "secret-host refuses this service.") to
                    FailureClass.RECOVERABLE,
            ).forEach { (failed, kind) ->
                failure = failed
                val thrown = unsettled(intake)
                RuntimeFailures.DEFAULT.classify(thrown, null).assert().describedAs(failed.toString()).isEqualTo(kind)
                thrown.message.assert().contains(failed.javaClass.name).doesNotContain("secret-host")
            }
            failure = null
            allows = true
            intake.execute(addItems(alice), waiting)
            log.read(CART.ref("acme", "alice")).toList().assert().hasSize(1)
        }

    /** A node's fatal error leaves `execute` as it is, as the subscription stops the lane for it. */
    @Test
    fun `a fatal error of the authorizer leaves execute as it is`(): Unit = runBlocking {
        val fatal = InternalError("The node is broken.")
        failure = fatal
        unsettled(intake()).assert().isSameAs(fatal)
    }

    /**
     * No step of the admission that gives no answer settles the command, whichever it is: the tenant policy, the
     * validators and the store of the creations as the authorizer.
     */
    @Test
    fun `no admission step that fails settles the command`(): Unit = runBlocking {
        allows = true
        val failed = IllegalStateException("No answer.")
        unsettled(intake(tenants = TenantPolicy { throw failed })).assert().isSameAs(failed)
        unsettled(intake(validator = { throw failed })).assert().isSameAs(failed)
        lookup = { throw failed }
        assertThrows<IllegalStateException> { intake().execute(pack(alice), waiting) }.assert().isSameAs(failed)
        signalled.assert().isEmpty()
        refusals().assert().isEmpty()
    }

    /** A record whose id is blank never runs, whatever the authorizer would say: it is settled, not kept (#8089). */
    @Test
    fun `a record with a blank id is settled though its authorizer gives no answer`(): Unit = runBlocking {
        failure = IllegalStateException("No answer.")
        intake().execute(addItems(alice).copyWith(id = " "), waiting).assert().isEqualTo(HandledEntry.UNRECORDED)
        signalled.assert().isEmpty()
        refusals().assert().isEmpty()
    }

    /**
     * The lane's own cancellation, while the authorizer is asked, propagates: nothing is signalled, sent or appended.
     * A cancellation of the authorizer's own, the lane still active, is no answer (above).
     */
    @Test
    fun `the lane's cancellation propagates while the authorizer is asked`(): Unit =
        runBlocking {
            val intake = intake()
            gate = CompletableDeferred()
            val lane = launch(Dispatchers.Default) { intake.execute(addItems(alice), waiting) }
            while (asked.isEmpty()) {
                yield()
            }
            lane.cancelAndJoin()
            lane.isCancelled.assert().isTrue()
            signalled.assert().isEmpty()
            refusals().assert().isEmpty()
            log.read(CART.ref("acme", "alice")).toList().assert().isEmpty()
        }

    /**
     * The authorizer is told that the caller is vouched for, and asked about the caller as the relaying node
     * authenticated it, in the tenant and scope this node's caller admission decided: the caller's own, a target this
     * node reserves (alice's scope moved to `(shared)`, her caller unmoved), and the tenant this node fixes for the
     * type, which the relaying node did not know. A creation that names no aggregate is asked about as one, unaddressed.
     */
    @Test
    fun `the authorizer is told the caller is vouched for, in the tenant and scope this node's admission decided`(): Unit =
        runBlocking {
            allows = true
            val shared = TargetScope.of(scope = Scope("(shared)"))
            intake(TenantPolicy.CALLERS.withReserved(listOf(shared))).run {
                execute(addItems(alice), null)
                execute(addItems(alice, target = shared), null)
            }
            intake(TenantPolicy.fixed(mapOf(CART to "fixed"))).execute(addItems(alice), null)
            intake().execute(pack(alice), null)
            val addItems = cart.commandType(AddItems::class.java)
            val pack = parcelModel.commandType(Pack::class.java)
            val unaddressed = parcel.ref("acme", AggregateRef.UNASSIGNED)
            asked.assert().containsExactly(
                alice to CommandAction.of(addItems, CART.ref("acme", "alice"), Scope("alice"), Creation.ALLOWED, true),
                alice to CommandAction.of(addItems, CART.ref("acme", "alice"), Scope("(shared)"), Creation.ALLOWED, true),
                alice to CommandAction.of(addItems, CART.ref("fixed", "alice"), Scope("alice"), Creation.ALLOWED, true),
                alice to CommandAction.of(pack, unaddressed, Scope("alice"), Creation.ALLOWED, true),
            )
        }

    /**
     * The order the intake holds: this node's caller admission, then the authorizer, then the body is read (its class
     * built), the validators run and the store is read for a creation that names no aggregate. A request the caller
     * admission refuses is not asked about; one the authorizer refuses builds no body, meets no validator and reads no
     * store, and a body that does not read is answered the authorizer's denial, not as malformed.
     */
    @Test
    fun `the authorizer is asked after the caller admission and before the body, the validators and any store read`(): Unit =
        runBlocking {
            val intake = intake()
            // Admitted and allowed: every step, in this order.
            allows = true
            intake.execute(pack(alice), null)
            // A creation's store may be read twice, its request looked up and then claimed: once is the step.
            steps.distinct().assert().containsExactly("authorized", "body", "validated", "store")
            // Refused by the caller admission (a target this node does not reserve): the authorizer is not asked.
            steps.clear()
            intake.execute(addItems(alice, target = TargetScope.of(scope = Scope("(team)"))), waiting)
            steps.assert().isEmpty()
            refusals().last().code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            // Denied: no body, no validator, no store.
            allows = false
            intake.execute(pack(alice, id = AggregateRef.UNASSIGNED), waiting)
            steps.assert().containsExactly("authorized")
            // Denied, its body unreadable: the denial, not the body's error.
            val unreadable = addItems(alice).copyWith(body = JsonNodeFactory.instance.objectNode())
            intake.execute(unreadable, waiting)
            refusals().last().code.assert().isEqualTo(DENIAL.code)
            asked.assert().hasSize(3)
        }

    /**
     * A record no relaying node marked is not asked about, whoever wrote it and whatever caller it carries: a
     * producer's, an older relaying node's, the service's own topic-routed command. Neither is a marked record that
     * carries no caller, which is no caller's request: its writer could as well have left it unmarked.
     */
    @Test
    fun `a record without the mark, or without a caller, is not asked about and runs`(): Unit = runBlocking {
        val intake = intake()
        intake.execute(pack(alice, marked = false, id = "p-1"), null)
        intake.execute(pack(null, marked = false, id = "p-2"), null)
        intake.execute(pack(null, marked = true, id = "p-3"), null)
        asked.assert().isEmpty()
        listOf("p-1", "p-2", "p-3").forEach { id -> log.read(parcel.ref("acme", id)).toList().assert().hasSize(1) }
        refusals().assert().isEmpty()
    }

    /**
     * What the authorizer sees of a relayed caller is what the record carries, as the relaying node resolved it: its
     * attributes, roles included, travel on the topic (the access policies compare them), so unlike a call's caller in
     * service mode, which carries none (#7692), a relayed one is told vouched for with the roles that service states.
     */
    @Test
    fun `the authorizer sees the relayed caller's roles as the relaying node resolved them`(): Unit = runBlocking {
        allows = true
        val clerk = Caller.of("acme", Scope("clerk"), "clerk", roles = listOf("clerk"))
        intake().execute(wire("shop.parcel.Pack", Pack("x"), parcel.ref("acme", "p-1"), clerk), null)
        asked.single().let { (caller, action) -> caller.roles to action.vouched }.assert()
            .isEqualTo(listOf("clerk") to true)
    }

    /**
     * A mounted command is none of the intake's command types: no decide function takes it, so a record naming it is
     * answered as a command type the context does not have, before the authorizer is asked. Every type the intake
     * resolves has a decide function, so the authorizer is told the creation of one.
     */
    @Test
    fun `a mounted command is unhandled before the authorizer is asked`(): Unit = runBlocking {
        intake().execute(wire("shop.parcel.Ship", Ship("post"), parcel.ref("acme", "p-1"), alice), waiting)
        refusals().single().let { it.code to it.message }.assert()
            .isEqualTo(FrameworkCodes.COMMAND_UNHANDLED to "shop.parcel has no command type shop.parcel.Ship.")
        asked.assert().isEmpty()
    }

    /**
     * D503 ⑬: a relayed caller's request for an internal command is answered as a command type the context does not
     * have, before the authorizer is asked, so that the authorizer's answer cannot say the command exists.
     */
    @Test
    fun `an internal command is unhandled before the authorizer is asked`(): Unit = runBlocking {
        intake().execute(
            wire("shop.box.Seal", Seal("audit"), box.ref("acme", "b-1"), alice),
            waiting,
        )
        refusals().single().let { it.code to it.message }.assert()
            .isEqualTo(FrameworkCodes.COMMAND_UNHANDLED to "shop.box has no command type shop.box.Seal.")
        asked.assert().isEmpty()
    }

    private companion object {
        /** What happened at the intake, in order: the authorizer, the body built, the validators, the store. */
        val steps = CopyOnWriteArrayList<String>()

        val DENIAL = Authorization.Denied.of("Only a clerk may do this.", "shop.clerks-only")
    }
}
