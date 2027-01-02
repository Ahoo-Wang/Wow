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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.RejectedException
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies unified post-refusal request resolution across admission's 4 retry/refusal paths
 * ([CallRetries], [RefusalProofs], [RefusedRetries], [TransformedRetries]):
 * 1. Unauthorized callers never learn foreign source-commit details (including interleaved validation lookups).
 * 2. All 4 paths genuinely exercise [RefusalResolver] and agree on committed, authorized-conflict, and withheld inputs.
 */
class RefusalResolutionUnificationTest : CommandGatewayFixtures() {
    data class Stock(val shelf: String, val sku: String)
    data class Stocked(val sku: String)

    private val service = Caller(subject = "service:checkout", service = true)
    private val causation = Causation("root-1", "checkout/$TENANT/alice@1")
    private val reads = AdmissionReads(log)
    private val cartModel: AggregateModel<Cart> = aggregate(CONTEXT, "cart") {
        initial { Cart() }
        decide<AddItem>(Creation.ALLOWED) { _, body ->
            decided += command.id
            Decision.events(ItemAdded(body.sku, body.quantity))
        }
        decide<OpenCart>(Creation.ALLOWED) { _, body -> Decision.events(CartOpened(body.note)) }
        decide<Checkout> { _, _ -> Decision.NoOp }
        decide<Stock>(Creation.ALLOWED) { _, body ->
            decided += command.id
            Decision.events(Stocked(body.sku))
        }
        aggregateId<Stock> { it.shelf }
        evolve<CartOpened> { }
        evolve<ItemAdded> { }
        evolve<Stocked> { }
    }
    private val denyPrior = CommandAuthorizer { _, action ->
        if (action.ref.id == "cart-1" || action.ref.id == "s-1") {
            Authorization.Denied("Denied.", "shop.denied")
        } else {
            Authorization.Allowed
        }
    }

    private fun sourced(
        requestId: String,
        source: String?,
        command: String = "AddItem",
        body: String = """{"sku":"apple"}""",
        aggregateId: String? = "cart-1",
    ): ServerCommandRequest = request(command, body, service, aggregateId, requestId = requestId).copyWith(
        call = CallContext(
            commandId = requestId,
            tenantId = TENANT,
            scope = Scope("alice"),
            causation = causation,
            operator = Operator("alice", TENANT),
            actingTenant = TENANT,
            sourceAppendId = source,
        ),
        wait = null,
    )

    private fun CommandResult.withoutRequestIds() =
        copyWith(commandId = "c", requestId = "r", correlationId = "c", signalTime = 0L)

    private fun toCart(id: String) = object : CommandTransformer {
        override val input = cartModel.commandType(Checkout::class.java)
        override suspend fun transform(input: CommandInput): CommandTarget =
            CommandTarget(cartModel.commandType(AddItem::class.java), AddItem("apple"), id, input.headers)
    }

    private fun rejectingTransformer() = object : CommandTransformer {
        override val input = cartModel.commandType(Checkout::class.java)
        override suspend fun transform(input: CommandInput): CommandTarget =
            throw RejectedException(Rejection("closed", "Closed."))
    }

    private fun gatewayOf(
        coord: me.ahoo.wow.runtime.wait.WaitCoordinator,
        tx: CommandTransformer,
        authorizer: CommandAuthorizer? = null,
        validators: List<CommandValidator> = emptyList(),
        committedLog: EventLog = reads,
    ) = CommandGateway(
        ModelRegistry(listOf(cartModel)),
        mapOf(CONTEXT to coord),
        authorizer = authorizer,
        transformers = listOf(tx),
        validators = validators,
        committed = CommittedRequests.of(committedLog),
        policies = WritePolicies.NONE,
    )

    @Test
    fun `unauthorized caller sees no source conflict on voided, interleaved validation, or unread paths`(): Unit =
        runBlocking {
            val coord = coordinator(executor = Executor(Kernel(reads)))
            val invalid = listOf(CommandValidator { listOf(Violation.of("sku", "Rule", "refused")) })

            // 1. Foreign-source void on denied cart-1; transformer selects allowed cart-2 + validator refuses -> withheld.
            log.voidRequest(cartModel.type.ref(TENANT, "cart-1"), "wow:void-val", STORED)
            val voidVal = gatewayOf(coord, toCart("cart-2"), denyPrior, invalid)
                .execute(sourced("wow:void-val", SENT, "Checkout", "{}", null))
            voidVal.assertRefused(FrameworkCodes.COMMAND_INVALID)
            voidVal.error!!.message.assert().doesNotContain(STORED)

            // 2. Interleaved foreign-source commit on denied cart-1 between transform and validation -> no leak!
            gatewayOf(coord, toCart("cart-1")).execute(sourced("wow:interleaved", STORED, "Checkout", "{}", null))
                .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val calls = AtomicInteger()
            val interleaved = object : EventLog by log {
                override suspend fun findByRequestId(
                    type: AggregateType,
                    tenantId: String,
                    requestId: String,
                ): RequestLookup? = if (calls.incrementAndGet() == 1) {
                    null
                } else {
                    log.findByRequestId(type, tenantId, requestId)
                }

                override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
                    log.findByRequestId(ref.type, ref.tenantId, requestId)
            }
            val interRes = gatewayOf(coord, toCart("cart-2"), denyPrior, invalid, interleaved)
                .execute(sourced("wow:interleaved", SENT, "Checkout", "{}", null))
            interRes.assertRefused(FrameworkCodes.COMMAND_INVALID)
            interRes.error!!.message.assert().doesNotContain(STORED)
            calls.get().assert().isEqualTo(1)

            // 3. Unread body-id call with foreign-source commit on denied s-1 -> exact same refusal as unused.
            val open = gatewayOf(coord, toCart("cart-1"))
            open.execute(sourced("wow:unread-commit", STORED, "Stock", """{"shelf":"s-1","sku":"apple"}""", null))
                .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val secured = gatewayOf(coord, toCart("cart-1"), denyPrior)
            val unread = secured.execute(sourced("wow:unread-commit", SENT, "Stock", """{"shelf":"s-1"}""", null))
            val unused = secured.execute(sourced("wow:unread-unused", SENT, "Stock", """{"shelf":"s-1"}""", null))
            unread.withoutRequestIds().assert().isEqualTo(unused.withoutRequestIds())
            unread.error!!.message.assert().doesNotContain(STORED)
        }

    private fun addItemCmd(id: String, requestId: String, aggregateId: String?, source: String) = Command(
        id = id,
        requestId = requestId,
        ref = if (aggregateId == null) cartModel.type.unassigned(TENANT) else cartModel.type.ref(TENANT, aggregateId),
        body = AddItem("apple"),
        causation = causation,
        sourceAppendId = source,
    )

    @Test
    fun `all four paths exercise RefusalResolver directly and agree on committed and conflict inputs`(): Unit =
        runBlocking {
            val coord = coordinator(executor = Executor(Kernel(reads)))
            val creations = CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(reads))
            val resolver = RefusalResolver(creations)
            val proofs = RefusalProofs(creations, resolver)
            val refusedRetries = RefusedRetries(resolver)
            val open = gatewayOf(coord, toCart("cart-1"))
            val pProof = open.execute(sourced("wow:u-proof", STORED, "AddItem", """{"sku":"apple"}""", null))
            val pRetry = open.execute(sourced("wow:u-retry", STORED, "AddItem", """{"sku":"apple"}""", "cart-1"))
            val pCall = open.execute(sourced("wow:u-call", STORED, "Stock", """{"shelf":"s-1","sku":"apple"}""", null))
            val pTx = open.execute(sourced("wow:u-tx", STORED, "Checkout", "{}", null))

            reads.inPartition.clear()
            reads.acrossType.clear()
            val err = ErrorInfo(FrameworkCodes.COMMAND_INVALID, "bad")
            val addItemName = "${cartModel.type}.AddItem"
            val proofCmd = addItemCmd("c-p", "wow:u-proof", null, STORED)
            val retryCmd = addItemCmd("c-r", "wow:u-retry", "cart-1", STORED)
            val txGateway = gatewayOf(coord, rejectingTransformer())

            // A. Matching source -> all 4 hit RefusalResolver and resolve to their committed aggregate.
            (proofs.prove(cartModel, addItemName, proofCmd, err, Creation.ALLOWED) as RefusalProof.Routed)
                .command.ref.assert().isEqualTo(pProof.ref)
            (refusedRetries.of(cartModel, retryCmd, coord) as RefusedRetry.Admitted)
                .command.ref.assert().isEqualTo(pRetry.ref)
            val callDup = open.execute(sourced("wow:u-call", STORED, "Stock", """{"shelf":"s-1"}""", null))
            callDup.duplicate.assert().isTrue()
            callDup.ref.assert().isEqualTo(pCall.ref)
            val txDup = txGateway.execute(sourced("wow:u-tx", STORED, "Checkout", "{}", null))
            txDup.duplicate.assert().isTrue()
            txDup.ref.assert().isEqualTo(pTx.ref)
            reads.lookups.assert().contains("wow:u-proof", "wow:u-retry", "wow:u-call", "wow:u-tx")

            // B. Authorized foreign source -> all 4 throw SourceCommitConflictException(SENT, STORED).
            assertThrows<SourceCommitConflictException> {
                proofs.prove(cartModel, addItemName, proofCmd.copyWith(sourceAppendId = SENT), err, Creation.ALLOWED)
            }.stored.assert().isEqualTo(STORED)
            assertThrows<SourceCommitConflictException> {
                refusedRetries.of(cartModel, retryCmd.copyWith(sourceAppendId = SENT), coord)
            }.stored.assert().isEqualTo(STORED)
            assertThrows<SourceCommitConflictException> {
                open.execute(sourced("wow:u-call", SENT, "Stock", """{"shelf":"s-1"}""", null))
            }.stored.assert().isEqualTo(STORED)
            assertThrows<SourceCommitConflictException> {
                txGateway.execute(sourced("wow:u-tx", SENT, "Checkout", "{}", null))
            }.stored.assert().isEqualTo(STORED)

            // C. Unauthorized on holding stream -> withheld without leaking STORED.
            refusedRetries.of(cartModel, retryCmd.copyWith(sourceAppendId = SENT), coord, allowCommitted = { false })
                .assert().isNull()
            val txDenied = gatewayOf(coord, rejectingTransformer(), denyPrior)
                .execute(sourced("wow:u-tx", SENT, "Checkout", "{}", null))
            txDenied.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
            txDenied.error!!.message.assert().doesNotContain(STORED)
            val callDenied = gatewayOf(coord, toCart("cart-1"), denyPrior)
                .execute(sourced("wow:u-call", SENT, "Stock", """{"shelf":"s-1"}""", null))
            callDenied.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
            callDenied.error!!.message.assert().doesNotContain(STORED)
        }

    @Test
    fun `interleaved validation retry authorizes the committed command type on the same ref`(): Unit = runBlocking {
        val coord = coordinator(executor = Executor(Kernel(reads)))
        val invalid = listOf(CommandValidator { listOf(Violation.of("note", "Rule", "refused")) })
        gatewayOf(coord, toCart("cart-1")).execute(sourced("wow:same-ref-cmd", STORED, "Checkout", "{}", null))
            .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        val toOpenCart = object : CommandTransformer {
            override val input = cartModel.commandType(Checkout::class.java)
            override suspend fun transform(input: CommandInput): CommandTarget =
                CommandTarget(cartModel.commandType(OpenCart::class.java), OpenCart("retry"), "cart-1", input.headers)
        }
        val denyAddItem = CommandAuthorizer { _, action ->
            if (action.commandIs<AddItem>()) Authorization.Denied("Denied.", "shop.denied") else Authorization.Allowed
        }
        val calls = AtomicInteger()
        val interleaved = object : EventLog by log {
            override suspend fun findByRequestId(
                type: AggregateType,
                tenantId: String,
                requestId: String,
            ): RequestLookup? = if (calls.incrementAndGet() == 1) {
                null
            } else {
                log.findByRequestId(type, tenantId, requestId)
            }

            override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
                log.findByRequestId(ref.type, ref.tenantId, requestId)
        }
        val res = gatewayOf(coord, toOpenCart, denyAddItem, invalid, interleaved)
            .execute(sourced("wow:same-ref-cmd", SENT, "Checkout", "{}", null))
        res.assertRefused(FrameworkCodes.COMMAND_INVALID)
        res.error!!.message.assert().doesNotContain(STORED)
        calls.get().assert().isEqualTo(1)
    }

    private companion object {
        const val SENT = "019a00d8-cc18-7c5e-9b3a-4f1d2e6a8c07"
        const val STORED = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07"
    }
}
