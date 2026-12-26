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

package me.ahoo.wow.postgres.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.tck.QueryBackendSpec
import me.ahoo.wow.query.tck.SnapshotAggregationCases.Companion.OUT_OF_RANGE_REFUSED
import me.ahoo.wow.query.tck.SnapshotDateBucketCases.Companion.GAP_MID_HOUR
import me.ahoo.wow.query.tck.SnapshotDateBucketCases.Companion.GAP_MID_UNIT
import me.ahoo.wow.query.tck.SnapshotMatrixCases
import me.ahoo.wow.query.tck.SnapshotValueComparisonCases.Companion.OTHER_KIND_MISSING
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test

/**
 * The query backend contract against a PostgreSQL database whose default collation is ICU's `en-US`, a linguistic
 * order (`a` before `B`, `é` before `f`): an order that followed the database's collation, not the code points every
 * backend orders text by, would differ here (#9024). The fixture's database, of the Alpine image's libc locale, orders
 * text by code point too.
 */
class PostgresIcuLocaleQueryBackendTest : QueryBackendSpec() {
    // PostgreSQL on another collation, matching PostgreSQL's entry in the reference rounding table.
    override val matrixColumn: String = "postgres"

    override suspend fun store(snapshots: List<SnapshotRecord>) {
        val store = PostgresSnapshotStore(PostgresIcuDatabase.dataSource, type.context).also { it.createSchema() }
        snapshots.forEach { store.save(it) }
    }

    // As on the default locale's database (PostgresSnapshotQueryBackendTest): date_trunc falls back to the pre-gap
    // key (<= the record) when a unit's local start lies inside a gap.
    // Its statements bind as many values, and its text holds no NUL either.
    override val semanticDivergences: Set<String> = setOf(
        GAP_MID_HOUR,
        GAP_MID_UNIT,
        OUT_OF_RANGE_REFUSED,
        SnapshotMatrixCases.MANY_LONG_LIST_REFUSED,
        SnapshotMatrixCases.NUL_TEXT_REFUSED,
        OTHER_KIND_MISSING,
    )

    override fun binding(type: AggregateType): QueryBackendBinding<QueryBackend> =
        checkNotNull(PostgresSnapshotQueryStorage(PostgresIcuDatabase.dataSource, type.context).binding(type))

    @Test
    fun `the database should collate by ICU's en-US`() {
        PostgresIcuDatabase.dataSource.connection.use { connection ->
            // PostgreSQL 15–16 store the ICU locale in pg_database.daticulocale; PostgreSQL 17 renamed it to datlocale.
            val localeColumn = if (connection.metaData.databaseMajorVersion >= PG_DATLOCALE_MAJOR) {
                "datlocale"
            } else {
                "daticulocale"
            }
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT datlocprovider, $localeColumn FROM pg_database WHERE datname = current_database()",
                ).use { rows ->
                    rows.next().assert().isTrue()
                    (rows.getString(1) to rows.getString(2)).assert().isEqualTo("i" to "en-US")
                }
            }
        }
    }

    private companion object {
        const val PG_DATLOCALE_MAJOR = 17
    }
}
