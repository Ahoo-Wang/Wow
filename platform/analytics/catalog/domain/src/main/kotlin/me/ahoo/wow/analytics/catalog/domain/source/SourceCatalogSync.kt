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

package me.ahoo.wow.analytics.catalog.domain.source

import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceKind
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.SourceTableChanged
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentRefused
import me.ahoo.wow.analytics.catalog.api.source.keyOf
import me.ahoo.wow.analytics.catalog.domain.warehouse.AccessRuleSignature
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogRow
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseCatalog
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTable
import me.ahoo.wow.api.decide.Decision
import java.time.Duration

/**
 * Resolves `wow_catalog` row adoption, sensitivity tightening from live refused or concurrent trusted rows, and
 * liveness-aware access-rule conflict checks for [Source].
 *
 * Running sinks refresh their `wow_catalog` rows every 15 minutes; any trusted row whose `written_at` is within
 * [LIVENESS_WINDOW] (45 minutes) of the table's newest trusted row is treated as live. While two live trusted rows
 * disagree on access rules, serving stays blocked (409); while the adopted release stays live, a superseded release
 * cannot replace it; once only one access rule remains live (including after a completed rollback), that release is
 * adopted and serving resumes.
 */
internal object SourceCatalogSync {
    /** Rows within three 15-minute sink refresh intervals of the table's newest trusted row count as live. */
    internal val LIVENESS_WINDOW: Duration = CatalogTrust.LIVENESS_WINDOW

    /** Maximum number of superseded fingerprints retained per source (oldest pruned first). */
    internal const val MAX_SUPERSEDED_FINGERPRINTS: Int = 64

    private class LiveRows(
        val trusted: List<CatalogRow>,
        val refused: List<CatalogTrust.RefusedRow>,
    )

    /** Active access-rule conflicts between live `wow_catalog` rows and [state]'s adopted [WowEnrichment]. */
    fun activeRuleConflicts(
        state: SourceState,
        table: WarehouseTable?,
        rows: List<CatalogRow>,
        writers: TrustedWriters,
    ): List<String> {
        val enrichment = state.enrichment
        if (state.kind != SourceKind.WOW || enrichment == null || table == null) return emptyList()
        if (table.uuid != state.tableUuid) return emptyList()
        val verdict = CatalogTrust.evaluate(table, rows, writers)
        val currentRule = AccessRuleSignature.of(enrichment)
        val since = effectiveWrittenAt(enrichment, rows)
        val conflicting = when (verdict) {
            is CatalogTrust.Verdict.Trusted -> {
                val live = liveRows(verdict)
                val trusted = live.trusted.filter {
                    it.fingerprint != enrichment.fingerprint && AccessRuleSignature.of(it) != currentRule
                }
                val refused = live.refused.map { it.row }.filter { AccessRuleSignature.of(it) != currentRule }
                trusted + refused
            }

            is CatalogTrust.Verdict.Refused -> {
                val liveRefused = liveRefusedOnly(verdict.refusedTrusted, since)
                liveRefused.map { it.row }.filter { AccessRuleSignature.of(it) != currentRule }
            }

            CatalogTrust.Verdict.None -> emptyList()
        }
        return conflicting.map {
            CatalogTrust.accessRuleConflict(it, enrichment.context, enrichment.aggregate)
        }.distinct().sorted()
    }

    /** Policy conflicts and tightening marks from newer refused trusted rows when no row matched [table]. */
    fun refusedTightening(
        state: SourceState,
        table: WarehouseTable,
        verdict: CatalogTrust.Verdict,
        since: String? = state.enrichment?.writtenAt,
    ): Pair<List<String>, List<FieldSensitivity>> {
        if (state.kind != SourceKind.WOW) return emptyList<String>() to emptyList()
        val current = state.enrichment.takeIf { state.tableUuid == table.uuid }
        val refused = (verdict as? CatalogTrust.Verdict.Refused)?.refusedTrusted.orEmpty()
        val newerRefused = liveRefusedOnly(refused, if (current != null) since else null)
        val conflicts = if (current != null) {
            val currentRule = AccessRuleSignature.of(current)
            newerRefused.map { it.row }
                .filter { AccessRuleSignature.of(it) != currentRule }
                .map { CatalogTrust.accessRuleConflict(it, current.context, current.aggregate) }
        } else {
            emptyList()
        }
        val extraClaimed = SourceSensitivity.claimed(newerRefused.flatMap { it.row.sensitive }, table.columns)
        return conflicts to tightenedDelta(state.sensitivity, extraClaimed)
    }

    /**
     * Effective recency timestamp for [enrichment], taking the newest `written_at` from any live row matching its
     * fingerprint and writer so periodic refreshes advance recency without persisting no-op adoption events.
     */
    fun effectiveWrittenAt(enrichment: WowEnrichment?, rows: List<CatalogRow>): String? =
        enrichment?.let { current ->
            rows.filter { it.fingerprint == current.fingerprint && it.writer == current.writer }
                .maxOfOrNull { it.writtenAt }
                ?.takeIf { it > current.writtenAt }
                ?: current.writtenAt
        }

    /** Resolves adoption, tightening, and access-rule conflicts when at least one trusted row matches [table]. */
    suspend fun syncTrusted(
        state: SourceState,
        catalog: WarehouseCatalog,
        table: WarehouseTable,
        verdict: CatalogTrust.Verdict.Trusted,
        policyClaimsFor: suspend (writtenAt: String) -> List<String>,
    ): Decision {
        val sameTable = state.exists && state.kind == SourceKind.WOW &&
            state.tableUuid == table.uuid && state.enrichment != null
        val current = state.enrichment.takeIf { sameTable }
        val superseded = if (sameTable) state.supersededFingerprints else emptyList()
        val supersededSet = superseded.toSet()

        val live = liveRows(verdict)
        val currentLive = current?.let { adopted ->
            val sameFp = live.trusted.filter { it.fingerprint == adopted.fingerprint }
            sameFp.filter { it.writer == adopted.writer }.maxWithOrNull(CatalogTrust.ROW_ORDER)
                ?: sameFp.maxWithOrNull(CatalogTrust.ROW_ORDER)
        }
        val freshLive = live.trusted.filter {
            it.fingerprint !in supersededSet && it.fingerprint != current?.fingerprint
        }
        val liveRules = (live.trusted + live.refused.map { it.row }).map { AccessRuleSignature.of(it) }.toSet()

        val chosen = when {
            // A brand-new (never-superseded) live release advances adoption.
            freshLive.isNotEmpty() -> freshLive.maxWith(CatalogTrust.ROW_ORDER)
            // While the currently adopted release is still live, never let a superseded release replace it.
            currentLive != null -> currentLive
            // Adopted release is no longer live (e.g. completed rollback): once live nodes agree on one rule, adopt it.
            live.trusted.isNotEmpty() && liveRules.size == 1 -> live.trusted.maxWith(CatalogTrust.ROW_ORDER)
            // Multiple superseded releases are live with differing rules, or only refused rows are live: hold current.
            current != null -> return holdCurrent(
                state,
                table,
                live,
                verdict.trusted + verdict.refusedTrusted.map { it.row },
                current,
                policyClaimsFor,
            )
            else -> verdict.row
        }
        return adoptRow(state, catalog, table, live, current, superseded, chosen, policyClaimsFor)
    }

    private fun liveRows(verdict: CatalogTrust.Verdict.Trusted): LiveRows {
        val all = verdict.trusted + verdict.refusedTrusted.map { it.row }
        val newestAt = all.maxOf { it.writtenAt }
        return LiveRows(
            trusted = verdict.trusted.filter { CatalogTrust.isWithinLivenessWindow(it.writtenAt, newestAt) },
            refused = verdict.refusedTrusted.filter { CatalogTrust.isWithinLivenessWindow(it.row.writtenAt, newestAt) },
        )
    }

    private fun liveRefusedOnly(
        refused: List<CatalogTrust.RefusedRow>,
        since: String?,
    ): List<CatalogTrust.RefusedRow> {
        val candidates = refused.filter { since == null || CatalogTrust.isWithinLivenessWindow(it.row.writtenAt, since) }
        if (candidates.isEmpty()) return emptyList()
        val newestAt = candidates.maxOf { it.row.writtenAt }
        return candidates.filter { CatalogTrust.isWithinLivenessWindow(it.row.writtenAt, newestAt) }
    }

    /** Whether [table]'s physical identity, engine, read mode/problem, columns, or missing flag changed from [state]. */
    fun tableChanged(state: SourceState, table: WarehouseTable): Boolean =
        state.missing ||
            listOf(state.tableUuid, state.tableEngine, state.tableReadMode, state.tableReadProblem, state.columns) !=
            listOf(table.uuid, table.tableEngine, table.readMode, table.readProblem, table.columns)

    @Suppress("LongParameterList")
    private suspend fun holdCurrent(
        state: SourceState,
        table: WarehouseTable,
        live: LiveRows,
        allTrusted: List<CatalogRow>,
        current: WowEnrichment,
        policyClaimsFor: suspend (writtenAt: String) -> List<String>,
    ): Decision {
        val currentRule = AccessRuleSignature.of(current)
        val conflictingTrusted = live.trusted.filter {
            it.fingerprint != current.fingerprint && AccessRuleSignature.of(it) != currentRule
        }
        val conflictingRefused = live.refused.map { it.row }.filter { AccessRuleSignature.of(it) != currentRule }
        val policyClaims = if (current.access == CatalogTrust.DEFAULT_ACCESS) {
            policyClaimsFor(effectiveWrittenAt(current, allTrusted) ?: current.writtenAt)
        } else {
            emptyList()
        }
        val ruleConflicts = (conflictingTrusted + conflictingRefused).map {
            CatalogTrust.accessRuleConflict(it, current.context, current.aggregate)
        }
        val governedBy = (policyClaims + ruleConflicts).distinct().sorted()
        val reasons = live.refused.map { it.reason }.distinct().sorted()
        val extraRows = live.trusted + live.refused.map { it.row }
        val tightened = tightenedDelta(
            state.sensitivity,
            SourceSensitivity.claimed(extraRows.flatMap { it.sensitive }, table.columns),
        )
        val events = buildList {
            if (tableChanged(state, table)) {
                add(
                    SourceTableChanged(
                        table.uuid,
                        table.tableEngine,
                        table.columns,
                        reopened = false,
                        tableReadMode = table.readMode,
                        tableReadProblem = table.readProblem,
                    ),
                )
            }
            if (reasons != state.refusals || governedBy != state.governedBy || tightened.isNotEmpty()) {
                add(WowEnrichmentRefused(reasons, governedBy, tightened))
            }
        }
        return if (events.isEmpty()) Decision.NoOp else Decision.events(*events.toTypedArray())
    }

    @Suppress("LongParameterList")
    private suspend fun adoptRow(
        state: SourceState,
        catalog: WarehouseCatalog,
        table: WarehouseTable,
        live: LiveRows,
        current: WowEnrichment?,
        superseded: List<String>,
        chosen: CatalogRow,
        policyClaimsFor: suspend (writtenAt: String) -> List<String>,
    ): Decision {
        val nextSuperseded = buildSuperseded(superseded, current, chosen, live.trusted)
        val chosenRule = AccessRuleSignature.of(chosen)
        val conflictingTrusted = live.trusted.filter {
            it.fingerprint != chosen.fingerprint && AccessRuleSignature.of(it) != chosenRule
        }
        val conflictingRefused = live.refused.map { it.row }.filter { AccessRuleSignature.of(it) != chosenRule }
        val policyClaims = if (chosen.access == CatalogTrust.DEFAULT_ACCESS) {
            policyClaimsFor(chosen.writtenAt)
        } else {
            emptyList()
        }
        val ruleConflicts = (conflictingTrusted + conflictingRefused).map {
            CatalogTrust.accessRuleConflict(it, chosen.context, chosen.aggregate)
        }
        val governedBy = (policyClaims + ruleConflicts).distinct().sorted()
        val refusalReasons = live.refused.map { it.reason }.distinct().sorted()
        val extraRows = live.refused.map { it.row } + live.trusted.filter { it.fingerprint != chosen.fingerprint }
        val pathTypes = effectivePathTypes(state, table, chosen, live.trusted)
        return adopted(
            state,
            AdoptionContext(
                connection = catalog.connection,
                engine = catalog.engine,
                table = table,
                row = chosen,
                pathTypes = pathTypes,
                superseded = nextSuperseded,
                refusals = refusalReasons,
                governedBy = governedBy,
                extraRows = extraRows,
            ),
        )
    }

    /**
     * Preserves trusted `pathTypes` across rolling upgrades when an older Sink pod writes an empty `path_types`
     * column for the exact same `(tableUuid, columns, declaredPaths)`: empty means unknown rather than untyped,
     * preventing datasets from flapping between typed and text extraction during mixed-version rollouts.
     */
    private fun effectivePathTypes(
        state: SourceState,
        table: WarehouseTable,
        chosen: CatalogRow,
        trusted: List<CatalogRow>,
    ): List<SourcePathType> {
        if (chosen.pathTypes.isNotEmpty()) return chosen.pathTypes
        val peer = trusted.filter {
            it.pathTypes.isNotEmpty() &&
                it.tableUuid == chosen.tableUuid &&
                it.columns == chosen.columns &&
                it.declaredPaths == chosen.declaredPaths
        }.maxWithOrNull(CatalogTrust.ROW_ORDER)
        if (peer != null) return peer.pathTypes
        val canPreserveState = state.exists &&
            state.kind == SourceKind.WOW &&
            !state.enrichmentLost &&
            state.tableUuid == table.uuid &&
            state.describedColumns == chosen.columns &&
            state.declaredPaths == chosen.declaredPaths &&
            state.pathTypes.isNotEmpty()
        return if (canPreserveState) state.pathTypes else emptyList()
    }

    private fun buildSuperseded(
        existing: List<String>,
        current: WowEnrichment?,
        chosen: CatalogRow,
        liveTrusted: List<CatalogRow>,
    ): List<String> = buildList {
        existing.forEach { if (it != chosen.fingerprint) add(it) }
        if (current != null && current.fingerprint != chosen.fingerprint && current.fingerprint !in this) {
            add(current.fingerprint)
        }
        liveTrusted.map { it.fingerprint }.distinct().forEach { fp ->
            if (fp != chosen.fingerprint && fp !in this) {
                add(fp)
            }
        }
    }.takeLast(MAX_SUPERSEDED_FINGERPRINTS)

    private class AdoptionContext(
        val connection: String,
        val engine: String,
        val table: WarehouseTable,
        val row: CatalogRow,
        val pathTypes: List<SourcePathType>,
        val superseded: List<String>,
        val refusals: List<String>,
        val governedBy: List<String>,
        val extraRows: List<CatalogRow>,
    )

    private fun follows(
        state: SourceState,
        table: WarehouseTable,
        row: CatalogRow,
        pathTypes: List<SourcePathType>,
        superseded: List<String>,
    ): Boolean =
        state.kind == SourceKind.WOW && !state.enrichmentLost && !state.missing &&
            state.enrichment?.copy(writtenAt = "") == enrichmentOf(row).copy(writtenAt = "") &&
            listOf(
                state.tableUuid,
                state.tableEngine,
                state.tableReadMode,
                state.tableReadProblem,
                state.columns,
                state.declaredPaths,
                state.pathTypes,
                state.describedColumns,
                state.supersededFingerprints,
            ) == listOf(
                table.uuid,
                table.tableEngine,
                table.readMode,
                table.readProblem,
                table.columns,
                row.declaredPaths,
                pathTypes,
                row.columns,
                superseded,
            )

    private fun adopted(state: SourceState, context: AdoptionContext): Decision {
        val table = context.table
        val row = context.row
        val extraClaimed = SourceSensitivity.claimed(context.extraRows.flatMap { it.sensitive }, table.columns)
        val claimed = SourceSensitivity.claimed(row.sensitive, table.columns)
        if (
            follows(state, table, row, context.pathTypes, context.superseded) &&
            SourceSensitivity.holdsRedacts(state.claimed, claimed)
        ) {
            val tightened = tightenedDelta(state.sensitivity, extraClaimed)
            val unchanged = context.refusals == state.refusals &&
                context.governedBy == state.governedBy &&
                tightened.isEmpty()
            return if (unchanged) {
                Decision.NoOp
            } else {
                Decision.events(WowEnrichmentRefused(context.refusals, context.governedBy, tightened))
            }
        }
        val (sensitivity, pending) = SourceSensitivity.adopt(state.sensitivity, state.claimed, claimed, state.pending)
        val tightened = tightenedDelta(sensitivity, extraClaimed)
        val adopted = WowEnrichmentAdopted(
            connection = context.connection,
            engine = context.engine,
            database = table.database,
            table = table.name,
            tableUuid = table.uuid,
            tableEngine = table.tableEngine,
            columns = table.columns,
            enrichment = enrichmentOf(row),
            tenantColumn = row.tenantColumn,
            ownerColumn = row.ownerColumn.ifEmpty { null },
            spaceColumn = row.spaceColumn.ifEmpty { null },
            references = row.references,
            sensitivity = sensitivity,
            claimed = claimed,
            pending = pending,
            created = !state.exists,
            fromAnalyst = state.exists && state.kind == SourceKind.ANALYST,
            declaredPaths = row.declaredPaths,
            describedColumns = row.columns,
            supersededFingerprints = context.superseded,
            tableReadMode = table.readMode,
            tableReadProblem = table.readProblem,
            pathTypes = context.pathTypes,
        )
        val hasRefusal = context.refusals.isNotEmpty() || context.governedBy.isNotEmpty() || tightened.isNotEmpty()
        return if (!hasRefusal) {
            Decision.events(adopted)
        } else {
            Decision.events(adopted, WowEnrichmentRefused(context.refusals, context.governedBy, tightened))
        }
    }

    /** Sensitivity marks from [extraClaimed] that strictly tighten [current]; empty when nothing tightens. */
    private fun tightenedDelta(
        current: List<FieldSensitivity>,
        extraClaimed: List<FieldSensitivity>,
    ): List<FieldSensitivity> {
        if (extraClaimed.isEmpty()) return emptyList()
        val (merged, _) = SourceSensitivity.adopt(current, emptyList(), extraClaimed, emptyList())
        val byKey = current.associateBy { it.keyOf() }
        return merged.filter { it != byKey[it.keyOf()] }
    }

    private fun enrichmentOf(row: CatalogRow): WowEnrichment = WowEnrichment(
        service = row.service,
        context = row.context,
        aggregate = row.aggregate,
        role = row.role,
        ownership = row.ownership,
        fingerprint = row.fingerprint,
        writer = row.writer,
        writtenAt = row.writtenAt,
        eventRevisions = row.eventRevisions,
        access = row.access,
        accessAttributes = row.accessAttributes,
        accessPolicyMode = row.accessPolicyMode,
        accessPolicyDigest = row.accessPolicyDigest,
        accessPolicyRule = row.accessPolicyRule,
    )
}
