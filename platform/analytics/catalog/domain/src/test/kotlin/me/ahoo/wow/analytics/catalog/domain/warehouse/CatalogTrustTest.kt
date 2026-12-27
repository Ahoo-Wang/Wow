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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_TABLE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.stateRow
import org.junit.jupiter.api.Test

class CatalogTrustTest {
    private val writers = TrustedWriters.of(mapOf(SourceFixtures.SINK to listOf("shop")))

    @Test
    fun `a row should be adopted only from a trusted writer, of the table's uuid and columns`() {
        CatalogTrust.evaluate(STATE_TABLE, emptyList(), writers).assert().isEqualTo(CatalogTrust.Verdict.None)
        CatalogTrust.evaluate(STATE_TABLE, listOf(stateRow(table = STATE_TABLE.copy(name = "x"))), writers)
            .assert().isEqualTo(CatalogTrust.Verdict.None)
        val trusted = stateRow()
        CatalogTrust.evaluate(STATE_TABLE, listOf(trusted), writers).assert()
            .isEqualTo(CatalogTrust.Verdict.Trusted(trusted))
        val refused = CatalogTrust.evaluate(
            STATE_TABLE,
            listOf(
                stateRow(writer = "other"),
                stateRow(tableUuid = "uuid-x", fingerprint = "f2"),
                stateRow(
                    table = STATE_TABLE.copy(columns = listOf(SourceColumn("missing", "String"))),
                    fingerprint = "f3",
                ),
                stateRow(fingerprint = "f4").copy(columns = emptyList()),
            ),
            writers,
        ) as CatalogTrust.Verdict.Refused
        refused.reasons.assert().hasSize(4)
        refused.reasons.joinToString().assert()
            .contains("other is not trusted for shop")
            .contains("uuid-x")
            .contains("other columns")
            .contains("lists no columns")
        // A trusted writer of another context is not trusted for this one.
        CatalogTrust.evaluate(
            STATE_TABLE,
            listOf(trusted),
            TrustedWriters.of(mapOf(SourceFixtures.SINK to listOf("crm")))
        )
            .assert().isInstanceOf(CatalogTrust.Verdict.Refused::class.java)
        CatalogTrust.evaluate(STATE_TABLE, listOf(trusted), TrustedWriters.NONE)
            .assert().isInstanceOf(CatalogTrust.Verdict.Refused::class.java)
    }

    @Test
    fun `of the rows that match the table the latest should win`() {
        val old = stateRow(fingerprint = "old", writtenAt = "2026-10-19 09:00:00.000")
        val new = stateRow(fingerprint = "new", writtenAt = "2026-10-19 10:00:00.000")
        val mismatched = stateRow(fingerprint = "newest", writtenAt = "2026-10-19 11:00:00.000", tableUuid = "uuid-x")
        val verdict = CatalogTrust.evaluate(STATE_TABLE, listOf(new, mismatched, old), writers)
            as CatalogTrust.Verdict.Trusted
        verdict.row.assert().isEqualTo(new)
        verdict.trusted.assert().containsExactlyInAnyOrder(new, old)
    }

    @Test
    fun `a row should be adopted when every listed column matches by name and type in any order, even with extra table columns`() {
        val tableWithExtras = STATE_TABLE.copy(
            columns = STATE_TABLE.columns.reversed() + listOf(
                SourceColumn("removed_prop", "Nullable(String)"),
                SourceColumn("operator_col", "UInt64"),
            ),
        )
        val row = stateRow(table = STATE_TABLE)
        val verdict = CatalogTrust.evaluate(tableWithExtras, listOf(row), writers) as CatalogTrust.Verdict.Trusted
        verdict.row.assert().isEqualTo(row)

        // A type mismatch on any listed column is refused.
        val retyped = STATE_TABLE.copy(
            columns = STATE_TABLE.columns.map { if (it.name == "state") it.copy(type = "JSON") else it },
        )
        val refused = CatalogTrust.evaluate(retyped, listOf(row), writers) as CatalogTrust.Verdict.Refused
        refused.reasons.single().assert().contains("other columns")
        refused.refusedTrusted.single().row.assert().isEqualTo(row)

        // A row without a column list is refused.
        val noColumns = row.copy(columns = emptyList())
        val refusedEmpty = CatalogTrust.evaluate(STATE_TABLE, listOf(noColumns), writers)
            as CatalogTrust.Verdict.Refused
        refusedEmpty.reasons.single().assert().contains("lists no columns")

        // Equal writtenAt tie-breaks deterministically: policy beats default, explicit access beats empty, then fingerprint.
        val sameTime = "2026-10-19 10:00:00.000"
        val defaultRow = stateRow(fingerprint = "fp-b", writtenAt = sameTime, access = "default")
        val emptyAccessRow = stateRow(fingerprint = "fp-a", writtenAt = sameTime, access = "")
        val policyRowA = stateRow(fingerprint = "fp-a", writtenAt = sameTime, access = "policy")
        val policyRowB = stateRow(fingerprint = "fp-b", writtenAt = sameTime, access = "policy")
        val tiedPolicy = CatalogTrust.evaluate(
            STATE_TABLE,
            listOf(defaultRow, emptyAccessRow, policyRowA, policyRowB),
            writers,
        ) as CatalogTrust.Verdict.Trusted
        tiedPolicy.row.assert().isEqualTo(policyRowB)
    }

    @Test
    fun `a row should speak of the table it names in its database, or has the uuid of`() {
        val row = stateRow(access = "policy")
        fun governedBy(row: CatalogRow) =
            CatalogTrust.governedBy(STATE_TABLE.database, STATE_TABLE.name, STATE_TABLE.uuid, listOf(row))
        governedBy(row).assert().hasSize(1)
        governedBy(row.copy(tableUuid = "uuid-x")).assert().hasSize(1)
        governedBy(row.copy(table = "other")).single().assert().contains("which is analytics.shop__order__state now")
        governedBy(row.copy(table = "other", tableUuid = "uuid-x")).assert().isEmpty()
        governedBy(row.copy(database = "other", tableUuid = "uuid-x")).assert().isEmpty()
    }

    @Test
    fun `the columns hash should be the Sink's`() {
        // SHA-256 of "id String\nstate String", as ClickHouseCatalog.columnsHash computes it.
        val expected = java.security.MessageDigest.getInstance(
            "SHA-256"
        ).digest("id String\nstate String".toByteArray())
            .joinToString("") { "%02x".format(it) }
        CatalogTrust.columnsHash(listOf(SourceColumn("id", "String"), SourceColumn("state", "String"))).assert()
            .isEqualTo(expected)
    }

    @Test
    fun `malformed catalog rows are refused per-row without blocking valid rows or policy claims`() {
        val malformedTrusted = stateRow(fingerprint = "fp-bad-pt", writtenAt = "2026-10-19 11:00:00.000")
            .copy(
                parseProblems = listOf(
                    "Invalid wow_catalog column [path_types] for [analytics.shop__order__state] written by [wow_sink]: is not valid JSON.",
                ),
            )
        val malformedColumnsTrusted = stateRow(fingerprint = "fp-bad-cols", writtenAt = "2026-10-19 11:30:00.000")
            .copy(
                columns = emptyList(),
                parseProblems = listOf(
                    "Invalid wow_catalog column [columns] for [analytics.shop__order__state] written by [wow_sink]: must be a JSON array.",
                    "Invalid wow_catalog column [declared_paths] for [analytics.shop__order__state] written by [wow_sink]: must be a JSON array.",
                ),
            )
        val validTrusted = stateRow(fingerprint = "fp-good", writtenAt = "2026-10-19 10:00:00.000")
        val malformedUntrusted = stateRow(
            writer = "rogue",
            fingerprint = "fp-rogue",
            writtenAt = "2026-10-19 12:00:00.000",
            access = "policy",
        ).copy(
            parseProblems = listOf(
                "Invalid wow_catalog column [sensitive] for [analytics.shop__order__state] written by [rogue]: entry [0] field 'mask' is not valid JSON.",
            ),
        )

        // Trusted malformed row alone becomes Verdict.Refused with refusedTrusted entry (never adopted).
        val onlyBad = CatalogTrust.evaluate(STATE_TABLE, listOf(malformedTrusted), writers)
            as CatalogTrust.Verdict.Refused
        onlyBad.reasons.single().assert().contains("fp-bad-pt", "path_types", "wow_sink")
        onlyBad.refusedTrusted.single().row.assert().isEqualTo(malformedTrusted)

        // A row with malformed columns reports its parseProblems ahead of empty-columns refusal.
        val badCols = CatalogTrust.evaluate(STATE_TABLE, listOf(malformedColumnsTrusted), writers)
            as CatalogTrust.Verdict.Refused
        badCols.reasons.single().assert()
            .contains("fp-bad-cols", "columns", "declared_paths")
            .doesNotContain("lists no columns")

        // Alongside a valid trusted row, the valid row is adopted while malformed trusted rows stay in refusedTrusted.
        val mixed = CatalogTrust.evaluate(
            STATE_TABLE,
            listOf(validTrusted, malformedTrusted, malformedColumnsTrusted, malformedUntrusted),
            writers,
        ) as CatalogTrust.Verdict.Trusted
        mixed.row.assert().isEqualTo(validTrusted)
        mixed.refusedTrusted.map { it.row }.assert().containsExactly(malformedTrusted, malformedColumnsTrusted)

        // An untrusted writer's malformed row carrying a policy claim is still honored by governedBy.
        CatalogTrust.governedBy(
            STATE_TABLE.database,
            STATE_TABLE.name,
            STATE_TABLE.uuid,
            listOf(validTrusted, malformedUntrusted),
        ).single().assert().contains("rogue", "access policy")
    }

    @Test
    fun `a row of another format should be adopted from no one and be a policy's claim whatever its access says`() {
        fun governedBy(vararg rows: CatalogRow, since: String? = null, adopted: Boolean = false) =
            CatalogTrust.governedBy(
                STATE_TABLE.database,
                STATE_TABLE.name,
                STATE_TABLE.uuid,
                rows.toList(),
                since,
                adopted
            )

        val known = stateRow()
        for (format in listOf(2, 0, CatalogTrust.UNREADABLE_FORMAT)) {
            val row = stateRow(fingerprint = "newer").copy(format = format)
            val refused = CatalogTrust.evaluate(STATE_TABLE, listOf(row), writers) as CatalogTrust.Verdict.Refused
            refused.reasons.single().assert().contains("newer", "format", "does not support")
            refused.refusedTrusted.single().row.assert().isEqualTo(row)
            // Beside a row it reads, the catalog adopts that one and still says what it refused.
            val mixed = CatalogTrust.evaluate(STATE_TABLE, listOf(row, known), writers) as CatalogTrust.Verdict.Trusted
            mixed.row.assert().isEqualTo(known)
            mixed.refusedTrusted.single().row.assert().isEqualTo(row)

            // Written at once with the known row it is the last word, adopted or not, whatever it says of access.
            for (access in listOf("default", "policy", "")) {
                val claims = row.copy(access = access)
                governedBy(
                    claims
                ).single().assert().contains("format", "the access policy of shop.order decides the rows")
                governedBy(claims, known).assert().hasSize(1)
                governedBy(claims, known, since = known.writtenAt, adopted = true).assert().hasSize(1)
            }
            AccessRuleSignature.of(row).assert().isNotEqualTo(AccessRuleSignature.of(known))
            CatalogTrust.accessRuleConflict(row, "shop", "order").assert().contains("format", "cannot be compared")
        }
        // The writer went back to the format this version reads: its later row is its last word.
        governedBy(stateRow().copy(format = 2), stateRow(writtenAt = "2026-10-19 10:00:01.000")).assert().isEmpty()
    }

    @Test
    fun `a table should be a Wow table while a trusted account's row describes it, or the one it was before`() {
        fun described(vararg rows: CatalogRow, writers: TrustedWriters = this.writers) =
            CatalogTrust.describedByTrusted(rows.toList(), writers)

        described().assert().isFalse()
        described(stateRow()).assert().isTrue()
        described(stateRow(writer = "other")).assert().isFalse()
        described(stateRow(), writers = TrustedWriters.NONE).assert().isFalse()
        described(stateRow(tableUuid = "uuid-before")).assert().isTrue()
        // What an account that is not trusted writes of the table as it is now ends no claim of the one before.
        described(stateRow(tableUuid = "uuid-before"), stateRow(writer = "other")).assert().isTrue()
        described(stateRow(tableUuid = "uuid-before", writer = "other"), stateRow(writer = "other")).assert().isFalse()
        described(stateRow().copy(format = 2, columns = emptyList())).assert().isTrue()
    }

    @Test
    fun `no warehouse should have no table`(): Unit = runBlocking {
        val none = WarehouseCatalog.NONE
        none.connection.assert().isEqualTo("none")
        none.databases.assert().isEmpty()
        none.table("db", "t").assert().isNull()
        none.catalogRows("db", "t").assert().isEmpty()
        none.catalogRows("db", "t", "u").assert().isEmpty()
        none.sameRows("db", "t").assert().isEmpty()
        none.watchSnapshot().assert().isEmpty()
    }
}
