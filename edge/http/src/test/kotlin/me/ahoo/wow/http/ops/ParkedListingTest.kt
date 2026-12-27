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

package me.ahoo.wow.http.ops

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.node.ListingKeys
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.tck.MutableClock
import org.junit.jupiter.api.Test
import java.util.Base64
import kotlin.experimental.xor
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * How a listing goes on from page to page over the nodes of a service, each a [ParkedListing] with a key of its own,
 * over one lease store and one ledger. An entry whose id says `hidden` is one the caller may not read. A page judges
 * [ParkedListing.SCANNED] entries at most, unless a test says otherwise.
 */
class ParkedListingTest {
    private val ledger = CountedLedger(InMemoryFailureLedger())
    private val clock = MutableClock()
    private val time = TestTimeSource()
    private val leases = InMemoryLeaseStore(clock)

    /** The ids judged, in order. */
    private val judged = ArrayList<String>()

    private fun keysOf(node: String) =
        ListingKeys("shop-service", node, { "$node.internal:7070" }, { listOf(leases) }, time)

    private fun opsOf(subscriptions: List<String>, ledger: FailureLedger): ParkedOps = ParkedOps.of(
        listOf(
            SubscriptionRuntime(
                testGroup("group"),
                InMemoryEventLog(partitions = 2),
                InMemoryCheckpointStore(),
                ledger,
                subscriptions.map { Subscription(it, SubscriptionFilter("shop")) { } },
            ),
        ),
    )

    private fun node(
        name: String,
        vararg subscriptions: String = arrayOf(S1),
        keys: ListingKeys = keysOf(name),
        ledger: FailureLedger = this.ledger,
        budget: () -> Int = { ParkedListing.SCANNED },
    ): ParkedListing = ParkedListing(opsOf(subscriptions.toList(), ledger), keys, budget, time)

    private suspend fun ParkedListing.read(
        after: String? = null,
        limit: Int = 100,
        filter: String? = null,
        caller: Caller = ALICE,
    ): ParkedListing.Page? =
        page(caller, filter?.let { SubscriptionId("shop", it) }, after, limit) { ref ->
            judged += ref.id
            "hidden" !in ref.id
        }

    private fun ParkedListing.Page.ids(): List<String> = entries.map { it.entry.ref.id }

    private suspend fun park(
        id: String,
        subscription: String = S1,
        ref: AggregateRef = CART.ref(TENANT, id),
        ledger: FailureLedger = this.ledger,
    ) {
        ledger.replace(null, ParkedAggregate(SubscriptionId("shop", subscription), ref, 0, 1, "$id failed", 1L))
    }

    private suspend fun hide(count: Int) = repeat(count) { park("b-hidden-%06d".format(it)) }

    private suspend fun resolve(id: String) {
        val row = ledger.row(SubscriptionId("shop", S1), CART.ref(TENANT, id))!!
        ledger.replace(row, null).assert().isTrue()
    }

    private fun bytesOf(cursor: String): ByteArray = Base64.getUrlDecoder().decode(cursor)

    private fun cursorOf(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /** A position in the clear, as an earlier release wrote one and a caller could write any. */
    private fun plainCursorOf(id: String): String =
        cursorOf(listOf("shop", S1, "shop", "cart", TENANT, id).joinToString("\u0000").toByteArray())

    @Test
    fun `another node goes on past a page of entries that it hides`() = runTest {
        hide(1_500)
        park("c-mine")
        val nodes = listOf(node("node-a"), node("node-b"))

        val first = nodes[0].read()!!
        first.ids().assert().isEmpty()
        val second = nodes[1].read(first.next)!!
        second.ids().assert().containsExactly("c-mine")
        second.next.assert().isNull()
        judged.size.assert().isEqualTo(1_501)

        // It is the keys the nodes share that let them: a node on its own takes the cursor for one made up.
        node("node-c", keys = ListingKeys.local()).read(first.next).assert().isNull()
    }

    @Test
    fun `a listing goes on when the node that began it is gone, until its key's record expires`() = runTest {
        hide(1_500)
        park("c-mine")
        val next = node("node-a").read()!!.next
        // node-a crashed: it took nothing back, and never comes again.
        clock.advance(29.minutes)
        time += 29.minutes
        val started = node("node-b")
        started.read(next)!!.ids().assert().containsExactly("c-mine")

        clock.advance(32.minutes)
        time += 32.minutes
        listOf(started, node("node-c")).forEach { it.read(next).assert().isNull() }
        val again = started.read()!!
        started.read(again.next)!!.ids().assert().containsExactly("c-mine")
    }

    @Test
    fun `a cursor that was altered, made up or given to another listing opens none`() = runTest {
        hide(1_500)
        val node = node("node-a", S1, S2)
        val other = node("node-b", S1, S2)
        val next = node.read()!!.next!!
        val bytes = bytesOf(next)
        judged.clear()

        bytes.indices.forEach { index ->
            val altered = bytes.copyOf().also { it[index] = it[index] xor 1 }
            other.read(cursorOf(altered)).assert().describedAs("byte $index").isNull()
        }
        val short = listOf(0, 1, 9, 21, 36, 37, bytes.size - 1).map { cursorOf(bytes.copyOf(it)) }
        val clear = listOf("a", "b-hidden-000500", "c-mine").map(::plainCursorOf)
        val counted = listOf("1", "1000", "100000").map { "p1.${cursorOf(it.toByteArray())}" }
        (short + clear + counted + listOf("p1.", "not base64", "$next$next", "$next=")).forEach { cursor ->
            node.read(cursor).assert().describedAs(cursor).isNull()
        }
        // Another subscription's listing, every subscription's, another tenant's, every tenant's.
        node.read(next, filter = S1).assert().isNull()
        node.read(next, caller = BOB_ELSEWHERE).assert().isNull()
        node.read(next, caller = ROOT).assert().isNull()
        val filtered = node.read(filter = S1)!!.next
        judged.clear()
        node.read(filtered).assert().isNull()
        node.read(filtered, filter = S2).assert().isNull()

        // Nothing was read for any of them, and the cursor itself still opens.
        judged.assert().isEmpty()
        other.read(next)!!.next.assert().isNull()
    }

    @Test
    fun `entries that go or come meanwhile, the one a page ended on among them, move nothing`() = runTest {
        hide(1_000)
        park("c-mine")
        val node = node("node-a")
        val next = node.read()!!.next
        judged.last().assert().isEqualTo("b-hidden-000999")

        resolve("b-hidden-000500")
        node.read(next)!!.ids().assert().containsExactly("c-mine")
        resolve("b-hidden-000999")
        park("b-hidden-000500")
        park("a-later")
        node.read(next)!!.ids().assert().containsExactly("c-mine")
    }

    @Test
    fun `a node that does not serve what is left of a listing has it sent to one that does`() = runTest {
        park("x1")
        listOf("x2", "y2").forEach { park(it, S2) }
        listOf("x3", "y3").forEach { park(it, S3) }
        val old = node("node-old", S1, S3)
        val new = node("node-new", S1, S2, S3)

        // The page ends within the subscription the old node does not serve.
        val first = new.read(limit = 2)!!
        first.ids().assert().containsExactly("x1", "x2")
        val refused = runCatching { old.read(first.next, limit = 2) }.exceptionOrNull() as ProblemException
        refused.problem.status.assert().isEqualTo(503)
        refused.problem.retryAfterHeader.assert().isEqualTo(1L)
        refused.problem.members().toString().assert().doesNotContain(S2, "shop", "x2", "y2")
        // Nor does it before that subscription, whose entries it would pass over.
        val before = new.read(limit = 1)!!
        runCatching { old.read(before.next) }.exceptionOrNull().assert().isInstanceOf(ProblemException::class.java)
        val second = new.read(first.next, limit = 2)!!
        second.ids().assert().containsExactly("y2", "x3")
        // Once it is done, the old node goes on.
        old.read(second.next, limit = 2)!!.let {
            it.ids().assert().containsExactly("y3")
            it.next.assert().isNull()
        }

        // The other way round: a node that serves more lists that too.
        val begun = old.read(limit = 2)!!
        begun.ids().assert().containsExactly("x1", "x3")
        val rest = new.read(begun.next)!!
        rest.ids().assert().containsExactly("y3", "x2", "y2")
        rest.next.assert().isNull()

        // Of one subscription alone, too; a node that does not serve it lists none of it from the start.
        val one = new.read(limit = 1, filter = S2)!!
        runCatching { old.read(one.next, filter = S2) }.exceptionOrNull().assert()
            .isInstanceOf(ProblemException::class.java)
        new.read(one.next, filter = S2)!!.ids().assert().containsExactly("y2")
        old.read(filter = S2)!!.let {
            it.entries.assert().isEmpty()
            it.next.assert().isNull()
        }
    }

    @Test
    fun `a page however deep costs what the first one does, and an entry is judged once`() = runTest {
        hide(100_001)
        val node = node("node-a")
        val reads = ArrayList<Int>()
        var next: String? = null
        do {
            val before = ledger.lists
            next = node.read(next)!!.next
            reads += ledger.lists - before
        } while (next != null)

        judged.size.assert().isEqualTo(100_001)
        judged.toSet().size.assert().isEqualTo(100_001)
        reads.size.assert().isEqualTo(101)
        reads.dropLast(1).distinct().assert().containsExactly(10)
        reads.last().assert().isEqualTo(1)
    }

    @Test
    fun `how many entries a page judges is drawn for each, within its bounds`() = runTest {
        hide(2_500)
        val node = ParkedListing(opsOf(listOf(S1), ledger), keysOf("node-a"), time = time)
        val counts = List(30) {
            judged.clear()
            node.read()!!.next.assert().isNotNull()
            judged.size
        }
        counts.forEach { it.assert().isBetween(1_000, 1_999) }
        (counts.distinct().size > 1).assert().isTrue()
    }

    @Test
    fun `a page whose entries are slow to judge ends in time, one entry on at the least`() = runTest {
        hide(5)
        val node = node("node-a")
        suspend fun slowly(after: String?, each: Int) = node.page(ALICE, null, after, 100) { ref ->
            time += each.seconds
            judged += ref.id
            false
        }!!
        val first = slowly(null, each = 2)
        judged.size.assert().isEqualTo(3)
        val second = slowly(first.next, each = 60)
        judged.size.assert().isEqualTo(4)
        slowly(second.next, each = 0).next.assert().isNull()
        judged.distinct().size.assert().isEqualTo(5)
    }

    @Test
    fun `a cursor's length tells nothing of the entry it stands at, nor does the cursor where it stands`() = runTest {
        // The longest tenant and id admission lets in, and short ones.
        val long = CART.ref("租".repeat(256), "b-hidden" + "é".repeat(248))
        val short = CART.ref(TENANT, "b-hidden")
        mapOf(1 to 2_048, 27 to 2_048, 28 to 4_096, 230 to 4_096, 300 to 6_144).forEach { (count, plain) ->
            val subscriptions = Array(count) { "s%03d".format(it) }
            listOf(long, short).forEach { hidden ->
                val held = InMemoryFailureLedger()
                park("hidden", subscriptions.first(), hidden, held)
                park("z-mine", subscriptions.last(), CART.ref(hidden.tenantId, "z-mine"), held)
                val nodes = listOf("node-a", "node-b").map {
                    node(it, *subscriptions, ledger = held, budget = { 1 })
                }
                val cursors = List(2) { nodes[0].read(caller = ROOT)!!.next!! }
                cursors.map { bytesOf(it).size }.assert().describedAs("$count subscriptions")
                    .containsExactly(21 + plain + 16, 21 + plain + 16)
                cursors.distinct().size.assert().isEqualTo(2)
                nodes[1].read(cursors[0], caller = ROOT)!!.ids().assert().containsExactly("z-mine")
            }
        }
    }

    @Test
    fun `a full page tells of a next one only when it shows something, wherever that is`() = runTest {
        park("a-mine")
        park("b-hidden", S2)
        val node = node("node-a", S1, S2, S3)
        node.read(limit = 1)!!.let {
            it.ids().assert().containsExactly("a-mine")
            it.next.assert().isNull()
        }

        park("c-mine", S3)
        val first = node.read(limit = 1)!!
        first.ids().assert().containsExactly("a-mine")
        // What was hidden between the two is judged again: the cursor stands at the last entry shown.
        judged.clear()
        val second = node.read(first.next, limit = 1)!!
        judged.assert().containsExactly("b-hidden", "c-mine")
        second.ids().assert().containsExactly("c-mine")
        second.next.assert().isNull()
    }

    /** [ledger], its lists counted. */
    private class CountedLedger(private val ledger: FailureLedger) : FailureLedger by ledger {
        var lists = 0
            private set

        override suspend fun list(
            subscription: SubscriptionId,
            after: AggregateRef?,
            limit: Int,
            tenantId: String?,
        ): List<ParkedAggregate> {
            lists++
            return ledger.list(subscription, after, limit, tenantId)
        }
    }

    private companion object {
        const val S1 = "s1"
        const val S2 = "s2"
        const val S3 = "s3"
        val CART = AggregateType("shop", "cart")
        val ALICE = Caller(tenantId = TENANT, scope = Scope("alice"), subject = "alice")
        val BOB_ELSEWHERE = Caller(tenantId = "other", scope = Scope("bob"), subject = "bob")
        val ROOT = Caller(tenantId = TENANT, scope = Scope.NONE, subject = "root", crossScope = true)
    }
}
