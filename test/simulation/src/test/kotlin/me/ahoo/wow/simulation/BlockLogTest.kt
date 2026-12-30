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

package me.ahoo.wow.simulation

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.simulation.BlockStore.Rules
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.tck.log.EventLogSpec
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The kit's cases of several writers and of sequences a backend leaves unused, held to a log that gives its sequences
 * out ahead of its writes ([BlockLog]): the contract's log passes them, and each wrong rule fails the case of a held
 * writer at the assertion that holds it (#8430). A contract spec that no wrong log fails would prove nothing.
 */
class BlockLogTest {
    private fun spec(
        rules: Rules,
        holds: Boolean = true,
        wrapped: (EventLog) -> EventLog = { it },
    ): EventLogSpec = object : EventLogSpec() {
        override fun refused(stream: EventStreamRecord): EventStreamRecord? = null

        override fun unwritableType(context: String, partitions: Int, unwritable: AggregateType): EventLog? = null

        override fun failingReadAfterWrite(context: String, partitions: Int): EventLog? = null

        override fun losingAnswer(context: String, partitions: Int, lost: () -> Unit): EventLog? = null

        /** It writes to memory over no connection: there is none to cut mid-write. */
        override fun disconnectingWrite(context: String, partitions: Int, disconnected: () -> Unit): EventLog? = null

        /** A [BlockStore] takes no committed entry back: it leaves sequences unused, and loses none. */
        override suspend fun removeEntry(log: EventLog, entry: LogEntry): Boolean = false

        override fun createSnapshots(context: String): SnapshotStore? = null

        private val stores = ConcurrentHashMap<String, BlockStore>()
        private val nodes = AtomicInteger()

        private fun store(context: String) = stores.computeIfAbsent(context) { BlockStore(rules) }

        override fun createLog(context: String, partitions: Int): EventLog =
            wrapped(BlockLog(store(context), nodes.incrementAndGet(), partitions))

        override val opensOneStorePerContext: Boolean = true

        /** A node that keeps its creation claims keys a request within a partition, as MongoDB does. */
        override val requestKeySpansType: Boolean = rules != Rules.NODE_CLAIMS

        override fun holdingLog(context: String, partitions: Int, hold: () -> Unit): EventLog =
            BlockLog(store(context), nodes.incrementAndGet(), partitions, if (holds) hold else ({}))

        /** A wrong log's tail never gives what it skipped: the case need not wait long to see it. */
        override val tailTimeout: Duration = 3.seconds
    }

    @Test
    fun `a log that keeps the contract passes the case of a writer held in flight`() {
        spec(
            Rules.CORRECT
        ).`a tail across nodes delivers every commit once and in order, past a writer held in flight`()
    }

    /** Each wrong log fails the case at the one assertion that holds the rule it breaks, and at no other first. */
    private fun assertFailsAt(spec: EventLogSpec, assertion: String) {
        assertThrows<AssertionError> {
            spec.`a tail across nodes delivers every commit once and in order, past a writer held in flight`()
        }.message.assert().contains(assertion)
    }

    @Test
    fun `a holding log whose writes never reach the hold fails the case`() =
        assertFailsAt(spec(Rules.CORRECT, holds = false), "the held node's write reached its hold")

    @Test
    fun `a frontier past the head fails the case`() =
        assertFailsAt(spec(Rules.FRONTIER_PAST_HEAD), "is at most the head")

    @Test
    fun `an outcome that names another position than the commit's fails the case`() =
        assertFailsAt(spec(Rules.MISREPORTED_POSITION), "the position the outcome of")

    @Test
    fun `a frontier at the head, passed by a write held below it, fails the case`() =
        assertFailsAt(spec(Rules.PASSED_FRONTIER), "committed after the frontier")

    @Test
    fun `a tail that delivers up to the highest commit, with no rule for an open block, fails the case`() =
        assertFailsAt(spec(Rules.SKIPPING_TAIL), "the tail gives every commit once, in sequence order")

    @Test
    fun `a group whose later versions lie below its earlier ones fails the case`() =
        assertFailsAt(spec(Rules.REVERSED_GROUP), "'s versions come in version order")

    @Test
    fun `a tail from the start that starts at the end fails the case`() =
        assertFailsAt(spec(Rules.START_AT_END), "a second tail from the start gives the same")

    @Test
    fun `a holding log that gives its held write up fails the case`() =
        assertFailsAt(spec(Rules.GIVES_UP_HELD), "which nothing refuses, commits")

    /**
     * Its hold outlasts the other nodes' appends, which wait for it: whichever of the two bounds ends first, the case
     * says that the hold kept the others from committing.
     */
    @Test
    fun `a holding log whose hold keeps the other nodes from writing fails the case, saying so`() {
        val message = assertThrows<AssertionError> {
            spec(Rules.HOLDS_THE_STORE)
                .`a tail across nodes delivers every commit once and in order, past a writer held in flight`()
        }.message.orEmpty()
        listOf("the hold lasted until the others committed", "a holding log must not hold up")
            .any { message.contains(it) }.assert().describedAs(message).isTrue()
    }

    @Test
    fun `a node that numbers an aggregate's next version from its own lower block fails the case of version order`() {
        assertThrows<AssertionError> {
            spec(Rules.SKIPPING_TAIL)
                .`an aggregate's next version, appended by another node, lies after its last and a tail gives them in order`()
        }.message.assert().contains("appended by another node, lies after")
    }

    @Test
    fun `a log that keeps the contract passes the case of version order across nodes`() =
        spec(Rules.CORRECT)
            .`an aggregate's next version, appended by another node, lies after its last and a tail gives them in order`()

    @Test
    fun `a request key a node holds with its own lock fails the case of one request across nodes`() {
        assertThrows<AssertionError> {
            spec(Rules.NODE_KEYS)
                .`concurrent appends of one request to several aggregates of a partition commit once, the others are duplicates`()
        }
    }

    @Test
    fun `a log whose request key is the store's passes the case of one request across nodes`() =
        spec(Rules.CORRECT)
            .`concurrent appends of one request to several aggregates of a partition commit once, the others are duplicates`()

    @Test
    fun `creation claims kept in a node's memory fail the case of a creation's attempts on two nodes`() {
        assertThrows<AssertionError> {
            spec(Rules.NODE_CLAIMS)
                .`the attempts of one creation, drawn in two partitions, commit one aggregate under the request's claim`()
        }
    }

    @Test
    fun `a request id reused in another partition meets the first commit, or commits where a partition keys it`() {
        listOf(Rules.CORRECT, Rules.NODE_CLAIMS).forEach { rules ->
            spec(rules)
                .`a request id reused by aggregates of two partitions meets the first commit as far as the request key spans`()
        }
    }

    @Test
    fun `a log that says which aggregates share a request key, across the type or in a partition, passes its case`() {
        listOf(Rules.CORRECT, Rules.NODE_CLAIMS).forEach { rules ->
            spec(rules).`sharesRequestKey says whether the appends and voids of one request to two aggregates meet`()
        }
    }

    /** As a wrapper would that answers for its log instead of forwarding: two aggregates then commit with one key. */
    @Test
    fun `a log keyed by partition that says its request key spans the type fails the case`() {
        val typeWide: (EventLog) -> EventLog = { log ->
            object : EventLog by log {
                override fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean =
                    one.type == other.type && one.tenantId == other.tenantId
            }
        }
        assertThrows<AssertionError> {
            spec(Rules.NODE_CLAIMS, wrapped = typeWide)
                .`sharesRequestKey says whether the appends and voids of one request to two aggregates meet`()
        }.message.assert().contains("another partition's")
    }

    @Test
    fun `a log that keys a request within a partition passes the cases of a request voided in two partitions`() {
        // As MongoDB keys a request: each partition's void holds that partition's appends alone.
        val spec = spec(Rules.NODE_CLAIMS)
        spec.`voids of one request in two partitions each refuse the append that meets them`()
        spec.`a request committed in one partition and voided in another is its stream to the type's lookup`()
    }

    @Test
    fun `a tail resumes after an entry's sequence where sequences are left unused`() =
        spec(Rules.CORRECT).`tail resumes after a position with the same entries`()

    @Test
    fun `a log whose keys are each node's own fails the concurrent appends of one version and of one request`() {
        val spec = spec(Rules.NODE_KEYS)
        assertThrows<AssertionError> { spec.`concurrent appends to one version let exactly one win`() }
        assertThrows<AssertionError> {
            spec.`concurrent appends of one request at one version commit once, the others are duplicates`()
        }
    }

    // The cases that read sequences, against a log that leaves every other one unused and gives each node a block.

    @Test
    fun `the head is the last commit's sequence`() =
        spec(Rules.CORRECT).`head is the last committed sequence of a partition, null when it is empty`()

    @Test
    fun `entries land at increasing sequences`() =
        spec(Rules.CORRECT).`an entry lands in its ref's partition, at increasing sequences from after 0`()

    @Test
    fun `a tail gives every commit of one node's writers`() =
        spec(Rules.CORRECT).`tail never skips a committed entry, however appends interleave`()

    @Test
    fun `a group is sequenced in order`() =
        spec(Rules.CORRECT).`appendAll sequences a group in order, and the next group after it`()

    @Test
    fun `a group's commits around a conflict are sequenced after what came before`() =
        spec(Rules.CORRECT).`appendAll sequences the streams around a conflict in order`()

    @Test
    fun `a group after another node's commit is sequenced after this node's`() =
        spec(Rules.CORRECT)
            .`appendAll fails alone a stream whose version another writer took since, and commits the others in order`()

    @Test
    fun `an aggregate's streams of a group are sequenced after its last`() =
        spec(Rules.CORRECT).`appendAll commits an aggregate's consecutive streams together, in order`()

    @Test
    fun `two nodes' appends of one version let one win`() =
        spec(Rules.CORRECT).`concurrent appends to one version let exactly one win`()

    @Test
    fun `two nodes' appends of one request commit once`() =
        spec(Rules.CORRECT).`concurrent appends of one request at one version commit once, the others are duplicates`()

    @Test
    fun `a frontier read after two nodes' commits is never passed`() =
        spec(Rules.CORRECT)
            .`a frontier read is never passed by a later commit, and a tail after it delivers every later commit`()
}
