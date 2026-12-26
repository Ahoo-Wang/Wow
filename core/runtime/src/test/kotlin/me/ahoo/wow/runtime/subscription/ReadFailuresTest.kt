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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.subscription.ReadFailures.Companion.READS_ON
import me.ahoo.wow.spi.subscription.Checkpoint
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Which of a runtime's subscriptions cannot read a partition ([SubscriptionProgress.failing]), since when and with what,
 * and when a read has succeeded again: once an entry was taken, or, where none comes, once a read has gone on for
 * [READS_ON] (#10404).
 */
class ReadFailuresTest {
    private val failures = ReadFailures()

    /** What the reads of partition 0 fail with [seconds] into the test, null while they do not. */
    private fun at(seconds: Long): FailingPartition? = failures.of("board", 0, seconds.seconds.inWholeNanoseconds)

    private fun begins(seconds: Long) = failures.began(seconds.seconds.inWholeNanoseconds)

    private fun fails(seconds: Long, cause: Exception = IllegalStateException("alice")) =
        failures.failed(cause, seconds.seconds.inWholeNanoseconds)

    @Test
    fun `reads fail since the first failure, with the last one's class, until an entry is taken`() {
        begins(0)
        at(1).assert().isNull()
        fails(1)
        at(3).assert().isEqualTo(FailingPartition("board", 0, 2.seconds, IllegalStateException::class.java.name))
        begins(4)
        fails(5, IllegalArgumentException("bob"))
        at(6).assert().isEqualTo(FailingPartition("board", 0, 5.seconds, IllegalArgumentException::class.java.name))
        begins(7)
        at(7).assert().isNotNull()
        failures.succeeded()
        at(7).assert().isNull()
    }

    @Test
    fun `a read that waits without an entry has succeeded once it outlasts one an unreachable broker fails`() {
        val on = READS_ON.inWholeSeconds
        fails(0)
        // The backoff after a failure is no read that goes on, however long.
        at(on + 1).assert().isNotNull()
        // Each read fails after a minute: failing all along, since the first.
        (1..5L).forEach { minute ->
            begins(minute * 60)
            at(minute * 60 + 59).assert().isNotNull()
            fails(minute * 60 + 60)
        }
        at(360)!!.failingFor.assert().isEqualTo(360.seconds)

        begins(361)
        at(360 + on).assert().isNotNull()
        at(361 + on).assert().isNull()
        // Reading for an hour, then failing anew: since then.
        fails(4_000)
        at(4_001)!!.failingFor.assert().isEqualTo(1.seconds)
    }

    private val log = InMemoryEventLog(partitions = 1)
    private val checkpoints = InMemoryCheckpointStore()

    /** The log, whose partition's head cannot be read while [headless], nor, while [gone], its first entries. */
    private inner class Gapped(private val inner: EntrySource = LogSource(log)) : EntrySource by inner {
        @Volatile
        var headless = false

        @Volatile
        var gone = false

        override suspend fun headOf(partition: Int): Long {
            check(!headless) { "No leader." }
            return inner.headOf(partition)
        }

        override fun tail(partition: Int, from: me.ahoo.wow.spi.transport.ReadPosition): Flow<SourcedEntry> = flow {
            check(!gone || from.offset > 0L) { "The entries of alice are gone." }
            emitAll(inner.tail(partition, from))
        }
    }

    private suspend fun reading(source: EntrySource, block: suspend (SubscriptionRuntime) -> Unit) {
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            source,
            checkpoints,
            InMemoryFailureLedger(),
            listOf(AHEAD, BEHIND).map { Subscription(it, SubscriptionFilter("shop")) {} },
            testOptions(),
            catchUps = Semaphore(1),
        )
        runtime.start(setOf(0))
        try {
            block(runtime)
        } finally {
            runtime.stop()
        }
    }

    private fun SubscriptionRuntime.failingNames(): List<String> = progressOf.failing().map { it.subscription }.sorted()

    @Test
    fun `a subscription whose catch-up fails is failing alone, until it reads on`(): Unit = runBlocking {
        val appender = Appender(log)
        repeat(3) { appender.append("a") }
        // One has read the partition; the other's next entries are gone, as retention leaves a topic's.
        checkpoints.saveAll(testGroup("group"), listOf(Checkpoint.of(AHEAD, 0, 3)))
        val source = Gapped().also { it.gone = true }
        reading(source) { runtime ->
            eventually { runtime.failingNames() == listOf(BEHIND) }
            // The other reads on meanwhile.
            appender.append("a")
            eventually { runtime.positions().single { it.subscription == AHEAD }.watermark == 4L }
            runtime.failingNames().assert().containsExactly(BEHIND)

            source.gone = false
            eventually { runtime.failingNames().isEmpty() }
            eventually { runtime.positions().all { it.watermark == 4L } }
        }
    }

    @Test
    fun `a partition whose head cannot be read as it opens fails every subscription, and none once it is given up`(): Unit =
        runBlocking {
            val source = Gapped().also { it.headless = true }
            reading(source) { runtime ->
                eventually { runtime.failingNames() == listOf(AHEAD, BEHIND) }
                source.headless = false
                eventually { runtime.failingNames().isEmpty() }
            }
            source.headless = true
            reading(source) { runtime ->
                eventually { runtime.failingNames() == listOf(AHEAD, BEHIND) }
                // Handed over: its reads are the next owner's.
                runtime.stopPartition(0)
                runtime.progressOf.failing().assert().isEmpty()
            }
        }

    private companion object {
        const val AHEAD = "ahead"
        const val BEHIND = "behind"
    }
}
