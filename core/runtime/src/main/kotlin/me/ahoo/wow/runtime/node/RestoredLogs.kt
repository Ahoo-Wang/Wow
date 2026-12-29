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

package me.ahoo.wow.runtime.node

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.runtime.sink.LostHistoryException
import me.ahoo.wow.runtime.snapshot.SnapshotAudit
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore

/**
 * What a node checks before it starts or is activated, before its gateway opens or any context joins: that no log was
 * restored to an earlier point than what is kept beside it.
 */
internal object RestoredLogs {
    /**
     * Refuses the start when a context's log group has no checkpoint under this service while another service holds
     * checkpoints under the same group name (#10697), when a registered subscription's checkpoint is past its log's
     * head (#8764), when what a sink of its [subscriptions], by context, wrote comes from a commit its log no longer
     * holds (#10449), or when a snapshot store that serves [me.ahoo.wow.spi.snapshot.SnapshotRebuildStore.newest]
     * holds a snapshot the event log no longer holds or disagrees with, or one apart from its log holds any while the
     * log is empty (#10329): every affected target named, for the operator to clear in one stop.
     *
     * A snapshot table of which this cannot tell does not refuse it: a store apart from its log that cannot name its
     * newest snapshot without a scan, and one that does not answer. The context's [SnapshotAudit] has them planned
     * before this returns, so before a query is answered from them, and checks them once the node works.
     */
    suspend fun requireNoneBehind(subscriptions: Map<ContextNode, List<Subscription>>) {
        subscriptions.keys.forEach { context -> context.logGroups.forEach { it.subscriptions.checkCheckpoints() } }
        val histories = subscriptions.values.flatten().mapNotNull { it.externalSink?.history }
        // Destinations away answer after their client's timeout: sinks and snapshot stores are asked together.
        val (lost, checks) = coroutineScope {
            val lostDeferred = histories.map { async { it.lost() } }
            val checksDeferred = subscriptions.keys.map { context -> async { context to checkSnapshots(context) } }
            lostDeferred.awaitAll().flatten() to checksDeferred.awaitAll()
        }
        val sinkFailure = lost.takeIf { it.isNotEmpty() }?.let {
            LostHistoryException.of(it).also { refused -> logger.error { refused.message } }
        }
        val ahead = checks.flatMap { it.second }.filterIsInstance<SnapshotCheck.Ahead>().map { it.snapshot }
        val snapshotFailure = ahead.takeIf { it.isNotEmpty() }?.let {
            SnapshotsAheadException.of(it).also { refused -> logger.error { refused.message } }
        }
        if (sinkFailure != null) {
            snapshotFailure?.let(sinkFailure::addSuppressed)
            throw sinkFailure
        }
        if (snapshotFailure != null) {
            throw snapshotFailure
        }
        checks.forEach { (context, found) ->
            val untold = found.filterIsInstance<SnapshotCheck.Untold>()
            context.snapshotMaintenance?.audit?.plan(untold.associate { (it.store to it.type) to it.step })
        }
    }

    private suspend fun checkSnapshots(context: ContextNode): List<SnapshotCheck> = coroutineScope {
        val targets = context.snapshotMaintenance?.targets ?: context.backends.snapshots
            ?: return@coroutineScope emptyList()
        val types = context.snapshotMaintenance?.types ?: context.models.mapTo(LinkedHashSet()) { it.type }
        val groups = context.logGroups.map { group -> group.types to CheckedLog(group.store, group.log) }
        val default = CheckedLog(context.backends.store, context.backends.log)
        targets.storesOf(types).flatMap { (store, storeTypes) ->
            storeTypes.map { type ->
                val log = groups.firstOrNull { (served) -> type in served }?.second ?: default
                async { checkSnapshot(context, targets, store, type, log) }
            }
        }.awaitAll()
    }

    private suspend fun checkSnapshot(
        context: ContextNode,
        targets: SnapshotTargets,
        storeName: String,
        type: AggregateType,
        log: CheckedLog,
    ): SnapshotCheck {
        val store = targets.stores.getValue(storeName)
        val newest = try {
            store.rebuilds.newest(type)
        } catch (unavailable: StorageUnavailableException) {
            return deferred(storeName, type, unavailable, SnapshotAudit.Step.RetryNewest(log.cutoff()))
        }
        return when (newest) {
            SnapshotNewest.None -> SnapshotCheck.Passed
            SnapshotNewest.Unsupported ->
                if (isApart(context, targets, storeName, type, log)) {
                    checkUnnamed(targets, storeName, type, log)
                } else {
                    SnapshotCheck.Passed
                }

            is SnapshotNewest.Found -> {
                val snapshot = newest.snapshot
                val stream = log.log.read(snapshot.ref, snapshot.version, snapshot.version).firstOrNull()
                if (stream != null && context.kernel.snapshotMatches(snapshot, stream)) {
                    SnapshotCheck.Passed
                } else {
                    SnapshotCheck.Ahead(aheadOf(targets, storeName, type, snapshot, log.isEmpty()))
                }
            }
        }
    }

    /**
     * Checks a store apart from its log that cannot name its newest snapshot: any it holds beside an empty log refuses
     * the start, which a log wiped, or a URL of another database, would else let every aggregate be read from; beside
     * one that holds commits, the audit looks for those of later ones.
     */
    private suspend fun checkUnnamed(
        targets: SnapshotTargets,
        storeName: String,
        type: AggregateType,
        log: CheckedLog,
    ): SnapshotCheck {
        val scan = SnapshotAudit.Step.ScanAfter(log.cutoff())
        if (!log.isEmpty()) return SnapshotCheck.Unscanned(storeName, type, scan)
        val held = try {
            anyOf(targets.stores.getValue(storeName), type)
        } catch (unavailable: StorageUnavailableException) {
            return deferred(storeName, type, unavailable, scan)
        }
        if (held == null) return SnapshotCheck.Passed
        return SnapshotCheck.Ahead(aheadOf(targets, storeName, type, held, emptyLog = true))
    }

    /**
     * Whether [storeName]'s snapshots of [type] are on another database than their log ([ContextBackends.isApart]): where
     * no configuration tells, by what [targets] tells, or by a name other than the log store's.
     */
    private fun isApart(
        context: ContextNode,
        targets: SnapshotTargets,
        storeName: String,
        type: AggregateType,
        log: CheckedLog,
    ): Boolean = context.backends.isApart(storeName, type)
        ?: (targets.isApart(storeName, type) || storeName != log.store)

    /** One snapshot of [type] that [store] holds, by one read of a key and one of its row; null when it holds none. */
    private suspend fun anyOf(store: SnapshotStore, type: AggregateType): SnapshotRecord? =
        store.rebuilds.committedAfter(type, Long.MIN_VALUE, limit = 1).firstOrNull()?.let { store.load(it) }

    /** What is left to the audit's [step], since the store failed with [unavailable]. */
    private fun deferred(
        store: String,
        type: AggregateType,
        unavailable: StorageUnavailableException,
        step: SnapshotAudit.Step,
    ): SnapshotCheck = SnapshotCheck.Deferred(store, type, step, unavailable.javaClass.name).also {
        logger.warn {
            "The snapshots of $type in store $store cannot be checked against the event log now (${it.error}), so " +
                "whether the store holds a history the log no longer has is not known. That alone does not stop the " +
                "node: it checks them in the background once the store answers, and queries of them answer that " +
                "their freshness is unknown until then."
        }
    }

    private suspend fun aheadOf(
        targets: SnapshotTargets,
        storeName: String,
        type: AggregateType,
        snapshot: SnapshotRecord,
        emptyLog: Boolean,
    ): AheadSnapshot {
        val configured = targets.generationOf(storeName, type)
        val recorded = recordedGeneration(targets.stores.getValue(storeName), type)
        return AheadSnapshot(
            store = storeName,
            type = type,
            snapshot = snapshot,
            copy = targets.placementOf(type).isCopy(storeName),
            generation = maxOf(configured, (recorded as? RecordedGeneration.Known)?.generation ?: configured),
            generationError = (recorded as? RecordedGeneration.Unknown)?.error,
            emptyLog = emptyLog,
        )
    }

    private suspend fun recordedGeneration(store: SnapshotStore, type: AggregateType): RecordedGeneration = try {
        RecordedGeneration.Known(store.rebuilds.table(type)?.generation)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // The refusal says that it could not be read.
        failure: Exception,
    ) {
        Fatals.fatalIn(failure)?.let { throw it }
        RecordedGeneration.Unknown(failure.javaClass.name)
    }

    private val logger = KotlinLogging.logger(ServiceNode::class.java.name)
}

/** What the start found of the snapshots of one aggregate type in one store. */
private sealed interface SnapshotCheck {
    /** They go with the log, as far as the store can tell, or are on its database. */
    data object Passed : SnapshotCheck

    /** One of them does not, and refuses the start. */
    class Ahead(val snapshot: AheadSnapshot) : SnapshotCheck

    /** Whether they do is not known: the audit goes on with [step]. */
    sealed interface Untold : SnapshotCheck {
        val store: String
        val type: AggregateType
        val step: SnapshotAudit.Step
    }

    /** The store tells only by a scan, which the start does not wait for. */
    class Unscanned(
        override val store: String,
        override val type: AggregateType,
        override val step: SnapshotAudit.Step,
    ) : Untold

    /** The store did not answer, failing with an [error] of that class (its full name). */
    class Deferred(
        override val store: String,
        override val type: AggregateType,
        override val step: SnapshotAudit.Step,
        val error: String,
    ) : Untold
}

/** The generation a snapshot table's record holds, for the refusal to name the one above it. */
private sealed interface RecordedGeneration {
    /** The record's [generation]; null when there is no record. */
    class Known(val generation: Int?) : RecordedGeneration

    /** The record could not be read, failing with an [error] of that class (its full name): nothing else of it is told. */
    class Unknown(val error: String) : RecordedGeneration
}

/**
 * The [log] of one log group, on the store named [store], as one start reads it: its newest commit's time is read once,
 * by the first snapshot table that needs it.
 */
private class CheckedLog(val store: String, val log: EventLog) {
    private val lock = Mutex()
    private var read = false
    private var newest: Long? = null

    /** Whether no partition of the log holds a commit. */
    suspend fun isEmpty(): Boolean = newestCommitTime() == null

    /**
     * The time after which a snapshot's commit is not known to be in the log: [AUDIT_CUTOFF_MARGIN_MS] before the log's
     * newest commit, or before any time when the log is empty. A commit's time is read as its attempt opens, before it
     * decides and appends: one lost to a restore may be of an earlier time than one the log kept.
     */
    suspend fun cutoff(): Long {
        val newest = newestCommitTime() ?: return Long.MIN_VALUE
        return maxOf(newest, Long.MIN_VALUE + AUDIT_CUTOFF_MARGIN_MS) - AUDIT_CUTOFF_MARGIN_MS
    }

    /** The newest time among the last commits of the log's partitions; null when it is empty. */
    private suspend fun newestCommitTime(): Long? = lock.withLock {
        if (!read) {
            newest = log.heads((0 until log.partitions).toList()).entries
                .mapNotNull { (partition, head) -> head?.let { commitTimeAt(partition, it) } }
                .maxOrNull()
            read = true
        }
        newest
    }

    private suspend fun commitTimeAt(partition: Int, head: Long): Long =
        log.tail(partition, (head - 1L).takeIf { it > 0L }).first().stream.commitTime
}

/**
 * How long an attempt may take from the reading of its commit's time to its append for its snapshot to be found once the
 * log lost it ([CheckedLog.cutoff]); one that takes longer may be missed. Each start checks this much of the log's end
 * again.
 */
private const val AUDIT_CUTOFF_MARGIN_MS = 60_000L

/** A snapshot store target whose newest snapshot disagrees with or is absent from its event log (#10329). */
internal data class AheadSnapshot(
    val store: String,
    val type: AggregateType,
    val snapshot: SnapshotRecord,
    val copy: Boolean,
    val generation: Int,
    /** The class of what failed the read of the table's recorded generation, when [generation] is the configured one alone. */
    val generationError: String? = null,
    /** Whether the log holds no commit at all: it may be another database than the one the service wrote to. */
    val emptyLog: Boolean = false,
) {
    val generationKey: String
        get() = "wow.aggregates.[$type]." + if (copy) "query.snapshot.generation" else "snapshot.generation"
}

/**
 * One or more snapshot stores hold snapshots the event log does not hold or disagrees with: the log was restored to an
 * earlier point while the snapshot store kept later or diverged commits, or another deployment writes to the same
 * store (#10329).
 */
internal class SnapshotsAheadException private constructor(message: String) : IllegalStateException(message) {
    companion object {
        fun of(ahead: List<AheadSnapshot>): SnapshotsAheadException {
            val ordered = ahead.sortedWith(compareBy({ it.store }, { it.type.context }, { it.type.name }))
            val listed = ordered.joinToString("; ") {
                "${it.store} (${it.type}) holds ${it.snapshot.ref}@${it.snapshot.version} " +
                    "(lastEventTime=${it.snapshot.lastEventTime})"
            }
            val steps = ordered.joinToString("; ") {
                "for ${it.store} (${it.type}), delete its snapshot table or index (for Elasticsearch, the concrete " +
                    "index behind its alias) and raise ${raised(it)}"
            }
            return SnapshotsAheadException(
                "One or more snapshot stores hold commits the event log does not hold or disagrees with: $listed. " +
                    "Either the log was restored to an earlier point without clearing them, or another deployment " +
                    "writes to the same store. ${checkFirst(ordered)}$steps. Raising the generation alone keeps the " +
                    "rows the log no longer holds.",
            )
        }

        /** What to look at before anything is deleted when a log is empty: a wrong URL looks the same as a lost log. */
        private fun checkFirst(ahead: List<AheadSnapshot>): String {
            val types = ahead.filter { it.emptyLog }.map { it.type }.distinct()
            if (types.isEmpty()) return ""
            return "The event log of ${types.joinToString()} is empty: before you delete any snapshot table or index, " +
                "verify the log store's configuration, that wow.log.store or the type's own " +
                "wow.aggregates.[<context>.<aggregate>].log.store names the right store, and that its URL is of the " +
                "database that holds the log. Only when the log is meant to be empty: "
        }

        /** The generation key to raise and what to raise it to, or above, when the recorded one could not be read. */
        private fun raised(ahead: AheadSnapshot): String = with(ahead) {
            if (generationError == null) {
                "$generationKey from $generation to ${generation + 1}"
            } else {
                "$generationKey above both the configured $generation and any higher generation its table's record " +
                    "holds, which could not be read ($generationError)"
            }
        }
    }
}
