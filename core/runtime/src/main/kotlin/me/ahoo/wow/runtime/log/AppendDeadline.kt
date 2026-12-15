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

package me.ahoo.wow.runtime.log

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import java.time.Clock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeMark

/**
 * The latest instant at which an append queued in [PartitionAppendQueue] may still start its call to the underlying
 * [me.ahoo.wow.spi.log.EventLog] (#8524).
 *
 * Carried in the caller's coroutine context, as [me.ahoo.wow.spi.log.ExecutionLease] and
 * [me.ahoo.wow.spi.store.StoreCallMarks] travel, without changing the log port: when a unit's deadline has passed
 * before its log call starts, the queue skips the store round trip and answers each stream of the unit
 * [me.ahoo.wow.spi.log.AppendOutcome.Unwritable] with [AppendDeadlineExceededException] (which
 * [PartitionAppendQueue.append] throws and the kernel compensates). Units without this element pay one null check.
 */
@InternalWowApi
class AppendDeadline private constructor(
    private val expired: () -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    /** Whether this append's latest start has passed. */
    fun hasPassed(): Boolean = expired()

    override fun toString(): String = "AppendDeadline(passed=${expired()})"

    @InternalWowApi
    companion object Key : CoroutineContext.Key<AppendDeadline> {
        /** A deadline that passes once [latestStart] has passed. */
        fun of(latestStart: TimeMark): AppendDeadline = AppendDeadline { latestStart.hasPassedNow() }

        /** A deadline that passes once [clock] reaches [latestStartMillis] (epoch milliseconds). */
        fun at(latestStartMillis: Long, clock: Clock = Clock.systemUTC()): AppendDeadline =
            AppendDeadline { clock.millis() >= latestStartMillis }
    }
}

/**
 * An append of [ref] waited in [PartitionAppendQueue] past its [AppendDeadline] and was refused before starting its
 * log call: nothing of it was written, so the caller compensates its attempt.
 */
@InternalWowApi
class AppendDeadlineExceededException(val ref: AggregateRef) :
    IllegalStateException("The append of $ref waited in the queue past its deadline and was not started.")
