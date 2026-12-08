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

package me.ahoo.wow.spi.observation

import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.RepeatedWarnings
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.timer.Timer
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * One or several observers as one ([Observer.of]): each is told of every stage and event, in their order. An observation
 * of a stage is each observer's; its [Observation.context] is the first one's that has a context (a tracer's), so
 * one trace goes with the work. An observer only watches, so one that fails never fails the work nor keeps the
 * others from being told: whatever it throws but a fatal error ([Fatals.isFatal]), an [Error] included (#7537), and a
 * cancellation or an interrupt too: an observer is told outside any suspension, so a cancellation it throws is its own,
 * never its caller's, and an interrupt's flag is not put back on what is a shared dispatcher's thread. Its
 * observation's [Observation.context] is read under the same guard. Its failure is logged at WARNING, naming the
 * observer's class, the failure's class and the frame that threw, never a message or a value: the first at once, then
 * at most once a minute for each observer's class ([RepeatedWarnings]), with how many were held back since. Each
 * failure is also logged at DEBUG with the throwable in full, for an operator who turns that logger up.
 */
internal class CompositeObserver(
    private val observers: List<Observer>,
    private val warnings: RepeatedWarnings = RepeatedWarnings(),
) : Observer {

    override fun admitting(context: String, aggregate: String, command: String, trace: Map<String, String>) =
        each { it.admitting(context, aggregate, command, trace) }

    override fun executing(command: Command<*>, commandType: String) = each { it.executing(command, commandType) }

    override fun observed(event: ObservedEvent) {
        observers.forEach { observer -> guarded(observer, Unit) { observer.observed(event) } }
    }

    override fun deciding(command: Command<*>) = each { it.deciding(command) }

    override fun appending(stream: EventStreamRecord) = each { it.appending(stream) }

    override fun handling(
        group: CheckpointGroup,
        subscription: String,
        context: String,
        stream: EventStreamRecord,
        trace: Map<String, String>,
        topic: String?,
    ) = each { it.handling(group, subscription, context, stream, trace, topic) }

    override fun firing(timer: Timer) = each { it.firing(timer) }

    override fun resuming(trace: Map<String, String>): CoroutineContext = observers
        .map { observer -> guarded(observer, EmptyCoroutineContext) { observer.resuming(trace) } }
        .firstOrNull { it != EmptyCoroutineContext } ?: EmptyCoroutineContext

    override fun toString(): String = "CompositeObserver($observers)"

    /**
     * The observation of each observer for one stage, as one, each guarded as its observer is; [Observation.NONE]
     * when none observes it.
     */
    private inline fun each(start: (Observer) -> Observation): Observation {
        if (observers.size == 1) {
            val observer = observers[0]
            val observation = guarded(observer, Observation.NONE) { start(observer) }
            return if (observation === Observation.NONE) Observation.NONE else Guarded(observer, observation)
        }
        val started = observers.map { observer -> observer to guarded(observer, Observation.NONE) { start(observer) } }
            .filter { (_, observation) -> observation !== Observation.NONE }
        return when (started.size) {
            0 -> Observation.NONE
            1 -> started.single().let { (observer, observation) -> Guarded(observer, observation) }
            else -> Composite(started)
        }
    }

    private inline fun <T> guarded(observer: Observer, otherwise: T, block: () -> T): T = try {
        block()
    } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) { // An observer never fails the work.
        if (Fatals.isFatal(failure)) {
            throw failure
        }
        warn(observer, failure)
        otherwise
    }

    private fun warn(observer: Observer, failure: Throwable) {
        val type = observer.javaClass
        logger.log(System.Logger.Level.DEBUG, "The observer ${type.name} failed; the work goes on without it.", failure)
        val held = warnings.due(type) ?: return
        val frame = failure.stackTrace.firstOrNull()?.let { " at $it" }.orEmpty()
        val since = if (held > 0) " ($held more since the last warning)" else ""
        logger.log(
            System.Logger.Level.WARNING,
            "The observer ${type.name} failed with ${failure.javaClass.name}$frame; the work goes on without it$since."
        )
    }

    /** One stage's observation of one [observer], guarded as the observer is. */
    private inner class Guarded(private val observer: Observer, private val observation: Observation) : Observation {
        override val context: CoroutineContext get() = guarded(observer, EmptyCoroutineContext) { observation.context }

        override fun outcome(outcome: ObservedOutcome) = guarded(observer, Unit) { observation.outcome(outcome) }

        override fun failed(error: Throwable) = guarded(observer, Unit) { observation.failed(error) }

        override fun end() = guarded(observer, Unit) { observation.end() }
    }

    /** One stage's observations of several observers. */
    private inner class Composite(private val started: List<Pair<Observer, Observation>>) : Observation {
        override val context: CoroutineContext = started
            .map { (observer, observation) -> guarded(observer, EmptyCoroutineContext) { observation.context } }
            .firstOrNull { it != EmptyCoroutineContext } ?: EmptyCoroutineContext

        override fun outcome(outcome: ObservedOutcome) =
            started.forEach { (observer, observation) -> guarded(observer, Unit) { observation.outcome(outcome) } }

        override fun failed(error: Throwable) =
            started.forEach { (observer, observation) -> guarded(observer, Unit) { observation.failed(error) } }

        override fun end() = started.forEach { (observer, observation) ->
            guarded(
                observer,
                Unit
            ) { observation.end() }
        }
    }

    private companion object {
        val logger: System.Logger = System.getLogger(CompositeObserver::class.java.name)
    }
}
