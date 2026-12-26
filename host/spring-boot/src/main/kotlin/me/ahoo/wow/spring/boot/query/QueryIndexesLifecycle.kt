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

package me.ahoo.wow.spring.boot.query

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.http.ops.QueryIndexDrop
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.query.store.StoreQueryIndexes
import me.ahoo.wow.runtime.health.ComponentHealth
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.node.BackendsLifecycle
import me.ahoo.wow.spring.boot.node.WowLifecycles
import org.springframework.context.SmartLifecycle
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The query indexes of every aggregate type in [types] (and of the logs of [eventTypes]), planned at startup after the
 * backends' schemas exist ([BackendsLifecycle]) and before the node starts: each aggregate's storage is prepared, its
 * query model compiled from [catalog], and its Manifest's `x-wow-index` planned. A key the model cannot index fails
 * the start.
 *
 * What a store does with its plan is its `ddl`'s (`wow.stores.<store>.ddl`, else `wow.ddl`):
 *
 * - **`validate`**: the start reads what stands and refuses a planned index that is missing or invalid, since a query
 *   it would serve scans the whole collection: `validate` creates none.
 * - **`auto`**: the builds leave the start path. The start reads what stands; whatever is missing, invalid or building
 *   is built by one worker in the node's background ([launch]: the node's `launchWorker`), which asks again with a
 *   backoff until every planned index
 *   stands, then ends. Until then the node is not ready ([readiness]); its old pods keep serving meanwhile. A build a
 *   store refuses (an index of the same specification with other options, on MongoDB) or fails is logged once per
 *   distinct message, kept in the readiness' detail, and asked again, so the operator's fix is taken without a restart.
 * - **`none`**: nothing.
 *
 * A managed index the plan no longer names is never a reason to be not ready: the start names it in its log, the
 * readiness' detail counts it, and the operator drops it ([drop], the operator's route) once no node of an earlier
 * version of the application runs.
 */
@InternalWowApi
class QueryIndexesLifecycle(
    private val manifest: Manifest,
    private val types: List<AggregateType>,
    private val backend: SnapshotQueryBackend,
    private val catalog: QuerySchemaCatalog,
    /** The `events` query backend, whose logs' access attributes are indexed for the types in [eventTypes]. */
    private val events: EventQueryBackend,
    private val eventTypes: List<AggregateType>,
    /** Runs the builds' worker in the node's background, named, until it is done or the node stops. */
    private val launch: (loop: String, round: suspend () -> Boolean) -> Job,
    /** The key of the `ddl` that applies to a store, by the store's name: `wow.ddl` unless the store sets its own. */
    private val ddlKeyOf: (store: String) -> String = { DDL },
) : SmartLifecycle {
    @Volatile
    private var running = false

    @Volatile
    private var targets: List<Target> = emptyList()

    @Volatile
    private var worker: Job? = null

    /**
     * Whether the host builds and drops query indexes on this node: an aggregate type it serves is on a store that
     * manages them under `auto`. Read from the configuration alone, it calls no store.
     */
    val manages: Boolean
        get() = types.any { backend.routeOf(it)?.buildsIndexes == true } ||
            eventTypes.any { events.routeOf(it)?.buildsIndexes == true }

    /** What stands of each aggregate type's snapshot indexes, as last read or built. */
    val reports: Map<AggregateType, QueryIndexReport>
        get() = targets.filterNot { it.log }.associate { it.type to it.report }

    /** What stands of the indexes of each aggregate type's log, as last read or built. */
    val eventReports: Map<AggregateType, QueryIndexReport>
        get() = targets.filter { it.log }.associate { it.type to it.report }

    override fun start() {
        targets = snapshotTargets() + logTargets()
        refuseUnmanaged(targets.filter { it.ddl.checks && !it.ddl.creates })
        val building = targets.filter { it.ddl.creates }
        building.forEach { it.report = it.inspect() }
        targets.filter { it.report.unplanned.isNotEmpty() }.forEach { target ->
            logger.info {
                "The query indexes ${target.report.unplanned} of ${target.label} are no longer planned: drop them " +
                    "through the operator's route once no node of an earlier version of the application runs."
            }
        }
        if (building.any { !it.settled }) {
            var backoff = BACKOFF
            worker = launch(WORKER) {
                val more = build(building)
                if (more) {
                    delay(backoff)
                    backoff = minOf(backoff * 2, BACKOFF_MAX)
                }
                more
            }
        }
        running = true
    }

    /**
     * One round of the worker over [building]: builds what is not settled, each failure answered and kept. Whether a
     * round is due again.
     */
    private suspend fun build(building: List<Target>): Boolean {
        building.filterNot { it.settled }.forEach { target ->
            try {
                val report = runInterruptible(VirtualThreads.dispatcher) { target.manage() }
                target.report = report
                target.failure = null
                if (report.created.isNotEmpty()) {
                    logger.info { "Created the query indexes ${report.created} of ${target.label}." }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
                refused(target, failure)
            }
        }
        val more = building.any { !it.settled }
        if (!more) {
            logger.info { "Every planned query index stands: the node is ready as far as its indexes go." }
        }
        return more
    }

    /** Keeps [failure] of [target]'s build, logged once per distinct message: the worker asks again. */
    private fun refused(target: Target, failure: Exception) {
        val message = failure.message ?: failure.javaClass.name
        if (message != target.failureMessage) {
            logger.error(failure) {
                "The query indexes of ${target.label} could not be built: $message. The node stays not ready, and the " +
                    "build is asked again."
            }
        }
        target.failureMessage = message
        target.failure = failure.javaClass.name
    }

    /**
     * The node's readiness as far as its query indexes go: `DOWN` while a planned index is missing, invalid or
     * building, or its build is refused; its detail, by aggregate type, what is so, and the managed indexes no longer
     * planned, which never make it `DOWN`. It reads what the worker last recorded and calls no store.
     */
    fun readiness(): ComponentHealth {
        val current = targets.filter { it.ddl.creates }
        val details = linkedMapOf<String, Any?>()
        current.filter { !it.settled || it.report.unplanned.isNotEmpty() }.forEach { target ->
            details[target.label] = target.detail()
        }
        details[UNPLANNED] = current.sumOf { it.report.unplanned.size }
        return ComponentHealth(
            READINESS,
            if (current.any { !it.settled }) HealthStatus.DOWN else HealthStatus.UP,
            details
        )
    }

    /**
     * Drops [type]'s managed indexes its plans (its snapshots' and its log's) no longer name, once every planned one
     * stands, read again now; null when the host manages no index of [type] under `auto`. It judges by what it reads,
     * not by a refusal the worker keeps: a store repaired since that refusal drops at once, before the worker's next
     * round. The readiness reads what this call read.
     */
    fun drop(type: AggregateType): QueryIndexDrop? {
        val mine = targets.filter { it.type == type && it.ddl.creates }.takeIf { it.isNotEmpty() } ?: return null
        mine.forEach { it.report = it.inspect() }
        val unsettled = mine.filterNot { it.stands }
        if (unsettled.isNotEmpty()) {
            return QueryIndexDrop.Unsettled(
                unsettled.flatMap { it.report.missing },
                unsettled.flatMap { it.report.invalid },
                unsettled.flatMap { target -> target.report.building.map { it.name } },
            )
        }
        val dropped = mine.flatMap { it.drop() }
        if (dropped.isNotEmpty()) {
            logger.info { "Dropped the query indexes $dropped of $type, which its plans no longer name." }
        }
        mine.forEach { it.report = it.inspect() }
        return QueryIndexDrop.Dropped(dropped)
    }

    private fun snapshotTargets(): List<Target> = types.mapNotNull { type ->
        val route = backend.routeOf(type) ?: return@mapNotNull null
        val declarations = QueryIndexDeclaration.of(manifest, type.context, type.name) +
            QueryIndexDeclaration.accessOf(manifest, type.context, type.name)
        // Always plan snapshot declarations even when indexes == null so invalid @QueryIndex keys still refuse startup.
        target(QueryModelRef.Snapshot(type), route, declarations)
    }

    private fun logTargets(): List<Target> = eventTypes.mapNotNull { type ->
        val route = events.routeOf(type) ?: return@mapNotNull null
        // Skip unindexed event stores (e.g., Sink-backed indices or memory) before compiling any log index plan.
        if (route.queries.indexes == null || route.queries.binding(type) == null) return@mapNotNull null
        val declarations = QueryIndexDeclaration.accessOf(manifest, type.context, type.name) +
            QueryIndexDeclaration.BUILT_IN_ACCESS
        target(QueryModelRef.Events(type), route, declarations)
    }

    private fun target(
        ref: QueryModelRef,
        route: StoreQueryRoute,
        declarations: List<QueryIndexDeclaration>,
    ): Target? {
        val type = checkNotNull(ref.aggregate)
        val indexes = route.queries.indexes
        indexes?.prepare(type)
        val plan = QueryIndexPlan.of(runBlocking { catalog.schema(ref) }, declarations)
        return indexes?.let { Target(type, ref is QueryModelRef.Events, it, plan, route) }
    }

    /** Refuses the start when [validating], the plans `validate` checks, leave a planned index missing or invalid. */
    private fun refuseUnmanaged(validating: List<Target>) {
        val unmanaged = validating.mapNotNull { target ->
            target.report = target.manage()
            (target.report.missing + target.report.invalid).distinct().takeIf { it.isNotEmpty() }?.let { target to it }
        }
        if (unmanaged.isEmpty()) {
            return
        }
        val key = ddlKeyOf(unmanaged.first().first.store)
        throw WowConfigurationException(
            key,
            Ddl.VALIDATE.name.lowercase(),
            "The query indexes ${unmanaged.joinToString { (target, names) -> "$names of ${target.label}" }} are " +
                "missing or invalid, and $key=validate creates none.",
            "Create them (a run with $key=auto creates them), or drop their x-wow-index declarations.",
        )
    }

    override fun stop() {
        worker?.cancel()
        running = false
    }

    override fun isRunning(): Boolean = running

    override fun getPhase(): Int = WowLifecycles.QUERY_INDEXES_PHASE

    /** One aggregate type's plan on its snapshots or, [log], its log, on the store [route] names. */
    private class Target(
        val type: AggregateType,
        val log: Boolean,
        private val indexes: StoreQueryIndexes,
        val plan: QueryIndexPlan,
        private val route: StoreQueryRoute,
    ) {
        val ddl: Ddl get() = route.ddl
        val store: String get() = route.store

        /** What stands, as last read or built. */
        @Volatile
        var report: QueryIndexReport = QueryIndexReport.NONE

        /** Exception class name of the last failed build for readiness details (never a raw store message), or null. */
        @Volatile
        var failure: String? = null

        /** Last logged failure message for log deduplication only; never exposed in readiness details. */
        @Volatile
        var failureMessage: String? = null

        val label: String get() = if (log) "the log of $type" else "$type"

        /** Whether every planned index stands, as last read or built: nothing is left missing, invalid or building. */
        val stands: Boolean
            get() = report.building.isEmpty() && (report.missing + report.invalid).all { it in report.created }

        /** Whether every planned index [stands] and no build failed since: what the worker and the readiness read. */
        val settled: Boolean
            get() = failure == null && stands

        fun manage(): QueryIndexReport = indexes.manage(type, plan)

        fun inspect(): QueryIndexReport = indexes.inspect(type, plan)

        fun drop(): List<String> = indexes.dropUnplanned(type, plan)

        fun detail(): Map<String, Any?> = linkedMapOf(
            "missing" to report.missing - report.created.toSet(),
            "invalid" to report.invalid - report.created.toSet(),
            "building" to report.building.map { build ->
                linkedMapOf(
                    "name" to build.name,
                    "builder" to build.builder,
                    "phase" to build.phase,
                    "done" to build.done,
                    "total" to build.total,
                )
            },
            "refused" to failure,
            UNPLANNED to report.unplanned,
        )
    }

    private companion object {
        val logger = KotlinLogging.logger {}
        const val DDL = "wow.ddl"
        const val WORKER = "query indexes"

        /** The readiness part's name, beside the node's own (`node`, `stores`, `ownership`, `topics`). */
        const val READINESS = "queryIndexes"
        const val UNPLANNED = "unplanned"
        val BACKOFF: Duration = 500.milliseconds
        val BACKOFF_MAX: Duration = 8.seconds
    }
}
