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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.admittedSource
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.spi.observation.trace
import me.ahoo.wow.spi.transport.TopicAdmin
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import me.ahoo.wow.spi.transport.TransportUnavailableException
import me.ahoo.wow.spi.wait.WaitContext
import kotlin.coroutines.cancellation.CancellationException

/** The receipts the command intake of [context] sends to where a command's record says ([CommandIntake], 2). */
internal class IntakeReceipts(private val context: String, private val topics: SourceTopics) {
    private val producer: TopicProducer = requireNotNull(topics.producer) { "An intake sends receipts." }

    /**
     * Sends the success receipt of [wire], committed with [result], to where it says when it asks for one,
     * and waits for the broker.
     */
    suspend fun committed(wire: CommandWire, result: CommandResult, wait: WaitContext?) {
        val replyTo = wire.replyTo?.takeIf { it.committed } ?: return
        val receipt = CommandReceipt.Committed<Any>(
            commandId = wire.id,
            commandType = wire.type,
            ref = result.ref,
            version = checkNotNull(result.version) { "A committed command's result carries its version." },
            result = result,
            causation = wire.causation ?: Causation(wire.id, wire.id),
            executionId = replyTo.executionId(),
            operator = wire.operator,
            scope = wire.scope,
            headers = RequestFacts.propagatedOf(wire.headers),
            sourceAppendId = wire.admittedSource(),
        )
        // The receipt goes on in the trace the command was executed in.
        val trace = currentCoroutineContext().trace
        sendReceipt(wire, replyTo.context, CommandMessages.receipt(receipt, replyTo.partition, trace, wait))
    }

    /** Sends the receipt of [wire]'s rejection with [error] on [ref] to where it says, and waits for the broker. */
    suspend fun rejected(
        wire: CommandWire,
        error: ErrorInfo,
        wait: WaitContext?,
        version: Int? = null,
        ref: AggregateRef = wire.ref,
    ) {
        val replyTo = wire.replyTo
        if (replyTo == null) {
            // A business rejection is an outcome, not an incident: no INFO line per command.
            logger.debug { "Command ${wire.id} on $ref was rejected: ${error.code}." }
            return
        }
        val receipt = CommandReceipt.Rejected<Any>(
            commandId = wire.id,
            commandType = wire.type,
            ref = ref,
            error = error,
            causation = wire.causation ?: Causation(wire.id, wire.id),
            executionId = replyTo.executionId(),
            operator = wire.operator,
            scope = wire.scope,
            headers = RequestFacts.propagatedOf(wire.headers),
            version = version,
            sourceAppendId = wire.admittedSource(),
        )
        // The receipt goes on in the trace the command was executed in.
        val trace = currentCoroutineContext().trace
        sendReceipt(wire, replyTo.context, CommandMessages.receipt(receipt, replyTo.partition, trace, wait))
    }

    /**
     * Sends [receipt], of [wire]'s command, to the receipts topic of [replyTo], the context the command's record names,
     * and waits for the broker. A send the transport could not have acknowledged
     * ([TransportUnavailableException]) is told apart by whether the broker answers the node ([undeliverable]):
     *
     * - when it does not, the node's transport is out, which every command would meet: the failure is thrown as it is,
     *   and the partition pauses until the broker is back, parking nothing;
     * - when it does, the topic is missing, has too few partitions for the one the record names, refuses the node's
     *   writes, or has a partition that takes no writes (no leader, too few replicas in sync, a write that timed out),
     *   which only the commands that reply there meet (#7804): an [UndeliverableReceiptException], that command's own
     *   failure, retried and then parked with a reason naming the topic, while the partition's other aggregates go on,
     *   however many of them fail so.
     *
     * A receipt the transport refuses for good (a record past the broker's size, a topic name it does not take) parks
     * the command at once, as any [me.ahoo.wow.spi.transport.TransportRefusedException] does.
     */
    private suspend fun sendReceipt(wire: CommandWire, replyTo: String, receipt: TopicMessage) {
        val topic = topics.receiptsOf(replyTo)
        try {
            producer.send(topic, receipt)
        } catch (unavailable: TransportUnavailableException) {
            throw undeliverable(wire, topic, receipt.partition, unavailable)
        }
    }

    /**
     * What the failed send of [wire]'s receipt to [partition] of [topic] ([unavailable]) is, by asking the node's admin
     * ([SourceTopics.admin]): the send's failure as it is, an outage, when the admin does not describe the intake's own
     * command topic, which the node reads, or the node has none; else an [UndeliverableReceiptException], [topic]
     * [missing][UndeliverableReceiptException.missing] when the admin describes it as absent, or of
     * [too few partitions][UndeliverableReceiptException.tooFew] when it describes it as without [partition].
     */
    private suspend fun undeliverable(
        wire: CommandWire,
        topic: String,
        partition: Int,
        unavailable: TransportUnavailableException,
    ): Exception {
        val admin = topics.admin ?: return unavailable
        described(admin, topics.commandsOf(context)) ?: return unavailable
        val found = described(admin, topic)
        val missing = found?.containsKey(topic) == false
        val tooFew = found?.get(topic)?.takeIf { it <= partition }?.let { TooFewPartitions(it, partition) }
        return UndeliverableReceiptException(topic, wire.id, missing, unavailable, tooFew)
    }

    /**
     * What [admin] describes of [topic]: its partitions when it exists, an empty map when it does not, null when the
     * admin fails, whatever its failure. Its own cancellation, the attempt's timeout among them, goes on.
     */
    private suspend fun described(admin: TopicAdmin, topic: String): Map<String, Int>? = try {
        admin.partitions(setOf(topic))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
        null
    }

    private companion object {
        /** The intake's: its lines are the intake's own, whichever class writes them. */
        val logger = KotlinLogging.logger(CommandIntake::class.java.name)
    }
}
