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

package me.ahoo.wow.query.tck

import kotlinx.coroutines.flow.toList
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.chunks
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec.Companion.ID
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ArrayNode
import java.math.BigDecimal
import java.time.Instant
import java.util.Base64

/**
 * Dataset key-type binding and system-filter operand coercion contract (`M2-C3`):
 * - integer identity, tenant, owner, and space keys match canonical ASCII integer strings (`0|-?[1-9][0-9]*`);
 * - non-canonical strings match no rows (and drop out of `IdsFilter`), while `NOR` over an impossible key keeps all
 *   rows and `NOR` over a real key excludes it;
 * - boolean, decimal, float, and temporal scope keys are refused at schema binding; non-string/non-integer identity
 *   keys still order rows while refusing `IdFilter` / `IdsFilter`.
 */
@WowSpi
abstract class DatasetKeyCases internal constructor() : DatasetMatrixCases() {
    @Test
    @Suppress("LongMethod")
    fun `integer dataset keys match canonical system filter text and reject non-canonical forms`() = blocking {
        val intKeys = target(INT_KEYS, owner = OWNER, space = SPACE)
        val byId = listOf(Sort(QueryField(ID), Sort.Direction.ASC))
        suspend fun ids(filter: me.ahoo.wow.api.query.FilterExpression): List<Long> =
            intKeys.list(ListQuery(filter, sort = byId)).map { it.path(ID).longValue() }

        // Canonical integer text matches across every system filter.
        ids(IdFilter("1")).assert().containsExactly(1L)
        ids(IdFilter("0")).assert().containsExactly(0L)
        ids(IdFilter("-2")).assert().containsExactly(-2L)
        ids(IdsFilter(listOf("1", "-2"))).assert().containsExactly(-2L, 1L)
        ids(TenantIdFilter("10")).assert().containsExactly(-2L, 0L, 1L)
        ids(OwnerIdFilter("100")).assert().containsExactly(1L, 3L)
        ids(SpaceIdFilter("200")).assert().containsExactly(0L, 1L, 3L)

        // Non-canonical forms match nothing on every system filter (no aliasing, no 400/500).
        val nonCanonical = listOf(
            "",
            "abc",
            " 1",
            "1 ",
            "+1",
            "01",
            "-0",
            "1.0",
            "1e0",
            "\u0661",
        )
        nonCanonical.forEach { bad ->
            ids(IdFilter(bad)).assert().describedAs("id=$bad").isEmpty()
            ids(TenantIdFilter(bad)).assert().describedAs("tenant=$bad").isEmpty()
            ids(OwnerIdFilter(bad)).assert().describedAs("owner=$bad").isEmpty()
            ids(SpaceIdFilter(bad)).assert().describedAs("space=$bad").isEmpty()
        }

        // IdsFilter retains canonical values and drops non-canonical entries.
        ids(IdsFilter(listOf("1", "abc", "01", "+1"))).assert().containsExactly(1L)
        ids(IdsFilter(listOf("abc", "01"))).assert().isEmpty()

        // NOR over an impossible key matches all rows; NOR over a real key excludes that row.
        ids(NorFilter(listOf(IdFilter("abc")))).assert().containsExactly(-2L, 0L, 1L, 3L)
        ids(NorFilter(listOf(IdFilter("1")))).assert().containsExactly(-2L, 0L, 3L)

        // List, offset page, cursor, and stream walk integer keys cleanly in both directions.
        val page = intKeys.backend.paged(
            QueryAdmission.Trusted.paged(
                PagedQuery(MatchAllFilter, sort = byId, pagination = Pagination(1, 2)),
                intKeys.schema,
            ),
        )
        page.list.map { it.path(ID).longValue() }.assert().containsExactly(-2L, 0L)

        if (intKeys.schema.storage.paging.keyset != SupportMode.NONE) {
            listOf(Sort.Direction.ASC, Sort.Direction.DESC).forEach { dir ->
                val sort = listOf(Sort(QueryField(ID), dir))
                val walked = mutableListOf<Long>()
                var cursor: String? = null
                do {
                    val cPage = intKeys.backend.cursor(
                        QueryAdmission.Trusted.cursor(
                            CursorQuery(MatchAllFilter, sort = sort, size = 2, cursor = cursor),
                            intKeys.schema,
                        ),
                    )
                    walked += cPage.list.map { it.path(ID).longValue() }
                    cursor = cPage.nextCursor
                } while (cursor != null && walked.size <= MAX_LIST)
                val expected = if (dir == Sort.Direction.ASC) listOf(-2L, 0L, 1L, 3L) else listOf(3L, 1L, 0L, -2L)
                walked.assert().describedAs("cursor walk $dir").isEqualTo(expected)

                val streamed = intKeys.backend.chunks(
                    QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, sort = sort, size = 2), intKeys.schema),
                    limit = 10,
                ).toList().map { it.record.path(ID).longValue() }
                streamed.assert().describedAs("stream walk $dir").isEqualTo(expected)
            }
        }
    }

    @Test
    fun `boolean, decimal, float, and temporal scope keys are refused at schema binding`() = blocking {
        val badScopeTypes = listOf(
            "bool" to DatasetColumn.Type.BOOLEAN,
            "dec" to DatasetColumn.Type.DECIMAL,
            "flt" to DatasetColumn.Type.FLOAT,
            "date" to DatasetColumn.Type.DATE,
        )
        badScopeTypes.forEach { (suffix, colType) ->
            val badTenant = DatasetTable(
                name = "bad_tenant_$suffix",
                columns = listOf(
                    DatasetColumn(ID, DatasetColumn.Type.STRING),
                    DatasetColumn(TENANT_COLUMN.path, colType),
                ),
                rows = emptyList(),
            )
            assertThrows<QuerySchemaValidationException> {
                target(badTenant)
            }

            val badOwner = DatasetTable(
                name = "bad_owner_$suffix",
                columns = listOf(
                    DatasetColumn(ID, DatasetColumn.Type.STRING),
                    DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                    DatasetColumn(OWNER, colType),
                ),
                rows = emptyList(),
            )
            assertThrows<QuerySchemaValidationException> {
                target(badOwner, owner = OWNER, space = null)
            }
        }
    }

    @Test
    fun `decimal and temporal identity keys still order rows while refusing ID and IDS system filters`(): Unit =
        blocking {
            val dateIdentity = target(DATE_IDENTITY)
            dateIdentity.list(ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField(ID), Sort.Direction.ASC))))
                .assert().hasSize(2)
            assertThrows<QuerySchemaValidationException> {
                QueryAdmission.Trusted.list(ListQuery(IdFilter("2025-01-01T00:00:00Z")), dateIdentity.schema)
            }
            assertThrows<QuerySchemaValidationException> {
                QueryAdmission.Trusted.list(ListQuery(IdsFilter(listOf("2025-01-01T00:00:00Z"))), dateIdentity.schema)
            }

            val decimalIdentity = target(DECIMAL_IDENTITY)
            decimalIdentity.list(ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField(ID), Sort.Direction.ASC))))
                .assert().hasSize(2)
            assertThrows<QuerySchemaValidationException> {
                QueryAdmission.Trusted.list(ListQuery(IdFilter("1.50")), decimalIdentity.schema)
            }
        }

    @Test
    fun `mismatched cursor payloads are rejected while nullable keys resume`() = blocking {
        val intKeys = target(INT_KEYS, owner = OWNER, space = SPACE)
        assumeSupported(intKeys.schema.storage.paging.keyset, "storage.paging.keyset", "keyset pages")

        fun replaceFirstSlot(token: String, replace: (ArrayNode) -> Unit): String {
            val bytes = Base64.getUrlDecoder().decode(token)
            val header = bytes.copyOf(17)
            val array = WowJson.mapper.readTree(bytes.copyOfRange(17, bytes.size)) as ArrayNode
            replace(array)
            return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(header + WowJson.mapper.writeValueAsBytes(array))
        }

        val byId = listOf(Sort(QueryField(ID), Sort.Direction.ASC))
        suspend fun assertInvalid(target: Target, token: String) {
            val query = QueryAdmission.Trusted.cursor(
                CursorQuery(MatchAllFilter, sort = byId, size = 1, cursor = token),
                target.schema,
            )
            assertThrows<QueryRequestException> { target.backend.cursor(query) }
                .violation.assert().isEqualTo(QueryViolation.InvalidCursor)
        }

        val intToken = intKeys.backend.cursor(
            QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, sort = byId, size = 1), intKeys.schema),
        ).nextCursor!!
        assertInvalid(intKeys, replaceFirstSlot(intToken) { it.set(0, "abc") })
        assertInvalid(intKeys, replaceFirstSlot(intToken) { it.set(0, true) })
        if (QueryCapability.PRESENCE !in intKeys.schema.field(QueryField(ID))!!.capabilities) {
            assertInvalid(intKeys, replaceFirstSlot(intToken) { it.setNull(0) })
        }

        val strToken = orders.backend.cursor(
            QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, sort = byId, size = 1), orders.schema),
        ).nextCursor!!
        assertInvalid(orders, replaceFirstSlot(strToken) { it.set(0, 42) })
        assertInvalid(orders, replaceFirstSlot(strToken) { it.set(0, false) })
        if (QueryCapability.PRESENCE !in orders.schema.field(QueryField(ID))!!.capabilities) {
            assertInvalid(orders, replaceFirstSlot(strToken) { it.setNull(0) })
        }

        // Unreadable temporal cursor position is refused as InvalidCursor across every dataset backend.
        val dateTarget = target(DATE_IDENTITY)
        val dateToken = dateTarget.backend.cursor(
            QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, sort = byId, size = 1), dateTarget.schema),
        ).nextCursor!!
        assertInvalid(dateTarget, replaceFirstSlot(dateToken) { it.set(0, "not-a-date") })

        // A nullable key still resumes cleanly from a null position where the store orders cursors by it.
        val nullableTarget = target(NULLABLE_KEY)
        val rankCaps = nullableTarget.schema.field(QueryField(RANK))!!.capabilities
        if (QueryCapability.PRESENCE in rankCaps && QueryCapability.CURSOR_SORT in rankCaps) {
            val byRank = listOf(Sort(QueryField(RANK), Sort.Direction.ASC))
            val walked = mutableListOf<String>()
            var cursor: String? = null
            do {
                val page = nullableTarget.backend.cursor(
                    QueryAdmission.Trusted.cursor(
                        CursorQuery(MatchAllFilter, sort = byRank, size = 1, cursor = cursor),
                        nullableTarget.schema,
                    ),
                )
                walked += page.list.map { it.path(ID).stringValue() }
                cursor = page.nextCursor
            } while (cursor != null)
            walked.assert().containsExactly("a", "b", "c")
        }
    }

    /**
     * An identity is only declared: a dataset may repeat one within a tenant. A page that ends between two records of
     * one key would skip the second, so a cursor and a stream that meet them fail; sorted apart, they are read
     * (#11665).
     */
    @Test
    fun `records sharing one identity fail a cursor and a stream instead of skipping one`() = blocking {
        val repeated = target(REPEATED)
        assumeSupported(repeated.schema.storage.paging.keyset, "storage.paging.keyset", "keyset pages")
        fun admitted(field: QueryField<*>, size: Int) = QueryAdmission.Trusted.cursor(
            CursorQuery(MatchAllFilter, sort = listOf(Sort(field, Sort.Direction.ASC)), size = size),
            repeated.schema,
        )
        suspend fun refused(what: String, read: suspend () -> Unit) {
            val failure = runCatching { read() }.exceptionOrNull()
            failure.assert().describedAs(what).isInstanceOf(QueryExecutionException::class.java)
        }
        // The page ends between the two, ends after them, and holds every record.
        listOf(1, 2, 3).forEach { size ->
            refused("cursor of $size") { repeated.backend.cursor(admitted(CITY, size)) }
            refused("stream by $size") { repeated.backend.chunks(admitted(CITY, size)).toList() }
        }
        repeated.backend.chunks(admitted(LABEL, 1)).toList().map { it.record.path(LABEL.path).stringValue() }
            .assert().containsExactly("first", "second", "third")
        Unit
    }

    private companion object {
        const val OWNER = "owner_id"
        const val SPACE = "space_id"
        const val RANK = "rank"

        val NULLABLE_KEY = DatasetTable(
            name = "nullable_key",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.STRING),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                DatasetColumn(RANK, DatasetColumn.Type.INTEGER, nullable = true),
            ),
            rows = listOf(
                mapOf(ID to "a", TENANT_COLUMN.path to "t1", RANK to null),
                mapOf(ID to "b", TENANT_COLUMN.path to "t1", RANK to null),
                mapOf(ID to "c", TENANT_COLUMN.path to "t1", RANK to 10L),
            ),
        )

        val INT_KEYS = DatasetTable(
            name = "int_keys",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.INTEGER),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.INTEGER),
                DatasetColumn(OWNER, DatasetColumn.Type.INTEGER),
                DatasetColumn(SPACE, DatasetColumn.Type.INTEGER),
            ),
            rows = listOf(
                mapOf(ID to -2L, TENANT_COLUMN.path to 10L, OWNER to 101L, SPACE to 201L),
                mapOf(ID to 0L, TENANT_COLUMN.path to 10L, OWNER to 102L, SPACE to 200L),
                mapOf(ID to 1L, TENANT_COLUMN.path to 10L, OWNER to 100L, SPACE to 200L),
                mapOf(ID to 3L, TENANT_COLUMN.path to 20L, OWNER to 100L, SPACE to 200L),
            ),
        )

        val DATE_IDENTITY = DatasetTable(
            name = "date_identity",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.DATE),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
            ),
            rows = listOf(
                mapOf(ID to Instant.parse("2025-01-01T00:00:00Z"), TENANT_COLUMN.path to "t1"),
                mapOf(ID to Instant.parse("2025-01-02T00:00:00Z"), TENANT_COLUMN.path to "t1"),
            ),
        )

        val DECIMAL_IDENTITY = DatasetTable(
            name = "decimal_identity",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.DECIMAL),
                DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
            ),
            rows = listOf(
                mapOf(ID to BigDecimal("1.50"), TENANT_COLUMN.path to "t1"),
                mapOf(ID to BigDecimal("2.50"), TENANT_COLUMN.path to "t1"),
            ),
        )

        val LABEL = QueryField("label")

        /** One tenant's records of one city, two of which share an identity: only their labels tell them apart. */
        val REPEATED = DatasetTable(
            name = "repeated_identities",
            columns = listOf(ID, TENANT_COLUMN.path, CITY.path, LABEL.path)
                .map { DatasetColumn(it, DatasetColumn.Type.STRING) },
            rows = listOf("b" to "third", "a" to "second", "a" to "first").map { (id, label) ->
                mapOf(ID to id, TENANT_COLUMN.path to "t1", CITY.path to "Hangzhou", LABEL.path to label)
            },
        )
    }
}
