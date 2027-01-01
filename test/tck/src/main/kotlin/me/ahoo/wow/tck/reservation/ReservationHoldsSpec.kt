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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationRows
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.tck.MutableClock
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * Wow's one rule of the reserved keys (documentation/designs/01-reservations.md §7), run over a backend's
 * [ReservationStore] and its [EventLog], both of one store: what the log says a hold came to is what decides who has a
 * key, so a store passes with its own log or not at all. [ReservationStoreSpec] holds what the store itself promises.
 *
 * A backend's test extends it and supplies the two from [createStore] and [createLog]. Time is the spec's own: neither
 * is asked for it.
 */
@WowSpi
abstract class ReservationHoldsSpec {
    /** The reservations of the store under test. */
    protected abstract fun createStore(): ReservationStore

    /** A new, empty log of bounded context [context] with [partitions] partitions, in the store of [createStore]. */
    protected abstract fun createLog(context: String, partitions: Int): EventLog

    private val clock = MutableClock()
    private val context = "tck_" + UUID.randomUUID().toString().replace("-", "").take(CONTEXT_SUFFIX)
    private val type = AggregateType(context, "user")
    private val scope = ReservationScope.of(type, TENANT, "names")
    private val alice = ReservationKey(scope.namespace, scope.digestOf("alice"))
    private val bob = ReservationKey(scope.namespace, scope.digestOf("bob"))

    private val store: ReservationStore by lazy { createStore() }

    /** One partition, where the attempts of one request meet at its request key in every log. */
    private val log: EventLog by lazy { createLog(context, 1) }
    private val keys: KeyReservations by lazy { KeyReservations(store, log, clock::millis, TTL) }
    private val a = type.ref(TENANT, "a")
    private val b = type.ref(TENANT, "b")
    private val c = type.ref(TENANT, "c")

    /** The hold of an attempt of [owner] to commit [version] for the request [request]. */
    private fun hold(
        owner: AggregateRef,
        version: Int = 1,
        request: String = "r-${owner.id}-$version",
        source: String? = null,
    ) = ReservationHold(UUID.randomUUID().toString(), owner, request, version, source)

    /** An aggregate, its id led by [prefix], in [partition] of a log of [PARTITIONS]. */
    private fun placed(prefix: String, partition: Int): AggregateRef =
        generateSequence(1) { it + 1 }.map { type.ref(TENANT, "$prefix-$it") }
            .first { Partitioner.partitionOf(it, PARTITIONS) == partition }

    private suspend fun reserve(hold: ReservationHold, key: ReservationKey = alice) = keys.reserve(scope, key, hold)

    private suspend fun row(key: ReservationKey = alice): ReservationRow? =
        ReservationRows(store).read(scope, key.digest)

    private suspend fun holder(key: ReservationKey = alice): AggregateRef? {
        val row = row(key) ?: return null
        return row.conf?.owner
            ?: row.holds.map { it.owner }.distinct().singleOrNull()?.takeIf { row.isLive(clock.millis()) }
    }

    /** Appends the stream of [hold]'s attempt to [on], which reserved [reserved] by it and released [released]. */
    private suspend fun append(
        hold: ReservationHold,
        reserved: List<ReservationKey> = listOf(alice),
        released: List<ReservationKey> = emptyList(),
        on: EventLog = log,
    ): AppendOutcome = on.append(
        EventStreamRecord(
            ref = hold.owner,
            version = hold.version,
            commandId = "c-${hold.id}",
            requestId = hold.requestId,
            commandType = "$context.user.Act",
            commitTime = clock.millis(),
            events = listOf(EventRecord("$context.user.Acted", 1, "{}")),
            scope = Scope.NONE,
            keyChanges = KeyChanges.of(reserved, released, hold.id.takeIf { reserved.isNotEmpty() }),
            appendId = "append-${hold.requestId}",
            sourceAppendId = hold.sourceAppendId,
        ),
    )

    private suspend fun commit(
        hold: ReservationHold,
        reserved: List<ReservationKey> = listOf(alice),
        released: List<ReservationKey> = emptyList(),
    ) {
        append(hold, reserved, released).assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    /** What the reservation subscription does for the key [hold]'s stream reserved. */
    private suspend fun confirm(hold: ReservationHold, key: ReservationKey = alice) =
        keys.confirm(scope, key, hold.owner, hold.version, hold.id)

    @Test
    fun `a free key is the first attempt's, and no other aggregate's while the hold is live`(): Unit = runBlocking {
        val first = hold(a)
        reserve(first).assert().isTrue()
        reserve(hold(b)).assert().isFalse()
        holder().assert().isEqualTo(a)
        row()!!.conf.assert().isNull()
        row()!!.holds.assert().containsExactly(first.until(clock.millis() + TTL.inWholeMilliseconds))
        // A refusal voids nobody: the first attempt still commits.
        commit(first)
    }

    @Test
    fun `an expired key nobody committed is taken over, and the attempt that lost it commits nothing`(): Unit =
        runBlocking {
            val slow = hold(a)
            reserve(slow).assert().isTrue()
            clock.advance(TTL)
            holder().assert().isNull()
            val taker = hold(b)
            reserve(taker).assert().isTrue()
            append(slow).assert().isEqualTo(AppendOutcome.Voided.of(null))
            holder().assert().isEqualTo(b)
            row()!!.holds.map { it.id }.assert().containsExactly(taker.id)
            commit(taker)
        }

    /** A retry of the attempt that lost the key has to find its own source: the taker's says nothing of it. */
    @Test
    fun `a takeover voids the request of an expired hold under that hold's own source, never the taker's`(): Unit =
        runBlocking {
            listOf(
                "source-a" to "source-b",
                "source-a" to null,
                null to "source-b"
            ).forEachIndexed { n, (own, takers) ->
                val key = ReservationKey(scope.namespace, scope.digestOf("sourced-$n"))
                val slow = hold(a, request = "r-slow-$n", source = own)
                reserve(slow, key).assert().isTrue()
                row(key)!!.holds.single().sourceAppendId.assert().isEqualTo(own)
                clock.advance(TTL)
                reserve(hold(b, request = "r-taker-$n", source = takers), key).assert().isTrue()

                log.findByRequestId(a, "r-slow-$n").assert().describedAs("$own, taken by $takers")
                    .isEqualTo(RequestLookup.Voided.of(own))
                append(slow, listOf(key)).assert().isEqualTo(AppendOutcome.Voided.of(own))
            }
        }

    @Test
    fun `an expired key its aggregate committed stays its own, and is confirmed by who asked for it`(): Unit =
        runBlocking {
            val first = hold(a)
            reserve(first).assert().isTrue()
            commit(first)
            clock.advance(TTL)
            reserve(hold(b)).assert().isFalse()
            row()!!.text.assert().isEqualTo("""{"conf":{"tenantId":"$TENANT","id":"a","version":1}}""")
            holder().assert().isEqualTo(a)
            confirm(first).lost.assert().isFalse()
        }

    /** #10976: the retry of a creation draws another id, and either attempt may be the one that commits. */
    @Test
    fun `two attempts of one request whose appends meet hold a key together, and the one that commits has it`():
        Unit = runBlocking {
        val first = hold(a, request = "r")
        val retry = hold(b, request = "r")
        reserve(first).assert().isTrue()
        reserve(retry).assert().isTrue()
        reserve(hold(c)).assert().isFalse()
        commit(first)
        (append(retry) as AppendOutcome.AlreadyCommitted).existing.ref.assert().isEqualTo(a)
        keys.abandon(scope, alice.digest, retry).assert().isTrue()
        clock.advance(TTL)
        reserve(hold(c)).assert().isFalse()
        holder().assert().isEqualTo(a)
    }

    @Test
    fun `the confirmation of the attempt that committed drops the hold of the one that did not`(): Unit = runBlocking {
        val first = hold(a, request = "r")
        val retry = hold(b, request = "r")
        reserve(first).assert().isTrue()
        reserve(retry).assert().isTrue()
        commit(retry)
        confirm(retry).lost.assert().isFalse()
        row()!!.conf.assert().isEqualTo(ReservationRow.Conf(b, 1))
        row()!!.holds.assert().isEmpty()
        keys.abandon(scope, alice.digest, first).assert().isFalse()
        holder().assert().isEqualTo(b)
    }

    /**
     * One request sent to two aggregates, in one partition and in two. Where the two appends meet, at most one of them
     * commits, so they hold a key together. Where they do not, both could commit with it, whoever chose the two ids:
     * the second is refused, and takes the key once the first expired, by voiding it. Whether they meet is learnt from
     * what the log does with another request, sent to two aggregates placed alike, not from what the log says of it.
     */
    @Test
    fun `one request sent to two aggregates shares a key where their appends meet, and nowhere else`(): Unit =
        runBlocking {
            val parted = createLog(context, PARTITIONS)
            val rule = KeyReservations(store, parted, clock::millis, TTL)
            for (partition in 0..1) {
                val case = "partitions 0 and $partition"
                val probe = "probe-$partition"
                append(hold(placed("$probe-a", 0), request = probe), on = parted)
                    .assert().describedAs(case).isInstanceOf(AppendOutcome.Committed::class.java)
                val probed = append(hold(placed("$probe-b", partition), request = probe), on = parted)
                val meet = probed is AppendOutcome.AlreadyCommitted
                if (partition == 0) meet.assert().describedAs(case).isTrue()

                val key = ReservationKey(scope.namespace, scope.digestOf(case))
                val first = hold(placed("first-$partition", 0), request = "r-$partition")
                val second = hold(placed("second-$partition", partition), request = "r-$partition")
                rule.reserve(scope, key, first).assert().describedAs(case).isTrue()
                rule.reserve(scope, key, second).assert().describedAs(case).isEqualTo(meet)
                if (!meet) {
                    clock.advance(TTL)
                    rule.reserve(scope, key, second).assert().describedAs(case).isTrue()
                }
                append(second, listOf(key), on = parted)
                    .assert().describedAs(case).isInstanceOf(AppendOutcome.Committed::class.java)
                append(first, listOf(key), on = parted).assert().describedAs(case).isInstanceOf(
                    if (meet) AppendOutcome.AlreadyCommitted::class.java else AppendOutcome.Voided::class.java,
                )
                rule.confirm(scope, key, second.owner, 1, second.id).lost.assert().describedAs(case).isFalse()
                ReservationRows(store).read(scope, key.digest)!!.conf!!.owner
                    .assert().describedAs(case).isEqualTo(second.owner)
            }
        }

    @Test
    fun `an attempt whose request another aggregate voided holds the key no more`(): Unit = runBlocking {
        // Two attempts of `a`, the second committed: whoever judges the key looks both up before it voids either.
        val slow = hold(a, version = 1, request = "slow")
        val fast = hold(a, version = 1, request = "fast")
        reserve(slow).assert().isTrue()
        reserve(fast).assert().isTrue()
        commit(fast)
        clock.advance(TTL)
        reserve(hold(b)).assert().isFalse()
        log.findByRequestId(a, "slow").assert().describedAs("a key that a commit holds voids nobody").isNull()
        holder().assert().isEqualTo(a)
    }

    /** #10976: the hold the commit names is what counts, not that the request committed. */
    @Test
    fun `a hold its request's commit does not name keeps no key`(): Unit = runBlocking {
        val lost = hold(a, request = "r")
        reserve(lost).assert().isTrue()
        val other = hold(a, request = "r")
        reserve(other, bob).assert().isTrue()
        commit(other, reserved = listOf(bob))
        clock.advance(TTL)
        reserve(hold(b)).assert().isTrue()
        holder().assert().isEqualTo(b)
        reserve(hold(b), bob).assert().isFalse()
        holder(bob).assert().isEqualTo(a)
    }

    @Test
    fun `a key its attempt reserved and did not commit is not held by the hold it shares`(): Unit = runBlocking {
        val shared = hold(a)
        reserve(shared, alice).assert().isTrue()
        reserve(shared, bob).assert().isTrue()
        commit(shared, reserved = listOf(bob))
        clock.advance(TTL)
        reserve(hold(b), alice).assert().isTrue()
        reserve(hold(b), bob).assert().isFalse()
    }

    /** #10576: a node dies after it committed and before it released, and nobody confirmed the key either. */
    @Test
    fun `a key a later commit released is not held by the earlier one`(): Unit = runBlocking {
        val first = hold(a)
        reserve(first).assert().isTrue()
        commit(first)
        commit(hold(a, version = 2), reserved = emptyList(), released = listOf(alice))
        clock.advance(TTL)
        holder().assert().isNull()
        val taker = hold(b)
        reserve(taker).assert().isTrue()
        commit(taker)
        // The subscription comes to the first commit only now: the key was given up, so nothing is lost.
        confirm(first).lost.assert().isFalse()
        confirm(taker).lost.assert().isFalse()
        keys.release(scope, alice.digest, a, 2, majority = true).assert().isFalse()
        holder().assert().isEqualTo(b)
    }

    @Test
    fun `a confirmation makes the hold the commit's, once however often it comes`(): Unit = runBlocking {
        val first = hold(a)
        reserve(first).assert().isTrue()
        commit(first)
        repeat(2) { confirm(first).lost.assert().isFalse() }
        row()!!.conf.assert().isEqualTo(ReservationRow.Conf(a, 1))
        row()!!.holds.assert().isEmpty()
        clock.advance(TTL)
        reserve(hold(b)).assert().isFalse()
    }

    @Test
    fun `an own key takes a later attempt's hold, which outlives the confirmation and the release before it`(): Unit =
        runBlocking {
            val first = hold(a)
            reserve(first).assert().isTrue()
            commit(first)
            val later = hold(a, version = 3)
            reserve(later).assert().isTrue()
            // The attempt found its earlier hold standing, and made it the commit's.
            row()!!.conf.assert().isEqualTo(ReservationRow.Conf(a, 1))
            confirm(first).lost.assert().isFalse()
            row()!!.holds.map { it.id }.assert().containsExactly(later.id)
            keys.release(scope, alice.digest, a, 2).assert().isTrue()
            row()!!.conf.assert().isNull()
            row()!!.holds.map { it.id }.assert().containsExactly(later.id)
            keys.abandon(scope, alice.digest, later).assert().isTrue()
            row().assert().isNull()
        }

    /** #10577: the confirmation of an earlier commit comes after the key was released and taken again. */
    @Test
    fun `a confirmation that comes late gives back neither a released key nor one taken since`(): Unit = runBlocking {
        val first = hold(a)
        reserve(first).assert().isTrue()
        commit(first)
        commit(hold(a, version = 2), reserved = emptyList(), released = listOf(alice))
        keys.release(scope, alice.digest, a, 2).assert().isTrue()
        confirm(first).lost.assert().isFalse()
        row().assert().describedAs("a released key stays free").isNull()
        val taker = hold(b)
        reserve(taker).assert().isTrue()
        confirm(first).lost.assert().isFalse()
        row()!!.holds.map { it.id }.assert().containsExactly(taker.id)
    }

    /** #10328: a commit without its hold has no key, and only a release of it since says that this is no loss. */
    @Test
    fun `a commit whose hold is gone lost its key, to who holds it or to nobody`(): Unit = runBlocking {
        val first = hold(a)
        commit(first)
        val free = confirm(first)
        free.lost.assert().isTrue()
        free.holder.assert().isNull()
        row().assert().describedAs("a free key is not taken by a confirmation").isNull()
        val taker = hold(b)
        reserve(taker).assert().isTrue()
        confirm(first).holder.assert().isEqualTo(b)
        commit(taker)
        confirm(taker).lost.assert().isFalse()
        confirm(first).let { it.lost to it.holder }.assert().isEqualTo(true to b)
        // The way out: the aggregate that lost the key releases it.
        commit(hold(a, version = 2), reserved = emptyList(), released = listOf(alice))
        confirm(first).lost.assert().isFalse()
        holder().assert().isEqualTo(b)
    }

    @Test
    fun `a release gives up its aggregate's own, up to its version`(): Unit = runBlocking {
        val first = hold(a, version = 3)
        reserve(first).assert().isTrue()
        keys.release(scope, alice.digest, b, 9).assert().describedAs("another's").isFalse()
        keys.release(scope, alice.digest, a, 2).assert().describedAs("an earlier commit").isFalse()
        keys.release(scope, alice.digest, a, 3).assert().isTrue()
        row().assert().isNull()
        keys.release(scope, alice.digest, a, 3).assert().describedAs("given up already").isFalse()
    }

    @Test
    fun `an abandon gives up its own hold alone, and never a commit's key`(): Unit = runBlocking {
        val first = hold(a, version = 1, request = "first")
        val second = hold(a, version = 1, request = "second")
        reserve(first).assert().isTrue()
        reserve(second).assert().isTrue()
        keys.abandon(scope, alice.digest, first).assert().isTrue()
        keys.abandon(scope, alice.digest, first).assert().isFalse()
        row()!!.holds.map { it.id }.assert().containsExactly(second.id)
        commit(second)
        confirm(second).lost.assert().isFalse()
        keys.abandon(scope, alice.digest, second).assert().isFalse()
        holder().assert().isEqualTo(a)
    }

    @Test
    fun `an import gives a key to its owner without a commit, beside the owner's own attempts`(): Unit = runBlocking {
        val rows = ReservationRows(store)
        rows.import(scope, alice.digest, a).assert().isEqualTo(a)
        rows.import(scope, alice.digest, a).assert().isEqualTo(a)
        rows.import(scope, alice.digest, b).assert().describedAs("who has it").isEqualTo(a)
        clock.advance(TTL)
        reserve(hold(b)).assert().isFalse()
        // An attempt of the owner's own is under way: the import must outlive its abandon.
        val pending = hold(a, request = "pending")
        reserve(pending, bob).assert().isTrue()
        rows.import(scope, bob.digest, b).assert().isEqualTo(a)
        rows.import(scope, bob.digest, a).assert().isEqualTo(a)
        keys.abandon(scope, bob.digest, pending).assert().isTrue()
        holder(bob).assert().isEqualTo(a)
        // What takes an import back takes no commit's key.
        rows.release(scope, alice.digest, a, ReservationRow.IMPORTED).assert().isTrue()
        holder().assert().isNull()
        val committed = hold(a)
        reserve(committed, bob).assert().isTrue()
        commit(committed, reserved = listOf(bob))
        confirm(committed, bob).lost.assert().isFalse()
        rows.release(scope, bob.digest, a, ReservationRow.IMPORTED).assert().isFalse()
        holder(bob).assert().isEqualTo(a)
    }

    @Test
    fun `members a later version adds outlive every change of the row`(): Unit = runBlocking {
        val first = hold(a)
        reserve(first).assert().isTrue()
        val text = row()!!.text
        val later = text.replaceFirst("{", """{"zone":{"n":1.50},""")
            .replace(""""requestId"""", """"node":"n-1","requestId"""")
        store.replace(scope, alice.digest, text, later).assert().isTrue()
        val second = hold(a, version = 2)
        reserve(second).assert().isTrue()
        row()!!.text.assert().contains(""""zone":{"n":1.50}""").contains(""""node":"n-1"""")
        commit(first)
        confirm(first).lost.assert().isFalse()
        row()!!.text.assert().contains(""""zone":{"n":1.50}""").doesNotContain("n-1")
        keys.abandon(scope, alice.digest, second).assert().isTrue()
        row()!!.text.assert().contains(""""zone":{"n":1.50}""")
        keys.release(scope, alice.digest, a, 1).assert().isTrue()
        row().assert().isNull()
    }

    /** #10576's review: the row a taker read changes while it judges, and is the very same text again when it writes. */
    @Test
    fun `a takeover of a row that changed and changed back takes no hold it did not judge`(): Unit = runBlocking {
        val first = hold(a)
        reserve(first).assert().isTrue()
        val text = row()!!.text
        clock.advance(TTL)
        val between = hold(a, request = "between")
        val racing = KeyReservations(
            store,
            Meanwhile(log) {
                reserve(between).assert().isTrue()
                keys.abandon(scope, alice.digest, between).assert().isTrue()
                row()!!.text.assert().isEqualTo(text)
            },
            clock::millis,
            TTL,
        )
        val taker = hold(b)
        racing.reserve(scope, alice, taker).assert().isTrue()
        row()!!.holds.map { it.id }.assert().containsExactly(taker.id)
        append(first).assert().isEqualTo(AppendOutcome.Voided.of(null))
        // The attempt that came and went held nothing by then, so it is nobody's to void.
        log.findByRequestId(a, "between").assert().isNull()
    }

    @Test
    fun `a takeover judges again a row that another attempt joined while it judged`(): Unit = runBlocking {
        val first = hold(a)
        reserve(first).assert().isTrue()
        clock.advance(TTL)
        val joined = hold(a, request = "joined")
        val racing = KeyReservations(store, Meanwhile(log) { reserve(joined).assert().isTrue() }, clock::millis, TTL)
        racing.reserve(scope, alice, hold(b)).assert().describedAs("the row is live again").isFalse()
        row()!!.holds.map { it.id }.assert().containsExactly(first.id, joined.id)
        commit(joined)
    }

    /**
     * Holds expire while attempts of several aggregates reserve, abandon and commit at once: whatever they void of each
     * other, one aggregate commits with the key, it has it, and its confirmation finds it.
     */
    @Test
    fun `of aggregates that take an ever expiring key at once exactly one commits with it`(): Unit = runBlocking {
        val attempts = (1..CONTENDERS).map { hold(type.ref(TENANT, "u-${it % OWNERS}"), request = "r-$it") }
        val committed = coroutineScope {
            attempts.mapIndexed { at, attempt ->
                async(Dispatchers.Default) {
                    val reserved = reserve(attempt)
                    clock.advance(TTL)
                    when {
                        !reserved -> null
                        at % 2 == 0 -> null.also { keys.abandon(scope, alice.digest, attempt) }
                        else -> attempt.takeIf { append(it) is AppendOutcome.Committed }
                    }
                }
            }.awaitAll()
        }.filterNotNull()
        clock.advance(TTL)
        val last = hold(c, request = "last")
        if (reserve(last)) {
            committed.assert().describedAs("nobody else committed with the key").isEmpty()
        } else {
            holder().assert().isEqualTo(committed.map { it.owner }.toSet().single())
            committed.forEach { confirm(it).lost.assert().isFalse() }
        }
    }

    /** [log], where [meanwhile] runs once, before the first request is looked up. */
    private class Meanwhile(private val log: EventLog, private val meanwhile: suspend () -> Unit) : EventLog by log {
        private var ran = false

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
            if (!ran) {
                ran = true
                meanwhile()
            }
            return log.findByRequestId(ref, requestId)
        }
    }

    private companion object {
        const val TENANT = "tenant"
        const val CONTEXT_SUFFIX = 12
        const val PARTITIONS = 4
        const val CONTENDERS = 16
        const val OWNERS = 4
        val TTL = 30.seconds
    }
}
