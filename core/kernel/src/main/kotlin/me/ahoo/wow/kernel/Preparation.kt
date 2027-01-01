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

package me.ahoo.wow.kernel

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.call.DecidingCommand
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.log.AppendIds
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.observe
import tools.jackson.core.JacksonException
import java.util.concurrent.ConcurrentHashMap

/**
 * How the [Kernel] turns a decision on a loaded state into what it commits ([prepare]): the stream to append and the
 * state after it, or the answer to a decision that appends nothing.
 *
 * [KernelOptions.verifyDecidePurity] makes the kernel fail a command whose decide function or after hook changed the state: with
 * mutable state nothing else stops that, and a change that bypasses events silently drifts from the log. The
 * test DSL turns it on; it costs two serializations of the state per command. A fresh state (version 0) with a
 * `lateinit` property still unassigned cannot be written, and is not checked: the creation event's sourcing assigns
 * it, and no state is written before that.
 */
internal class Preparation(
    private val codec: EventCodec,
    private val observer: Observer,
    private val options: KernelOptions,
    private val decisions: Decisions,
    private val accessEpochs: (AggregateType) -> Int = { 0 },
) {
    /**
     * [state] as decide receives it, for the purity check; null when it is fresh ([version] 0) and cannot be written
     * because a `lateinit` property is still unassigned, which the creation event's sourcing assigns. Any other failure
     * to write it fails the command.
     */
    private fun purityBaseline(state: Any, version: Int): String? = try {
        codec.stateText(state)
    } catch (failure: JacksonException) {
        val unassigned = causesOf(failure).any { it is UninitializedPropertyAccessException }
        if (version == 0 && unassigned) null else throw failure
    }

    /**
     * Decides, runs the after hooks and evolves: either an outcome needing no append, or the stream to append.
     * [deciding] is the execution's, every attempt's: the commands a client sends while deciding take request ids
     * derived from the command's, the same in every attempt, and a call decided again must be the same call. [bound] is
     * the slot the decision runs in, null for a pure one alone ([bounded]).
     *
     * The decision is observed ([Observer.deciding]) and its observation ended once it returns or fails. A batch's
     * decision of a command ([trial], [Batching]) is kept only when it appends a stream: its observation is ended once
     * the stream is prepared, and dropped otherwise, its rejection not observed, as the command is decided again and
     * observed there.
     */
    internal suspend fun <S : Any> prepare(
        model: AggregateModel<S>,
        decider: DecideFunction<S>,
        scope: AttemptScope,
        loaded: CachedState,
        command: Command<*>,
        commandType: String,
        reach: CommandReach,
        deciding: DecidingCommand,
        bound: DecideSlot? = null,
        trial: Boolean = false,
    ): Prepared {
        // A creation's declared time (`@OccurredAt`) is its commit's: never one the node's clock has not reached.
        unwritable(command, scope)?.let { return Prepared.Done(it) }
        @Suppress("UNCHECKED_CAST") // The ref names the aggregate type, so the loaded state is this model's.
        val state = loaded.state as S
        val version = loaded.version
        val before = if (options.verifyDecidePurity) purityBaseline(state, version) else null
        deciding.nextAttempt()
        val observation = observer.deciding(command)
        val decision = if (trial) {
            observation.within {
                withContext(deciding) { decisions.decideAll(model, decider, scope, state, command.body, deciding) }
            }
        } else {
            observation.observe {
                bounded(bound, command, deciding) {
                    decisions.decideAll(model, decider, scope, state, command.body, deciding)
                }
            }
        }
        // The decision and its child coroutines have ended: fix what the stream carries before anything reads it.
        scope.seal()
        // Checked for every decision, a rejection that writes nothing included: its state is cached again as it is.
        if (before != null) {
            check(codec.stateText(state) == before) {
                "Deciding ${command.body.javaClass.name} changed the state of ${command.ref}: only events may change it."
            }
        }
        rejectedUnwritten(decision, model, commandType, version, command, trial)?.let { return it }
        // A rejection's events are committed as any are, the rejection recorded on their stream.
        val rejection = (decision as? Decision.Rejected)?.let {
            RejectionCodes.qualified(it.rejection, model.type, commandType)
        }
        // A lifecycle event that changes nothing is no event ([KernelLifecycle.changing]). A rejection carries none
        // ([Decisions] refuses one that does), so only a decision of events loses any here.
        val domain = KernelLifecycle.changing(decision.events, model, command.body) {
            metadataBefore(model, loaded, command)
        }
        // A rejection releases nothing ([appended]) and deletes nothing ([Decisions]).
        if (rejection == null) KernelLifecycle.refuseKeylessRestore(model, command.body, domain, scope.releasedKeys)
        // A rejection commits its own events alone: what the refused decision scheduled is not.
        val events = combinedEvents(domain, rejection, scope)
        if (events.isEmpty()) {
            return Prepared.Done(CommandOutcome.Unchanged(version))
        }
        check(domain.isNotEmpty() || version > 0) {
            "${command.ref} does not exist: a decision that only schedules needs an aggregate that exists."
        }
        return appended(model, scope, loaded, command, commandType, events, rejection, reach).also {
            if (trial && it is Prepared.Append) observation.end()
        }
    }

    private fun combinedEvents(domain: List<Any>, rejection: Rejection?, scope: AttemptScope): List<Any> {
        if (rejection != null) {
            return domain
        }
        val schedules = scope.scheduleEvents()
        return if (schedules.isEmpty()) domain else domain + schedules
    }

    /**
     * The decision [decide] makes of [command], [deciding] in its context: in [bound], ended by the lane's watch once it
     * runs past it, the command then failing with nothing appended (#8484). A pure one, which is given none, launches
     * nothing and is not watched.
     *
     * The coroutines a decision launches on its context are part of it, bounded or not (#11165): it ends once they
     * ended, and one that fails fails the command with that failure as it was thrown, a fatal error of any of them
     * first. The caller's own cancellation comes before what the decision, or one of them, made of it. A decision that
     * cancels its own context fails its command: that never passes for the caller's cancellation ([Decisions]).
     */
    private suspend inline fun bounded(
        bound: DecideSlot?,
        command: Command<*>,
        deciding: DecidingCommand,
        crossinline decide: suspend () -> Decision,
    ): Decision {
        if (bound == null) return withContext(deciding) { decide() }
        return try {
            AttemptWatch.watched(bound, bound.nanos, deciding) { decide() }
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw Decisions.cancelledItself(cancelled, command.body, "decision")
        } ?: throw DecideTimeoutException.bound(command.body.javaClass, bound.timeout)
    }

    /**
     * The headers of the stream of [command]: its own, its [rejection]'s when it carries one, and when it was actually
     * written ([EventStreamRecord.WRITTEN_AT]) when its commit's time is the one it declares.
     */
    private fun headersOf(command: Command<*>, rejection: Rejection?, writtenAt: Long?): Map<String, String> {
        val headers = rejection?.let { command.headers + EventStreamRecord.rejectionHeaders(it) } ?: command.headers
        return writtenAt?.let { headers + (EventStreamRecord.WRITTEN_AT to it.toString()) } ?: headers
    }

    /**
     * The stream [command] appends with [decided] (a rejection's when [rejection] is not null) on [loaded], as its
     * attempt [scope] decided it, and the state after it; refused ([Prepared.Done.evolved]) when it leaves the
     * aggregate out of its caller's reach ([leaves]), checked once the events evolved the state, on the attributes the
     * stream records.
     *
     * A stream on a state that lacks a field of its events ([CachedState.whole]) records no attributes when [model]
     * declares any: those derived here still decide this command, but a node that knows the field may derive others, and
     * a stream's attributes are stamped over the aggregate's whole history. It is left as a stream appended without
     * them is, for a node that computes the whole state to stamp.
     *
     * The events are encoded as the decision returned them, before they evolve the state: an evolve function may keep
     * a mutable value of its event in the state, which the next event changes, and the log records the decision, so
     * that a replay rebuilds the state the command left. They evolve it as their records give them back, and it is
     * cached as its snapshot would ([EventCodec.settledEvents], [EventCodec.settledState]).
     *
     * Each stream made here names an append of its own ([EventStreamRecord.appendId]), so a command decided again,
     * after a conflict or out of a batch, never takes the stream of an earlier decision for its own.
     */
    private fun <S : Any> appended(
        model: AggregateModel<S>,
        scope: AttemptScope,
        loaded: CachedState,
        command: Command<*>,
        commandType: String,
        decided: List<Any>,
        rejection: Rejection?,
        reach: CommandReach,
    ): Prepared {
        val version = loaded.version
        val events = codec.settledEvents(model, decided)
        // The stream's physical commit time: `@OccurredAt` when declared, else the node's real clock (`writtenAt`),
        // even when an operational trigger (`command.decidedAt`) overrode `DecideScope.now` (#11369).
        val commitTime = scope.commitTime

        @Suppress("UNCHECKED_CAST") // The ref names the aggregate type, so the loaded state is this model's.
        val state = loaded.state as S
        val metadata = metadataAfter(model, loaded, command, events)
        // Read before the events evolve the state, which may change it in place, and them with it.
        val before = if (reach.governed) loaded.declared(model) else emptyMap()
        val records = when (events.size) {
            1 -> listOf(codec.encode(model, events[0]))
            else -> events.map { codec.encode(model, it) }
        }
        val evolved = codec.settledState(
            model,
            evolveDecided(model, state, events, command, commandType, version + 1, commitTime, metadata.scope),
        )
        val declared = model.accessOf(evolved)
        leaves(command, reach, version, metadata.scope, before, declared)?.let {
            return Prepared.Done(it, evolved = true)
        }
        // Owner and space alone change only by events every node knows: they are written whatever the state lacks.
        val attributed = loaded.whole || model.accessAttributes.isEmpty()
        val stream = EventStreamRecord(
            ref = command.ref,
            version = version + 1,
            commandId = command.id,
            requestId = command.requestId,
            commandType = commandType,
            commitTime = commitTime,
            events = records,
            scope = metadata.scope,
            causation = command.causation,
            headers = headersOf(command, rejection, scope.writtenAt.takeIf { scope.declaresTime }),
            operator = command.operator,
            access = if (attributed) AccessValues.ofStream(codec.stored(declared), metadata.scope) else null,
            // The attributes after this commit are of its own version, until a later change stamps them.
            accessVersion = if (attributed) version + 1 else null,
            // A refused decision's reservations are given up and its releases undone: its stream names no key.
            keyChanges = if (rejection == null) scope.keyChanges() else null,
            accessEpoch = if (attributed) accessEpochs(model.type) else 0,
            appendId = AppendIds.next(),
            sourceAppendId = command.sourceAppendId,
        )
        val after = loaded.with(evolved, stream.version, metadata)
        after.access = declared
        if (stream.version == 1) {
            after.first = FirstCommit.of(stream)
        }
        return Prepared.Append(stream, after)
    }

    /**
     * [state] evolved by [events], decided on [command] and committed at [version] and [commitTime] in [scope]: an
     * evolve function that reads its commit reads it as the log will record it, so a rebuild reads the same.
     */
    private fun <S : Any> evolveDecided(
        model: AggregateModel<S>,
        state: S,
        events: List<Any>,
        command: Command<*>,
        commandType: String,
        version: Int,
        commitTime: Long,
        scope: Scope,
    ): S {
        val commit = if (model.readsCommits) {
            model.commitOf(
                command.ref,
                version,
                commitTime,
                command.id,
                command.requestId,
                commandType,
                scope,
                command.operator,
                events,
            )
        } else {
            null
        }
        var current = state
        for (i in events.indices) {
            current = model.evolve(current, events[i], commit)
        }
        return current
    }

    /**
     * The aggregate's metadata after [command] commits [events] on [loaded]. Its scope: a command that
     * creates the aggregate gives it the caller's scope ([createdIn]); every other command carries the aggregate's
     * scope forward, and only the lifecycle events of transferring the owner or the space change it. Its deleted mark
     * changes only by its lifecycle events too. A model whose owner is fixed fails [command] on a transfer of it,
     * before the events evolve the state ([KernelLifecycle.refuseOwnerTransfer]).
     */
    private fun metadataAfter(
        model: AggregateModel<*>,
        loaded: CachedState,
        command: Command<*>,
        events: List<Any>,
    ): KernelLifecycle.Metadata {
        var metadata = metadataBefore(model, loaded, command)
        for (i in events.indices) {
            metadata = KernelLifecycle.evolve(metadata, events[i], model, command.body)
        }
        return metadata
    }

    /** The aggregate's metadata [command]'s events start from: [loaded]'s, in the caller's scope when it creates it. */
    private fun metadataBefore(
        model: AggregateModel<*>,
        loaded: CachedState,
        command: Command<*>,
    ): KernelLifecycle.Metadata = if (loaded.version == 0) {
        loaded.metadata.copy(scope = createdIn(model, command))
    } else {
        loaded.metadata
    }

    /**
     * The answer to [decision] when it is a rejection that writes nothing: one without events, at the [version] the
     * decision saw, or one of a creation, whose aggregate does not exist ([creationRejectedWithEvents]); null
     * otherwise. A local code is named by the deciding command's aggregate type from here on.
     *
     * The rejection is observed and logged ([Observer.rejected]), unless it is a batch's decision ([trial]): the batch
     * hands the command back, to be decided again, and the decision that answers it observes it, once.
     */
    private fun rejectedUnwritten(
        decision: Decision,
        model: AggregateModel<*>,
        commandType: String,
        version: Int,
        command: Command<*>,
        trial: Boolean,
    ): Prepared.Done? {
        if (decision !is Decision.Rejected || decision.events.isNotEmpty() && version > 0) return null
        val rejection = RejectionCodes.qualified(decision.rejection, model.type, commandType)
        if (!trial) observer.rejected(model.type, commandType, rejection, command, withEvents = false)
        val outcome = CommandOutcome.Rejected(
            rejection,
            version.takeIf { it > 0 },
            droppedEvents = decision.events.size
        )
        if (outcome.droppedEvents > 0) creationRejectedWithEvents(commandType)
        return Prepared.Done(outcome)
    }

    /** The command types whose creation was rejected with events, warned about once each. */
    private val creationRejections: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * A creation of [commandType] rejected with events: its aggregate does not exist, so nothing is written and the
     * events are dropped ([CommandOutcome.Rejected.droppedEvents]), which the test DSL refuses; warned about once per
     * command type.
     */
    private fun creationRejectedWithEvents(commandType: String) {
        if (creationRejections.add(commandType)) {
            logger.warn {
                "A creation of $commandType was rejected with events: its aggregate does not exist, so they are " +
                    "dropped and nothing is written. Reject it without events."
            }
        }
    }
}

internal sealed interface Prepared {
    /**
     * An outcome that appends nothing; [evolved] when it is a refusal once the decision's events evolved the
     * state ([leaves]), which may have changed it in place.
     */
    class Done(val outcome: CommandOutcome, val evolved: Boolean = false) : Prepared

    class Append(val stream: EventStreamRecord, val evolved: CachedState) : Prepared
}

/** The domain events this decision commits: none for a no-op, a rejection's own with it. */
private val Decision.events: List<Any>
    get() = when (this) {
        is Decision.Events -> events
        Decision.NoOp -> emptyList()
        is Decision.Rejected -> events
    }

private val logger = KotlinLogging.logger(Kernel::class.java.name)
