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
import me.ahoo.wow.analytics.catalog.api.source.SensitivityChangeApproved
import me.ahoo.wow.analytics.catalog.api.source.SourceApproved
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceDrafted
import me.ahoo.wow.analytics.catalog.api.source.SourceKind
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.SourceReference
import me.ahoo.wow.analytics.catalog.api.source.SourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceRevised
import me.ahoo.wow.analytics.catalog.api.source.SourceSensitivityReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceStatus
import me.ahoo.wow.analytics.catalog.api.source.SourceTableChanged
import me.ahoo.wow.analytics.catalog.api.source.SourceTableMissing
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentLost
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentRefused
import me.ahoo.wow.analytics.catalog.api.source.keyOf
import me.ahoo.wow.analytics.catalog.domain.warehouse.AccessRuleSignature

/** Governance attributes of a source whose change withdraws prior [SourceState.approved] status. */
internal data class SourceGovernance(
    val service: String?,
    val context: String?,
    val aggregate: String?,
    val role: String?,
    val ownership: String?,
    val rule: AccessRuleSignature?,
    val tenantColumn: String?,
    val ownerColumn: String?,
    val spaceColumn: String?,
    val tenantless: Boolean,
)

/**
 * One data source of the catalog: a table or view of the warehouse, [connection],
 * [database] and [table], as the catalog last saw it ([tableUuid], [tableEngine], [columns]; [missing] once the warehouse
 * no longer has it), the [kind] of its description and its [status].
 *
 * - The scope: the [tenantColumn] every row's tenant is in, and the optional [ownerColumn] and [spaceColumn].
 * - [references]: the values that refer to an aggregate.
 * - [sensitivity]: how each reviewed or adopted value is protected, by [FieldSensitivity.keyOf]; a string column of an
 *   analyst's source without one is not reviewed yet.
 * - A Wow source's [enrichment] is the `wow_catalog` row it adopted, [claimed] what that row says of each value,
 *   [pending] the keys a row lowered or no longer names, kept as they were until approved; [enrichmentLost] once no
 *   trusted row describes the table, and [refusals] the reasons its rows were last refused; [governedBy] the rows that
 *   say an access policy decides its table's rows, where the row it adopted says the default rule reads them. An
 *   analyst's source has [refusals] only while a row no one trusts says so of its table, or a trusted one describes a Wow
 *   table whose rows it has. No dataset reads either source while there is such a row ([policyClaims]).
 */
class SourceState {
    var connection: String = ""
        private set
    var database: String = ""
        private set
    var table: String = ""
        private set
    var tableUuid: String = ""
        private set

    /** The engine type of the warehouse [connection] is: `clickhouse`. */
    var engine: String = ""
        private set
    var tableEngine: String = ""
        private set
    var tableReadMode: TableReadMode = TableReadMode.UNSUPPORTED
        private set
    var tableReadProblem: String? = null
        private set
    var columns: List<SourceColumn> = emptyList()
        private set
    var kind: SourceKind = SourceKind.ANALYST
        private set
    var status: SourceStatus = SourceStatus.DRAFT
        private set
    var missing: Boolean = false
        private set
    var tenantColumn: String? = null
        private set
    var ownerColumn: String? = null
        private set
    var spaceColumn: String? = null
        private set

    /** Whether an approver approved the source for the datasets; a source back to its draft is not. */
    var approved: Boolean = false
        private set

    /** Whether the source is a shared dimension: it has no tenant column, and any tenant's dataset joins it. */
    var tenantless: Boolean = false
        private set
    var references: List<SourceReference> = emptyList()
        private set
    var sensitivity: List<FieldSensitivity> = emptyList()
        private set
    var enrichment: WowEnrichment? = null
        private set
    var claimed: List<FieldSensitivity> = emptyList()
        private set
    var pending: List<String> = emptyList()
        private set
    var enrichmentLost: Boolean = false
        private set
    var refusals: List<String> = emptyList()
        private set
    var governedBy: List<String> = emptyList()
        private set

    /**
     * Whole-column names whose sensitivity in [sensitivity] was explicitly decided by [SourceSensitivityReviewed]
     * (including before an analyst source was adopted as Wow), rather than synthesized as a raw JSON column rollup
     * ([SourceSensitivity.claimed]).
     */
    var reviewedColumns: List<String> = emptyList()
        private set

    /**
     * The sub-paths a Wow source's schema declares inside its JSON document columns (`state.customer.phone`,
     * `state.wallets.{key}.label`, `body.sku`), adopted from `wow_catalog.declared_paths` (#7829).
     */
    var declaredPaths: List<String> = emptyList()
        private set

    /**
     * Declared JSON sub-path type metadata adopted from `wow_catalog.path_types`, driving typed extraction and array
     * depth checks on Wow `__state` sources.
     */
    var pathTypes: List<SourcePathType> = emptyList()
        private set

    /**
     * The columns and ClickHouse types listed by the adopted `wow_catalog` row: datasets may read only columns listed
     * here with matching warehouse types.
     */
    var describedColumns: List<SourceColumn> = emptyList()
        private set

    /**
     * Fingerprints of earlier trusted `wow_catalog` rows of the current table that a newer row superseded, so a late
     * write by an earlier release cannot silently restore its access policy.
     */
    var supersededFingerprints: List<String> = emptyList()
        private set

    /**
     * The `wow_catalog` rows that say an access policy decides the rows of this table, though the catalog adopted none of
     * them: of an analyst's table its [refusals], of a Wow table its [governedBy].
     */
    internal fun policyClaims(): List<String> = if (kind == SourceKind.ANALYST) refusals else governedBy

    /** Whether a row that the catalog did not adopt says an access policy decides the table's rows ([policyClaims]). */
    internal fun governedUntrusted(): Boolean = policyClaims().isNotEmpty()

    /** Whether the source exists: it was drafted or adopted. */
    val exists: Boolean get() = table.isNotEmpty()

    /** Refusal message when this source cannot be read safely by a dataset view, or null when readable. */
    internal fun unsupportedReadProblem(id: String): String? {
        if (tableReadMode != TableReadMode.UNSUPPORTED) return null
        val reason = tableReadProblem ?: "cannot be read by a dataset view"
        return "The source $id ($database.$table) cannot be read by a dataset: table [$table] $reason."
    }

    /** The protection of [key], or null when it has none. */
    fun sensitivityOf(key: String): FieldSensitivity? = sensitivity.firstOrNull { it.keyOf() == key }

    /**
     * Whether [mark] is a synthetic column-level rollup from [SourceSensitivity.claimed] rather than an explicit
     * whole-column review ([reviewedColumns]).
     */
    internal fun isSyntheticRollup(mark: FieldSensitivity): Boolean =
        kind == SourceKind.WOW &&
            mark.event.isEmpty() &&
            '.' !in mark.path &&
            mark.path !in reviewedColumns &&
            sensitivity.any { it.level != null && it.path.startsWith("${mark.path}.") }

    fun onSourcing(event: SourceDrafted) {
        connection = event.connection
        engine = event.engine
        database = event.database
        table = event.table
        tableUuid = event.tableUuid
        tableEngine = event.tableEngine
        tableReadMode = event.tableReadMode
        tableReadProblem = event.tableReadProblem
        columns = event.columns
        kind = SourceKind.ANALYST
        status = SourceStatus.DRAFT
    }

    fun onSourcing(event: SourceRevised) {
        tenantColumn = event.tenantColumn
        ownerColumn = event.ownerColumn
        spaceColumn = event.spaceColumn
        references = event.references
        tenantless = event.tenantless
        status = SourceStatus.DRAFT
        approved = false
    }

    fun onSourcing(event: SourceSensitivityReviewed) {
        val keys = event.fields.mapTo(HashSet()) { it.keyOf() }
        sensitivity = sensitivity.filter { it.keyOf() !in keys } + event.fields
        val whole = event.fields.filter { '.' !in it.path && it.event.isEmpty() }
        if (whole.isNotEmpty()) {
            val cleared = whole.filter { it.level == null }.mapTo(HashSet()) { it.path }
            val marked = whole.filter { it.level != null }.map { it.path }
            reviewedColumns = (reviewedColumns.filter { it !in cleared } + marked).distinct()
        }
        if (event.reopened) {
            status = SourceStatus.DRAFT
            approved = false
        }
    }

    fun onSourcing(@Suppress("UNUSED_PARAMETER") event: SourceReviewed) {
        status = SourceStatus.REVIEWED
    }

    fun onSourcing(event: SourceTableChanged) {
        tableUuid = event.tableUuid
        tableEngine = event.tableEngine
        tableReadMode = event.tableReadMode
        tableReadProblem = event.tableReadProblem
        columns = event.columns
        missing = false
        if (event.reopened) {
            status = SourceStatus.DRAFT
            approved = false
        }
    }

    fun onSourcing(@Suppress("UNUSED_PARAMETER") event: SourceTableMissing) {
        missing = true
    }

    fun onSourcing(event: WowEnrichmentAdopted) {
        if (governance() != event.governance()) approved = false
        connection = event.connection
        engine = event.engine
        database = event.database
        table = event.table
        tableUuid = event.tableUuid
        tableEngine = event.tableEngine
        tableReadMode = event.tableReadMode
        tableReadProblem = event.tableReadProblem
        columns = event.columns
        kind = SourceKind.WOW
        status = SourceStatus.ADOPTED
        missing = false
        enrichment = event.enrichment
        tenantColumn = event.tenantColumn
        ownerColumn = event.ownerColumn
        spaceColumn = event.spaceColumn
        tenantless = false
        references = event.references
        sensitivity = event.sensitivity
        claimed = event.claimed
        pending = event.pending
        enrichmentLost = false
        refusals = emptyList()
        governedBy = emptyList()
        declaredPaths = event.declaredPaths
        pathTypes = event.pathTypes
        describedColumns = event.describedColumns
        supersededFingerprints = event.supersededFingerprints
    }

    fun onSourcing(event: WowEnrichmentRefused) {
        refusals = event.reasons
        governedBy = event.governedBy
        if (event.tightened.isNotEmpty()) {
            val (merged, _) = SourceSensitivity.adopt(sensitivity, emptyList(), event.tightened, emptyList())
            sensitivity = merged
            val claimedByKey = claimed.associateBy { it.keyOf() }
            val newlyPending = event.tightened.map { it.keyOf() }.filter { key ->
                val current = merged.firstOrNull { it.keyOf() == key }
                current != null && current != claimedByKey[key]
            }
            pending = (pending + newlyPending).distinct()
        }
    }

    fun onSourcing(event: WowEnrichmentLost) {
        enrichmentLost = true
        claimed = emptyList()
        pending = event.pending
        declaredPaths = emptyList()
        pathTypes = emptyList()
    }

    fun onSourcing(event: SensitivityChangeApproved) {
        sensitivity = event.sensitivity
        val approvedKeys = event.keys.toSet()
        pending = pending - approvedKeys
        reviewedColumns = reviewedColumns.filter { it !in approvedKeys }
    }

    fun onSourcing(@Suppress("UNUSED_PARAMETER") event: SourceApproved) {
        approved = true
    }

    private fun governance(): SourceGovernance = SourceGovernance(
        service = enrichment?.service.takeIf { kind == SourceKind.WOW },
        context = enrichment?.context.takeIf { kind == SourceKind.WOW },
        aggregate = enrichment?.aggregate.takeIf { kind == SourceKind.WOW },
        role = enrichment?.role.takeIf { kind == SourceKind.WOW },
        ownership = enrichment?.ownership.takeIf { kind == SourceKind.WOW },
        rule = enrichment?.takeIf { kind == SourceKind.WOW }?.let(AccessRuleSignature::of),
        tenantColumn = tenantColumn,
        ownerColumn = ownerColumn,
        spaceColumn = spaceColumn,
        tenantless = tenantless,
    )

    private fun WowEnrichmentAdopted.governance(): SourceGovernance = SourceGovernance(
        service = enrichment.service,
        context = enrichment.context,
        aggregate = enrichment.aggregate,
        role = enrichment.role,
        ownership = enrichment.ownership,
        rule = AccessRuleSignature.of(enrichment),
        tenantColumn = tenantColumn,
        ownerColumn = ownerColumn,
        spaceColumn = spaceColumn,
        tenantless = false,
    )
}
