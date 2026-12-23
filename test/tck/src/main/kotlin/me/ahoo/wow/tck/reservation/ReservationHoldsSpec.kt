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

package me.ahoo.wow.tck.reservation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationLookup
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import me.ahoo.wow.tck.MutableClock
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The [ReservationStore] contract of the holds' versions (#8497), beside [ReservationStoreSpec], which every backend
 * also passes: a confirm or release by the owner's fact at a version never gives up the hold of the owner's attempt at
 * a later version, which reserved the key after that fact and may commit with it; a takeover replaces exactly the
 * reservation it read, holds included; and an abandoned hold keeps the key no longer. A backend's test extends it and
 * supplies a store whose expiry follows [clock].
 */
@WowSpi
abstract class ReservationHoldsSpec {
    /** A store judging expiry by [clock]. Stores may share storage: each test uses namespaces of its own. */
    protected abstract fun createStore(clock: Clock): ReservationStore

    protected val clock = MutableClock()

    private val namespace = "holds-" + UUID.randomUUID()
    private val scope = ReservationScope(USER, TENANT, namespace)
    private val user1 = USER.ref(TENANT, "user-1")
    private val user2 = USER.ref(TENANT, "user-2")

    // The keys by their digests in [scope].
    private val alice = scope.digestOf("alice")
    private val bob = scope.digestOf("bob")

    private val store: ReservationStore by lazy { createStore(clock) }

    /** [attempt]'s hold, reserved at [at] for [TTL]. */
    private fun hold(attempt: ReservationAttempt, at: Long = clock.millis()) =
        ReservationHold(attempt, at + TTL.inWholeMilliseconds)

    /** [owner]'s pending reservation of `alice` by [holds], expiring when the latest of them does. */
    private fun pending(owner: AggregateRef, vararg holds: ReservationHold) =
        Reservation(scope, alice, owner, holds.maxOf { it.expiresAt }, holds.toList())

    @Test
    fun `a release by an earlier fact leaves the key to a later attempt, pending as that attempt reserved it`(): Unit =
        runBlocking {
            store.reserve(scope, alice, user1, H1, TTL)
            store.confirm(scope, alice, user1, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
            // Fact 2 renames the key away, and fact 3's attempt reserves it again.
            store.release(scope, alice, user1, 2).assert().isTrue()
            val later = hold(LATER)
            store.reserve(scope, alice, user1, LATER, TTL).reserved().assert().isEqualTo(pending(user1, later))
            clock.advance(1.seconds)
            // Fact 2's release again (the subscription replaying it, or its fast path beside the later attempt).
            store.release(scope, alice, user1, 2).assert().isFalse()
            store.find(scope, alice).assert().isEqualTo(pending(user1, later))
            store.reserve(scope, alice, user2, H2, TTL).assert().isInstanceOf(ReserveOutcome.Held::class.java)
            store.confirm(scope, alice, user1, 3).assert().isEqualTo(ConfirmOutcome.Confirmed)
            store.find(scope, alice).assert().isEqualTo(Reservation(scope, alice, user1, null, version = 3))
        }

    @Test
    fun `a confirm by an earlier fact keeps a later attempt's hold, and a release after it leaves the key to it`(): Unit =
        runBlocking {
            val later = hold(LATER)
            store.reserve(scope, alice, user1, LATER, TTL)
            // Fact 1's confirmation, replayed while fact 3's attempt holds the key.
            store.confirm(scope, alice, user1, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
            store.find(scope, alice).assert().isEqualTo(Reservation(scope, alice, user1, null, listOf(later), 1))
            store.release(scope, alice, user1, 2).assert().isTrue()
            store.find(scope, alice).assert().isEqualTo(pending(user1, later))
            store.reserve(scope, alice, user2, H2, TTL).assert().isInstanceOf(ReserveOutcome.Held::class.java)
            // It expires when the later attempt's hold does, as that attempt reserved it.
            clock.advance(TTL)
            store.reserve(scope, alice, user2, H2, TTL)
                .assert().isEqualTo(ReserveOutcome.Expired(pending(user1, later)))
        }

    @Test
    fun `a later attempt's hold of a confirmed key keeps it from a release by an earlier fact`(): Unit = runBlocking {
        store.confirm(scope, alice, user1, 1)
        val later = hold(LATER)
        store.reserve(scope, alice, user1, LATER, TTL).reserved()
            .assert().isEqualTo(Reservation(scope, alice, user1, null, listOf(later), version = 1))
        store.release(scope, alice, user1, 2).assert().isTrue()
        store.find(scope, alice).assert().isEqualTo(pending(user1, later))
        store.abandon(scope, alice, user1, LATER).assert().isTrue()
        store.find(scope, alice).assert().isNull()
    }

    @Test
    fun `a release or confirm between two attempts gives up the earlier hold and keeps the later one`(): Unit =
        runBlocking {
            val later = hold(LATER)
            store.reserve(scope, alice, user1, H1, TTL)
            store.reserve(scope, alice, user1, LATER, TTL)
            store.release(scope, alice, user1, 2).assert().isTrue()
            store.find(scope, alice).assert().isEqualTo(pending(user1, later))
            clock.advance(1.seconds)
            val again = hold(H1)
            store.reserve(scope, alice, user1, H1, TTL).reserved()
                .assert().isEqualTo(pending(user1, later, again))
            store.confirm(scope, alice, user1, 2).assert().isEqualTo(ConfirmOutcome.Confirmed)
            store.find(scope, alice).assert().isEqualTo(Reservation(scope, alice, user1, null, listOf(later), 2))
        }

    @Test
    fun `the later attempt's own fact, or any version, gives its hold up`(): Unit = runBlocking {
        store.reserve(scope, alice, user1, LATER, TTL)
        store.release(scope, alice, user1, 3).assert().isTrue()
        store.find(scope, alice).assert().isNull()
        store.reserve(scope, alice, user1, LATER, TTL)
        store.confirm(scope, alice, user1, 3).assert().isEqualTo(ConfirmOutcome.Confirmed)
        store.find(scope, alice).assert().isEqualTo(Reservation(scope, alice, user1, null, version = 3))
        store.confirm(scope, bob, user1, 1)
        store.reserve(scope, bob, user1, LATER, TTL)
        store.release(scope, bob, user1, ReservationStore.ANY_VERSION).assert().isTrue()
        store.find(scope, bob).assert().isNull()
    }

    @Test
    fun `a release and an abandon of the last later hold, run together, free the key`(): Unit = runBlocking {
        val keys = (1..CONTENDERS).map { scope.digestOf("key-$it") }
        keys.forEach { key ->
            // Fact 1 confirmed the key; fact 2 released it, its release not applied; fact 3's attempt reserved it.
            store.confirm(scope, key, user1, 1)
            store.reserve(scope, key, user1, LATER, TTL)
        }
        coroutineScope {
            keys.flatMap { key ->
                listOf(
                    async(Dispatchers.Default) { store.release(scope, key, user1, 2) },
                    // Fact 3's attempt did not commit: it gives its hold up.
                    async(Dispatchers.Default) { store.abandon(scope, key, user1, LATER) },
                )
            }.awaitAll()
        }
        keys.mapNotNull { store.find(scope, it) }.assert().isEmpty()
    }

    @Test
    fun `a takeover misses a reservation that changed back to the same owner and expiry`(): Unit = runBlocking {
        store.reserve(scope, alice, user1, H1, TTL)
        store.reserve(scope, alice, user1, LATER, TTL)
        clock.advance(TTL)
        val expired = (store.reserve(scope, alice, user2, H2, TTL) as ReserveOutcome.Expired).by
        // Fact 1's confirmation and fact 2's release land meanwhile: pending again, with the same expiry.
        store.confirm(scope, alice, user1, 1)
        store.release(scope, alice, user1, 2).assert().isTrue()
        store.find(scope, alice).assert().isNull()
        (store.reserve(scope, alice, user2, H2, TTL) as ReserveOutcome.Expired).by.expiresAt
            .assert().isEqualTo(expired.expiresAt)
        store.takeOver(scope, alice, user1, H1, TTL, expired).assert().isNull()
        store.takeOver(scope, alice, user2, H2, TTL, expired).assert().isNull()
    }

    @Test
    fun `a renewal for the owner keeps every hold, the committed attempt's renewed`(): Unit = runBlocking {
        val later = hold(LATER)
        store.reserve(scope, alice, user1, H1, TTL)
        store.reserve(scope, alice, user1, LATER, TTL)
        clock.advance(TTL)
        val expired = (store.reserve(scope, alice, user2, H2, TTL) as ReserveOutcome.Expired).by
        // The asker found H1's request committed with the key: renewed for its owner, LATER's hold kept beside it.
        val renewed = pending(user1, hold(H1), later)
        store.takeOver(scope, alice, user1, H1, TTL, expired).assert().isEqualTo(renewed)
        store.find(scope, alice).assert().isEqualTo(renewed)
        // Fact 1's confirmation and fact 2's release, replayed: the key stays fact 3's attempt's.
        store.confirm(scope, alice, user1, 1)
        store.release(scope, alice, user1, 2).assert().isTrue()
        // Pending for fact 3's attempt, as it reserved it (expired by now): an asker looks its request up first.
        store.reserve(scope, alice, user2, H2, TTL).assert().isEqualTo(ReserveOutcome.Expired(pending(user1, later)))
    }

    @Test
    fun `a renewal for the owner by an attempt it does not hold keeps its holds and adds that one`(): Unit = runBlocking {
        val earlier = hold(H1)
        store.reserve(scope, alice, user1, H1, TTL)
        clock.advance(TTL)
        val expired = (store.reserve(scope, alice, user2, H2, TTL) as ReserveOutcome.Expired).by
        store.takeOver(scope, alice, user1, LATER, TTL, expired)
            .assert().isEqualTo(pending(user1, earlier, hold(LATER)))
    }

    /**
     * Attempts of the owner that reserved the key [name], each so many seconds after the first: [abandoned] gives its
     * hold up at the time the last of them reserved, [left] stay; the key [confirmed] by fact 1 before them, or not.
     */
    private class Abandon(val name: String, val left: List<Int>, val abandoned: Int, val confirmed: Boolean = false)

    @Test
    fun `an abandon puts the expiry back to the latest of the holds left`(): Unit = runBlocking {
        listOf(
            Abandon("both live", left = listOf(0, 5), abandoned = 10),
            Abandon("a dead one and a live one", left = listOf(0, 35), abandoned = 40),
            // An attempt that never gave its hold up, and a retry long after: expired again, for another owner to take.
            Abandon("an expired one a retry touched", left = listOf(0), abandoned = 3600),
            Abandon("not the latest abandoned", left = listOf(0, 10), abandoned = 5),
            Abandon("none left", left = emptyList(), abandoned = 0),
            Abandon("confirmed", left = listOf(0), abandoned = 10, confirmed = true),
        ).forEach { row ->
            val key = scope.digestOf(row.name)
            if (row.confirmed) store.confirm(scope, key, user1, 1)
            val from = clock.millis()
            val holds = (row.left + row.abandoned).sorted().associateWith { second ->
                clock.advance((from - clock.millis()).milliseconds + second.seconds)
                hold(attempt("at-$second", version = 3)).also { store.reserve(scope, key, user1, it.attempt, TTL) }
            }
            store.abandon(scope, key, user1, holds.getValue(row.abandoned).attempt).assert().isTrue()

            val left = row.left.map(holds::getValue)
            val expiresAt = if (row.confirmed) null else left.maxOfOrNull { it.expiresAt }
            val expected = Reservation(scope, key, user1, expiresAt, left, version = if (row.confirmed) 1 else 0)
            store.lookup(scope, key).assert().describedAs(row.name).isEqualTo(
                when {
                    left.isEmpty() -> ReservationLookup.Absent
                    expected.isLive(clock.millis()) -> ReservationLookup.Live(expected)
                    else -> ReservationLookup.Expired(expected)
                },
            )
        }
    }

    /** The reservation the owner now holds: a reserve expected to take or keep the key. */
    private fun ReserveOutcome.reserved(): Reservation = (this as ReserveOutcome.Reserved).reservation

    protected companion object {
        val TTL = 30.seconds
        private const val CONTENDERS = 16

        /** The aggregate type whose keys the cases reserve. */
        val USER = AggregateType("tck", "user")
        private const val TENANT = "tenant-a"

        /** An attempt of the owner's fact 1. */
        private val H1 = attempt("hold-1", version = 1)

        /** An attempt of another owner. */
        private val H2 = attempt("hold-2", version = 1)

        /** An attempt of the owner's fact 3, which reserves the key after its facts 1 and 2. */
        private val LATER = attempt("hold-later", version = 3)

        /** An attempt [id] of a request of its own, committing at [version]. */
        private fun attempt(id: String, version: Int) = ReservationAttempt.of(id, "request-$id", version)
    }
}
