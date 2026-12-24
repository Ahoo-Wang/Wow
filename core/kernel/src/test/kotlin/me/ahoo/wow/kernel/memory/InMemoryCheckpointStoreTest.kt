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

package me.ahoo.wow.kernel.memory

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.tck.subscription.CheckpointStoreSpec
import org.junit.jupiter.api.Test

class InMemoryCheckpointStoreTest : CheckpointStoreSpec() {
    override fun createStore(): CheckpointStore = InMemoryCheckpointStore()

    @Test
    fun `a list read while first checkpoints are stored holds all of a begin's or none`(): Unit = runBlocking {
        // Certain, not likely: a begin and a list of one group exclude each other, so no list falls into one.
        val store = InMemoryCheckpointStore()
        val group = CheckpointGroup.of(LeaseGroup.of("svc", "g"))
        val sizes = coroutineScope {
            val begins = (0 until BEGINS).map { partition ->
                async(Dispatchers.Default) {
                    store.begin(group, (0 until SUBSCRIPTIONS).map { Checkpoint.of("s-$it", partition, 0) })
                }
            }
            val lists = List(LISTS) { async(Dispatchers.Default) { store.list(group).size } }
            begins.awaitAll()
            lists.awaitAll()
        }
        sizes.forEach { (it % SUBSCRIPTIONS).assert().isZero() }
        store.list(group).assert().hasSize(BEGINS * SUBSCRIPTIONS)
    }

    private companion object {
        const val BEGINS = 64
        const val SUBSCRIPTIONS = 40
        const val LISTS = 256
    }
}
