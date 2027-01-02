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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.id.Ids
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.wait.WaitContext
import tools.jackson.databind.node.ObjectNode
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * How the [Kernel] opens an attempt's scope ([open]): its ids, from [ids] ([DecideScope.ids]: the node's generators,
 * fixed ids in the test DSL), its time on [clock], its reservations, and how it stores the commands its decide
 * functions schedule ([encoder]).
 */
internal class AttemptScopes(
    ids: Ids,
    private val clock: () -> Long,
    reservations: ReservationStore?,
    log: EventLog,
    options: KernelOptions,
    private val commandTypes: CommandTypes,
    private val codec: EventCodec,
    private val observer: Observer = Observer.NONE,
) {
    /** How the attempts take keys: one for every attempt. */
    private val keys = reservations?.let { KeyReservations(it, log, clock, options.reservationTtl) }

    /**
     * The node's id generators as a decision takes them ([DecideScope.ids], [AttemptScope.attemptKey]): a generator's
     * failure is the command's, never the caller's refusal ([guarded]). One for every attempt.
     */
    private val guardedIds: Ids = GuardedIds(ids)

    private val encoders = ConcurrentHashMap<AggregateModel<*>, (AggregateRef, Any) -> Pair<String, ObjectNode>>()

    /** How the attempts of a command of [model] store the commands they schedule: cached once per model. */
    fun encoder(model: AggregateModel<*>): (AggregateRef, Any) -> Pair<String, ObjectNode> =
        encoders[model] ?: encoders.computeIfAbsent(model, ::createEncoder)

    private fun createEncoder(model: AggregateModel<*>): (AggregateRef, Any) -> Pair<String, ObjectNode> =
        { target: AggregateRef, body: Any -> scheduledCommand(model, target, body) }

    /**
     * An attempt of [command] on [loaded], written at [writtenAt] (this kernel's real clock unless given), with [wait]
     * and [encode]: its decision reads [occurredAt] when declared, else [Command.decidedAt] when set, else [writtenAt];
     * its persisted commit time stays [occurredAt] (when declared) or [writtenAt] ([AttemptScope.commitTime]).
     */
    fun open(
        command: Command<*>,
        loaded: CachedState,
        wait: WaitContext?,
        encode: (AggregateRef, Any) -> Pair<String, ObjectNode>,
        writtenAt: Long = clock(),
        occurredAt: Long? = null,
        commandType: String = command.body.javaClass.simpleName,
    ): AttemptScope = AttemptScope(
        command,
        guardedIds,
        occurredAt ?: command.decidedAt ?: writtenAt,
        loaded,
        keys,
        wait,
        encode,
        writtenAt = writtenAt,
        declaresTime = occurredAt != null,
        commandType = commandType,
        observer = observer,
        snapshotResult = codec::resultValue,
    )

    /**
     * An attempt as [open] opens it, at this kernel's time read once; none when [command] was sent for a slot that
     * its effective decision time ([Command.decidedAt] or the clock) finds not yet due (the clock stepped back since
     * the kernel waited for it), to be waited for again: an attempt never decides before its slot's due time (and
     * never commits before it unless [Command.decidedAt] overrides decision time).
     */
    fun openDue(
        command: Command<*>,
        loaded: CachedState,
        wait: WaitContext?,
        encode: (AggregateRef, Any) -> Pair<String, ObjectNode>,
        occurredAt: Long?,
        commandType: String = command.body.javaClass.simpleName,
    ): AttemptScope? {
        val writtenAt = clock()
        val decisionNow = command.decidedAt ?: writtenAt
        val schedule = command.schedule
        return if (schedule != null && decisionNow < schedule.due) {
            null
        } else {
            open(
                command,
                loaded,
                wait,
                encode,
                writtenAt,
                occurredAt,
                commandType,
            )
        }
    }

    /**
     * The type name and JSON object of [body], a command [model]'s aggregate schedules for [target]: the
     * model names its own commands, [commandTypes] those of other aggregate types. A body that holds its aggregate's
     * id (`@AggregateId`) names [target]'s.
     */
    private fun scheduledCommand(model: AggregateModel<*>, target: AggregateRef, body: Any): Pair<String, ObjectNode> {
        val own = target.type == model.type
        val type = typeOf(model, target, body, own)
        val inBody = if (own) model.aggregateIdOf(body) else commandTypes.aggregateIdOf(target.type, body)
        if (inBody != null && inBody != target.id) {
            throw Misuse.Argument(
                "${model.type} schedules ${body.javaClass.name} for $target, but its body names the aggregate $inBody.",
            )
        }
        val classOf: (AggregateType, String) -> Class<*>? = if (own) {
            { _, name -> model.findCommandType(name)?.type }
        } else {
            commandTypes::classOf
        }
        return type to codec.commandBody(target.type, type, body, classOf)
    }

    /**
     * The type name of [body], a command [model]'s aggregate schedules for [target], of [model]'s own aggregate type
     * when [own]: the code's mistake ([Misuse.Argument]) when no model of the service or its peers decides it.
     */
    private fun typeOf(model: AggregateModel<*>, target: AggregateRef, body: Any, own: Boolean): String {
        val name = if (own) {
            model.findCommandType(body.javaClass)?.name
        } else {
            commandTypes.nameOf(target.type, body.javaClass)
        }
        return name ?: throw Misuse.Argument(
            "${model.type} schedules ${body.javaClass.name} for $target, " +
                if (own) "a command it does not decide." else "a command no Manifest of the service or its peers names.",
        )
    }
}

/** This wait context when its caller waits beyond COMMITTED: then it goes with the append. */
internal fun WaitContext?.beyondCommitted(): WaitContext? = this?.afterCommitted()?.takeIf { it.remaining.isNotEmpty() }

/** [ids] whose failures a refusal would be taken for are a failure of the id generators ([guarded]). */
@OptIn(InternalWowApi::class)
private class GuardedIds(private val ids: Ids) : Ids {
    override fun next(): String = guarded(ID_GENERATORS) { ids.next() }

    override fun next(type: AggregateType): String = guarded(ID_GENERATORS) { ids.next(type) }
}

/** A new hold of [command]'s keys, for an attempt whose stream commits at [version], if at all. */
internal fun holdOf(command: Command<*>, version: Int): ReservationHold =
    ReservationHold(UUID.randomUUID().toString(), command.ref, command.requestId, version, command.sourceAppendId)

/** The ports a decide function reaches through its scope, as their failures name them. */
internal const val RESERVATIONS = "reservation store"
private const val ID_GENERATORS = "id generator"
