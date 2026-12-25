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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.tck.MutableClock
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

/**
 * Issue #8490: a committed fact's key stays readable through [KeyReservations.find] while its expired hold waits for the
 * `reservation` subscription. A find only reads: it changes no row and voids no request, and a key a commit or one
 * aggregate's live holds have costs no lookup in the log.
 */
class KeyReservationsFindTest {
    data class Register(val name: String, val system: Boolean = false)
    data class Rename(val name: String)
    data class Touch(val note: String)
    data class Registered(val name: String)

    class User {
        var name: String? = null
    }

    private val model = aggregate<User>("test", "user") {
        initial { User() }
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            val tenancy = if (body.system) ReservationTenancy.SYSTEM else ReservationTenancy.TENANT
            when {
                reserve(NAMES, body.name, tenancy) -> Decision.events(Registered(body.name))
                else -> Decision.reject("taken", body.name)
            }
        }
        decide<Touch>(Creation.ALLOWED) { _, body -> Decision.events(Registered(body.note)) }
        decideSuspending<Rename> { state, body ->
            if (!reserve(NAMES, body.name)) return@decideSuspending Decision.reject("taken", body.name)
            state.name?.let { release(NAMES, it) }
            Decision.events(Registered(body.name))
        }
        evolve<Registered> { name = it.name }
    }

    private class InstrumentedLog(private val delegate: EventLog) : EventLog by delegate {
        var nextUnknownCommits: Boolean? = null
        var beforeLookup: (suspend () -> Unit)? = null
        var lookups = 0
        var entryReads = 0
        var voids = 0

        /** The changed keys each stream a lookup finds is answered with instead of its own, when there are some. */
        var unreadable: String? = null
        private var failNextRead = false

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
            lookups++
            beforeLookup?.also { beforeLookup = null }?.invoke()
            val found = delegate.findByRequestId(ref, requestId)
            val text = unreadable
            return if (text != null && found is EventStreamRecord) {
                found.copyWith(keyChanges = KeyChanges.ofText(text))
            } else {
                found
            }
        }

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            val commits = nextUnknownCommits ?: return delegate.append(stream, transport)
            nextUnknownCommits = null
            if (commits) {
                delegate.append(stream, transport).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            }
            failNextRead = true
            return AppendOutcome.Unknown(IOException("The reply was lost."))
        }

        override suspend fun voidRequest(ref: AggregateRef, requestId: String): RequestLookup {
            voids++
            return delegate.voidRequest(ref, requestId)
        }

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
            if (failNextRead) {
                failNextRead = false
                flow { throw IOException("The store did not answer.") }
            } else {
                entryReads++
                delegate.readEntries(ref, fromVersion, toVersion)
            }
    }

    /** The store, counting its writes. */
    private class CountedWrites(private val delegate: ReservationStore) : ReservationStore by delegate {
        var writes = 0

        override suspend fun replace(scope: ReservationScope, digest: String, before: String?, after: String?): Boolean =
            delegate.replace(scope, digest, before, after).also { writes++ }
    }

    private val clock = MutableClock()
    private val store = CountedWrites(InMemoryReservationStore())
    private val log = InstrumentedLog(InMemoryEventLog(partitions = 1))
    private val kernel =
        Kernel(log, clock = clock::millis, reservations = store, options = KernelOptions(reservationTtl = TTL))
    private val keys = TestKeys(store, log, clock::millis, TTL)
    private var sequence = 0

    private fun user(id: String, tenant: String = "t"): AggregateRef = model.type.ref(tenant, id)

    private suspend fun register(
        id: String,
        name: String,
        system: Boolean = false,
        request: String = "r-${++sequence}",
    ): CommandOutcome = kernel.execute(model, Command("c-$request", request, user(id), Register(name, system)))

    private suspend fun committed(id: String, name: String, system: Boolean = false, request: String = "r-${++sequence}") {
        register(id, name, system, request).assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    private fun expire() = clock.advance(TTL)

    /** The holder of [name] as find answers it, which changes nothing and voids nobody. */
    private suspend fun find(name: String, scope: ReservationScope = SCOPE): AggregateRef? {
        val before = store.writes to log.voids
        return keys.holder(scope, name).also { (store.writes to log.voids).assert().isEqualTo(before) }
    }

    @Test
    fun `a free key, a commit's and one live holds of one aggregate have cost no log lookup`() = runTest {
        find("nobody").assert().isNull()
        keys.reserve(SCOPE, "alice", user("u-1"), "r-a")
        keys.reserve(SCOPE, "alice", user("u-1"), "r-b", version = 2)
        find("alice").assert().isEqualTo(user("u-1"))
        committed("u-2", "bob")
        keys.settle(user("u-2")).assert().isEmpty()
        expire()
        log.lookups = 0
        find("bob").assert().isEqualTo(user("u-2"))
        log.lookups.assert().isEqualTo(0)
    }

    @Test
    fun `an expired hold whose fact committed has the key, and until it is confirmed each find looks it up`() = runTest {
        committed("u-1", "ahoo")
        expire()
        val row = keys.row(SCOPE, "ahoo")!!.text
        log.lookups = 0
        repeat(2) { find("ahoo").assert().isEqualTo(user("u-1")) }
        log.lookups.assert().isEqualTo(2)
        keys.row(SCOPE, "ahoo")!!.text.assert().isEqualTo(row)
        keys.settle(user("u-1")).assert().isEmpty()
        find("ahoo").assert().isEqualTo(user("u-1"))
        log.lookups.assert().isEqualTo(2)
    }

    @Test
    fun `an expired hold whose append returned unknown and committed has the key`() = runTest {
        log.nextUnknownCommits = true
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Unknown::class.java)
        expire()
        find("ahoo").assert().isEqualTo(user("u-1"))
    }

    @Test
    fun `an expired hold that did not commit with the key has it not, and may still commit`() = runTest {
        // Append answered unknown and did not commit.
        log.nextUnknownCommits = false
        register("u-1", "ghost", request = "r-ghost").assert().isInstanceOf(CommandOutcome.Unknown::class.java)
        // Request committed another key or no key at all.
        committed("u-1", "bob", request = "r-other")
        kernel.execute(model, Command("c-t", "r-touch", user("u-1"), Touch("note")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        listOf("r-other", "r-touch").forEach { keys.reserve(SCOPE, "wrong-key", user("u-1"), it) }
        // Request voided.
        keys.reserve(SCOPE, "voided", user("u-1"), "r-voided")
        log.voidRequest(user("u-1"), "r-voided")
        // Request committed by a different aggregate.
        committed("u-9", "shared", request = "r-shared")
        keys.rule.release(SCOPE, SCOPE.digestOf("shared"), user("u-9"), 1).assert().isTrue()
        keys.reserve(SCOPE, "shared", user("u-1"), "r-shared")
        expire()

        listOf("ghost", "wrong-key", "voided", "shared").forEach { find(it).assert().describedAs(it).isNull() }
        log.findByRequestId(user("u-1"), "r-ghost").assert().isNull()
    }

    /** A creation's attempts under two drawn ids hold the key together: which of them has it is the log's to say. */
    @Test
    fun `of two aggregates' holds the one that committed has the key, live or not, and none until then`() = runTest {
        listOf("u-1", "u-2").forEach { keys.reserve(SCOPE, "ahoo", user(it), "r-1", drawn = true) }
        find("ahoo").assert().isNull()
        kernel.execute(model, Command("c-1", "r-1", user("u-2"), Register("ahoo"), assigned = true))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        find("ahoo").assert().isEqualTo(user("u-2"))
        expire()
        find("ahoo").assert().isEqualTo(user("u-2"))
    }

    @Test
    fun `a key its aggregate released since and took again is the later fact's`() = runTest {
        committed("u-1", "ahoo")
        val taken = keys.row(SCOPE, "ahoo")!!.text
        kernel.execute(model, Command("c-r", "r-r", user("u-1"), Rename("bob")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        // As a crash after the rename's commit leaves it: the first fact's hold is still there.
        store.replace(SCOPE, SCOPE.digestOf("ahoo"), null, taken).assert().isTrue()
        expire()
        find("ahoo").assert().isNull()
        kernel.execute(model, Command("c-s", "r-s", user("u-1"), Rename("ahoo")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        keys.row(SCOPE, "ahoo")!!.holds.map { it.version }.assert().containsExactly(1, 3)
        expire()
        find("ahoo").assert().isEqualTo(user("u-1"))
    }

    @Test
    fun `a system key whose expired hold's fact committed has it across tenants`() = runTest {
        committed("u-1", "root", system = true)
        expire()
        find("root", SYSTEM_SCOPE).assert().isEqualTo(user("u-1"))
        find("root").assert().describedAs("the tenant's own").isNull()
    }

    @Test
    fun `a find whose log lookup fails, fails, and the stream it finds tells its keys with no second read`() = runTest {
        committed("u-1", "ahoo")
        expire()
        log.beforeLookup = { throw IOException("The log did not answer.") }
        runCatching { find("ahoo") }.exceptionOrNull().assert().isInstanceOf(IOException::class.java)

        val lookups = log.lookups
        val entryReads = log.entryReads
        find("ahoo").assert().isEqualTo(user("u-1"))
        (log.lookups - lookups).assert().isEqualTo(1)
        (log.entryReads - entryReads).assert().isEqualTo(0)
    }

    @Test
    fun `an expired hold whose attempt committed keys that cannot be read is given to no one`() = runTest {
        committed("u-1", "ahoo")
        expire()
        // Neither answered as free nor taken over, and the holder's request is not voided: it may hold the key. So with
        // a text that is no JSON, and with keys reserved by no hold, as a release candidate wrote them.
        listOf(
            "{not-json",
            """{"reserved":[{"namespace":"$NAMES","digest":"${SCOPE.digestOf("ahoo")}"}]}""",
        ).forEach { text ->
            log.unreadable = text
            runCatching { find("ahoo") }.exceptionOrNull().assert().describedAs(text).isNotNull()
            runCatching { keys.reserve(SCOPE, "ahoo", user("u-2"), "r-taker") }.exceptionOrNull()
                .assert().describedAs(text).isNotNull().isNotInstanceOf(AssertionError::class.java)
        }
        log.voids.assert().isEqualTo(0)

        log.unreadable = null
        find("ahoo").assert().isEqualTo(user("u-1"))
    }

    private companion object {
        const val NAMES = "user.name"
        val TTL = 30.seconds
        val TYPE = AggregateType("test", "user")
        val SCOPE = ReservationScope(TYPE, "t", NAMES)
        val SYSTEM_SCOPE = ReservationScope(TYPE, ReservationScope.SYSTEM_TENANT, NAMES)
    }
}
