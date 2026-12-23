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

package me.ahoo.wow.kernel

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationLookup
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A reserved key's text goes no further than the decision that names it: neither what the kernel hands the log and the
 * reservation store, nor a line it logs, nor a failure it answers holds it. The key is often an email or a user name,
 * the log is never erased, and logs and answers leave the node.
 */
class KernelReservedKeyTextTest {
    /** Reserves [key]; its events do not name it, as a service that keeps the address out of its events writes them. */
    data class Register(val key: String)
    data class Move(val from: String, val to: String)
    data class Changed(val note: String)

    class User

    private val model = aggregate<User>("shop", "user") {
        initial { User() }
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            if (reserve(NAMES, body.key)) Decision.events(Changed("registered")) else Decision.reject("taken", "taken")
        }
        decideSuspending<Move> { _, body ->
            check(reserve(NAMES, body.to)) { "taken" }
            release(NAMES, body.from)
            Decision.events(Changed("moved"))
        }
        evolve<Changed> { }
    }

    private class TestClock : Clock() {
        var now = 1_700_000_000_000L

        override fun millis(): Long = now

        override fun instant(): Instant = Instant.ofEpochMilli(now)

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    /** The store, recording what each call hands it and what it answers; it confirms and takes over as told. */
    private inner class Recorded(private val delegate: ReservationStore) : ReservationStore {
        /** Drops the confirmations, as a crash after the append does. */
        var crashing = false

        /** Answers each confirmation as lost to another owner. */
        var losing = false

        /** Refuses each takeover, as one that keeps racing another writer. */
        var racing = false

        private fun <T> T.seen(scope: ReservationScope, digest: String): T = also { answer ->
            stored += "$scope $digest $answer"
            (answer as? Reservation)?.let { stored += it.digest }
        }

        override suspend fun reserve(
            scope: ReservationScope,
            digest: String,
            owner: AggregateRef,
            attempt: ReservationAttempt,
            ttl: Duration,
        ): ReserveOutcome = delegate.reserve(scope, digest, owner, attempt, ttl).seen(scope, digest)

        override suspend fun takeOver(
            scope: ReservationScope,
            digest: String,
            owner: AggregateRef,
            attempt: ReservationAttempt,
            ttl: Duration,
            expired: Reservation,
        ): Reservation? =
            (if (racing) null else delegate.takeOver(scope, digest, owner, attempt, ttl, expired)).seen(scope, digest)

        override suspend fun abandon(
            scope: ReservationScope,
            digest: String,
            owner: AggregateRef,
            attempt: ReservationAttempt,
        ): Boolean = delegate.abandon(scope, digest, owner, attempt).seen(scope, digest)

        override suspend fun confirm(scope: ReservationScope, digest: String, owner: AggregateRef, version: Int): ConfirmOutcome {
            val outcome = when {
                crashing -> ConfirmOutcome.Confirmed
                losing -> ConfirmOutcome.Taken.of(Reservation(scope, digest, user("thief"), null))
                else -> delegate.confirm(scope, digest, owner, version)
            }
            return outcome.seen(scope, digest)
        }

        override suspend fun release(scope: ReservationScope, digest: String, owner: AggregateRef, version: Int): Boolean =
            delegate.release(scope, digest, owner, version).seen(scope, digest)

        override suspend fun find(scope: ReservationScope, digest: String): Reservation? =
            delegate.find(scope, digest).seen(scope, digest)

        override suspend fun lookup(scope: ReservationScope, digest: String): ReservationLookup =
            delegate.lookup(scope, digest).seen(scope, digest)
    }

    private val stored = CopyOnWriteArrayList<String>()
    private val told = CopyOnWriteArrayList<String>()
    private val clock = TestClock()
    private val reservations = Recorded(InMemoryReservationStore(clock))
    private val log: EventLog = InMemoryEventLog(partitions = 1)
    private val kernel = Kernel(log, reservations = reservations, options = KernelOptions(reservationTtl = TTL))
    private val logger = LoggerFactory.getLogger("me.ahoo.wow") as Logger
    private val logged = ListAppender<ILoggingEvent>()
    private var level: Level? = null
    private var sequence = 0

    private fun user(id: String): AggregateRef = model.type.ref("t", id)

    @BeforeEach
    fun listen() {
        level = logger.level
        logger.level = Level.TRACE
        logged.start()
        logger.addAppender(logged)
    }

    @AfterEach
    fun stopListening() {
        logger.detachAppender(logged)
        logger.level = level
    }

    /**
     * Executes [body] on [id], its caller waiting beyond the commit so that its entry carries a transport, and keeps
     * what the caller is told: the outcome's text, or its failure's.
     */
    private suspend fun execute(id: String, body: Any): Any = runCatching {
        val n = ++sequence
        val wait = WaitContext("$WAIT-$n", Origin("users", "node-1"), listOf(Hop.snapshot("shop")), Long.MAX_VALUE)
        kernel.execute(model, Command("c-$n", "r-$n", user(id), body), wait)
    }.fold({ it }, { it }).also { told += if (it is Throwable) it.stackTraceToString() else it.toString() }

    /** Every text that left the kernel, what an entry shows only the size of written out: its keys and its transport. */
    private suspend fun texts(commits: Int): List<String> {
        val entries = log.tail(0).take(commits).toList()
        val streams = entries.map { "$it ${it.stream.keyChanges?.text} ${it.transport?.decodeToString()}" }
        val lines = logged.list.map { event ->
            event.formattedMessage + event.throwableProxy?.let(ThrowableProxyUtil::asString).orEmpty()
        }
        return stored + told + streams + lines
    }

    @Test
    fun `no store, log line or answer holds a reserved key's text, whatever becomes of the key`() = runTest {
        // Reserved and confirmed, refused to another, then released by a rename.
        execute("u-1", Register(CANARY)).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        execute("u-2", Register(CANARY)).assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        execute(
            "u-1",
            Move(from = CANARY, to = "$CANARY-2")
        ).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        // Reserved by an attempt that crashed, and taken over once its hold expired.
        reservations.crashing = true
        execute("u-2", Register(CANARY)).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        clock.now += (TTL * 2).inWholeMilliseconds
        execute("u-3", Register(CANARY)).assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        // A takeover that keeps losing its race, and a committed key another aggregate holds by then: both are told.
        clock.now += (TTL * 2).inWholeMilliseconds
        reservations.racing = true
        execute("u-3", Register(CANARY)).toString().assert().contains("kept racing")
        reservations.racing = false
        reservations.crashing = false
        reservations.losing = true
        execute("u-4", Register("$CANARY-3")).assert().isInstanceOf(CommandOutcome.Committed::class.java)

        val texts = texts(commits = 4)
        val digest = ReservationScope(model.type, "t", NAMES).digestOf(CANARY)
        texts.assert().anyMatch { "the key is lost" in it }.anyMatch { "\"released\"" in it && digest in it }
        // The transports are among them, where the log held the keys' text before.
        texts.count { WAIT in it }.assert().isEqualTo(4)
        texts.filter { CANARY in it }.assert().isEmpty()
    }

    private companion object {
        const val NAMES = "user.email"
        const val CANARY = "canary.secret@example.com"
        const val WAIT = "wait-for"
        val TTL = 1.seconds
    }
}
