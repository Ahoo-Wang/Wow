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

import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import java.security.MessageDigest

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
 * The trust rules of `wow_catalog`: a row is adopted only when every rule holds:
 *
 * 1. its `writer` is a [TrustedWriters] account, trusted for the row's context;
 * 2. its `table_uuid` is the table's current uuid, so a row of a table dropped and created again is not taken;
 * 3. its `columns_hash` is [columnsHash] of the table's current columns, so the table is the one the Sink describes.
 *
 * Of the rows that pass, the one written last is adopted: during a rolling upgrade several rows of one table stand side
 * by side, and the one that matches the physical columns wins. Without one, the reasons each row was refused.
 */
object CatalogTrust {
    /** What the rules made of a table's rows. */
    sealed interface Verdict {
        /** [row] is adopted. */
        data class Trusted(val row: CatalogRow) : Verdict

        /** No row passed, for [reasons]. */
        data class Refused(val reasons: List<String>) : Verdict

        /** The table has no row. */
        data object None : Verdict
    }

    fun evaluate(table: WarehouseTable, rows: List<CatalogRow>, writers: TrustedWriters): Verdict {
        val own = rows.filter { it.database == table.database && it.table == table.name }
        if (own.isEmpty()) {
            return Verdict.None
        }
        val hash = columnsHash(table.columns)
        val reasons = mutableListOf<String>()
        val trusted = own.filter { row ->
            val problem = when {
                !writers.trusts(row.writer, row.context) ->
                    "the writer ${row.writer} is not trusted for ${row.context}"
                row.tableUuid != table.uuid -> "the row is of the table ${row.tableUuid}, not ${table.uuid}"
                row.columnsHash != hash -> "the row expects other columns than the table has"
                else -> null
            }
            problem?.let { reasons += "${row.fingerprint.take(FINGERPRINT_PREFIX)}: $it" }
            problem == null
        }
        val adopted = trusted.maxByOrNull { it.writtenAt } ?: return Verdict.Refused(reasons.distinct().sorted())
        return Verdict.Trusted(adopted)
    }

    /**
     * What the [rows] of [database]'s [table], whose uuid is [uuid], say of an access policy, whoever wrote them: why an
     * analyst may not describe the table, empty when none says so. A claim that protects more is honoured without the
     * trust that adopting a row takes. A row is the table's by its name or by its uuid, which a rename keeps. Each writer's
     * last row is read: of the table as it is now, and, while the writer
     * has none of it (the sink writes one after it creates a table), of the one before, so a table created again ends no
     * claim. A row that does not say whether a policy decides the rows is read as a policy's, unless the same writer has
     * one that says: a node without a query engine knows less, not otherwise.
     *
     * With [since], when the row the catalog adopted was written, only a writer that wrote no earlier counts: the adopted
     * row says the default rule, and was the later word. While that row still describes the table ([adopted]), a row that
     * does not say is no word against it; once it does not, such a row keeps what its writer said before in force.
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
                val says = current.filter { it.access.isNotEmpty() }
                val heard = if (adopted) says else current
                (if (adopted) says else says.ifEmpty { current })
                    .maxWithOrNull(compareBy({ it.writtenAt }, { it.access != DEFAULT_ACCESS }))
                    ?.takeIf { since == null || heard.maxOf(CatalogRow::writtenAt) >= since }
            }
            .filter { it.access != DEFAULT_ACCESS }
            .map { row ->
                val says = if (row.access.isEmpty()) "does not say whether" else "says"
                val renamed = if (row.table == table) "" else ", which is $database.$table now"
                "The wow_catalog row of ${row.writer} $says the access policy of ${row.context}.${row.aggregate} " +
                    "decides the rows of ${row.database}.${row.table}$renamed."
            }.sorted()

    /**
     * The digest of [columns] a `wow_catalog` row's `columns_hash` is compared with: SHA-256, in lower-case hex, of
     * each column's `<name> <type>` as `system.columns` reads them, in order, one per line (as the Sink computes it).
     */
    fun columnsHash(columns: List<SourceColumn>): String =
        MessageDigest.getInstance("SHA-256")
            .digest(columns.joinToString("\n") { "${it.name} ${it.type}" }.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** Whether [uuid] is one table's: a database that gives its tables none has the same zeros for each. */
    private fun isTableUuid(uuid: String): Boolean = uuid.any { it != '0' && it != '-' }

    private const val FINGERPRINT_PREFIX = 12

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
