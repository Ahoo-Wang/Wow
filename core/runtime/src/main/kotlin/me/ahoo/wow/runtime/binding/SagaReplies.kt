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

package me.ahoo.wow.runtime.binding

import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.CallRejectedHandlingException
import me.ahoo.wow.runtime.call.SagaCalls
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.spi.wait.WaitContext

/**
 * What becomes of the answers to a saga's commands ([SubscriptionBindings.handleSaga]): who takes those of its own
 * context, a call's among them ([sagaHandled], [callRejected]).
 */
internal object SagaReplies {
    /**
     * The handling a call's [rejected] rejection aborted, which derives nothing: the rejection goes to the saga's
     * `@OnRejected` handler of the called command, as a derived command's does, and the hop reports the calls
     * made and what that handler derived, with the rejection. Without such a handler, or for a rejection of no
     * call of this [execution], the aggregate parks at once ([CallRejectedHandlingException]).
     */
    suspend fun callRejected(
        rejected: CommandRejectedException,
        calls: SagaCalls,
        execution: ExecutionId,
        receipts: SagaReceipts,
    ): HandledEntry {
        val (receipt, command) = calls.receiptOf(rejected, execution) ?: throw CallRejectedHandlingException(rejected)
        val compensations = receipts.rejected(receipt, command) ?: throw CallRejectedHandlingException(rejected)
        return HandledEntry(calls.called + compensations, receipt.error)
    }

    /**
     * What a saga's execution [executed] reports: every command it executed and, for each that was rejected, what
     * the saga's `@OnRejected` handler of it derived, each rejection handed to its handler on its own, as another
     * context's receipt is; with the first rejection. The rejections no handler takes park the aggregate once,
     * listing every one of them ([DerivedCommandRejectedException]), after the others went to their handlers.
     * First, each command of its own context it committed goes to the saga's `@OnCommitted` handler of it, if any,
     * with the [wait] those commands carry: the handler's hop and its commands go on with that chain as a saga's
     * do. [executionOf] names the execution that derived each command. Last, a command whose target holds its request
     * from another source commit parks the aggregate at once, as unrecoverable, whatever was rejected beside it
     * ([DerivedCommands.Executed.conflicts]).
     */
    suspend fun sagaHandled(
        executed: DerivedCommands.Executed,
        executionOf: (Command<*>) -> ExecutionId,
        receipts: SagaReceipts,
        wait: WaitContext? = null,
    ): HandledEntry {
        // The receipts carry the commands' chain on past their commit, through the @OnCommitted handler's hop.
        val next = wait?.afterCommitted()
        executed.committed.forEach { committed ->
            receipts.committed(
                committed.toReceipt(executionOf(committed.command)),
                committed.command.body.javaClass,
                next,
            )
        }
        if (executed.rejected.isEmpty() && executed.conflicts.isEmpty()) {
            return HandledEntry(executed.executed)
        }
        val unhandled = ArrayList<DerivedCommands.Rejected>()
        val compensations = executed.rejected.flatMap { rejected ->
            receipts.rejected(
                rejected.toReceipt(executionOf(rejected.command)),
                rejected.command.body.javaClass,
            ) ?: emptyList<String>().also { unhandled += rejected }
        }
        (executed.conflict(unhandled) ?: unhandled.parking())?.let { throw it }
        return HandledEntry(executed.executed + compensations, executed.rejected.first().error)
    }
}
