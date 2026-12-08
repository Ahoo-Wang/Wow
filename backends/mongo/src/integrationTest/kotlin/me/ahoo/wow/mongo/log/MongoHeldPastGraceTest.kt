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

package me.ahoo.wow.mongo.log

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.STALL_GRACE
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.LogEntry
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds

/**
 * #8430: the TCK's case of a writer held in flight releases it within moments; held past [STALL_GRACE], the held
 * stream's sequence is sealed by the other node's tail, which then gives that node's commits above it, and the held
 * write, released, meets the seal and lands from a new block above them. What the tail gives is still every commit
 * once, in sequence order.
 */
class MongoHeldPastGraceTest : MongoLogFixtures() {
    @Test
    fun `a write held past the stall grace lands above the seal of its sequence, and the tail gives every commit`(): Unit =
        runBlocking {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val armed = AtomicBoolean(true)
            val hold = {
                if (armed.compareAndSet(true, false)) {
                    entered.countDown()
                    release.await(TAIL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
            }
            val client = faulty(
                insert = { document, write ->
                    if (document.containsKey(MongoEventLog.VERSION)) hold()
                    write()
                },
                many = { documents, insert ->
                    if (documents.any { it.containsKey(MongoEventLog.VERSION) }) hold()
                    insert(documents)
                },
            )
            // Its append's deadline runs through the hold and the round trips after the seal.
            val options = MongoEventLogOptions(appendTimeout = TAIL_TIMEOUT_MS.milliseconds * 2)
            val held = MongoEventLog(client, MongoLogFixture.DATABASE, context, 1, options = options)
                .also { it.createSchema() }
            val reader = createLog(context, 1)
            val delivered = ConcurrentLinkedQueue<LogEntry>()
            val tailing = launch { reader.tail(0).collect { delivered += it } }
            try {
                val heldStream = stream("held", 1)
                val holding = async(Dispatchers.IO) { held.append(heldStream) }
                withContext(Dispatchers.IO) { entered.await(TAIL_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
                    .assert().describedAs("the held node's insert reached its hold").isTrue()
                val others = (1..OTHERS).map { (reader.append(stream("b", it)) as AppendOutcome.Committed).position }
                // The tail passes the held sequence only once it sealed it, after the grace: an event, not a sleep.
                withTimeoutOrNull(TAIL_TIMEOUT_MS) { while (delivered.size < OTHERS) delay(POLL_MS) }
                delivered.map { it.position }.assert().describedAs("the other node's commits, given past the seal")
                    .isEqualTo(others)
                release.countDown()
                val landed = (holding.await() as AppendOutcome.Committed).position
                (landed.sequence > others.last().sequence).assert()
                    .describedAs(
                        "the held write, released after its sequence was sealed, lands at $landed above $others"
                    )
                    .isTrue()
                reader.positionOf(heldStream.ref, 1).assert().isEqualTo(landed)
                withTimeoutOrNull(TAIL_TIMEOUT_MS) { while (delivered.size < OTHERS + 1) delay(POLL_MS) }
                delivered.map { it.position }.assert().describedAs("every commit once, in sequence order")
                    .isEqualTo(others + landed)
            } finally {
                release.countDown()
                tailing.cancel()
            }
        }

    private companion object {
        const val OTHERS = 4
        const val POLL_MS = 10L
    }
}
