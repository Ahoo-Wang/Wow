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

package me.ahoo.wow.runtime.timer

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.schedule.ScheduleCancelled
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.kernel.schedule.ScheduleSlots
import me.ahoo.wow.kernel.schedule.UnreadableScheduleRuleException
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerStore
import tools.jackson.core.JacksonException

/**
 * The built-in `timers` subscription of one bounded [context]: writes the timers the context's
 * aggregates schedule into its [store], from the system events `wow.schedule.ScheduleSet` and `wow.schedule.ScheduleCancelled` their
 * streams commit. The store is a view of the log: this subscription rebuilds it from the beginning of the log under a
 * new name, and a replay writes nothing twice.
 *
 * Register [subscription] in the runtime of the log group whose timers [store] keeps: it runs on each
 * partition's owner, checkpoints and parks like any subscription, and takes the streams that only change schedules.
 *
 * - **Set**: the timer `ref#key@version`, of its owner's partition among the log's [partitions], its first slot
 *   due as its rule says ([ScheduleSlots.timerOf]: a cron rule's first time after the commit); it replaces what the
 *   aggregate scheduled under the key before. A job instance's own tick (`<context>.schedule`) is sent
 *   as `system:schedule` in its tenant, without the setting command's headers and scope.
 * - **Local**: a timer this node writes is handed to [written] (the context's runner), which takes it
 *   into its firing wheel at once when it owns the timer's partition and the timer is due soon, without waiting for
 *   its next read of the store.
 * - **Cancelled**: cancels the aggregate's PENDING (or parked) timer of the key.
 * - **Delete**: a stream that deletes the aggregate cancels every PENDING timer the aggregate kept before the stream
 *   (held below its version), then its own changes apply; a restore does not bring them back. A timer the stream itself
 *   sets, a cleanup say, is held at its version and never taken, so the stream delivered again leaves it as the first
 *   delivery did (#8968).
 * - **Idempotent**: every write carries the stream's version, and the store ignores what it already holds at that
 *   version or a later one, so a replay or an old partition owner running beside the new one never moves
 *   a timer back nor revives one.
 */
@InternalWowApi
class TimersSubscription(
    context: String,
    private val store: TimerStore,
    private val partitions: Int,
    private val cancelled: (AggregateRef, String?) -> Unit = { _, _ -> },
    private val written: (Timer) -> Unit = {},
) {
    init {
        require(partitions >= 1) { "A log has at least one partition." }
    }

    /** The subscription to register: named [SystemSubscriptions.TIMERS], of every aggregate type of the context. */
    val subscription: Subscription = Subscription.builtIn(
        SystemSubscriptions.TIMERS,
        SubscriptionFilter(context),
        FunctionKind.SYSTEM,
        ::write,
    )

    private suspend fun write(entry: SubscribedEntry) {
        val stream = entry.stream
        val owner = stream.ref
        val version = stream.version
        if (stream.events.any { it.name == Lifecycle.AGGREGATE_DELETED }) {
            // Below the stream's version: the timers it sets are held at it, and a second delivery must keep them.
            store.cancelAll(owner, version - 1)
            cancelled(owner, null)
        }
        stream.events.forEach { event ->
            when (event.name) {
                Schedules.SCHEDULE_SET -> {
                    val timer = timerOf(stream, event.body)
                    if (store.put(timer)) {
                        written(timer)
                    }
                }

                Schedules.SCHEDULE_CANCELLED -> {
                    val key = json.readValue(event.body, ScheduleCancelled::class.java).key
                    store.cancel(owner, key, version)
                    cancelled(owner, key)
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // Non-fatal rule-reading failures wrap without quoting the rule at WARN+.
    private fun timerOf(stream: EventStreamRecord, body: String): Timer {
        val set = decodeScheduleSet(stream, body)
        val timer = try {
            ScheduleSlots.timerOf(stream, set, partitions)
        } catch (failure: Throwable) {
            Fatals.fatalIn(failure)?.let { throw it }
            val unreadable = UnreadableScheduleRuleException.of(set.key, set.rule, failure)
            logger.debug(FailureReasons.DEFAULT.forLog(unreadable)) {
                "The rule of schedule ${set.key} on ${stream.ref}@${stream.version} cannot be read on this node."
            }
            throw unreadable
        }
        if (set.commandType != ScheduleJobs.TICK_JOB) {
            return timer
        }
        val tenantId = stream.ref.tenantId
        return timer.copyWith(
            operator = Operator.system(ScheduleJobs.COMPONENT, tenantId),
            headers = emptyMap(),
            scope = Scope.NONE,
        )
    }

    @Suppress("TooGenericExceptionCaught") // Non-fatal decoding failures wrap without quoting the rule at WARN+.
    private fun decodeScheduleSet(stream: EventStreamRecord, body: String): ScheduleSet = try {
        json.readValue(body, ScheduleSet::class.java)
    } catch (failure: Throwable) {
        Fatals.fatalIn(failure)?.let { throw it }
        val key = scheduleKeyOf(body)
        val unreadable = UnreadableScheduleRuleException(
            key,
            UnreadableScheduleRuleException.Part.NEXT_TIME,
            failure,
        )
        logger.debug(FailureReasons.DEFAULT.forLog(unreadable)) {
            "The rule of schedule $key on ${stream.ref}@${stream.version} cannot be read on this node."
        }
        throw unreadable
    }

    /** The schedule key from a raw [ScheduleSet] JSON body when its rule failed to decode, or empty when unreadable. */
    private fun scheduleKeyOf(body: String): String = try {
        json.readTree(body).path("key").takeIf { it.isString }?.stringValue().orEmpty()
    } catch (_: JacksonException) {
        ""
    }

    private companion object {
        val json = WowJson.readerBuilder().build()
        val logger = KotlinLogging.logger {}
    }
}
