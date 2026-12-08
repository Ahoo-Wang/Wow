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
import ch.qos.logback.core.read.ListAppender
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
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Decisions D38, D50: a decide function reserves and releases unique keys, and the kernel settles them with the append. */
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
    private var sequence = 0

    private suspend fun execute(user: String, body: Any, tenant: String = "t", on: Kernel = kernel): CommandOutcome {
        sequence++
        return on.execute(model, Command("c-$sequence", "r-$sequence", model.type.ref(tenant, user), body))
    }

    private suspend fun register(user: String, name: String, refuse: Boolean = false, tenant: String = "t") =
        execute(user, Register(name, refuse), tenant)

    private suspend fun find(name: String, tenant: String = "t"): Reservation? =
        reservations.find(ReservationScope(model.type, tenant, NAMES), name)

    @Test
    fun `a committed command confirms its reservation`() = runTest {
        register("u-1", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        find("ahoo").assert().isEqualTo(
            Reservation(
                ReservationScope(model.type, "t", NAMES),
                "ahoo",
                model.type.ref("t", "u-1"),
                null,
                version = 1
            ),
        )
    }

    @Test
    fun `a key taken before the commit confirmed it is reported lost`() = runTest {
        val thief = model.type.ref("t", "someone-else")
        val taking = object : ReservationStore by reservations {
            override suspend fun confirm(
                scope: ReservationScope,
                key: String,
                owner: AggregateRef,
                version: Int,
            ): ConfirmOutcome = ConfirmOutcome.Taken.of(Reservation(scope, key, thief, null))
        }
        val lost = mutableListOf<String>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                when (event) {
                    is ObservedEvent.ReservationLost -> lost += event.context
                    else -> Unit
                }
            }
        }
        val kernel = Kernel(log, reservations = taking, observer = observer)

        execute("u-1", Register("ahoo"), on = kernel).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        lost.assert().isEqualTo(listOf("test"))
    }

    @Test
    fun `a key another aggregate holds is refused`() = runTest {
        register("u-1", "ahoo")
        (register("u-2", "ahoo") as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("name.taken")
    }

    @Test
    fun `a rejected command gives its reservation up`() = runTest {
        register("u-1", "ahoo", refuse = true)
        find("ahoo").assert().isNull()
        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    @Test
    fun `a key already held confirmed stays held when a later command is rejected`() = runTest {
        register("u-1", "ahoo")
        register("u-1", "ahoo", refuse = true)
        find("ahoo")!!.confirmed.assert().isTrue()
    }

    @Test
    fun `every key an attempt reserved travels with its entry, one its aggregate already held confirmed too`(): Unit =
        runTest {
            register("u-1", "ahoo")
            register("u-1", "ahoo")
            val entries = log.tail(0).take(2).toList()
            // The first attempt reserved the key pending; the second found it confirmed and confirms it again.
            val carried = Transport(reservations = listOf(ReservationKey(NAMES, "ahoo")))
            entries[0].decodedTransport.assert().isEqualTo(carried)
            entries[1].decodedTransport.assert().isEqualTo(carried)
            find("ahoo")?.version.assert().isEqualTo(2)
        }

    @Test
    fun `every key a decision reserves, held already or not, travels with its entry and is confirmed at it`(): Unit =
        runTest {
            register("u-1", "ahoo")
            execute("u-1", RegisterBoth("ahoo", "bob")).assert().isInstanceOf(CommandOutcome.Committed::class.java)
            log.tail(0).take(2).toList()[1].decodedTransport.assert().isEqualTo(
                Transport(reservations = listOf(ReservationKey(NAMES, "ahoo"), ReservationKey(NAMES, "bob"))),
            )
            find("ahoo")?.version.assert().isEqualTo(2)
            find("bob")?.version.assert().isEqualTo(2)
        }

    /** The store, but the first release of [key] fails after the append, as a store briefly down. */
    private class FailingFirstRelease(private val delegate: ReservationStore, private val key: String) :
        ReservationStore by delegate {
        var failed = false

        override suspend fun release(scope: ReservationScope, key: String, owner: AggregateRef, version: Int): Boolean {
            if (key == this.key && !failed) {
                failed = true
                throw IOException("The reservation store is down for one release.")
            }
            return delegate.release(scope, key, owner, version)
        }
    }

    @Test
    fun `a key re-reserved while the release of it is not applied yet is confirmed at the new commit`() = runTest {
        val releasing = FailingFirstRelease(reservations, "ahoo")
        val kernel = Kernel(log, reservations = releasing)
        listOf(Register("ahoo"), Rename("bob"), Rename("ahoo")).forEach { body ->
            execute("u-1", body, on = kernel).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }
        releasing.failed.assert().isTrue()
        find("ahoo")?.version.assert().isEqualTo(3)
        // The reservation subscription replays the second entry's release: an older fact's, it keeps the key.
        reservations.release(ReservationScope(model.type, "t", NAMES), "ahoo", model.type.ref("t", "u-1"), 2)
            .assert().isFalse()
        (register("u-2", "ahoo") as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("name.taken")
    }

    @Test
    fun `a key freed by an older release before the re-reserving commit confirmed it is reported lost`() = runTest {
        val scope = ReservationScope(model.type, "t", NAMES)
        val owner = model.type.ref("t", "u-1")
        val thief = model.type.ref("t", "u-2")
        // Between the third entry's re-reservation and its confirm, the subscription replays the second entry's
        // release, and another aggregate takes the free key.
        val racing = object : ReservationStore by FailingFirstRelease(reservations, "ahoo") {
            override suspend fun confirm(
                scope: ReservationScope,
                key: String,
                owner: AggregateRef,
                version: Int,
            ): ConfirmOutcome {
                if (key == "ahoo" && version == 3) {
                    reservations.release(scope, key, owner, 2).assert().isTrue()
                    reservations.reserve(
                        scope,
                        key,
                        thief,
                        "thief",
                        30.seconds
                    ).assert().isInstanceOf(ReserveOutcome.Reserved::class.java)
                }
                return reservations.confirm(scope, key, owner, version)
            }
        }
        val lost = mutableListOf<String>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is ObservedEvent.ReservationLost) lost += event.context
            }
        }
        val kernel = Kernel(log, reservations = racing, observer = observer)
        val logged = kernelErrors {
            listOf(Register("ahoo"), Rename("bob"), Rename("ahoo")).forEach { body ->
                execute("u-1", body, on = kernel).assert().isInstanceOf(CommandOutcome.Committed::class.java)
            }
        }
        lost.assert().isEqualTo(listOf("test"))
        // The line names the scope's namespace and the owners, never the reserved key's value (#8125).
        logged.assert().anyMatch {
            it.contains("$owner committed with a key in") && it.contains("the key is lost") && !it.contains("ahoo")
        }
        reservations.find(scope, "ahoo")?.owner.assert().isEqualTo(thief)
    }

    /** The kernel's error lines logged while [block] runs. */
    private suspend fun kernelErrors(block: suspend () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(Kernel::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.ERROR }.map { it.formattedMessage }
    }

    @Test
    fun `a rejection that commits events carries none of its keys and gives its reservation up`(): Unit = runTest {
        register("u-1", "ahoo")
        val refused = execute("u-1", Claim("bob")) as CommandOutcome.Committed
        refused.rejection!!.code.assert().isEqualTo("test.user.refused")
        // Its entry carries no key, so the reservation subscription has nothing to confirm.
        log.tail(0).take(2).toList()[1].transport.assert().isNull()
        find("bob").assert().isNull()
        register("u-2", "bob").assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    @Test
    fun `a rejection that commits events carries none of the keys its decision released`(): Unit = runTest {
        register("u-1", "ahoo")
        (execute("u-1", Drop("not now")) as CommandOutcome.Committed).rejection.assert().isNotNull()
        log.tail(0).take(2).toList()[1].transport.assert().isNull()
        find("ahoo")!!.confirmed.assert().isTrue()
        // So in a batch, whose commands commit with one append.
        val batch = kernel.executeBatch(
            model,
            listOf(QueuedCommand(Command("c-batch", "r-batch", model.type.ref("t", "u-1"), Drop("still not")))),
        )
        ((batch.single() as BatchOutcome.Done).outcome as CommandOutcome.Committed).rejection.assert().isNotNull()
        log.tail(0).take(3).toList()[2].transport.assert().isNull()
        find("ahoo")!!.owner.assert().isEqualTo(model.type.ref("t", "u-1"))
    }

    @Test
    fun `two tenants each hold the same key`() = runTest {
        // Finding A1-3: a key is unique within its tenant, so another tenant's registration neither fails nor probes.
        register("u-1", "ahoo", tenant = "tenant-a").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        register("u-1", "ahoo", tenant = "tenant-b").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        find("ahoo", "tenant-a")?.owner.assert().isEqualTo(model.type.ref("tenant-a", "u-1"))
        find("ahoo", "tenant-b")?.owner.assert().isEqualTo(model.type.ref("tenant-b", "u-1"))
    }

    @Test
    fun `a system key is unique across tenants`() = runTest {
        execute("u-1", Register("root", system = true), "tenant-a").assert()
            .isInstanceOf(CommandOutcome.Committed::class.java)
        (execute("u-2", Register("root", system = true), "tenant-b") as CommandOutcome.Rejected)
            .rejection.code.assert().isEqualTo("name.taken")
        register("u-2", "root", tenant = "tenant-b").assert().isInstanceOf(CommandOutcome.Committed::class.java)
        reservations.find(ReservationScope(model.type, ReservationScope.SYSTEM_TENANT, NAMES), "root")?.owner
            .assert().isEqualTo(model.type.ref("tenant-a", "u-1"))
        log.tail(0).take(1).toList().single().decodedTransport
            .assert().isEqualTo(Transport(reservations = listOf(ReservationKey(NAMES, "root", system = true))))
    }

    @Test
    fun `a conflicting attempt never frees the key another attempt of its aggregate confirmed`() = runTest {
        // Finding A1-2: two writers of one aggregate (a handover, a forward that fell back to local) share its log and
        // its reservations. B reserves the key and waits; A renames to the same key, commits and confirms; B then
        // conflicts and compensates, which must give up B's hold only.
        register("u-1", "first")
        val other = Kernel(log, reservations = reservations)
        val reserved = CompletableDeferred<Unit>()
        val open = CompletableDeferred<Unit>()
        gates["c-${sequence + 1}"] = reserved to open
        val slow = async { execute("u-1", Rename("ahoo"), on = other) }
        reserved.await()
        find("ahoo")?.confirmed.assert().isEqualTo(false)
        execute("u-1", Rename("ahoo")).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        find("ahoo")?.confirmed.assert().isEqualTo(true)
        open.complete(Unit)
        // Decided again on the committed rename: nothing left to do.
        slow.await().assert().isInstanceOf(CommandOutcome.Unchanged::class.java)
        find("ahoo").assert().isEqualTo(
            Reservation(
                ReservationScope(model.type, "t", NAMES),
                "ahoo",
                model.type.ref("t", "u-1"),
                null,
                version = 2
            ),
        )
        register("u-2", "ahoo").assert().isInstanceOf(CommandOutcome.Rejected::class.java)
    }

    @Test
    fun `a rename reserves the new key and releases the old one once committed`() = runTest {
        register("u-1", "old")
        execute("u-1", Rename("new")).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        find("old").assert().isNull()
        find("new")!!.confirmed.assert().isTrue()
        log.tail(0).take(2).toList()[1].decodedTransport.assert().isEqualTo(
            Transport(
                reservations = listOf(ReservationKey(NAMES, "new")),
                releases = listOf(ReservationKey(NAMES, "old"))
            ),
        )
        register("u-2", "old").assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    @Test
    fun `a release is not applied when the events are not appended`() = runTest {
        register("u-1", "old")
        execute("u-1", Rename("new", refuse = true)).assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        find("old")!!.confirmed.assert().isTrue()
        find("new").assert().isNull()
        // A decision that appends no event releases nothing either.
        execute("u-1", ReleaseOnly("old")).assert().isInstanceOf(CommandOutcome.Unchanged::class.java)
        find("old")!!.confirmed.assert().isTrue()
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
    fun `an unknown append the version slot shows committed confirms its key and compensates nothing`() = runTest {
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
        find("ahoo")!!.confirmed.assert().isTrue()
        trail.assert().containsExactly("after")
        states.take(model.type.ref("t", "u-1"))!!.version.assert().isEqualTo(1)
    }

    @Test
    fun `an unknown append with an empty slot keeps its key pending, uncompensated, for a retry of its request`() =
        runTest {
            // #8079: a refusal a retry may have hidden an applied attempt behind (a grant missing, code 13) is unknown.
            val refusing = object : EventLog by log {
                override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                    AppendOutcome.Unknown(IllegalStateException("not authorized to insert"))
            }
            val user = model.type.ref("t", "u-1")
            Kernel(refusing, reservations = reservations).execute(model, Command("c-1", "r-1", user, Register("ahoo")))
                .assert().isInstanceOf(CommandOutcome.Unknown::class.java)
            // Not compensated: the hold stays pending until its time to live ends, and holds the key against others.
            find("ahoo")!!.let {
                it.owner.assert().isEqualTo(user)
                it.confirmed.assert().isFalse()
                it.expiresAt.assert().isNotNull()
                it.holds.assert().hasSize(1)
            }
            (register("u-2", "ahoo") as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("name.taken")
            // The same request again, once the log takes it, reserves the key again as its owner and commits.
            kernel.execute(model, Command("c-1", "r-1", user, Register("ahoo")))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            find("ahoo")!!.confirmed.assert().isTrue()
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

                override suspend fun findByRequestId(ref: AggregateRef, requestId: String): EventStreamRecord? =
                    if (hidden) null else log.findByRequestId(ref, requestId)
            }
            val command = Command("c-1", "r-1", model.type.ref("t", "u-1"), Register("ahoo"))
            val onPrimary = Kernel(primaryOnly, reservations = reservations)
            // Unknown, nothing compensated (the key still refuses others), and so again for a retry while hidden.
            repeat(2) { n ->
                onPrimary.execute(model, command).assert().isInstanceOf(CommandOutcome.Unknown::class.java)
                find("ahoo")!!.holds.assert().hasSize(n + 1)
                (register("v$n", "ahoo") as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("name.taken")
            }
            hidden = false // The majority has it: the same request answers its committed stream, the key its owner's.
            val retried = kernel.execute(model, command) as CommandOutcome.AlreadyCommitted
            retried.stream.requestId.assert().isEqualTo("r-1")
            find("ahoo")!!.owner.assert().isEqualTo(command.ref)
            (register("u-4", "ahoo") as CommandOutcome.Rejected).rejection.code.assert().isEqualTo("name.taken")
        }

    /** A store whose [reserve] fails with [thrown], as a backend's does. */
    private fun failingWith(thrown: Exception) = object : ReservationStore by InMemoryReservationStore() {
        override suspend fun reserve(
            scope: ReservationScope,
            key: String,
            owner: AggregateRef,
            hold: String,
            ttl: Duration,
        ): ReserveOutcome = throw thrown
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
            override suspend fun reserve(
                scope: ReservationScope,
                key: String,
                owner: AggregateRef,
                hold: String,
                ttl: Duration,
            ): ReserveOutcome {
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
        failure.assert().isNotInstanceOf(CancelledDecisionException::class.java)
    }

    private companion object {
        const val NAMES = "user.name"
    }
}
