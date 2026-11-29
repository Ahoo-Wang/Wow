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

package me.ahoo.wow.tck.snapshot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.selects.select
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Holds one write to a table's record on the test's side ([SnapshotStoreFixtures.createGatedStore]): the first one
 * after [arm] waits in [pass], on its writer's thread, until [release]; every other write passes. A case holds an
 * interleaving of two nodes with it, with no sleep: one node's write waits while the other acts.
 */
internal class RecordWriteGate {
    private val armed = AtomicBoolean()
    private val arrived = CompletableDeferred<Unit>()
    private val released = CountDownLatch(1)

    /** The next record write waits in [pass]. */
    fun arm() = armed.set(true)

    /** Called by the gated store before each of its record writes: the first after [arm] waits for [release]. */
    fun pass() {
        if (armed.compareAndSet(true, false)) {
            arrived.complete(Unit)
            released.await()
        }
    }

    /** Waits until a write is held, or until [action] ended without one: whether one is held. */
    suspend fun held(action: Deferred<*>): Boolean = select {
        arrived.onAwait { true }
        action.onAwait { false }
    }

    /** Lets the held write go, and every later one. */
    fun release() = released.countDown()
}
