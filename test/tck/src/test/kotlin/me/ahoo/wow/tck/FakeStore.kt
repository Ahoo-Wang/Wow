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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.store.HeldLogs
import me.ahoo.wow.spi.store.Opened
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.TimerStore
import java.lang.reflect.Proxy
import kotlin.time.Duration

/** The database of [FakeStore]: what its ports hold, and the format each structure is recorded in. */
internal class FakeStorage {
    val formats = HashMap<String, Int>()
    val entries = ArrayList<LogEntry>()
    val voids = HashMap<Pair<AggregateRef, String>, RequestLookup.Voided>()
    val claims = HashMap<Triple<AggregateType, String, String>, CreationClaim>()
    val snapshots = HashMap<AggregateRef, SnapshotRecord>()
    val timers = LinkedHashMap<Pair<AggregateRef, String>, Timer>()
    val checkpoints = LinkedHashMap<CheckpointGroup, MutableMap<Pair<String, Int>, Long>>()
    val leases = LinkedHashMap<Pair<LeaseGroup, Int>, Lease>()
    val members = ArrayList<Member>()
    val parked = HashMap<Pair<SubscriptionId, AggregateRef>, ParkedAggregate>()
    val reservations = HashMap<Pair<ReservationScope, String>, String>()

    /** Holds what [other] holds, and nothing else. */
    fun become(other: FakeStorage) {
        formats.become(other.formats)
        entries.clear()
        entries += other.entries
        voids.become(other.voids)
        claims.become(other.claims)
        snapshots.become(other.snapshots)
        timers.become(other.timers)
        checkpoints.become(other.checkpoints)
        leases.become(other.leases)
        members.clear()
        members += other.members
        parked.become(other.parked)
        reservations.become(other.reservations)
    }

    private fun <K, V> MutableMap<K, V>.become(other: Map<K, V>) {
        clear()
        putAll(other)
    }
}

/** What a [FakeStore] gets wrong. */
internal enum class Flaw {
    /** Nothing. */
    NONE,

    /** It never looks at a structure's recorded format under `ddl: none`. */
    READS_ANY_FORMAT_UNDER_NONE,

    /** It never looks at a structure's recorded format under `ddl: validate`. */
    VALIDATE_UNCHECKED,

    /** Its `appendAll` looks at the first stream's type alone. */
    APPENDS_CHECK_THE_FIRST_ALONE,

    /** Its reads across a partition take each type's structure as it is, whatever format it is recorded in. */
    READS_PARTITIONS_UNCHECKED,

    /** It checks a structure once, and holds it for checked when the check refused it. */
    REFUSES_ONCE,

    /** It keeps what its calls wrote to itself, and writes it to the storage only as it closes. */
    FLUSHES_ON_CLOSE,

    /** Its `HeldLogs.types()` answers only the contexts opened on this store instance, not the whole storage. */
    TYPES_OF_OPENED_ONLY,

    /** Its `HeldLogs.outside()` answers an aggregate of the type whatever its tenant, the asked one too. */
    OUTSIDE_IN_ANY_TENANT,

    /** Its `HeldLogs.outside()` takes the void of a request for a commit. */
    OUTSIDE_COUNTS_VOIDS,
}

/**
 * A store that holds every port, over [storage]: the store the kit's own tests give it, right but for its [flaw]. A
 * storage shared by its instances outlives them, as a database does; one an instance has to itself is lost with it.
 * Each call the kit's cases do not make fails.
 */
internal class FakeStore(
    config: StoreConfig,
    private val database: FakeStorage,
    private val flaw: Flaw = Flaw.NONE,
) : Store(config) {
    /** What its ports read and write: the database, or what the store has read of it and not written back yet. */
    private val storage: FakeStorage =
        if (flaw == Flaw.FLUSHES_ON_CLOSE) FakeStorage().apply { become(database) } else database

    override val location: Any = database
    override val durable: Boolean = true

    private val checked = HashSet<String>()
    private val openedContexts = HashSet<String>()

    override suspend fun probe() = Unit

    override fun <F : Any> facet(type: Class<F>): F? =
        if (type == HeldLogs::class.java) type.cast(heldLogs) else null

    private val heldLogs = object : HeldLogs {
        override suspend fun placeOf(type: AggregateType): Any? =
            database.takeIf { storage.entries.any { it.stream.ref.type == type } }

        override suspend fun types(): Set<AggregateType> =
            storage.entries.mapTo(LinkedHashSet()) { it.stream.ref.type }
                .filterTo(LinkedHashSet()) { flaw != Flaw.TYPES_OF_OPENED_ONLY || it.context in openedContexts }

        override suspend fun outside(type: AggregateType, tenant: String): AggregateRef? {
            val voided = if (flaw == Flaw.OUTSIDE_COUNTS_VOIDS) storage.voids.keys.map { it.first } else emptyList()
            return (storage.entries.map { it.stream.ref } + voided)
                .firstOrNull { it.type == type && (it.tenantId != tenant || flaw == Flaw.OUTSIDE_IN_ANY_TENANT) }
        }
    }

    override fun closeStore() {
        if (flaw == Flaw.FLUSHES_ON_CLOSE) database.become(storage)
    }

    /** Records [structure] in format 1 when it is new; refuses one recorded in another. */
    private fun made(structure: String) {
        storage.formats.putIfAbsent(structure, FORMAT)
        check(structure)
    }

    private fun check(structure: String) {
        if (flaw == Flaw.READS_ANY_FORMAT_UNDER_NONE && config.ddl == Ddl.NONE) return
        if (flaw == Flaw.VALIDATE_UNCHECKED && config.ddl == Ddl.VALIDATE) return
        if (flaw == Flaw.REFUSES_ONCE && !checked.add(structure)) return
        val format = storage.formats[structure] ?: return
        check(format == FORMAT) { "$structure is stored in format $format, not $FORMAT." }
    }

    /** Checks the structure of each of [types], as a read across a partition reaches them. */
    private fun checkAcross(port: StorePort, types: Iterable<AggregateType>) {
        if (flaw != Flaw.READS_PARTITIONS_UNCHECKED) types.distinct().forEach { check(structureOf(port, it)) }
    }

    override fun openLog(context: String, partitions: Int): Opened<EventLog> {
        openedContexts += context
        return Opened.of(FakeLog(partitions))
    }

    private inner class FakeLog(override val partitions: Int) : EventLog by unused() {
        private fun made(type: AggregateType) = made(structureOf(StorePort.LOG, type))

        private fun checkAcross() = checkAcross(StorePort.LOG, storage.entries.map { it.stream.ref.type })

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            try {
                made(stream.ref.type)
            } catch (refused: IllegalStateException) {
                return AppendOutcome.Unwritable(refused)
            }
            return stored(stream, transport)
        }

        private fun stored(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            val version = storage.entries.filter { it.stream.ref == stream.ref }.maxOfOrNull { it.stream.version } ?: 0
            if (stream.version != version + 1) return AppendOutcome.Conflict(version)
            val position = LogPosition(0, storage.entries.size + 1L)
            storage.entries += LogEntry(position, stream, transport)
            return AppendOutcome.Committed(position)
        }

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
            streams.mapIndexed { at, append ->
                if (at > 0 && flaw == Flaw.APPENDS_CHECK_THE_FIRST_ALONE) {
                    stored(append.stream, append.transport)
                } else {
                    append(append.stream, append.transport)
                }
            }

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
            made(ref.type)
            return storage.entries.map { it.stream }
                .filter { it.ref == ref && it.version in fromVersion..toVersion }.asFlow()
        }

        override suspend fun readKeyChanges(ref: AggregateRef, fromVersion: Int): List<KeyChanges> {
            made(ref.type)
            return storage.entries.map { it.stream }
                .filter { it.ref == ref && it.version >= fromVersion }
                .mapNotNull { it.keyChanges }
        }

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
            made(ref.type)
            storage.voids[ref to requestId]?.let { return it }
            return storage.entries.map { it.stream }.firstOrNull { it.ref == ref && it.requestId == requestId }
        }

        override suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestLookup {
            made(ref.type)
            return storage.voids.getOrPut(ref to requestId) { RequestLookup.Voided.of(sourceAppendId) }
        }

        /** It looks a request up by its aggregate, so only one aggregate's appends meet. */
        override fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean = one == other

        override suspend fun claimCreation(
            type: AggregateType,
            tenantId: String,
            requestId: String,
            claim: CreationClaim,
        ): CreationClaim {
            made(type)
            return storage.claims.getOrPut(Triple(type, tenantId, requestId)) { claim }
        }

        override suspend fun hasCreationClaims(type: AggregateType): Boolean {
            made(type)
            return storage.claims.keys.any { it.first == type }
        }

        override fun tail(partition: Int, after: Long?): Flow<LogEntry> = flow {
            checkAcross()
            storage.entries.toList().forEach { emit(it) }
        }

        override suspend fun head(partition: Int): Long? {
            checkAcross()
            return storage.entries.lastOrNull()?.position?.sequence
        }

        override suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> = partitions.associateWith { head(it) }

        override suspend fun frontier(partition: Int): Long = head(partition) ?: 0L
    }

    override fun openSnapshots(context: String): Opened<SnapshotStore> = Opened.of(
        object : SnapshotStore by unused() {
            override suspend fun save(snapshot: SnapshotRecord): SnapshotSaveOutcome {
                made(structureOf(StorePort.SNAPSHOTS, snapshot.ref.type))
                return SnapshotSaveOutcome.of(storage.snapshots.put(snapshot.ref, snapshot) == null)
            }

            override suspend fun load(ref: AggregateRef): SnapshotRecord? {
                made(structureOf(StorePort.SNAPSHOTS, ref.type))
                return storage.snapshots[ref]
            }

            override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> =
                refs.mapNotNull { load(it) }.associateBy { it.ref }
        },
    )

    override fun openTimers(context: String, partitions: Int): Opened<TimerStore> = Opened.of(
        object : TimerStore by unused() {
            private fun across(): List<Timer> {
                checkAcross(StorePort.TIMERS, storage.timers.values.map { it.owner.type })
                return storage.timers.values.filter { it.owner.type.context == context }
            }

            override suspend fun put(timer: Timer): Boolean {
                made(structureOf(StorePort.TIMERS, timer.owner.type))
                return storage.timers.putIfAbsent(timer.owner to timer.key, timer) == null
            }

            override suspend fun find(owner: AggregateRef, key: String): Timer? {
                made(structureOf(StorePort.TIMERS, owner.type))
                return storage.timers[owner to key]
            }

            override suspend fun settle(changes: List<TimerChange>): List<Boolean> = changes.map {
                storage.timers.replace(it.loaded.owner to it.loaded.key, it.loaded, it.next)
            }

            override suspend fun due(partitions: Set<Int>, until: Long, perPartition: Int): List<Timer> =
                across().filter {
                    it.status in setOf(TimerStatus.PENDING, TimerStatus.FIRING, TimerStatus.PARKING) &&
                        it.dueAt <= until
                }

            override suspend fun parked(target: AggregateRef): List<Timer> =
                across().filter { it.status in setOf(TimerStatus.PARKING, TimerStatus.PARKED) && it.target == target }
        },
    )

    /** [port], which keeps one structure for every type and makes sure of it as the store starts. */
    private fun <P : Any> shared(port: StorePort, opened: P): Opened<P> =
        Opened.of(opened) { made(structureOf(port, null)) }

    override fun openCheckpoints(): Opened<CheckpointStore> = shared(
        StorePort.CHECKPOINTS,
        object : CheckpointStore by unused() {
            override suspend fun saveAll(group: CheckpointGroup, checkpoints: List<Checkpoint>) {
                val stored = storage.checkpoints.getOrPut(group) { LinkedHashMap() }
                checkpoints.forEach { stored[it.subscription to it.partition] = it.position }
            }

            override suspend fun loadCheckpoint(
                group: CheckpointGroup,
                subscription: String,
                partition: Int,
            ): Checkpoint? =
                storage.checkpoints[group]?.get(subscription to partition)?.let {
                    Checkpoint.of(subscription, partition, it)
                }

            override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> {
                val stored = storage.checkpoints.getOrPut(group) { LinkedHashMap() }
                return checkpoints.map {
                    val stands = stored.getOrPut(it.subscription to it.partition) { it.position }
                    Checkpoint.of(it.subscription, it.partition, stands)
                }
            }

            override suspend fun list(group: CheckpointGroup): List<Checkpoint> =
                storage.checkpoints[group].orEmpty().map { (key, at) -> Checkpoint.of(key.first, key.second, at) }

            override suspend fun listByIncarnation(group: LeaseGroup): Map<String, List<Checkpoint>> =
                storage.checkpoints
                    .filterKeys { it.group == group }
                    .mapValues { (_, entries) -> entries.map { (key, at) -> Checkpoint.of(key.first, key.second, at) } }
                    .filterValues { it.isNotEmpty() }
                    .mapKeys { (each, _) -> each.incarnation }

            override suspend fun services(group: String): Set<String> =
                storage.checkpoints
                    .filter { (each, entries) -> each.group.name == group && entries.isNotEmpty() }
                    .keys
                    .mapTo(HashSet()) { it.group.service }
        },
    )

    override fun openLeases(): Opened<LeaseStore> = shared(
        StorePort.LEASES,
        object : LeaseStore by unused() {
            override suspend fun acquire(group: LeaseGroup, partition: Int, owner: String, ttl: Duration): Lease? =
                storage.leases.getOrPut(group to partition) {
                    Lease.of(group, partition, owner, 1, config.clock.millis() + ttl.inWholeMilliseconds)
                }.takeIf { it.owner == owner }

            override suspend fun owners(group: LeaseGroup): List<Lease> =
                storage.leases.values.filter { it.group == group }

            override suspend fun heartbeat(
                service: String,
                node: String,
                address: String,
                ttl: Duration,
                groups: Set<String>,
                membership: String,
            ): Member = Member.of(service, node, address, config.clock.millis() + ttl.inWholeMilliseconds)
                .also { storage.members += it }

            override suspend fun members(service: String, membership: String): List<Member> =
                storage.members.filter { it.service == service }
        },
    )

    override fun openLedger(): Opened<FailureLedger> = shared(
        StorePort.LEDGER,
        object : FailureLedger by unused() {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                require(before == null && after != null) { "A sample only inserts." }
                return storage.parked.putIfAbsent(after.subscription to after.ref, after) == null
            }

            override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
                row(subscription, ref)?.takeIf { it.parked }

            override suspend fun row(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
                storage.parked[subscription to ref]
        },
    )

    override fun openReservations(): Opened<ReservationStore> = Opened.of(
        object : ReservationStore by unused() {
            private fun made(scope: ReservationScope) = made(structureOf(StorePort.RESERVATIONS, scope.type))

            override suspend fun read(scope: ReservationScope, digest: String, majority: Boolean): String? {
                made(scope)
                return storage.reservations[scope to digest]
            }

            override suspend fun replace(
                scope: ReservationScope,
                digest: String,
                before: String?,
                after: String?,
            ): Boolean {
                made(scope)
                val held = storage.reservations[scope to digest] == before
                if (held) storage.reservations[scope to digest] = checkNotNull(after) { "A sample deletes no row." }
                return held
            }
        },
    )

    companion object {
        const val FORMAT = 1

        /** The structure that holds [port]'s data of [type]; one for every type of a port that keeps one. */
        fun structureOf(port: StorePort, type: AggregateType?): String = when (port) {
            StorePort.CHECKPOINTS, StorePort.LEASES, StorePort.LEDGER -> "$port"
            else -> "$port of $type"
        }

        /** A [T] whose every call fails: what a fake port takes the calls it does not answer from. */
        private inline fun <reified T : Any> unused(): T = T::class.java.cast(
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
                throw UnsupportedOperationException("The fake ${T::class.simpleName} has no ${method.name}.")
            },
        )
    }
}
