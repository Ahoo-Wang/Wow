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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.Closing
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.SnapshotTailReader
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.store.HeldLogs
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.timer.TimerStore
import me.ahoo.wow.tck.ledger.FailureLedgerContextsSpec
import me.ahoo.wow.tck.ledger.FailureLedgerParkingSpec
import me.ahoo.wow.tck.ledger.FailureLedgerSpec
import me.ahoo.wow.tck.log.EventLogSpec
import me.ahoo.wow.tck.reservation.ReservationHoldsSpec
import me.ahoo.wow.tck.reservation.ReservationStoreSpec
import me.ahoo.wow.tck.snapshot.SnapshotStoreSpec
import me.ahoo.wow.tck.subscription.CheckpointStoreSpec
import me.ahoo.wow.tck.subscription.LeaseStoreSpec
import me.ahoo.wow.tck.timer.TimerStoreSpec
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.util.ServiceLoader
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A whole store's contract: the backend gives the [config] of a store, and the kit opens it through its
 * [StoreProvider], as the host does, and runs every port's spec against what the store opens. A port the provider
 * forgets to open, or opens wrong, fails here, where the per-port specs (which a backend's test feeds its own classes)
 * would not see it.
 *
 * - [EventLogSpec] when the store holds logs ([Store.holdsLogs]), its snapshot store beside it when it holds
 *   snapshots too;
 * - [SnapshotStoreSpec] when it holds snapshots ([Store.holdsSnapshots]);
 * - the control plane when it holds logs, its home: [TimerStoreSpec], [CheckpointStoreSpec], [LeaseStoreSpec],
 *   [FailureLedgerSpec] (with [FailureLedgerContextsSpec] and [FailureLedgerParkingSpec]) and
 *   [ReservationStoreSpec] (with [ReservationHoldsSpec]). A store that holds no log must refuse each of those ports,
 *   and its log, with an error that says so ([UnsupportedOperationException]).
 *
 * Beside the ports' specs it holds what a [Store] promises of all of them ([Durability]) and what no port's spec can
 * reach, a structure in a format this version does not read ([Formats], [laterFormat]).
 *
 * A spec that does not apply to the store skips with the reason. Each test opens one store from [config], as the host
 * does, and creates its schema as its ports open; a store in memory keeps its data in that instance, so the test's
 * ports share it. The specs keep their tests apart by their own contexts, groups and names. Where a spec moves the
 * time, the store is opened with its clock ([StoreConfig.clock]).
 *
 * A backend extends it with its configuration, and keeps its per-port specs for what only they reach (a hook of its
 * own). The report names the backend's class and the port: `PostgresStoreTck > EventLog > ...` ([PortNames]).
 */
@DisplayNameGeneration(StoreTck.PortNames::class)
@WowSpi
abstract class StoreTck {
    /**
     * The configuration of the store under test: its type names the provider ([provider]), and its options and
     * resources reach an empty storage the tests may share. Its [StoreConfig.clock] is replaced where a spec moves the
     * time.
     */
    protected abstract fun config(): StoreConfig

    /** The provider of the store's type, by default the one [ServiceLoader] finds on the class path. */
    protected open fun provider(type: String): StoreProvider =
        ServiceLoader.load(StoreProvider::class.java, javaClass.classLoader).firstOrNull { it.type == type }
            ?: error("No StoreProvider of type $type is on the class path (META-INF/services).")

    /**
     * A stream [EventLogSpec.refused] changes so that the store refuses it; null when it stores every stream, or holds
     * no log, which skips the case of a refused stream.
     */
    protected abstract fun refused(stream: EventStreamRecord): EventStreamRecord?

    /**
     * This stream with [events] in place of its own, every other fact kept: what [refused] returns for a value the
     * backend cannot store in an event. The record may gain fields in a minor release; this helper keeps them.
     */
    protected fun EventStreamRecord.withEvents(events: List<EventRecord>): EventStreamRecord = copyWith(events = events)

    /**
     * The facets the store says it has ([Store.facet]): its query side (`me.ahoo.wow.query.store.StoreQueries`) when
     * the backend serves queries, its pool ([me.ahoo.wow.spi.store.StorePool]) when the pool says its connections.
     * None by default.
     */
    protected open val facets: List<Class<*>> = emptyList()

    /**
     * Whether the store's log keys a request across the aggregate type, true by default; a store whose request key is
     * narrower, unique within a partition as MongoDB's, says false, or its log's case of a request reused in another
     * partition fails (#8545).
     */
    protected open val requestKeySpansType: Boolean = true

    /**
     * Records the structure that holds [port]'s data for [type] in a later format than this version reads, as a later
     * version of Wow would have left it; the kit wrote there through a store of [config], and restores it once the case
     * ran ([LaterFormat.restore]). Null for a store that records no format, which skips the cases of [port]; it
     * is not asked for a port the store does not hold, nor of a store that is not [durable][Store.durable].
     */
    protected abstract fun laterFormat(port: StorePort, type: AggregateType): LaterFormat?

    /** The stores the test opened, which it closes once it ran, as the host closes the stores it opened. */
    private val opened = CopyOnWriteArrayList<Store>()

    @AfterEach
    fun closeStores() {
        Closing.inReverse(opened)
    }

    /**
     * A new store from [config], its time from [clock] and its schema managed as [ddl] says, as the host opens one; the
     * test closes it once it ran.
     */
    protected fun openStore(clock: Clock = Clock.systemUTC(), ddl: Ddl = config().ddl): Store {
        val config = config()
        val timed = StoreConfig.of(
            config.name,
            config.type,
            ddl,
            config.settings.values,
            config.polling,
            config.service,
            config.resources,
            config.development,
            clock,
        )
        return provider(config.type).open(timed).also { opened += it }
    }

    /** The store of the test, opened once. */
    private val store: Store by lazy { openStore() }

    /** [port] of [store], its schema created, once the store [holds] it; else the test is skipped, saying why. */
    private fun <T> port(store: Store, holds: (Store) -> Boolean, why: String, port: (Store) -> T): T {
        assumeTrue(holds(store)) { "Skipped: the ${store.type} store $why." }
        return port(store).also { store.createSchemas() }
    }

    private fun <T> logPort(store: Store = this.store, port: (Store) -> T): T =
        port(store, Store::holdsLogs, NO_LOG, port)

    /**
     * Skips the test unless the store [holds] the port, before the test runs: a spec may open its port inside an
     * assertion (`assertThrows`), where a skip would read as the wrong failure.
     */
    private fun assumeHolds(holds: (Store) -> Boolean, why: String) {
        assumeTrue(holds(store)) { "Skipped: the ${store.type} store $why." }
    }

    @Test
    fun `a store that holds no log should refuse the log and the control plane, saying so`() {
        assumeFalse(store.holdsLogs) { "Skipped: the ${store.type} store holds logs." }
        listOf<Pair<String, () -> Any>>(
            "log" to { store.log("tck", 1) },
            "timers" to { store.timers("tck", 1) },
            "checkpoints" to { store.checkpoints },
            "leases" to { store.leases },
            "ledger" to { store.ledger },
            "reservations" to { store.reservations },
        ).forEach { (port, open) ->
            assertThrows<UnsupportedOperationException>(port) { open() }.message.assert().describedAs(port)
                .contains(store.name)
        }
    }

    @Test
    fun `the store should read only the options its provider declares, each declared once`() {
        val config = StoreConfig.of(
            config().name,
            config().type,
            options = config().settings.values,
            resources = config().resources
        )
        val provider = provider(config.type)
        // Kept with the stores the test opened, so it is closed once the test ran, as each of them is.
        opened += provider.open(config)
        val declared = provider.options.map { it.key }
        declared.assert().describedAs("option keys").doesNotHaveDuplicates()
        config.settings.read.assert().describedAs("the options the store read").isSubsetOf(declared)
    }

    @Test
    fun `the store should name its provider's type`() {
        store.type.assert().isEqualTo(config().type)
    }

    @Test
    fun `the store should have each facet it says it has, of that type, and none it does not know`() {
        facets.forEach { type ->
            store.facet(type).assert().describedAs(type.name).isNotNull().isInstanceOf(type)
        }
        store.facet(UnknownFacet::class.java).assert().isNull()
    }

    /** A facet no store has. */
    private class UnknownFacet

    @Test
    fun `the store should answer its probe, and close once however often it is closed`(): Unit = runBlocking {
        store.probe()
        val closing = openStore()
        closing.close()
        closing.close()
    }

    @Test
    fun `a store that records its logs' aggregate types should answer every type written to it`(): Unit = runBlocking {
        assumeHolds(Store::holdsLogs, NO_LOG)
        val held = store.facet(HeldLogs::class.java)
        assumeTrue(held != null) { "Skipped: the ${store.type} store keeps no record of its logs' aggregate types." }
        val firstContext = "tck_" + UUID.randomUUID().toString().replace("-", "").take(CONTEXT_SUFFIX)
        val secondContext = "tck_" + UUID.randomUUID().toString().replace("-", "").take(CONTEXT_SUFFIX)
        val first = AggregateType(firstContext, "first")
        val second = AggregateType(secondContext, "second")
        val untouched = AggregateType(firstContext, "untouched")
        val firstSample = sampleOf(StorePort.LOG, first, claims = !requestKeySpansType)
        val secondSample = sampleOf(StorePort.LOG, second, claims = !requestKeySpansType)
        firstSample.start(store)
        secondSample.start(store)
        firstSample.write(store)
        secondSample.write(store)
        checkNotNull(held).types().assert().contains(first, second).doesNotContain(untouched)
        if (store.durable) {
            openStore().use { reader ->
                checkNotNull(reader.facet(HeldLogs::class.java)).types().assert()
                    .contains(first, second).doesNotContain(untouched)
            }
        }
    }

    @Test
    fun `a store that can say what its logs hold should find an aggregate of a type outside a tenant`(): Unit =
        runBlocking { HeldLogsCases.outside(store) { openStore() } }

    @Nested
    inner class Log : EventLogSpec() {
        @BeforeEach
        fun holdsLogs() = assumeHolds(Store::holdsLogs, NO_LOG)

        override fun createLog(context: String, partitions: Int): EventLog =
            logPort { it.log(context, partitions) }

        /** The context of the last snapshots [createSnapshots] opened, whose reads with the log's tails the store offers. */
        private var snapshotsContext: String? = null

        override fun createSnapshots(context: String): SnapshotStore? =
            store.takeIf { it.holdsLogs && it.holdsSnapshots }?.let {
                snapshotsContext = context
                it.snapshots(context).also { _ -> it.createSchemas() }
            }

        override fun snapshotTailsOf(log: EventLog, snapshots: SnapshotStore): SnapshotTailReader? =
            snapshotsContext?.let { context -> store.openedLog(context)?.let { store.snapshotTails(context) } }

        override fun refused(stream: EventStreamRecord): EventStreamRecord? = this@StoreTck.refused(stream)

        /**
         * A test opens one store, whose log of a context is one node: the cases of several nodes, and of writes held
         * or failed by a hook, run in the backend's own [EventLogSpec], which reaches its store's driver.
         */
        override val opensOneStorePerContext: Boolean = false

        override val requestKeySpansType: Boolean get() = this@StoreTck.requestKeySpansType

        override fun holdingLog(context: String, partitions: Int, hold: () -> Unit): EventLog? = null

        override fun unwritableType(context: String, partitions: Int, unwritable: AggregateType): EventLog? = null

        override fun failingReadAfterWrite(context: String, partitions: Int): EventLog? = null

        override fun losingAnswer(context: String, partitions: Int, lost: () -> Unit): EventLog? = null

        override fun disconnectingWrite(
            context: String,
            partitions: Int,
            disconnected: () -> Unit,
        ): EventLog? = null

        override suspend fun removeEntry(log: EventLog, entry: LogEntry): Boolean = false
    }

    @Nested
    inner class Snapshots : SnapshotStoreSpec() {
        @BeforeEach
        fun holdsSnapshots() = assumeHolds(Store::holdsSnapshots, NO_SNAPSHOTS)

        override fun createStore(context: String): SnapshotStore =
            port(store, Store::holdsSnapshots, NO_SNAPSHOTS) { it.snapshots(context) }
    }

    @Nested
    inner class Timers : TimerStoreSpec() {
        @BeforeEach
        fun holdsLogs() = assumeHolds(Store::holdsLogs, NO_LOG)

        /** A context of its own: the due read takes every aggregate type of the context. */
        override val context: String = "tck_" + UUID.randomUUID().toString().replace("-", "").take(CONTEXT_SUFFIX)

        override fun createStore(): TimerStore = logPort { it.timers(context, logPartitions) }
    }

    @Nested
    inner class Checkpoints : CheckpointStoreSpec() {
        @BeforeEach
        fun holdsLogs() = assumeHolds(Store::holdsLogs, NO_LOG)

        override fun createStore(): CheckpointStore = logPort { it.checkpoints }
    }

    @Nested
    inner class Leases : LeaseStoreSpec() {
        @BeforeEach
        fun holdsLogs() = assumeHolds(Store::holdsLogs, NO_LOG)

        override fun createStore(clock: Clock): LeaseStore = logPort(openStore(clock)) { it.leases }
    }

    @Nested
    inner class Ledger : FailureLedgerSpec() {
        @BeforeEach
        fun holdsLogs() = assumeHolds(Store::holdsLogs, NO_LOG)

        override fun createLedger(): FailureLedger = logPort { it.ledger }
    }

    @Nested
    inner class LedgerContexts : FailureLedgerContextsSpec() {
        @BeforeEach
        fun holdsLogs() = assumeHolds(Store::holdsLogs, NO_LOG)

        override fun createLedger(): FailureLedger = logPort { it.ledger }
    }

    @Nested
    inner class LedgerParkings : FailureLedgerParkingSpec() {
        @BeforeEach
        fun holdsLogs() = assumeHolds(Store::holdsLogs, NO_LOG)

        override fun createLedger(): FailureLedger = logPort { it.ledger }
    }

    @Nested
    inner class Reservations : ReservationStoreSpec() {
        @BeforeEach
        fun holdsLogs() = assumeHolds(Store::holdsLogs, NO_LOG)

        override fun createStore(): ReservationStore = logPort { it.reservations }
    }

    @Nested
    inner class ReservationHolds : ReservationHoldsSpec() {
        @BeforeEach
        fun holdsLogs() = assumeHolds(Store::holdsLogs, NO_LOG)

        override fun createStore(): ReservationStore = logPort { it.reservations }

        override fun createLog(context: String, partitions: Int): EventLog = logPort { it.log(context, partitions) }
    }

    /**
     * The sample of [port], in [context], the test's own; skips the test when the store does not hold the port, and
     * when it is not [durable][Store.durable]: it keeps nothing for another store to read.
     */
    private fun sample(
        port: StorePort,
        context: String = "tck_" + UUID.randomUUID().toString().replace("-", "").take(CONTEXT_SUFFIX),
        name: String = "kept",
    ): StoreSample {
        // A log whose request key is narrower than the type must claim a creation (EventLog.claimCreation).
        val sample = sampleOf(port, AggregateType(context, name), claims = !requestKeySpansType)
        assumeTrue(sample.heldBy(store)) { "Skipped: the ${store.type} store holds no $port." }
        assumeTrue(store.durable) { "Skipped: the ${store.type} store is not durable." }
        return sample
    }

    /**
     * The first rule of a [Store]: what a call wrote is there once it returned, whatever becomes of the instance that
     * wrote it. Each case writes through one store and reads through another over the same storage, first while the
     * writer is still open, so that a store that writes only as it closes fails, and again, through a third, once both
     * are closed. A store that is not [durable][Store.durable] is exempt.
     */
    @Nested
    inner class Durability {
        @Test
        fun `a log keeps its streams, voids and creation claims for another store, its own open or closed`() =
            kept(StorePort.LOG)

        @Test
        fun `snapshots are kept for another store, their own open or closed`() = kept(StorePort.SNAPSHOTS)

        @Test
        fun `timers are kept for another store, their own open or closed`() = kept(StorePort.TIMERS)

        @Test
        fun `checkpoints are kept for another store, their own open or closed`() = kept(StorePort.CHECKPOINTS)

        @Test
        fun `leases are kept for another store, their own open or closed`() = kept(StorePort.LEASES)

        @Test
        fun `parked aggregates are kept for another store, their own open or closed`() = kept(StorePort.LEDGER)

        @Test
        fun `reservations are kept for another store, their own open or closed`() = kept(StorePort.RESERVATIONS)

        private fun kept(port: StorePort): Unit = runBlocking {
            val sample = sample(port)
            openStore().use { writer ->
                sample.start(writer)
                sample.write(writer)
                readByAnother(sample)
            }
            readByAnother(sample)
        }

        private suspend fun readByAnother(sample: StoreSample) = openStore().use { reader ->
            sample.start(reader)
            sample.assertKept(reader)
        }
    }

    /**
     * A structure in a format this version does not read is refused, naming it, under every [Ddl], as the store starts
     * or at whatever first reaches it: read on, it would be read wrong. A store under `ddl: none` creates and validates
     * nothing, and still reads no format it does not know. A store that is not [durable][Store.durable] holds nothing
     * another version wrote, and is exempt.
     */
    @Nested
    inner class Formats {
        @Test
        fun `a log in a later format is refused under every ddl`() = refused(StorePort.LOG)

        @Test
        fun `snapshots in a later format are refused under every ddl`() = refused(StorePort.SNAPSHOTS)

        @Test
        fun `timers in a later format are refused under every ddl`() = refused(StorePort.TIMERS)

        @Test
        fun `checkpoints in a later format are refused under every ddl`() = refused(StorePort.CHECKPOINTS)

        @Test
        fun `leases in a later format are refused under every ddl`() = refused(StorePort.LEASES)

        @Test
        fun `a ledger in a later format is refused under every ddl`() = refused(StorePort.LEDGER)

        @Test
        fun `reservations in a later format are refused under every ddl`() = refused(StorePort.RESERVATIONS)

        @Test
        fun `a partition is not read on over a type's log another node made in a later format since the start`() =
            refusedSinceStart(StorePort.LOG)

        @Test
        fun `the due and parked reads refuse a type's timers another node made in a later format since the start`() =
            refusedSinceStart(StorePort.TIMERS)

        /** Each use of [port], the first of a store of its own, is refused, unless the store's start already is. */
        private fun refused(port: StorePort): Unit = runBlocking {
            val sample = sample(port)
            openStore(ddl = Ddl.AUTO).use {
                sample.start(it)
                sample.write(it)
            }
            // In its own format every use answers, under every ddl: what is refused below is refused for the format.
            Ddl.entries.forEach { ddl ->
                openStore(ddl = ddl).use { store ->
                    sample.start(store)
                    sample.uses.forEach { it.call(store) }
                }
            }
            inLaterFormat(sample) { later ->
                for (ddl in Ddl.entries) {
                    for (use in sample.uses) {
                        openStore(ddl = ddl).use { store ->
                            val atStart = failureOf { sample.start(store) }
                            if (atStart == null) {
                                later.assertRefuses(use, store, ddl)
                            } else {
                                later.assertNamedBy(atStart, "The start under ddl $ddl")
                            }
                        }
                    }
                }
            }
        }

        /** Each read of a partition by a store that has read it before the type was there is refused. */
        private fun refusedSinceStart(port: StorePort): Unit = runBlocking {
            val sample = sample(port)
            val earlier = sample(port, sample.type.context, "earlier")
            val writer = openStore(ddl = Ddl.AUTO)
            earlier.start(writer)
            earlier.write(writer)
            val started = Ddl.entries.associateWith { ddl ->
                openStore(ddl = ddl).also { store ->
                    earlier.start(store)
                    earlier.uses.filter { it.reach != StoreUse.Reach.TYPE }.forEach { it.call(store) }
                }
            }
            sample.write(writer)
            inLaterFormat(sample) { later ->
                started.forEach { (ddl, store) ->
                    sample.uses.filter { it.reach != StoreUse.Reach.TYPE }
                        .forEach { later.assertRefuses(it, store, ddl) }
                }
            }
        }

        /** Runs [block] while the structure [sample] is written to is recorded in a later format. */
        private suspend fun inLaterFormat(sample: StoreSample, block: suspend (LaterFormat) -> Unit) {
            val later = laterFormat(sample.port, sample.type)
            assumeTrue(later != null) {
                "Skipped: laterFormat is null: the ${store.type} store records no format of its ${sample.port}."
            }
            try {
                block(checkNotNull(later))
            } finally {
                later?.restore()
            }
        }

        /**
         * Asserts that [store] refuses [use], and again when it is asked once more: a refusal leaves nothing behind that
         * lets the next call through. A position the store keeps apart is answered instead, and right.
         */
        private suspend fun LaterFormat.assertRefuses(use: StoreUse, store: Store, ddl: Ddl) = repeat(2) {
            if (use.reach == StoreUse.Reach.POSITION && positionsApart) {
                use.call(store)
            } else {
                assertNamedBy(failureOf { use.call(store) }, "${use.name} under ddl $ddl")
            }
        }

        private fun LaterFormat.assertNamedBy(failure: Throwable?, what: String) {
            failure.assert().describedAs("$what refuses $structure").isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining(structure)
        }

        private suspend fun failureOf(block: suspend () -> Unit): Throwable? = try {
            block()
            null
        } catch (
            @Suppress("TooGenericExceptionCaught") // Whatever it is, the case asserts what it says.
            failure: Exception,
        ) {
            failure
        }
    }

    /** Names each port's tests after the backend's class and the port: `PostgresStoreTck > EventLog`. */
    class PortNames : DisplayNameGenerator.Standard() {
        override fun generateDisplayNameForNestedClass(enclosingInstanceTypes: List<Class<*>>, nestedClass: Class<*>) =
            "${enclosingInstanceTypes.last().simpleName} > ${PORTS[nestedClass.simpleName] ?: nestedClass.simpleName}"
    }

    private companion object {
        const val CONTEXT_SUFFIX = 12
        const val NO_LOG = "holds no log, so no control plane either"
        const val NO_SNAPSHOTS = "holds no snapshots"

        /** The port each nested contract runs, by the nested class's name. */
        val PORTS = mapOf(
            "Log" to "EventLog",
            "Snapshots" to "SnapshotStore",
            "Timers" to "TimerStore",
            "Checkpoints" to "CheckpointStore",
            "Leases" to "LeaseStore",
            "Ledger" to "FailureLedger",
            "Reservations" to "ReservationStore",
        )
    }
}
