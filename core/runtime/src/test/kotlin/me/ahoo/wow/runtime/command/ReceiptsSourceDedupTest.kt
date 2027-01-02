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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.CommittedBinding
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.RejectionBinding
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.runtime.binding.DerivedCommands
import me.ahoo.wow.runtime.binding.SagaReceipts
import me.ahoo.wow.runtime.contract.ContractDirectory
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicInteger

/**
 * A running [Receipts] consumer deduplicates genuine copies of a receipt (same command id, kind and source commit),
 * while a receipt carrying a replacement source commit after a restore is never dropped so the handler's compensation
 * or follow-up command still reaches [me.ahoo.wow.kernel.SourceCommits] and parks on conflict.
 */
class ReceiptsSourceDedupTest : CommandIntakeFixtures() {
    private val salesLog get() = salesBackends.backends(SALES).log
    private val rejectedCalls = AtomicInteger(0)
    private val committedCalls = AtomicInteger(0)

    private suspend fun receiptsConsumer(): Receipts {
        val saga = ProcessorBinding.saga(
            "OrderSaga",
            "onOrderPlaced",
            OrderState::class.java,
            rejections = listOf(
                RejectionBinding.of(
                    "OrderSaga",
                    "onReserveRejected",
                    Reserve::class.java,
                    derives = listOf(PlaceOrder::class.java),
                ) { receipt, _ ->
                    rejectedCalls.incrementAndGet()
                    listOf(CommandRequest.to(ORDER.ref(TENANT, "comp-${receipt.source.id}"), PlaceOrder(1)))
                },
            ),
            commits = listOf(
                CommittedBinding.of(
                    "OrderSaga",
                    "onReserveCommitted",
                    Reserve::class.java,
                    derives = listOf(PlaceOrder::class.java),
                ) { receipt, _ ->
                    committedCalls.incrementAndGet()
                    listOf(CommandRequest.to(ORDER.ref(TENANT, "next-${receipt.source.id}"), PlaceOrder(1)))
                },
            ),
            derives = listOf(Reserve::class.java),
        ) { _, _ -> emptyList() }
        val sales = salesNode(saga = saga).also { it.start() }.context(SALES)
        val derived = DerivedCommands(sales.models, sales.coordinator, admission = sales.admission)
        val sagaReceipts = SagaReceipts(listOf(saga), derived, PARTITIONS, context = SALES, codec = sales.codec)
        val contracts = ContractDirectory(salesManifest(), listOf(peer(stockManifest())))
        return Receipts(SALES, contracts, sagaReceipts)
    }

    private fun rejectedReceipt(orderId: String, commandId: String, source: String?) = CommandReceipt.Rejected<Any>(
        commandId = commandId,
        commandType = "stock.item.Reserve",
        ref = ITEM.ref(TENANT, orderId),
        error = ErrorInfo(INSUFFICIENT, "Short."),
        causation = Causation("root-$orderId", "${ORDER.ref(TENANT, orderId)}@1"),
        executionId = ExecutionId(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, orderId), 1),
        scope = Scope.NONE,
        sourceAppendId = source,
    )

    private fun committedReceipt(orderId: String, commandId: String, source: String?) = CommandReceipt.Committed<Any>(
        commandId = commandId,
        commandType = "stock.item.Reserve",
        ref = ITEM.ref(TENANT, orderId),
        version = 1,
        result = CommandResult(
            commandId = commandId,
            requestId = commandId,
            correlationId = "root-$orderId",
            ref = ITEM.ref(TENANT, orderId),
            hop = Hop.committed(STOCK),
            function = FunctionInfo(FunctionKind.COMMAND, STOCK, "item", "Reserve"),
            status = CommandResult.Status.SUCCEEDED,
            version = 1,
            signalTime = 1L,
        ),
        causation = Causation("root-$orderId", "${ORDER.ref(TENANT, orderId)}@1"),
        executionId = ExecutionId(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, orderId), 1),
        scope = Scope.NONE,
        sourceAppendId = source,
    )

    @Test
    fun `distinct source commits for the same command id are not dropped by the receipt cache`(): Unit = runBlocking {
        val receipts = receiptsConsumer()

        // First rejected receipt commits compensation under SOURCE_A; genuine copy is deduplicated in memory.
        receipts.handle(rejectedReceipt("o-1", "wow:cmd-1", SOURCE_A))
        receipts.handle(rejectedReceipt("o-1", "wow:cmd-1", SOURCE_A))
        rejectedCalls.get().assert().isEqualTo(1)
        salesLog.read(ORDER.ref(TENANT, "comp-o-1")).toList().single().sourceAppendId.assert().isEqualTo(SOURCE_A)

        // Replacement rejected receipt from SOURCE_B is not dropped and hits SourceCommits on the held compensation.
        val rejectedConflict = assertThrows<SourceCommitConflictException> {
            receipts.handle(rejectedReceipt("o-1", "wow:cmd-1", SOURCE_B))
        }
        rejectedConflict.run { sent to stored }.assert().isEqualTo(SOURCE_B to SOURCE_A)
        rejectedCalls.get().assert().isEqualTo(2)

        // Same for committed receipts: genuine copy is deduplicated, distinct source reaches SourceCommits.
        receipts.handle(committedReceipt("o-1", "wow:cmd-1", SOURCE_A))
        receipts.handle(committedReceipt("o-1", "wow:cmd-1", SOURCE_A))
        committedCalls.get().assert().isEqualTo(1)
        salesLog.read(ORDER.ref(TENANT, "next-o-1")).toList().single().sourceAppendId.assert().isEqualTo(SOURCE_A)

        val committedConflict = assertThrows<SourceCommitConflictException> {
            receipts.handle(committedReceipt("o-1", "wow:cmd-1", SOURCE_B))
        }
        committedConflict.run { sent to stored }.assert().isEqualTo(SOURCE_B to SOURCE_A)
        committedCalls.get().assert().isEqualTo(2)

        // A receipt with no source followed by one with a source is also distinct and conflicts against the unnamed commit.
        receipts.handle(rejectedReceipt("o-2", "wow:cmd-2", null))
        val unnamedConflict = assertThrows<SourceCommitConflictException> {
            receipts.handle(rejectedReceipt("o-2", "wow:cmd-2", SOURCE_B))
        }
        unnamedConflict.run { sent to stored }.assert().isEqualTo(SOURCE_B to null)
    }

    @Test
    fun `separator characters in command id cannot collapse distinct receipt cache entries`(): Unit = runBlocking {
        val receipts = receiptsConsumer()
        val withSeparator = "wow:cmd-sep\u0000$SOURCE_A"

        receipts.handle(rejectedReceipt("o-3", withSeparator, null))
        receipts.handle(rejectedReceipt("o-4", "wow:cmd-sep", SOURCE_A))
        rejectedCalls.get().assert().isEqualTo(2)
        // Genuine copies of either still deduplicate.
        receipts.handle(rejectedReceipt("o-3", withSeparator, null))
        receipts.handle(rejectedReceipt("o-4", "wow:cmd-sep", SOURCE_A))
        rejectedCalls.get().assert().isEqualTo(2)

        receipts.handle(committedReceipt("o-3", withSeparator, null))
        receipts.handle(committedReceipt("o-4", "wow:cmd-sep", SOURCE_A))
        committedCalls.get().assert().isEqualTo(2)
        receipts.handle(committedReceipt("o-3", withSeparator, null))
        receipts.handle(committedReceipt("o-4", "wow:cmd-sep", SOURCE_A))
        committedCalls.get().assert().isEqualTo(2)
    }

    private companion object {
        const val SOURCE_A = "019a00d8-cc18-7c5e-9b3a-4f1d2e6a8c07"
        const val SOURCE_B = "019a00d8-ce80-7c5e-9b3a-4f1d2e6a8c07"
    }
}
