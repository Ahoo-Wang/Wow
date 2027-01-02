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

package me.ahoo.wow.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.tieBreakerDirection
import me.ahoo.wow.query.backend.withUniqueSort
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class CursorQueriesTest {
    @Test
    fun `unique sort normalization must not interpret backend field names`() {
        val field = QueryField("_score")
        listOf(Sort(field, Sort.Direction.ASC))
            .withUniqueSort(listOf(QueryField("aggregateId"))).first().field.assert().isEqualTo(field)
    }

    @Test
    fun `should append unique sort once`() {
        listOf(Sort(QueryField("version"), Sort.Direction.DESC))
            .withUniqueSort(listOf(QueryField("aggregateId"))).assert().containsExactly(
                Sort(QueryField("version"), Sort.Direction.DESC),
                Sort(QueryField("aggregateId"), Sort.Direction.DESC),
            )
    }

    @Test
    fun `the key ends a sort in the direction of its last field, ascending for none`() {
        emptyList<Sort>().tieBreakerDirection().assert().isEqualTo(Sort.Direction.ASC)
        listOf(Sort(QueryField("a"), Sort.Direction.DESC), Sort(QueryField("b"), Sort.Direction.ASC))
            .tieBreakerDirection().assert().isEqualTo(Sort.Direction.ASC)
        listOf(Sort(QueryField("a"), Sort.Direction.ASC), Sort(QueryField("b"), Sort.Direction.DESC))
            .tieBreakerDirection().assert().isEqualTo(Sort.Direction.DESC)
        emptyList<Sort>().withUniqueSort(listOf(QueryField("id"))).assert()
            .containsExactly(Sort(QueryField("id"), Sort.Direction.ASC))
    }

    @Test
    fun `admission rejects a duplicate or overflowing effective cursor sort with the unified sort codes`() {
        val schema = gatewaySchema()
        fun admitCursor(vararg fields: String) = QueryAdmission.Trusted.cursor(
            CursorQuery(MatchAllFilter, sort = fields.map { Sort(QueryField(it), Sort.Direction.ASC) }),
            schema,
        )
        val cursorDuplicate = assertThrows<QueryRequestException> { admitCursor("id", "id") }.code
        val listDuplicate = assertThrows<QuerySchemaValidationException> {
            QueryAdmission.Trusted.list(
                ListQuery(MatchAllFilter, sort = listOf("id", "id").map { Sort(QueryField(it), Sort.Direction.ASC) }),
                schema,
            )
        }.violation!!.code
        cursorDuplicate.assert().isEqualTo(QueryErrorCodes.SORT_FIELD_DUPLICATE)
        listDuplicate.assert().isEqualTo(cursorDuplicate)
        // The identity tie-breaker counts: Sort.MAX_FIELDS other fields overflow once it is appended.
        assertThrows<QueryRequestException> {
            admitCursor(*Array(Sort.MAX_FIELDS) { "field$it" })
        }.code.assert().isEqualTo(QueryErrorCodes.SORT_TOO_MANY)
    }
}
