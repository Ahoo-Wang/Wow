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

package me.ahoo.wow.runtime.ledger

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.ApplyParkedRetrySpec
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.LedgerCommand
import me.ahoo.wow.api.ledger.LedgerResolution
import me.ahoo.wow.api.ledger.MarkParkedRecoverable
import me.ahoo.wow.api.ledger.RetryParked
import me.ahoo.wow.api.ledger.SkipParked
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ParkedView
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import tools.jackson.core.JacksonException
import kotlin.time.Duration

/**
 * Runs the ledger's system commands (`wow.ledger.*`) that arrive on a context's command topic, sent by
 * the ops context for an entry of this service: the runtime runs them on the node's [parked] entries, not the kernel.
 *
 * Each is authorized by its source: it is taken only when the ops context's saga derived
 * it, a command with a causation whose reply goes to [opsContext] (`wow.ops.publish.context`, `ops` by default),
 * where that saga takes the rejections of the commands it sends. The operator is not authorized here: the ops service
 * authorized them when they asked, and their roles do not travel with the command. A command from any
 * other source is refused ([FrameworkCodes.AUTH_FORBIDDEN]); that, an unknown ledger command and a body that does not
 * read are rejections, which the intake answers as it answers any, its receipt going back to the sender, so the ops
 * entry records a refusal of its own action.
 *
 * Retry and Skip act at once when this node owns the entry's partition, a retry only once the partition is read up to
 * where the aggregate is parked, else leave a request for its owner ([ParkedOps.retry], [ParkedOps.skip]); marking an
 * entry recoverable and applying a retry spec write the ledger.
 * Whatever came of it is published at once, by the node's [LedgerPublisher]: the entry as it now stands, or that the
 * parking the command names is resolved, also when it was not parked any more, so the ops view of an entry it missed the
 * resolution of catches up.
 */
internal class LedgerCommands(
    private val parked: ParkedOps,
    private val opsContext: String = Ledger.OPS_CONTEXT,
    private val publisher: () -> LedgerPublisher? = { null },
) {
    /** Runs [wire], a ledger command; the error of its rejection, or null when it ran. */
    suspend fun execute(wire: CommandWire): ErrorInfo? {
        val type = Ledger.COMMANDS[wire.type]
            ?: return ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, "${wire.type} is not a ledger command.")
        val command = try {
            // A request is read strictly: an unknown value, such as a recoverable mark, is refused, never taken for
            // `unknown` as a reader older than its writer takes it.
            WowJson.mapper.treeToValue(wire.body, type)
        } catch (malformed: JacksonException) {
            return ErrorInfo(
                FrameworkCodes.COMMAND_MALFORMED,
                "The ${wire.type} ${wire.id} does not read: ${FailureReasons.DEFAULT.reasonOf(malformed)}",
            )
        }
        // The command topic it came through is the subscription's context's (Ledger.targetOf).
        val subscription: SubscriptionId
        val ref = try {
            subscription = SubscriptionId(wire.ref.type.context, command.subscription)
            command.toRef()
        } catch (invalid: IllegalArgumentException) {
            return ErrorInfo(
                FrameworkCodes.COMMAND_MALFORMED,
                "The ${wire.type} ${wire.id} names no aggregate: ${invalid.message}"
            )
        }
        val replyTo = wire.replyTo
        if (wire.causation == null || replyTo?.context != opsContext) {
            logger.warn {
                "Refused the ${wire.type} ${wire.id} on $ref: it comes from ${replyTo?.context ?: "no saga"}, " +
                    "not the $opsContext saga; if the ops service runs as another context, make that the ops " +
                    "publication context."
            }
            return ErrorInfo(
                FrameworkCodes.AUTH_FORBIDDEN,
                "${wire.type} is taken from the $opsContext context's saga alone.",
            )
        }
        // The scans leave the entry to the action, which publishes what came of it.
        // Correlate parked answers by the ops Parked commit version (`replyTo.version`), never blank even if wire.id is.
        val action = Action(subscription, ref, wire.id, command.parkingId, replyTo.version.toString())
        val publisher = publisher() ?: return run(command, action)
        return publisher.acting(subscription, ref) { run(command, action) }
    }

    /**
     * An operator's action, the command [id] (requested at ops commit version [answering]), on [subscription]'s entry
     * of [ref], on its parking [parkingId] alone: what its outcome is published under ([LedgerPublisher.parked]'s and
     * [LedgerPublisher.resolved]'s `answering`).
     */
    private class Action(
        val subscription: SubscriptionId,
        val ref: AggregateRef,
        val id: String,
        val parkingId: String,
        val answering: String,
    )

    private suspend fun run(command: LedgerCommand, action: Action): ErrorInfo? {
        val subscription = action.subscription
        val ref = action.ref
        val parkingId = action.parkingId
        return when (command) {
            is RetryParked ->
                settled(command, action, parked.retry(subscription, ref, parkingId), LedgerResolution.RETRIED)

            is SkipParked ->
                settled(command, action, parked.skip(subscription, ref, parkingId), LedgerResolution.SKIPPED)

            is MarkParkedRecoverable ->
                changed(command, action, parked.markRecoverable(subscription, ref, command.recoverable, parkingId))

            is ApplyParkedRetrySpec -> {
                val current = parked.get(subscription, ref)
                if (current == null) {
                    publish(action, null)
                    return null
                }
                val spec = try {
                    specOf(command, current.spec)
                } catch (invalid: IllegalArgumentException) {
                    return ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, invalid.message ?: "Not a retry spec.")
                }
                changed(command, action, parked.applyRetrySpec(subscription, ref, spec, parkingId))
            }
        }
    }

    /**
     * What came of an operator's change by [command], the [action]: published as [view] when it applied; refused as
     * stale when the entry holds another parking ([ParkedOps.missed]); else published as not parked.
     */
    private suspend fun changed(command: LedgerCommand, action: Action, view: ParkedView?): ErrorInfo? {
        if (view == null && parked.missed(action.subscription, action.ref, action.parkingId) == ParkedOps.Outcome.STALE) {
            return stale(command, action)
        }
        publish(action, view)
        return null
    }

    /**
     * The refusal of [command], the [action], that names a parking other than the one the entry holds
     * ([ParkedOps.Outcome.STALE]): sent for an entry that was resolved and parked again since, as a command delivered
     * again, or an operator's action on what the console showed a while ago, would act on events nobody looked at.
     * Publishes the entry as it now stands, so ops refreshes to the newer parking immediately (#10711); one resolved
     * just now is published as not parked.
     */
    private suspend fun stale(command: LedgerCommand, action: Action): ErrorInfo {
        val latest = parked.get(action.subscription, action.ref)
        publish(action, latest)
        logger.warn { "Refused the stale ${command.javaClass.simpleName} of ${command.subscription} on ${command.toRef()}." }
        val entry = "The entry of ${command.subscription} on ${command.toRef()}"
        val held = latest?.entry?.parkingId
        return ErrorInfo(
            FrameworkCodes.LEDGER_STALE,
            if (held == null) {
                "$entry held another parking than ${action.parkingId}, resolved since: nothing is parked to act on."
            } else {
                "$entry holds the parking $held, not ${action.parkingId}: it was resolved and parked again since; read " +
                    "it again before acting on it."
            },
        )
    }

    /**
     * What came of a retry or a skip by [command], the [action], whose [outcome] it was: refused as stale; or published,
     * as [resolved] when it resolved the parking it names, as not parked when that was resolved already, so ops resolves
     * that one and not a later one it holds, or else as the entry now stands.
     */
    private suspend fun settled(
        command: LedgerCommand,
        action: Action,
        outcome: ParkedOps.Outcome,
        resolved: String,
    ): ErrorInfo? {
        if (outcome == ParkedOps.Outcome.STALE) {
            return stale(command, action)
        }
        logger.info { "Ledger command on ${action.ref} by ${action.subscription}: $outcome." }
        when (outcome) {
            ParkedOps.Outcome.RESOLVED -> publishResolved(action, resolved)
            ParkedOps.Outcome.NOT_PARKED -> publishResolved(action, LedgerResolution.NOT_PARKED)
            // A retry of its own that resolved it meanwhile left it to this action to publish: it is not parked then.
            else -> publish(action, parked.get(action.subscription, action.ref))
        }
        return null
    }

    /** Publishes what [action] left: the entry as [view] has it, or, null, that the parking it names is not parked. */
    private suspend fun publish(action: Action, view: ParkedView?) {
        if (view == null) {
            publishResolved(action, LedgerResolution.NOT_PARKED)
        } else {
            publisher()?.parked(view, action.answering)
        }
    }

    /** Publishes that the parking [action] names came to [outcome]. */
    private suspend fun publishResolved(action: Action, outcome: String) {
        val token = action.id.ifBlank { action.answering }
        publisher()?.resolved(action.subscription, action.ref, outcome, action.parkingId, answering = token)
    }

    private companion object {
        private val logger = KotlinLogging.logger {}

        /** The spec [command] gives, each member it leaves out [current]'s. */
        fun specOf(command: ApplyParkedRetrySpec, current: ParkedRetrySpec): ParkedRetrySpec = ParkedRetrySpec(
            maxRetries = command.maxRetries ?: current.maxRetries,
            initialBackoff = command.initialBackoff?.let { durationOf("initialBackoff", it) } ?: current.initialBackoff,
            claimTtl = command.claimTtl?.let { durationOf("claimTtl", it) } ?: current.claimTtl,
        )

        private fun durationOf(name: String, value: String): Duration =
            requireNotNull(Duration.parseOrNull(value.trim())) { "$name is a duration (PT3M, 3m): '$value'." }
    }
}
