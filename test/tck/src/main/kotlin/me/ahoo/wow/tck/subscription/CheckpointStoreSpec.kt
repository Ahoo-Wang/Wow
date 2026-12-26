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

package me.ahoo.wow.tck.subscription

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * The [CheckpointStore] contract (documentation/designs/04-subscriptions.md §1) every backend
 * passes. A backend's test extends it and supplies the store from [createStore]; each test uses its own service (and
 * the tests of [CheckpointStore.services] use their own group name), so the tests may share one store.
 */
@WowSpi
abstract class CheckpointStoreSpec {
    protected abstract fun createStore(): CheckpointStore

    private val service = "tck_" + UUID.randomUUID().toString().replace("-", "").take(GROUP_SUFFIX)
    private val base = LeaseGroup.of(service, "shop")
    private val group = CheckpointGroup.of(base)

    /** A group of the same service apart from [group]. */
    private fun other(): CheckpointGroup = CheckpointGroup.of(LeaseGroup.of(service, "shop_other"))

    /** Saves [checkpoint] alone in [group]. */
    private suspend fun CheckpointStore.save(group: CheckpointGroup, checkpoint: Checkpoint) =
        saveAll(group, listOf(checkpoint))

    /** The position of [subscription]'s checkpoint in [group] for [partition], null when it has none. */
    private suspend fun CheckpointStore.position(group: CheckpointGroup, subscription: String, partition: Int): Long? =
        loadCheckpoint(group, subscription, partition)?.position

    @Test
    fun `a subscription without a checkpoint has none`(): Unit = runBlocking {
        createStore().loadCheckpoint(group, "projection", 0).assert().isNull()
    }

    @Test
    fun `a checkpoint saved at 0 is kept, and saved again changes nothing`(): Unit = runBlocking {
        // A subscription saves its start at once, 0 in an empty partition.
        val store = createStore()
        store.save(group, Checkpoint.of("saga", 0, 0))
        store.position(group, "saga", 0).assert().isEqualTo(0L)
        store.save(group, Checkpoint.of("saga", 0, 0))
        store.position(group, "saga", 0).assert().isEqualTo(0L)
        store.save(group, Checkpoint.of("saga", 0, 3))
        store.position(group, "saga", 0).assert().isEqualTo(3L)
    }

    @Test
    fun `the checkpoints of a group list each of its subscriptions and partitions, and no other group's`(): Unit =
        runBlocking {
            val store = createStore()
            store.list(group).assert().isEmpty()
            store.save(group, Checkpoint.of("saga", 0, 3))
            store.save(group, Checkpoint.of("saga", 1, 5))
            store.save(group, Checkpoint.of("reactor", 0, 7))
            store.save(other(), Checkpoint.of("saga", 0, 9))
            store.list(group).assert().containsExactlyInAnyOrder(
                Checkpoint.of("saga", 0, 3),
                Checkpoint.of("saga", 1, 5),
                Checkpoint.of("reactor", 0, 7),
            )
        }

    @Test
    fun `an incarnation's checkpoints are kept apart from the base's and from the topic's other incarnations`():
        Unit = runBlocking {
        val store = createStore()
        val topic = LeaseGroup.of(service, "topic:wow.sales.order.state")
        val first = CheckpointGroup.of(topic, UUID.randomUUID().toString())
        val second = CheckpointGroup.of(topic, UUID.randomUUID().toString())
        store.save(first, Checkpoint.of("Board.onOrder", 0, 7))
        store.save(second, Checkpoint.of("Board.onOrder", 0, 2))
        store.save(CheckpointGroup.of(topic), Checkpoint.of("Board.onOrder", 0, 1))
        store.position(first, "Board.onOrder", 0).assert().isEqualTo(7L)
        store.list(second).assert().containsExactly(Checkpoint.of("Board.onOrder", 0, 2))
        store.list(CheckpointGroup.of(topic)).assert().containsExactly(Checkpoint.of("Board.onOrder", 0, 1))
        store.list(first, "Board.onOrder").assert().containsExactly(Checkpoint.of("Board.onOrder", 0, 7))
    }

    @Test
    fun `groups that differ only in service, name or incarnation keep their checkpoints apart`(): Unit = runBlocking {
        // Each pair would be one key if a store joined the parts into one string, with a '/' or a '#' between them.
        val store = createStore()
        val groups = listOf(
            group,
            CheckpointGroup.of(LeaseGroup.of(service + "_2", "shop")),
            CheckpointGroup.of(LeaseGroup.of(service, "shop_2")),
            CheckpointGroup.of(base, "i"),
            CheckpointGroup.of(LeaseGroup.of(service, "shop#i")),
            CheckpointGroup.of(LeaseGroup.of(service + "a", "b/c")),
            CheckpointGroup.of(LeaseGroup.of(service + "a/b", "c")),
            CheckpointGroup.of(LeaseGroup.of("", "$service/shop")),
        )
        groups.forEachIndexed { index, each -> store.save(each, Checkpoint.of("saga", 0, index + 1L)) }
        groups.forEachIndexed { index, each ->
            store.position(each, "saga", 0).assert().isEqualTo(index + 1L)
            store.list(each).assert().containsExactly(Checkpoint.of("saga", 0, index + 1L))
            store.list(each, "saga").assert().containsExactly(Checkpoint.of("saga", 0, index + 1L))
        }
    }

    @Test
    fun `the checkpoints of a lease group are told by incarnation, those under none under the empty name alone`():
        Unit = runBlocking {
        val store = createStore()
        store.listByIncarnation(base).assert().isEmpty()

        // One under no incarnation alone is still told under its own key, no named one beside it.
        store.save(group, Checkpoint.of("saga", 0, 3))
        store.listByIncarnation(base).assert().isEqualTo(mapOf("" to listOf(Checkpoint.of("saga", 0, 3))))

        val first = CheckpointGroup.of(base, "a")
        val second = CheckpointGroup.of(base, "b")
        val ofFirst = listOf(
            // The same subscription and partition as under none: each incarnation's is its own.
            Checkpoint.of("saga", 0, 7, leaderEpoch = 2),
            Checkpoint.of("saga", 1, 0),
            Checkpoint.of("reactor", 0, 5),
        )
        store.saveAll(first, ofFirst)
        store.begin(second, listOf(Checkpoint.of("saga", 0, 0, leaderEpoch = 1)))
        // An incarnation asked for, and one nothing was saved in, are none it has read.
        store.list(CheckpointGroup.of(base, "c")).assert().isEmpty()
        store.saveAll(CheckpointGroup.of(base, "d"), emptyList())

        val kept = store.listByIncarnation(base)
        kept.keys.assert().containsExactlyInAnyOrder("", "a", "b")
        kept[""].assert().containsExactly(Checkpoint.of("saga", 0, 3))
        kept.getValue("a").assert().containsExactlyInAnyOrderElementsOf(ofFirst)
        kept["b"].assert().containsExactly(Checkpoint.of("saga", 0, 0, leaderEpoch = 1))

        // As they stand now: a checkpoint moved is told where it is.
        store.save(first, Checkpoint.of("reactor", 0, 9))
        store.listByIncarnation(base).getValue("a").assert().contains(Checkpoint.of("reactor", 0, 9)).hasSize(3)
    }

    @Test
    fun `the checkpoints of a lease group by incarnation are never another group's, nor another service's`(): Unit =
        runBlocking {
            // Each would be the same key as another if a store joined the parts into one string, or read them by a
            // prefix of it, with a '/' or a '#' between them.
            val store = createStore()
            val groups = listOf(
                base,
                LeaseGroup.of(service + "_2", "shop"),
                LeaseGroup.of(service, "shop_2"),
                LeaseGroup.of(service, "shop#i"),
                LeaseGroup.of(service + "a", "b/c"),
                LeaseGroup.of(service + "a/b", "c"),
                LeaseGroup.of("", "$service/shop"),
            )
            groups.forEachIndexed { index, each ->
                store.save(CheckpointGroup.of(each), Checkpoint.of("saga", 0, index + 1L))
                store.save(CheckpointGroup.of(each, "i"), Checkpoint.of("saga", 0, index + 10L))
            }
            groups.forEachIndexed { index, each ->
                store.listByIncarnation(each).assert().describedAs(each.display).isEqualTo(
                    mapOf(
                        "" to listOf(Checkpoint.of("saga", 0, index + 1L)),
                        "i" to listOf(Checkpoint.of("saga", 0, index + 10L)),
                    ),
                )
            }
            store.listByIncarnation(LeaseGroup.of(service + "_3", "shop")).assert().isEmpty()
            store.listByIncarnation(LeaseGroup.of(service, "sho")).assert().isEmpty()
        }

    @Test
    fun `the checkpoints saved concurrently in several incarnations are all told, each at its highest`(): Unit =
        runBlocking {
            val store = createStore()
            val incarnations = listOf("", "a", "b", "c")
            // Certain whatever the order: each key's highest position is saved, and a save only moves one forward.
            coroutineScope {
                incarnations.flatMap { incarnation ->
                    (1L..CONCURRENT_BEGINS).map { position ->
                        async(Dispatchers.Default) {
                            val batch = (0 until BATCH_PARTITIONS).map { Checkpoint.of("saga", it, position) }
                            store.saveAll(CheckpointGroup.of(base, incarnation), batch)
                            // Beside the saves: this one's own is told, and each partition once, however it moves.
                            val kept = store.listByIncarnation(base)
                            kept.keys.assert().contains(incarnation)
                            kept.values.forEach { it.map(Checkpoint::partition).assert().doesNotHaveDuplicates() }
                        }
                    }
                }.awaitAll()
            }
            val highest = (0 until BATCH_PARTITIONS).map { Checkpoint.of("saga", it, CONCURRENT_BEGINS) }
            val kept = store.listByIncarnation(base)
            kept.keys.assert().containsExactlyInAnyOrderElementsOf(incarnations)
            kept.values.forEach { it.assert().containsExactlyInAnyOrderElementsOf(highest) }
        }

    @Test
    fun `the checkpoints of a subscription list each of its partitions, and no other subscription's nor group's`():
        Unit = runBlocking {
        val store = createStore()
        store.list(group, "saga").assert().isEmpty()
        store.save(group, Checkpoint.of("saga", 0, 3))
        store.save(group, Checkpoint.of("saga", 1, 5))
        store.save(group, Checkpoint.of("saga", 1, 4))
        store.save(group, Checkpoint.of("saga_2", 0, 11))
        store.save(group, Checkpoint.of("reactor", 0, 7))
        store.save(other(), Checkpoint.of("saga", 0, 9))
        store.list(group, "saga").assert()
            .containsExactlyInAnyOrder(Checkpoint.of("saga", 0, 3), Checkpoint.of("saga", 1, 5))
        store.list(group, "reactor").assert().containsExactly(Checkpoint.of("reactor", 0, 7))
        store.list(group, "none").assert().isEmpty()
    }

    @Test
    fun `a checkpoint only moves forward`(): Unit = runBlocking {
        val store = createStore()
        store.save(group, Checkpoint.of("projection", 0, 10))
        store.position(group, "projection", 0).assert().isEqualTo(10L)
        store.save(group, Checkpoint.of("projection", 0, 4))
        store.position(group, "projection", 0).assert().isEqualTo(10L)
        store.save(group, Checkpoint.of("projection", 0, 10))
        store.position(group, "projection", 0).assert().isEqualTo(10L)
        store.save(group, Checkpoint.of("projection", 0, 11))
        store.position(group, "projection", 0).assert().isEqualTo(11L)
    }

    @Test
    fun `checkpoints are kept per group, subscription and partition`(): Unit = runBlocking {
        val store = createStore()
        val other = other()
        store.save(group, Checkpoint.of("projection", 0, 1))
        store.save(group, Checkpoint.of("projection", 1, 2))
        store.save(group, Checkpoint.of("saga", 0, 3))
        store.save(other, Checkpoint.of("projection", 0, 4))
        store.position(group, "projection", 0).assert().isEqualTo(1L)
        store.position(group, "projection", 1).assert().isEqualTo(2L)
        store.position(group, "saga", 0).assert().isEqualTo(3L)
        store.position(other, "projection", 0).assert().isEqualTo(4L)
        store.position(other, "saga", 0).assert().isNull()
    }

    @Test
    fun `concurrent saves leave the highest position`(): Unit = runBlocking {
        val store = createStore()
        val positions = (1L..CONCURRENT_SAVES).shuffled()
        coroutineScope {
            positions.map { position ->
                async(Dispatchers.Default) { store.save(group, Checkpoint.of("projection", 0, position)) }
            }.awaitAll()
        }
        store.position(group, "projection", 0).assert().isEqualTo(CONCURRENT_SAVES)
    }

    @Test
    fun `saving several checkpoints at once moves each on its own`(): Unit = runBlocking {
        val store = createStore()
        val other = other()
        store.save(group, Checkpoint.of("projection", 0, 10))
        store.save(group, Checkpoint.of("saga", 1, 5))
        store.save(other, Checkpoint.of("projection", 0, 1))
        store.saveAll(group, emptyList())
        store.saveAll(
            group,
            listOf(
                Checkpoint.of("projection", 0, 4), // behind the stored 10: ignored
                Checkpoint.of("saga", 1, 5), // the stored one: nothing changes
                Checkpoint.of("saga", 0, 0), // new, at 0
                Checkpoint.of("saga", 2, 7), // new
                Checkpoint.of("projection", 1, 3), // new
            ),
        )
        store.position(group, "projection", 0).assert().isEqualTo(10L)
        store.position(group, "saga", 1).assert().isEqualTo(5L)
        store.position(group, "saga", 0).assert().isEqualTo(0L)
        store.position(group, "saga", 2).assert().isEqualTo(7L)
        store.position(group, "projection", 1).assert().isEqualTo(3L)
        store.position(other, "projection", 0).assert().isEqualTo(1L)
        store.saveAll(group, listOf(Checkpoint.of("projection", 0, 11), Checkpoint.of("saga", 2, 6)))
        store.position(group, "projection", 0).assert().isEqualTo(11L)
        store.position(group, "saga", 2).assert().isEqualTo(7L)
    }

    @Test
    fun `a checkpoint persists leader epoch, advances monotonically, and fences lower epochs`(): Unit = runBlocking {
        val store = createStore()
        // First saved without an epoch, then epoch 0 recorded at the same position.
        store.save(group, Checkpoint.of("projection", 0, 10))
        store.loadCheckpoint(group, "projection", 0).assert().isEqualTo(Checkpoint.of("projection", 0, 10, null))
        store.save(group, Checkpoint.of("projection", 0, 10, leaderEpoch = 0))
        store.loadCheckpoint(group, "projection", 0).assert().isEqualTo(Checkpoint.of("projection", 0, 10, 0))

        // Higher epoch at same position advances; higher position with higher epoch advances.
        store.save(group, Checkpoint.of("projection", 0, 10, leaderEpoch = 2))
        store.loadCheckpoint(group, "projection", 0).assert().isEqualTo(Checkpoint.of("projection", 0, 10, 2))
        store.save(group, Checkpoint.of("projection", 0, 15, leaderEpoch = 3))
        store.loadCheckpoint(group, "projection", 0).assert().isEqualTo(Checkpoint.of("projection", 0, 15, 3))

        // Epoch fence: a lower leader epoch is ignored even at a higher or equal position.
        store.save(group, Checkpoint.of("projection", 0, 99, leaderEpoch = 2))
        store.loadCheckpoint(group, "projection", 0).assert().isEqualTo(Checkpoint.of("projection", 0, 15, 3))
        store.save(group, Checkpoint.of("projection", 0, 15, leaderEpoch = 1))
        store.loadCheckpoint(group, "projection", 0).assert().isEqualTo(Checkpoint.of("projection", 0, 15, 3))

        // Lower position with higher epoch is also ignored (position never regresses).
        store.save(group, Checkpoint.of("projection", 0, 12, leaderEpoch = 5))
        store.loadCheckpoint(group, "projection", 0).assert().isEqualTo(Checkpoint.of("projection", 0, 15, 3))

        // Same position with null epoch leaves the stored leader epoch untouched.
        store.save(group, Checkpoint.of("projection", 0, 15, leaderEpoch = null))
        store.loadCheckpoint(group, "projection", 0).assert().isEqualTo(Checkpoint.of("projection", 0, 15, 3))

        // Strictly higher position with null epoch advances position and clears the stale leader epoch (e.g. SourceGap).
        store.save(group, Checkpoint.of("projection", 0, 20, leaderEpoch = null))
        store.loadCheckpoint(group, "projection", 0).assert().isEqualTo(Checkpoint.of("projection", 0, 20, null))
        store.list(group).assert().containsExactly(Checkpoint.of("projection", 0, 20, null))
        store.list(group, "projection").assert().containsExactly(Checkpoint.of("projection", 0, 20, null))
    }

    @Test
    fun `saveAll persists leader epochs, fences regressions, and coalesces duplicate keys`(): Unit = runBlocking {
        val store = createStore()
        store.saveAll(
            group,
            listOf(
                Checkpoint.of("projection", 0, 10, leaderEpoch = 2),
                Checkpoint.of("projection", 1, 5, leaderEpoch = null),
                Checkpoint.of("saga", 0, 3, leaderEpoch = 1),
            ),
        )
        store.loadCheckpoint(group, "projection", 0).assert().isEqualTo(Checkpoint.of("projection", 0, 10, 2))
        store.loadCheckpoint(group, "projection", 1).assert().isEqualTo(Checkpoint.of("projection", 1, 5, null))
        store.loadCheckpoint(group, "saga", 0).assert().isEqualTo(Checkpoint.of("saga", 0, 3, 1))

        store.saveAll(
            group,
            listOf(
                Checkpoint.of("projection", 0, 50, leaderEpoch = 1), // fenced by lower epoch 1 < 2
                Checkpoint.of("projection", 1, 5, leaderEpoch = 0), // records epoch 0 at same position
                Checkpoint.of("saga", 0, 8, leaderEpoch = null), // moves forward, clears stale epoch 1
                Checkpoint.of("saga", 1, 4, leaderEpoch = 2), // duplicate key: first sets (4, 2)
                Checkpoint.of("saga", 1, 9, leaderEpoch = 1), // duplicate key: fenced by epoch 2
                Checkpoint.of("saga", 1, 6, leaderEpoch = 3), // duplicate key: advances to (6, 3)
            ),
        )
        store.loadCheckpoint(group, "projection", 0).assert().isEqualTo(Checkpoint.of("projection", 0, 10, 2))
        store.loadCheckpoint(group, "projection", 1).assert().isEqualTo(Checkpoint.of("projection", 1, 5, 0))
        store.loadCheckpoint(group, "saga", 0).assert().isEqualTo(Checkpoint.of("saga", 0, 8, null))
        store.loadCheckpoint(group, "saga", 1).assert().isEqualTo(Checkpoint.of("saga", 1, 6, 3))
        store.list(group, "saga").assert().containsExactlyInAnyOrder(
            Checkpoint.of("saga", 0, 8, null),
            Checkpoint.of("saga", 1, 6, 3),
        )
    }

    @Test
    fun `concurrent batches leave the highest positions`(): Unit = runBlocking {
        val store = createStore()
        val positions = (1L..CONCURRENT_SAVES).shuffled()
        coroutineScope {
            positions.map { position ->
                async(Dispatchers.Default) {
                    store.saveAll(group, (0 until BATCH_PARTITIONS).map { Checkpoint.of("projection", it, position) })
                }
            }.awaitAll()
        }
        (0 until BATCH_PARTITIONS).forEach {
            store.position(group, "projection", it).assert().isEqualTo(CONCURRENT_SAVES)
        }
    }

    @Test
    fun `first checkpoints are stored with their epochs, and each one asked is answered`(): Unit = runBlocking {
        val store = createStore()
        // In no key order, 0 and an epoch among them.
        val first = listOf(
            Checkpoint.of("saga", 1, 0),
            Checkpoint.of("projection", 0, 7, leaderEpoch = 3),
            Checkpoint.of("saga", 0, 5),
        )
        store.begin(group, first).assert().containsExactlyInAnyOrderElementsOf(first)
        store.list(group).assert().containsExactlyInAnyOrderElementsOf(first)
        store.list(other()).assert().isEmpty()
        // Checkpoints as any other from then on.
        store.save(group, Checkpoint.of("saga", 1, 4, leaderEpoch = 1))
        store.loadCheckpoint(group, "saga", 1).assert().isEqualTo(Checkpoint.of("saga", 1, 4, 1))
    }

    @Test
    fun `a checkpoint that stands is left as it is by a first one, behind or ahead, and is the one answered`(): Unit =
        runBlocking {
            val store = createStore()
            val standing = listOf(
                Checkpoint.of("ahead", 0, 10, leaderEpoch = 4),
                Checkpoint.of("behind", 0, 10, leaderEpoch = 4),
                Checkpoint.of("same", 0, 10),
            )
            store.saveAll(group, standing)
            // Another group's of the same names tells nothing here.
            store.save(other(), Checkpoint.of("new", 0, 99))
            store.begin(
                group,
                listOf(
                    Checkpoint.of("behind", 0, 3, leaderEpoch = 9),
                    Checkpoint.of("ahead", 0, 50, leaderEpoch = 9),
                    // The same position with an epoch: a save would record it.
                    Checkpoint.of("same", 0, 10, leaderEpoch = 9),
                    Checkpoint.of("new", 0, 2),
                ),
            ).assert().containsExactlyInAnyOrderElementsOf(standing + Checkpoint.of("new", 0, 2))
            store.list(group).assert().containsExactlyInAnyOrderElementsOf(standing + Checkpoint.of("new", 0, 2))
            store.position(other(), "new", 0).assert().isEqualTo(99L)
            // Asked again, as after an answer lost: what stands, though every one asked is another.
            store.begin(group, listOf(Checkpoint.of("new", 0, 8), Checkpoint.of("same", 0, 0)))
                .assert().containsExactlyInAnyOrder(Checkpoint.of("new", 0, 2), Checkpoint.of("same", 0, 10))
        }

    @Test
    fun `only the checkpoints asked are answered, though others share their subscriptions and partitions`(): Unit =
        runBlocking {
            val store = createStore()
            store.save(group, Checkpoint.of("saga", 0, 1))
            store.save(group, Checkpoint.of("projection", 1, 2))
            store.save(group, Checkpoint.of("reactor", 0, 3))
            val asked = listOf(Checkpoint.of("saga", 1, 0), Checkpoint.of("projection", 0, 0))
            store.begin(group, asked).assert().containsExactlyInAnyOrderElementsOf(asked)
        }

    @Test
    fun `no first checkpoint is answered with none, and one named twice is refused with nothing stored`(): Unit =
        runBlocking {
            val store = createStore()
            store.begin(group, emptyList()).assert().isEmpty()
            assertThrownBy<IllegalArgumentException> {
                runBlocking {
                    store.begin(
                        group,
                        listOf(Checkpoint.of("saga", 0, 0), Checkpoint.of("saga", 1, 0), Checkpoint.of("saga", 0, 9)),
                    )
                }
            }
            store.list(group).assert().isEmpty()
        }

    @Test
    fun `the first checkpoints of many subscriptions over many partitions are stored at once`(): Unit = runBlocking {
        // A growth of a large service: every subscription in every added partition.
        val store = createStore()
        val first = (1..FAN_OUT_SUBSCRIPTIONS).flatMap { subscription ->
            (0 until FAN_OUT_PARTITIONS).map { Checkpoint.of("Saga$subscription.onOrder", it, 0) }
        }
        store.begin(group, first).assert().hasSameElementsAs(first).hasSize(first.size)
        store.list(group).assert().hasSize(first.size)
    }

    @Test
    fun `concurrent first checkpoints of the same keys are all answered the same, those of one of them`(): Unit =
        runBlocking {
            val store = createStore()
            // Overlapping, in opposite orders: whichever stores a key first, every other one is answered it.
            val answers = coroutineScope {
                (1L..CONCURRENT_BEGINS).map { position ->
                    async(Dispatchers.Default) {
                        val first = (0 until BATCH_PARTITIONS).map { Checkpoint.of("saga", it, position) }
                        store.begin(group, if (position % 2 == 0L) first else first.reversed())
                    }
                }.awaitAll()
            }
            val stored = store.list(group)
            stored.map { it.partition }.assert().containsExactlyInAnyOrderElementsOf(0 until BATCH_PARTITIONS)
            stored.map { it.position }.toSet().assert().hasSize(1)
            answers.forEach { it.assert().containsExactlyInAnyOrderElementsOf(stored) }
        }

    @Test
    fun `listing a group beside a first-checkpoint begin never observes a partial set`(): Unit = runBlocking {
        val store = createStore()
        val size = 8
        val first = (0 until size).map { Checkpoint.of("sub-$it", 0, 0L) }
        repeat(8) { round ->
            val target = CheckpointGroup.of(LeaseGroup.of(service, "vis-$round"))
            val observed = coroutineScope {
                val writer = async(Dispatchers.Default) { store.begin(target, first) }
                val reader = async(Dispatchers.Default) {
                    buildList {
                        while (!writer.isCompleted) {
                            add(store.list(target).size)
                        }
                        add(store.list(target).size)
                    }
                }
                writer.await()
                reader.await()
            }
            observed.assert().allMatch { it == 0 || it == size }
            store.list(target).assert().hasSize(size)
        }
    }

    @Test
    fun `a first checkpoint beside saves of the same key never takes them back`(): Unit = runBlocking {
        val store = createStore()
        coroutineScope {
            (1L..CONCURRENT_BEGINS).flatMap { position ->
                listOf(
                    async(Dispatchers.Default) { store.save(group, Checkpoint.of("saga", 0, position)) },
                    async(Dispatchers.Default) {
                        // What stood when it was answered: a position one of the saves, or this one, stored.
                        store.begin(group, listOf(Checkpoint.of("saga", 0, 0))).single().position
                            .assert().isBetween(0L, CONCURRENT_BEGINS)
                        Unit
                    },
                )
            }.awaitAll()
        }
        store.position(group, "saga", 0).assert().isEqualTo(CONCURRENT_BEGINS)
    }

    @Test
    fun `the services of a group name are those with a checkpoint under it, each once`(): Unit = runBlocking {
        val store = createStore()
        val name = "services_$service"
        val first = LeaseGroup.of(service, name)
        store.saveAll(CheckpointGroup.of(first), emptyList())
        store.services(name).assert().isEmpty()
        store.begin(CheckpointGroup.of(first), listOf(Checkpoint.of("saga", 0, 0)))
        store.services(name).assert().containsExactly(service)
        store.saveAll(CheckpointGroup.of(first), listOf(Checkpoint.of("saga", 1, 3), Checkpoint.of("reactor", 0, 5)))
        listOf("i-1", "i-2").forEach { store.save(CheckpointGroup.of(first, it), Checkpoint.of("saga", 0, 1)) }
        store.services(name).assert().containsExactly(service)
        store.save(CheckpointGroup.of(LeaseGroup.of("${service}_2", name), "i-1"), Checkpoint.of("saga", 0, 1))
        store.save(CheckpointGroup.of(LeaseGroup.of("", name)), Checkpoint.of("saga", 0, 1))
        store.services(name).assert().containsExactlyInAnyOrder(service, "${service}_2", "")
    }

    @Test
    fun `the services of a group name are never those of another name`(): Unit = runBlocking {
        // Names a pattern, a prefix, a case fold or a key joined with '/' would take for one another.
        val store = createStore()
        val last = "services_$service"
        val name = "a/$last"
        val near = listOf(
            "${name}_2",
            "$name#i",
            "$name/i",
            "topic:$name",
            "topic-partitions:$name",
            "intake:$name",
            name.dropLast(1),
            name.uppercase(),
            name.replace('_', '%'),
        )
        val holders = mapOf(name to service, last to "$service/a") +
            near.mapIndexed { index, each -> each to "${service}_$index" }
        holders.forEach { (groupName, holder) ->
            store.save(CheckpointGroup.of(LeaseGroup.of(holder, groupName)), Checkpoint.of("saga", 0, 1))
        }
        holders.forEach { (groupName, holder) -> store.services(groupName).assert().containsExactly(holder) }
    }

    protected companion object {
        private const val BATCH_PARTITIONS = 4
        private const val FAN_OUT_SUBSCRIPTIONS = 42
        private const val FAN_OUT_PARTITIONS = 64
        private const val CONCURRENT_BEGINS = 16L
        internal const val GROUP_SUFFIX = 12
        private const val CONCURRENT_SAVES = 64L
    }
}
