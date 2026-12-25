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

package me.ahoo.wow.tck

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationLookup
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReserveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.tck.log.assertSameAs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * What [StoreTck] writes through one [port] of a store for the aggregates of [type], and reads back through another
 * store over the same storage. A sample's store has logs of one partition, so every entry and timer is in partition 0.
 */
internal abstract class StoreSample(val port: StorePort, val type: AggregateType) {
    /** Whether [store] holds the port. */
    fun heldBy(store: Store): Boolean = if (port == StorePort.SNAPSHOTS) store.holdsSnapshots else store.holdsLogs

    /** Opens the port on [store] and creates its schema, as the host does when it starts. */
    fun start(store: Store) {
        open(store)
        store.createSchemas()
    }

    protected abstract fun open(store: Store): Any

    /** Writes the sample. */
    abstract suspend fun write(store: Store)

    /** Asserts that [store] reads the sample as [write] wrote it. */
    abstract suspend fun assertKept(store: Store)

    /** The calls of the port that reach the structure holding the sample, each right on a store that reads its format. */
    abstract val uses: List<StoreUse>
}

/** One call of a port, [name] in a failure's words, which reads or writes a sample's structure as [reach] says. */
internal class StoreUse(val name: String, val reach: Reach = Reach.TYPE, val call: suspend (Store) -> Unit) {
    enum class Reach {
        /** It names the sample's aggregate type, or the port keeps one structure for all of them. */
        TYPE,

        /** It reads a partition across the context's aggregate types, those this node does not serve too. */
        PARTITION,

        /** It answers a partition's position across those types ([LaterFormat.positionsApart]). */
        POSITION,
    }
}

/** The sample of [port], for the aggregates of [type]; [claims] says that the store's log keeps creation claims. */
internal fun sampleOf(port: StorePort, type: AggregateType, claims: Boolean): StoreSample = when (port) {
    StorePort.LOG -> LogSample(type, claims)
    StorePort.SNAPSHOTS -> SnapshotSample(type)
    StorePort.TIMERS -> TimerSample(type)
    StorePort.CHECKPOINTS -> CheckpointSample(type)
    StorePort.LEASES -> LeaseSample(type)
    StorePort.LEDGER -> LedgerSample(type)
    StorePort.RESERVATIONS -> ReservationSample(type)
}

private const val PARTITIONS = 1
private const val TIME = 1_700_000_000_000L

/**
 * A stream, a voided request and, for a log that [claims], a creation's claim: a log whose request key spans the
 * aggregate type needs none and may answer each attempt its own. Beside them a stream of another type ([beside]).
 */
private class LogSample(type: AggregateType, private val claims: Boolean) : StoreSample(StorePort.LOG, type) {
    private val stream = stream("kept", 1)
    private val voided = type.ref(TENANT, "voided")
    private val claim = CreationClaim.of("claimed", Scope("owner", "space"))

    /** The first stream of a group whose second is the sample's: its type's structure stays in its own format. */
    private val beside = stream("beside", 1, AggregateType(type.context, "beside_${type.name}"))

    private fun stream(id: String, version: Int, type: AggregateType = this.type) = EventStreamRecord.of(
        ref = type.ref(TENANT, id),
        version = version,
        commandId = "command-$id-$version",
        requestId = "request-$id-$version",
        commandType = "$type.Act",
        commitTime = TIME + version,
        events = listOf(EventRecord.of("$type.Happened", 1, """{"version":$version}""")),
        scope = Scope("owner", "space"),
    )

    private fun log(store: Store): EventLog = store.log(type.context, PARTITIONS)

    override fun open(store: Store): Any = log(store)

    override suspend fun write(store: Store) {
        val log = log(store)
        listOf(stream, beside).forEach {
            log.append(it).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
        log.voidRequest(voided, VOIDED).assert().isEqualTo(RequestLookup.Voided)
        log.claimCreation(type, TENANT, CREATED, claim).assert().isEqualTo(claim)
    }

    override suspend fun assertKept(store: Store) {
        val log = log(store)
        log.read(stream.ref).toList().single().assertSameAs(stream)
        withTimeout(TAIL_TIMEOUT) { log.tail(0).first() }.stream.ref.assert().isEqualTo(stream.ref)
        // What each keeps is its key: no other request takes the version, the void's id or the claim's.
        log.append(stream.copyWith(requestId = "another")).assert().isEqualTo(AppendOutcome.Conflict(1))
        log.findByRequestId(voided, VOIDED).assert().isEqualTo(RequestLookup.Voided)
        val another = CreationClaim.of("another", Scope("owner", "space"))
        val answers = if (claims) listOf(claim) else listOf(claim, another)
        log.claimCreation(type, TENANT, CREATED, another).assert().isIn(answers)
    }

    override val uses = listOfNotNull(
        StoreUse("append") { log(it).append(stream("kept", 2)).orRefusal() },
        // A group is refused for any of its streams' types, not for its first one's alone.
        StoreUse("appendAll") { store ->
            log(store).appendAll(listOf(beside, stream("grouped", 1)).map { Append.of(it) }).last().orRefusal()
        },
        StoreUse("read") { log(it).read(stream.ref, 1, 1).toList().single().assertSameAs(stream) },
        StoreUse("findByRequestId") { log(it).findByRequestId(stream.ref, stream.requestId).assert().isNotNull() },
        StoreUse("voidRequest") { log(it).voidRequest(voided, VOIDED).assert().isEqualTo(RequestLookup.Voided) },
        StoreUse("claimCreation") {
            log(it).claimCreation(type, TENANT, CREATED, claim).assert().isEqualTo(claim)
        }.takeIf { claims },
        StoreUse("tail", StoreUse.Reach.PARTITION) { store ->
            withTimeout(TAIL_TIMEOUT) { log(store).tail(0).first { it.stream.ref == stream.ref } }
        },
        StoreUse("head", StoreUse.Reach.POSITION) { log(it).head(0).assert().isNotNull().isPositive() },
        StoreUse("heads", StoreUse.Reach.POSITION) { log(it).heads(listOf(0))[0].assert().isNotNull().isPositive() },
        StoreUse("frontier", StoreUse.Reach.POSITION) { log(it).frontier(0).assert().isPositive() },
    )

    /** Throws the refusal an append answers as a value ([AppendOutcome.Unwritable]). */
    private fun AppendOutcome.orRefusal() {
        if (this is AppendOutcome.Unwritable) throw cause
    }

    private companion object {
        const val TENANT = "tenant"
        const val VOIDED = "voided-request"
        const val CREATED = "created-request"
        val TAIL_TIMEOUT = 30.seconds
    }
}

private class SnapshotSample(type: AggregateType) : StoreSample(StorePort.SNAPSHOTS, type) {
    private val snapshot = SnapshotRecord.of(
        ref = type.ref("tenant", "kept"),
        version = 3,
        schemaFingerprint = "fingerprint",
        state = """{"id":"kept","version":3}""",
        scope = Scope("owner", "space"),
        firstEventTime = TIME,
        lastEventTime = TIME + 3,
    )

    override fun open(store: Store): Any = store.snapshots(type.context)

    override suspend fun write(store: Store) {
        store.snapshots(type.context).save(snapshot).assert().isTrue()
    }

    override suspend fun assertKept(store: Store) = assertKept(store.snapshots(type.context).load(snapshot.ref))

    private fun assertKept(loaded: SnapshotRecord?) {
        loaded.assert().isNotNull()
        ExactJson.of(loaded!!.state).assert().isEqualTo(ExactJson.of(snapshot.state))
        loaded.copyWith(state = snapshot.state).assert().isEqualTo(snapshot)
    }

    override val uses = listOf(
        StoreUse("load") { assertKept(it) },
        StoreUse("loadAll") { store ->
            assertKept(store.snapshots(type.context).loadAll(listOf(snapshot.ref))[snapshot.ref])
        },
        StoreUse("save") { it.snapshots(type.context).save(snapshot) },
    )
}

/** A timer waiting to be due, and one parked. */
private class TimerSample(type: AggregateType) : StoreSample(StorePort.TIMERS, type) {
    private val pending = timer("pending")
    private val parked = timer("parked").copyWith(status = TimerStatus.PARKED, attempts = 1, outcome = "failed")

    private fun timer(key: String) = Timer.of(
        id = "$type#$key",
        owner = type.ref("tenant", "kept"),
        key = key,
        version = 1,
        partition = 0,
        rule = ScheduleRule.At(TIME),
        dueAt = TIME,
        target = type.ref("tenant", "target"),
        commandType = "$type.Act",
        body = """{"key":"$key"}""",
    )

    private fun timers(store: Store) = store.timers(type.context, PARTITIONS)

    override fun open(store: Store): Any = timers(store)

    override suspend fun write(store: Store) {
        val timers = timers(store)
        listOf(pending, timer("parked")).forEach { timers.put(it).assert().isTrue() }
        timers.settle(listOf(TimerChange.of(timer("parked"), parked))).assert().containsExactly(true)
    }

    override suspend fun assertKept(store: Store) {
        timers(store).find(pending.owner, pending.key).assert().isEqualTo(pending)
        timers(store).find(parked.owner, parked.key).assert().isEqualTo(parked)
        due(store)
        parked(store)
    }

    private suspend fun due(store: Store) {
        timers(store).due(setOf(0), TIME, LIMIT).assert().contains(pending)
    }

    private suspend fun parked(store: Store) {
        timers(store).parked(parked.target).assert().containsExactly(parked)
    }

    override val uses = listOf(
        StoreUse("put") { timers(it).put(pending) },
        StoreUse("find") { timers(it).find(pending.owner, pending.key).assert().isEqualTo(pending) },
        StoreUse("due", StoreUse.Reach.PARTITION, ::due),
        StoreUse("parked", StoreUse.Reach.PARTITION, ::parked),
    )

    private companion object {
        const val LIMIT = 100
    }
}

/** A checkpoint moved, a first one begun, and an incarnation recorded beside them. */
private class CheckpointSample(type: AggregateType) : StoreSample(StorePort.CHECKPOINTS, type) {
    private val base = LeaseGroup.of(type.context, type.name)
    private val group = CheckpointGroup.of(base)
    private val named = CheckpointGroup.of(base, "first")
    private val saved = Checkpoint.of("projection", 0, 42)
    private val begun = Checkpoint.of("joined", 0, 7)
    private val incarnated = Checkpoint.of("projection", 0, 9)

    override fun open(store: Store): Any = store.checkpoints

    override suspend fun write(store: Store) {
        saveAll(store)
        store.checkpoints.begin(group, listOf(begun)).assert().containsExactly(begun)
        store.checkpoints.saveAll(named, listOf(incarnated))
    }

    override suspend fun assertKept(store: Store) {
        load(store)
        list(store)
        listByIncarnation(store)
        services(store)
        begin(store)
    }

    private suspend fun saveAll(store: Store) = store.checkpoints.saveAll(group, listOf(saved))

    private suspend fun load(store: Store) {
        store.checkpoints.loadCheckpoint(group, saved.subscription, saved.partition).assert().isEqualTo(saved)
    }

    private suspend fun list(store: Store) {
        store.checkpoints.list(group).assert().containsExactlyInAnyOrder(saved, begun)
    }

    private suspend fun listByIncarnation(store: Store) {
        val byIncarnation = store.checkpoints.listByIncarnation(base)
        byIncarnation.keys.assert().containsExactlyInAnyOrder("", "first")
        byIncarnation[""].orEmpty().assert().containsExactlyInAnyOrder(saved, begun)
        byIncarnation["first"].orEmpty().assert().containsExactly(incarnated)
    }

    private suspend fun services(store: Store) {
        store.checkpoints.services(base.name).assert().contains(base.service)
    }

    /** Both checkpoints stand, so beginning them elsewhere moves neither and answers where they are. */
    private suspend fun begin(store: Store) {
        val elsewhere = listOf(saved, begun).map { Checkpoint.of(it.subscription, it.partition, it.position + 1) }
        store.checkpoints.begin(group, elsewhere).assert().containsExactlyInAnyOrder(saved, begun)
    }

    override val uses = listOf(
        StoreUse("saveAll", call = ::saveAll),
        StoreUse("loadCheckpoint", call = ::load),
        StoreUse("list", call = ::list),
        StoreUse("listByIncarnation", call = ::listByIncarnation),
        StoreUse("services", call = ::services),
        StoreUse("begin", call = ::begin),
    )
}

/** A lease, and the member that holds it. */
private class LeaseSample(type: AggregateType) : StoreSample(StorePort.LEASES, type) {
    private val group = LeaseGroup.of(type.context, type.name)

    override fun open(store: Store): Any = store.leases

    override suspend fun write(store: Store) {
        store.leases.acquire(group, 0, OWNER, TTL).assert().isNotNull()
        store.leases.heartbeat(group.service, OWNER, "address", TTL)
    }

    override suspend fun assertKept(store: Store) {
        val lease = store.leases.owners(group).single()
        lease.owner.assert().isEqualTo(OWNER)
        lease.epoch.assert().isEqualTo(1L)
        store.leases.acquire(group, 0, "another", TTL).assert().isNull()
        store.leases.members(group.service).map { it.node }.assert().containsExactly(OWNER)
    }

    override val uses = listOf(
        StoreUse("acquire") { it.leases.acquire(group, 0, OWNER, TTL).assert().isNotNull() },
        StoreUse("owners") { it.leases.owners(group).assert().hasSize(1) },
    )

    private companion object {
        const val OWNER = "node-a"
        val TTL = 1.hours
    }
}

private class LedgerSample(type: AggregateType) : StoreSample(StorePort.LEDGER, type) {
    private val entry = ParkedAggregate.of(
        subscription = SubscriptionId.of(type.context, "projection"),
        ref = type.ref("tenant", "kept"),
        partition = 0,
        fromVersion = 2,
        reason = "failed",
        failedAt = TIME,
    )

    override fun open(store: Store): Any = store.ledger

    override suspend fun write(store: Store) {
        store.ledger.park(entry).assert().isTrue()
    }

    override suspend fun assertKept(store: Store) {
        store.ledger.parked(entry.subscription, entry.ref).assert().isEqualTo(entry)
    }

    override val uses = listOf(
        StoreUse("park") { it.ledger.park(entry) },
        StoreUse("parked") { assertKept(it) },
    )
}

/** A key held by an attempt still pending, and one its owner confirmed. */
private class ReservationSample(type: AggregateType) : StoreSample(StorePort.RESERVATIONS, type) {
    private val scope = ReservationScope.of(type, "tenant", "names")
    private val owner = type.ref("tenant", "kept")
    private val pending = scope.digestOf("pending")
    private val confirmed = scope.digestOf("confirmed")

    override fun open(store: Store): Any = store.reservations

    private suspend fun reserve(store: Store, digest: String, by: String = owner.id): ReserveOutcome =
        store.reservations.reserve(
            scope,
            digest,
            type.ref("tenant", by),
            ReservationAttempt.of("attempt-$by", "request-$by", 1),
            1.hours,
        )

    override suspend fun write(store: Store) {
        listOf(pending, confirmed).forEach {
            reserve(store, it).assert().isInstanceOf(ReserveOutcome.Reserved::class.java)
        }
        store.reservations.confirm(scope, confirmed, owner, 1).assert().isEqualTo(ConfirmOutcome.Confirmed)
    }

    override suspend fun assertKept(store: Store) {
        store.reservations.find(scope, pending)?.confirmed.assert().isFalse()
        store.reservations.find(scope, confirmed)?.confirmed.assert().isTrue()
        listOf(pending, confirmed).forEach {
            reserve(store, it, by = "another").assert().isInstanceOf(ReserveOutcome.Held::class.java)
        }
    }

    override val uses = listOf(
        StoreUse("reserve") { reserve(it, pending).assert().isInstanceOf(ReserveOutcome.Reserved::class.java) },
        StoreUse("find") { it.reservations.find(scope, pending).assert().isNotNull() },
        StoreUse("lookup") {
            it.reservations.lookup(scope, pending).assert().isInstanceOf(ReservationLookup.Live::class.java)
        },
    )
}
