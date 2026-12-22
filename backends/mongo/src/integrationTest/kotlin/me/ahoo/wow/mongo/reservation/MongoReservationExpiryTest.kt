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

package me.ahoo.wow.mongo.reservation

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.KernelOptions
import me.ahoo.wow.kernel.KeyReservations
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.tck.MutableClock
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

/**
 * Decision D50, #8436, on MongoDB as the kernel uses it, its log and its reservations: a committed fact never loses its
 * key because its pending reservation expired before anything confirmed it; a key is another owner's only once the
 * attempt that held it is known not to have committed it, and never will: its request is voided first (#8491).
 */
class MongoReservationExpiryTest {
    data class Register(val name: String)
    data class Registered(val name: String)

    class User {
        var name: String? = null
    }

    /**
     * The log, with a one-shot gate: the next append commits ([next] true) or not, and is answered unknown either way;
     * the read that would settle it fails, so the outcome stays unknown, as after a lost reply. [beforeAppend] runs
     * once in the next append, before it writes, as while the append is in flight. Every entry is stored without its
     * transport, on which no key may depend.
     */
    private class UnknownAppends(private val delegate: EventLog) : EventLog by delegate {
        var next: Boolean? = null
        var beforeAppend: (suspend () -> Unit)? = null
        private var failNextRead = false

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            beforeAppend?.also { beforeAppend = null }?.invoke()
            val commits = next ?: return delegate.append(stream)
            next = null
            if (commits) {
                delegate.append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            }
            failNextRead = true
            return AppendOutcome.Unknown(IOException("The reply was lost."))
        }

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
            if (failNextRead) {
                failNextRead = false
                flow { throw IOException("The store did not answer.") }
            } else {
                delegate.readEntries(ref, fromVersion, toVersion)
            }
    }

    /** The kernel's view of the store: its confirmations never happen while [crashing], as when the node crashed. */
    private class CrashBeforeConfirm(private val delegate: ReservationStore) : ReservationStore by delegate {
        @Volatile
        var crashing = true

        override suspend fun confirm(
            scope: ReservationScope,
            digest: String,
            owner: AggregateRef,
            version: Int,
        ): ConfirmOutcome =
            if (crashing) throw IOException("crashed") else delegate.confirm(scope, digest, owner, version)
    }

    private val clock = MutableClock()
    private val context = MongoLogFixture.newContext("expiry")
    private val model = aggregate<User>(context, "user") {
        initial { User() }
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            when {
                reserve(NAMES, body.name) -> Decision.events(Registered(body.name))
                else -> Decision.reject("taken", body.name)
            }
        }
        evolve<Registered> { name = it.name }
    }
    private val reservations = MongoReservationStore(MongoLogFixture.client, MongoLogFixture.DATABASE, clock = clock)
    private val crashing = CrashBeforeConfirm(reservations)
    private val log = UnknownAppends(MongoLogFixture.log(1, context, listOf("user")))
    private val kernel = Kernel(log, reservations = crashing, options = KernelOptions(reservationTtl = TTL))
    private val scope = ReservationScope.of(model.type, "t", NAMES)
    private var sequence = 0

    private fun user(id: String): AggregateRef = model.type.ref("t", id)

    private suspend fun register(id: String, name: String, request: String = "r-${++sequence}"): CommandOutcome =
        kernel.execute(model, Command("c-$request", request, user(id), Register(name)))

    private suspend fun refused(id: String, name: String) =
        (register(id, name) as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("$context.user.taken")

    private suspend fun confirmedBy(id: String, name: String) =
        reservations.find(
            scope,
            scope.digestOf(name)
        ).assert().isEqualTo(Reservation.of(scope, scope.digestOf(name), user(id), null, version = 1))

    /** The key is still [id]'s, and the `reservation` subscription, catching up, confirms it for [id]'s fact 1. */
    private suspend fun keptBy(id: String, name: String) {
        reservations.find(scope, scope.digestOf(name))?.owner.assert().isEqualTo(user(id))
        reservations.confirm(scope, scope.digestOf(name), user(id), 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
        confirmedBy(id, name)
    }

    @Test
    fun `a key whose fact committed but was never confirmed stays the fact's after its pending reservation expired`():
        Unit = runBlocking {
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        log.readEntries(user("u-1")).toList().single().transport.assert().isNull()
        clock.advance(TTL)
        reservations.find(scope, scope.digestOf("ahoo")).assert().isNull()
        crashing.crashing = false

        refused("u-2", "ahoo")
        keptBy("u-1", "ahoo")
    }

    @Test
    fun `a key whose append was answered unknown but committed stays the fact's, its request retried or not`(): Unit =
        runBlocking {
            log.next = true
            register("u-1", "ahoo", request = "r-first").assert().isInstanceOf(CommandOutcome.Unknown::class.java)
            clock.advance(TTL)
            crashing.crashing = false
            register("u-1", "ahoo", request = "r-first")
                .assert().isInstanceOf(CommandOutcome.AlreadyCommitted::class.java)

            refused("u-2", "ahoo")
            keptBy("u-1", "ahoo")
        }

    @Test
    fun `a key whose append was answered unknown and did not commit is another owner's once it expired`(): Unit =
        runBlocking {
            log.next = false
            register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Unknown::class.java)
            refused("u-2", "ahoo")
            clock.advance(TTL)
            crashing.crashing = false

            register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
            confirmedBy("u-2", "ahoo")
        }

    @Test
    fun `an append of the holder in flight past its key's takeover meets the void, and the key stays the taker's`():
        Unit = runBlocking {
        crashing.crashing = false
        // The holder's append is held past its reservation's time to live; another owner takes the key meanwhile.
        log.beforeAppend = {
            clock.advance(TTL)
            register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }
        listOf("the held append", "a retry of its request").forEach { attempt ->
            val voided = register("u-1", "ahoo", request = "r-held") as CommandOutcome.Rejected
            voided.rejection.code.assert().describedAs(attempt).isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
            confirmedBy("u-2", "ahoo")
        }
        log.findByRequestId(user("u-1"), "r-held").assert().isEqualTo(RequestLookup.Voided)
    }

    @Test
    fun `a committed fact's key reads as held through KeyReservations after its pending reservation expired`(): Unit =
        runBlocking {
            val keys = KeyReservations(reservations, log, TTL)
            register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
            clock.advance(TTL)
            reservations.find(scope, scope.digestOf("ahoo")).assert().isNull()

            keys.find(scope, scope.digestOf("ahoo"))?.owner.assert().isEqualTo(user("u-1"))
            keptBy("u-1", "ahoo")

            log.next = true
            register("u-2", "bob").assert().isInstanceOf(CommandOutcome.Unknown::class.java)
            clock.advance(TTL)
            reservations.find(scope, scope.digestOf("bob")).assert().isNull()
            keys.find(scope, scope.digestOf("bob"))?.owner.assert().isEqualTo(user("u-2"))

            log.next = false
            register("u-3", "ghost", request = "r-ghost").assert().isInstanceOf(CommandOutcome.Unknown::class.java)
            clock.advance(TTL)
            keys.find(scope, scope.digestOf("ghost")).assert().isNull()
            log.findByRequestId(user("u-3"), "r-ghost").assert().isNull()
        }

    private companion object {
        const val NAMES = "user.name"
        val TTL = 30.seconds
    }
}
