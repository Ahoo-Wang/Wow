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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.tck.MutableClock
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

/**
 * Decisions D38, D50: a decide function reserves and releases unique keys; the kernel gives up what did not commit and
 * what a commit released, and leaves the keys a commit reserved to the `reservation` subscription ([TestKeys.settle]).
 */
class KernelReservationTest {
    data class Register(val name: String, val refuse: Boolean = false, val system: Boolean = false)
    data class Registered(val name: String)
    data class Rename(val name: String, val refuse: Boolean = false)
    data class Renamed(val name: String)
    data class ReleaseOnly(val name: String)

    /** Reserves both names in one decision. */
    data class RegisterBoth(val first: String, val second: String)

    /** Reserves [name], then refuses, recording the refusal: a rejection that commits events. */
    data class Claim(val name: String)

    /** Releases the user's name, then refuses, recording the refusal. */
    data class Drop(val reason: String)
    data class Refused(val reason: String)

    class User(val id: String) {
        var name: String? = null
    }

    /** Gates a decision of the command with that id after it reserved: the test opens it. */
    private val gates = HashMap<String, Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>>()

    private val model = aggregate<User>("test", "user") {
        initial { User(it.id) }
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            val tenancy = if (body.system) ReservationTenancy.SYSTEM else ReservationTenancy.TENANT
            when {
                !reserve(NAMES, body.name, tenancy) -> Decision.reject("name.taken", body.name)
                body.refuse -> Decision.reject("refused", body.name)
                else -> Decision.events(Registered(body.name))
            }
        }
        decideSuspending<Rename> { state, body ->
            if (!reserve(NAMES, body.name)) {
                return@decideSuspending Decision.reject("name.taken", body.name)
            }
            gates[command.id]?.let { (reserved, open) ->
                reserved.complete(Unit)
                open.await()
            }
            when {
                state.name == body.name -> Decision.NoOp
                body.refuse -> Decision.reject("refused", body.name)
                else -> {
                    state.name?.let { release(NAMES, it) }
                    Decision.events(Renamed(body.name))
                }
            }
        }
        decideSuspending<RegisterBoth>(Creation.ALLOWED) { _, body ->
            if (reserve(NAMES, body.first) && reserve(NAMES, body.second)) {
                Decision.events(Registered(body.first))
            } else {
                Decision.reject("name.taken", body.first)
            }
        }
        decideSuspending<ReleaseOnly>(Creation.ALLOWED) { _, body ->
            release(NAMES, body.name)
            release(NAMES, body.name)
            Decision.NoOp
        }
        decideSuspending<Claim> { _, body ->
            if (!reserve(NAMES, body.name)) {
                return@decideSuspending Decision.reject("name.taken", body.name)
            }
            Decision.reject("refused", body.name, events = listOf(Refused(body.name)))
        }
        decide<Drop> { state, body ->
            state.name?.let { release(NAMES, it) }
            Decision.reject("refused", body.reason, events = listOf(Refused(body.reason)))
        }
        evolve<Registered> { name = it.name }
        evolve<Renamed> { name = it.name }
        evolve<Refused> { }
    }
    private val reservations = InMemoryReservationStore()
    private val log = InMemoryEventLog(partitions = 1)
    private val kernel = Kernel(log, reservations = reservations)
    private val keys = TestKeys(reservations, log)
    private var sequence = 0

    private suspend fun execute(user: String, body: Any, tenant: String = "t", on: Kernel = kernel): CommandOutcome {
        sequence++
        return on.execute(model, Command("c-$sequence", "r-$sequence", model.type.ref(tenant, user), body))
    }

    private suspend fun register(user: String, name: String, refuse: Boolean = false, tenant: String = "t") =
        execute(user, Register(name, refuse), tenant)

    private suspend fun row(name: String, tenant: String = "t"): ReservationRow? = keys.row(scopeOf(tenant), name)

    private suspend fun holder(name: String, tenant: String = "t"): AggregateRef? = keys.holder(scopeOf(tenant), name)

    private fun user(id: String, tenant: String = "t"): AggregateRef = model.type.ref(tenant, id)

    /** Settles every stream of [id], as the subscription does: none lost a key. */
    private suspend fun settle(id: String) = keys.settle(user(id)).assert().isEmpty()

    private fun confirmed(id: String, version: Int) = ReservationRow.Conf(user(id), version)

    private fun scopeOf(tenant: String) = ReservationScope(model.type, tenant, NAMES)

    /** The key [name] is reserved as by a user of [tenant], none for a key across tenants. */
    private fun key(name: String, tenant: String = "t") = scopeOf(tenant).let {
        ReservationKey(NAMES, it.digestOf(name), it.isSystem)
    }

    @Test
    fun `a committed command names the hold of its key, which the subscription alone confirms`() = runTest {
        val committed = register("u-1", "ahoo") as CommandOutcome.Committed
        row("ahoo")!!.let {
            it.conf.assert().isNull()
            it.holds.single().id.assert().isEqualTo(committed.stream.keyChanges!!.hold)
            it.holds.single().version.assert().isEqualTo(1)
        }
        settle("u-1")
        row("ahoo")!!.conf.assert().isEqualTo(confirmed("u-1", 1))
        row("ahoo")!!.holds.assert().isEmpty()
    }

    @Test
    fun `a key another aggregate holds is refused`() = runTest {
        register("u-1", "ahoo")
        (register("u-2", "ahoo") as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("name.taken")
    }

    @Test
    fun `a rejected command gives its reservation up`() = runTest {
        register("u-1", "ahoo", refuse = true)
        row("ahoo").assert().isNull()
        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    @Test
    fun `a key already held confirmed stays held when a later command is rejected`() = runTest {
        register("u-1", "ahoo")
        settle("u-1")
        val held = row("ahoo")!!
        register("u-1", "ahoo", refuse = true)
        row("ahoo")!!.text.assert().isEqualTo(held.text)
        held.conf.assert().isEqualTo(confirmed("u-1", 1))
    }

    @Test
    fun `every key an attempt reserved is a fact of its stream, one its aggregate already held confirmed too`(): Unit =
        runTest {
            register("u-1", "ahoo")
            register("u-1", "ahoo")
            val entries = log.tail(0).take(2).toList()
            entries.forEach { it.stream.keyChanges!!.reserved.assert().containsExactly(key("ahoo")) }
            // Each by a hold of its own.
            entries.map { it.stream.keyChanges!!.hold }.toSet().assert().hasSize(2).doesNotContainNull()
            entries.map { it.transport }.assert().containsExactly(null, null)
            settle("u-1")
            row("ahoo")!!.conf.assert().isEqualTo(confirmed("u-1", 2))
        }

    @Test
    fun `every key a decision reserves, held already or not, is a fact of its stream and confirmed at it`(): Unit =
        runTest {
            register("u-1", "ahoo")
            execute("u-1", RegisterBoth("ahoo", "bob")).assert().isInstanceOf(CommandOutcome.Committed::class.java)
            val changes = log.tail(0).take(2).toList()[1].stream.keyChanges!!
            changes.reserved.assert().containsExactly(key("ahoo"), key("bob"))
            // One hold has both keys.
            listOf("ahoo", "bob").forEach { row(it)!!.holds.last().id.assert().isEqualTo(changes.hold) }
            settle("u-1")
            listOf("ahoo", "bob").forEach { row(it)!!.conf.assert().isEqualTo(confirmed("u-1", 2)) }
        }

    /** The store, but the first release of [key] fails after the append, as a store briefly down. */
    private class FailingFirstRelease(private val delegate: ReservationStore, private val key: String) :
        ReservationStore by delegate {
        var failed = false

        override suspend fun replace(scope: ReservationScope, digest: String, before: String?, after: String?): Boolean {
            if (digest == scope.digestOf(key) && after == null && !failed) {
                failed = true
                throw IOException("The reservation store is down for one release.")
            }
            return delegate.replace(scope, digest, before, after)
        }
    }

    @Test
    fun `a key reserved again while the release of it is not applied yet is the new commit's`() = runTest {
        val releasing = FailingFirstRelease(reservations, "ahoo")
        val kernel = Kernel(log, reservations = releasing)
        listOf(Register("ahoo"), Rename("bob"), Rename("ahoo")).forEach { body ->
            execute("u-1", body, on = kernel).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }
        releasing.failed.assert().isTrue()
        row("ahoo")!!.holds.map { it.version }.assert().containsExactly(1, 3)
        // The subscription settles the older entries: the second one's release keeps the key the third has.
        keys.settle(user("u-1"), 1..2).assert().isEmpty()
        row("ahoo")!!.holds.map { it.version }.assert().containsExactly(3)
        (register("u-2", "ahoo") as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("name.taken")
        settle("u-1")
        row("ahoo")!!.conf.assert().isEqualTo(confirmed("u-1", 3))
    }

    @Test
    fun `a rejection that commits events carries none of its keys and gives its reservation up`(): Unit = runTest {
        register("u-1", "ahoo")
        val refused = execute("u-1", Claim("bob")) as CommandOutcome.Committed
        refused.rejection!!.code.assert().isEqualTo("test.user.refused")
        // Its entry carries no key, so the reservation subscription has nothing to confirm.
        log.tail(0).take(2).toList()[1].stream.keyChanges.assert().isNull()
        row("bob").assert().isNull()
        register("u-2", "bob").assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    @Test
    fun `a rejection that commits events carries none of the keys its decision released`(): Unit = runTest {
        register("u-1", "ahoo")
        (execute("u-1", Drop("not now")) as CommandOutcome.Committed).rejection.assert().isNotNull()
        log.tail(0).take(2).toList()[1].stream.keyChanges.assert().isNull()
        holder("ahoo").assert().isEqualTo(user("u-1"))
        // So in a batch, whose commands commit with one append.
        val batch = kernel.executeBatch(
            model,
            listOf(QueuedCommand(Command("c-batch", "r-batch", model.type.ref("t", "u-1"), Drop("still not")))),
        )
        ((batch.single() as BatchOutcome.Done).outcome as CommandOutcome.Committed).rejection.assert().isNotNull()
        log.tail(0).take(3).toList()[2].stream.keyChanges.assert().isNull()
        settle("u-1")
        row("ahoo")!!.conf.assert().isEqualTo(confirmed("u-1", 1))
    }

    @Test
    fun `two tenants each hold the same key`() = runTest {
        // Finding A1-3: a key is unique within its tenant, so another tenant's registration neither fails nor probes.
        register("u-1", "ahoo", tenant = "tenant-a").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        register("u-1", "ahoo", tenant = "tenant-b").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        listOf("tenant-a", "tenant-b").forEach { holder("ahoo", it).assert().isEqualTo(user("u-1", it)) }
    }

    @Test
    fun `a system key is unique across tenants`() = runTest {
        execute("u-1", Register("root", system = true), "tenant-a").assert()
            .isInstanceOf(CommandOutcome.Committed::class.java)
        (execute("u-2", Register("root", system = true), "tenant-b") as CommandOutcome.Rejected)
            .rejection.code.assert().isEqualTo("name.taken")
        register("u-2", "root", tenant = "tenant-b").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        holder("root", ReservationScope.SYSTEM_TENANT).assert().isEqualTo(user("u-1", "tenant-a"))
        log.tail(0).take(1).toList().single().stream.keyChanges!!.reserved
            .assert().containsExactly(key("root", ReservationScope.SYSTEM_TENANT))
    }

    @Test
    fun `a conflicting attempt never frees the key another attempt of its aggregate committed`() = runTest {
        // Finding A1-2: two writers of one aggregate (a handover, a forward that fell back to local) share its log and
        // its reservations. B reserves the key and waits; A renames to the same key and commits; B then
        // conflicts and compensates, which must give up B's hold only.
        register("u-1", "first")
        val other = Kernel(log, reservations = reservations)
        val reserved = CompletableDeferred<Unit>()
        val open = CompletableDeferred<Unit>()
        gates["c-${sequence + 1}"] = reserved to open
        val slow = async { execute("u-1", Rename("ahoo"), on = other) }
        reserved.await()
        val waiting = row("ahoo")!!.holds.single()
        execute("u-1", Rename("ahoo")).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        row("ahoo")!!.holds.assert().hasSize(2).contains(waiting)
        open.complete(Unit)
        // Decided again on the committed rename: nothing left to do.
        slow.await().assert().isInstanceOf(CommandOutcome.Unchanged::class.java)
        // The second decision found the rename's hold standing, and made it the commit's before the subscription did.
        row("ahoo")!!.holds.assert().isEmpty()
        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        settle("u-1")
        row("ahoo")!!.conf.assert().isEqualTo(confirmed("u-1", 2))
    }

    @Test
    fun `a rename reserves the new key and releases the old one once committed`() = runTest {
        register("u-1", "old")
        execute("u-1", Rename("new")).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        // The release is applied with the commit, before the subscription comes to it.
        row("old").assert().isNull()
        log.tail(0).take(2).toList()[1].stream.keyChanges!!.let {
            it.reserved.assert().containsExactly(key("new"))
            it.released.assert().containsExactly(key("old"))
        }
        register("u-2", "old").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        // Which finds nothing left to do, and nothing lost, though the key is another's by now.
        settle("u-1")
        settle("u-2")
        row("old")!!.conf.assert().isEqualTo(confirmed("u-2", 1))
        row("new")!!.conf.assert().isEqualTo(confirmed("u-1", 2))
    }

    @Test
    fun `a release is not applied when the events are not appended`() = runTest {
        register("u-1", "old")
        execute("u-1", Rename("new", refuse = true)).assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        holder("old").assert().isEqualTo(user("u-1"))
        row("new").assert().isNull()
        // A decision that appends no event releases nothing either.
        execute("u-1", ReleaseOnly("old")).assert().isInstanceOf(CommandOutcome.Unchanged::class.java)
        holder("old").assert().isEqualTo(user("u-1"))
    }

    @Test
    fun `reserving or releasing without a reservation store fails`() = runTest {
        val bare = Kernel(log)
        runCatching { execute("u-1", Register("ahoo"), on = bare) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalStateException::class.java)
        runCatching { execute("u-1", ReleaseOnly("ahoo"), on = bare) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `an unknown append the version slot shows committed keeps its key and compensates nothing`() = runTest {
        // Finding A1-1: the backend commits, then reports the outcome unknown (a timeout after the write).
        val unknownAfterCommit = object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                log.append(stream, transport)
                return AppendOutcome.Unknown(IllegalStateException("timed out"))
            }
        }
        val trail = mutableListOf<String>()
        val hooked = aggregate<User>("test", "user") {
            initial { User(it.id) }
            decideSuspending<Register>(Creation.ALLOWED) { _, body ->
                reserve(NAMES, body.name)
                onAppendFailure { trail += "compensated" }
                afterAppend { trail += "after" }
                Decision.events(Registered(body.name))
            }
            evolve<Registered> { name = it.name }
        }
        val cached = HashMap<AggregateRef, CachedState>()
        val states = object : StateCache {
            override fun take(ref: AggregateRef): CachedState? = cached.remove(ref)

            override fun put(ref: AggregateRef, state: CachedState) {
                cached[ref] = state
            }
        }
        val kernel = Kernel(unknownAfterCommit, reservations = reservations, states = states)
        val outcome = kernel.execute(hooked, Command("c-1", "r-1", model.type.ref("t", "u-1"), Register("ahoo")))

        outcome.assert().isInstanceOf(CommandOutcome.Committed::class.java)
        settle("u-1")
        row("ahoo")!!.conf.assert().isEqualTo(confirmed("u-1", 1))
        trail.assert().containsExactly("after")
        states.take(model.type.ref("t", "u-1"))!!.version.assert().isEqualTo(1)
    }

    @Test
    fun `an unknown append with an empty slot keeps its key pending, uncompensated, for a retry of its request`() =
        runTest {
            // #8079: a refusal a retry may have hidden an applied attempt behind (a grant missing, code 13) is unknown.
            sequence = 1 // The other users' commands take requests of their own, never `r-1`.
            val refusing = object : EventLog by log {
                override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                    AppendOutcome.Unknown(IllegalStateException("not authorized to insert"))
            }
            val user = model.type.ref("t", "u-1")
            Kernel(refusing, reservations = reservations).execute(model, Command("c-1", "r-1", user, Register("ahoo")))
                .assert().isInstanceOf(CommandOutcome.Unknown::class.java)
            // Not compensated: the hold stays pending until its time to live ends, and holds the key against others.
            row("ahoo")!!.let {
                it.conf.assert().isNull()
                it.holds.single().owner.assert().isEqualTo(user)
            }
            (register("u-2", "ahoo") as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("name.taken")
            // The same request again, once the log takes it, reserves the key again as its owner and commits.
            kernel.execute(model, Command("c-1", "r-1", user, Register("ahoo")))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            settle("u-1")
            row("ahoo")!!.conf.assert().isEqualTo(confirmed("u-1", 1))
        }

    @Test
    fun `an unknown append whose stream the log takes later answers its duplicate on a retry, the key kept`() =
        runTest {
            // #8152: a stream on MongoDB's primary, not yet in a majority, meets its own retry's duplicate key: the
            // append is unknown, and the slot, read from the majority, is empty until the majority has it.
            var hidden = true
            sequence = 1 // The other users' commands take requests of their own, never `r-1`.
            val primaryOnly = object : EventLog by log {
                override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                    if (!hidden) return log.append(stream, transport)
                    if (log.findByRequestId(stream.ref, stream.requestId) == null) log.append(stream, transport)
                    return AppendOutcome.Unknown(IllegalStateException("its own stream holds the version key"))
                }

                override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
                    if (hidden) emptyFlow() else log.readEntries(ref, fromVersion, toVersion)
                override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                    if (hidden) emptyFlow() else log.read(ref, fromVersion, toVersion)

                override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
                    if (hidden) null else log.findByRequestId(ref, requestId)
            }
            val command = Command("c-1", "r-1", model.type.ref("t", "u-1"), Register("ahoo"))
            val onPrimary = Kernel(primaryOnly, reservations = reservations)
            // Unknown, nothing compensated (the key still refuses others), and so again for a retry while hidden.
            repeat(2) { n ->
                onPrimary.execute(model, command).assert().isInstanceOf(CommandOutcome.Unknown::class.java)
                row("ahoo")!!.holds.assert().hasSize(n + 1)
                (register("v$n", "ahoo") as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("name.taken")
            }
            hidden = false // The majority has it: the same request answers its committed stream, the key its owner's.
            val retried = kernel.execute(model, command) as CommandOutcome.AlreadyCommitted
            retried.stream.requestId.assert().isEqualTo("r-1")
            holder("ahoo").assert().isEqualTo(command.ref)
            (register("u-4", "ahoo") as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("name.taken")
        }

    /** A store that fails with [thrown], as a backend's does. */
    private fun failingWith(thrown: Exception) = object : ReservationStore by InMemoryReservationStore() {
        override suspend fun replace(
            scope: ReservationScope,
            digest: String,
            before: String?,
            after: String?,
        ): Nothing =
            throw thrown
    }

    @Test
    fun `a store that fails while deciding fails the command, never as the caller's refusal (#6736)`() = runTest {
        // As the stores fail: MongoDB's closed client (`state should be: open`), PostgreSQL's own requires and its
        // schema step on first use, which a refusal would be taken for.
        listOf(
            IllegalStateException("state should be: open"),
            IllegalArgumentException("A reservation's time to live is positive."),
        ).forEach { thrown ->
            val failure = runCatching {
                execute("u-1", Register("ahoo"), on = Kernel(log, reservations = failingWith(thrown)))
            }.exceptionOrNull()
            failure.assert().describedAs("$thrown").isInstanceOf(PortFailureException::class.java)
            failure!!.cause.assert().isSameAs(thrown)
            failure.message.assert().contains("reservation store", thrown.message)
        }
        // A store that is down or busy keeps its own answer: retryable, and backpressure.
        listOf(StorageUnavailableException("down"), StorageBusyException("busy")).forEach { thrown ->
            val failure = runCatching {
                execute("u-1", Register("ahoo"), on = Kernel(log, reservations = failingWith(thrown)))
            }.exceptionOrNull()
            // Of the very class, not wrapped: the coroutines' stack recovery may hand over a copy of it.
            failure!!.javaClass.assert().isEqualTo(thrown.javaClass)
            failure.message.assert().isEqualTo(thrown.message)
        }
        log.read(model.type.ref("t", "u-1")).toList().assert().isEmpty()
    }

    @Test
    fun `a caller cancelled while the store reserves stays cancelled, never a failure of the store`() = runTest {
        val reserving = CompletableDeferred<Unit>()
        val hanging = object : ReservationStore by InMemoryReservationStore() {
            override suspend fun replace(
                scope: ReservationScope,
                digest: String,
                before: String?,
                after: String?,
            ): Nothing {
                reserving.complete(Unit)
                awaitCancellation()
            }
        }
        var failure: Throwable? = null
        val caller = launch {
            failure = runCatching {
                execute("u-1", Register("ahoo"), on = Kernel(log, reservations = hanging))
            }.exceptionOrNull()
        }
        reserving.await()
        caller.cancelAndJoin()
        failure.assert().isInstanceOf(CancellationException::class.java)
        failure.assert().isNotInstanceOf(PortFailureException::class.java)
        failure.assert().isNotInstanceOf(DecideTimeoutException::class.java)
    }

    @Test
    fun `an expired hold whose attempt committed keys that cannot be read is given to no one`() = runTest {
        val clock = MutableClock()
        val ttl = 30.seconds
        val scope = ReservationScope(model.type, "t", NAMES)
        var unreadable: String? = null
        var voids = 0
        val delegate = InMemoryEventLog(partitions = 1)
        val wrapped = object : EventLog by delegate {
            override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
                val found = delegate.findByRequestId(ref, requestId)
                val text = unreadable
                return if (text != null && found is EventStreamRecord) {
                    found.copyWith(keyChanges = KeyChanges.ofText(text))
                } else {
                    found
                }
            }

            override suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestLookup {
                voids++
                return delegate.voidRequest(ref, requestId, sourceAppendId)
            }
        }
        val store = InMemoryReservationStore()
        val expiringKernel = Kernel(
            wrapped,
            clock = clock::millis,
            reservations = store,
            options = KernelOptions(reservationTtl = ttl),
        )
        expiringKernel.execute(model, Command("c-1", "r-1", user("u-1"), Register("ahoo")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        clock.advance(ttl)
        val rule = KeyReservations(store, wrapped, clock::millis, ttl)
        val ahoo = ReservationKey(NAMES, scope.digestOf("ahoo"))
        // Neither taken over nor voided when the committed stream's keys text cannot be read.
        listOf(
            "{not-json",
            """{"reserved":[{"namespace":"$NAMES","digest":"${ahoo.digest}"}]}""",
        ).forEach { text ->
            unreadable = text
            runCatching {
                rule.reserve(scope, ahoo, ReservationHold("h-taker", user("u-2"), "r-taker", 1, sourceAppendId = null))
            }.exceptionOrNull().assert().describedAs(text).isNotNull().isNotInstanceOf(AssertionError::class.java)
        }
        voids.assert().isEqualTo(0)
        unreadable = null
        rule.reserve(
            scope,
            ahoo,
            ReservationHold("h-taker", user("u-2"), "r-taker", 1, sourceAppendId = null)
        ).assert().isFalse()
    }

    private companion object {
        const val NAMES = "user.name"
    }
}
