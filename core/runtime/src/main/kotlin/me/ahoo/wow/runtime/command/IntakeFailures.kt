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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.kernel.AggregateOwnFailure
import me.ahoo.wow.kernel.DecideTimeoutException
import me.ahoo.wow.runtime.client.InProcessCommandClient
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.spi.transport.TransportUnavailableException

/**
 * Why [settlement] of the command [id] on [ref] fails the intake's handling: the problem of its result, with its code,
 * as a saga's derived command fails, so the subscription classifies it by the code (a store that is unavailable is
 * systemic and pauses the partition; a wait that ran out is backpressure), from the cause when it is known. The cause
 * is named by its class alone: the message is a caller's answer, which a parked reason keeps, and the cause's own
 * message may carry the values it failed on (#6796).
 */
internal fun failureOf(id: String, ref: AggregateRef, settlement: Settlement): WowProblemException {
    val error = settlement.committed.error
    val message = when {
        settlement.unprovenRejection ->
            "The command $id on $ref was refused before its aggregate's lane (${error?.code}): " +
                "whether it committed is unknown."

        settlement.committed.status == CommandResult.Status.UNKNOWN ->
            "The command $id on $ref ended with a status this node does not know: whether it committed is unknown."

        else ->
            "The command $id on $ref failed: ${error?.code} ${error?.message}" +
                settlement.cause?.let { " (${it.javaClass.name})" }.orEmpty()
    }
    return InProcessCommandClient.problemOf(settlement.committed, message, settlement.failure)
}

/**
 * Why [settlement] fails the intake's handling of its command: [failureOf], unless the command's decision ran past its
 * bound ([DecideTimeoutException.bounded]). That is the aggregate the intake handles hanging, its own failure
 * ([HungDecisionException]), as a handler's timeout is (#8467): retried within its budget and parked, counted toward
 * no pause. A decision a store's time limit or a query's ended stays counted, as a store that hangs hangs for every
 * aggregate (#8484).
 */
internal fun intakeFailureOf(id: String, ref: AggregateRef, settlement: Settlement): Exception {
    val failure = failureOf(id, ref, settlement)
    val hung = (settlement.cause as? DecideTimeoutException)?.bounded == true
    return if (hung) HungDecisionException(failure) else failure
}

/**
 * The command the intake ran hung: its decision ran past its bound ([problem], `wow.command.decide-timeout`).
 * An [AggregateOwnFailure], classified recoverable before any handler list or classifier.
 */
internal class HungDecisionException(val problem: WowProblemException) :
    RuntimeException(problem.message, problem),
    AggregateOwnFailure

/**
 * The intake could not write the receipt of the command [commandId] to [topic], the receipts topic of the context its
 * record names (`replyTo`), while the broker answers the node ([CommandIntake], #7804): the topic is [missing], or has
 * [too few partitions][tooFew] for the one the record names, as the node's admin describes it, or it does not take the
 * node's writes, refusing them or with a partition that takes none (no leader, too few replicas in sync), which the
 * admin does not tell apart. Only the commands that reply there meet
 * it, so it is that command's own failure, never an outage of the node's transport, and it counts toward no pause of
 * the partition however many aggregates meet it ([AggregateOwnFailure]): retried, then parked with a reason naming the
 * topic and what to do, create it, add partitions to it, or grant the node `Write` on it or wait until its partitions
 * take writes again, then retry the parked command, as its automatic retries do. [cause] is the send's failure, as the
 * transport gave it.
 */
internal class UndeliverableReceiptException(
    val topic: String,
    commandId: String,
    val missing: Boolean,
    cause: TransportUnavailableException,
    val tooFew: TooFewPartitions? = null,
) : RuntimeException(
    "The receipt of the command $commandId could not be written to $topic while the broker answers this node: " +
        when {
            missing -> "the topic is missing. Create it, then retry the parked command."

            tooFew != null ->
                "the topic has too few partitions, ${tooFew.partitions}, while the receipt goes to partition " +
                    "${tooFew.partition}. Give it at least as many as the log of the context that reads it, then " +
                    "retry the parked command."

            else ->
                "the topic does not take this node's writes. Grant the node Write on it, or wait until its " +
                    "partitions take writes again, then retry the parked command."
        },
    cause,
),
    AggregateOwnFailure

/** A receipts topic of [partitions] partitions, so without the [partition] a receipt goes to. */
internal class TooFewPartitions(val partitions: Int, val partition: Int)
