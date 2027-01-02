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
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.lifecycle.AggregateDeleted
import me.ahoo.wow.api.lifecycle.AggregateRestored
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.lifecycle.OwnerTransferred
import me.ahoo.wow.api.lifecycle.RestoreAggregate
import me.ahoo.wow.api.lifecycle.SpaceTransferred
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.lifecycle.TransferSpace
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.CancelSchedule
import me.ahoo.wow.api.schedule.ScheduleCancelled
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.kernel.schedule.ScheduledCommands
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds

/**
 * The kernel's side of the lifecycle commands and of the schedule system commands: their
 * decide functions, which read the aggregate's metadata rather than its state, and how their events evolve that
 * metadata. The events leave the user's state as it is unless the model declares an evolve function for them.
 *
 * `wow.schedule.SetSchedule` sets the schedule of its key on the aggregate it is sent to, which must exist and must decide the
 * command type it names: a name it does not know is rejected as [FrameworkCodes.COMMAND_UNHANDLED] when the
 * schedule is set, not found when it fires, which may be months later for a cron. So the aggregate has the class of every
 * command it stores a schedule of, reads the command into it as its timer will, and stores what the class reads of that
 * object, each value as Wow's JSON writes it ([ScheduledCommands.set]): one that does not read, or cannot be written, is
 * rejected as [FrameworkCodes.COMMAND_MALFORMED]; one that holds a write-only value that is not null, which its stored
 * command would lose, or a value the two writings do not pair, or whose stored command its class does not read back,
 * as [FrameworkCodes.COMMAND_INVALID]; all when the schedule is set.
 * `wow.schedule.CancelSchedule` cancels it on a live or deleted aggregate, a no-op when the aggregate keeps no schedule
 * of that key.
 *
 * Neither returns its event: each records its change in the attempt's scope ([MetadataScope.set],
 * [MetadataScope.cancelSchedule]), as `DecideScope.schedule` and `DecideScope.cancelSchedule` do. So an after hook of it
 * that changes the same key replaces its change, and a stream holds at most one schedule event of a key, after its
 * other events.
 */
internal object KernelLifecycle {
    /** Every lifecycle command, enabled on a model unless it says otherwise. */
    val COMMANDS: Set<Class<*>> = SystemCommandGroups.Group.LIFECYCLE.commands.values.toSet()

    /** The schedule system commands, which every model decides. */
    val SCHEDULE_COMMANDS: Set<Class<*>> = SystemCommandGroups.Group.SCHEDULE.commands.values.toSet()

    /**
     * The stored names of the lifecycle events Wow no longer has, which every model retires ([AggregateModel.isRetired]):
     * a log a released version wrote still holds them, so an aggregate loads, replays and is read past them, its
     * version counting their streams. `TagsApplied` went with the tags, which the state's access attributes replace.
     */
    val RETIRED_EVENTS: Set<String> = setOf("${Lifecycle.NAMESPACE}.TagsApplied")

    /**
     * The kernel's decide function for the lifecycle or schedule command [commandType].
     * [classOf] gives the class of the command type the aggregate decides of a name or an alias, which a schedule
     * names; null when it decides none.
     */
    fun <S : Any> decider(
        commandType: Class<*>,
        classOf: (String) -> Class<*>?,
    ): DecideFunction<S> {
        require(commandType in SystemCommandGroups.DECIDED_BY_EVERY_AGGREGATE) {
            "${commandType.name} is not a lifecycle command."
        }
        return DecideFunction.Sync(Creation.NONE, onDeleted = commandType == CancelSchedule::class.java) { _, body ->
            decide(this as MetadataScope, body, command.ref, classOf)
        }
    }

    /**
     * The system name of [type], a command a model of the framework decides
     * ([SystemCommandGroups.DECIDED_BY_A_SYSTEM_MODEL]: the jobs' only the built-in job aggregate takes, the rebuild's
     * only the built-in rebuild aggregate) or one of their groups' events, or null when it is none of them.
     */
    fun systemNameOf(type: Class<*>): String? =
        SystemCommandGroups.DECIDED_BY_A_SYSTEM_MODEL.nameOf(type) ?: SYSTEM_EVENT_NAMES[type]

    /**
     * Whether [name] is in the system namespace, which only the commands a model of the framework decides
     * ([SystemCommandGroups.DECIDED_BY_A_SYSTEM_MODEL]) and their groups' events take, the retired lifecycle ones too.
     */
    fun isSystemName(name: String): Boolean =
        name.startsWith("${Lifecycle.NAMESPACE}.") || name in SystemCommandGroups.DECIDED_BY_A_SYSTEM_MODEL ||
            name in SYSTEM_EVENTS

    /**
     * Records in [scope] the schedule [body] sets on [ref], or rejects it ([ScheduledCommands.set]): the aggregate
     * decides no command type of its name ([classOf]), its rule cannot run, or its command does not read as the class,
     * cannot be written, or holds what its stored command would lose. Each is the sender's: nothing is stored.
     */
    private fun scheduled(
        scope: MetadataScope,
        body: SetSchedule,
        ref: AggregateRef,
        classOf: (String) -> Class<*>?,
    ): Decision =
        when (val stored = ScheduledCommands.set(WowJson.mapper, ref.type, body) { _, name -> classOf(name) }) {
            is ScheduledCommands.Stored -> {
                scope.set(ScheduleSet(body.key, body.rule, ref, body.commandType, stored.body))
                Decision.NoOp
            }
            is ScheduledCommands.Refused -> Decision.Rejected(Rejection(stored.code, stored.message))
        }

    /** Records in [scope] the cancellation of the schedule [body] names, when the aggregate keeps it. */
    private fun cancelled(scope: MetadataScope, body: CancelSchedule): Decision {
        if (body.key in scope.loaded.schedules) scope.cancelSchedule(body.key)
        return Decision.NoOp
    }

    /** The events of the groups of [SystemCommandGroups.DECIDED_BY_A_SYSTEM_MODEL], by their system names. */
    private val SYSTEM_EVENTS: Map<String, Class<*>> =
        Lifecycle.EVENTS + Schedules.EVENTS + ScheduleJobs.EVENTS + SnapshotRebuilds.EVENTS

    private val SYSTEM_EVENT_NAMES: Map<Class<*>, String> = SYSTEM_EVENTS.entries.associate { (name, type) -> type to name }

    /**
     * Decides lifecycle or schedule command [body] on the metadata of the state [scope] loaded. A command that would
     * change nothing is a no-op; one to a deleted aggregate never gets here unless it restores it or cancels a schedule
     * ([CancelSchedule]). A `SetSchedule` whose command type the aggregate does not decide ([classOf]), or whose
     * command it cannot store, is rejected ([scheduled]). A schedule command that changes a schedule is a [Decision.NoOp]
     * too: its change is recorded in [scope], which the stream's schedule events come from.
     */
    fun decide(
        scope: MetadataScope,
        body: Any,
        ref: AggregateRef,
        classOf: (String) -> Class<*>?,
    ): Decision = when (body) {
        is SetSchedule -> scheduled(scope, body, ref, classOf)
        is CancelSchedule -> cancelled(scope, body)
        is DeleteAggregate -> Decision.events(AggregateDeleted())
        is RestoreAggregate -> if (scope.loaded.deleted) Decision.events(AggregateRestored()) else Decision.NoOp
        is TransferOwner ->
            changeOrNoOp(scope.loaded.scope.ownerId == body.ownerId) { OwnerTransferred(body.ownerId) }
        is TransferSpace ->
            changeOrNoOp(scope.loaded.scope.spaceId == body.spaceId) { SpaceTransferred(body.spaceId) }
        else -> throw IllegalArgumentException("${body.javaClass.name} is not a lifecycle command.")
    }

    /**
     * [metadata] after [event]: only the lifecycle and schedule events change it. [decided] is the model whose decision
     * of the command [body] holds [event], null when the log is replayed: one whose owner is fixed fails the command on
     * [OwnerTransferred] ([refuseOwnerTransfer]). Checked in the event's own branch, so a decision
     * without the event, and a model whose owner is not fixed, pay nothing for it.
     */
    fun evolve(
        metadata: Metadata,
        event: Any,
        decided: AggregateModel<*>? = null,
        body: Any = Unit,
    ): Metadata = when (event) {
        // Deleting cancels the aggregate's schedules; restoring does not bring them back.
        is AggregateDeleted -> metadata.copy(deleted = true, schedules = emptyMap())
        is ScheduleSet -> metadata.copy(schedules = metadata.schedules - event.key + (event.key to event.rule))
        is ScheduleCancelled -> metadata.copy(schedules = metadata.schedules - event.key)
        is AggregateRestored -> metadata.copy(deleted = false)
        is OwnerTransferred -> {
            decided?.let { refuseOwnerTransfer(it, body) }
            metadata.copy(scope = metadata.scope.copy(ownerId = event.ownerId))
        }
        is SpaceTransferred -> metadata.copy(scope = metadata.scope.copy(spaceId = event.spaceId))
        else -> metadata
    }

    /**
     * [events], a decision's, without the lifecycle events that change nothing, folded in the list's order over the
     * aggregate's metadata before them ([before]): `AggregateDeleted` on an aggregate already deleted,
     * `AggregateRestored` on one that is not, `OwnerTransferred` to the owner it has, `SpaceTransferred` to its space.
     * No schedule event is among them: [Decisions] refuses one a decision returns, and those the attempt's scope
     * recorded are appended after what is kept here. Each is judged on the metadata the events before it left,
     * so `[AggregateDeleted, AggregateRestored]` on a live aggregate keeps both, and `[AggregateRestored,
     * AggregateDeleted]` keeps the deletion alone. An event that records no change is no event, whichever path produced
     * it: the answer the kernel's own lifecycle commands give (a NoOp), so a decision left with no event appends nothing
     * and is answered as unchanged, its reservations given up as any unchanged decision's are. An event left out is never
     * appended: no subscription, snapshot or wait ever sees it, and the model's own evolve function of it does not run.
     *
     * An `OwnerTransferred` of [decided], a model whose owner is fixed, fails the command [body] whether or not it
     * changes anything ([refuseOwnerTransfer]): the event is a bug of the model, never left out in
     * silence.
     *
     * The same list when nothing is left out. A decision with no lifecycle event pays one type test per
     * event and nothing else: [before] is read only at the first such event, and nothing is allocated or evolved.
     * Inlined so that [before] is no lambda object on the decide path.
     */
    inline fun changing(
        events: List<Any>,
        decided: AggregateModel<*>,
        body: Any,
        before: () -> Metadata,
    ): List<Any> {
        var current: Metadata? = null
        var kept: MutableList<Any>? = null
        // By index: an iterator would be an object per decision, and a decision's list is short.
        for (index in events.indices) {
            val event = events[index]
            if (!isMetadataEvent(event)) {
                kept?.add(event)
                continue
            }
            if (event is OwnerTransferred) refuseOwnerTransfer(decided, body)
            val metadata = current ?: before()
            if (changesNothing(metadata, event)) {
                if (kept == null) kept = ArrayList(events.subList(0, index))
                current = metadata
            } else {
                kept?.add(event)
                current = evolve(metadata, event)
            }
        }
        return kept ?: events
    }

    /**
     * Whether [event], one a decision returned, changes the aggregate's metadata ([evolve]): a lifecycle event. The
     * schedule events change it too, but no decision returns one ([changing]).
     */
    fun isMetadataEvent(event: Any): Boolean =
        event is AggregateDeleted || event is AggregateRestored || event is OwnerTransferred ||
            event is SpaceTransferred

    /** Whether the lifecycle event [event] ([isMetadataEvent]) would leave [metadata] as it is. */
    fun changesNothing(metadata: Metadata, event: Any): Boolean = when (event) {
        is AggregateDeleted -> metadata.deleted
        is AggregateRestored -> !metadata.deleted
        is OwnerTransferred -> metadata.scope.ownerId == event.ownerId
        is SpaceTransferred -> metadata.scope.spaceId == event.spaceId
        else -> false
    }

    private inline fun changeOrNoOp(unchanged: Boolean, event: () -> Any): Decision =
        if (unchanged) Decision.NoOp else Decision.events(event())

    /**
     * Fails the command [body], whose decision of [decided] holds [OwnerTransferred], when that aggregate's owner is
     * fixed: a bug of the model, whichever function produced the event ([UndeclaredEventException]). The kernel asks
     * only for a decision that holds the event, never when it replays the log.
     */
    fun refuseOwnerTransfer(decided: AggregateModel<*>, body: Any) {
        val fixed = decided.fixedOwner ?: return
        val command = body.javaClass
        throw UndeclaredEventException(
            decided.type,
            command,
            OwnerTransferred::class.java,
            "$fixed, so its decision of ${command.simpleName} may not produce OwnerTransferred; it committed nothing.",
        )
    }

    /**
     * Fails the command [body] when its decision of [decided] deletes the aggregate ([events], once [changing] folded
     * out what changes nothing, end deleted) and releases keys ([released]), while the kernel's own function restores
     * that aggregate ([AggregateModel.restoresWithoutItsCode]): `RestoreAggregate` runs no code of the model, so it
     * would restore the aggregate without the keys, which another aggregate may meanwhile hold. A bug of the model
     * ([UndeclaredEventException]), found by the first decision that makes it: the aggregate restores itself by a
     * command of its own, `@OnCommand(onDeleted = true)`, which reserves the keys again or, by choice, none.
     */
    fun refuseKeylessRestore(decided: AggregateModel<*>, body: Any, events: List<Any>, released: List<ReservationKey>) {
        if (released.isEmpty() || !decided.restoresWithoutItsCode) return
        val deletes = events.lastOrNull { it is AggregateDeleted || it is AggregateRestored } is AggregateDeleted
        if (!deletes) return
        val command = body.javaClass
        // The namespaces alone: the kernel knows a key by its digest, which tells the model's author nothing.
        val namespaces = released.distinctBy { it.namespace to it.system }
            .joinToString { it.namespace + if (it.system) " (across tenants)" else "" }
        throw UndeclaredEventException(
            decided.type,
            command,
            AggregateDeleted::class.java,
            "${decided.type} handles the built-in RestoreAggregate, which restores it without running its code, so " +
                "its decision of ${command.simpleName} may not produce AggregateDeleted while it releases keys of " +
                "$namespaces: " +
                "restored, the aggregate would not hold them. Leave RestoreAggregate out of " +
                "@AggregateRoot(lifecycle) and restore it by a command of its own, @OnCommand(onDeleted = true), " +
                "that reserves them again; it committed nothing.",
        )
    }

    /** The kernel-maintained metadata of an aggregate besides its version. */
    data class Metadata(
        val scope: Scope,
        val deleted: Boolean,
        val schedules: Map<String, ScheduleRule> = emptyMap(),
    )

    /**
     * What the kernel's decide functions see beside the command: the committed state they decide on, and where they
     * record the schedules they change, the last change of each key being the one its stream commits.
     */
    interface MetadataScope {
        val loaded: CachedState

        /** Records [event], whose rule and stored command are checked already, as the last change of its key. */
        fun set(event: ScheduleSet)

        /** Cancels the schedule [key], as `DecideScope.cancelSchedule` does. */
        fun cancelSchedule(key: String)
    }
}
