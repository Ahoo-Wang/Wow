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

package me.ahoo.wow.mongo.query

import com.mongodb.client.model.Collation
import com.mongodb.client.model.IndexOptions
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.spi.Ddl
import org.bson.Document
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Which index under another name MongoDB counts as a planned one, held against the server: one exactly as planned
 * stands as it (MongoDB would refuse to build the planned one beside it, code 85); one MongoDB counts as the same but
 * with another option is not taken, and the build is refused naming it; one MongoDB counts as another is built beside.
 */
class MongoQueryIndexSpecificationTest {
    private val database = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
    private val admin = MongoLogFixture.client.getDatabase(ADMIN)
    private val name = "it_spec_" + UUID.randomUUID().toString().replace("-", "").take(12)
    private val collection = database.getCollection(name).also { it.insertOne(Document("deleted", false)) }

    /** The planned index: two fields in its partial filter, so another order of them is the same filter. */
    private val index = MongoQueryIndex.managed(
        "ctx",
        "order",
        "ix_marker",
        listOf("tenant_id", "access_null", "_id"),
        collection = name,
        partial = Document("deleted", false).append("access_null", Document("\$exists", true)),
    )

    private fun manage(): QueryIndexReport =
        MongoQueryIndexManagement.manage(database, admin, Ddl.AUTO, name, listOf(index))

    private fun names(): List<String> = collection.listIndexes().map { it.getString("name") }.toList()

    /** An index of the operator's of the planned keys, its partial filter's fields in the other order, with [options]. */
    private fun operatorIndex(options: IndexOptions = IndexOptions()) {
        val filter = Document("access_null", Document("\$exists", true)).append("deleted", false)
        collection.createIndex(index.keyDocument(), options.name(OPERATOR).partialFilterExpression(filter))
    }

    @Test
    fun `an index exactly as planned under another name should stand as the planned one, reported by its own name`() {
        operatorIndex()
        manage().assert().isEqualTo(QueryIndexReport.NONE)
        names().assert().contains(OPERATOR).doesNotContain(index.name)
        MongoQueryIndexManagement.dropUnplanned(database, admin, Ddl.AUTO, name, listOf(index)).assert().isEmpty()
        names().assert().contains(OPERATOR)
    }

    @Test
    fun `an index exactly as planned that names an ignored option or a flag set false should stand as the planned one`() {
        operatorIndex(IndexOptions().background(true).unique(false))
        manage().assert().isEqualTo(QueryIndexReport.NONE)
        names().assert().contains(OPERATOR).doesNotContain(index.name)
    }

    @Test
    fun `an index MongoDB counts as the planned one but hidden should refuse the build, naming it`() {
        operatorIndex(IndexOptions().hidden(true))
        assertThrownBy<IllegalStateException> { manage() }
            .hasMessageContaining("Drop $OPERATOR").hasMessageContaining(index.name)
        names().assert().doesNotContain(index.name)
    }

    @Test
    fun `an index of the planned keys and filter but unique should be another, the planned one built beside it`() {
        operatorIndex(IndexOptions().unique(true))
        manage().created.assert().containsExactly(index.name)
        names().assert().contains(OPERATOR, index.name)
    }

    @Test
    fun `an index of the planned keys and filter but another collation should be another, built beside it`() {
        operatorIndex(IndexOptions().collation(Collation.builder().locale("en").build()))
        manage().created.assert().containsExactly(index.name)
        names().assert().contains(OPERATOR, index.name)
    }

    private companion object {
        const val OPERATOR = "ops_marker"
    }
}
