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

package me.ahoo.wow.elasticsearch.query

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.elasticsearch.ElasticsearchAccessPresence
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.policy.AccessFilters
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.tck.AccessFilterSpec
import org.junit.jupiter.api.Test

/**
 * The access filter contract on Elasticsearch's snapshot queries: a policy's filter pushed down to the `access`
 * object. The attributes' fields are mapped by their declared kinds before the records are stored, as a node maps them
 * as it loads the schema ([ElasticsearchPayload.Access]), so an attribute no record holds a value of is mapped too.
 */
class ElasticsearchAccessFilterTest : AccessFilterSpec() {
    private val queries = ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)

    override suspend fun store(type: AggregateType, records: List<AccessRecord>) {
        val store = ElasticsearchFixture.store().snapshots(type.context) as ElasticsearchSnapshotStore
        store.createIndex(type.name)
        schemaOf(type)
        records.forEach { store.save(snapshotOf(type, it)) }
    }

    private suspend fun schemaOf(type: AggregateType): QueryModelSchema {
        val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
        return DefaultQueryModelSchemaProvider(
            context,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, declaration())))),
            queries.binding(type).storage,
        ).schema()
    }

    @Test
    fun `a document written before the declared marker grants no is null, until it is written again`(): Unit =
        runBlocking {
            val record = AccessRecord("old", owner = "alice", values = mapOf("department" to null))
            store(type, listOf(record))
            // #7370: as a version before the marker wrote it, the attribute null and nothing declared.
            val forget = "ctx._source.remove('${ElasticsearchAccessPresence.NULL_FIELD}')"
            ElasticsearchFixture.client.updateByQuery { request ->
                request.index(ElasticsearchFixture.names.snapshots(type.context, type.name)).refresh(true)
                    .script { script -> script.source { it.scriptString(forget) } }
            }.await().updated().assert().isEqualTo(1L)
            val department = AccessAttribute.single<Document, String>("department", String::class.java)
            val isNull = AccessFilters.compile(AccessPredicate.Comparison(department, AccessOperator.IS_NULL)) {
                fieldOf(it.name)
            }
            val schema = schemaOf(type)
            suspend fun granted(): List<String> = binding(type).backend
                .list(QueryAdmission.Trusted.list(ListQuery(isNull, limit = 2), schema)).toList()
                .map { it.path("aggregateId").stringValue() }
            granted().assert().isEmpty()
            // Written again, by a rebuild of the snapshots: declared, null, granted.
            val store = ElasticsearchFixture.store().snapshots(type.context) as ElasticsearchSnapshotStore
            val snapshot = snapshotOf(type, record)
            val tag = checkNotNull(store.load(snapshot.ref)).tag
            store.rewrite(snapshot, tag).assert().isTrue()
            granted().assert().containsExactly("old")
        }

    /** A snapshot is never unstamped: its document always holds `access`, `{}` for none. */
    override val keepsUnstamped: Boolean = false

    override fun binding(type: AggregateType): QueryBackendBinding<QueryBackend> = queries.binding(type)
}
