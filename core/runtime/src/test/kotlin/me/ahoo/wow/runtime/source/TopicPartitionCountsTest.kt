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

package me.ahoo.wow.runtime.source

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.runtime.cluster.topicGroup
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * #10999: how many partitions of a topic each subscription has reached, kept in the store, so the partitions added
 * since get a first checkpoint at 0 whichever node sees them first, and the count moves only once they have it.
 */
class TopicPartitionCountsTest {
    private val store = Store()
    private val base = topicGroup(SERVICE, ORDER_TOPIC)
    private val board = subscription(BOARD)
    private val audit = subscription(AUDIT)
    private val shared = Subscription.saga(SHARED, FILTER, memberNames = listOf(ON_A, ON_B)) { HandledEntry.NOTHING }

    private fun subscription(name: String) = Subscription(name, FILTER) {}

    private fun counts(options: SubscriptionOptions = SubscriptionOptions()) =
        TopicPartitionCounts(SERVICE, ORDER_TOPIC, store, TopicIncarnations(ORDER_TOPIC, base, store), options)

    /** The count of each subscription in [incarnation]. */
    private suspend fun reached(incarnation: String? = null): Map<String, Long> =
        store.kept.list(counts().groupOf(incarnation)).associate { it.subscription to it.position }

    /** The offset each subscription reads each partition of the topic from in [incarnation]. */
    private suspend fun offsets(incarnation: String = ""): Map<Pair<String, Int>, Long> =
        store.kept.list(CheckpointGroup.of(base, incarnation))
            .associate { (it.subscription to it.partition) to it.position }

    /** Records the count [partitions] of the subscription [name], as a node that read the topic before left it. */
    private suspend fun left(name: String, partitions: Int) =
        store.kept.saveAll(counts().groupOf(null), listOf(Checkpoint.of(name, 0, partitions.toLong())))

    @Test
    fun `the counts are kept in a group of their own, under the topic's incarnation`() {
        val group = counts().groupOf("qHN7g6eVTvKORde9xAkaOw")
        group.group.service.assert().isEqualTo(SERVICE)
        group.group.name.assert().isEqualTo("topic-partitions:$ORDER_TOPIC")
        group.incarnation.assert().isEqualTo("qHN7g6eVTvKORde9xAkaOw")
        // A source that tells no incarnation, or a blank one, keeps them under none.
        listOf(null, " ").forEach { counts().groupOf(it).incarnation.assert().isEmpty() }
    }

    @Test
    fun `a topic read for the first time records its partitions, and leaves where to start to each start`(): Unit =
        runBlocking {
            counts().reach(null, listOf(board, audit), 4)

            store.begun.assert().containsExactly(counts().groupOf(null))
            store.saved.assert().isEmpty()
            store.lists.assert().isZero()
            reached().assert().isEqualTo(mapOf(BOARD to 4L, AUDIT to 4L))
            offsets().assert().isEmpty()
        }

    @Test
    fun `partitions added since begin at 0, once`(): Unit = runBlocking {
        counts().reach(null, listOf(board, audit), 2)

        counts().reach(null, listOf(board, audit), 4)

        val added = listOf(BOARD, AUDIT).flatMap { name -> (2..3).map { (name to it) to 0L } }.toMap()
        offsets().assert().isEqualTo(added)
        reached().assert().isEqualTo(mapOf(BOARD to 4L, AUDIT to 4L))
        store.begun.clear()
        store.saved.clear()

        counts().reach(null, listOf(board, audit), 4)

        // Nothing is added: it only asks for the counts that stand.
        store.begun.assert().containsExactly(counts().groupOf(null))
        store.saved.assert().isEmpty()
        offsets().assert().isEqualTo(added)
    }

    @Test
    fun `a node that still sees fewer partitions than were recorded changes nothing`(): Unit = runBlocking {
        counts().reach(null, listOf(board), 4)

        counts().reach(null, listOf(board), 2)

        reached().assert().isEqualTo(mapOf(BOARD to 4L))
        offsets().assert().isEmpty()
    }

    @Test
    fun `subscriptions left at different counts each begin the partitions added for them, a new one none`(): Unit =
        runBlocking {
            left(BOARD, 2)
            left(AUDIT, 3)

            counts().reach(null, listOf(board, audit, subscription(NEW)), 4)

            offsets().assert().isEqualTo(mapOf((BOARD to 2) to 0L, (BOARD to 3) to 0L, (AUDIT to 3) to 0L))
            reached().assert().isEqualTo(mapOf(BOARD to 4L, AUDIT to 4L, NEW to 4L))
        }

    @Test
    fun `a shared saga goes on from the lowest count of its former members`(): Unit = runBlocking {
        left(ON_A, 4)
        left(ON_B, 2)
        // Another subscription's lower count is not a member's.
        left(AUDIT, 1)

        counts().reach(null, listOf(shared), 4)

        offsets().assert().isEqualTo(mapOf((SHARED to 2) to 0L, (SHARED to 3) to 0L))
        reached().getValue(SHARED).assert().isEqualTo(4L)
    }

    @Test
    fun `a shared saga whose former members have no count, or a higher one, begins at the topic's partitions`(): Unit =
        runBlocking {
            counts().reach(null, listOf(shared), 2)
            reached().assert().isEqualTo(mapOf(SHARED to 2L))

            left(ON_C, 8)
            val late = Subscription.saga(LATE, FILTER, memberNames = listOf(ON_C)) { HandledEntry.NOTHING }
            counts().reach(null, listOf(late), 4)

            reached().getValue(LATE).assert().isEqualTo(4L)
            offsets().assert().isEmpty()
        }

    @Test
    fun `a shared saga whose start the host overrides takes nothing over from its former members`(): Unit =
        runBlocking {
            left(ON_A, 2)
            left(ON_B, 2)
            val options = SubscriptionOptions(starts = mapOf(shared.id to SubscriptionStart.End))

            counts(options).reach(null, listOf(shared), 4)

            store.lists.assert().isZero()
            reached().getValue(SHARED).assert().isEqualTo(4L)
            offsets().assert().isEmpty()
        }

    @Test
    fun `a failure to begin the added partitions leaves the count, so that the next call begins them`(): Unit =
        runBlocking {
            counts().reach(null, listOf(board), 2)
            store.refusesBeginOf = CheckpointGroup.of(base)

            assertThrows<StorageUnavailableException> { counts().reach(null, listOf(board), 4) }

            reached().assert().isEqualTo(mapOf(BOARD to 2L))
            offsets().assert().isEmpty()
            store.refusesBeginOf = null

            counts().reach(null, listOf(board), 4)

            offsets().assert().isEqualTo(mapOf((BOARD to 2) to 0L, (BOARD to 3) to 0L))
            reached().assert().isEqualTo(mapOf(BOARD to 4L))
        }

    @Test
    fun `a failure to save the count is made good by the next call, which moves no checkpoint back`(): Unit =
        runBlocking {
            counts().reach(null, listOf(board), 2)
            store.refusesSaves = true

            assertThrows<StorageUnavailableException> { counts().reach(null, listOf(board), 4) }

            reached().assert().isEqualTo(mapOf(BOARD to 2L))
            offsets().assert().isEqualTo(mapOf((BOARD to 2) to 0L, (BOARD to 3) to 0L))
            // Another node reads an added partition meanwhile.
            store.kept.saveAll(CheckpointGroup.of(base), listOf(Checkpoint.of(BOARD, 3, 5)))
            store.refusesSaves = false

            counts().reach(null, listOf(board), 4)

            offsets().assert().isEqualTo(mapOf((BOARD to 2) to 0L, (BOARD to 3) to 5L))
            reached().assert().isEqualTo(mapOf(BOARD to 4L))
        }

    @Test
    fun `a higher count another node records meanwhile stands`(): Unit = runBlocking {
        counts().reach(null, listOf(board), 2)
        // Between the added partitions' first checkpoints and the count: the other node saw the topic grow further.
        store.afterBegin = { group -> if (group == CheckpointGroup.of(base)) left(BOARD, 8) }

        counts().reach(null, listOf(board), 4)

        store.saved.assert().containsExactly(counts().groupOf(null))
        reached().assert().isEqualTo(mapOf(BOARD to 8L))
    }

    @Test
    fun `a topic created again is counted afresh`(): Unit = runBlocking {
        counts().reach(A, listOf(board), 2)

        counts().reach(B, listOf(board), 4)

        reached(A).assert().isEqualTo(mapOf(BOARD to 2L))
        reached(B).assert().isEqualTo(mapOf(BOARD to 4L))
        offsets(A).assert().isEmpty()
        offsets(B).assert().isEmpty()

        counts().reach(B, listOf(board), 8)

        offsets(B).assert().isEqualTo((4..7).associate { (BOARD to it) to 0L })
        offsets(A).assert().isEmpty()
    }

    @Test
    fun `no subscription asks the store for nothing, and a topic without partitions is refused`(): Unit = runBlocking {
        counts().reach(null, emptyList(), 4)

        listOf(0, -1).forEach { partitions ->
            assertThrows<IllegalArgumentException> { counts().reach(null, listOf(board), partitions) }
                .message.assert().contains("not $partitions")
        }

        store.begun.assert().isEmpty()
        store.saved.assert().isEmpty()
        store.lists.assert().isZero()
    }

    /** A store that records what is asked of it, and refuses what a test tells it to; [kept] is what it holds. */
    private class Store(val kept: InMemoryCheckpointStore = InMemoryCheckpointStore()) : CheckpointStore by kept {
        /** The group of each call that stored first checkpoints, in order. */
        val begun = mutableListOf<CheckpointGroup>()

        /** The group of each call that saved checkpoints, in order. */
        val saved = mutableListOf<CheckpointGroup>()

        /** How often a group's checkpoints were read. */
        var lists = 0
            private set

        /** While set, the first checkpoints of this group are refused. */
        var refusesBeginOf: CheckpointGroup? = null

        /** While set, every save of checkpoints that exist is refused. */
        var refusesSaves = false

        /** What happens once the first checkpoints of a group are stored, before the call answers. */
        var afterBegin: suspend (CheckpointGroup) -> Unit = {}

        override suspend fun list(group: CheckpointGroup): List<Checkpoint> {
            lists++
            return kept.list(group)
        }

        override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> {
            begun += group
            if (group == refusesBeginOf) {
                throw StorageUnavailableException("The store refuses first checkpoints.")
            }
            return kept.begin(group, checkpoints).also { afterBegin(group) }
        }

        override suspend fun saveAll(group: CheckpointGroup, checkpoints: List<Checkpoint>) {
            saved += group
            if (refusesSaves) {
                throw StorageUnavailableException("The store refuses saves.")
            }
            kept.saveAll(group, checkpoints)
        }
    }

    private companion object {
        const val SERVICE = "board-service"
        const val BOARD = "Board.onOrder"
        const val AUDIT = "Audit.onOrder"
        const val NEW = "Totals.onOrder"
        const val SHARED = "OrderSaga"
        const val LATE = "PayoutSaga"
        const val ON_A = "OrderSaga.onA"
        const val ON_B = "OrderSaga.onB"
        const val ON_C = "PayoutSaga.onC"
        const val A = "incarnation-a"
        const val B = "incarnation-b"
        val FILTER = SubscriptionFilter(ORDER.context, setOf(ORDER.name))
    }
}
