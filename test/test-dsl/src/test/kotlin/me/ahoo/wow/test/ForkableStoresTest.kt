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

package me.ahoo.wow.test

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationLookup
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReserveOutcome
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/** The stores a fork copies are rebuilt from the writes they took, equal to the originals (decision D245). */
class ForkableStoresTest {
    private val owner = AggregateType("bank", "account").ref("tenant", "a")
    private val other = AggregateType("bank", "account").ref("tenant", "b")

    private fun timer(key: String, dueAt: Long, version: Int = 1) = Timer(
        id = "$owner#$key",
        owner = owner,
        key = key,
        version = version,
        partition = 0,
        rule = ScheduleRule.at(Instant.ofEpochMilli(dueAt)),
        dueAt = dueAt,
        target = owner,
        commandType = "bank.account.Close",
        body = "{}",
    )

    @Test
    fun `a copy of the timers holds what they held`(): Unit = runBlocking {
        val timers = ForkableTimerStore()
        timers.put(timer("a", 10)).assert().isTrue()
        timers.put(timer("b", 20)).assert().isTrue()
        timers.put(timer("c", 30)).assert().isTrue()
        val loaded = timers.due(setOf(0), 10, 10).single()
        timers.settle(listOf(TimerChange(loaded, loaded.copyWith(status = TimerStatus.PARKED, attempts = 3))))
        timers.cancel(owner, "b", 2).assert().isTrue()
        val copy = ForkableTimerStore(timers.writes)
        copy.parked(owner).map { it.key }.assert().containsExactly("a")
        copy.find(owner, "b")!!.status.assert().isEqualTo(TimerStatus.CANCELLED)
        copy.due(setOf(0), 100, 10).map { it.key }.assert().containsExactly("c")
        // The copy goes on alone.
        copy.cancelAll(owner, 3).assert().isEqualTo(2)
        timers.due(setOf(0), 100, 10).map { it.key }.assert().containsExactly("c")
    }

    @Test
    fun `a copy of the reservations holds what they held, expiring when they did`(): Unit = runBlocking {
        val reservations = ForkableReservationStore()
        val h1 = ReservationAttempt.of("h1", "r-1", 1)
        val h2 = ReservationAttempt.of("h2", "r-2", 1)
        val scope = ReservationScope.of(owner.type, "tenant", "handle")

        fun key(name: String) = scope.digestOf(name)
        reservations.reserve(scope, key("held"), owner, h1, 1.hours).assert().isNotNull()
        val brief = (reservations.reserve(scope, key("brief"), owner, h1, 1.milliseconds) as ReserveOutcome.Reserved)
        reservations.reserve(scope, key("abandoned"), owner, h1, 1.hours).assert().isNotNull()
        reservations.abandon(scope, key("abandoned"), owner, h1).assert().isTrue()
        reservations.confirm(scope, key("confirmed"), owner, 1)
        reservations.confirm(scope, key("released"), owner, 1)
        reservations.release(scope, key("released"), owner, 2).assert().isTrue()
        val held = reservations.find(scope, key("held"))!!
        reservations.lookup(scope, key("held")).assert().isEqualTo(ReservationLookup.Live.of(held))
        reservations.lookup(scope, key("abandoned")).assert().isEqualTo(ReservationLookup.Absent)
        Thread.sleep(2)
        reservations.lookup(scope, key("brief")).assert().isEqualTo(ReservationLookup.Expired.of(brief.reservation))
        reservations.takeOver(
            scope,
            key("brief"),
            other,
            h2,
            1.hours,
            brief.reservation
        )!!.owner.assert().isEqualTo(other)
        val copy = ForkableReservationStore(reservations.writes)
        copy.find(scope, key("held")).assert().isEqualTo(held)
        copy.find(scope, key("brief"))!!.owner.assert().isEqualTo(other)
        copy.find(scope, key("abandoned")).assert().isNull()
        copy.find(scope, key("confirmed"))!!.owner.assert().isEqualTo(owner)
        copy.find(scope, key("released")).assert().isNull()
        // The copy goes on alone.
        copy.release(scope, key("confirmed"), owner, 2).assert().isTrue()
        copy.reserve(scope, key("confirmed"), other, h2, 1.hours).assert().isNotNull()
        reservations.find(scope, key("confirmed"))!!.owner.assert().isEqualTo(owner)
    }
}
