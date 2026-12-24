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

package me.ahoo.wow.spi.store

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.Closing
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.SnapshotTailReader
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.timer.TimerStore
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One store instance of the node, `wow.stores.<name>`, as its [StoreProvider] opened it: it opens each
 * context's log, snapshots and timers on their first use, and the checkpoints, leases, failure ledger and reservations
 * the contexts whose stores it holds share, and remembers what creates their schemas ([createSchemas]).
 *
 * A backend subclasses it and opens its ports in the `open*` functions, each returning the port [Opened] with what
 * creates its schema, so that no port is opened without it; the node calls them once each (a context's log once per
 * context), so a port is never opened twice, and runs [createSchemas] when it starts.
 *
 * What a store opens it closes ([close]): each port that holds something of its own (a connection it keeps, say)
 * implements [AutoCloseable], and the store closes it once, in reverse order of opening, then runs [closeStore].
 *
 * **What every port promises.** Each port's own contract stands on these four rules. A store that is not [durable] is
 * exempt from them:
 * 1. A write is durable when the call returns. The one exception: PostgreSQL's snapshots covered by their checkpoint.
 * 2. A read sees every write that returned before it. The one exception: the moment MongoDB changes its primary.
 * 3. The ports of one store are one database with one point of recovery.
 * 4. A write that threw may have been written.
 */
@WowSpi
abstract class Store(val config: StoreConfig) : AutoCloseable {
    private val schemas = CopyOnWriteArrayList<() -> Unit>()
    private val tails = ConcurrentHashMap<String, Optional<SnapshotTailReader>>()
    private val closed = AtomicBoolean()

    /** The ports opened that close ([AutoCloseable]), in the order they were opened; guarded by itself. */
    private val closeables = ArrayList<AutoCloseable>()

    /** How many of [schemas] [createSchemas] ran. */
    private var created = 0
    private val logs = ConcurrentHashMap<String, EventLog>()
    private val snapshotStores = ConcurrentHashMap<String, SnapshotStore>()
    private val timerStores = ConcurrentHashMap<String, TimerStore>()

    /** The store's name, `wow.stores.<name>`. */
    val name: String get() = config.name

    /** The type of its provider, [StoreProvider.type]. */
    val type: String get() = config.type

    /**
     * The database the store writes in, as two stores would share it (a `DataSource`, a client and a database name):
     * two stores whose logs share one would share their partition sequences, so the node refuses them.
     */
    abstract val location: Any

    /**
     * Whether the store outlives the node and is shared by the nodes of the service: `true` for a durable database,
     * which keeps the four rules above, `false` for a store in memory, which is exempt from them, so a node with a log
     * on it serves one node alone and routes its commands locally.
     */
    abstract val durable: Boolean

    /** Whether the store holds logs (with their checkpoints, leases, timers and ledger). */
    open val holdsLogs: Boolean get() = true

    /** Whether the store holds snapshots. */
    open val holdsSnapshots: Boolean get() = true

    /**
     * The facet of [type] the store has, null when it has none: a capability a backend opts into beyond the ports, read
     * by the module that knows the facet's type. The documented facets are [StorePool], the connections the store
     * draws from, and the query side `me.ahoo.wow.query.store.StoreQueries` (`:query`), the snapshot and `events`
     * queries over what the store holds. A facet is a capability, never a way around a port: what a port does, its
     * facet does not do again.
     */
    open fun <F : Any> facet(type: Class<F>): F? = null

    val checkpoints: CheckpointStore by lazy { recorded(openCheckpoints()) }
    val leases: LeaseStore by lazy { recorded(openLeases()) }
    val ledger: FailureLedger by lazy { recorded(openLedger()) }
    val reservations: ReservationStore by lazy { recorded(openReservations()) }

    /** [context]'s log on this store, of [partitions] partitions. */
    fun log(context: String, partitions: Int): EventLog =
        logs.computeIfAbsent(context) { recorded(openLog(it, partitions)) }

    /** [context]'s log on this store, when it was opened. */
    fun openedLog(context: String): EventLog? = logs[context]

    /** [context]'s snapshots on this store. */
    fun snapshots(context: String): SnapshotStore =
        snapshotStores.computeIfAbsent(context) { recorded(openSnapshots(it)) }

    /**
     * [context]'s timers on this store, of a log of [partitions] partitions: a timer's partition is its owner's
     * ([TimerStore]).
     */
    fun timers(context: String, partitions: Int): TimerStore =
        timerStores.computeIfAbsent(context) { recorded(openTimers(it, partitions)) }

    /**
     * The one-round-trip read of [context]'s snapshots with their log's tail, when this store holds both in one
     * database and can read them together; null otherwise. The runtime asks it once [context]'s log and snapshots on
     * this store are open, for the aggregate types whose log and primary snapshots are both here.
     */
    fun snapshotTails(context: String): SnapshotTailReader? {
        check(logs.containsKey(context) && snapshotStores.containsKey(context)) {
            "$this reads $context's snapshots with their tails once its log and snapshots there are open."
        }
        return tails.computeIfAbsent(context) { Optional.ofNullable(openSnapshotTails(it)) }.orElse(null)
    }

    /**
     * Checks that the store answers, as the node's health samples it: a cheap round trip to the database (a pooled
     * connection's validity, a ping), bounded by the caller; it throws when the store does not answer. A store in
     * memory writes `= Unit`.
     */
    abstract suspend fun probe()

    /**
     * Closes the store once nothing reads it any more, which the host that opened it calls once the node and its
     * queries stopped: what it holds of its own, not the resources the host gave it ([StoreConfig.resources]), which
     * their owner closes. Each port it opened that is [AutoCloseable] is closed, in reverse order of opening, then
     * [closeStore] runs, every one even when another fails; the first failure is thrown, the later ones suppressed by
     * it ([Closing]). Closing it again does nothing, and a closed store opens no port.
     */
    final override fun close() {
        val ports = synchronized(closeables) {
            if (!closed.compareAndSet(false, true)) return
            closeables.toList()
        }
        Closing.inReverse(listOf(AutoCloseable(::closeStore)) + ports)
    }

    /** What [close] releases besides its ports, once, after them: nothing by default (a client it built, say). */
    protected open fun closeStore() = Unit

    /**
     * Creates the schemas of what the store opened so far, where they are missing: each port's once, so calling it
     * again only creates those of the ports opened since. The node calls it when it starts; a host may call it
     * earlier, before anything else reads the stores.
     */
    @Synchronized
    fun createSchemas() {
        while (created < schemas.size) {
            schemas[created]()
            created++
        }
    }

    /**
     * [opened]'s port, remembering what creates its schema ([createSchemas] runs it) and, when it closes, that [close]
     * closes it. Any port opened once the store is closed is refused (and closed at once when [AutoCloseable]), and
     * its schema is not registered (#7932).
     */
    private fun <P : Any> recorded(opened: Opened<P>): P {
        val port = opened.port
        val open = synchronized(closeables) {
            if (closed.get()) {
                false
            } else {
                if (port is AutoCloseable) {
                    closeables.add(port)
                }
                true
            }
        }
        if (!open) {
            val refused = IllegalStateException("$this is closed: it opens no port.")
            if (port is AutoCloseable) {
                Closing.onFailure(listOf(port)) { throw refused }
            }
            throw refused
        }
        opened.schema?.let { schemas += it }
        return port
    }

    protected abstract fun openCheckpoints(): Opened<CheckpointStore>

    protected abstract fun openLeases(): Opened<LeaseStore>

    protected abstract fun openLedger(): Opened<FailureLedger>

    protected abstract fun openReservations(): Opened<ReservationStore>

    protected abstract fun openLog(context: String, partitions: Int): Opened<EventLog>

    protected abstract fun openSnapshots(context: String): Opened<SnapshotStore>

    protected abstract fun openTimers(context: String, partitions: Int): Opened<TimerStore>

    /**
     * The one-round-trip read of [context]'s snapshots with its log's tail ([snapshotTails]), whose log and snapshots
     * this store opened: none by default.
     */
    protected open fun openSnapshotTails(context: String): SnapshotTailReader? = null

    override fun toString(): String = "$name ($type)"
}

/**
 * A port a [Store] opened, with what creates its schema where it is missing ([schema]; null when the port has none,
 * as a store in memory), which the store runs when the node starts ([Store.createSchemas]).
 */
@WowSpi
class Opened<out P : Any> @InternalWowApi constructor(val port: P, val schema: (() -> Unit)?) {
    override fun toString(): String = "Opened($port)"

    companion object {
        /** [port], whose schema [schema] creates. */
        @JvmStatic
        fun <P : Any> of(port: P, schema: () -> Unit): Opened<P> = Opened(port, schema)

        /** [port], which has no schema. */
        @JvmStatic
        fun <P : Any> of(port: P): Opened<P> = Opened(port, null)
    }
}

/** The facet of type [F] this store has ([Store.facet]), null when it has none. */
@WowSpi
inline fun <reified F : Any> Store.facet(): F? = facet(F::class.java)
