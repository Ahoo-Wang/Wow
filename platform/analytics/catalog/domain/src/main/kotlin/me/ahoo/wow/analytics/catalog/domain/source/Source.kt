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

import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.source.ApproveSensitivityChange
import me.ahoo.wow.analytics.catalog.api.source.ApproveSource
import me.ahoo.wow.analytics.catalog.api.source.DraftSource
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.MarkSourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.ReviewSourceSensitivity
import me.ahoo.wow.analytics.catalog.api.source.ReviseSource
import me.ahoo.wow.analytics.catalog.api.source.SensitivityChangeApproved
import me.ahoo.wow.analytics.catalog.api.source.SourceApproved
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceDrafted
import me.ahoo.wow.analytics.catalog.api.source.SourceKind
import me.ahoo.wow.analytics.catalog.api.source.SourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceRevised
import me.ahoo.wow.analytics.catalog.api.source.SourceSensitivityReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceStatus
import me.ahoo.wow.analytics.catalog.api.source.SourceTableChanged
import me.ahoo.wow.analytics.catalog.api.source.SourceTableMissing
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentLost
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentRefused
import me.ahoo.wow.analytics.catalog.api.source.keyOf
import me.ahoo.wow.analytics.catalog.domain.CatalogApprovals
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogRow
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseCatalog
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTable
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableName
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.AggregateRoot
import me.ahoo.wow.api.annotation.Description
import me.ahoo.wow.api.annotation.OnCommand
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.reject

/**
 * One data source of the catalog: a table or view of the warehouse, its id
 * [AnalyticsCatalogContext.sourceIdOf] of (connection, database, table), so each physical table is one source.
 *
 * - **An analyst's table** ((b)): [DraftSource] reads its columns from the warehouse; [ReviseSource] declares
 *   its tenant column (required), owner and space columns, and the columns that refer to an aggregate the catalog
 *   knows; [ReviewSourceSensitivity] records each string column's protection; [MarkSourceReviewed] completes the
 *   review (draft → reviewed). Revising a reviewed source, or its table changing under it, takes it back to its draft.
 * - **A Wow table** (②③): [SyncSource] adopts the table's `wow_catalog` row that the trust rules accept
 *   ([CatalogTrust]): the scope, references and sensitivity the Sink wrote, never lower than the source gave before;
 *   a lowered or vanished protection is kept and pending until [ApproveSensitivityChange]. An analyst may only tighten
 *   it ([ReviewSourceSensitivity]); a table that has a trusted row is not an analyst's to draft, and an analyst's
 *   source of a table that gets one becomes a Wow source. Nor is a table an analyst's whose row, trusted or not, says
 *   an access policy decides its rows ([CatalogTrust.governedBy]): it is not drafted, and an analyst's source of a table
 *   that gets such a row, for itself or for a table with the same rows, is read by no dataset until a trusted row
 *   describes the table, or none says so; nor is one whose table has the rows of a table a trusted row describes, whatever
 *   its rule, as a view made again over a Wow table has. No dataset reads a Wow source either whose own row says the
 *   default rule reads its rows, while a row within the liveness window of the adopted row's latest write says a policy
 *   decides them; once no trusted row describes it, one that does not say counts too. Refusals, adoptions and losses are
 *   events: the audit.
 *
 * Every source is in the platform's tenant ([AnalyticsCatalogContext.TENANT_ID], the type's fixed tenant), a
 * resource of that tenant ([Ownership.TENANT]); who may send what is the service's authorizer's to say.
 */
@AggregateRoot(lifecycle = [], ownership = Ownership.TENANT)
@Description("A data source of the warehouse: a Wow table or an analyst's table, its scope and its sensitivity")
class Source(private val state: SourceState) {
    @OnCommand
    suspend fun onDraft(
        command: Command<DraftSource>,
        catalog: WarehouseCatalog,
        writers: TrustedWriters,
    ): SourceDrafted {
        val body = command.body
        val id = AnalyticsCatalogContext.sourceIdOf(catalog.connection, body.database, body.table)
        if (command.ref.id != id) {
            reject(
                SourceRejections.INVALID,
                "The source of ${body.database}.${body.table} is $id, not ${command.ref.id}."
            )
        }
        if (body.database !in catalog.databases) {
            notFound(body.database, body.table)
        }
        val table = catalog.table(body.database, body.table) ?: notFound(body.database, body.table)
        val rows = catalog.catalogRows(body.database, body.table, table.uuid)
        val verdict = CatalogTrust.evaluate(table, rows, writers)
        if (verdict is CatalogTrust.Verdict.Trusted) {
            reject(
                SourceRejections.WOW_SOURCE,
                "${table.database}.${table.name} is described by its trusted wow_catalog row: it is a Wow source.",
            )
        }
        table.hiddenBackingState?.let { hidden ->
            reject(
                SourceRejections.INVALID,
                "${table.database}.${table.name} reads backing table [$hidden], which is not visible; " +
                    "grant SHOW TABLES on [$hidden], or adopt it as a Wow source.",
            )
        }
        rejectRowsOfWow(table, catalog, writers)
        val refused = (verdict as? CatalogTrust.Verdict.Refused)?.reasons.orEmpty()
        rejectGoverned(claims(catalog, table.database, table.name, table.uuid, rows).governedBy, refused)
        return SourceDrafted(
            catalog.connection,
            catalog.engine,
            table.database,
            table.name,
            table.uuid,
            table.tableEngine,
            table.columns,
            table.readMode,
            table.readProblem,
        )
    }

    @OnCommand
    suspend fun onRevise(command: ReviseSource, known: KnownAggregates): SourceRevised? {
        analystOnly()
        val scoped = listOfNotNull(command.tenantColumn, command.ownerColumn, command.spaceColumn)
        if (command.tenantless && scoped.isNotEmpty()) {
            reject(
                SourceRejections.INVALID,
                "A shared dimension is tenantless: it declares no tenant, owner or space column."
            )
        }
        if (!command.tenantless && command.tenantColumn == null) {
            reject(
                SourceRejections.INVALID,
                "A source declares its tenant column, or that it is a tenantless shared dimension."
            )
        }
        val names = state.columns.mapTo(HashSet()) { it.name }
        val declared = scoped + command.references.map { it.path }
        declared.firstOrNull { it !in names }?.let {
            reject(
                SourceRejections.INVALID,
                "$it is not a column of ${state.table}."
            )
        }
        command.references.groupBy { it.path }.filterValues { it.size > 1 }.keys.firstOrNull()?.let {
            reject(SourceRejections.INVALID, "$it refers to one aggregate at most.")
        }
        command.references.firstOrNull { !known.knows(it.context, it.aggregate) }?.let {
            reject(
                SourceRejections.UNKNOWN_AGGREGATE,
                "The catalog knows no aggregate ${it.aggregate} of ${it.context}: no Wow source is of it.",
            )
        }
        val unchanged = command.tenantColumn == state.tenantColumn && command.ownerColumn == state.ownerColumn &&
            command.spaceColumn == state.spaceColumn && command.references == state.references &&
            command.tenantless == state.tenantless
        if (unchanged) {
            return null
        }
        return SourceRevised(
            command.tenantColumn,
            command.ownerColumn,
            command.spaceColumn,
            command.references,
            reopened = state.status == SourceStatus.REVIEWED,
            tenantless = command.tenantless,
        )
    }

    @OnCommand
    fun onReview(command: ReviewSourceSensitivity): SourceSensitivityReviewed? {
        val fields = command.fields
        if (fields.isEmpty()) {
            reject(SourceRejections.INVALID, "A review names the values it decides.")
        }
        fields.groupBy { it.keyOf() }.filterValues { it.size > 1 }.keys.firstOrNull()?.let {
            reject(SourceRejections.INVALID, "$it is reviewed once per review.")
        }
        fields.firstOrNull { it.keepPrefix < 0 || it.keepSuffix < 0 }?.let {
            reject(SourceRejections.INVALID, "${it.keyOf()} keeps no negative number of characters.")
        }
        fields.firstNotNullOfOrNull(::redactProblem)?.let { reject(SourceRejections.INVALID, it) }
        val problem = when (state.kind) {
            SourceKind.ANALYST -> fields.firstOrNull { field ->
                field.event.isNotEmpty() || state.columns.none { it.name == field.path }
            }?.let { "${it.keyOf()} is not a column of ${state.table}: an analyst's source is reviewed by column." }

            SourceKind.WOW -> fields.firstNotNullOfOrNull { field ->
                state.sensitivityOf(field.keyOf())?.takeIf { SourceSensitivity.loosens(it, field) }
            }?.let { current ->
                reject(
                    SourceRejections.LOOSENING,
                    "${current.keyOf()} is ${current.level} (${maskOf(
                        current
                    )}): a Wow source's value is only tightened.",
                )
            }
        }
        problem?.let { reject(SourceRejections.INVALID, it) }
        val changed = fields.filter(::reviewChanged)
        if (changed.isEmpty()) {
            return null
        }
        return SourceSensitivityReviewed(changed, reopened = state.status == SourceStatus.REVIEWED)
    }

    /** Why [field] cannot be redacted as it says, or null: it is sensitive, and has no other mask. */
    private fun redactProblem(field: FieldSensitivity): String? = when {
        !field.redact -> null
        field.level == null -> "${field.keyOf()} is redacted: name the level it is sensitive at."
        field.keepPrefix > 0 || field.keepSuffix > 0 || field.strategy != null ->
            "${field.keyOf()} is redacted: it keeps no characters and names no strategy."
        else -> null
    }

    /** The mask of [field], as a refusal names it. */
    private fun maskOf(field: FieldSensitivity): String =
        if (field.redact) "redact" else field.strategy ?: "${field.keepPrefix}/${field.keepSuffix}"

    private fun reviewChanged(field: FieldSensitivity): Boolean =
        field != state.sensitivityOf(field.keyOf()) || (field.level != null && state.isSyntheticRollup(field))

    /**
     * Marks the analyst's source reviewed. The table's `wow_catalog` rows are read again: while one says an access policy
     * decides the rows, or a trusted one that they are a Wow table's, it is refused, and once none does, the review ends
     * what a sync recorded of one before.
     */
    // Decision: the review, and the end of a refusal, two kinds of event.
    @OnCommand(produces = [SourceReviewed::class, WowEnrichmentRefused::class])
    suspend fun onMarkReviewed(
        command: Command<MarkSourceReviewed>,
        catalog: WarehouseCatalog,
        writers: TrustedWriters,
    ): Decision {
        CatalogApprovals.requireVersion(command)
        analystOnly()
        if (state.missing) {
            reject(SourceRejections.TABLE_MISSING, "${state.database}.${state.table} is gone.")
        }
        rejectGoverned(governedNow(catalog, writers))
        val released = WowEnrichmentRefused(emptyList()).takeIf { state.refusals.isNotEmpty() }
        if (state.status == SourceStatus.REVIEWED) {
            return if (released == null) Decision.NoOp else Decision.events(released)
        }
        incomplete(state.columns)?.let {
            reject(SourceRejections.INCOMPLETE, it)
        }
        return if (released == null) Decision.events(SourceReviewed) else Decision.events(released, SourceReviewed)
    }

    /**
     * What the rows of the source's table, as it is now, say of an access policy or rule disagreement and, of an analyst's
     * source, of a Wow table that has its rows.
     */
    private suspend fun governedNow(catalog: WarehouseCatalog, writers: TrustedWriters): List<String> {
        val table = catalog.table(state.database, state.table)
        val uuid = table?.uuid ?: state.tableUuid
        val rows = catalog.catalogRows(state.database, state.table, table?.uuid)
        val adopted = state.kind == SourceKind.WOW && !state.enrichmentLost
        val adoptedWrittenAt = SourceCatalogSync.effectiveWrittenAt(state.enrichment, rows)
        val policyClaims =
            claims(
                catalog,
                state.database,
                state.table,
                uuid,
                rows,
                adoptedWrittenAt,
                adopted,
                ofAnalyst(writers)
            ).governedBy
        val conflicts = SourceCatalogSync.activeRuleConflicts(state, table, rows, writers)
        return (policyClaims + conflicts).distinct().sorted()
    }

    /**
     * What is said of an access policy over a table's rows: by the rows of the table ([own], null when it has none) and
     * by those of the tables that have the same rows ([others], null when they have none).
     */
    private class Claims(val own: List<String>?, val others: List<String>?) {
        val governedBy: List<String> get() = own.orEmpty() + others.orEmpty()

        /** [refusals] as these claims leave them: no row at all says nothing, so what one said before holds. */
        fun after(refusals: List<String>): List<String> {
            val (byOthers, byOwn) = refusals.partition { it.endsWith(SAME_ROWS) }
            return (own ?: byOwn) + (others ?: byOthers)
        }
    }

    /**
     * What the [rows] of [database]'s [table], whose uuid is [uuid], and those of each table that has the same rows
     * ([WarehouseCatalog.sameRows]) say of an access policy ([CatalogTrust.governedBy]), [since] the row
     * last adopted was written if any, which still describes the table when [adopted]. With [wowWriters], a row one of
     * them wrote of such a table claims its rows whatever its rule: they are a Wow table's, whose owners and spaces an
     * analyst's description of them does not know.
     */
    @Suppress("LongParameterList")
    private suspend fun claims(
        catalog: WarehouseCatalog,
        database: String,
        table: String,
        uuid: String,
        rows: List<CatalogRow>,
        since: String? = null,
        adopted: Boolean = false,
        wowWriters: TrustedWriters = TrustedWriters.NONE,
    ): Claims {
        val own = rows.takeIf { it.isNotEmpty() }
            ?.let { CatalogTrust.governedBy(database, table, uuid, it, since, adopted) }
        val others = catalog.sameRows(database, table).mapNotNull { other ->
            val otherUuid = catalog.table(other.database, other.table)?.uuid
            val said = catalog.catalogRows(other.database, other.table, otherUuid).ifEmpty { return@mapNotNull null }
            val wow = rowsOfWow(database, table, other)
                .takeIf { CatalogTrust.describedByTrusted(said, wowWriters) }
            listOfNotNull(wow) +
                CatalogTrust.governedBy(other.database, other.table, otherUuid.orEmpty(), said, since, adopted)
                    .map { "$it $database.$table $SAME_ROWS" }
        }
        return Claims(own, others.takeIf { it.isNotEmpty() }?.flatten())
    }

    /** [writers] of an analyst's source, whose table may not have a Wow table's rows; none of a Wow source, which may. */
    private fun ofAnalyst(writers: TrustedWriters): TrustedWriters =
        if (state.kind == SourceKind.ANALYST) writers else TrustedWriters.NONE

    private fun rowsOfWow(database: String, table: String, other: WarehouseTableName): String =
        "The trusted wow_catalog row of ${other.database}.${other.table} describes it, and $database.$table $SAME_ROWS"

    /** Rejects drafting [table] when a trusted row describes another one that has its rows: that is the Wow source. */
    private suspend fun rejectRowsOfWow(table: WarehouseTable, catalog: WarehouseCatalog, writers: TrustedWriters) {
        catalog.sameRows(table.database, table.name).forEach { other ->
            val uuid = catalog.table(other.database, other.table)?.uuid
            val rows = catalog.catalogRows(other.database, other.table, uuid)
            if (CatalogTrust.describedByTrusted(rows, writers)) {
                reject(
                    SourceRejections.WOW_SOURCE,
                    "${rowsOfWow(table.database, table.name, other)} That one is the Wow source to read.",
                )
            }
        }
    }

    // Decision: a sync adopts, refuses or loses the row and follows the table, several kinds of event at once.
    @OnCommand(
        produces = [
            WowEnrichmentAdopted::class,
            WowEnrichmentRefused::class,
            WowEnrichmentLost::class,
            SourceTableChanged::class,
            SourceTableMissing::class,
        ],
    )
    suspend fun onSync(command: Command<SyncSource>, catalog: WarehouseCatalog, writers: TrustedWriters): Decision {
        val body = command.body
        val id = AnalyticsCatalogContext.sourceIdOf(catalog.connection, body.database, body.table)
        if (command.ref.id != id) {
            reject(
                SourceRejections.INVALID,
                "The source of ${body.database}.${body.table} is $id, not ${command.ref.id}."
            )
        }
        val table = catalog.table(body.database, body.table)
        if (table == null) {
            return if (state.exists && !state.missing) Decision.events(SourceTableMissing) else Decision.NoOp
        }
        val rows = catalog.catalogRows(body.database, body.table, table.uuid)
        val verdict = CatalogTrust.evaluate(table, rows, writers)
        if (verdict is CatalogTrust.Verdict.Trusted) {
            return SourceCatalogSync.syncTrusted(state, catalog, table, verdict) { writtenAt ->
                claims(catalog, table.database, table.name, table.uuid, rows, writtenAt, adopted = true).governedBy
            }
        }
        if (!state.exists) {
            return Decision.NoOp
        }
        // No row at all says nothing: what one said before holds until a row, or an approver, says otherwise.
        val since = SourceCatalogSync.effectiveWrittenAt(state.enrichment, rows)
        val baseGovernedBy = if (readByDefault()) {
            claims(catalog, table.database, table.name, table.uuid, rows, since, wowWriters = ofAnalyst(writers))
                .after(state.policyClaims())
        } else {
            emptyList()
        }
        val (ruleConflicts, tightened) = SourceCatalogSync.refusedTightening(state, table, verdict, since)
        val governedBy = (baseGovernedBy + ruleConflicts).distinct().sorted()
        val effectiveTable = table.hiddenBackingState?.let { hidden ->
            table.copy(
                readMode = TableReadMode.UNSUPPORTED,
                readProblem = "reads backing table [$hidden], which is not visible; grant SHOW TABLES on [$hidden]",
            )
        } ?: table
        val events = followed(effectiveTable, verdict, governedBy, tightened)
        return if (events.isEmpty()) Decision.NoOp else Decision.events(*events.toTypedArray())
    }

    @OnCommand
    fun onApprove(command: Command<ApproveSensitivityChange>): SensitivityChangeApproved {
        CatalogApprovals.requireVersion(command)
        val keys = command.body.keys.toSet()
        if (keys.isEmpty()) {
            reject(SourceRejections.INVALID, "An approval names the values it approves.")
        }
        keys.firstOrNull { it !in state.pending }?.let {
            reject(
                SourceRejections.INVALID,
                "$it is not pending review."
            )
        }
        return SensitivityChangeApproved(
            keys.toList(),
            SourceSensitivity.approve(state.sensitivity, state.claimed, keys)
        )
    }

    /** Whether the source's rows are read without an access policy: an analyst's, or a Wow one whose row says so. */
    private fun readByDefault(): Boolean =
        state.kind == SourceKind.ANALYST || state.enrichment?.access == CatalogTrust.DEFAULT_ACCESS

    /**
     * Approves the source for the datasets. The table's `wow_catalog` rows are read again: an analyst's source is refused
     * while one says an access policy decides the rows; of a Wow source, the approval ends what a sync recorded of such
     * a row once none says so, and ends nothing while one does.
     */
    // Decision: the approval, and the end of a refusal, two kinds of event.
    @OnCommand(produces = [SourceApproved::class, WowEnrichmentRefused::class])
    suspend fun onApproveSource(
        command: Command<ApproveSource>,
        catalog: WarehouseCatalog,
        writers: TrustedWriters,
    ): Decision {
        CatalogApprovals.requireVersion(command)
        if (state.status == SourceStatus.DRAFT) {
            reject(
                SourceRejections.INCOMPLETE,
                "${state.database}.${state.table} is a draft: it is reviewed before it is approved.",
            )
        }
        val live = if (state.kind == SourceKind.ANALYST || state.governedBy.isNotEmpty()) {
            governedNow(catalog, writers)
        } else {
            emptyList()
        }
        if (state.kind == SourceKind.ANALYST) rejectGoverned(live.ifEmpty { state.refusals })
        val events = buildList {
            val ended = state.governedBy.isNotEmpty() && live.isEmpty()
            if (ended) add(WowEnrichmentRefused(state.refusals))
            if (!state.approved) add(SourceApproved)
        }
        return if (events.isEmpty()) Decision.NoOp else Decision.events(*events.toTypedArray())
    }

    /**
     * What a known source records of its [table] that no trusted row describes, as the rules gave [verdict], of the
     * rows that say an access policy decides the table's or conflict with its rule ([governedBy]), and of any newer
     * refused trusted rows' tightening marks ([tightened]).
     */
    private fun followed(
        table: WarehouseTable,
        verdict: CatalogTrust.Verdict,
        governedBy: List<String>,
        tightened: List<FieldSensitivity> = emptyList(),
    ): List<Any> = buildList {
        if (SourceCatalogSync.tableChanged(state, table)) {
            val reopened = state.status == SourceStatus.REVIEWED && incomplete(table.columns) != null
            add(
                SourceTableChanged(
                    table.uuid,
                    table.tableEngine,
                    table.columns,
                    reopened,
                    table.readMode,
                    table.readProblem,
                ),
            )
        }
        if (state.kind == SourceKind.WOW) {
            if (!state.enrichmentLost) {
                add(WowEnrichmentLost((state.pending + state.claimed.map { it.keyOf() }).distinct()))
            }
            val reasons = (verdict as? CatalogTrust.Verdict.Refused)?.reasons ?: state.refusals
            if (reasons != state.refusals || governedBy != state.governedBy || tightened.isNotEmpty()) {
                add(WowEnrichmentRefused(reasons, governedBy, tightened))
            }
        } else if (governedBy != state.refusals) {
            add(WowEnrichmentRefused(governedBy))
        }
    }

    /** Why the analyst's source of [columns] is not complete, or null when it is; a tenantless one has no tenant. */
    private fun incomplete(columns: List<SourceColumn>): String? {
        val names = columns.mapTo(HashSet()) { it.name }
        if (!state.tenantless && (state.tenantColumn == null || state.tenantColumn !in names)) {
            return "The source declares no tenant column of its table."
        }
        val declared = listOfNotNull(state.ownerColumn, state.spaceColumn) + state.references.map { it.path }
        declared.firstOrNull { it !in names }?.let { return "The declared column $it is gone." }
        val unreviewed = columns.filter { isString(it.type) && state.sensitivityOf(it.name) == null }.map { it.name }
        return unreviewed.takeIf { it.isNotEmpty() }?.let { "The string columns $it are not reviewed." }
    }

    /**
     * Rejects describing a table, as an analyst, that [governedBy] says an access policy decides the rows of; [refused]
     * says why the catalog did not adopt its rows.
     */
    private fun rejectGoverned(governedBy: List<String>, refused: List<String> = emptyList()) {
        if (governedBy.isNotEmpty()) {
            val why = refused.takeIf { it.isNotEmpty() }
                ?.joinToString("; ", " The catalog does not adopt its rows: ", ".").orEmpty()
            reject(
                SourceRejections.WOW_SOURCE,
                "${governedBy.joinToString(" ")} So no analyst describes it: its service serves it, or the catalog " +
                    "adopts it from a trusted writer's row.$why",
            )
        }
    }

    /** Rejects a change to a source that is not an analyst's. */
    private fun analystOnly() {
        if (state.kind == SourceKind.WOW) {
            reject(
                SourceRejections.WOW_SOURCE,
                "${state.database}.${state.table} is a Wow source: its row describes it, which an analyst only tightens.",
            )
        }
    }

    @Suppress("NOTHING_TO_INLINE") // Inline like error(): the rejecting line is the caller's.
    private inline fun notFound(database: String, table: String): Nothing =
        reject(SourceRejections.TABLE_NOT_FOUND, "The warehouse has no table $database.$table to draft.")

    internal companion object {
        /** How a reason that another table's row gives ends ([claims]). */
        private const val SAME_ROWS = "has the same rows."

        private val STRING_TYPES = Regex("String|JSON|Object\\(|Dynamic|Variant")

        /**
         * Whether a column of the warehouse [type] holds text an analyst reviews ((b)): any type that holds a
         * string, a JSON document or a value of any type, wrapped or not (`Nullable(String)`, `Array(String)`,
         * `Map(String, …)`, `LowCardinality(String)`).
         */
        fun isString(type: String): Boolean = STRING_TYPES.containsMatchIn(type)
    }
}
