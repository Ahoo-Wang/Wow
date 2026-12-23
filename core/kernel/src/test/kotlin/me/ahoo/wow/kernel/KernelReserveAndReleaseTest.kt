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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * One decision that both reserves and releases one key (#10398): what the aggregate held before it stays held, whatever
 * the order of the calls, and a key first taken in it and released after is given up. So for the kernel's fast path,
 * and for what the entry carries to the `reservation` subscription.
 */
class KernelReserveAndReleaseTest {
    enum class Call { RESERVE, RELEASE }

    /** What the user has of the key before the decision. */
    enum class Before {
        /** Its registration confirmed the key. */
        CONFIRMED,

        /** Its registration committed with the key, and the store failed to confirm it: still pending. */
        PENDING,

        /** Nothing: the decision is the first to take the key. */
        NOTHING,
    }

    /** [calls] made in one decision on a key the user has [before]: is it [held] after, and [claimed] by the entry? */
    data class Row(
        val before: Before,
        val calls: List<Call>,
        val held: Boolean,
        val claimed: Boolean,
        val tenancy: ReservationTenancy = ReservationTenancy.TENANT,
        /** Whether another writer commits between the decision and its append, so that it is decided twice. */
        val conflict: Boolean = false,
    )

    data class Register(val name: String, val tenancy: ReservationTenancy)
    data class Registered(val name: String)

    /** Makes [calls] on the key of [name], comparing it with none the user holds. */
    data class Respell(val name: String, val calls: List<Call>, val tenancy: ReservationTenancy)
    data class Respelled(val name: String)
    data object Touch
    data object Touched

    class User {
        var name = ""
    }

    /** Runs once, after the next [Respell] decided. */
    private var beforeAppend: (suspend () -> Unit)? = null

    private val model = aggregate<User>("test", "user") {
        initial { User() }
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            if (reserve(NAMES, body.name.lowercase(), body.tenancy)) {
                Decision.events(Registered(body.name))
            } else {
                Decision.reject("name.taken", body.name)
            }
        }
        decideSuspending<Respell> { _, body ->
            for (call in body.calls) {
                when (call) {
                    Call.RESERVE -> check(reserve(NAMES, body.name.lowercase(), body.tenancy))
                    Call.RELEASE -> release(NAMES, body.name.lowercase(), body.tenancy)
                }
            }
            beforeAppend?.also { beforeAppend = null }?.invoke()
            Decision.events(Respelled(body.name))
        }
        decide<Touch> { _, _ -> Decision.events(Touched) }
        evolve<Registered> { name = it.name }
        evolve<Respelled> { name = it.name }
        evolve<Touched> { }
    }

    private class TestClock : Clock() {
        var now = 1_700_000_000_000L

        override fun millis(): Long = now

        override fun instant(): Instant = Instant.ofEpochMilli(now)

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    /** The store, failing what a kernel asks of it once committed while [failing], as when the node crashed. */
    private class FailingOnceCommitted(private val delegate: ReservationStore) : ReservationStore by delegate {
        var failing = false

        override suspend fun confirm(
            scope: ReservationScope,
            key: String,
            owner: AggregateRef,
            version: Int,
        ): ConfirmOutcome {
            if (failing) throw IOException("The reservation store is down.")
            return delegate.confirm(scope, key, owner, version)
        }

        override suspend fun abandon(
            scope: ReservationScope,
            key: String,
            owner: AggregateRef,
            attempt: ReservationAttempt,
        ): Boolean {
            if (failing) throw IOException("The reservation store is down.")
            return delegate.abandon(scope, key, owner, attempt)
        }
    }

    private val clock = TestClock()
    private val reservations = InMemoryReservationStore(clock)
    private val store = FailingOnceCommitted(reservations)
    private val log = InMemoryEventLog(partitions = 1)
    private val kernel = Kernel(log, reservations = store)
    private var sequence = 0

    private fun command(user: String, body: Any): Command<Any> {
        sequence++
        return Command("c-$sequence", "r-$sequence", model.type.ref("t", user), body)
    }

    private suspend fun execute(user: String, body: Any, on: Kernel = kernel): CommandOutcome =
        on.execute(model, command(user, body))

    private suspend fun committed(user: String, body: Any) {
        execute(user, body).assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    /** What the last entry of `u-1` carries for delivery. */
    private suspend fun carried(): Transport? {
        val last = log.read(model.type.ref("t", "u-1")).toList().last()
        return log.readEntries(last.ref, last.version, last.version).toList().single().decodedTransport
    }

    @ParameterizedTest
    @MethodSource("rows")
    fun `a key held before stays held, one first taken in the decision is given up`(row: Row) = runTest {
        store.failing = row.before == Before.PENDING
        committed("u-1", Register(if (row.before == Before.NOTHING) "other" else "ahoo", row.tenancy))
        store.failing = false
        if (row.conflict) {
            beforeAppend = {
                execute("u-1", Touch, on = Kernel(log)).assert().isInstanceOf(CommandOutcome.Committed::class.java)
            }
        }

        // Another spelling of the name the user has: one key.
        committed("u-1", Respell("Ahoo", row.calls, row.tenancy))

        // Decided at the version after the other writer's, where there was one.
        log.read(model.type.ref("t", "u-1")).toList().last().version.assert().isEqualTo(if (row.conflict) 3 else 2)
        val key = ReservationKey(NAMES, "ahoo", row.tenancy == ReservationTenancy.SYSTEM)
        // The kernel's fast path settled the key: no hold of the decision is left.
        val scope = ReservationScope.of(model.type.ref("t", "u-1"), key)
        val held = reservations.find(scope, "ahoo")
        held?.owner.assert().isEqualTo(if (row.held) model.type.ref("t", "u-1") else null)
        held?.confirmed.assert().isEqualTo(if (row.held) row.claimed || row.before == Before.CONFIRMED else null)
        // Past the expiry of what is still pending, the log tells whose the key is.
        clock.now += KernelOptions.DEFAULT_RESERVATION_TTL.inWholeMilliseconds * 2
        val taker = execute("u-2", Register("ahoo", row.tenancy))
        taker.assert().isInstanceOf(
            if (row.held) CommandOutcome.Rejected::class.java else CommandOutcome.Committed::class.java,
        )
        // The subscription confirms the key for this entry, or does nothing with it: it never releases it.
        carried().assert().isEqualTo(if (row.claimed) Transport(reservations = listOf(key)) else null)
    }

    @Test
    fun `a decision that gives a key up keeps it no longer for a hold a crash left`() = runTest {
        val both = Respell("ahoo", RESERVE_RELEASE, ReservationTenancy.TENANT)
        committed("u-1", Register("other", ReservationTenancy.TENANT))
        // The node crashes once it committed: its hold stays, for as long as its time to live.
        store.failing = true
        committed("u-1", both)
        store.failing = false
        // The aggregate takes the key and gives it up again, more often than that.
        repeat(3) {
            clock.now += KernelOptions.DEFAULT_RESERVATION_TTL.inWholeMilliseconds - 1_000
            committed("u-1", both)
        }
        committed("u-2", Register("ahoo", ReservationTenancy.TENANT))
    }

    private companion object {
        const val NAMES = "user.name"

        private val RESERVE_RELEASE = listOf(Call.RESERVE, Call.RELEASE)
        private val RELEASE_RESERVE = listOf(Call.RELEASE, Call.RESERVE)
        private val RESERVE_RELEASE_RESERVE = RESERVE_RELEASE + Call.RESERVE
        private val RELEASE_RESERVE_RELEASE = RELEASE_RESERVE + Call.RELEASE

        /** Every order of the calls on each key; then each again as a system key, and decided twice. */
        @JvmStatic
        fun rows(): List<Row> = listOf(
            Row(Before.CONFIRMED, RESERVE_RELEASE, held = true, claimed = false),
            Row(Before.CONFIRMED, RELEASE_RESERVE, held = true, claimed = true),
            Row(Before.CONFIRMED, RESERVE_RELEASE_RESERVE, held = true, claimed = true),
            Row(Before.CONFIRMED, RELEASE_RESERVE_RELEASE, held = true, claimed = false),
            Row(Before.PENDING, RESERVE_RELEASE, held = true, claimed = false),
            Row(Before.PENDING, RELEASE_RESERVE, held = true, claimed = true),
            Row(Before.PENDING, RESERVE_RELEASE_RESERVE, held = true, claimed = true),
            Row(Before.PENDING, RELEASE_RESERVE_RELEASE, held = true, claimed = false),
            Row(Before.NOTHING, RESERVE_RELEASE, held = false, claimed = false),
            Row(Before.NOTHING, RELEASE_RESERVE, held = true, claimed = true),
            Row(Before.NOTHING, RESERVE_RELEASE_RESERVE, held = true, claimed = true),
            Row(Before.NOTHING, RELEASE_RESERVE_RELEASE, held = false, claimed = false),
        ).flatMap { listOf(it, it.copy(tenancy = ReservationTenancy.SYSTEM), it.copy(conflict = true)) }
    }
}
