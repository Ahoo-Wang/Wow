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

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.runtime.reservation.ReservationSubscription
import me.ahoo.wow.runtime.reservation.confirmedBy
import me.ahoo.wow.runtime.reservation.holdOf
import me.ahoo.wow.runtime.reservation.key
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration

/**
 * Single-entry decode isolation on [LogSource]: a log entry whose transport bytes cannot be decoded by this version
 * (such as a newer minor's incompatible shape) becomes an [UndecodableMessage] at that entry's version, parking only
 * its aggregate rather than stalling the shared partition tail for every other aggregate. Changed keys it cannot read
 * are read by the `reservation` subscription alone, which parks the aggregate for itself.
 */
class LogSourceIsolationTest {
    private val log = InMemoryEventLog(partitions = 1)
    private val checkpoints = RecordingCheckpoints()
    private val ledger = InMemoryFailureLedger()
    private val subscriptionId = SubscriptionId("shop", "CartView.onEvent")

    private fun record(id: String, version: Int): EventStreamRecord = EventStreamRecord(
        ref = cart(id),
        version = version,
        commandId = "c-$id-$version",
        requestId = "r-$id-$version",
        commandType = "shop.cart.Act",
        commitTime = 0L,
        events = listOf(EventRecord(ADDED, 1, "{}")),
        scope = Scope.NONE,
        appendId = "append-$id-$version",
    )

    @Test
    fun `LogSource tail and retryEntries should isolate undecodable transport entries at their own version`(): Unit =
        runBlocking {
            val badTransport = """{"trace":{"traceparent":null}}""".toByteArray()
            log.append(record("a", 1))
            log.append(record("a", 2), transport = badTransport)
            log.append(record("b", 1))

            val source = LogSource(log)
            val entries = source.tail(0, me.ahoo.wow.spi.transport.ReadPosition.First.of()).take(3).toList()
            UndecodableMessage.isUndecodable(entries[0]).assert().isFalse()
            UndecodableMessage.isUndecodable(entries[1]).assert().isTrue()
            entries[1].stream.ref.assert().isEqualTo(cart("a"))
            entries[1].stream.version.assert().isEqualTo(2)
            UndecodableMessage.isUndecodable(entries[2]).assert().isFalse()
            entries[2].stream.ref.assert().isEqualTo(cart("b"))

            val parked = ParkedAggregate.of(subscriptionId, cart("a"), 0, 2, "r", 0L)
            val retried = source.retryEntries(parked).toList()
            retried.size.assert().isEqualTo(1)
            UndecodableMessage.isUndecodable(retried.single()).assert().isTrue()
            retried.single().stream.version.assert().isEqualTo(2)
        }

    @Test
    fun `a bad log entry should park only its aggregate while other aggregates keep running and never pause`(): Unit =
        runBlocking {
            val handled = Handled()
            val runtime = SubscriptionRuntime(
                group = testGroup("shop"),
                source = LogSource(log),
                checkpoints = checkpoints,
                ledger = ledger,
                subscriptions = listOf(
                    Subscription("CartView.onEvent", SubscriptionFilter("shop", setOf("cart"))) { entry ->
                        handled.record(entry)
                    },
                ),
                signals = SignalSender.NONE,
                options = testOptions(),
            )
            try {
                runtime.start()
                runtime.startPartition(0)
                val bad = "{not-json".toByteArray()
                // Four different aggregates get undecodable log entries: none pauses the partition.
                log.append(record("bad-1", 1))
                log.append(record("bad-1", 2), transport = bad)
                log.append(record("bad-1", 3))
                log.append(record("bad-2", 1), transport = bad)
                log.append(record("bad-3", 1), transport = bad)
                log.append(record("bad-4", 1), transport = bad)
                log.append(record("good", 1))

                eventually { handled.versionsOf("good") == listOf(1) }
                eventually { ledger.parked(subscriptionId, cart("bad-1")) != null }
                handled.versionsOf("bad-1").assert().containsExactly(1)

                val parked = ledger.parked(subscriptionId, cart("bad-1"))!!
                parked.fromVersion.assert().isEqualTo(2)
                parked.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
                parked.reason.assert().startsWith(
                    "me.ahoo.wow.runtime.subscription.UndecodableEntryException: not decodable by this version; " +
                        "caused by ",
                )
                listOf("bad-2", "bad-3", "bad-4").forEach { id ->
                    eventually { ledger.parked(subscriptionId, cart(id)) != null }
                }
                runtime.paused().assert().isEmpty()

                // Retrying while still unreadable keeps it parked cleanly; skipping unblocks subsequent versions.
                runtime.retry("CartView.onEvent", cart("bad-1")).assert().isEqualTo(RetryOutcome.PARKED)
                runtime.skip("CartView.onEvent", cart("bad-1")).assert().isTrue()
                log.append(record("bad-1", 4))
                eventually { handled.versionsOf("bad-1") == listOf(1, 4) }
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `changed keys that cannot be read should park their aggregate for the reservation subscription alone`(): Unit =
        runBlocking {
            val handled = Handled()
            val reservations = InMemoryReservationStore()
            val keys = KeyReservations(reservations, log)
            val reservation = SubscriptionId("shop", SystemSubscriptions.RESERVATION)
            val runtime = SubscriptionRuntime(
                group = testGroup("shop"),
                source = LogSource(log),
                checkpoints = checkpoints,
                ledger = ledger,
                subscriptions = listOf(
                    ReservationSubscription("shop", keys).subscription,
                    Subscription("CartView.onEvent", SubscriptionFilter("shop", setOf("cart"))) { entry ->
                        handled.record(entry)
                    },
                ),
                signals = SignalSender.NONE,
                options = testOptions(),
            )
            val scope = ReservationScope.of(cart("good").type, cart("good").tenantId, "name")

            suspend fun reserving(id: String, version: Int, key: String): EventStreamRecord {
                val hold = holdOf(cart(id), version = version)
                keys.reserve(scope, scope.key(key), hold).assert().isTrue()
                return record(id, version).copyWith(keyChanges = KeyChanges.of(listOf(scope.key(key)), hold = hold.id))
            }
            try {
                runtime.start()
                runtime.startPartition(0)
                val unreadable = listOf(
                    """{"reserved":[{"namespace":"name","digest":"k","system":null}]}""",
                    """{"reserved":[{"namespace":"name","digest":"k"}]}""",
                    """{"released":"bad"}""",
                    "{not-json",
                    // Keys reserved by no named hold, as a release candidate of Wow 10 wrote them.
                    """{"reserved":[{"namespace":"name","digest":"${scope.digestOf("old")}"}]}""",
                )
                // Five aggregates' keys cannot be read: none pauses the partition, whose next entry is served.
                unreadable.forEachIndexed { n, text ->
                    log.append(record("bad-$n", 1).copyWith(keyChanges = KeyChanges.ofText(text)))
                }
                log.append(reserving("good", 1, "kept"))

                eventually { reservations.confirmedBy(scope, "kept", cart("good")) }
                unreadable.indices.forEach { n ->
                    eventually { ledger.parked(reservation, cart("bad-$n")) != null }
                    eventually { handled.versionsOf("bad-$n") == listOf(1) }
                    ledger.parked(subscriptionId, cart("bad-$n")).assert().isNull()
                }
                ledger.parked(reservation, cart("bad-1"))!!.reason.assert().startsWith(
                    "me.ahoo.wow.runtime.subscription.UndecodableEntryException: not decodable by this version; " +
                        "caused by ",
                )
                runtime.paused().assert().isEmpty()

                // Still unreadable, it stays parked; skipped, the aggregate's later keys are confirmed.
                runtime.retry(SystemSubscriptions.RESERVATION, cart("bad-1")).assert().isEqualTo(RetryOutcome.PARKED)
                runtime.skip(SystemSubscriptions.RESERVATION, cart("bad-1")).assert().isTrue()
                log.append(reserving("bad-1", 2, "later"))
                eventually { reservations.confirmedBy(scope, "later", cart("bad-1")) }
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `LogSource tail should still propagate systemic storage failures`(): Unit = runBlocking {
        val unavailable = object : EventLog by log {
            override fun tail(partition: Int, after: Long?): Flow<LogEntry> = flow {
                throw StorageUnavailableException("db down")
            }
        }
        assertThrows<StorageUnavailableException> {
            LogSource(unavailable).tail(0, me.ahoo.wow.spi.transport.ReadPosition.First.of()).first()
        }
        val timedOut = object : EventLog by log {
            override fun tail(partition: Int, after: Long?): Flow<LogEntry> = flow {
                throw StorageTimeoutException(Duration.ofSeconds(1))
            }
        }
        assertThrows<StorageTimeoutException> {
            LogSource(timedOut).tail(0, me.ahoo.wow.spi.transport.ReadPosition.First.of()).first()
        }

        fun logWithEntryThrowing(failure: Throwable): EventLog {
            val entry = mockk<LogEntry> {
                every { position } returns LogPosition(0, 1L)
                every { stream } returns record("a", 1)
                every { decodedTransport } throws failure
            }
            return object : EventLog by log {
                override fun tail(partition: Int, after: Long?): Flow<LogEntry> = flowOf(entry)
            }
        }
        assertThrows<CancellationException> {
            LogSource(logWithEntryThrowing(CancellationException("stop")))
                .tail(0, me.ahoo.wow.spi.transport.ReadPosition.First.of()).first()
        }
        assertThrows<StorageUnavailableException> {
            LogSource(logWithEntryThrowing(StorageUnavailableException("db down")))
                .tail(0, me.ahoo.wow.spi.transport.ReadPosition.First.of()).first()
        }
        assertThrows<StorageTimeoutException> {
            LogSource(logWithEntryThrowing(StorageTimeoutException(Duration.ofSeconds(1))))
                .tail(0, me.ahoo.wow.spi.transport.ReadPosition.First.of()).first()
        }
    }
}
