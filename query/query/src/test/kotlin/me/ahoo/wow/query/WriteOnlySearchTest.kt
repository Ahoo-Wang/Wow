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
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.boundSchemaFixture
import me.ahoo.wow.query.schema.objectFixture
import me.ahoo.wow.query.schema.scalarFixture
import org.junit.jupiter.api.Test

/**
 * A model-wide search matches every field the store makes searchable, which the model cannot name (#7711): a store's
 * text index may hold a write-only property's stored value (MongoDB's over a wildcard text index), so a model that
 * removes a name admits no model-wide search, as one with a value that must not be compared admits none. A search
 * that names its fields is held to each field, and a removed name is none.
 */
class WriteOnlySearchTest {
    private fun state(removed: Set<String>) =
        QueryValueSchema(QueryValueKind.OBJECT, properties = mapOf("name" to scalarFixture()), removedNames = removed)

    /** The model of [state] beside a plain object, under `state`, that a store can search across. */
    private fun model(state: QueryValueSchema) = boundSchemaFixture(
        objectFixture("aggregateId" to scalarFixture(), "state" to state),
        capabilities = setOf(QueryCapability.FULL_TEXT_TERMS),
    )

    private fun searched(state: QueryValueSchema): QueryViolation? = try {
        QueryAdmission.Trusted.count(CountQuery(SearchFilter("1234")), model(state))
        null
    } catch (error: QuerySchemaValidationException) {
        error.violation
    }

    @Test
    fun `a model that removes a name admits no model-wide search`() {
        searched(state(emptySet())).assert().isNull()
        searched(state(setOf("pin"))).assert().isEqualTo(QueryViolation.ModelSearchUnsupported)
        // A removal in one variant, as one event's body of the events model holds one: the model removes a name.
        val union = QueryValueSchema(
            QueryValueKind.UNION,
            alternatives = listOf(
                QueryValueSchema(
                    QueryValueKind.OBJECT,
                    properties = mapOf("name" to scalarFixture()),
                    removedNames = setOf("pin"),
                    variant = "Issued",
                ),
                QueryValueSchema(
                    QueryValueKind.OBJECT,
                    properties = mapOf("pin" to scalarFixture()),
                    variant = "Shown",
                ),
            ),
        )
        searched(objectFixture("payload" to union)).assert().isEqualTo(QueryViolation.ModelSearchUnsupported)
    }
}
