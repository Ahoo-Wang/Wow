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

package me.ahoo.wow.spi.subscription

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import org.junit.jupiter.api.Test

/** The default a backend gets when it overrides only what a [CheckpointStore] must have, and [Checkpoint]'s rules. */
class CheckpointStoreTest {
    /** A store of the required members alone, its checkpoints in a list. */
    private val store = object : CheckpointStore {
        val saved = mutableListOf<Pair<CheckpointGroup, Checkpoint>>()

        override suspend fun loadCheckpoint(group: CheckpointGroup, subscription: String, partition: Int) = saved
            .lastOrNull { (of, it) -> of == group && it.subscription == subscription && it.partition == partition }
            ?.second

        override suspend fun list(group: CheckpointGroup): List<Checkpoint> =
            saved.filter { it.first == group }.map { it.second }

        override suspend fun listByIncarnation(group: LeaseGroup): Map<String, List<Checkpoint>> =
            saved.filter { it.first.group == group }.groupBy({ it.first.incarnation }, { it.second })

        override suspend fun services(group: String): Set<String> =
            saved.filter { it.first.group.name == group }.mapTo(HashSet()) { it.first.group.service }

        override suspend fun saveAll(group: CheckpointGroup, checkpoints: List<Checkpoint>) {
            saved += checkpoints.map { group to it }
        }

        override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> =
            Checkpoint.inKeyOrder(checkpoints).map { first ->
                loadCheckpoint(group, first.subscription, first.partition) ?: first.also { saved += group to it }
            }
    }

    private val g = CheckpointGroup.of(LeaseGroup.of("svc", "g"))

    @Test
    fun `a subscription's checkpoints default to the group's list, filtered to it`(): Unit = runBlocking {
        val saved = listOf(Checkpoint.of("saga", 0, 3), Checkpoint.of("saga", 1, 5), Checkpoint.of("other", 0, 7))
        store.saveAll(g, saved)
        store.saveAll(CheckpointGroup.of(LeaseGroup.of("svc", "h")), listOf(Checkpoint.of("saga", 0, 9)))
        store.list(g, "saga").assert()
            .containsExactlyInAnyOrder(Checkpoint.of("saga", 0, 3), Checkpoint.of("saga", 1, 5))
        store.list(g, "none").assert().isEmpty()
    }

    @Test
    fun `a checkpoint's leader epoch is never negative`() {
        assertThrownBy<IllegalArgumentException> { Checkpoint.of("saga", 0, 1L, leaderEpoch = -1) }
            .hasMessageContaining("never negative")
    }

    @Test
    fun `first checkpoints are written by subscription, then partition, whatever order they are asked in`() {
        Checkpoint.inKeyOrder(emptyList()).assert().isEmpty()
        Checkpoint.inKeyOrder(
            listOf(Checkpoint.of("saga", 1, 0L), Checkpoint.of("board", 2, 7L), Checkpoint.of("saga", 0, 3L, 4)),
        ).assert().containsExactly(
            Checkpoint.of("board", 2, 7L),
            Checkpoint.of("saga", 0, 3L, 4),
            Checkpoint.of("saga", 1, 0L),
        )
    }

    @Test
    fun `a subscription and partition named twice among first checkpoints is refused, alike or not`() {
        // Apart in the list, and alike or not in what they ask: neither is the store's to choose.
        listOf(Checkpoint.of("saga", 1, 0L), Checkpoint.of("saga", 1, 9L)).forEach { again ->
            assertThrownBy<IllegalArgumentException> {
                Checkpoint.inKeyOrder(listOf(Checkpoint.of("saga", 1, 0L), Checkpoint.of("board", 1, 0L), again))
            }.hasMessageContaining("saga in partition 1")
        }
    }

    @Test
    fun `Checkpoint advance enforces monotonic position and leader epoch fence`() {
        val base = Checkpoint.of("saga", 0, 10L, leaderEpoch = 2)
        Checkpoint.advance(null, base).assert().isEqualTo(base)
        Checkpoint.advance(base, Checkpoint.of("saga", 0, 15L, leaderEpoch = 1)).assert().isNull()
        Checkpoint.advance(base, Checkpoint.of("saga", 0, 10L, leaderEpoch = 1)).assert().isNull()
        Checkpoint.advance(base, Checkpoint.of("saga", 0, 5L, leaderEpoch = 3)).assert().isNull()
        Checkpoint.advance(base, Checkpoint.of("saga", 0, 10L, leaderEpoch = 2)).assert().isNull()
        Checkpoint.advance(base, Checkpoint.of("saga", 0, 10L, leaderEpoch = null)).assert().isNull()
        Checkpoint.advance(base, Checkpoint.of("saga", 0, 10L, leaderEpoch = 3))
            .assert().isEqualTo(Checkpoint.of("saga", 0, 10L, leaderEpoch = 3))
        Checkpoint.advance(base, Checkpoint.of("saga", 0, 15L, leaderEpoch = null))
            .assert().isEqualTo(Checkpoint.of("saga", 0, 15L, leaderEpoch = null))
        Checkpoint.advance(base, Checkpoint.of("saga", 0, 15L, leaderEpoch = 3))
            .assert().isEqualTo(Checkpoint.of("saga", 0, 15L, leaderEpoch = 3))
        Checkpoint.advance(Checkpoint.of("saga", 0, 10L), Checkpoint.of("saga", 0, 10L, leaderEpoch = 0))
            .assert().isEqualTo(Checkpoint.of("saga", 0, 10L, leaderEpoch = 0))
    }

    @Test
    fun `a group prints its parts for logs, a tool's own group its name alone, an incarnation after a hash`() {
        LeaseGroup.of("svc", "topic:t").display.assert().isEqualTo("svc/topic:t")
        LeaseGroup.of("", "wow.migrate/shop").display.assert().isEqualTo("wow.migrate/shop")
        CheckpointGroup.of(LeaseGroup.of("svc", "topic:t")).display.assert().isEqualTo("svc/topic:t")
        CheckpointGroup.of(LeaseGroup.of("svc", "topic:t"), "id-1").display.assert().isEqualTo("svc/topic:t#id-1")
        assertThrownBy<IllegalArgumentException> { LeaseGroup.of("svc", " ") }
    }
}
