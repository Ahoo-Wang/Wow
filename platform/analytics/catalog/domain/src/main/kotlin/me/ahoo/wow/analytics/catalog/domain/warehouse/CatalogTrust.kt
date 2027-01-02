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

package me.ahoo.wow.analytics.catalog.domain.warehouse

import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.HexFormat

/**
 * Which warehouse accounts the catalog trusts to describe the tables of which contexts
 * (`wow.analytics.catalog.trusted-writers`): the account the Wow Sink of those contexts inserts as. The service binds
 * it from its configuration.
 */
fun interface TrustedWriters {
    /** Whether a `wow_catalog` row [writer] wrote is trusted to describe a table of [context]. */
    fun trusts(writer: String, context: String): Boolean

    companion object {
        /** Trusts nobody: no `wow_catalog` row is adopted. */
        @JvmField
        val NONE: TrustedWriters = TrustedWriters { _, _ -> false }

        /** Trusts each account of [writers] for the contexts it lists. */
        @JvmStatic
        fun of(writers: Map<String, Collection<String>>): TrustedWriters {
            val trusted = writers.mapValues { it.value.toSet() }
            return TrustedWriters { writer, context -> context in trusted[writer].orEmpty() }
        }
    }
}

/**
 * The row-level access rule of a `wow_catalog` row or adopted [WowEnrichment]: two rows agree on row access when their
 * `access`, policy mode, digest, canonical rule, and (when governed) access attributes match, both read from a row of
 * the [format] the catalog supports: what a row of another format says of access cannot be told, so it agrees with none.
 */
internal data class AccessRuleSignature(
    val access: String,
    val mode: String,
    val digest: String,
    val rule: String,
    val attributes: List<SourceAccessAttribute>,
    val format: Int = CatalogTrust.SUPPORTED_FORMAT,
) {
    companion object {
        fun of(row: CatalogRow): AccessRuleSignature = AccessRuleSignature(
            access = row.access,
            mode = row.accessPolicyMode,
            digest = row.accessPolicyDigest,
            rule = row.accessPolicyRule,
            attributes = if (row.access == CatalogTrust.DEFAULT_ACCESS) emptyList() else row.accessAttributes,
            format = row.format,
        )

        fun of(enrichment: WowEnrichment): AccessRuleSignature = AccessRuleSignature(
            access = enrichment.access,
            mode = enrichment.accessPolicyMode,
            digest = enrichment.accessPolicyDigest,
            rule = enrichment.accessPolicyRule,
            attributes = if (enrichment.access == CatalogTrust.DEFAULT_ACCESS) emptyList() else enrichment.accessAttributes,
        )
    }
}

/**
 * The trust rules of `wow_catalog`: a row is adopted only when every rule holds:
 *
 * 1. its `writer` is a [TrustedWriters] account, trusted for the row's context;
 * 2. its `table_uuid` is the table's current uuid, so a row of a table dropped and created again is not taken;
 * 3. its `format` is [SUPPORTED_FORMAT]: what a row of another format protects may be something this version ignores;
 * 4. its `columns` list is non-empty and every `(name, type)` it lists is present in the table's current columns with
 *    the same type, in any order, so extra columns on the table (retained columns of a removed property, rolled-back
 *    columns, or operator-added columns) do not block adoption while datasets are restricted to the listed columns.
 *
 * Of the rows that pass, the one written last is the candidate to adopt, while all passing rows and any refused rows
 * from trusted writers of the same table are returned so the source can enforce monotonic access-policy rules and
 * tighten sensitivity marks from newer refused rows.
 */
object CatalogTrust {
    /** A trusted writer's row of the current table that failed row or column validation, paired with its refusal [reason]. */
    data class RefusedRow(val row: CatalogRow, val reason: String)

    /** What the rules made of a table's rows. */
    sealed interface Verdict {
        /**
         * [row] is the latest matching row; [trusted] are all matching rows of the table; [refusedTrusted] are any
         * rows from trusted writers of this table that failed row or column validation.
         */
        data class Trusted(
            val row: CatalogRow,
            val trusted: List<CatalogRow> = listOf(row),
            val refusedTrusted: List<RefusedRow> = emptyList(),
        ) : Verdict

        /**
         * No row passed, for [reasons]; [refusedTrusted] are any rows from trusted writers of this table that failed
         * row or column validation.
         */
        data class Refused(
            val reasons: List<String>,
            val refusedTrusted: List<RefusedRow> = emptyList(),
        ) : Verdict

        /** The table has no row. */
        data object None : Verdict
    }

    /** Deterministic ordering of matching rows: latest `writtenAt`, preferring policy over default/empty, then fingerprint. */
    internal val ROW_ORDER: Comparator<CatalogRow> = compareBy(
        { it.writtenAt },
        { it.access != DEFAULT_ACCESS },
        { it.access.isNotEmpty() },
        { it.fingerprint },
    )

    fun evaluate(table: WarehouseTable, rows: List<CatalogRow>, writers: TrustedWriters): Verdict {
        val own = rows.filter { it.database == table.database && it.table == table.name }
        if (own.isEmpty()) {
            return Verdict.None
        }
        val actual = table.columns.associate { it.name to it.type }
        val reasons = mutableListOf<String>()
        val refusedTrusted = mutableListOf<RefusedRow>()
        val trusted = own.filter { row ->
            val trustedWriter = writers.trusts(row.writer, row.context)
            val sameTable = row.tableUuid == table.uuid
            val problem = when {
                !trustedWriter -> "the writer ${row.writer} is not trusted for ${row.context}"
                !sameTable -> "the row is of the table ${row.tableUuid}, not ${table.uuid}"
                row.format != SUPPORTED_FORMAT -> "the row has ${unsupportedFormat(row)}"
                row.parseProblems.isNotEmpty() -> row.parseProblems.joinToString(" ")
                row.columns.isEmpty() -> "the row lists no columns"
                !matchesColumns(row, actual) -> "the row expects other columns than the table has"
                else -> null
            }
            if (problem != null) {
                val formatted = "${row.fingerprint.take(FINGERPRINT_PREFIX)}: $problem"
                reasons += formatted
                if (trustedWriter && sameTable) {
                    refusedTrusted += RefusedRow(row, formatted)
                }
            }
            problem == null
        }
        val adopted = trusted.maxWithOrNull(ROW_ORDER)
            ?: return Verdict.Refused(reasons.distinct().sorted(), refusedTrusted)
        return Verdict.Trusted(adopted, trusted, refusedTrusted)
    }

    /** Whether every column in [row] is present in [actual] with its exact ClickHouse type, in any order. */
    private fun matchesColumns(row: CatalogRow, actual: Map<String, String>): Boolean =
        row.columns.isNotEmpty() && row.columns.all { actual[it.name] == it.type }

    /** Describes an access-rule disagreement between a trusted row [row] and the adopted row of [context].[aggregate]. */
    internal fun accessRuleConflict(row: CatalogRow, context: String, aggregate: String): String {
        val writer = "The wow_catalog row of ${row.writer} (${row.fingerprint.take(FINGERPRINT_PREFIX)})"
        return if (row.format != SUPPORTED_FORMAT) {
            "$writer has ${unsupportedFormat(row)}: its access policy for $context.$aggregate cannot be compared with " +
                "the one of the adopted row of ${row.database}.${row.table}."
        } else {
            "$writer declares a different access policy for $context.$aggregate than the adopted row of " +
                "${row.database}.${row.table}."
        }
    }

    /** Names the format of [row], which this version does not read. */
    private fun unsupportedFormat(row: CatalogRow): String =
        (if (row.format == UNREADABLE_FORMAT) "an unreadable format" else "the format ${row.format}") +
            ", which this catalog does not support"

    /**
     * What the [rows] of [database]'s [table], whose uuid is [uuid], say of an access policy, whoever wrote them: why an
     * analyst may not describe the table, empty when none says so. A claim that protects more is honoured without the
     * trust that adopting a row takes. A row is the table's by its name or by its uuid, which a rename keeps. Each writer's
     * last row is read: of the table as it is now, and, while the writer
     * has none of it (the sink writes one after it creates a table), of the one before, so a table created again ends no
     * claim. A row that does not say whether a policy decides the rows is read as a policy's, unless the same writer has
     * one that says: a node without a query engine knows less, not otherwise.
     *
     * With [since], when the row the catalog adopted was last written, only a writer whose latest row is within
     * [LIVENESS_WINDOW] of [since] (or newer) counts: the adopted row says the default rule, and a stale writer's row
     * ages out once the running service's refreshes move past the window. While that row still describes the table
     * ([adopted]), a row that does not say is no word against it; once it does not, such a row keeps what its writer
     * said before in force.
     *
     * A row of another format than [SUPPORTED_FORMAT] says something this version cannot read, whatever its `access` reads
     * as: it is a policy's, adopted or not, and it is the last word of two its writer wrote at once.
     */
    fun governedBy(
        database: String,
        table: String,
        uuid: String,
        rows: List<CatalogRow>,
        since: String? = null,
        adopted: Boolean = false,
    ): List<String> =
        rows.filter { it.database == database && it.table == table || it.tableUuid == uuid && isTableUuid(uuid) }
            .groupBy { it.writer }.values.mapNotNull { written ->
                val current = written.filter { it.tableUuid == uuid }.ifEmpty { written }
                val says = current.filter { it.access.isNotEmpty() || it.format != SUPPORTED_FORMAT }
                val heard = if (adopted) says else current
                (if (adopted) says else says.ifEmpty { current })
                    .maxWithOrNull(
                        compareBy({ it.writtenAt }, { it.format != SUPPORTED_FORMAT }, { it.access != DEFAULT_ACCESS }),
                    )
                    ?.takeIf { since == null || isWithinLivenessWindow(heard.maxOf(CatalogRow::writtenAt), since) }
            }
            .filter { it.access != DEFAULT_ACCESS || it.format != SUPPORTED_FORMAT }
            .map { row ->
                val says = when {
                    row.format != SUPPORTED_FORMAT -> "has ${unsupportedFormat(row)}, so it counts as saying that"
                    row.access.isEmpty() -> "does not say whether"
                    else -> "says"
                }
                val renamed = if (row.table == table) "" else ", which is $database.$table now"
                "The wow_catalog row of ${row.writer} $says the access policy of ${row.context}.${row.aggregate} " +
                    "decides the rows of ${row.database}.${row.table}$renamed."
            }.sorted()

    /**
     * Whether one of a table's [rows] is from an account of [writers] trusted for the row's context, so that the table is
     * a Wow table: any row marks it, of the table as it is now or of one before it that was dropped or renamed, so a table
     * created again is one still, whatever an account that is not trusted writes of the new one. Whether the catalog can
     * adopt the row is not asked.
     */
    fun describedByTrusted(rows: List<CatalogRow>, writers: TrustedWriters): Boolean =
        rows.any { writers.trusts(it.writer, it.context) }

    /**
     * Whether [writtenAt] is within [LIVENESS_WINDOW] of (or newer than) [referenceAt]. Unparseable timestamps fall
     * back to lexicographic comparison (`writtenAt >= referenceAt`).
     */
    internal fun isWithinLivenessWindow(writtenAt: String, referenceAt: String): Boolean {
        val refInstant = parseWrittenAt(referenceAt)
        val rowInstant = if (refInstant != null) parseWrittenAt(writtenAt) else null
        return if (refInstant != null && rowInstant != null) {
            !Duration.between(rowInstant, refInstant).minus(LIVENESS_WINDOW).isPositive
        } else {
            writtenAt >= referenceAt
        }
    }

    internal fun parseWrittenAt(value: String): Instant? =
        value.takeIf { it.isNotBlank() }?.let { text ->
            runCatching { WRITTEN_AT_FORMAT.parse(text, Instant::from) }
                .recoverCatching { Instant.parse(text) }
                .getOrNull()
        }

    /**
     * The digest of [columns] computed as SHA-256, in lower-case hex, of each column's `<name> <type>` in order, one
     * per line (as the Sink computes it).
     */
    fun columnsHash(columns: List<SourceColumn>): String = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256")
            .digest(columns.joinToString("\n") { "${it.name} ${it.type}" }.toByteArray(Charsets.UTF_8)),
    )

    /** Whether [uuid] is one table's: a database that gives its tables none has the same zeros for each. */
    private fun isTableUuid(uuid: String): Boolean = uuid.any { it != '0' && it != '-' }

    /** Rows within three 15-minute sink refresh intervals of the reference timestamp count as live. */
    internal val LIVENESS_WINDOW: Duration = Duration.ofMinutes(45)

    private val WRITTEN_AT_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss[.SSS]").withZone(ZoneOffset.UTC)

    private const val FINGERPRINT_PREFIX = 12

    /** The `format` of the `wow_catalog` rows this version reads; a row of another one is refused, never adopted. */
    const val SUPPORTED_FORMAT: Int = 1

    /** The [CatalogRow.format] of a row whose `format` is no integer. */
    const val UNREADABLE_FORMAT: Int = -1

    /** The `access` of a row whose aggregate's rows are read by their scope's columns, not by an access policy. */
    internal const val DEFAULT_ACCESS: String = "default"
}

/**
 * Answers whether the catalog knows an aggregate, which an analyst's column may refer to ((b)): one a
 * Wow source of the catalog is of. The service binds it to the catalog's own snapshot query.
 */
fun interface KnownAggregates {
    suspend fun knows(context: String, aggregate: String): Boolean

    /**
     * Whether [context].[name] is taken by an aggregate a serving node knows (either a local aggregate of the host or
     * one a Wow source is of), so no dataset may take that name.
     */
    suspend fun taken(context: String, name: String): Boolean = knows(context, name)
}
