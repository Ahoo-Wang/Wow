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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #11059 for a service's own call (`context.call`) sent again after its answer was lost, which the called service no
 * longer reads: it is answered by its commit, once the call is a service's and is authorized. A caller's request, its
 * own or one a service vouches for, has nothing looked up.
 */
class CallRetriesTest : CommandGatewayFixtures() {
    data class Stocked(val sku: String)
    data class Stock(val shelf: String, val sku: String)

    private val reads = AdmissionReads(log)
    private val asked = CopyOnWriteArrayList<CommandAction>()

    @Volatile
    private var denied: String? = null
    private val authorizer = CommandAuthorizer { _, action ->
        asked += action
        if (action.ref.id == denied) DENIAL else Authorization.Allowed
    }

    /** The cart with a command whose body names its aggregate, or, once [dropped], with neither. */
    private fun shelf(dropped: Boolean = false): AggregateModel<Cart> = aggregate(CONTEXT, "cart") {
        initial { Cart() }
        if (dropped) {
            decide<OpenCart>(Creation.REQUIRED) { _, body -> Decision.events(CartOpened(body.note)) }
        } else {
            decide<Stock>(Creation.ALLOWED) { _, body ->
                decided += command.id
                Decision.events(Stocked(body.sku))
            }
            aggregateId<Stock> { it.shelf }
        }
        evolve<Stocked> { }
        evolve<CartOpened> { }
    }

    private fun gateway(model: AggregateModel<*>, authorizer: CommandAuthorizer? = null) = CommandGateway(
        ModelRegistry(listOf(model)),
        mapOf(CONTEXT to coordinator(executor = me.ahoo.wow.runtime.Executor(Kernel(reads)))),
        authorizer = authorizer,
        committed = CommittedRequests.of(reads),
        policies = WritePolicies.NONE,
    )

    private fun CommandResult.assertProvenRefusal(code: String) {
        status.assert().describedAs(toString()).isEqualTo(CommandResult.Status.REJECTED)
        hop.stage.assert().isEqualTo(Stage.COMMITTED)
        error!!.code.assert().isEqualTo(code)
    }

    private val service = Caller(subject = "service:basket", service = true)

    private fun call(
        id: String = "call-1",
        request: CallRequest? = null,
        scope: Scope = Scope("alice"),
        source: String? = null,
    ) = CallContext(
        commandId = id,
        tenantId = TENANT,
        scope = scope,
        causation = Causation("root-1", "basket/t/alice@2").takeIf { request == null },
        operator = Operator("alice", TENANT),
        actingTenant = TENANT,
        request = request,
        sourceAppendId = source,
    )

    private fun called(
        command: String = "AddItem",
        body: String = """{"sku":"apple"}""",
        aggregateId: String? = "cart-1",
        requestId: String = "r-1",
        call: CallContext = call(),
        caller: Caller = service,
        target: TargetScope? = null,
    ) = request(command, body, caller, aggregateId, target, requestId).copyWith(call = call)

    private fun CommandResult.assertCommitted(first: CommandResult) {
        status.assert().describedAs(toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
        duplicate.assert().isTrue()
        ref.assert().isEqualTo(first.ref)
        version.assert().isEqualTo(first.version)
    }

    @Test
    fun `a committed call whose body is not read by now is answered by its commit`(): Unit = runBlocking {
        val gateway = gateway(model, authorizer)
        listOf("cart-1", null).forEach { cart ->
            val first = gateway.execute(called(aggregateId = cart, requestId = "r-$cart"))
            asked.clear()
            gateway.execute(called(body = "[]", aggregateId = cart, requestId = "r-$cart")).assertCommitted(first)
            gateway.execute(called(body = """{"sku":"apple","v":2}""", aggregateId = cart, requestId = "r-$cart"))
                .assertCommitted(first)
            // What step 3 asked is not asked again: its id is the one the request names, or none.
            asked.map { it.ref.id }.assert().containsExactly(
                cart ?: CommandGateway.UNADDRESSED,
                cart ?: CommandGateway.UNADDRESSED,
            )
        }
        decided.assert().hasSize(2)
    }

    @Test
    fun `a committed call whose body names its aggregate is authorized on the one that committed`(): Unit =
        runBlocking {
            val gateway = gateway(shelf(), authorizer)
            val first = gateway.execute(called("Stock", """{"shelf":"s-1","sku":"apple"}""", null))
            first.ref.id.assert().isEqualTo("s-1")
            asked.clear()
            val unread = called("Stock", """{"shelf":"s-1"}""", null)
            gateway.execute(unread).assertCommitted(first)
            asked.single().ref.assert().isEqualTo(first.ref)

            denied = "s-1"
            val refused = gateway.execute(unread)
            val unused = gateway.execute(called("Stock", """{"shelf":"s-1"}""", null, "r-unused"))
            refused.assertRefused(FrameworkCodes.COMMAND_MALFORMED)
            refused.error.assert().isEqualTo(unused.error)
            refused.ref.assert().isEqualTo(unused.ref)
        }

    @Test
    fun `an unassigned non-creating call is authorized on the committed aggregate before answering`(): Unit =
        runBlocking {
            // Release 1: AddItem creates without an id (version 1).
            val first = gateway(model).execute(called(aggregateId = null, requestId = "r-created"))
            first.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            // Release 2: AddItem no longer creates (Creation.NONE), so aggregateId = null fails identityConflict.
            val nonCreating = aggregate<Cart>(CONTEXT, "cart") {
                initial { Cart() }
                decide<AddItem>(Creation.NONE) { _, body -> Decision.events(ItemAdded(body.sku, body.quantity)) }
                evolve<ItemAdded> { }
            }
            val gateway = gateway(nonCreating, authorizer)

            // Denied on the created aggregate (allowed on UNADDRESSED): must not disclose its commit!
            denied = first.ref.id
            val refused = gateway.execute(called(aggregateId = null, requestId = "r-created"))
            val unused = gateway.execute(called(aggregateId = null, requestId = "r-created-unused"))
            refused.assertRefused(FrameworkCodes.COMMAND_MALFORMED)
            refused.error.assert().isEqualTo(unused.error)
            refused.ref.assert().isEqualTo(unused.ref)

            // Allowed on the created aggregate: authorized on first.ref (not UNADDRESSED) and answered as duplicate.
            denied = null
            asked.clear()
            gateway.execute(called(aggregateId = null, requestId = "r-created")).assertCommitted(first)
            asked.single().ref.assert().isEqualTo(first.ref)
        }

    @Test
    fun `a call to an owner-id aggregate whose owner id is refused by now is answered by its commit`(): Unit =
        runBlocking {
            val owned = aggregate<Cart>(CONTEXT, "cart") {
                id(AggregateIdSource.OWNER)
                initial { Cart() }
                decide<AddItem>(Creation.ALLOWED) { _, body -> Decision.events(ItemAdded(body.sku, body.quantity)) }
                evolve<ItemAdded> { }
            }
            val owner = "o/bad"
            val ref = owned.type.ref(TENANT, owner)
            val call = call(scope = Scope(owner))
            val gateway = gateway(owned, authorizer)
            // Uncommitted: refused as malformed at COMMITTED after proving in lane.
            gateway.execute(called(aggregateId = null, requestId = "r-owned-new", call = call))
                .assertProvenRefusal(FrameworkCodes.COMMAND_MALFORMED)

            // Committed under an earlier release that accepted the owner id.
            Kernel(log).execute(
                owned,
                Command("c-owned", "r-owned", ref, AddItem("apple"), scope = Scope(owner), causation = call.causation),
            )
            // Denied on owner's aggregate: stays refused without disclosure.
            denied = owner
            gateway.execute(called(aggregateId = null, requestId = "r-owned", call = call))
                .assertRefused(FrameworkCodes.COMMAND_MALFORMED)
            // Allowed: authorized on the owner's ref and answered as duplicate.
            denied = null
            asked.clear()
            val retry = gateway.execute(called(aggregateId = null, requestId = "r-owned", call = call))
            retry.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            retry.duplicate.assert().isTrue()
            retry.ref.assert().isEqualTo(ref)
            asked.single().ref.assert().isEqualTo(ref)

            // Ownerless call (Scope.NONE) to an owner-id aggregate: authorizes on the committed aggregate, not UNADDRESSED.
            val aliceRef = owned.type.ref(TENANT, "alice")
            val aliceCommit = gateway(owned).execute(called(aggregateId = null, requestId = "r-alice", call = call()))
            aliceCommit.ref.assert().isEqualTo(aliceRef)
            val ownerless = call(scope = Scope.NONE)
            denied = "alice"
            val refused = gateway.execute(called(aggregateId = null, requestId = "r-alice", call = ownerless))
            val unused = gateway.execute(called(aggregateId = null, requestId = "r-alice-unused", call = ownerless))
            refused.assertRefused(FrameworkCodes.COMMAND_MALFORMED)
            refused.error.assert().isEqualTo(unused.error)
            refused.ref.assert().isEqualTo(unused.ref)

            denied = null
            asked.clear()
            gateway.execute(called(aggregateId = null, requestId = "r-alice", call = ownerless))
                .assertCommitted(aliceCommit)
            asked.single().ref.assert().isEqualTo(aliceRef)
        }

    @Test
    fun `a call the authorizer denies stays refused, and has nothing looked up`(): Unit = runBlocking {
        val gateway = gateway(model, authorizer)
        gateway.execute(called())
        reads.inPartition.clear()
        reads.acrossType.clear()
        denied = "cart-1"
        gateway.execute(called(body = "[]")).assertRefused("shop.closed")
        // Refused before the authorizer is asked: it is, before the log is.
        gateway.execute(called().copyWith(expectedVersion = -1)).assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        reads.lookups.assert().isEmpty()
    }

    @Test
    fun `a call refused for its ids or facts before it is authorized is answered by its commit`(): Unit = runBlocking {
        val gateway = gateway(model, authorizer)
        val first = gateway.execute(called())
        gateway.execute(called().copyWith(expectedVersion = -1)).assertCommitted(first)
        // Its id is too long by now: the first attempt committed under it; uncommitted is proven at COMMITTED.
        val long = "r".repeat(300)
        gateway.execute(called(requestId = long)).assertProvenRefusal(FrameworkCodes.COMMAND_MALFORMED)
        reads.lookups.assert().contains(long)
    }

    @Test
    fun `a committed call of a type the context dropped is answered, or unknown where it needs authorizing`(): Unit =
        runBlocking {
            val stock = called("Stock", """{"shelf":"s-1","sku":"apple"}""", null)
            val first = gateway(shelf()).execute(stock)
            gateway(shelf(dropped = true)).execute(stock).assertCommitted(first)

            // With an authorizer, a dropped type stays REJECTED at ACCEPTED with zero lookups (saga treats as unknown).
            reads.inPartition.clear()
            reads.acrossType.clear()
            val unknown = gateway(shelf(dropped = true), authorizer).execute(stock)
            val unused = gateway(shelf(dropped = true), authorizer).execute(called("Stock", "{}", null, "r-unused"))
            unknown.assertRefused(FrameworkCodes.COMMAND_UNHANDLED)
            unknown.error.assert().isEqualTo(unused.error)
            reads.lookups.assert().isEmpty()
        }

    @Test
    fun `a call with an unknown command name on either side answers unknown, after authorizing a known recorded type`():
        Unit = runBlocking {
        // Release 2 commits Stock; Release 1 knows only AddItem and retries AddItem with unreadable body.
        val first = gateway(shelf()).execute(called("Stock", """{"shelf":"s-1","sku":"apple"}""", null))
        val oldGateway = gateway(model, authorizer)
        // Denied on the aggregate: keeps the refusal word for word (no disclosure).
        denied = "s-1"
        val deniedUnknown = oldGateway.execute(called("AddItem", "[]", "s-1"))
        val unusedUnknown = oldGateway.execute(called("AddItem", "[]", "s-1", "r-unused"))
        deniedUnknown.assertRefused(DENIAL.code)
        deniedUnknown.error.assert().isEqualTo(unusedUnknown.error)

        // Allowed on the aggregate: recorded Stock is unknown on Release 1 -> FAILED wow.command.unknown.
        denied = null
        val recordedUnknown = oldGateway.execute(called("AddItem", "[]", "s-1"))
        recordedUnknown.status.assert().isEqualTo(CommandResult.Status.FAILED)
        recordedUnknown.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)

        // Mirror: Release 1 committed AddItem; Release 2 sends unknown future name FutureItem to Release 1.
        val r1Commit = gateway(model).execute(called("AddItem", """{"sku":"apple"}""", "cart-1", "r-mirror"))
        r1Commit.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        // With an authorizer, unknown FutureItem stays REJECTED at ACCEPTED with zero lookups (saga treats as unknown).
        var denyCommand: String? = "AddItem"
        val commandAuth = CommandAuthorizer { _, action ->
            asked += action
            if (action.type.name.endsWith(".$denyCommand") || action.ref.id == denied) DENIAL else Authorization.Allowed
        }
        val mirrorGateway = gateway(model, commandAuth)
        reads.inPartition.clear()
        reads.acrossType.clear()
        val mirrorDenied = mirrorGateway.execute(called("FutureItem", "{}", "cart-1", "r-mirror"))
        val mirrorUnused = mirrorGateway.execute(called("FutureItem", "{}", "cart-1", "r-mirror-unused"))
        mirrorDenied.assertRefused(FrameworkCodes.COMMAND_UNHANDLED)
        mirrorDenied.error.assert().isEqualTo(mirrorUnused.error)
        reads.lookups.assert().isEmpty()

        // Without an authorizer, unknown FutureItem reaches the lane and yields FAILED wow.command.unknown.
        val mirrorAllowed = gateway(model).execute(called("FutureItem", "{}", "cart-1", "r-mirror"))
        mirrorAllowed.status.assert().isEqualTo(CommandResult.Status.FAILED)
        mirrorAllowed.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
    }

    @Test
    fun `a call whose request is another command's, voided, or cannot be looked up`(): Unit = runBlocking {
        val gateway = gateway(model)
        gateway.execute(called())
        gateway.execute(called("OpenCart", "[]")).assertProvenRefusal(FrameworkCodes.COMMAND_MALFORMED)
        gateway.execute(
            called(body = "[]", aggregateId = "cart-2")
        ).assertProvenRefusal(FrameworkCodes.COMMAND_MALFORMED)
        log.voidRequest(model.type.ref(TENANT, "cart-1"), "r-void", null)
        // A void proves the original refusal at COMMITTED so @OnRejected(codes) keeps matching.
        gateway.execute(called(body = "[]", requestId = "r-void")).assertProvenRefusal(FrameworkCodes.COMMAND_MALFORMED)
        reads.unavailable = true
        val failed = gateway.execute(called(body = "[]"))
        failed.status.assert().isEqualTo(CommandResult.Status.FAILED)
        failed.error!!.code.assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
    }

    @Test
    fun `a transformed call is answered by the commit its input made`(): Unit = runBlocking {
        val adding = object : CommandTransformer {
            override val input = model.commandType(Checkout::class.java)

            override suspend fun transform(input: CommandInput): CommandTarget =
                CommandTarget(model.commandType(AddItem::class.java), AddItem("apple"), "cart-9")
        }
        val gateway = gateway(transformers = listOf(adding), committed = CommittedRequests.of(reads))
        val first = gateway.execute(called("Checkout", "{}", null))
        first.ref.id.assert().isEqualTo("cart-9")
        gateway.execute(called("Checkout", "[]", null)).assertCommitted(first)
    }

    @Test
    fun `a caller's request, or one that is no service's call, has nothing looked up`(): Unit = runBlocking {
        val gateway = gateway(model, authorizer)
        gateway.execute(called())
        reads.inPartition.clear()
        reads.acrossType.clear()
        val vouched = call(request = CallRequest())
        listOf(
            request(body = "[]", requestId = "r-1"),
            request("Gone", requestId = "r-1"),
            called(body = "[]", call = vouched),
            called("Gone", call = vouched),
            called("Gone", caller = alice),
            called("Gone", target = TargetScope(TENANT)),
        ).forEach { gateway.execute(it).status.assert().isEqualTo(CommandResult.Status.REJECTED) }
        // Unfindable ids (NUL and lone surrogate) are proven refused at COMMITTED without touching the store.
        listOf("r-\u0000", "r-\uD800").forEach { badId ->
            gateway.execute(called(body = "[]", requestId = badId))
                .assertProvenRefusal(FrameworkCodes.COMMAND_MALFORMED)
        }
        // Unfindable id on a validator-refused own call is also proven refused via RefusalProofs.admit without store lookup.
        val validating = gateway(
            validators = listOf(RefusingLater(AddItem::class.java, taken = 0)),
            committed = CommittedRequests.of(reads),
        )
        validating.execute(called(requestId = "r-val-\u0000"))
            .assertProvenRefusal(FrameworkCodes.COMMAND_INVALID)
        reads.lookups.assert().isEmpty()

        // Voided unlocatable own call: without authorizer returns request-voided; with authorizer stays ACCEPTED malformed.
        log.voidRequest(model.type.ref(TENANT, "cart-void"), "r-unloc-void", null)
        val unlocatable = called("Checkout", "[]", aggregateId = null, requestId = "r-unloc-void")
        gateway(model).execute(unlocatable).assertRefused(FrameworkCodes.COMMAND_REQUEST_VOIDED)
        gateway(model, authorizer).execute(unlocatable).assertRefused(FrameworkCodes.COMMAND_MALFORMED)
    }

    /** The call of a saga that handles the commit [source], under a request id it derived, its command's id too. */
    private fun sourced(
        requestId: String,
        source: String?,
        command: String = "AddItem",
        body: String = "[]",
        aggregateId: String? = null,
    ) = called(command, body, aggregateId, requestId, call(requestId, source = source))

    private fun SourceCommitConflictException.assertNames(request: String, held: String?) {
        listOf(requestId, sent, stored).assert().describedAs(request).isEqualTo(listOf(request, SENT, held))
    }

    @Test
    fun `an unread call conflicts with a void of another source, which an authorizer keeps from being told`(): Unit =
        runBlocking {
            for ((id, stored) in listOf("wow:void" to STORED, "wow:void-unnamed" to null)) {
                log.voidRequest(model.type.ref(TENANT, "cart-void"), id, stored)
                // A command that creates nothing and names no aggregate: what holds its request is looked up first.
                assertThrows<SourceCommitConflictException> {
                    gateway(model).execute(sourced(id, SENT, "Checkout"))
                }.assertNames(id, stored)
                // Of the same source, or naming none, it is refused for good.
                gateway(model).execute(sourced(id, stored, "Checkout"))
                    .assertRefused(FrameworkCodes.COMMAND_REQUEST_VOIDED)
                // With an authorizer, the answer is an unused request's: the saga calls again, and then parks.
                gateway(model, authorizer).execute(sourced(id, SENT, "Checkout"))
                    .assertRefused(FrameworkCodes.COMMAND_MALFORMED)
            }
        }

    @Test
    fun `an unread call conflicts with a commit or a void of another source, in its lane or before it`(): Unit =
        runBlocking {
            val gateway = gateway(model, authorizer)
            for (cart in listOf("cart-1", null)) {
                val id = "wow:made-$cart"
                val made = gateway.execute(sourced(id, STORED, body = """{"sku":"apple"}""", aggregateId = cart))
                made.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
                gateway.execute(sourced(id, STORED, aggregateId = cart)).assertCommitted(made)
                assertThrows<SourceCommitConflictException> { gateway.execute(sourced(id, SENT, aggregateId = cart)) }
                    .assertNames(id, STORED)
            }
            // A refusal of an id-less creation proven in the lane voids the request under the source its call names.
            gateway.execute(sourced("wow:refused", STORED, aggregateId = null))
                .assertProvenRefusal(FrameworkCodes.COMMAND_MALFORMED)
            assertThrows<SourceCommitConflictException> {
                gateway.execute(sourced("wow:refused", SENT, aggregateId = null))
            }.assertNames("wow:refused", STORED)
        }

    private companion object {
        const val SENT = "019a00d8-cc18-7c5e-9b3a-4f1d2e6a8c07"
        const val STORED = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07"
        val DENIAL = Authorization.Denied.of("Closed.", "shop.closed")
    }
}
