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

package me.ahoo.wow.api.subscribe

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The receipts of a command a saga derived (decision D372 S16): one sealed type, rejected or committed. */
class CommandReceiptTest {
    private val order = AggregateType("shop", "order").ref("tenant", "o-1")
    private val stock = AggregateType("inventory", "stock").ref("tenant", "s-1")

    private data class ReserveStock(val quantity: Int)

    private fun result(status: CommandResult.Status = CommandResult.Status.SUCCEEDED) = CommandResult(
        commandId = "cmd-2",
        requestId = "cmd-2",
        correlationId = "cmd-1",
        ref = stock,
        hop = Hop.committed("inventory"),
        function = FunctionInfo(FunctionKind.COMMAND, "inventory", "stock", "ReserveStock"),
        status = status,
        version = 3,
        error = if (status == CommandResult.Status.SUCCEEDED) null else ErrorInfo("stock.insufficient", "No stock"),
        signalTime = 1L,
    )

    private fun rejected(
        commandId: String = "cmd-2",
        commandType: String = "inventory.stock.ReserveStock",
        version: Int? = null,
        source: String? = null,
    ): CommandReceipt.Rejected<ReserveStock> = CommandReceipt.Rejected(
        commandId = commandId,
        commandType = commandType,
        ref = stock,
        error = ErrorInfo("stock.insufficient", "Not enough stock"),
        causation = Causation("cmd-1", "$order@1"),
        executionId = ExecutionId(order.type.context, "OrderSaga.onOrderCreated", order, 1),
        version = version,
        sourceAppendId = source,
    )

    private fun committed(
        commandId: String = "cmd-2",
        commandType: String = "inventory.stock.ReserveStock",
        version: Int = 3,
        outcome: CommandResult = result(),
        source: String? = null,
    ): CommandReceipt.Committed<ReserveStock> = CommandReceipt.Committed(
        commandId = commandId,
        commandType = commandType,
        ref = stock,
        version = version,
        result = outcome,
        causation = Causation("cmd-1", "$order@1"),
        executionId = ExecutionId(order.type.context, "OrderSaga.onOrderCreated", order, 1),
        sourceAppendId = source,
    )

    /** What a handler of both receipts makes of one: the fields they share, and each one's own. */
    private fun outcomeOf(receipt: CommandReceipt<ReserveStock>): String = when (receipt) {
        is CommandReceipt.Rejected -> "${receipt.commandId} rejected at ${receipt.version}: ${receipt.error.code}"
        is CommandReceipt.Committed -> "${receipt.commandId} committed at ${receipt.version}"
    }

    @Test
    fun `a rejection names the command, its outcome and the execution that derived it`() {
        val rejected = rejected()
        rejected.ref.assert().isEqualTo(stock)
        rejected.error.code.assert().isEqualTo("stock.insufficient")
        rejected.causation.correlationId.assert().isEqualTo("cmd-1")
        rejected.executionId.toString().assert().isEqualTo("shop.OrderSaga.onOrderCreated:shop.order/tenant/o-1@1")
        rejected.source.assert().isEqualTo(order)
        // A command refused before any decision answers no version.
        rejected.version.assert().isNull()
    }

    @Test
    fun `a commit names the command, the aggregate it was committed on and its result`() {
        val committed = committed()
        committed.ref.id.assert().isEqualTo("s-1")
        committed.version.assert().isEqualTo(3)
        committed.result.duplicate.assert().isFalse()
        committed.executionId.subscription.assert().isEqualTo("OrderSaga.onOrderCreated")
        committed.source.assert().isEqualTo(order)
    }

    @Test
    fun `a handler of both receipts tells them apart and reads what they share`() {
        outcomeOf(rejected()).assert().isEqualTo("cmd-2 rejected at null: stock.insufficient")
        outcomeOf(rejected(version = 2)).assert().isEqualTo("cmd-2 rejected at 2: stock.insufficient")
        outcomeOf(committed()).assert().isEqualTo("cmd-2 committed at 3")
    }

    @Test
    fun `a receipt names its command and its type, a commit a version and a result that succeeded`() {
        assertThrownBy<IllegalArgumentException> { rejected(commandId = " ") }
        assertThrownBy<IllegalArgumentException> { rejected(commandType = "") }
        assertThrownBy<IllegalArgumentException> { committed(commandId = " ") }
        assertThrownBy<IllegalArgumentException> { committed(commandType = "") }
        assertThrownBy<IllegalArgumentException> { committed(version = -1) }
        val refused = result(CommandResult.Status.REJECTED)
        assertThrownBy<IllegalArgumentException> { committed(outcome = refused) }
    }

    /** Wow's own fact, for what a handler derives: part of the receipt's value, and of no text a handler logs. */
    @Test
    fun `a receipt keeps the source commit of its command, never blank, and leaves it out of its text`() {
        listOf<(String?) -> CommandReceipt<ReserveStock>>({ rejected(source = it) }, { committed(source = it) })
            .forEach { receipt ->
                receipt("append-1").assert().isEqualTo(receipt("append-1")).isNotEqualTo(receipt(null))
                    .isNotEqualTo(receipt("append-2"))
                receipt("append-1").toString().assert().isEqualTo(receipt(null).toString()).doesNotContain("append-1")
                listOf("", "  ").forEach { blank ->
                    assertThrows<IllegalArgumentException> { receipt(blank) }
                        .message.assert().isEqualTo("A receipt's sourceAppendId is never blank.")
                }
            }
        rejected(source = "append-1").sourceAppendId.assert().isEqualTo("append-1")
        committed(source = "append-1").sourceAppendId.assert().isEqualTo("append-1")
        rejected().sourceAppendId.assert().isNull()
        committed().sourceAppendId.assert().isNull()
    }

    @Test
    fun `accept should return for a code it names and refuse any other, naming the rejection`() {
        rejected().accept("stock.insufficient")
        rejected().accept("wow.aggregate.not-found", "stock.insufficient")
        val refused = assertThrows<UnacceptedRejectionException> {
            rejected().accept("wow.aggregate.not-found", "wow.aggregate.deleted")
        }
        refused.rejected.assert().isEqualTo(rejected())
        refused.accepted.assert().containsExactly("wow.aggregate.not-found", "wow.aggregate.deleted")
        refused.message.assert().isEqualTo(
            "accepts wow.aggregate.not-found, wow.aggregate.deleted, not the rejection of inventory.stock.ReserveStock " +
                "cmd-2 on $stock: stock.insufficient Not enough stock",
        )
    }
}
