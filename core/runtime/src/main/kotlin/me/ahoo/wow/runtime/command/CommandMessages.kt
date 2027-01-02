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

import com.fasterxml.jackson.annotation.JsonInclude
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.UnknownFormatException
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.transport.Envelope
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.EnvelopeKind
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.wait.WaitContext

/**
 * The messages of the command and receipts topics, each an [Envelope]:
 *
 * - **Command** ([EnvelopeKind.COMMAND]): `id` is the command id, `type` its full type name (`ctx.agg.Command`),
 *   `payload` its wire form ([CommandWire], with `replyTo` when a saga sent it), `transport` its wait context, if any.
 *   Keyed by the aggregate ref ([laneOf]: a creation that names no aggregate by its request); its partition is the one
 *   the log's partitioner gives that ref among the topic's partitions, which are the target context's log partitions.
 * - **Receipt** ([EnvelopeKind.COMMAND_RECEIPT]): `id` is the rejected command's id, the one a reader deduplicates by,
 *   `type` its type, `payload` the rejection as the saga's `@OnRejected` handler takes it, `{outcome, commandId,
 *   commandType, ref, error, causation, executionId, operator, scope, headers, version}` (`outcome` is `"rejected"`,
 *   `headers` the command's request facts that propagate, `version` the version of `ref` the rejection answered, null
 *   when none did), without the command's body. Keyed by the ref of the commit the saga handled, in the partition the
 *   command's `replyTo` names, the one the saga's own log gives that ref, so the receipts of one saga aggregate keep
 *   their order, also once the receipts topic gains partitions. A success receipt, the same kind and id, carries the
 *   commit instead: `{outcome, commandId, commandType, ref, version, result, causation, executionId, operator, scope,
 *   headers}` (`outcome` is `"committed"`), its `result` the command's [CommandResult] at its `committed` hop, no
 *   state. Either also carries the `sourceAppendId` the command was admitted with, left out when it has none. Missing
 *   or unknown `outcome` values fail decoding with [UnknownFormatException].
 *
 * Bodies and payloads are read and written with the cluster channel's lenient mapper ([ClusterCodec]): unknown fields
 * are ignored, and numbers keep their exact value.
 */
@InternalWowApi
object CommandMessages {
    private val mapper = ClusterCodec.mapper

    /**
     * The message of [wire] for a command topic of [partitions] partitions, the count of the log of the context that
     * reads it: keyed by the ref it is run by ([laneOf]), in the partition the log's partitioner gives that same ref,
     * carrying [wait] and the propagation fields of its [trace].
     */
    fun command(
        wire: CommandWire,
        partitions: Int,
        wait: WaitContext? = null,
        trace: Map<String, String> = emptyMap(),
    ): TopicMessage {
        val envelope = Envelope(
            kind = EnvelopeKind.COMMAND,
            id = wire.id,
            type = wire.type,
            payload = mapper.valueToTree(wire),
            transport = transportOf(wait, trace),
        )
        return EnvelopeCodec.placed(laneOf(wire), envelope, partitions)
    }

    /**
     * The aggregate a command's message is keyed, partitioned and run by: its ref, unless the command
     * names no aggregate yet ([AggregateRef.isAssigned]), whose id the target's intake assigns. Such a command goes
     * by a ref of its own request, `(none)/<requestId>`, so unassigned commands of one type and tenant spread over
     * the partitions and lanes, and a park holds up only the request that failed: the copies of one request keep to
     * one lane, and a command without an id is ordered with no other (a producer that wants the order of an
     * owner-id aggregate writes the owner's id in `ref`). No aggregate id admission takes holds a `/`
     * ([me.ahoo.wow.kernel.AggregateIds.UNCARRIED]), so such a lane is never a named aggregate's, whatever the request
     * id: neither waits behind the other, nor is parked, retried or skipped with it.
     */
    internal fun laneOf(wire: CommandWire): AggregateRef = wire.ref.takeIf { it.isAssigned }
        ?: wire.ref.type.ref(wire.ref.tenantId, "${AggregateRef.UNASSIGNED}/${wire.requestId}")

    /** The command [envelope] holds. */
    fun commandOf(envelope: Envelope): CommandWire {
        require(envelope.kind == EnvelopeKind.COMMAND) { "A ${envelope.kind} envelope holds no command." }
        return mapper.treeToValue(envelope.payload, CommandWire::class.java)
    }

    /**
     * The receipt of [rejected] in [partition], the one its command's `replyTo` names, carrying the propagation fields
     * of its [trace] and the [wait] of the command it answers past its commit, if any.
     */
    fun receipt(
        rejected: CommandReceipt.Rejected<*>,
        partition: Int,
        trace: Map<String, String> = emptyMap(),
        wait: WaitContext? = null,
    ): TopicMessage {
        val envelope = Envelope(
            kind = EnvelopeKind.COMMAND_RECEIPT,
            id = rejected.commandId,
            type = rejected.commandType,
            payload = mapper.valueToTree(
                RejectedWire(
                    OUTCOME_REJECTED,
                    rejected.commandId,
                    rejected.commandType,
                    rejected.ref,
                    rejected.error,
                    rejected.causation,
                    rejected.executionId,
                    rejected.operator,
                    rejected.scope,
                    rejected.headers,
                    rejected.version,
                    rejected.sourceAppendId,
                ),
            ),
            transport = transportOf(wait, trace),
        )
        return receiptMessage(rejected.executionId, partition, envelope)
    }

    /**
     * The success receipt of [committed] in [partition]: `id` is the command's id, as a rejection's, and `payload`
     * `{outcome, commandId, commandType, ref, version, result, causation, executionId, operator, scope, headers}`
     * (`outcome = "committed"`), without the state, carrying the propagation fields of its [trace] and, in its
     * transport, the [wait] of the command it answers past its commit: the rest of the chain, whose next hop is the
     * saga's `@OnCommitted` handler.
     */
    fun receipt(
        committed: CommandReceipt.Committed<*>,
        partition: Int,
        trace: Map<String, String> = emptyMap(),
        wait: WaitContext? = null,
    ): TopicMessage {
        val envelope = Envelope(
            kind = EnvelopeKind.COMMAND_RECEIPT,
            id = committed.commandId,
            type = committed.commandType,
            payload = mapper.valueToTree(
                CommittedWire(
                    OUTCOME_COMMITTED,
                    committed.commandId,
                    committed.commandType,
                    committed.ref,
                    committed.version,
                    committed.result,
                    committed.causation,
                    committed.executionId,
                    committed.operator,
                    committed.scope,
                    committed.headers,
                    committed.sourceAppendId,
                ),
            ),
            transport = transportOf(wait, trace),
        )
        return receiptMessage(committed.executionId, partition, envelope)
    }

    /**
     * The message of the receipt [envelope] to [execution], keyed by the commit's aggregate, in [partition] as it is:
     * only the sender knows the count of the log it is placed by.
     */
    private fun receiptMessage(execution: ExecutionId, partition: Int, envelope: Envelope): TopicMessage =
        TopicMessage.of(
            execution.ref.toString(),
            EnvelopeCodec.encode(envelope),
            partition,
            EnvelopeCodec.headers(envelope),
        )

    /**
     * What the receipt [envelope] holds, dispatched by its required explicit `outcome` (`committed` or `rejected`).
     * Missing, non-string, or unknown `outcome` values fail with [UnknownFormatException].
     */
    fun receiptOf(envelope: Envelope): Any {
        require(envelope.kind == EnvelopeKind.COMMAND_RECEIPT) { "A ${envelope.kind} envelope holds no receipt." }
        return when (val outcome = requireOutcome(envelope)) {
            OUTCOME_COMMITTED -> committedOf(envelope)
            OUTCOME_REJECTED -> rejectedOf(envelope)
            else -> throw UnknownFormatException("Unknown receipt outcome '$outcome'.")
        }
    }

    private fun requireOutcome(envelope: Envelope): String {
        val outcome = envelope.payload.get(OUTCOME)
            ?: throw UnknownFormatException("Receipt payload is missing required '$OUTCOME' field.")
        if (!outcome.isString) {
            throw UnknownFormatException("Receipt '$OUTCOME' must be a string.")
        }
        return outcome.stringValue()
    }

    private fun requireOutcome(envelope: Envelope, expected: String) {
        val outcome = requireOutcome(envelope)
        if (outcome != expected) {
            throw UnknownFormatException("Expected receipt outcome '$expected', got '$outcome'.")
        }
    }

    /** The transport of a message: [wait] and [trace]; null when it has neither. */
    private fun transportOf(wait: WaitContext?, trace: Map<String, String>): Transport? =
        if (wait == null && trace.isEmpty()) null else Transport(wait = wait, trace = trace)

    /** The rejection the receipt [envelope] holds. */
    fun rejectedOf(envelope: Envelope): CommandReceipt.Rejected<Any> {
        require(envelope.kind == EnvelopeKind.COMMAND_RECEIPT) { "A ${envelope.kind} envelope holds no receipt." }
        requireOutcome(envelope, OUTCOME_REJECTED)
        val wire = mapper.treeToValue(envelope.payload, RejectedWire::class.java)
        return CommandReceipt.Rejected(
            wire.commandId,
            wire.commandType,
            wire.ref,
            wire.error,
            wire.causation,
            wire.executionId,
            wire.operator,
            wire.scope,
            wire.headers,
            wire.version,
            wire.sourceAppendId,
        )
    }

    /** The commit the success receipt [envelope] holds. */
    fun committedOf(envelope: Envelope): CommandReceipt.Committed<Any> {
        require(envelope.kind == EnvelopeKind.COMMAND_RECEIPT) { "A ${envelope.kind} envelope holds no receipt." }
        requireOutcome(envelope, OUTCOME_COMMITTED)
        envelope.payload.get(RESULT)?.get(FORMAT)?.takeIf { it.isIntegralNumber }?.longValue()?.let { format ->
            if (format != CommandResult.FORMAT.toLong()) {
                throw UnknownFormatException(
                    "A command result is of format $format; this node reads format ${CommandResult.FORMAT}.",
                )
            }
        }
        val wire = mapper.treeToValue(envelope.payload, CommittedWire::class.java)
        if (wire.result.format != CommandResult.FORMAT) {
            throw UnknownFormatException(
                "A command result is of format ${wire.result.format}; this node reads format ${CommandResult.FORMAT}.",
            )
        }
        return CommandReceipt.Committed(
            wire.commandId,
            wire.commandType,
            wire.ref,
            wire.version,
            wire.result,
            wire.causation,
            wire.executionId,
            wire.operator,
            wire.scope,
            wire.headers,
            wire.sourceAppendId,
        )
    }

    private const val RESULT = "result"
    private const val FORMAT = "format"
    private const val OUTCOME = "outcome"
    private const val OUTCOME_COMMITTED = "committed"
    private const val OUTCOME_REJECTED = "rejected"

    private data class RejectedWire(
        val outcome: String = OUTCOME_REJECTED,
        val commandId: String,
        val commandType: String,
        val ref: AggregateRef,
        val error: ErrorInfo,
        val causation: Causation,
        val executionId: ExecutionId,
        val operator: Operator? = null,
        val scope: Scope = Scope.NONE,
        val headers: Map<String, String> = emptyMap(),
        val version: Int? = null,
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val sourceAppendId: String? = null,
    )

    private data class CommittedWire(
        val outcome: String = OUTCOME_COMMITTED,
        val commandId: String,
        val commandType: String,
        val ref: AggregateRef,
        val version: Int,
        val result: CommandResult,
        val causation: Causation,
        val executionId: ExecutionId,
        val operator: Operator? = null,
        val scope: Scope = Scope.NONE,
        val headers: Map<String, String> = emptyMap(),
        @get:JsonInclude(JsonInclude.Include.NON_NULL)
        val sourceAppendId: String? = null,
    )
}
