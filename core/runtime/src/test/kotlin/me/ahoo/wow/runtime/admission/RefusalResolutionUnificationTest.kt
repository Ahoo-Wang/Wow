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
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.RejectedException
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Verifies unified post-refusal request resolution across admission's 4 retry/refusal paths
 * ([CallRetries], [RefusalProofs], [RefusedRetries], [TransformedRetries]):
 * 1. An unauthorized caller never learns source-conflict details (neither from a foreign commit nor a foreign void).
 * 2. All 4 paths agree on the answer for the same committed, authorized-conflict, and unauthorized-conflict inputs.
 */
class RefusalResolutionUnificationTest : CommandGatewayFixtures() {
    data class Stock(val shelf: String, val sku: String)
    data class Stocked(val sku: String)

    private val service = Caller(subject = "service:checkout", service = true)
    private val reads = AdmissionReads(log)
    private val denyTarget = CommandAuthorizer { _, action ->
        if (action.ref.id == "cart-1" || action.ref.id == "s-1") {
            Authorization.Denied("Denied.", "shop.denied")
        } else {
            Authorization.Allowed
        }
    }

    private fun shelfModel(): AggregateModel<Cart> = aggregate(CONTEXT, "cart") {
        initial { Cart() }
        decide<AddItem>(Creation.ALLOWED) { _, body ->
            decided += command.id
            Decision.events(ItemAdded(body.sku, body.quantity))
        }
        decide<Checkout> { _, _ -> Decision.NoOp }
        decide<Stock>(Creation.ALLOWED) { _, body ->
            decided += command.id
            Decision.events(Stocked(body.sku))
        }
        aggregateId<Stock> { it.shelf }
        evolve<ItemAdded> { }
        evolve<Stocked> { }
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
            causation = Causation("root-1", "checkout/$TENANT/alice@1"),
            operator = Operator("alice", TENANT),
            actingTenant = TENANT,
            sourceAppendId = source,
        ),
        wait = null,
    )

    private fun CommandResult.withoutRequestIds() =
        copyWith(commandId = "c", requestId = "r", correlationId = "c", signalTime = 0L)

    @Test
    fun `unauthorized caller does not see source-conflict details on transformed or unread call paths`(): Unit =
        runBlocking {
            val cartModel = shelfModel()
            val coordinator = coordinator(executor = Executor(Kernel(reads)))
            var finding: (CommandInput) -> CommandTarget = {
                CommandTarget(cartModel.commandType(AddItem::class.java), AddItem("apple"), "cart-1", it.headers)
            }
            val transformer = object : CommandTransformer {
                override val input = cartModel.commandType(Checkout::class.java)
                override suspend fun transform(input: CommandInput): CommandTarget = finding(input)
            }
            fun gw(authorizer: CommandAuthorizer? = null) = CommandGateway(
                ModelRegistry(listOf(cartModel)),
                mapOf(CONTEXT to coordinator),
                authorizer = authorizer,
                transformers = listOf(transformer),
                committed = CommittedRequests.of(reads),
                policies = WritePolicies.NONE,
            )

            log.voidRequest(cartModel.type.ref(TENANT, "cart-1"), "wow:void-auth", STORED)
            val secured = gw(denyTarget)
            val modes: List<(CommandInput) -> CommandTarget> = listOf(
                { CommandTarget(cartModel.commandType(AddItem::class.java), AddItem("apple"), "cart-1", it.headers) },
                { CommandTarget(cartModel.commandType(Checkout::class.java), Checkout(), null, it.headers) },
                { throw RejectedException(Rejection("no-cart", "Missing.")) },
            )
            for (mode in modes) {
                finding = mode
                val actual = secured.execute(sourced("wow:void-auth", SENT, "Checkout", "{}", null))
                val unused = secured.execute(sourced("wow:void-unused", SENT, "Checkout", "{}", null))
                actual.status.assert().isEqualTo(CommandResult.Status.REJECTED)
                actual.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
                actual.withoutRequestIds().assert().isEqualTo(unused.withoutRequestIds())
                actual.error!!.message.assert().doesNotContain(STORED)
            }

            finding = {
                CommandTarget(cartModel.commandType(AddItem::class.java), AddItem("apple"), "cart-1", it.headers)
            }
            gw().execute(sourced("wow:tx-commit", STORED, "Checkout", "{}", null))
                .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            finding = { throw RejectedException(Rejection("no-cart", "Missing.")) }
            val txDenied = secured.execute(sourced("wow:tx-commit", SENT, "Checkout", "{}", null))
            val txUnused = secured.execute(sourced("wow:tx-unused", SENT, "Checkout", "{}", null))
            txDenied.withoutRequestIds().assert().isEqualTo(txUnused.withoutRequestIds())
            txDenied.error!!.message.assert().doesNotContain(STORED)

            gw().execute(sourced("wow:unread-commit", STORED, "Stock", """{"shelf":"s-1","sku":"apple"}""", null))
                .status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val unreadDenied = secured.execute(sourced("wow:unread-commit", SENT, "Stock", """{"shelf":"s-1"}""", null))
            val unreadUnused = secured.execute(sourced("wow:unread-unused", SENT, "Stock", """{"shelf":"s-1"}""", null))
            unreadDenied.withoutRequestIds().assert().isEqualTo(unreadUnused.withoutRequestIds())
            unreadDenied.error!!.message.assert().doesNotContain(STORED)
        }

    private inner class FourPathHarness {
        val cartModel = shelfModel()
        val coordinator = coordinator(executor = Executor(Kernel(reads)))
        var rejectTransform = false
        var refuseValidation = false
        private val transformer = object : CommandTransformer {
            override val input = cartModel.commandType(Checkout::class.java)
            override suspend fun transform(input: CommandInput): CommandTarget {
                if (rejectTransform) throw RejectedException(Rejection("closed", "Closed."))
                return CommandTarget(
                    cartModel.commandType(AddItem::class.java),
                    AddItem("apple"),
                    "cart-1",
                    input.headers,
                )
            }
        }
        private val validator = CommandValidator {
            if (refuseValidation) listOf(Violation.of("sku", "Rule", "refused")) else emptyList()
        }

        fun gateway(authorizer: CommandAuthorizer? = null) = CommandGateway(
            ModelRegistry(listOf(cartModel)),
            mapOf(CONTEXT to coordinator),
            authorizer = authorizer,
            transformers = listOf(transformer),
            validators = listOf(validator),
            committed = CommittedRequests.of(reads),
            policies = WritePolicies.NONE,
        )

        /** Runs (1) RefusalProofs, (2) RefusedRetries, (3) CallRetries, (4) TransformedRetries against [ids]. */
        suspend fun runAll(gateway: CommandGateway, ids: List<String>, source: String): List<Result<CommandResult>> {
            refuseValidation = true
            rejectTransform = false
            val rProof = runCatching {
                gateway.execute(sourced(ids[0], source, "AddItem", """{"sku":"apple"}""", "cart-1"))
            }
            val rRetry = runCatching { gateway.execute(sourced(ids[1], source, "Checkout", "{}", null)) }
            refuseValidation = false
            val rCall = runCatching { gateway.execute(sourced(ids[2], source, "Stock", """{"shelf":"s-1"}""", null)) }
            rejectTransform = true
            val rTx = runCatching { gateway.execute(sourced(ids[3], source, "Checkout", "{}", null)) }
            rejectTransform = false
            return listOf(rProof, rRetry, rCall, rTx)
        }
    }

    @Test
    fun `all four retry and refusal paths return the same answer for committed and conflict inputs`(): Unit =
        runBlocking {
            val h = FourPathHarness()
            val open = h.gateway()
            val secured = h.gateway(denyTarget)
            val ids = listOf("wow:p-proof", "wow:p-retry", "wow:p-call", "wow:p-tx")
            val originals = listOf(
                open.execute(sourced(ids[0], STORED, "AddItem", """{"sku":"apple"}""", "cart-1")),
                open.execute(sourced(ids[1], STORED, "Checkout", "{}", null)),
                open.execute(sourced(ids[2], STORED, "Stock", """{"shelf":"s-1","sku":"apple"}""", null)),
                open.execute(sourced(ids[3], STORED, "Checkout", "{}", null)),
            )

            // Matching source -> all 4 answer SUCCEEDED duplicate matching their original commit.
            h.runAll(open, ids, STORED).zip(originals).forEach { (res, first) ->
                val ans = res.getOrThrow()
                ans.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
                ans.duplicate.assert().isTrue()
                ans.ref.assert().isEqualTo(first.ref)
                ans.version.assert().isEqualTo(first.version)
            }

            // Foreign source (ALLOW_ALL) -> all 4 throw SourceCommitConflictException(SENT, STORED).
            h.runAll(open, ids, SENT).zip(ids).forEach { (res, id) ->
                val conflict = res.exceptionOrNull() as SourceCommitConflictException
                listOf(conflict.requestId, conflict.sent, conflict.stored).assert().isEqualTo(listOf(id, SENT, STORED))
            }

            // Foreign source (unauthorized) -> all 4 refuse at ACCEPTED without leaking STORED.
            h.runAll(secured, ids, SENT).forEach { res ->
                val ans = res.getOrThrow()
                ans.status.assert().isEqualTo(CommandResult.Status.REJECTED)
                ans.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
                ans.error!!.message.assert().doesNotContain(STORED)
            }
        }

    @Test
    fun `all four retry and refusal paths agree on foreign-source voided requests`(): Unit = runBlocking {
        val h = FourPathHarness()
        val open = h.gateway()
        val secured = h.gateway(denyTarget)
        val voidIds = listOf("wow:v-proof", "wow:v-retry", "wow:v-call", "wow:v-tx")
        voidIds.forEach { log.voidRequest(h.cartModel.type.ref(TENANT, "cart-1"), it, STORED) }

        // Unauthorized -> all 4 refuse at ACCEPTED without leaking STORED.
        h.runAll(secured, voidIds, SENT).forEach { res ->
            val ans = res.getOrThrow()
            ans.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            ans.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
            ans.error!!.message.assert().doesNotContain(STORED)
        }

        // ALLOW_ALL -> all 4 throw SourceCommitConflictException(SENT, STORED).
        h.runAll(open, voidIds, SENT).zip(voidIds).forEach { (res, id) ->
            val conflict = assertThrows<SourceCommitConflictException> { res.getOrThrow() }
            listOf(conflict.requestId, conflict.sent, conflict.stored).assert().isEqualTo(listOf(id, SENT, STORED))
        }
    }

    private companion object {
        const val SENT = "019a00d8-cc18-7c5e-9b3a-4f1d2e6a8c07"
        const val STORED = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07"
    }
}
