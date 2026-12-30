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

package me.ahoo.wow.clickhouse.sink

import kotlinx.coroutines.CancellationException
import me.ahoo.wow.clickhouse.DistributedFinal
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException

/**
 * Read-only startup inspection for [ClickHouseSink.startupRefusal] (#10436): executes no DDL and mutates no validator
 * state.
 *
 * - Under `ddl=none`, refuses any expected table or view declaring another `wow-sink-format`, and at checkpoint `0` a
 *   materialized view missing beside the `_state_events` that would feed it ([ClickHouseSinkValidator.missingViews]);
 *   under an advanced checkpoint the node starts, and [ClickHouseSink.prepare] pauses the sink instead.
 * - Under `ddl=auto` and `ddl=validate`, classifies each object's findings into:
 *   1. **definite** mismatches (wrong format, wrong columns/computed definition, wrong engine/order/partition/sharding,
 *      TTL or missing additive/computed columns under `validate`, non-`View` or mismatched `_state_flat`, wrong MV
 *      engine or wrong MV target/SELECT whose endpoints resolved) — always refused at startup;
 *   2. **removal-dependent** findings (missing objects under `validate`, unresolved `Distributed` tables whose local
 *      target is absent, MV target/SELECT mismatches whose source or target table is missing or has an absent local
 *      target) — refused at checkpoint `0`, suppressed when [ClickHouseSinkValidator.checkNotRemoved] confirms a data
 *      destination was removed under an advanced checkpoint so the node starts and pauses the sink instead (or surfaced
 *      as [Result.Hidden] when an advanced checkpoint meets an absent `Distributed` local target with unknown shard
 *      membership);
 *   3. **hidden** objects (`EXISTS TABLE` returning [ObjectLookup.Hidden] / `497` on a missing object or `Distributed`
 *      local target, or `SHOW TABLES`-only tables/views returning zero rows in `system.columns`) — returns
 *      [Result.Hidden] carrying the fetched snapshot so [ClickHouseSink.startupRefusal] still runs
 *      [ClickHouseSinkRestoreCheck] before throwing to let host startup warn and proceed.
 */
internal class ClickHouseSinkStartupCheck(
    private val schema: ClickHouseSinkSchema,
    private val statements: ClickHouseStatements,
    private val validator: ClickHouseSinkValidator,
) {
    sealed interface Result {
        data class Ready(val snapshot: TableMetadataSnapshot) : Result
        data class Refused(val reason: String) : Result
        data class Hidden(val snapshot: TableMetadataSnapshot, val reason: String) : Result
    }

    private enum class EndpointState {
        RESOLVED,
        MISSING,
        HIDDEN,
        UNINSPECTABLE,
    }

    private class Context(
        val ddl: Ddl,
        val newerFlat: Boolean,
        val snapshot: TableMetadataSnapshot,
        private val statements: ClickHouseStatements,
        private val schema: ClickHouseSinkSchema,
    ) {
        val definite = mutableListOf<String>()
        val removalDependent = mutableListOf<String>()
        val removalSources = LinkedHashSet<String>()
        val hidden = LinkedHashSet<String>()
        private val existsCache = HashMap<Pair<String, String>, ObjectLookup<Unit>>()
        private val endpointCache = HashMap<String, EndpointState>()

        suspend fun exists(database: String, table: String): ObjectLookup<Unit> =
            existsCache.getOrPut(database to table) { statements.tableExists(database, table) }

        suspend fun endpoint(name: String): EndpointState =
            endpointCache.getOrPut(name) { resolveEndpoint(name) }

        fun recordRemoval(sourceName: String, problem: String) {
            removalSources += sourceName
            removalDependent += problem
        }

        fun hiddenLabel(name: String): String {
            val target = snapshot.distributedTarget(name)
            return if (snapshot.comment(name) != null && target != null) {
                "$name -> ${target.database}.${target.table}"
            } else {
                name
            }
        }

        private suspend fun resolveEndpoint(name: String): EndpointState {
            if (snapshot.comment(name) == null) {
                return when (exists(schema.database, name)) {
                    ObjectLookup.Absent -> EndpointState.MISSING
                    ObjectLookup.Hidden, is ObjectLookup.Present -> EndpointState.HIDDEN
                }
            }
            val engine = snapshot.engine(name)
            if (engine == null || engine.engine != DistributedFinal.DISTRIBUTED || engine.table != null) {
                return EndpointState.RESOLVED
            }
            val target = snapshot.distributedTarget(name) ?: return EndpointState.UNINSPECTABLE
            return when (exists(target.database, target.table)) {
                ObjectLookup.Absent -> EndpointState.MISSING
                ObjectLookup.Hidden, is ObjectLookup.Present -> EndpointState.HIDDEN
            }
        }
    }

    suspend fun inspect(
        ddl: Ddl,
        processor: String,
        sinkCheckpoints: SinkCheckpoints?,
    ): Result {
        val snapshot = statements.snapshot(schema.database, schema.expected.map { it.name })
        if (!ddl.checks) {
            val refusal = validator.formatRefusalOf(snapshot)
                ?: missingViewRefusal(processor, sinkCheckpoints, snapshot)
            return refusal?.let(Result::Refused) ?: Result.Ready(snapshot)
        }
        val context = Context(
            ddl = ddl,
            newerFlat = validator.lineage(snapshot).supersedes(schema.flatFingerprint),
            snapshot = snapshot,
            statements = statements,
            schema = schema,
        )
        for (expected in schema.expected) {
            inspectObject(expected, context)
        }
        if (context.definite.isNotEmpty()) {
            val problems = if (
                context.removalDependent.isNotEmpty() && !isRemovedOrUncertain(processor, sinkCheckpoints, snapshot)
            ) {
                context.definite + context.removalDependent
            } else {
                context.definite
            }
            return Result.Refused(validator.refusalMessage(problems))
        }
        if (context.removalDependent.isNotEmpty() && !isRemoved(processor, sinkCheckpoints, snapshot)) {
            if (!markUnknownShardHidden(processor, sinkCheckpoints, context)) {
                return Result.Refused(validator.refusalMessage(context.removalDependent))
            }
        }
        if (context.hidden.isNotEmpty()) {
            return Result.Hidden(
                snapshot,
                "The ClickHouse object(s) of ${schema.type} in ${schema.database} are not visible to this Sink " +
                    "account (missing SHOW TABLES or SHOW COLUMNS: ${context.hidden.joinToString(", ")}) and could " +
                    "not be inspected at startup.",
            )
        }
        return Result.Ready(snapshot)
    }

    private suspend fun missingViewRefusal(
        processor: String,
        sinkCheckpoints: SinkCheckpoints?,
        snapshot: TableMetadataSnapshot,
    ): String? {
        val missing = validator.missingViews(snapshot)
        if (missing.isEmpty() || isRemoved(processor, sinkCheckpoints, snapshot)) return null
        return validator.missingViewsMessage(missing)
    }

    private suspend fun markUnknownShardHidden(
        processor: String,
        sinkCheckpoints: SinkCheckpoints?,
        context: Context,
    ): Boolean {
        if (sinkCheckpoints == null || context.removalSources.isEmpty()) return false
        val expectedDataNames = schema.expected.filter { it.name != schema.stateFlat }.map { it.name }
        val clusters = context.removalSources.map { name ->
            val target = context.snapshot.distributedTarget(name) ?: return false
            if (context.snapshot.comment(name) == null) return false
            target.cluster
        }.distinct()
        if (clusters.any { validator.hasLocalEvidence(it, expectedDataNames, context.snapshot) }) return false
        if (clusters.any { statements.hasLocalShard(it) != null }) return false
        if (!sinkCheckpoints.hasAdvanced(schema.type, processor)) return false
        context.removalSources.forEach { context.hidden += context.hiddenLabel(it) }
        return true
    }

    private suspend fun inspectObject(expected: ClickHouseObject, context: Context) {
        val name = expected.name
        if (context.snapshot.comment(name) == null) {
            if (!context.ddl.creates) {
                classifyMissing(name, context)
            }
            return
        }
        when {
            name == schema.stateFlat -> inspectFlatView(expected, context)
            expected.view != null -> inspectMaterializedView(expected, context)
            else -> inspectTable(expected, context)
        }
    }

    private suspend fun classifyMissing(name: String, context: Context) {
        when (context.exists(schema.database, name)) {
            ObjectLookup.Absent -> context.recordRemoval(name, "$name does not exist")
            ObjectLookup.Hidden, is ObjectLookup.Present -> context.hidden += name
        }
    }

    private fun inspectFlatView(expected: ClickHouseObject, context: Context) {
        val name = expected.name
        val snapshot = context.snapshot
        val comment = snapshot.comment(name) ?: return
        validator.flatViewEngineProblem(snapshot)?.let {
            context.definite += it
            return
        }
        val checkColumns = if (context.ddl.creates) {
            val declaredFormat = ClickHouseSinkSchema.formatOf(comment)
            if (declaredFormat != null && declaredFormat != ClickHouseSinkSchema.FORMAT.toString()) {
                context.definite += "$name is not of format ${ClickHouseSinkSchema.FORMAT}"
                return
            }
            validator.lineage(snapshot).current == schema.flatFingerprint
        } else {
            if (!ClickHouseSinkSchema.hasFormat(comment)) {
                context.definite += "$name is not of format ${ClickHouseSinkSchema.FORMAT}"
                return
            }
            !context.newerFlat
        }
        if (!checkColumns) return
        val columns = snapshot.columns(name)
        if (columns.isEmpty()) {
            context.hidden += name
            return
        }
        expected.mismatch(columns)?.let { context.definite += it }
    }

    private suspend fun inspectMaterializedView(expected: ClickHouseObject, context: Context) {
        val name = expected.name
        val snapshot = context.snapshot
        if (!ClickHouseSinkSchema.hasFormat(snapshot.comment(name))) {
            context.definite += "$name is not of format ${ClickHouseSinkSchema.FORMAT}"
            return
        }
        val actual = snapshot.view(name) ?: return
        if (actual.engine != ClickHouseMaterializedView.ENGINE) {
            context.definite += "$name is a ${actual.engine}, where the Sink makes a ${ClickHouseMaterializedView.ENGINE}"
            return
        }
        val targetName = if (name == schema.stateView) schema.state else schema.events
        val expectedView = checkNotNull(
            schema.expectedView(
                name,
                validator.resolvedTable(schema.stateEvents, snapshot),
                validator.resolvedTable(targetName, snapshot),
            ),
        )
        val definiteParts = mutableListOf<String>()
        val removalParts = mutableListOf<String>()
        val removalEndpoints = LinkedHashSet<String>()
        classifyViewTarget(actual, expectedView, targetName, context, definiteParts, removalParts, removalEndpoints)
        classifyViewSelect(actual, expectedView, context, definiteParts, removalParts, removalEndpoints)
        if (definiteParts.isNotEmpty()) {
            context.definite += "$name ${definiteParts.joinToString(" and ")}"
        } else if (removalParts.isNotEmpty()) {
            context.removalSources += removalEndpoints
            context.removalDependent += "$name ${removalParts.joinToString(" and ")}"
        }
    }

    private suspend fun classifyViewTarget(
        actual: ClickHouseMaterializedView,
        expectedView: ClickHouseMaterializedView,
        targetName: String,
        context: Context,
        definiteParts: MutableList<String>,
        removalParts: MutableList<String>,
        removalEndpoints: MutableSet<String>,
    ) {
        if (actual.target == expectedView.target) return
        if (actual.target == null) {
            definiteParts += "has no target table, where the Sink writes to ${expectedView.target}"
            return
        }
        val detail = "writes to ${actual.target}, where the Sink writes to ${expectedView.target}"
        when (context.endpoint(targetName)) {
            EndpointState.RESOLVED, EndpointState.UNINSPECTABLE -> definiteParts += detail
            EndpointState.MISSING -> {
                removalParts += detail
                removalEndpoints += targetName
            }
            EndpointState.HIDDEN -> context.hidden += context.hiddenLabel(targetName)
        }
    }

    private suspend fun classifyViewSelect(
        actual: ClickHouseMaterializedView,
        expectedView: ClickHouseMaterializedView,
        context: Context,
        definiteParts: MutableList<String>,
        removalParts: MutableList<String>,
        removalEndpoints: MutableSet<String>,
    ) {
        val actualSelect = ClickHouseMaterializedView.normalizeSelect(actual.select)
        val expectedSelect = ClickHouseMaterializedView.normalizeSelect(expectedView.select)
        if (actualSelect == expectedSelect) return
        val detail = "selects ($actualSelect), where the Sink selects ($expectedSelect)"
        when (context.endpoint(schema.stateEvents)) {
            EndpointState.RESOLVED, EndpointState.UNINSPECTABLE -> definiteParts += detail
            EndpointState.MISSING -> {
                removalParts += detail
                removalEndpoints += schema.stateEvents
            }
            EndpointState.HIDDEN -> context.hidden += context.hiddenLabel(schema.stateEvents)
        }
    }

    private suspend fun inspectTable(expected: ClickHouseObject, context: Context) {
        val name = expected.name
        val snapshot = context.snapshot
        if (!ClickHouseSinkSchema.hasFormat(snapshot.comment(name))) {
            context.definite += "$name is not of format ${ClickHouseSinkSchema.FORMAT}"
            return
        }
        val columns = snapshot.columns(name)
        if (columns.isEmpty()) {
            context.hidden += name
        } else {
            expected.mismatch(columns)?.let {
                context.definite += it
                return
            }
        }
        val engineProblem = validator.engineProblemOf(expected, snapshot)
        if (engineProblem != null) {
            classifyEngineProblem(name, engineProblem, context)
            if (!context.ddl.creates && columns.isNotEmpty()) {
                validator.missingColumnsProblemOf(expected, snapshot)?.let { context.definite += it }
            }
            return
        }
        if (!context.ddl.creates) {
            validator.ttlProblemOf(expected, snapshot)?.let {
                context.definite += it
                return
            }
            if (columns.isNotEmpty()) {
                validator.missingColumnsProblemOf(expected, snapshot)?.let { context.definite += it }
            }
        }
    }

    private suspend fun classifyEngineProblem(name: String, problem: String, context: Context) {
        val engine = context.snapshot.engine(name)
        if (engine?.engine != DistributedFinal.DISTRIBUTED || engine.table != null) {
            context.definite += problem
            return
        }
        when (context.endpoint(name)) {
            EndpointState.MISSING -> context.recordRemoval(name, problem)
            EndpointState.HIDDEN -> context.hidden += context.hiddenLabel(name)
            EndpointState.RESOLVED, EndpointState.UNINSPECTABLE -> context.definite += problem
        }
    }

    private suspend fun isRemovedOrUncertain(
        processor: String,
        sinkCheckpoints: SinkCheckpoints?,
        snapshot: TableMetadataSnapshot,
    ): Boolean = try {
        isRemoved(processor, sinkCheckpoints, snapshot)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // Definite problems already prove refusal; fall back to them alone.
        _: Exception,
    ) {
        true
    }

    private suspend fun isRemoved(
        processor: String,
        sinkCheckpoints: SinkCheckpoints?,
        snapshot: TableMetadataSnapshot,
    ): Boolean = try {
        validator.checkNotRemoved(processor, sinkCheckpoints, snapshot = snapshot, recordClusters = false)
        false
    } catch (_: SinkDestinationRemovedException) {
        true
    }
}
