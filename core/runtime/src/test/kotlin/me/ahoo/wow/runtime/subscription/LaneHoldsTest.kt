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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.subscription.Checkpoint
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * #7803: a lane held after an unrecorded entry waits for the checkpoint stored past it, and asks for the save once it
 * has an entry queued and the watermark is past the entry, not before; a stopped worker holds nothing.
 */
class LaneHoldsTest {
    private val subscription = Subscription.messages("wow.commands", "shop") { HandledEntry.NOTHING }

    @Volatile
    private var watermark = 0L
    private val saves = CheckpointSaves(subscription, 0, 0L) { Checkpoint.of(subscription.name, 0, watermark) }
    private val asked = AtomicInteger()
    private val holds = LaneHolds(saves, this, { watermark }, { asked.incrementAndGet() })
    private val ref = cart("x")

    private fun stored(position: Long) = runBlocking { saves.saved(Checkpoint.of(subscription.name, 0, position)) }

    private fun underMonitor(block: () -> Unit) = synchronized(this) { block() }

    @Test
    fun `a lane should wait until a checkpoint at or past its entry is stored`(): Unit = runBlocking {
        val held = launch(start = CoroutineStart.UNDISPATCHED) { holds.hold(ref, 2) { false } }
        held.isActive.assert().isTrue()
        stored(1)
        yield()
        held.isActive.assert().isTrue()
        stored(2)
        held.join()
        // Nothing queued: it asked for no save.
        asked.get().assert().isEqualTo(0)
    }

    @Test
    fun `a lane with an entry queued should ask for a save once the watermark is past its entry`(): Unit =
        runBlocking {
            val held = launch(start = CoroutineStart.UNDISPATCHED) { holds.hold(ref, 2) { true } }
            // A lane with nothing queued asks for nothing, wherever the watermark is.
            val idle = launch(start = CoroutineStart.UNDISPATCHED) { holds.hold(cart("y"), 1) { false } }
            asked.get().assert().isEqualTo(0)
            watermark = 1
            underMonitor { holds.moved() }
            asked.get().assert().isEqualTo(0)
            watermark = 2
            underMonitor { holds.moved() }
            asked.get().assert().isEqualTo(1)
            underMonitor { holds.queued(ref) }
            asked.get().assert().isEqualTo(2)
            stored(2)
            held.join()
            idle.join()
            // Released, the lane asks for nothing more.
            underMonitor {
                holds.moved()
                holds.queued(ref)
            }
            asked.get().assert().isEqualTo(2)
        }

    @Test
    fun `a stopped worker should hold nothing`(): Unit = runBlocking {
        holds.hold(ref, 5) { null }
        underMonitor { holds.queued(ref) }
        asked.get().assert().isEqualTo(0)
    }

    @Test
    fun `a save of a position not past the stored one should change nothing`(): Unit = runBlocking {
        stored(3)
        stored(2)
        watermark = 3
        saves.unsaved().assert().isNull()
    }

    @Test
    fun `holdWhileRunning waits for the checkpoint store and stops early when the worker stops (#8967)`(): Unit =
        runBlocking {
            val stop = CompletableDeferred<Unit>()
            // Watermark already past target: asks for a save immediately and returns true once stored.
            watermark = 2
            val immediate = async(start = CoroutineStart.UNDISPATCHED) { holds.holdWhileRunning(ref, 2, stop) }
            asked.get().assert().isEqualTo(1)
            stored(2)
            immediate.await().assert().isTrue()

            // Already stored: fast-path returns true without waiting.
            saves.awaitStored(2, stop).assert().isTrue()

            // Watermark below target: waits until moved() asks for a save, or returns false if stop completes first.
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { holds.holdWhileRunning(ref, 4, stop) }
            asked.get().assert().isEqualTo(1)
            watermark = 4
            underMonitor { holds.moved() }
            asked.get().assert().isEqualTo(2)
            stop.complete(Unit)
            waiting.await().assert().isFalse()

            // Already stopped: returns false at once without asking for a save.
            holds.holdWhileRunning(ref, 5, stop).assert().isFalse()
            saves.awaitStored(5, stop).assert().isFalse()
            asked.get().assert().isEqualTo(2)

            // Wake signal completes while waiting (and already completed): returns false without waiting for stop.
            val runningStop = CompletableDeferred<Unit>()
            val wake = CompletableDeferred<Unit>()
            val woken = async(start = CoroutineStart.UNDISPATCHED) {
                holds.holdWhileRunning(ref, 6, runningStop, wake)
            }
            wake.complete(Unit)
            woken.await().assert().isFalse()
            holds.holdWhileRunning(ref, 6, runningStop, wake).assert().isFalse()
            saves.awaitStored(6, runningStop, wake).assert().isFalse()
        }
}
