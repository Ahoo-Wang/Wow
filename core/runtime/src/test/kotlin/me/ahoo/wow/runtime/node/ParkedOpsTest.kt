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

package me.ahoo.wow.runtime.node

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.subscription.Appender
import me.ahoo.wow.runtime.subscription.CART
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.cart
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

class ParkedOpsTest {
    private val log = InMemoryEventLog(partitions = 2)
    private val appender = Appender(log)
    private val ledger = InMemoryFailureLedger()
    private val failing = AtomicBoolean(true)
    private val handled = java.util.concurrent.CopyOnWriteArrayList<String>()

    private val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
        if (entry.ref.id.startsWith("x") && failing.get()) error("${entry.ref.id} is broken")
        handled += "${entry.ref.id}@${entry.version}"
    }
    private val spec = ParkedRetrySpec(maxRetries = 2, initialBackoff = 1.hours, claimTtl = 1.seconds)
    private val options = testOptions(
        maxAttempts = 1
    ).copyWith(parked = ParkedRetryOptions(spec, scanInterval = 1.hours))
    private val runtime = SubscriptionRuntime(
        testGroup("group"),
        log,
        InMemoryCheckpointStore(),
        ledger,
        listOf(subscription),
        options
    )
    private val ops = ParkedOps { listOf(ParkedOps.Scope.of(runtime)) }

    @Test
    fun `an operator retries and skips the entries of the partitions this node runs at once`(): Unit = runBlocking {
        appender.append("x1")
        appender.append("x2")
        runtime.start(setOf(0, 1))
        eventually { ledger.list(ID).size == 2 }

        val view = ops.get(ID, cart("x1"))!!
        view.spec.assert().isEqualTo(spec)
        view.status.assert().isEqualTo(ParkedView.Status.SCHEDULED)
        view.nextRetryAt.assert().isEqualTo(view.entry.failedAt + 1.hours.inWholeMilliseconds)
        ops.retry(ID, cart("x1")).assert().isEqualTo(ParkedOps.Outcome.PARKED)
        failing.set(false)
        ops.retry(ID, cart("x1")).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
        ops.retry(ID, cart("x1")).assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
        val x2 = ledger.parked(ID, cart("x2"))!!.parkingId
        ops.skip(ID, cart("x2"), "another").assert().isEqualTo(ParkedOps.Outcome.STALE)
        ops.skip(ID, cart("x2"), x2).assert().isEqualTo(ParkedOps.Outcome.RESOLVED)
        ops.skip(ID, cart("x2"), x2).assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
        handled.assert().containsExactly("x1@1")
        ops.get(ID, cart("x1")).assert().isNull()
        ops.get(SubscriptionId("shop", "unknown"), cart("x1")).assert().isNull()
        runtime.stop()
    }

    @Test
    fun `a skip racing a repark is refused in the ledger's write, never left on the new parking`(): Unit = runBlocking {
        val inner = InMemoryFailureLedger()
        var racing: suspend () -> Unit = {}
        // A retry that failed again parks the aggregate anew between the operator's read and the ledger's write.
        val racy = object : FailureLedger by inner {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                if (before != null && after != null && after.request != before.request) racing()
                return inner.replace(before, after)
            }
        }
        val runtime =
            SubscriptionRuntime(testGroup("group"), log, InMemoryCheckpointStore(), racy, listOf(subscription), options)
        val ops = ParkedOps { listOf(ParkedOps.Scope.of(runtime)) }
        val ref = cart("x1")
        val first = ParkedAggregate.of(ID, ref, 0, 1, "broken", FIRST)
        ParkedAggregates(inner).park(first)
        racing = {
            ParkedAggregates(inner).repark(first.token, ParkedAggregate.of(ID, ref, 0, 1, "failed again", FIRST + 1))
        }

        ops.skip(ID, ref, first.parkingId).assert().isEqualTo(ParkedOps.Outcome.STALE)

        inner.parked(ID, ref)!!.request.assert().isNull()
    }

    @Test
    fun `an operator's change that applied nothing is told stale only when the entry holds another parking`():
        Unit = runBlocking {
        val ref = cart("x1")
        ops.missed(ID, ref, "park-1").assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
        ParkedAggregates(ledger).park(ParkedAggregate.of(ID, ref, 0, 1, "broken", FIRST, parkingId = "park-1"))
        ops.missed(ID, ref, "park-2").assert().isEqualTo(ParkedOps.Outcome.STALE)
        ops.missed(ID, ref, "park-1").assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
        ops.missed(ID, ref, null).assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
    }

    @Test
    fun `an action that names a blank parking is refused before the ledger is read`(): Unit = runBlocking {
        val unread = ParkedOps { error("No action on a blank parking reads the ledger.") }
        val ref = cart("x1")
        listOf("", "  ").forEach { blank ->
            assertThrows<IllegalArgumentException> { unread.skip(ID, ref, blank) }
            assertThrows<IllegalArgumentException> { unread.retry(ID, ref, blank) }
            assertThrows<IllegalArgumentException> { unread.markRecoverable(ID, ref, Recoverable.UNKNOWN, blank) }
            assertThrows<IllegalArgumentException> { unread.applyRetrySpec(ID, ref, null, blank) }
            assertThrows<IllegalArgumentException> { unread.missed(ID, ref, blank) }
        }
    }

    @Test
    fun `an entry of a partition another node runs is left as a request for it`(): Unit = runBlocking {
        park("x1")
        ops.retry(ID, cart("x1")).assert().isEqualTo(ParkedOps.Outcome.REQUESTED)
        ledger.parked(ID, cart("x1"))!!.request.assert().isEqualTo(LedgerRequest.RETRY)
        ops.skip(ID, cart("x1"), ledger.parked(ID, cart("x1"))!!.parkingId).assert()
            .isEqualTo(ParkedOps.Outcome.REQUESTED)
        ops.get(ID, cart("x1"))!!.entry.request.assert().isEqualTo(LedgerRequest.SKIP)
        ops.retry(ID, cart("absent")).assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
        ops.skip(ID, cart("absent"), "park-1").assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
    }

    @Test
    fun `an operator marks an entry and applies a spec to it`(): Unit = runBlocking {
        park("x1")
        ops.markRecoverable(ID, cart("x1"), Recoverable.UNRECOVERABLE)!!.status
            .assert().isEqualTo(ParkedView.Status.UNRECOVERABLE)
        ops.markRecoverable(ID, cart("x1"), Recoverable.RECOVERABLE)!!.status
            .assert().isEqualTo(ParkedView.Status.SCHEDULED)
        val none = ParkedRetrySpec(maxRetries = 0)
        val applied = ops.applyRetrySpec(ID, cart("x1"), none)!!
        applied.spec.assert().isEqualTo(none)
        applied.status.assert().isEqualTo(ParkedView.Status.EXHAUSTED)
        applied.nextRetryAt.assert().isNull()
        ops.applyRetrySpec(ID, cart("x1"), null)!!.spec.assert().isEqualTo(spec)
        ops.markRecoverable(ID, cart("absent"), Recoverable.RECOVERABLE).assert().isNull()
        ops.applyRetrySpec(ID, cart("absent"), none).assert().isNull()
        ParkedAggregates(ledger).park(ParkedAggregate.of(ID, cart("gone"), 0, 1, "gone", 0, skipOnly = true))
        ops.get(ID, cart("gone"))!!.status.assert().isEqualTo(ParkedView.Status.UNRECOVERABLE)
    }

    @Test
    fun `entries are listed in pages by subscription and aggregate`(): Unit = runBlocking {
        val other = Subscription("$NAME.other", SubscriptionFilter("shop")) { }
        val runtimes =
            SubscriptionRuntime(testGroup("group"), log, InMemoryCheckpointStore(), ledger, listOf(subscription, other))
        val listing = ParkedOps { listOf(ParkedOps.Scope.of(runtimes)) }
        listing.subscriptions.assert().containsExactly(ID, OTHER)
        listOf("c", "a", "b").forEach { park(it) }
        listOf("z", "y").forEach { park(it, subscription = OTHER) }

        val first = listing.list(limit = 2)
        first.entries.map { it.entry.ref.id }.assert().containsExactly("a", "b")
        first.next.assert().isEqualTo(ParkedKey(ID, cart("b")))
        val second = listing.list(after = first.next, limit = 2)
        second.entries.map { it.id to it.entry.ref.id }.assert().containsExactly(ID to "c", OTHER to "y")
        val third = listing.list(after = second.next, limit = 2)
        third.entries.map { it.entry.ref.id }.assert().containsExactly("z")
        third.next.assert().isNull()
        listing.list(subscription = OTHER).entries.map { it.entry.ref.id }.assert().containsExactly("y", "z")
        listing.list(subscription = ID, after = ParkedKey(ID, cart("a"))).entries.map { it.entry.ref.id }
            .assert().containsExactly("b", "c")
        listing.list(subscription = SubscriptionId("shop", "none")).entries.assert().isEmpty()
        assertThrownBy<IllegalArgumentException> { runBlocking { listing.list(limit = 0) } }
    }

    @Test
    fun `each context's subscription of one name is found by its context`(): Unit = runBlocking {
        val shop = InMemoryFailureLedger()
        val stock = InMemoryFailureLedger()
        val stockType = AggregateType("stock", "item")
        val shopRuntime = SubscriptionRuntime(
            testGroup("shop"),
            log,
            InMemoryCheckpointStore(),
            shop,
            listOf(Subscription("wow.snapshot", SubscriptionFilter("shop")) { }),
        )
        val stockRuntime = SubscriptionRuntime(
            testGroup("stock"),
            log,
            InMemoryCheckpointStore(),
            stock,
            listOf(Subscription("wow.snapshot", SubscriptionFilter("stock")) { }),
        )
        // Both ledgers hold an entry of the stock item, as when two contexts share one table.
        val item = stockType.ref("t", "i")
        ParkedAggregates(
            shop
        ).park(ParkedAggregate.of(SubscriptionId("shop", "wow.snapshot"), item, 0, 1, "in the shop's", 0))
        ParkedAggregates(
            stock
        ).park(ParkedAggregate.of(SubscriptionId("stock", "wow.snapshot"), item, 0, 1, "in the stock's", 0))
        val both = ParkedOps { listOf(ParkedOps.Scope.of(shopRuntime), ParkedOps.Scope.of(stockRuntime)) }
        val shopSnapshot = SubscriptionId("shop", "wow.snapshot")
        val stockSnapshot = SubscriptionId("stock", "wow.snapshot")
        both.get(stockSnapshot, item)!!.entry.reason.assert().isEqualTo("in the stock's")
        both.get(shopSnapshot, item)!!.entry.reason.assert().isEqualTo("in the shop's")
        both.get(stockSnapshot, item)!!.context.assert().isEqualTo("stock")
        both.list(stockSnapshot).entries.map { it.entry.reason }.assert().containsExactly("in the stock's")
        both.skip(stockSnapshot, item, stock.parked(stockSnapshot, item)!!.parkingId).assert()
            .isEqualTo(ParkedOps.Outcome.REQUESTED)
        stock.parked(stockSnapshot, item)!!.request.assert().isEqualTo(LedgerRequest.SKIP)
        shop.parked(shopSnapshot, item)!!.request.assert().isNull()
        both.get(SubscriptionId("other", "wow.snapshot"), item).assert().isNull()
        both.subscriptions.assert().containsExactly(shopSnapshot, stockSnapshot)
    }

    @Test
    fun `each context's subscription of one name is counted apart, by its group, up to a cap`(): Unit = runBlocking {
        val shop = InMemoryFailureLedger()
        val stock = InMemoryFailureLedger()
        fun runtime(group: String, ledger: InMemoryFailureLedger) = SubscriptionRuntime(
            testGroup(group),
            log,
            InMemoryCheckpointStore(),
            ledger,
            listOf(Subscription("wow.snapshot", SubscriptionFilter(group)) { }),
        )
        repeat(
            3
        ) {
            ParkedAggregates(shop).park(
                ParkedAggregate.of(SubscriptionId("shop", "wow.snapshot"), CART.ref("t", "c-$it"), 0, 1, "failed", 0),
            )
        }
        ParkedAggregates(stock).park(
            ParkedAggregate.of(
                SubscriptionId("stock", "wow.snapshot"),
                AggregateType("stock", "item").ref("t", "i"),
                0,
                1,
                "failed",
                0,
            ),
        )
        val both =
            ParkedOps { listOf(ParkedOps.Scope.of(runtime("shop", shop)), ParkedOps.Scope.of(runtime("stock", stock))) }
        val shopSnapshot = ParkedSubscription(testGroup("shop"), "wow.snapshot")
        val stockSnapshot = ParkedSubscription(testGroup("stock"), "wow.snapshot")
        both.groupedSubscriptions.assert().containsExactly(shopSnapshot, stockSnapshot)
        both.count(shopSnapshot, 10).assert().isEqualTo(3)
        both.count(stockSnapshot, 10).assert().isEqualTo(1)
        both.count(shopSnapshot, 2).assert().isEqualTo(2)
        both.count(ParkedSubscription(testGroup("other"), "wow.snapshot"), 10).assert().isZero()
        assertThrownBy<IllegalArgumentException> { runBlocking { both.count(shopSnapshot, 0) } }
    }

    @Test
    fun `two log groups of one context are counted and listed apart, by the groups they are shown as`(): Unit =
        runBlocking {
            // Both keep their checkpoints under the context's name (#11118): the shown group alone tells them apart.
            val shop = InMemoryFailureLedger()
            val archive = InMemoryFailureLedger()
            fun runtime(ledger: InMemoryFailureLedger, shown: String) = SubscriptionRuntime(
                testGroup("shop"),
                log,
                InMemoryCheckpointStore(),
                ledger,
                listOf(Subscription("wow.snapshot", SubscriptionFilter("shop")) { }),
                shown = testGroup(shown),
            )
            suspend fun left(ledger: InMemoryFailureLedger, id: String) = ParkedAggregates(ledger).park(
                ParkedAggregate.of(SubscriptionId("shop", "wow.snapshot"), CART.ref("t", id), 0, 1, "failed", 0),
            )
            left(shop, "a")
            left(archive, "b")
            left(archive, "c")
            val both = ParkedOps.of(listOf(runtime(shop, "shop"), runtime(archive, "shop#archive")))
            val inShop = ParkedSubscription(testGroup("shop"), "wow.snapshot")
            val inArchive = ParkedSubscription(testGroup("shop#archive"), "wow.snapshot")

            both.groupedSubscriptions.assert().containsExactly(inShop, inArchive)
            both.count(inShop, 10).assert().isEqualTo(1)
            both.count(inArchive, 10).assert().isEqualTo(2)
            both.list(SubscriptionId("shop", "wow.snapshot")).entries.map { it.entry.ref.id to it.group }.assert()
                .containsExactly("a" to inShop.group, "b" to inArchive.group, "c" to inArchive.group)
        }

    @Test
    fun `unfenced ops follow concurrent replacements while fenced skip rejects same-ms reparks`(): Unit = runBlocking {
        val inner = InMemoryFailureLedger()
        val ref = cart("amend-race")
        val first = ParkedAggregate.of(ID, ref, 0, 1, "first", FIRST)
        val second = ParkedAggregate.of(ID, ref, 0, 1, "second", FIRST)
        val third = ParkedAggregate.of(ID, ref, 0, 1, "third", FIRST)
        val fourth = ParkedAggregate.of(ID, ref, 0, 1, "fourth", FIRST)
        var onWrite: (suspend () -> Unit)? = null
        val racy = object : FailureLedger by inner {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                onWrite?.also { onWrite = null }?.invoke()
                return inner.replace(before, after)
            }
        }
        val runtime =
            SubscriptionRuntime(testGroup("group"), log, InMemoryCheckpointStore(), racy, listOf(subscription), options)
        val ops = ParkedOps { listOf(ParkedOps.Scope.of(runtime)) }

        // 1) markRecoverable racing F1 -> F2 lands on F2.
        ParkedAggregates(inner).park(first)
        onWrite = { ParkedAggregates(inner).repark(first.token, second) }
        val marked = ops.markRecoverable(ID, ref, Recoverable.UNRECOVERABLE)!!
        marked.entry.parkingId.assert().isEqualTo(second.parkingId)
        marked.entry.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        marked.entry.failedAt.assert().isEqualTo(FIRST + 1)

        // 2) The entry holds another parking now, so a stale skip naming the first one is refused.
        ops.skip(ID, ref, first.parkingId).assert().isEqualTo(ParkedOps.Outcome.STALE)

        // 3) applyRetrySpec racing F2 -> F3 lands on F3.
        val customSpec = ParkedRetrySpec(maxRetries = 5)
        onWrite = { ParkedAggregates(inner).repark(second.token, third) }
        val applied = ops.applyRetrySpec(ID, ref, customSpec)!!
        applied.entry.parkingId.assert().isEqualTo(third.parkingId)
        applied.entry.retrySpec.assert().isEqualTo(customSpec)

        // 4) Unfenced retry request racing F3 -> F4 lands on F4.
        onWrite = { ParkedAggregates(inner).repark(third.token, fourth) }
        ops.retry(ID, ref).assert().isEqualTo(ParkedOps.Outcome.REQUESTED)
        inner.parked(ID, ref)!!.let {
            it.parkingId.assert().isEqualTo(fourth.parkingId)
            it.request.assert().isEqualTo(LedgerRequest.RETRY)
        }

        // 5) Unfenced markRecoverable/retry racing a concurrent resolve returns null / NOT_PARKED.
        onWrite = { ParkedAggregates(inner).resolve(fourth.token) }
        ops.markRecoverable(ID, ref, Recoverable.RECOVERABLE).assert().isNull()
        ops.retry(ID, ref).assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
    }

    @Test
    fun `same-millisecond re-parking after resolve must refuse stale actions targeting the first parking`(): Unit =
        runBlocking {
            val ledger = InMemoryFailureLedger()
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                log,
                InMemoryCheckpointStore(),
                ledger,
                listOf(subscription),
                options,
            )
            val ops = ParkedOps { listOf(ParkedOps.Scope.of(runtime)) }
            val ref = cart("same-ms")
            val first = ParkedAggregate.of(ID, ref, 0, 1, "first", FIRST, parkingId = "park-a")
            val second = ParkedAggregate.of(ID, ref, 0, 2, "second", FIRST, parkingId = "park-b")

            // Park A, resolve A (simulating successful retry), then park B in the exact same millisecond.
            ParkedAggregates(ledger).park(first)
            ParkedAggregates(ledger).resolve(first.token)
            ParkedAggregates(ledger).park(second)
            val held = ledger.parked(ID, ref)!!
            held.parkingId.assert().isEqualTo("park-b")
            held.failedAt.assert().describedAs("the two parkings share their time").isEqualTo(first.failedAt)

            // Every action targeting A must be refused as STALE and leave B untouched.
            ops.skip(ID, ref, "park-a").assert().isEqualTo(ParkedOps.Outcome.STALE)
            ops.retry(ID, ref, "park-a").assert().isEqualTo(ParkedOps.Outcome.STALE)
            ops.markRecoverable(ID, ref, Recoverable.UNRECOVERABLE, "park-a").assert().isNull()
            ops.applyRetrySpec(ID, ref, ParkedRetrySpec(maxRetries = 0), "park-a").assert().isNull()
            ops.missed(ID, ref, "park-a").assert().isEqualTo(ParkedOps.Outcome.STALE)
            ledger.parked(ID, ref).assert().isEqualTo(held)
            // One targeting B is taken.
            ops.markRecoverable(ID, ref, Recoverable.UNRECOVERABLE, "park-b")!!.entry.recoverable.assert()
                .isEqualTo(Recoverable.UNRECOVERABLE)
            ops.skip(ID, ref, "park-b").assert().isEqualTo(ParkedOps.Outcome.REQUESTED)
        }

    @Test
    fun `unfenced ops return null or NOT_PARKED when continuous replacement exhausts retries`(): Unit = runBlocking {
        val inner = InMemoryFailureLedger()
        val ref = cart("amend-churn")
        ParkedAggregates(inner).park(ParkedAggregate.of(ID, ref, 0, 1, "initial", FIRST))
        var counter = 0
        val churn = object : FailureLedger by inner {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                if (before != null && after != null) {
                    val next = ParkedAggregate.of(ID, ref, 0, 1, "churn-${++counter}", FIRST)
                    ParkedAggregates(inner).repark(before.token, next)
                }
                return inner.replace(before, after)
            }
        }
        val churnRuntime = SubscriptionRuntime(
            testGroup("group"),
            log,
            InMemoryCheckpointStore(),
            churn,
            listOf(subscription),
            options,
        )
        val churnOps = ParkedOps { listOf(ParkedOps.Scope.of(churnRuntime)) }
        churnOps.markRecoverable(ID, ref, Recoverable.RECOVERABLE).assert().isNull()
        churnOps.retry(ID, ref).assert().isEqualTo(ParkedOps.Outcome.NOT_PARKED)
    }

    private suspend fun park(id: String, subscription: SubscriptionId = ID) {
        ParkedAggregates(ledger).park(
            ParkedAggregate.of(subscription, CART.ref("t", id), 0, 1, "$id failed", 1_700_000_000_000L),
        )
    }

    private companion object {
        const val FIRST = 1_700_000_000_000L
        const val NAME = "ops"
        val ID = SubscriptionId("shop", NAME)
        val OTHER = SubscriptionId("shop", "$NAME.other")
    }
}
