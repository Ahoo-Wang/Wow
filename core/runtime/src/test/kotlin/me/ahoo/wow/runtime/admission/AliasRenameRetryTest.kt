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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.RejectedException
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandTypes
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.RetryCheckUnknownException
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.JsonNodeFactory

/**
 * End-to-end #11246 verification across gateways, validator-refused retries, transformed retries, and service-owned
 * admission: after Release 2 commits a command renamed with `@Alias`, Release 1 answers `wow.command.unknown` / throws
 * [RetryCheckUnknownException] rather than rejecting it as reused or invalid, while never disclosing commits to
 * unauthorized callers.
 */
class AliasRenameRetryTest {
    data class PutItem(val sku: String)
    data class StoreItem(val sku: String)
    data class OpenCart(val note: String)
    data class PutInput(val sku: String)
    data class DropInput(val sku: String)
    data class StoreInput(val sku: String)
    data class ItemStored(val sku: String)
    data class Opened(val note: String)
    class Cart
    class Basket

    private fun release1Model(mounted: Boolean = false) = aggregate<Cart>(CONTEXT, "cart") {
        initial { Cart() }
        decide<PutItem>(Creation.ALLOWED) { _, body -> Decision.events(ItemStored(body.sku)) }
        decide<OpenCart>(Creation.ALLOWED) { _, body -> Decision.events(Opened(body.note)) }
        if (mounted) mount<PutInput>()
        evolve<ItemStored> { }
        evolve<Opened> { }
    }

    private fun release2Model(mounted: Boolean = false) = aggregate<Cart>(CONTEXT, "cart") {
        initial { Cart() }
        decide<StoreItem>(Creation.ALLOWED) { _, body -> Decision.events(ItemStored(body.sku)) }
        alias<StoreItem>("PutItem")
        decide<OpenCart>(Creation.ALLOWED) { _, body -> Decision.events(Opened(body.note)) }
        if (mounted) {
            mount<StoreInput>()
            alias<StoreInput>("PutInput")
        }
        evolve<ItemStored> { }
        evolve<Opened> { }
    }

    private val release1 = release1Model(mounted = true)
    private val release2 = release2Model(mounted = true)

    private val basket = aggregate<Basket>(CONTEXT, "basket") {
        initial { Basket() }
        decide<OpenCart>(Creation.ALLOWED) { _, body -> Decision.events(Opened(body.note)) }
        evolve<Opened> { }
    }

    private val alice = Caller(TENANT, Scope("alice"))
    private val bob = Caller(TENANT, Scope("bob"))

    private fun gateway(
        log: EventLog,
        models: List<AggregateModel<*>>,
        validators: List<CommandValidator> = emptyList(),
        transformers: List<CommandTransformer> = emptyList(),
        authorizer: CommandAuthorizer? = null,
        policies: WritePolicies = WritePolicies.NONE,
    ): CommandGateway {
        val reads = AdmissionReads(log)
        val coordinator = WaitCoordinator(
            Executor(Kernel(log, policies = policies, commandTypes = CommandTypes.of(models))),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            SignalSender.NONE,
            Origin("shop-service", "node-1"),
            WaitOptions(),
        )
        return CommandGateway(
            ModelRegistry(models),
            mapOf(CONTEXT to coordinator),
            validators = validators,
            transformers = transformers,
            authorizer = authorizer,
            committed = CommittedRequests.of(reads),
            policies = policies,
        )
    }

    private fun req(
        command: String,
        body: String = """{"sku":"apple"}""",
        aggregateId: String? = "cart-1",
        requestId: String = "r-1",
        caller: Caller = alice,
    ) = ServerCommandRequest(
        context = CONTEXT,
        aggregate = "cart",
        command = command,
        body = CommandBody.of(body),
        caller = caller,
        aggregateId = aggregateId,
        requestId = requestId,
    )

    @Test
    fun `two gateways over one log release 2 commits StoreItem and release 1 answers unknown on normal and invalid retry`():
        Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 4)
        val plain1 = release1Model()
        val plain2 = release2Model()
        val node2 = gateway(log, listOf(plain2))
        val first = node2.execute(req("StoreItem"))
        first.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

        // Release 1 normal retry -> FAILED wow.command.unknown (HTTP 503, same-request), never 409 request-id-reused.
        val node1 = gateway(log, listOf(plain1))
        val normalRetry = node1.execute(req("PutItem"))
        normalRetry.status.assert().isEqualTo(CommandResult.Status.FAILED)
        normalRetry.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)

        // Release 2 receives the same retry -> SUCCEEDED duplicate.
        val r2Retry = node2.execute(req("StoreItem"))
        r2Retry.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        r2Retry.duplicate.assert().isTrue()

        // Release 1 validator-refused retry -> FAILED wow.command.unknown for alice; COMMAND_INVALID for bob / policy denied.
        val rejectAll = CommandValidator { listOf(Violation("sku", "invalid", "invalid")) }
        val validatingNode1 = gateway(log, listOf(plain1), validators = listOf(rejectAll))
        val invalidRetry = validatingNode1.execute(req("PutItem"))
        invalidRetry.status.assert().isEqualTo(CommandResult.Status.FAILED)
        invalidRetry.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)

        val bobRefused = validatingNode1.execute(req("PutItem", requestId = "r-1", caller = bob))
        val bobUnused = validatingNode1.execute(req("PutItem", requestId = "r-unused", caller = bob))
        bobRefused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        bobRefused.error.assert().isEqualTo(bobUnused.error)

        val dept = AccessAttribute.single<Cart, String>("dept", String::class.java)
        val governedRelease1 = aggregate<Cart>(CONTEXT, "cart") {
            initial { Cart() }
            decide<PutItem>(Creation.ALLOWED) { _, body -> Decision.events(ItemStored(body.sku)) }
            evolve<ItemStored> { }
            access(dept) { "sales" }
        }
        val denyPolicy = accessPolicy(Cart::class.java) {
            read { dept eq "finance" }
            write { dept eq "finance" }
        }
        val policyNode1 = gateway(
            log,
            listOf(governedRelease1),
            validators = listOf(rejectAll),
            policies = WritePolicies.of(listOf(denyPolicy), listOf(governedRelease1)),
        )
        val policyRefused = policyNode1.execute(req("PutItem", requestId = "r-1", caller = alice))
        val policyUnused = policyNode1.execute(req("PutItem", requestId = "r-unused", caller = alice))
        policyRefused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        policyRefused.error.assert().isEqualTo(policyUnused.error)
    }

    @Test
    fun `transformed retry with a renamed input answers unknown without committing on new target, and keeps unauthorized callers withheld`():
        Unit = runBlocking {
        for (perPartition in listOf(false, true)) {
            val log = if (perPartition) {
                PartitionKeyedLog(partitions = 4)
            } else {
                InMemoryEventLog(partitions = 4)
            }
            // Release 2 transforms StoreInput (@Alias PutInput) -> StoreItem on cart-1.
            val r2Transformer = object : CommandTransformer {
                override val input = release2.findMountedCommandType("$CONTEXT.cart.StoreInput")!!
                override suspend fun transform(input: CommandInput): CommandTarget =
                    CommandTarget(release2.commandType(StoreItem::class.java), StoreItem("apple"), "cart-1")
            }
            val node2 = gateway(log, listOf(release2), transformers = listOf(r2Transformer))
            val committed = node2.execute(req("StoreInput", aggregateId = "named-1", requestId = "r-tx"))
            committed.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

            // Release 1 transforms PutInput -> OpenCart on cart-2 (a different target aggregate!).
            val r1Transformer = object : CommandTransformer {
                override val input = release1.findMountedCommandType("$CONTEXT.cart.PutInput")!!
                override suspend fun transform(input: CommandInput): CommandTarget =
                    CommandTarget(release1.commandType(OpenCart::class.java), OpenCart("new"), "cart-2")
            }
            val node1 = gateway(log, listOf(release1), transformers = listOf(r1Transformer))
            val retry = node1.execute(req("PutInput", aggregateId = "named-1", requestId = "r-tx"))
            retry.status.assert().describedAs("perPartition=$perPartition").isEqualTo(CommandResult.Status.FAILED)
            retry.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            // Nothing committed on cart-2!
            log.read(release1.type.ref(TENANT, "cart-2")).toList().assert().isEmpty()

            // Unauthorized caller (Bob) is withheld (not told Unknown) and commits nothing on cart-2.
            val bobRetry = node1.execute(req("PutInput", aggregateId = "named-1", requestId = "r-tx", caller = bob))
            bobRetry.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            bobRetry.error!!.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
            log.read(release1.type.ref(TENANT, "cart-2")).toList().assert().isEmpty()
        }
    }

    @Test
    fun `transformed ofRejected prefers a SAME match in a later model over an UNDECIDED match in an earlier model`():
        Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 4)
        // Commit 1 on cart (earlier model, input name unknown to release1: StoreInput).
        val r2Transformer = object : CommandTransformer {
            override val input = release2.findMountedCommandType("$CONTEXT.cart.StoreInput")!!
            override suspend fun transform(input: CommandInput): CommandTarget =
                CommandTarget(release2.commandType(StoreItem::class.java), StoreItem("apple"), "cart-1")
        }
        gateway(log, listOf(release2), transformers = listOf(r2Transformer))
            .execute(req("StoreInput", aggregateId = "named-1", requestId = "r-multi"))
            .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

        // Commit 2 on basket (later model, input name known SAME: PutInput).
        val toBasket = object : CommandTransformer {
            override val input = release1.findMountedCommandType("$CONTEXT.cart.PutInput")!!
            override suspend fun transform(input: CommandInput): CommandTarget =
                CommandTarget(basket.commandType(OpenCart::class.java), OpenCart("ok"), "basket-1")
        }
        val basketCommit = gateway(log, listOf(release1, basket), transformers = listOf(toBasket))
            .execute(req("PutInput", aggregateId = "named-1", requestId = "r-multi"))
        basketCommit.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

        // Now transformer rejects: cart has UNDECIDED, basket has SAME -> SAME wins!
        val rejecting = object : CommandTransformer {
            override val input = release1.findMountedCommandType("$CONTEXT.cart.PutInput")!!
            override suspend fun transform(input: CommandInput): CommandTarget =
                throw RejectedException(Rejection.of("none", "No target left."))
        }
        val answered = gateway(log, listOf(release1, basket), transformers = listOf(rejecting))
            .execute(req("PutInput", aggregateId = "named-1", requestId = "r-multi"))
        answered.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        answered.duplicate.assert().isTrue()
        answered.ref.assert().isEqualTo(basketCommit.ref)

        // When authorizer denies the committed command on cart (only model), caller stays rejected (no Unknown leak).
        val denyOpen = CommandAuthorizer { _, action ->
            if (action.type.name.endsWith(".OpenCart")) {
                Authorization.Denied.of("Denied.", "shop.denied")
            } else {
                Authorization.Allowed
            }
        }
        val r2Open = object : CommandTransformer {
            override val input = release2.findMountedCommandType("$CONTEXT.cart.StoreInput")!!
            override suspend fun transform(input: CommandInput): CommandTarget =
                CommandTarget(release2.commandType(OpenCart::class.java), OpenCart("ok"), "cart-3")
        }
        gateway(log, listOf(release2), transformers = listOf(r2Open))
            .execute(req("StoreInput", aggregateId = "named-2", requestId = "r-auth"))
            .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        val authGateway = gateway(log, listOf(release1), transformers = listOf(rejecting), authorizer = denyOpen)
        val denied = authGateway.execute(req("PutInput", aggregateId = "named-2", requestId = "r-auth"))
        denied.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        denied.error!!.code.assert().isEqualTo("$CONTEXT.cart.none")
    }

    @Test
    fun `service-owned admission throws RetryCheckUnknownException on validator or form refusal after release 2 rename`():
        Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 1)
        val ref = release2.type.ref(TENANT, "cart-1")
        Kernel(log).execute(
            release2,
            Command("c-1", "r-svc", ref, StoreItem("apple"), causation = Causation("root", "root")),
        )
        val reads = AdmissionReads(log)
        val coordinator = WaitCoordinator(
            Executor(Kernel(log)),
            WaitRegistry(),
            SubscriptionDirectory.NONE,
            SignalSender.NONE,
            Origin("shop-service", "node-1"),
            WaitOptions(),
        )
        val rejectAll = CommandValidator { listOf(Violation("sku", "invalid", "invalid")) }
        val admission = admissionOf(
            CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(reads)),
            validators = listOf(rejectAll),
        )
        val admitted = admission.admit(
            release1,
            Command("c-2", "r-svc", ref, PutItem("apple"), causation = Causation("root", "root")),
            acting = TENANT,
            coordinator = coordinator,
        ) as AdmittedCommand.Run
        val settled = coordinator.forward(release1, admitted.command, null)
        // Neither @OnRejected nor timer refusal runs: undecidable command name yields Unknown in the lane.
        settled.failed.assert().isTrue()
        settled.rejection.assert().isNull()
        settled.committed.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)

        // Form-refusal (unread wire) path on ServiceCommandAdmission also settles as Unknown in the lane.
        val wire = CommandWire(
            id = "c-3",
            requestId = "r-svc",
            ref = ref,
            type = "$CONTEXT.cart.PutItem",
            body = JsonNodeFactory.instance.objectNode(),
            causation = Causation("root", "root"),
        )
        val unread = admission.proveUnread(
            release1,
            release1.commandType(PutItem::class.java),
            wire,
            me.ahoo.wow.api.result.ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, "malformed"),
        ) as AdmittedCommand.Run
        val unreadSettled = coordinator.forward(release1, unread.command, null)
        unreadSettled.failed.assert().isTrue()
        unreadSettled.rejection.assert().isNull()
        unreadSettled.committed.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
    }

    @Test
    fun `cross-aggregate transformer reuse between two known mounted inputs stays request-id-reused and invalid`():
        Unit = runBlocking {
        val cartWithTwoInputs = aggregate<Cart>(CONTEXT, "cart") {
            initial { Cart() }
            decide<PutItem>(Creation.ALLOWED) { _, body -> Decision.events(ItemStored(body.sku)) }
            mount<PutInput>()
            mount<DropInput>()
            evolve<ItemStored> { }
        }
        val putToBasket = object : CommandTransformer {
            override val input = cartWithTwoInputs.findMountedCommandType("$CONTEXT.cart.PutInput")!!
            override suspend fun transform(input: CommandInput): CommandTarget =
                CommandTarget(basket.commandType(OpenCart::class.java), OpenCart("from-put"), "basket-1")
        }
        val dropToBasket = object : CommandTransformer {
            override val input = cartWithTwoInputs.findMountedCommandType("$CONTEXT.cart.DropInput")!!
            override suspend fun transform(input: CommandInput): CommandTarget =
                CommandTarget(basket.commandType(OpenCart::class.java), OpenCart("from-drop"), "basket-2")
        }
        val log = InMemoryEventLog(partitions = 4)
        val gw = gateway(log, listOf(cartWithTwoInputs, basket), transformers = listOf(putToBasket, dropToBasket))
        gw.execute(req("PutInput", aggregateId = "named-1", requestId = "r-cross"))
            .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)

        // Same requestId on another known mounted input -> 409 request-id-reused (NOT 503 unknown).
        val reused = gw.execute(req("DropInput", aggregateId = "named-1", requestId = "r-cross"))
        reused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        reused.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_ID_REUSED)

        // Validator-refused retry on another known mounted input -> stays COMMAND_INVALID (NOT 503 unknown).
        val rejectAll = CommandValidator { listOf(Violation("note", "invalid", "invalid")) }
        val validating = gateway(
            log,
            listOf(cartWithTwoInputs, basket),
            validators = listOf(rejectAll),
            transformers = listOf(putToBasket, dropToBasket),
        )
        val refused = validating.execute(req("DropInput", aggregateId = "named-1", requestId = "r-cross"))
        refused.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        refused.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
    }

    private companion object {
        const val CONTEXT = "shop"
        const val TENANT = "t"
    }
}
