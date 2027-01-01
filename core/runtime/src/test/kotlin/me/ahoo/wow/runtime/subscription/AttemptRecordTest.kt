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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.AttemptSlot
import me.ahoo.wow.kernel.AttemptWatch
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.observation.Observer
import org.junit.jupiter.api.Test
import java.time.Clock
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Every attempt a lane runs is in its record ([AttemptSlot]) while it runs, from its start, with a timeout or with
 * none, so what reports the attempts in flight reads them all from one place (#8425).
 */
class AttemptRecordTest {
    private val options = testOptions()

    private fun handling(timeout: Duration): EntryHandling {
        val subscription = Subscription("projection", SubscriptionFilter("shop")) {}
        return EntryHandling(
            testGroup("group"),
            subscription,
            0,
            LogSource(InMemoryEventLog(partitions = 1)),
            options,
            options.retry.copyWith(timeout = timeout),
            RuntimeFailures.DEFAULT,
            PartitionPause(testGroup("group"), "projection", 0, options.systemic, Clock.systemUTC()),
            PartitionThrottles(testGroup("group"), "projection", 0, 2, options.backpressure, Clock.systemUTC()),
            Observer.NONE,
            Random(0),
            0L,
        )
    }

    private val entry = SourcedEntry(
        LogPosition(0, 1),
        EventStreamRecord(
            cart("x"),
            1,
            "c-1",
            "r-1",
            "shop.cart.Act",
            0L,
            listOf(EventRecord(ADDED, 1, "{}")),
            Scope.NONE,
            appendId = "append-1",
        ),
        null,
    )

    /** Runs one attempt of a run in [slot] and reads the record from inside it: whether it ran, and since when. */
    private fun recordedDuring(handling: EntryHandling, slot: AttemptSlot): Pair<Boolean, Long> = runBlocking {
        var seen = false to 0L
        val before = System.nanoTime()
        handling.attemptRun(entry, slot) {
            seen = slot.running to slot.startedAt
            RunHandled(1, null)
        }.done.assert().isEqualTo(1)
        slot.running.assert().isFalse()
        seen.second.assert().isGreaterThanOrEqualTo(before)
        seen
    }

    @Test
    fun `an attempt with no timeout should be recorded while it runs, with no watch`() {
        val unwatched = handling(Duration.INFINITE)
        unwatched.watch.assert().isNull()
        recordedDuring(unwatched, AttemptSlot()).first.assert().isTrue()
    }

    @Test
    fun `an attempt with a timeout should be recorded while it runs, under its watch`() {
        val watched = handling(5.seconds)
        watched.watch!!.timeout.assert().isEqualTo(5.seconds)
        recordedDuring(watched, AttemptSlot()).first.assert().isTrue()
    }

    @Test
    fun `a watch should refuse a timeout that is not positive and finite`() {
        assertThrownBy<IllegalArgumentException> { AttemptWatch(Duration.ZERO) }
        assertThrownBy<IllegalArgumentException> { AttemptWatch(Duration.INFINITE) }
    }
}
