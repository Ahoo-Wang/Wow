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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import me.ahoo.wow.tck.MutableClock
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

/**
 * The [ReservationStore] contract (documentation/designs/01-programming-model.md §7)
 * every backend passes. A backend's test extends it and supplies a store whose expiry follows [clock] from
 * [createStore].
 */
@WowSpi
abstract class ReservationStoreSpec {
    /** A store judging expiry by [clock]. Stores may share storage: each test uses namespaces of its own. */
    protected abstract fun createStore(clock: Clock): ReservationStore

    protected val clock = MutableClock()

    private val namespace = "ns-" + UUID.randomUUID()
    private val scope = ReservationScope(USER, TENANT, namespace)
    private val user1 = owner("user-1")
    private val user2 = owner("user-2")

    private val store: ReservationStore by lazy { createStore(clock) }

    /** [attempt]'s hold, reserved at [at] for [TTL]. */
    private fun hold(attempt: ReservationAttempt, at: Long = clock.millis()) =
        ReservationHold(attempt, at + TTL.inWholeMilliseconds)

    /** [owner]'s pending reservation of `alice` by [holds], expiring when the latest of them does. */
    private fun pending(owner: AggregateRef, vararg holds: ReservationHold) =
        Reservation(scope, "alice", owner, holds.maxOf { it.expiresAt }, holds.toList())

    @Test
    fun `a reservation is pending until its time to live passes`(): Unit = runBlocking {
        val reserved = store.reserve(scope, "alice", user1, H1, TTL).reserved()
        reserved.assert().isEqualTo(pending(user1, hold(H1)))
        reserved!!.confirmed.assert().isFalse()
        store.find(scope, "alice").assert().isEqualTo(reserved)
        store.find(scope, "bob").assert().isNull()
        clock.advance(TTL)
        store.find(scope, "alice").assert().isNull()
    }

    @Test
    fun `a live reservation keeps the key from another owner`(): Unit = runBlocking {
        val reserved = store.reserve(scope, "alice", user1, H1, TTL).reserved()
        store.reserve(scope, "alice", user2, H2, TTL).assert().isInstanceOf(ReserveOutcome.Held::class.java)
        clock.advance(TTL - 1.seconds)
        store.reserve(scope, "alice", user2, H2, TTL).assert().isInstanceOf(ReserveOutcome.Held::class.java)
        store.find(scope, "alice").assert().isEqualTo(reserved)
    }

    @Test
    fun `concurrent reservations of one key let exactly one owner win`(): Unit = runBlocking {
        val outcomes = coroutineScope {
            (1..CONTENDERS).map { owner ->
                async(Dispatchers.Default) { store.reserve(scope, "alice", owner("user-$owner"), H1, TTL) }
            }.awaitAll()
        }
        val winners = outcomes.mapNotNull { (it as? ReserveOutcome.Reserved)?.reservation }
        winners.size.assert().isEqualTo(1)
        store.find(scope, "alice")?.owner.assert().isEqualTo(winners.single().owner)
    }

    @Test
    fun `an expired pending reservation of another owner is reported, never taken, by a reserve`(): Unit = runBlocking {
        val held = store.reserve(scope, "alice", user1, H1, TTL).reserved()
        clock.advance(TTL)
        store.reserve(scope, "alice", user2, H2, TTL).assert().isEqualTo(ReserveOutcome.Expired(held))
        store.reserve(scope, "alice", user2, H2, TTL).assert().isEqualTo(ReserveOutcome.Expired(held))
        // Its attempt may have committed: confirming it still gets the fact its key.
        store.confirm(scope, "alice", user1, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        store.find(scope, "alice").assert().isEqualTo(Reservation(scope, "alice", user1, null, version = 1))
    }

    @Test
    fun `a takeover replaces exactly the expired reservation it names`(): Unit = runBlocking {
        val held = store.reserve(scope, "alice", user1, H1, TTL).reserved()
        clock.advance(TTL)
        val expired = (store.reserve(scope, "alice", user2, H2, TTL) as ReserveOutcome.Expired).by
        expired.assert().isEqualTo(held)
        val taken = store.takeOver(scope, "alice", user2, H2, TTL, expired)
        taken.assert().isEqualTo(pending(user2, hold(H2)))
        store.find(scope, "alice").assert().isEqualTo(taken)
        store.takeOver(scope, "alice", owner("user-3"), H3, TTL, expired).assert().isNull()
        store.confirm(scope, "alice", user1, 1).assert().isEqualTo(ConfirmOutcome.Taken(taken!!))
        store.abandon(scope, "alice", user1, H1).assert().isFalse()
        store.release(scope, "alice", user1, 2).assert().isFalse()
        store.find(scope, "alice").assert().isEqualTo(taken)
    }

    @Test
    fun `a takeover misses a reservation that was renewed, confirmed, given up or is still live`(): Unit =
        runBlocking {
            val live = store.reserve(scope, "alice", user1, H1, TTL).reserved()
            store.takeOver(scope, "alice", user2, H2, TTL, live).assert().isNull()
            store.find(scope, "alice").assert().isEqualTo(live)

            clock.advance(TTL)
            val renewed = store.reserve(scope, "alice", user1, H3, TTL).reserved()
            store.takeOver(scope, "alice", user2, H2, TTL, live).assert().isNull()
            store.find(scope, "alice").assert().isEqualTo(renewed)
            // Expired again, under another expiry than the one the taker read: still not the reservation it names.
            clock.advance(TTL)
            store.takeOver(scope, "alice", user2, H2, TTL, live).assert().isNull()
            store.confirm(scope, "alice", user1, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)

            val pending = store.reserve(scope, "carol", user1, H1, TTL).reserved()
            clock.advance(TTL)
            store.confirm(scope, "carol", user1, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
            store.takeOver(scope, "carol", user2, H2, TTL, pending).assert().isNull()
            // A confirmed reservation never expires: naming one takes nothing.
            val confirmed = Reservation(scope, "carol", user1, null, version = 1)
            store.takeOver(scope, "carol", user2, H2, TTL, confirmed).assert().isNull()
            store.find(scope, "carol")?.owner.assert().isEqualTo(user1)

            val given = store.reserve(scope, "bob", user1, H1, TTL).reserved()
            clock.advance(TTL)
            store.abandon(scope, "bob", user1, H1).assert().isTrue()
            store.takeOver(scope, "bob", user2, H2, TTL, given).assert().isNull()
            store.find(scope, "bob").assert().isNull()
        }

    @Test
    fun `concurrent takeovers of one expired reservation let exactly one owner win`(): Unit = runBlocking {
        val held = store.reserve(scope, "alice", user1, H1, TTL).reserved()
        clock.advance(TTL)
        val outcomes = coroutineScope {
            (1..CONTENDERS).map { owner ->
                async(Dispatchers.Default) { store.takeOver(scope, "alice", owner("user-x$owner"), H2, TTL, held) }
            }.awaitAll()
        }
        val winners = outcomes.filterNotNull()
        winners.size.assert().isEqualTo(1)
        store.find(scope, "alice").assert().isEqualTo(winners.single())
    }

    @Test
    fun `a confirmed reservation never expires`(): Unit = runBlocking {
        store.reserve(scope, "alice", user1, H1, TTL)
        store.confirm(scope, "alice", user1, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        clock.advance(LONG_AFTER)
        store.reserve(scope, "alice", user2, H2, TTL).assert().isInstanceOf(ReserveOutcome.Held::class.java)
        store.find(scope, "alice").assert().isEqualTo(Reservation(scope, "alice", user1, null, version = 1))
        store.confirm(scope, "alice", user1, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        store.find(scope, "alice").assert().isEqualTo(Reservation(scope, "alice", user1, null, version = 1))
    }

    @Test
    fun `an owner may still confirm its expired reservation while no one took the key`(): Unit = runBlocking {
        store.reserve(scope, "alice", user1, H1, TTL)
        clock.advance(TTL)
        store.find(scope, "alice").assert().isNull()
        store.confirm(scope, "alice", user1, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        store.find(scope, "alice").assert().isEqualTo(Reservation(scope, "alice", user1, null, version = 1))
    }

    @Test
    fun `confirming a free key reinstates it for the committed fact`(): Unit = runBlocking {
        store.confirm(scope, "never-reserved", user1, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        store.find(scope, "never-reserved")?.owner.assert().isEqualTo(user1)

        store.reserve(scope, "alice", user1, H1, TTL)
        store.abandon(scope, "alice", user1, H1).assert().isTrue()
        store.find(scope, "alice").assert().isNull()
        store.confirm(scope, "alice", user1, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        store.find(scope, "alice").assert().isEqualTo(Reservation(scope, "alice", user1, null, version = 1))
    }

    @Test
    fun `confirming takes the key over from another owner's expired pending reservation only`(): Unit = runBlocking {
        val held = store.reserve(scope, "alice", user2, H2, TTL).reserved()
        store.confirm(scope, "alice", user1, 1).assert().isEqualTo(ConfirmOutcome.Taken(held))
        store.find(scope, "alice").assert().isEqualTo(held)
        clock.advance(TTL)
        store.confirm(scope, "alice", user1, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        store.find(scope, "alice").assert().isEqualTo(Reservation(scope, "alice", user1, null, version = 1))
        store.confirm(scope, "alice", user2, 1)
            .assert().isEqualTo(ConfirmOutcome.Taken(Reservation(scope, "alice", user1, null, version = 1)))
    }

    @Test
    fun `only the owner abandons, confirms or releases a reservation`(): Unit = runBlocking {
        val held = store.reserve(scope, "alice", user1, H1, TTL).reserved()
        store.abandon(scope, "alice", user2, H1).assert().isFalse()
        store.confirm(scope, "alice", user2, 1).assert().isEqualTo(ConfirmOutcome.Taken(held))
        store.release(scope, "alice", user2, 2).assert().isFalse()
        store.find(scope, "alice").assert().isEqualTo(held)
        store.abandon(scope, "missing", user1, H1).assert().isFalse()
        store.release(scope, "missing", user1, 2).assert().isFalse()
    }

    @Test
    fun `abandoning removes only the attempt's own hold`(): Unit = runBlocking {
        store.reserve(scope, "alice", user1, H1, TTL)
        store.reserve(scope, "alice", user1, H2, TTL).reserved().assert().isEqualTo(pending(user1, hold(H1), hold(H2)))
        store.abandon(scope, "alice", user1, H2).assert().isTrue()
        store.abandon(scope, "alice", user1, H2).assert().isFalse()
        store.find(scope, "alice").assert().isEqualTo(pending(user1, hold(H1)))
        store.reserve(scope, "alice", user2, H3, TTL).assert().isInstanceOf(ReserveOutcome.Held::class.java)
        store.abandon(scope, "alice", user1, H1).assert().isTrue()
        store.find(scope, "alice").assert().isNull()
        store.reserve(scope, "alice", user2, H3, TTL).reserved().assert().isEqualTo(pending(user2, hold(H3)))
    }

    @Test
    fun `abandoning never frees a confirmed key`(): Unit = runBlocking {
        store.reserve(scope, "alice", user1, H1, TTL)
        store.reserve(scope, "alice", user1, H2, TTL)
        store.confirm(scope, "alice", user1, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        store.abandon(scope, "alice", user1, H2).assert().isFalse()
        store.abandon(scope, "alice", user1, H1).assert().isFalse()
        store.find(scope, "alice").assert().isEqualTo(Reservation(scope, "alice", user1, null, version = 1))
        // A later attempt's hold joins the confirmed reservation; given up, the key stays confirmed.
        store.reserve(scope, "alice", user1, LATER, TTL).reserved()
            .assert().isEqualTo(Reservation(scope, "alice", user1, null, listOf(hold(LATER)), version = 1))
        store.abandon(scope, "alice", user1, LATER).assert().isTrue()
        store.abandon(scope, "alice", user1, LATER).assert().isFalse()
        store.find(scope, "alice").assert().isEqualTo(Reservation(scope, "alice", user1, null, version = 1))
    }

    @Test
    fun `an unknown hold abandons nothing`(): Unit = runBlocking {
        store.reserve(scope, "alice", user1, H1, TTL)
        store.abandon(scope, "alice", user1, H3).assert().isFalse()
        store.find(scope, "alice").assert().isEqualTo(pending(user1, hold(H1)))
    }

    @Test
    fun `releasing frees the key, pending or confirmed`(): Unit = runBlocking {
        store.reserve(scope, "alice", user1, H1, TTL)
        store.reserve(scope, "alice", user1, H2, TTL)
        store.release(scope, "alice", user1, 2).assert().isTrue()
        store.release(scope, "alice", user1, 2).assert().isFalse()
        store.find(scope, "alice").assert().isNull()
        store.reserve(scope, "alice", user2, H1, TTL).reserved().owner.assert().isEqualTo(user2)
        store.confirm(scope, "alice", user2, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        store.release(scope, "alice", user2, 2).assert().isTrue()
        store.find(scope, "alice").assert().isNull()
        store.reserve(scope, "alice", owner("user-3"), H1, TTL).reserved().owner.assert().isEqualTo(owner("user-3"))
    }

    @Test
    fun `reserving again adds the hold, keeps the later expiry and keeps a confirmed reservation`(): Unit =
        runBlocking {
            val first = hold(H1)
            store.reserve(scope, "alice", user1, H1, TTL)
            clock.advance(TTL - 1.seconds)
            val renewed = store.reserve(scope, "alice", user1, H2, TTL).reserved()
            renewed.assert().isEqualTo(pending(user1, first, hold(H2)))
            // The same attempt again keeps one hold, with the later of its expiries; the reservation keeps its own.
            store.reserve(scope, "alice", user1, H1, 1.seconds).reserved().assert().isEqualTo(renewed)
            val extended = pending(user1, ReservationHold(H1, clock.millis() + 2.seconds.inWholeMilliseconds), hold(H2))
            store.reserve(scope, "alice", user1, H1, 2.seconds).reserved().assert().isEqualTo(extended)
            clock.advance(TTL - 1.seconds)
            store.find(scope, "alice").assert().isEqualTo(extended)
            store.confirm(scope, "alice", user1, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
            store.reserve(scope, "alice", user1, LATER, TTL).reserved()
                .assert().isEqualTo(Reservation(scope, "alice", user1, null, listOf(hold(LATER)), version = 1))
            store.find(scope, "alice")?.confirmed.assert().isEqualTo(true)
        }

    @Test
    fun `reserving an own expired pending reservation again keeps its earlier holds, with the later expiry`(): Unit =
        runBlocking {
            val earlier = listOf(hold(H1), hold(H2))
            store.reserve(scope, "alice", user1, H1, TTL)
            store.reserve(scope, "alice", user1, H2, TTL)
            clock.advance(TTL)
            // An earlier attempt may have committed with the key: its hold stays.
            val later = hold(H3)
            store.reserve(scope, "alice", user1, H3, TTL).reserved()
                .assert().isEqualTo(pending(user1, earlier[0], earlier[1], later))
            store.abandon(scope, "alice", user1, H3).assert().isTrue()
            // The latest expiry its holds were given stays the reservation's.
            store.reserve(scope, "alice", user2, H1, TTL).assert().isInstanceOf(ReserveOutcome.Held::class.java)
            store.find(scope, "alice")?.holds.assert().isEqualTo(earlier)
            store.abandon(scope, "alice", user1, H1).assert().isTrue()
            store.abandon(scope, "alice", user1, H2).assert().isTrue()
            store.find(scope, "alice").assert().isNull()
        }

    @Test
    fun `concurrent reservations and abandons of one owner keep the holds still in flight`(): Unit = runBlocking {
        store.reserve(scope, "alice", user1, attempt("kept"), TTL)
        coroutineScope {
            (1..CONTENDERS).map { attempt ->
                async(Dispatchers.Default) {
                    store.reserve(scope, "alice", user1, attempt("h$attempt"), TTL).reserved().assert().isNotNull()
                    if (attempt % 2 == 0) {
                        store.abandon(scope, "alice", user1, attempt("h$attempt")).assert().isTrue()
                    }
                }
            }.awaitAll()
        }
        val expected = (1..CONTENDERS).filter { it % 2 == 1 }.map { "h$it" }.toSet() + "kept"
        store.find(scope, "alice")?.holds.orEmpty().map { it.attempt.id }.toSet().assert().isEqualTo(expected)
    }

    @Test
    fun `namespaces are separate`(): Unit = runBlocking {
        val other = scope.copyWith(namespace = "$namespace-other")
        store.reserve(scope, "alice", user1, H1, TTL)
        store.reserve(other, "alice", user2, H1, TTL).reserved().owner.assert().isEqualTo(user2)
        store.release(scope, "alice", user1, 2).assert().isTrue()
        store.find(other, "alice")?.owner.assert().isEqualTo(user2)
    }

    @Test
    fun `tenants are separate`(): Unit = runBlocking {
        val otherTenant = scope.copyWith(tenantId = "tenant-b")
        val elsewhere = owner("user-1", tenant = "tenant-b")
        val mine = store.reserve(scope, "alice", user1, H1, TTL).reserved()
        val theirs = store.reserve(otherTenant, "alice", elsewhere, H1, TTL).reserved()
        theirs.assert().isEqualTo(Reservation(otherTenant, "alice", elsewhere, mine!!.expiresAt, listOf(hold(H1))))
        store.confirm(otherTenant, "alice", elsewhere, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        store.find(scope, "alice").assert().isEqualTo(mine)
        store.release(otherTenant, "alice", elsewhere, 2).assert().isTrue()
        store.find(scope, "alice").assert().isEqualTo(mine)
        store.find(otherTenant, "alice").assert().isNull()
    }

    /**
     * The aggregate type is where a key is unique: two types, of one context or of two, that use the same
     * namespace each hold the key, and one's releases and confirms never touch the other's.
     */
    @Test
    fun `aggregate types are separate, even with the same namespace`(): Unit = runBlocking {
        val mine = store.reserve(scope, "alice", user1, H1, TTL).reserved()
        listOf(AggregateType(CONTEXT, "account"), AggregateType("$CONTEXT-other", "user")).forEach { type ->
            val other = scope.copyWith(type = type)
            val elsewhere = type.ref(TENANT, "user-1")
            store.reserve(other, "alice", elsewhere, H1, TTL).reserved().owner.assert().isEqualTo(elsewhere)
            store.confirm(other, "alice", elsewhere, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
            store.find(other, "alice").assert().isEqualTo(Reservation(other, "alice", elsewhere, null, version = 1))
            store.release(other, "alice", elsewhere, 2).assert().isTrue()
        }
        store.find(scope, "alice").assert().isEqualTo(mine)
    }

    @Test
    fun `a key is unique within its aggregate type, however many owners of it ask`(): Unit = runBlocking {
        val owners = (1..CONTENDERS).map { owner("user-$it") }
        val taken = owners.map { owner ->
            async(Dispatchers.Default) {
                (store.reserve(scope, "carol", owner, H1, TTL) as? ReserveOutcome.Reserved)?.reservation?.owner
            }
        }.awaitAll().filterNotNull()
        taken.assert().hasSize(1)
        store.find(scope, "carol")?.owner.assert().isEqualTo(taken.single())
        val account = scope.copyWith(type = AggregateType(CONTEXT, "account"))
        val accountOwner = account.type.ref(TENANT, "account-1")
        store.reserve(account, "carol", accountOwner, H1, TTL).reserved().owner.assert().isEqualTo(accountOwner)
    }

    @Test
    fun `an owner is its fields, not a joined name`(): Unit = runBlocking {
        // `t` / `x/y` and `t/x` / `y` join to the same `context.user/t/x/y`.
        val slashed = AggregateType(CONTEXT, "user").ref("t", "x/y")
        val tenantSlashed = AggregateType(CONTEXT, "user").ref("t/x", "y")
        val dotted = USER.ref("t.\$x", "#id ✓")
        val reserved = store.reserve(scope, "alice", slashed, H1, TTL).reserved()
        reserved?.owner.assert().isEqualTo(slashed)
        store.reserve(scope, "alice", tenantSlashed, H2, TTL).assert().isInstanceOf(ReserveOutcome.Held::class.java)
        store.confirm(scope, "alice", tenantSlashed, 1).assert().isEqualTo(ConfirmOutcome.Taken(reserved!!))
        store.release(scope, "alice", tenantSlashed, 2).assert().isFalse()
        store.abandon(scope, "alice", tenantSlashed, H1).assert().isFalse()
        store.find(scope, "alice").assert().isEqualTo(reserved)
        store.reserve(scope, "bob", dotted, attempt("\$hold.x"), TTL).reserved().owner.assert().isEqualTo(dotted)
        store.confirm(scope, "bob", dotted, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        store.find(scope, "bob").assert().isEqualTo(Reservation(scope, "bob", dotted, null, version = 1))
    }

    @Test
    fun `a system key is unique across tenants and apart from the tenants' own keys`(): Unit = runBlocking {
        val system = scope.copyWith(tenantId = ReservationScope.SYSTEM_TENANT)
        val elsewhere = owner("user-2", tenant = "tenant-b")
        store.reserve(system, "alice", user1, H1, TTL).reserved().scope.isSystem.assert().isEqualTo(true)
        store.reserve(system, "alice", elsewhere, H2, TTL).assert().isInstanceOf(ReserveOutcome.Held::class.java)
        store.confirm(system, "alice", user1, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        store.reserve(system, "alice", elsewhere, H2, TTL).assert().isInstanceOf(ReserveOutcome.Held::class.java)
        store.find(system, "alice").assert().isEqualTo(Reservation(system, "alice", user1, null, version = 1))
        store.reserve(scope, "alice", user2, H1, TTL).reserved().owner.assert().isEqualTo(user2)
    }

    @Test
    fun `a release frees only a key no later fact confirmed`(): Unit = runBlocking {
        store.reserve(scope, "alice", user1, H1, TTL)
        store.confirm(scope, "alice", user1, 3).assert().isEqualTo(ConfirmOutcome.Confirmed)
        store.release(scope, "alice", user1, 2).assert().isFalse()
        store.find(scope, "alice").assert().isEqualTo(Reservation(scope, "alice", user1, null, version = 3))
        // A fact that reserves and releases a key gives it up.
        store.release(scope, "alice", user1, 3).assert().isTrue()
        store.find(scope, "alice").assert().isNull()
    }

    @Test
    fun `a key re-reserved while held confirmed and confirmed again outlives the release of an older fact`(): Unit =
        runBlocking {
            store.confirm(scope, "alice", user1, 1)
            // The owner's fact 3 reserves the key it still holds, as its fact 2's release was not applied yet.
            store.reserve(scope, "alice", user1, LATER, TTL).reserved()
                .assert().isEqualTo(Reservation(scope, "alice", user1, null, listOf(hold(LATER)), version = 1))
            store.confirm(scope, "alice", user1, 3).assert().isEqualTo(ConfirmOutcome.Confirmed)
            store.release(scope, "alice", user1, 2).assert().isFalse()
            store.find(scope, "alice").assert().isEqualTo(Reservation(scope, "alice", user1, null, version = 3))
            store.reserve(scope, "alice", user2, H2, TTL).assert().isInstanceOf(ReserveOutcome.Held::class.java)
        }

    @Test
    fun `confirming keeps the version of the latest fact`(): Unit = runBlocking {
        store.confirm(scope, "alice", user1, 3)
        store.confirm(scope, "alice", user1, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        store.find(scope, "alice")?.version.assert().isEqualTo(3)
        store.confirm(scope, "alice", user1, 5)
        store.find(scope, "alice")?.version.assert().isEqualTo(5)
        store.release(scope, "alice", user1, 4).assert().isFalse()
    }

    @Test
    fun `a pending key is released by any fact, and any version frees a confirmed one`(): Unit = runBlocking {
        store.reserve(
            scope,
            "alice",
            user1,
            H1,
            TTL
        ).reserved().version.assert().isEqualTo(ReservationStore.UNVERSIONED)
        store.release(scope, "alice", user1, 1).assert().isTrue()
        store.confirm(scope, "bob", user1, 7)
        store.reserve(scope, "bob", user1, H1, TTL).reserved().version.assert().isEqualTo(7)
        store.release(scope, "bob", user1, ReservationStore.ANY_VERSION).assert().isTrue()
        store.find(scope, "bob").assert().isNull()
    }

    @Test
    fun `a release by an earlier fact leaves the key to a later attempt, pending as that attempt reserved it`(): Unit =
        runBlocking {
            store.reserve(scope, "alice", user1, H1, TTL)
            store.confirm(scope, "alice", user1, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
            // Fact 2 renames the key away, and fact 3's attempt reserves it again.
            store.release(scope, "alice", user1, 2).assert().isTrue()
            val later = hold(LATER)
            store.reserve(scope, "alice", user1, LATER, TTL).reserved().assert().isEqualTo(pending(user1, later))
            clock.advance(1.seconds)
            // Fact 2's release again (the subscription replaying it, or its fast path beside the later attempt).
            store.release(scope, "alice", user1, 2).assert().isFalse()
            store.find(scope, "alice").assert().isEqualTo(pending(user1, later))
            store.reserve(scope, "alice", user2, H2, TTL).assert().isInstanceOf(ReserveOutcome.Held::class.java)
            store.confirm(scope, "alice", user1, 3).assert().isEqualTo(ConfirmOutcome.Confirmed)
            store.find(scope, "alice").assert().isEqualTo(Reservation(scope, "alice", user1, null, version = 3))
        }

    @Test
    fun `a confirm by an earlier fact keeps a later attempt's hold, and a release after it leaves the key to it`(): Unit =
        runBlocking {
            val later = hold(LATER)
            store.reserve(scope, "alice", user1, LATER, TTL)
            // Fact 1's confirmation, replayed while fact 3's attempt holds the key.
            store.confirm(scope, "alice", user1, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
            store.find(scope, "alice").assert().isEqualTo(Reservation(scope, "alice", user1, null, listOf(later), 1))
            store.release(scope, "alice", user1, 2).assert().isTrue()
            store.find(scope, "alice").assert().isEqualTo(pending(user1, later))
            store.reserve(scope, "alice", user2, H2, TTL).assert().isInstanceOf(ReserveOutcome.Held::class.java)
            // It expires when the later attempt's hold does, as that attempt reserved it.
            clock.advance(TTL)
            store.reserve(
                scope,
                "alice",
                user2,
                H2,
                TTL
            ).assert().isEqualTo(ReserveOutcome.Expired(pending(user1, later)))
        }

    @Test
    fun `a later attempt's hold of a confirmed key keeps it from a release by an earlier fact`(): Unit = runBlocking {
        store.confirm(scope, "alice", user1, 1)
        val later = hold(LATER)
        store.reserve(scope, "alice", user1, LATER, TTL).reserved()
            .assert().isEqualTo(Reservation(scope, "alice", user1, null, listOf(later), version = 1))
        store.release(scope, "alice", user1, 2).assert().isTrue()
        store.find(scope, "alice").assert().isEqualTo(pending(user1, later))
        store.abandon(scope, "alice", user1, LATER).assert().isTrue()
        store.find(scope, "alice").assert().isNull()
    }

    @Test
    fun `the later attempt's own fact, or any version, gives its hold up`(): Unit = runBlocking {
        store.reserve(scope, "alice", user1, LATER, TTL)
        store.release(scope, "alice", user1, 3).assert().isTrue()
        store.find(scope, "alice").assert().isNull()
        store.reserve(scope, "alice", user1, LATER, TTL)
        store.confirm(scope, "alice", user1, 3).assert().isEqualTo(ConfirmOutcome.Confirmed)
        store.find(scope, "alice").assert().isEqualTo(Reservation(scope, "alice", user1, null, version = 3))
        store.confirm(scope, "bob", user1, 1)
        store.reserve(scope, "bob", user1, LATER, TTL)
        store.release(scope, "bob", user1, ReservationStore.ANY_VERSION).assert().isTrue()
        store.find(scope, "bob").assert().isNull()
    }

    @Test
    fun `a reservation is refused a time to live that is not positive and an owner of another type`() {
        assertThrownBy<IllegalArgumentException> {
            runBlocking { store.reserve(scope, "alice", user1, H1, Duration.ZERO) }
        }
        assertThrownBy<IllegalArgumentException> {
            runBlocking { store.reserve(scope, "alice", AggregateType("elsewhere", "user").ref(TENANT, "u"), H1, TTL) }
        }
        assertThrownBy<IllegalArgumentException> {
            runBlocking { store.reserve(scope, "alice", AggregateType(CONTEXT, "account").ref(TENANT, "u"), H1, TTL) }
        }
    }

    @Test
    fun `a takeover is refused what a reservation is refused`(): Unit = runBlocking {
        val held = store.reserve(scope, "alice", user1, H1, TTL).reserved()
        clock.advance(TTL)
        val account = AggregateType(CONTEXT, "account").ref(TENANT, "u")
        listOf<suspend () -> Unit>(
            { store.takeOver(scope, "alice", user2, H2, Duration.ZERO, held) },
            { store.takeOver(scope, "alice", account, H2, TTL, held) },
        ).forEach { takeOver ->
            assertThrownBy<IllegalArgumentException> { runBlocking { takeOver() } }
        }
        store.reserve(scope, "alice", user2, H2, TTL).assert().isEqualTo(ReserveOutcome.Expired(held))
    }

    private fun owner(id: String, tenant: String = TENANT): AggregateRef = USER.ref(tenant, id)

    /** The reservation the owner now holds: a reserve expected to take or keep the key. */
    private fun ReserveOutcome.reserved(): Reservation = (this as ReserveOutcome.Reserved).reservation

    protected companion object {
        val TTL = 30.seconds
        val LONG_AFTER = 3650.days
        private const val CONTENDERS = 16
        private const val CONTEXT = "tck"

        /** The aggregate type whose keys most cases reserve. */
        val USER = AggregateType(CONTEXT, "user")
        private const val TENANT = "tenant-a"
        private val H1 = attempt("hold-1")
        private val H2 = attempt("hold-2")
        private val H3 = attempt("hold-3")

        /** An attempt of the owner's fact 3, which reserves a key after its facts 1 and 2. */
        private val LATER = attempt("hold-later", version = 3)

        /** An attempt [id] of a request of its own, committing at [version]. */
        private fun attempt(id: String, version: Int = 1) = ReservationAttempt.of(id, "request-$id", version)
    }
}
