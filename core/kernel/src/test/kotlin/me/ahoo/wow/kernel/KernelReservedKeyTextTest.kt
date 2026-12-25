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
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import me.ahoo.wow.tck.MutableClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList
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

    /** The store, recording what each call hands it and what it answers. */
    private inner class Recorded(private val delegate: ReservationStore) : ReservationStore {
        /** Refuses each change of a row, as while another writer keeps changing it. */
        var racing = false

        override suspend fun read(scope: ReservationScope, digest: String, majority: Boolean): String? =
            delegate.read(scope, digest, majority).also { stored += "$scope $digest $it" }

        override suspend fun replace(scope: ReservationScope, digest: String, before: String?, after: String?): Boolean {
            stored += "$scope $digest $before $after"
            return !racing && delegate.replace(scope, digest, before, after)
        }
    }

    private val stored = CopyOnWriteArrayList<String>()
    private val told = CopyOnWriteArrayList<String>()
    private val clock = MutableClock()
    private val reservations = Recorded(InMemoryReservationStore())
    private val log: EventLog = InMemoryEventLog(partitions = 1)
    private val kernel =
        Kernel(log, clock = clock::millis, reservations = reservations, options = KernelOptions(reservationTtl = TTL))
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
        // Reserved and committed, refused to another, then released by a rename.
        execute("u-1", Register(CANARY)).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        execute("u-2", Register(CANARY)).assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        execute(
            "u-1",
            Move(from = CANARY, to = "$CANARY-2")
        ).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        // Reserved again, and refused to a taker the log tells whose it is once the hold expired.
        execute("u-2", Register(CANARY)).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        clock.advance(TTL * 2)
        execute("u-3", Register(CANARY)).assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        // A key that keeps changing under the attempt: it is told.
        reservations.racing = true
        execute("u-3", Register("$CANARY-3")).toString().assert().contains("kept changing")

        val texts = texts(commits = 3)
        val digest = ReservationScope(model.type, "t", NAMES).digestOf(CANARY)
        texts.assert().anyMatch { "\"holds\"" in it }.anyMatch { "\"conf\"" in it }
            .anyMatch { "\"released\"" in it && digest in it }
        // The transports are among them, where the log held the keys' text before.
        texts.count { WAIT in it }.assert().isEqualTo(3)
        texts.filter { CANARY in it }.assert().isEmpty()
    }

    private companion object {
        const val NAMES = "user.email"
        const val CANARY = "canary.secret@example.com"
        const val WAIT = "wait-for"
        val TTL = 1.seconds
    }
}
