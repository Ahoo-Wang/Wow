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

package me.ahoo.wow.analytics.catalog.server

import me.ahoo.wow.analytics.catalog.api.source.SourceKind
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.domain.warehouse.CatalogTrust
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.analytics.catalog.domain.warehouse.WarehouseTableInfo
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Whether a sync of [table] would leave its source as the catalog holds it ([held]), told from what one watch pass
 * lists of the table and of its `wow_catalog` rows ([changeToken]) alone. Whatever cannot be told so says no, and the
 * table is synced: a sync too many changes nothing, one left out would leave a source as it is no more.
 */
internal fun matchesHeld(
    held: HeldCatalogSource,
    table: WarehouseTableInfo,
    changeToken: String?,
    writers: TrustedWriters,
): Boolean {
    val sameTable = held.tableUuid.isNotEmpty() && held.tableUuid == table.uuid && held.tableEngine == table.tableEngine
    // A table whose read mode was told without its hidden backing table lists it (`:hidden=`), and never matches.
    val sameReads = held.readState.isNotEmpty() && held.readState == table.readState &&
        held.columnsHash.isNotEmpty() && held.columnsHash == table.columns
    val undisputed = held.refusals.isEmpty() && held.governedBy.isEmpty() && !held.enrichmentLost
    return sameTable && sameReads && undisputed && when (held.kind) {
        SourceKind.ANALYST -> changeToken.isNullOrEmpty()
        SourceKind.WOW -> matchesAdopted(held, changeToken.orEmpty(), writers)
    }
}

/**
 * Whether the row the Wow source [held] adopted is still trusted by [writers] and the only one of its table, which
 * [changeToken] ends its own rows' part with (`sole` of `ClickHouseCatalogProtocol.catalogChangesSql`).
 */
private fun matchesAdopted(held: HeldCatalogSource, changeToken: String, writers: TrustedWriters): Boolean {
    val enrichment = held.enrichment ?: return false
    if (!writers.trusts(enrichment.writer, enrichment.context)) return false
    if (changeToken.startsWith(UUID_CLAIM_PREFIX) || "|$UUID_CLAIM_PREFIX" in changeToken) return false
    val own = when {
        '=' !in changeToken -> changeToken
        // The rows of the tables that have its rows (`<table>=<token>`) follow: they decide nothing of a source its own
        // row says a policy governs, and may refuse any other.
        enrichment.access == POLICY_ACCESS -> changeToken.substringBefore('=').substringBeforeLast('|', "")
        else -> return false
    }
    val sole = sha256(
        listOf(
            enrichment.writer,
            enrichment.fingerprint,
            enrichment.access,
            CatalogTrust.SUPPORTED_FORMAT.toString(),
            held.tableUuid,
        ).joinToString("\u0000"),
    )
    // `<written_at>|<rows>|<sole>`: without a sole row the last part is missing.
    return own.count { it == '|' } == 2 && own.endsWith("|$sole")
}

/** Prefix attached by `ClickHouseWarehouseCatalog` when a `wow_catalog` row matches this table's UUID under another name. */
private const val UUID_CLAIM_PREFIX = "uuid="

/** The `access` of an adopted row whose aggregate is read by an access policy of its own ([WowEnrichment.access]). */
private const val POLICY_ACCESS = "policy"

/** The SHA-256 of [text]'s UTF-8 bytes in lower-case hex, as `lower(hex(SHA256(...)))` gives it in ClickHouse. */
private fun sha256(text: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

/**
 * What the catalog holds of the source of [table], in the words a watch pass lists a table in, so the two can be
 * compared: its [tableUuid] and [tableEngine]; its [readState], `<mode>` or `<mode>:<problem>`; the [columnsHash] of its
 * columns, empty when it has none; and, of its [kind], the [enrichment] it adopted, or lost ([enrichmentLost]), and
 * what disputes it ([refusals], [governedBy]).
 */
data class HeldCatalogSource(
    val table: String,
    val tableUuid: String,
    val tableEngine: String,
    val readState: String,
    val columnsHash: String,
    val kind: SourceKind,
    val enrichment: WowEnrichment? = null,
    val enrichmentLost: Boolean = false,
    val refusals: List<String> = emptyList(),
    val governedBy: List<String> = emptyList(),
)

/**
 * The sources the catalog holds: the tables of a connection's database it holds a source of that it has not marked
 * missing, which the watcher compares with what the warehouse lists when it starts.
 */
fun interface CatalogSources {
    suspend fun present(connection: String, database: String): Set<String>

    /** By each table of [present], what the catalog holds of its source; null when that is not known. */
    suspend fun held(connection: String, database: String): Map<String, HeldCatalogSource?> =
        present(connection, database).associateWith { null }
}
