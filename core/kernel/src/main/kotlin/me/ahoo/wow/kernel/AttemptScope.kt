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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.api.id.Ids
import me.ahoo.wow.api.schedule.ScheduleCancelled
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.kernel.schedule.ScheduleSlots
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.wait.WaitContext
import tools.jackson.databind.node.ObjectNode
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One attempt's registrations. Allocates its lists only when a decide function registers something. */
internal class AttemptScope(
    override val command: Command<*>,
    override val ids: Ids,
    /** The time of this attempt on the node's clock: what its decision reads, and its stream's commit time. */
    override val now: Long,
    override val loaded: CachedState,
    private val reservations: KeyReservations?,
    private val wait: WaitContext?,
    /** The type name and JSON object of a command scheduled for a target. */
    private val encode: (AggregateRef, Any) -> Pair<String, ObjectNode>,
    /**
     * The node's clock: [now] unless the command declares when it occurred (`@OccurredAt`), whose time [now] is; when
     * the stream is actually written, recorded in its headers then ([me.ahoo.wow.spi.log.EventStreamRecord.WRITTEN_AT]).
     */
    val writtenAt: Long = now,
    /** Whether [now] is the time the command declares, not the clock's ([writtenAt]). */
    val declaresTime: Boolean = false,
) : DecideScope, KernelLifecycle.MetadataScope {
    private var compensations: ArrayDeque<suspend () -> Unit>? = null
    private var afterAppendActions: ArrayDeque<suspend () -> Unit>? = null
    private var settled = false

    /**
     * Whether the decide function registered an after-append action of its own ([afterAppend]), which may read the
     * state it decided on once the stream commits; the kernel's own (a reservation's) read none.
     */
    var readsAfterAppend = false
        private set
    private var results: MutableMap<String, Any>? = null

    /** The keys this attempt reserved, each with whether it still claims it: not once it released it again. */
    private var reserved: MutableMap<ReservationKey, Boolean>? = null
    private var released: MutableList<ReservationKey>? = null

    /** The keys this attempt releases ([release]), in the order it released them: none of those it reserved. */
    val releasedKeys: List<ReservationKey> get() = released.orEmpty()

    /** The hold this attempt reserves its keys by, once it reserves one: its own, which its commit names. */
    private var hold: ReservationHold? = null
    private var scheduled: LinkedHashMap<String, Any>? = null

    override fun schedule(key: String, rule: ScheduleRule, command: Any, target: AggregateRef) {
        if (settled) {
            throw Misuse.State("Cannot schedule a command after the attempt has settled.")
        }
        if (key.isBlank()) throw Misuse.Argument("A schedule needs a key.")
        ScheduleSlots.problemOf(key, rule)?.let { throw Misuse.Argument("$it ${ScheduleSlots.FROM_INPUT}") }
        val (type, body) = encode(target, command)
        changes().apply {
            remove(key)
            put(key, ScheduleSet(key, rule, target, type, body))
        }
    }

    override fun cancelSchedule(key: String) {
        if (settled) {
            throw Misuse.State("Cannot cancel a schedule after the attempt has settled.")
        }
        if (key.isBlank()) throw Misuse.Argument("A schedule needs a key.")
        changes().apply {
            // Only a schedule the aggregate keeps is cancelled: a key set earlier in this decision and not kept before
            // is undone, and a key it keeps no schedule of changes nothing, as the kernel's `CancelSchedule` is a no-op.
            remove(key)
            if (key in loaded.schedules) {
                put(key, ScheduleCancelled(key))
            }
        }
    }

    private fun changes() = scheduled ?: LinkedHashMap<String, Any>().also { scheduled = it }

    /** The schedule events of this decision, in the order their keys were last changed. */
    fun scheduleEvents(): List<Any> = scheduled?.values?.toList().orEmpty()

    override fun putResult(key: String, value: Any) {
        (results ?: LinkedHashMap<String, Any>().also { results = it })[key] = value
    }

    fun results(): Map<String, Any> = results ?: emptyMap()

    /**
     * What the append carries for delivery: the wait context when the caller waits beyond COMMITTED and the append's
     * [trace]; null when there is neither.
     */
    fun transport(trace: Map<String, String>): Transport? =
        if (wait == null && trace.isEmpty()) null else Transport(wait, trace)

    /**
     * The keys this attempt claims, by its hold, and those it releases: its stream's; null when there is neither. A key
     * it reserved and released again is neither: the commit leaves it as it was.
     */
    fun keyChanges(): KeyChanges? {
        val claimed = reserved?.filterValues { it }?.keys.orEmpty()
        return if (claimed.isEmpty() && releasedKeys.isEmpty()) {
            null
        } else {
            KeyChanges.of(claimed.toList(), releasedKeys.toList(), hold?.id.takeIf { claimed.isNotEmpty() })
        }
    }

    override suspend fun reserve(namespace: String, key: String, tenancy: ReservationTenancy): Boolean {
        if (settled) {
            throw Misuse.State("Cannot reserve a key after the attempt has settled.")
        }
        val keys = reservations ?: throw Misuse.State("Reserving a key needs a kernel with a ReservationStore.")
        val scope = scopeOf(namespace, tenancy)
        val reservation = ReservationKey(namespace, scope.digestOf(key), scope.isSystem)
        // Reserved by this attempt already, released since or not: its hold stands, and the decision claims the key.
        if (reserved?.replace(reservation, true) != null) {
            return true
        }
        // The attempt reserves by a hold of its own, so its compensation gives up its hold only, never another
        // attempt's of the same aggregate; the hold names the request, so that a taker can look its commit up, and the
        // version the attempt commits at, so that an earlier fact of the owner leaves the key to it (#8497).
        val hold = hold ?: holdOf(command, loaded.version + 1).also { hold = it }
        // The store's failures are the command's, never the caller's refusal, whatever exception they come as.
        if (!guarded(RESERVATIONS) { keys.reserve(scope, reservation, hold) }) return false
        // Every fact that claims a key names it, one the owner already holds too: a release by an older fact of the
        // owner whose fast path failed (A→B→A), which the reservation subscription replays, then never frees the key
        // this fact holds.
        (reserved ?: LinkedHashMap<ReservationKey, Boolean>().also { reserved = it })[reservation] = true
        // A release this decision made of the key before is taken back: it claims the key now.
        released?.remove(reservation)
        // The hold is given up when surely nothing is appended, or when the decision released the key again. A commit
        // that claims the key names it, and the reservation subscription confirms it from there.
        onAppendFailure { keys.abandon(scope, reservation.digest, hold) }
        onCommitted { if (reserved?.get(reservation) == false) keys.abandon(scope, reservation.digest, hold) }
        return true
    }

    override fun release(namespace: String, key: String, tenancy: ReservationTenancy) {
        if (settled) {
            throw Misuse.State("Cannot release a key after the attempt has settled.")
        }
        val keys = reservations ?: throw Misuse.State("Releasing a key needs a kernel with a ReservationStore.")
        val scope = scopeOf(namespace, tenancy)
        val reservation = ReservationKey(namespace, scope.digestOf(key), scope.isSystem)
        // A key this decision reserved is not released but left as it was before it: only the attempt's own hold goes,
        // so a key first taken here is free again, and one the aggregate holds by an earlier fact, confirmed or still
        // pending, stays that fact's. A rename whose two keys are one never frees the key it still claims (#10398).
        if (reserved?.replace(reservation, false) != null || released?.contains(reservation) == true) {
            return
        }
        (released ?: ArrayList<ReservationKey>().also { released = it }) += reservation
        // Not when the decision reserved the key after this call.
        onCommitted {
            if (reservation in releasedKeys) keys.release(scope, reservation.digest, command.ref, loaded.version + 1)
        }
    }

    /** Where a key this attempt names is unique, in which its text is digested: it goes no further than this attempt. */
    private fun scopeOf(namespace: String, tenancy: ReservationTenancy): ReservationScope =
        ReservationScope.of(command.ref.type, command.ref.tenantId, namespace, tenancy)

    override fun onAppendFailure(compensation: suspend () -> Unit) {
        (compensations ?: ArrayDeque<suspend () -> Unit>().also { compensations = it }).addLast(compensation)
    }

    /** A new id of the node's generators: UUIDv7 on a node, a new sequential id in the test DSL. */
    override fun attemptKey(): String = ids.next()

    override fun afterAppend(action: suspend () -> Unit) {
        readsAfterAppend = true
        onCommitted(action)
    }

    /** Registers [action] to run once this attempt's stream commits, with the decide function's [afterAppend]s. */
    private fun onCommitted(action: suspend () -> Unit) {
        (afterAppendActions ?: ArrayDeque<suspend () -> Unit>().also { afterAppendActions = it }).addLast(action)
    }

    /**
     * Runs the compensations, latest first (including any registered by a running compensation, #11164), each in its
     * own coroutine scope so a failing child launched on `currentCoroutineContext()` cannot cancel remaining
     * compensations (#11061); their failures join [cause] when there is one, else they are logged. They run whether or
     * not the attempt is cancelled: an attempt cancelled while deciding, say a saga's lane stopped by a handover, must
     * still undo what its decide functions did outside the log. A fatal error of the JVM one of them meets ([isFatal])
     * is thrown once they all ran (including hooks registered meanwhile), [cause] joining it: it is the node's, never a
     * failure to log and go on from.
     */
    suspend fun compensate(cause: Throwable? = null) {
        settled = true
        val registered = compensations ?: return
        var fatal: Throwable? = null
        withContext(NonCancellable) {
            while (registered.isNotEmpty()) {
                // Taken off before it runs: one it registers is then the latest, and runs next (#11164).
                val failure = isolatedFailure(registered.removeLast()) ?: continue
                if (isFatal(failure)) {
                    fatal = fatal ?: failure
                } else {
                    cause?.addSuppressed(failure) ?: logger.warn(failure) { "A compensation failed." }
                }
            }
        }
        fatal?.let { error ->
            cause?.takeIf { it !== error }?.let(error::addSuppressed)
            throw error
        }
    }

    /**
     * Runs the after-append actions uncancelled, in the order registered (including any registered by a running action,
     * #11164), each in its own coroutine scope so a failing child launched on `currentCoroutineContext()` cannot cancel
     * sibling hooks or fail the committed command (#11061): a failure of one is logged, the events being committed; a
     * fatal error of the JVM one meets ([isFatal]) is thrown once they all ran (including hooks registered meanwhile).
     */
    suspend fun afterAppend() {
        settled = true
        val registered = afterAppendActions ?: return
        var fatal: Throwable? = null
        withContext(NonCancellable) {
            while (registered.isNotEmpty()) {
                val failure = isolatedFailure(registered.removeFirst()) ?: continue
                if (isFatal(failure)) {
                    fatal = fatal ?: failure
                } else {
                    logger.warn(failure) { "An after-append action failed; the events are committed." }
                }
            }
        }
        fatal?.let { throw it }
    }
}

/** Whether [failure] is a fatal error of the JVM, the node's to handle rather than the attempt's ([Fatals.isFatal]). */
internal fun isFatal(failure: Throwable): Boolean = Fatals.isFatal(failure)

/** The kernel's logger: an attempt's warnings are the kernel's. */
private val logger = KotlinLogging.logger(Kernel::class.java.name)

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
     * An attempt of [command] on [loaded], at [now] (this kernel's time unless given), with [wait] and [encode]; at
     * [occurredAt] instead when the command declares it, written at [now] all the same ([AttemptScope.writtenAt]).
     */
    fun open(
        command: Command<*>,
        loaded: CachedState,
        wait: WaitContext?,
        encode: (AggregateRef, Any) -> Pair<String, ObjectNode>,
        now: Long = command.decidedAt ?: clock(),
        occurredAt: Long? = null,
    ): AttemptScope = AttemptScope(
        command,
        guardedIds,
        occurredAt ?: now,
        loaded,
        keys,
        wait,
        encode,
        writtenAt = now,
        declaresTime = occurredAt != null,
    )

    /**
     * An attempt as [open] opens it, at this kernel's time read once; none when [command] was sent for a slot that
     * time finds not yet due (the clock stepped back since the kernel waited for it), to be waited for again: an
     * attempt never decides, nor commits, before its slot's due time.
     */
    fun openDue(
        command: Command<*>,
        loaded: CachedState,
        wait: WaitContext?,
        encode: (AggregateRef, Any) -> Pair<String, ObjectNode>,
        occurredAt: Long?,
    ): AttemptScope? {
        val now = command.decidedAt ?: clock()
        val schedule = command.schedule
        return if (schedule != null && now < schedule.due) {
            null
        } else {
            open(
                command,
                loaded,
                wait,
                encode,
                now,
                occurredAt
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
private fun holdOf(command: Command<*>, version: Int): ReservationHold =
    ReservationHold(UUID.randomUUID().toString(), command.ref, command.requestId, command.assigned, version)

/** The ports a decide function reaches through its scope, as their failures name them. */
private const val RESERVATIONS = "reservation store"
private const val ID_GENERATORS = "id generator"
