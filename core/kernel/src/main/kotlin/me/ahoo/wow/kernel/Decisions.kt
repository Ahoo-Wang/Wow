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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.RejectedException
import me.ahoo.wow.api.lifecycle.AggregateDeleted
import me.ahoo.wow.api.lifecycle.AggregateRestored
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.lifecycle.OwnerTransferred
import me.ahoo.wow.api.lifecycle.RestoreAggregate
import me.ahoo.wow.api.lifecycle.SpaceTransferred
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.lifecycle.TransferSpace
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.call.DecidingCommand
import kotlin.coroutines.CoroutineContext

/**
 * How the [Kernel] calls the code of a decision ([decideAll]): the command's decide function, then its after hooks,
 * each checked against the events it declares. One marked `@Blocking` ([DecideFunction.Suspending.blocking]) runs on
 * [blocking], by default the node's virtual threads ([BlockingDispatcher]), with the command being decided kept on its
 * thread; every other one runs inline in the caller's coroutine.
 *
 * Each of them may refuse the command by throwing, as `DecideScope.reject` does ([ThrownRejections]): an after hook's
 * refusal is the command's rejection as a decide function's is, so the command commits none of the events decided
 * before it, and the attempt's compensations run.
 *
 * None of them returns a schedule event (`wow.schedule.ScheduleSet`, `ScheduleCancelled`), in a decision or in a
 * rejection: only the kernel commits one, from [DecideScope.schedule] and [DecideScope.cancelSchedule], which check the
 * rule and the command it stores, or from its own decide function of `SetSchedule` and `CancelSchedule`. One built by
 * hand fails the command as the model's bug ([UndeclaredEventException]), naming the call to use (#7670).
 *
 * A function that ends with a cancellation of its own while its caller still waits, a call it bounded with
 * `withTimeout` that did not answer in time, a statement a store stopped at its time limit, or a query that ran out of
 * its time, fails the command as a decision that did not finish in time ([DecideTimeoutException]); any other
 * cancellation of its own is a plain failure; only the caller's own cancellation goes through as a
 * cancellation. A `@Blocking` one runs interruptibly ([BlockingDispatcher.interruptible]): a cancellation, the
 * caller's or the decision's bound, interrupts its thread (#8484).
 */
internal class Decisions(private val blocking: CoroutineContext) {
    /**
     * The decision of [decider] on [state], its events followed by those of [model]'s after hooks, deciding the command
     * [deciding], whose element the caller's context holds; a `@Blocking` function also keeps it on its thread.
     */
    internal suspend fun <S : Any> decideAll(
        model: AggregateModel<S>,
        decider: DecideFunction<S>,
        scope: DecideScope,
        state: S,
        body: Any,
        deciding: DecidingCommand,
    ): Decision {
        val decision = decide(model, decider, scope, state, body, deciding)
        val decided = when (decision) {
            is Decision.Events -> decision.events
            Decision.NoOp -> emptyList()
            is Decision.Rejected -> return decision.also {
                rejectedWith(model, body, it.events, decider.produces, "decide function")
            }
        }
        foreignLifecycle(model, body, decided)
        // The kernel's own decide function of a schedule command returns one: a model decides neither `SetSchedule`
        // nor `CancelSchedule` itself (AggregateModelBuilder). Its after hooks are held to the rule as any are.
        if (body.javaClass !in KernelLifecycle.SCHEDULE_COMMANDS) {
            scheduledByHand(model, body, decided, "decide function", rejected = false)
        }
        declared(model, body, decided, decider.produces, "decide function")
        val afters = model.afterFunctions(body.javaClass)
        if (afters.isEmpty()) {
            return decision
        }
        val domain = ArrayList<Any>(decided)
        for (hook in afters) {
            val hooked = after(model, hook, scope, state, body, deciding)
            if (hooked is AfterResult.Refused) {
                rejectedWith(model, body, hooked.rejected.events, hook.produces, "after hook")
                return hooked.rejected
            }
            val events = (hooked as AfterResult.Appended).events
            scheduledByHand(model, body, events, "after hook", rejected = false)
            declared(model, body, events, hook.produces, "after hook")
            domain.addAll(events)
        }
        return if (domain.isEmpty()) Decision.NoOp else Decision.Events(domain)
    }

    /** What an after hook did: appended its [Appended.events], or refused the command ([Refused.rejected]). */
    private sealed interface AfterResult {
        class Appended(val events: List<Any>) : AfterResult

        class Refused(val rejected: Decision.Rejected) : AfterResult
    }

    /**
     * Fails, as the model's bug, when [command] is a lifecycle command whose decide function, which overrides the
     * kernel's to add domain rules, [decided] another lifecycle event than the command's own (a `DeleteAggregate` that
     * transfers the owner): the event would change what the command does not.
     */
    private fun foreignLifecycle(model: AggregateModel<*>, command: Any, decided: List<Any>) {
        val commandClass = command.javaClass
        val own = OWN_LIFECYCLE_EVENTS[commandClass] ?: return
        val foreign = decided.map { it.javaClass }.firstOrNull { it in LIFECYCLE_EVENTS && it != own } ?: return
        throw UndeclaredEventException(
            model.type,
            commandClass,
            foreign,
            "${model.type}'s decide function of ${commandClass.simpleName} decided ${foreign.simpleName}: a " +
                "lifecycle command's decide function decides its own ${own.simpleName}, the aggregate's own events, " +
                "NoOp or a rejection.",
        )
    }

    /**
     * [events], which a [function] of [model] produced for [command]; an [UndeclaredEventException] when one is not of
     * [produces], the events it declares. Not checked when they are unknown.
     */
    private fun declared(
        model: AggregateModel<*>,
        command: Any,
        events: List<Any>,
        produces: Set<Class<*>>?,
        function: String,
    ) {
        if (produces == null) return
        val undeclared = events.firstOrNull { it.javaClass !in produces } ?: return
        val commandClass = command.javaClass
        throw UndeclaredEventException(
            model.type,
            commandClass,
            undeclared.javaClass,
            "${model.type}'s $function of ${commandClass.simpleName} produced ${undeclared.javaClass.simpleName}, " +
                "which it does not declare: neither its return type nor its produces lists it.",
        )
    }

    /**
     * [events], those a rejection of [command] carries; an [UndeclaredEventException] when one is a lifecycle event,
     * or, when the function's [produces] is known, one it does not declare. A rejection's events record the refused
     * attempt: a lifecycle event among them would delete, restore or transfer the aggregate on a command the aggregate
     * refused, which only a decision of events may do; and the Manifest lists what a command can commit from its
     * `produces`, so an event a rejection carries is declared there as a decision's is. Replaying a log is unaffected:
     * events are sourced, never decided again.
     */
    private fun rejectedWith(
        model: AggregateModel<*>,
        command: Any,
        events: List<Any>,
        produces: Set<Class<*>>?,
        function: String,
    ) {
        val commandClass = command.javaClass
        events.firstOrNull { it.javaClass in LIFECYCLE_EVENTS }?.let { lifecycle ->
            throw UndeclaredEventException(
                model.type,
                commandClass,
                lifecycle.javaClass,
                "${model.type}'s $function of ${commandClass.simpleName} rejected it with " +
                    "${lifecycle.javaClass.simpleName}: a rejection's events are the aggregate's own, never a " +
                    "lifecycle event, which only a decision of events commits.",
            )
        }
        scheduledByHand(model, command, events, function, rejected = true)
        if (produces == null) return
        val undeclared = events.firstOrNull { it.javaClass !in produces } ?: return
        val event = undeclared.javaClass.simpleName
        throw UndeclaredEventException(
            model.type,
            commandClass,
            undeclared.javaClass,
            "${model.type}'s $function of ${commandClass.simpleName} rejected it with $event, which it does " +
                "not declare: a rejection's events are declared as a decision's are. Add it to the function's " +
                "@OnCommand(produces = [$event::class]).",
        )
    }

    /**
     * Fails, as the model's bug, when [events], which a [function] of [model] returned for [command], in a decision or
     * as a rejection's when [rejected], hold a schedule event built by hand, naming the decide scope's call to use.
     */
    private fun scheduledByHand(
        model: AggregateModel<*>,
        command: Any,
        events: List<Any>,
        function: String,
        rejected: Boolean,
    ) {
        val commandClass = command.javaClass
        val scheduled = events.firstOrNull { it.javaClass in SCHEDULE_EVENTS } ?: return
        val event = scheduled.javaClass.simpleName
        val returned = "${model.type}'s $function of ${commandClass.simpleName}"
        val (call, use) = if (scheduled is ScheduleSet) {
            "schedule" to "set the schedule with DecideScope.schedule(…), which checks its rule and its command."
        } else {
            "cancelSchedule" to "cancel the schedule with DecideScope.cancelSchedule(…)."
        }
        val message = if (rejected) {
            "$returned rejected it with $event: a rejection's events are the aggregate's own, never a schedule " +
                "event, which only the kernel commits for a decision of events (DecideScope.$call(…))."
        } else {
            "$returned produced $event, which only the kernel commits: $use"
        }
        throw UndeclaredEventException(model.type, commandClass, scheduled.javaClass, message)
    }

    /** The decision of [decider], a thrown refusal answered as a returned one ([ThrownRejections]). */
    private suspend fun <S : Any> decide(
        model: AggregateModel<S>,
        decider: DecideFunction<S>,
        scope: DecideScope,
        state: S,
        body: Any,
        deciding: DecidingCommand,
    ): Decision = rethrowFatal {
        try {
            when (decider) {
                is DecideFunction.Sync -> decider.decide(scope, state, body)
                is DecideFunction.Suspending -> if (decider.blocking) {
                    BlockingDispatcher.interruptible(blocking, deciding.onThread()) {
                        decider.decide(scope, state, body)
                    }
                } else {
                    decider.decide(scope, state, body)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancellationOf(cancelled, body, "decide function")
        } catch (@Suppress("TooGenericExceptionCaught") thrown: Exception) {
            Fatals.fatalIn(thrown)?.let { throw it }
            DecideTimeoutException.of(thrown, body.javaClass, "decide function")?.let { throw it }
            val handler = when (decider) {
                is DecideFunction.Sync -> decider.decide
                is DecideFunction.Suspending -> decider.decide
            }
            ThrownRejections.rejectionOf(thrown, handler.javaClass, model.stateType, body.javaClass)
                ?.let { Decision.Rejected(it, (thrown as? RejectedException)?.events.orEmpty()) }
                ?: throw thrown
        }
    }

    /** The events of the after hook [after], or its refusal, thrown as a decide function's is ([ThrownRejections]). */
    private suspend fun <S : Any> after(
        model: AggregateModel<S>,
        after: AfterFunction<S>,
        scope: DecideScope,
        state: S,
        body: Any,
        deciding: DecidingCommand,
    ): AfterResult = rethrowFatal {
        try {
            AfterResult.Appended(
                when (after) {
                    is AfterFunction.Sync -> after.after(scope, state, body)
                    is AfterFunction.Suspending -> if (after.blocking) {
                        BlockingDispatcher.interruptible(blocking, deciding.onThread()) {
                            after.after(scope, state, body)
                        }
                    } else {
                        after.after(scope, state, body)
                    }
                },
            )
        } catch (cancelled: CancellationException) {
            throw cancellationOf(cancelled, body, "after hook")
        } catch (@Suppress("TooGenericExceptionCaught") thrown: Exception) {
            Fatals.fatalIn(thrown)?.let { throw it }
            DecideTimeoutException.of(thrown, body.javaClass, "after hook")?.let { throw it }
            val handler = when (after) {
                is AfterFunction.Sync -> after.after
                is AfterFunction.Suspending -> after.after
            }
            ThrownRejections.rejectionOf(thrown, handler.javaClass, model.stateType, body.javaClass)
                ?.let { AfterResult.Refused(Decision.Rejected(it, (thrown as? RejectedException)?.events.orEmpty())) }
                ?: throw thrown
        }
    }

    private inline fun <T> rethrowFatal(block: () -> T): T = try {
        block()
    } catch (@Suppress("TooGenericExceptionCaught") error: Error) {
        throw Fatals.fatalIn(error) ?: error
    }

    /**
     * What [cancelled], ending the [function] of the command [body], is: the caller's cancellation, thrown on as it is,
     * when this coroutine is cancelled (by the function itself, say: [Preparation] tells the two apart once the
     * decision's scope ended); else one of the function's own: a call it bounded with `withTimeout`, a decision that did
     * not finish in time ([DecideTimeoutException.own]), or another, a plain failure of the command, never the caller's
     * cancellation.
     */
    private suspend fun cancellationOf(cancelled: CancellationException, body: Any, function: String): Throwable =
        Fatals.fatalIn(cancelled) ?: when {
            !currentCoroutineContext().isActive -> cancelled
            cancelled is TimeoutCancellationException -> DecideTimeoutException.own(body.javaClass, function, cancelled)
            // A cancellation of its own that is no timeout, a cancelled Deferred it awaited, say: a plain failure.
            else -> cancelledItself(cancelled, body, function)
        }

    internal companion object {
        private val LIFECYCLE_EVENTS: Set<Class<*>> = Lifecycle.EVENTS.values.toSet()

        /** Each lifecycle command's own event ([foreignLifecycle]). */
        private val OWN_LIFECYCLE_EVENTS: Map<Class<*>, Class<*>> = mapOf(
            DeleteAggregate::class.java to AggregateDeleted::class.java,
            RestoreAggregate::class.java to AggregateRestored::class.java,
            TransferOwner::class.java to OwnerTransferred::class.java,
            TransferSpace::class.java to SpaceTransferred::class.java,
        )

        /** The schedule events, which only the kernel commits ([scheduledByHand]). */
        private val SCHEDULE_EVENTS: Set<Class<*>> = Schedules.EVENTS.values.toSet()

        /**
         * The plain failure of the command [body] whose [function], or whole decision, [cancelled] ended while its
         * caller waits: a cancellation of its own, never the caller's.
         */
        fun cancelledItself(cancelled: CancellationException, body: Any, function: String): RuntimeException =
            RuntimeException(
                "The $function of ${body.javaClass.simpleName} was cancelled by a cancellation of its own while its " +
                    "caller waits: ${cancelled.message}.",
                cancelled,
            )
    }
}
