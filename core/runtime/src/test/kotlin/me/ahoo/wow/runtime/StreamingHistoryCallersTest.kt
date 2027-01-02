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

package me.ahoo.wow.runtime

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.access.AccessStampOptions
import me.ahoo.wow.runtime.access.AccessWalking
import me.ahoo.wow.runtime.access.accessWalkingWithMembership
import me.ahoo.wow.runtime.ledger.UnreplayableHistoryException
import me.ahoo.wow.runtime.snapshot.RebuiltSnapshots
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.access.ClaimedLog
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent.AccessStamped.Cause
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies that snapshot rebuilds ([RebuiltSnapshots]) and access walks ([AccessWalking]) stream aggregate histories
 * incrementally without buffering full lists and preserve store-vs-replay error classification (#8893).
 */
class StreamingHistoryCallersTest {
    data class Update(val department: String, val delta: Int = 1)
    data class Updated(val department: String, val delta: Int = 1)
    data class Doc(val department: String = "", val count: Int = 0)

    private val type = AggregateType("office", "doc")
    private val ref = type.ref("tenant", "d-1")

    private val departmentAttr = AccessAttribute.single<Doc, String>("department", String::class.java)

    private fun model(onEvolve: (Int) -> Unit = {}): AggregateModel<Doc> = aggregate("office", "doc") {
        initial { Doc() }
        decide<Update>(Creation.ALLOWED) { _, cmd -> Decision.events(Updated(cmd.department, cmd.delta)) }
        evolveTo<Updated> { state, event ->
            val next = state.count + event.delta
            onEvolve(next)
            Doc(event.department, next)
        }
        access(departmentAttr) { it.department }
    }

    private suspend fun seed(log: InMemoryEventLog, count: Int) {
        val kernel = Kernel(log)
        val m = model()
        repeat(count) { i ->
            val op = Operator.of("user-${i + 1}", "User ${i + 1}")
            kernel.execute(m, Command("c-${i + 1}", "r-${i + 1}", ref, Update("dept-${i + 1}"), operator = op))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }
    }

    @Test
    fun `RebuiltSnapshots streams history incrementally and preserves store vs replay failures`(): Unit = runBlocking {
        val backing = InMemoryEventLog()
        seed(backing, 4)

        val emitted = AtomicInteger(0)
        val atEvolve = ArrayList<Int>()
        val streamingLog = object : EventLog by backing {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
                backing.read(ref, fromVersion, toVersion).collect { stream ->
                    emitted.incrementAndGet()
                    emit(stream)
                }
            }
        }
        val rebuilt = RebuiltSnapshots(Kernel(streamingLog), EventCodec(), streamingLog)
        val snapshot = checkNotNull(rebuilt.recordOf(model { atEvolve += emitted.get() }, ref))
        atEvolve.assert().containsExactly(1, 2, 3, 4)
        snapshot.version.assert().isEqualTo(4)
        snapshot.firstOperator.assert().isEqualTo(Operator.of("user-1", "User 1"))
        snapshot.operator.assert().isEqualTo(Operator.of("user-4", "User 4"))
        snapshot.access.assert().isEqualTo(mapOf("department" to "dept-4"))

        // Empty aggregate returns null.
        rebuilt.recordOf(model(), type.ref("tenant", "missing")).assert().isNull()

        // Store read outage escapes raw (not wrapped as UnreplayableHistoryException).
        val failingLog = object : EventLog by backing {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
                throw StorageUnavailableException("store offline")
            }
        }
        assertThrows<StorageUnavailableException> {
            runBlocking { RebuiltSnapshots(Kernel(failingLog), EventCodec(), failingLog).recordOf(model(), ref) }
        }

        // Domain evolve failure wraps in UnreplayableHistoryException and stops upstream immediately.
        val pulled = AtomicInteger(0)
        val gappedLog = object : EventLog by backing {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
                backing.read(ref, fromVersion, toVersion).collect { stream ->
                    pulled.incrementAndGet()
                    emit(stream)
                }
            }
        }
        val explodingModel = model { count -> check(count < 2) { "boom at v2" } }
        assertThrows<UnreplayableHistoryException> {
            runBlocking { RebuiltSnapshots(Kernel(gappedLog), EventCodec(), gappedLog).recordOf(explodingModel, ref) }
        }
        pulled.get().assert().isEqualTo(2)
    }

    @Test
    fun `AccessWalking streams history incrementally without buffering`(): Unit = runBlocking {
        val backing = InMemoryEventLog()
        seed(backing, 4)

        val emitted = AtomicInteger(0)
        val atEvolve = ArrayList<Int>()
        val streamingLog = object : EventLog by backing {
            private val self = this

            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
                backing.read(ref, fromVersion, toVersion).collect { stream ->
                    emitted.incrementAndGet()
                    emit(stream)
                }
            }

            override val accessWalks: AccessWalks = object : AccessWalks by backing.accessWalks {
                override suspend fun <T> afterClaim(
                    type: me.ahoo.wow.api.aggregate.AggregateType,
                    block: suspend (ClaimedLog) -> T,
                ): T = block(ClaimedLog.of(self, this, type, walk(type)))
            }
        }

        val m = model { atEvolve += emitted.get() }
        val walking = accessWalkingWithMembership(
            context = "office",
            group = LeaseGroup.of("service", "office"),
            node = "n-1",
            models = listOf(m),
            kernel = Kernel(streamingLog),
            logOf = { streamingLog },
            leases = InMemoryLeaseStore(),
            options = AccessStampOptions(),
            heartbeat = true,
        )

        val stamped = checkNotNull(walking.stampCurrent(m, ref, Cause.CATCH_UP))
        atEvolve.assert().containsExactly(1, 2, 3, 4)
        stamped.version.assert().isEqualTo(4)

        // Walk path also streams and keeps store failures raw rather than wrapping in UnreplayableHistoryException.
        val offlineLog = object : EventLog by backing {
            private val self = this

            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = flow {
                throw StorageUnavailableException("log offline")
            }

            override val accessWalks: AccessWalks = object : AccessWalks by backing.accessWalks {
                override suspend fun <T> afterClaim(
                    type: me.ahoo.wow.api.aggregate.AggregateType,
                    block: suspend (ClaimedLog) -> T,
                ): T = block(ClaimedLog.of(self, this, type, walk(type)))
            }
        }
        val offlineWalking = accessWalkingWithMembership(
            context = "office",
            group = LeaseGroup.of("service", "office"),
            node = "n-1",
            models = listOf(m),
            kernel = Kernel(offlineLog),
            logOf = { offlineLog },
            leases = InMemoryLeaseStore(),
            options = AccessStampOptions(),
            heartbeat = true,
        )
        assertThrows<StorageUnavailableException> {
            runBlocking { offlineWalking.stampCurrent(m, ref, Cause.CATCH_UP) }
        }
    }
}
