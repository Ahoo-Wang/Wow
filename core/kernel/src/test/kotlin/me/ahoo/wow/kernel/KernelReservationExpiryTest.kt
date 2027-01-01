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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.tck.MutableClock
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Decision D50, #8436: a committed fact never loses its key because its pending reservation expired before anything
 * confirmed it; a key is another owner's only once the attempts that held it are known not to have committed it, and
 * never will: their requests are voided first (#8491).
 */
class KernelReservationExpiryTest {
    data class Register(val name: String)
    data class Registered(val name: String)

    /** Reserves [name], then refuses: the attempt gives its hold up. */
    data class Claim(val name: String)

    /** Reserves the new name and releases the old one. */
    data class Rename(val name: String)

    /** Commits an event and reserves nothing: its stream names no key. */
    data class Touch(val note: String)

    class User(val id: String) {
        var name: String? = null
    }

    private val model = aggregate<User>("test", "user") {
        initial { User(it.id) }
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            when {
                reserve(NAMES, body.name) -> Decision.events(Registered(body.name))
                else -> Decision.reject("taken", body.name)
            }
        }
        decide<Touch>(Creation.ALLOWED) { _, body -> Decision.events(Registered(body.note)) }
        decideSuspending<Claim> { _, body ->
            reserve(NAMES, body.name)
            Decision.reject("refused", body.name)
        }
        decideSuspending<Rename> { state, body ->
            if (!reserve(NAMES, body.name)) return@decideSuspending Decision.reject("taken", body.name)
            state.name?.let { release(NAMES, it) }
            Decision.events(Registered(body.name))
        }
        evolve<Registered> { name = it.name }
    }

    /**
     * The log, with one-shot gates: the next append commits ([next]) or not, and is answered unknown either way, and
     * the read that would settle it fails, so the outcome stays unknown, as after a lost reply; [beforeLookup] runs
     * once in the next request lookup of its aggregate (a holder's, not the command's own request check), before it
     * reads; [beforeAppend] and [afterAppend] run once around the next append, as while it is in flight, and
     * [beforeVoid] once in the next void, before it writes.
     */
    private class UnknownAppends(private val delegate: EventLog) : EventLog by delegate {
        var next: Boolean? = null
        var beforeAppend: (suspend () -> Unit)? = null
        var afterAppend: (suspend () -> Unit)? = null
        var beforeVoid: (suspend () -> Unit)? = null
        var beforeLookup: Pair<AggregateRef, suspend () -> Unit>? = null
        private var failNextRead = false

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
            beforeLookup?.takeIf { it.first == ref }?.also { beforeLookup = null }?.second?.invoke()
            return delegate.findByRequestId(ref, requestId)
        }

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            beforeAppend?.also { beforeAppend = null }?.invoke()
            val commits = next ?: return delegate.append(stream, transport)
                .also { afterAppend?.also { afterAppend = null }?.invoke() }
            next = null
            if (commits) {
                delegate.append(stream, transport).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            }
            failNextRead = true
            return AppendOutcome.Unknown(IOException("The reply was lost."))
        }

        override suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestLookup {
            beforeVoid?.also { beforeVoid = null }?.invoke()
            return delegate.voidRequest(ref, requestId, sourceAppendId)
        }

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
            if (failNextRead) {
                failNextRead = false
                flow { throw IOException("The store did not answer.") }
            } else {
                delegate.readEntries(ref, fromVersion, toVersion)
            }
    }

    /** The kernel's view of the store: while [releasing] is false a commit's releases fail, as when its node crashed. */
    private class CrashBeforeRelease(private val delegate: ReservationStore) : ReservationStore by delegate {
        var releasing = true

        override suspend fun replace(scope: ReservationScope, digest: String, before: String?, after: String?): Boolean =
            when {
                releasing || after != null -> delegate.replace(scope, digest, before, after)
                else -> throw IOException("crashed")
            }
    }

    private val clock = MutableClock()
    private val reservations = InMemoryReservationStore()
    private val crashing = CrashBeforeRelease(reservations)
    private val log = UnknownAppends(InMemoryEventLog(partitions = 1))
    private val keys = TestKeys(reservations, log, clock::millis, TTL)
    private val kernel =
        Kernel(log, clock = clock::millis, reservations = crashing, options = KernelOptions(reservationTtl = TTL))
    private var sequence = 0

    private fun user(id: String): AggregateRef = model.type.ref("t", id)

    private suspend fun register(
        id: String,
        name: String,
        request: String = "r-${++sequence}",
        assigned: Boolean = false,
        source: String? = null,
    ): CommandOutcome = kernel.execute(
        model,
        Command("c-$request", request, user(id), Register(name), assigned = assigned, sourceAppendId = source),
    )

    private suspend fun row(name: String = "ahoo"): ReservationRow? = keys.row(SCOPE, name)

    private fun expire() = clock.advance(TTL)

    /** The key is still [id]'s, and the `reservation` subscription, catching up, confirms it for [id]'s fact 1. */
    private suspend fun keptBy(id: String, name: String = "ahoo") {
        keys.settle(user(id)).assert().isEmpty()
        row(name)!!.conf.assert().isEqualTo(ReservationRow.Conf(user(id), 1))
        row(name)!!.holds.assert().isEmpty()
    }

    /** The key is [id]'s, who took it over: its attempt is the only one that holds it, and its commit has it. */
    private suspend fun takenBy(id: String) {
        row()!!.holds.map { it.owner }.assert().containsExactly(user(id))
        keptBy(id)
    }

    private suspend fun refused(id: String, name: String) =
        (register(id, name) as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("test.user.taken")

    @Test
    fun `a key whose fact committed but was never confirmed stays the fact's after its pending reservation expired`() =
        runTest {
            register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
            expire()

            refused("u-2", "ahoo")
            keptBy("u-1")
        }

    @Test
    fun `a key whose append was answered unknown but committed stays the fact's, its request retried or not`() =
        runTest {
            log.next = true
            register("u-1", "ahoo", request = "r-first").assert().isInstanceOf(CommandOutcome.Unknown::class.java)
            expire()
            // The caller retries: the request is found committed, and nothing of the retry gives the key up.
            register(
                "u-1",
                "ahoo",
                request = "r-first"
            ).assert().isInstanceOf(CommandOutcome.AlreadyCommitted::class.java)

            refused("u-2", "ahoo")
            keptBy("u-1")
        }

    @Test
    fun `a key whose append was answered unknown and did not commit is another owner's once it expired`() = runTest {
        log.next = false
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Unknown::class.java)
        (register("u-2", "ahoo") as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("test.user.taken")
        expire()

        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        takenBy("u-2")
    }

    @Test
    fun `a key whose holders' requests committed without it is another owner's once it expired`() = runTest {
        register("u-1", "bob", request = "r-x").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        kernel.execute(model, Command("c-y", "r-y", user("u-1"), Touch("note")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        // Earlier attempts of the same requests reserved the key, and were decided again without it: one committed
        // another key, the other no key at all.
        listOf("r-x", "r-y").forEach { keys.reserve(SCOPE, "ahoo", user("u-1"), it) }
        expire()

        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        takenBy("u-2")
    }

    @Test
    fun `a key whose holder's request was voided is another owner's once it expired`() = runTest {
        keys.reserve(SCOPE, "ahoo", user("u-1"), "r-voided")
        // A void means the request never commits, so never with the key: the hold keeps nothing.
        log.voidRequest(user("u-1"), "r-voided", null)
        expire()

        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        takenBy("u-2")
    }

    @Test
    fun `a key its committed holder gave up while the taker looked it up is the taker's`() = runTest {
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        expire()
        // The holder renames itself, and the subscription settles both its facts, while the taker looks the first up.
        log.beforeLookup = user("u-1") to {
            kernel.execute(model, Command("c-rename", "r-rename", user("u-1"), Rename("bob")))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            keys.settle(user("u-1")).assert().isEmpty()
        }

        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        takenBy("u-2")
    }

    @Test
    fun `a key its committed holder reserves again and gives up in a later attempt stays the holder's`() = runTest {
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        expire()
        // A later command of the holder reserves the key again, then is refused: it gives up its own hold only.
        val claim = kernel.execute(model, Command("c-claim", "r-claim", user("u-1"), Claim("ahoo")))
        (claim as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("test.user.refused")
        refused("u-2", "ahoo")
        expire()
        refused("u-2", "ahoo")
        keptBy("u-1")
    }

    @Test
    fun `any of a reservation's holds that committed with the key keeps it, whichever comes first`() = runTest {
        // An earlier attempt of another request holds the key first, and never commits.
        keys.reserve(SCOPE, "ahoo", user("u-1"), "r-never")
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        row()!!.holds.assert().hasSize(2)
        expire()

        refused("u-2", "ahoo")
        keptBy("u-1")
        // The key went back to its owner, so none of the owner's attempts was voided: they may still commit with it.
        log.findByRequestId(user("u-1"), "r-never").assert().isNull()
    }

    @Test
    fun `an append of the holder in flight past its key's takeover meets the void, and the key stays the taker's`() =
        runTest {
            // The holder's append is held past its reservation's time to live; another owner takes the key meanwhile.
            log.beforeAppend = {
                expire()
                register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
            }
            listOf("the held append", "a retry of its request").forEach { attempt ->
                val voided = register("u-1", "ahoo", request = "r-held") as CommandOutcome.Rejected
                voided.rejection.code.assert().describedAs(attempt).isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
                row()!!.holds.map { it.owner }.assert().describedAs(attempt).containsExactly(user("u-2"))
            }
            keptBy("u-2")
            log.findByRequestId(user("u-1"), "r-held").assert().isEqualTo(RequestLookup.Voided.of(null))
        }

    /** The void is of the command that lost its key: under the taker's source, its retry would meet a conflict. */
    @Test
    fun `a holder's request a takeover voided is voided for its own source, whatever the taker's is`() = runTest {
        log.beforeAppend = {
            expire()
            register("u-2", "ahoo", source = "append-taker").assert()
                .isInstanceOf(CommandOutcome.Committed::class.java)
        }
        listOf("the held append", "a retry of its request").forEach { attempt ->
            val voided = register("u-1", "ahoo", request = "r-held", source = "append-held") as CommandOutcome.Rejected
            voided.rejection.code.assert().describedAs(attempt).isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
        }
        log.findByRequestId(user("u-1"), "r-held").assert().isEqualTo(RequestLookup.Voided.of("append-held"))
        keptBy("u-2")
    }

    @Test
    fun `a holder's append that lands between the takeover's lookup and its void keeps the key`() = runTest {
        // The holder's node crashes after its append: nothing but the void's answer keeps the key for its fact.
        val go = CompletableDeferred<Unit>()
        val landed = CompletableDeferred<Unit>()
        // Bounded in virtual time: a takeover that voids nothing never opens the gate, and the row then fails, not hangs.
        log.beforeAppend = { withTimeoutOrNull(TTL) { go.await() } }
        log.afterAppend = { landed.complete(Unit) }
        val holder = async { register("u-1", "ahoo", request = "r-late") }
        runCurrent()
        expire()
        // The takeover's lookup finds nothing committed; the holder's append lands before the void, which finds it.
        log.beforeVoid = {
            go.complete(Unit)
            landed.await()
        }

        refused("u-2", "ahoo")
        holder.await().assert().isInstanceOf(CommandOutcome.Committed::class.java)
        keptBy("u-1")
    }

    @Test
    fun `every hold's request is voided before the key is taken, and a void that fails takes nothing`() = runTest {
        listOf("r-a", "r-b").forEachIndexed { index, request ->
            keys.reserve(SCOPE, "ahoo", user("u-1"), request, version = index + 1)
        }
        expire()
        val expired = row()!!.text

        log.beforeVoid = { throw IOException("The log did not answer.") }
        runCatching { register("u-2", "ahoo") }.exceptionOrNull().assert().isInstanceOf(IOException::class.java)
        row()!!.text.assert().isEqualTo(expired)

        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        listOf("r-a", "r-b").forEach { request ->
            log.findByRequestId(
                user("u-1"),
                request
            ).assert().describedAs(request).isEqualTo(RequestLookup.Voided.of(null))
        }
    }

    @Test
    fun `a retry of a request under another id takes over its own earlier attempt's key, voiding nothing`() = runTest {
        // The first attempt of a creation, under the id its admission aimed, reserved the key and crashed; the retry
        // is aimed another id. Both meet at the request key, so one commits at most.
        val crashed = keys.reserve(SCOPE, "ahoo", user("u-1"), "r-retried")
        expire()

        register("u-2", "ahoo", request = "r-retried", assigned = true)
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        // The crashed attempt's hold stays beside the retry's until the subscription settles which of them committed.
        row()!!.holds.map { it.id }.assert().hasSize(2).contains(crashed.id)
        keptBy("u-2")
        (log.findByRequestId(user("u-1"), "r-retried") as EventStreamRecord).ref.assert().isEqualTo(user("u-2"))
    }

    @Test
    fun `a hold of the taker's request id in another tenant is voided, its request key another`() = runTest {
        // A system key's scope spans tenants: the holder's request key is in its own tenant.
        val holder = model.type.ref("t-other", "u-1")
        keys.reserve(SCOPE, "ahoo", holder, "r-shared")
        expire()

        register("u-2", "ahoo", request = "r-shared", assigned = true)
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        log.findByRequestId(holder, "r-shared").assert().isEqualTo(RequestLookup.Voided.of(null))
    }

    @Test
    fun `a holder's request id committed by another aggregate of the type does not keep the holder's key`() = runTest {
        register("u-9", "ahoo", request = "r-shared").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        keys.rule.release(SCOPE, SCOPE.digestOf("ahoo"), user("u-9"), 1).assert().isTrue()
        keys.reserve(SCOPE, "ahoo", user("u-1"), "r-shared")
        expire()

        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        takenBy("u-2")
    }

    @Test
    fun `a lookup that fails, or finds a stream it cannot read, fails the command and leaves the key`() = runTest {
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        expire()
        val expired = row()!!.text

        log.beforeLookup = user("u-1") to { throw IOException("The log did not answer.") }
        runCatching { register("u-2", "ahoo") }.exceptionOrNull().assert().isInstanceOf(IOException::class.java)
        row()!!.text.assert().isEqualTo(expired)
        refused("u-2", "ahoo")
    }

    @Test
    fun `a key taken again before its release was applied is the later fact's, whatever is replayed of the older ones`() =
        runTest {
            crashing.releasing = false
            // Facts 1 to 3 of u-1 commit, none of them settled: the holds of 1 and 3 have `ahoo`.
            register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
            listOf("bob", "ahoo").forEach { name ->
                kernel.execute(model, Command("c-${++sequence}", "r-$sequence", user("u-1"), Rename(name)))
                    .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            }
            row()!!.holds.map { it.version }.assert().containsExactly(1, 3)
            expire()
            // u-2 finds that fact 2 released the key fact 1 took, and that fact 3 has it.
            refused("u-2", "ahoo")
            row()!!.conf.assert().isEqualTo(ReservationRow.Conf(user("u-1"), 3))
            // The subscription replays fact 1's confirmation and fact 2's release.
            keys.settle(user("u-1"), 1..2).assert().isEmpty()
            refused("u-3", "ahoo")
            keys.settle(user("u-1"), 3..3).assert().isEmpty()
            row()!!.conf.assert().isEqualTo(ReservationRow.Conf(user("u-1"), 3))
        }

    @Test
    fun `a reserve that keeps losing its row to another writer fails as a busy store`() = runTest {
        keys.reserve(SCOPE, "ahoo", user("u-2"), "r-earlier")
        var writes = 0
        val racing = object : ReservationStore by reservations {
            override suspend fun replace(scope: ReservationScope, digest: String, before: String?, after: String?) =
                false.also { writes++ }
        }
        val kernel = Kernel(log, reservations = racing, options = KernelOptions(reservationTtl = TTL))

        val failure = runCatching {
            kernel.execute(model, Command("c-u2", "r-u2", user("u-2"), Register("ahoo")))
        }.exceptionOrNull()
        failure!!.javaClass.assert().isEqualTo(StorageBusyException::class.java)
        failure.message.assert().contains(NAMES).doesNotContain("ahoo").doesNotContain(SCOPE.digestOf("ahoo"))
        // The insert, then 64 tries to replace the row it read.
        writes.assert().isEqualTo(65)
    }

    @Test
    fun `each attempt's hold is its own, and names its request and its version`() = runTest {
        listOf("r-1", " spaced out ", "中文/x?y#z").forEachIndexed { n, request ->
            repeat(2) {
                log.next = false
                register("u-$n", "key-$n", request).assert().isInstanceOf(CommandOutcome.Unknown::class.java)
            }
            val holds = row("key-$n")!!.holds
            holds.map { it.id }.toSet().assert().hasSize(2)
            holds.forEach {
                it.requestId.assert().isEqualTo(request)
                it.version.assert().isEqualTo(1)
                it.owner.assert().isEqualTo(user("u-$n"))
            }
        }
    }

    /** The hold expires by the kernel's clock, the node's, not by the store's or the system's. */
    @Test
    fun `a hold expires by the kernel's clock`() = runTest {
        log.next = false
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Unknown::class.java)
        row()!!.holds.single().expiresAt.assert().isEqualTo(clock.millis() + TTL.inWholeMilliseconds)
        clock.advance(TTL - 1.milliseconds)
        refused("u-2", "ahoo")
        clock.advance(1.milliseconds)
        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    private companion object {
        const val NAMES = "user.name"
        val TTL = 30.seconds
        val SCOPE = ReservationScope(AggregateType("test", "user"), "t", NAMES)
    }
}
