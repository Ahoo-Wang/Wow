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
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentLost
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentRefused
import me.ahoo.wow.analytics.catalog.api.source.keyOf
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogRow
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseCatalog
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTable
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
 *   describes the table, or none says so. No dataset reads a Wow source either whose own row says the default rule reads
 *   its rows, while a row written no earlier says a policy decides them; once no trusted row describes it, one that does
 *   not say counts too. Refusals, adoptions and losses are events: the audit.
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
        val rows = catalog.catalogRows(body.database, body.table)
        val verdict = CatalogTrust.evaluate(table, rows, writers)
        if (verdict is CatalogTrust.Verdict.Trusted) {
            reject(
                SourceRejections.WOW_SOURCE,
                "${table.database}.${table.name} is described by its trusted wow_catalog row: it is a Wow source.",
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
        val problem = when (state.kind) {
            SourceKind.ANALYST -> fields.firstOrNull { field ->
                field.event.isNotEmpty() || state.columns.none { it.name == field.path }
            }?.let { "${it.keyOf()} is not a column of ${state.table}: an analyst's source is reviewed by column." }

            SourceKind.WOW -> fields.firstNotNullOfOrNull { field ->
                state.sensitivityOf(field.keyOf())?.takeIf { SourceSensitivity.loosens(it, field) }
            }?.let { current ->
                val mask = current.strategy ?: "${current.keepPrefix}/${current.keepSuffix}"
                reject(
                    SourceRejections.LOOSENING,
                    "${current.keyOf()} is ${current.level} ($mask): a Wow source's value is only tightened.",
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

    private fun reviewChanged(field: FieldSensitivity): Boolean =
        field != state.sensitivityOf(field.keyOf()) || (field.level != null && state.isSyntheticRollup(field))

    /**
     * Marks the analyst's source reviewed. The table's `wow_catalog` rows are read again: while one says an access policy
     * decides the rows it is refused, and once none does, the review ends what a sync recorded of one before.
     */
    // Decision: the review, and the end of a refusal, two kinds of event.
    @OnCommand(produces = [SourceReviewed::class, WowEnrichmentRefused::class])
    suspend fun onMarkReviewed(
        @Suppress("UNUSED_PARAMETER") command: MarkSourceReviewed,
        catalog: WarehouseCatalog,
    ): Decision {
        analystOnly()
        if (state.missing) {
            reject(SourceRejections.TABLE_MISSING, "${state.database}.${state.table} is gone.")
        }
        rejectGoverned(governedNow(catalog))
        val released = WowEnrichmentRefused(emptyList()).takeIf { state.refusals.isNotEmpty() }
        if (state.status == SourceStatus.REVIEWED) {
            return if (released == null) Decision.NoOp else Decision.events(released)
        }
        incomplete(state.columns)?.let {
            reject(SourceRejections.INCOMPLETE, it)
        }
        return if (released == null) Decision.events(SourceReviewed) else Decision.events(released, SourceReviewed)
    }

    /** What the rows of the source's table, as it is now, say of an access policy ([claims]). */
    private suspend fun governedNow(catalog: WarehouseCatalog): List<String> {
        val uuid = catalog.table(state.database, state.table)?.uuid ?: state.tableUuid
        val rows = catalog.catalogRows(state.database, state.table)
        val adopted = state.kind == SourceKind.WOW && !state.enrichmentLost
        return claims(catalog, state.database, state.table, uuid, rows, state.enrichment?.writtenAt, adopted).governedBy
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
     * last adopted was written if any, which still describes the table when [adopted].
     */
    private suspend fun claims(
        catalog: WarehouseCatalog,
        database: String,
        table: String,
        uuid: String,
        rows: List<CatalogRow>,
        since: String? = null,
        adopted: Boolean = false,
    ): Claims {
        val own = rows.takeIf { it.isNotEmpty() }
            ?.let { CatalogTrust.governedBy(database, table, uuid, it, since, adopted) }
        val others = catalog.sameRows(database, table).mapNotNull { other ->
            val said = catalog.catalogRows(other.database, other.table).ifEmpty { return@mapNotNull null }
            val otherUuid = catalog.table(other.database, other.table)?.uuid.orEmpty()
            CatalogTrust.governedBy(other.database, other.table, otherUuid, said, since, adopted)
                .map { "$it $database.$table $SAME_ROWS" }
        }
        return Claims(own, others.takeIf { it.isNotEmpty() }?.flatten())
    }

    /** Rejects drafting [table] when a trusted row describes another one that has its rows: that is the Wow source. */
    private suspend fun rejectRowsOfWow(table: WarehouseTable, catalog: WarehouseCatalog, writers: TrustedWriters) {
        catalog.sameRows(table.database, table.name).forEach { name ->
            val other = catalog.table(name.database, name.table) ?: return@forEach
            val verdict = CatalogTrust.evaluate(other, catalog.catalogRows(name.database, name.table), writers)
            if (verdict is CatalogTrust.Verdict.Trusted) {
                reject(
                    SourceRejections.WOW_SOURCE,
                    "The trusted wow_catalog row of ${other.database}.${other.name} describes it, and " +
                        "${table.database}.${table.name} $SAME_ROWS That one is the Wow source to read.",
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
        val rows = catalog.catalogRows(body.database, body.table)
        val verdict = CatalogTrust.evaluate(table, rows, writers)
        if (verdict is CatalogTrust.Verdict.Trusted) {
            val row = verdict.row
            val governedBy = if (row.access == CatalogTrust.DEFAULT_ACCESS) {
                claims(catalog, table.database, table.name, table.uuid, rows, row.writtenAt, adopted = true).governedBy
            } else {
                emptyList()
            }
            return adopted(catalog.connection, catalog.engine, table, row, governedBy)
        }
        if (!state.exists) {
            return Decision.NoOp
        }
        // No row at all says nothing: what one said before holds until a row, or an approver, says otherwise.
        val governedBy = if (readByDefault()) {
            claims(catalog, table.database, table.name, table.uuid, rows, state.enrichment?.writtenAt)
                .after(state.policyClaims())
        } else {
            emptyList()
        }
        val events = followed(table, verdict, governedBy)
        return if (events.isEmpty()) Decision.NoOp else Decision.events(*events.toTypedArray())
    }

    @OnCommand
    fun onApprove(command: ApproveSensitivityChange): SensitivityChangeApproved? {
        val keys = command.keys.ifEmpty { state.pending }.toSet()
        keys.firstOrNull { it !in state.pending }?.let {
            reject(
                SourceRejections.INVALID,
                "$it is not pending review."
            )
        }
        if (keys.isEmpty()) {
            return null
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
    @Suppress("UnusedParameter") // The command has no body: its type is what the function handles.
    @OnCommand(produces = [SourceApproved::class, WowEnrichmentRefused::class])
    suspend fun onApproveSource(command: ApproveSource, catalog: WarehouseCatalog): Decision {
        if (state.status == SourceStatus.DRAFT) {
            reject(
                SourceRejections.INCOMPLETE,
                "${state.database}.${state.table} is a draft: it is reviewed before it is approved.",
            )
        }
        if (state.kind == SourceKind.ANALYST) rejectGoverned(governedNow(catalog).ifEmpty { state.refusals })
        val events = buildList {
            val ended = state.governedBy.isNotEmpty() && governedNow(catalog).isEmpty()
            if (ended) add(WowEnrichmentRefused(state.refusals))
            if (!state.approved) add(SourceApproved)
        }
        return if (events.isEmpty()) Decision.NoOp else Decision.events(*events.toTypedArray())
    }

    /**
     * What a known source records of its [table] that no trusted row describes, as the rules gave [verdict], and of the
     * rows that say an access policy decides the table's ([governedBy]).
     */
    private fun followed(
        table: WarehouseTable,
        verdict: CatalogTrust.Verdict,
        governedBy: List<String>,
    ): List<Any> = buildList {
        if (table.uuid != state.tableUuid || table.columns != state.columns || state.missing) {
            val reopened = state.status == SourceStatus.REVIEWED && incomplete(table.columns) != null
            add(SourceTableChanged(table.uuid, table.tableEngine, table.columns, reopened))
        }
        if (state.kind == SourceKind.WOW) {
            if (!state.enrichmentLost) {
                add(WowEnrichmentLost((state.pending + state.claimed.map { it.keyOf() }).distinct()))
            }
            val reasons = (verdict as? CatalogTrust.Verdict.Refused)?.reasons ?: state.refusals
            if (reasons != state.refusals || governedBy != state.governedBy) {
                add(WowEnrichmentRefused(reasons, governedBy))
            }
        } else if (governedBy != state.refusals) {
            add(WowEnrichmentRefused(governedBy))
        }
    }

    /** Whether the source is of [table] as it is, with [row] adopted. */
    private fun follows(table: WarehouseTable, row: CatalogRow): Boolean =
        state.kind == SourceKind.WOW && !state.enrichmentLost && !state.missing &&
            state.enrichment?.fingerprint == row.fingerprint && state.enrichment?.writtenAt == row.writtenAt &&
            state.enrichment?.accessAttributes == row.accessAttributes &&
            state.enrichment?.accessPolicyMode == row.accessPolicyMode &&
            state.enrichment?.accessPolicyDigest == row.accessPolicyDigest &&
            state.enrichment?.accessPolicyRule == row.accessPolicyRule &&
            state.tableUuid == table.uuid && state.columns == table.columns &&
            state.declaredPaths == row.declaredPaths

    /** Adopts the trusted [row] of [table], and records the rows that say a policy decides its rows ([governedBy]). */
    private fun adopted(
        connection: String,
        engine: String,
        table: WarehouseTable,
        row: CatalogRow,
        governedBy: List<String>,
    ): Decision {
        val claims = WowEnrichmentRefused(emptyList(), governedBy)
        if (follows(table, row)) {
            return if (governedBy == state.governedBy) Decision.NoOp else Decision.events(claims)
        }
        val claimed = SourceSensitivity.claimed(row.sensitive, table.columns)
        val (sensitivity, pending) = SourceSensitivity.adopt(state.sensitivity, state.claimed, claimed, state.pending)
        val adopted = WowEnrichmentAdopted(
            connection = connection,
            engine = engine,
            database = table.database,
            table = table.name,
            tableUuid = table.uuid,
            tableEngine = table.tableEngine,
            columns = table.columns,
            enrichment = WowEnrichment(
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
            ),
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
        )
        return if (governedBy.isEmpty()) Decision.events(adopted) else Decision.events(adopted, claims)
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
