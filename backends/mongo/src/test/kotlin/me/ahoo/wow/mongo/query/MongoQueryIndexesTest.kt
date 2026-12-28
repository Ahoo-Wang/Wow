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

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.store.QueryIndexNames
import me.ahoo.wow.spi.Ddl
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

// A wrong assumption about a build or a stop fails its row, never holds the test task.
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MongoQueryIndexesTest {
    private val schema = MongoQueryTestSchemas.SCHEMA

    private fun plan(vararg declarations: QueryIndexDeclaration): List<MongoQueryIndex> =
        MongoQueryIndexes.plan("shop", "order", QueryIndexPlan.of(schema, declarations.toList()))

    /** The index as `listIndexes` reports it, its fingerprint left out: `<stem>__wq_*`. */
    private fun MongoQueryIndex.spec(): String {
        QueryIndexNames.isManaged(name).assert().isTrue()
        return toString().replace(Regex("__wq_[0-9a-f]{16}"), "__wq_*")
    }

    @Test
    fun `each declared index leads with the tenant over the snapshots not deleted, the scope indexes left to the store`() {
        val indexes =
            plan(QueryIndexDeclaration("ix_order_state_name", listOf("state.name", "ownerId", "state.amount")))
        indexes.map { it.spec() }.assert().containsExactly(
            """wow_snapshot__shop__order.ix_order_state_name__wq_* """ +
                """{"tenant_id": 1, "state.name": 1, "owner_id": 1, "state.amount": 1, "_id": 1} """ +
                """partialFilterExpression {"deleted": false}""",
        )
        indexes.last().collection.assert().isEqualTo("wow_snapshot__shop__order")
        // The tenant leads once and the key ends it; a multi-valued key is indexed (multikey) when it is the only one.
        plan(QueryIndexDeclaration("ix_keywords", listOf("tenantId", "state.keywords"))).last().keys
            .assert().containsExactly("tenant_id", "state.keywords", "_id")
    }

    @Test
    fun `descending keys after the leading one emit -1 in keyDocument and align _id with the last key (#8864)`() {
        val descLast = plan(
            QueryIndexDeclaration(
                "ix_status_amount_desc",
                listOf("state.status", "state.amount"),
                setOf("state.amount")
            ),
        ).single()
        descLast.spec().assert().isEqualTo(
            """wow_snapshot__shop__order.ix_status_amount_desc__wq_* """ +
                """{"tenant_id": 1, "state.status": 1, "state.amount": -1, "_id": -1} """ +
                """partialFilterExpression {"deleted": false}""",
        )
        // Middle key descending, last key ascending -> _id stays ascending (1).
        val ascLast = plan(
            QueryIndexDeclaration(
                "ix_mixed",
                listOf("state.status", "state.amount", "state.name"),
                setOf("state.amount"),
            ),
        ).single()
        ascLast.spec().assert().isEqualTo(
            """wow_snapshot__shop__order.ix_mixed__wq_* """ +
                """{"tenant_id": 1, "state.status": 1, "state.amount": -1, "state.name": 1, "_id": 1} """ +
                """partialFilterExpression {"deleted": false}""",
        )
        // Changing direction produces a distinct managed name (fingerprint).
        val asc = plan(QueryIndexDeclaration("ix_status_amount", listOf("state.status", "state.amount"))).single()
        val desc = plan(
            QueryIndexDeclaration("ix_status_amount", listOf("state.status", "state.amount"), setOf("state.amount")),
        ).single()
        desc.name.assert().isNotEqualTo(asc.name)
    }

    @Test
    fun `non-leading aggregateId expands to _id then aggregate_id while leading aggregateId stays unexpanded (#11590)`() {
        val statusOnly = plan(QueryIndexDeclaration("ix_status", listOf("state.status"))).single()
        val statusIdAsc = plan(QueryIndexDeclaration("ix_status_id", listOf("state.status", "aggregateId"))).single()
        val statusIdDesc = plan(
            QueryIndexDeclaration("ix_status_id_desc", listOf("state.status", "aggregateId"), setOf("aggregateId")),
        ).single()
        val idOnly = plan(QueryIndexDeclaration("ix_id", listOf("aggregateId"))).single()
        val idStatus = plan(QueryIndexDeclaration("ix_id_status", listOf("aggregateId", "state.status"))).single()

        statusIdAsc.spec().assert().isEqualTo(
            """wow_snapshot__shop__order.ix_status_id__wq_* {"tenant_id": 1, "state.status": 1, "_id": 1, "aggregate_id": 1} """ +
                """partialFilterExpression {"deleted": false}""",
        )
        statusIdDesc.spec().assert().isEqualTo(
            """wow_snapshot__shop__order.ix_status_id_desc__wq_* {"tenant_id": 1, "state.status": 1, "_id": -1, "aggregate_id": -1} """ +
                """partialFilterExpression {"deleted": false}""",
        )
        idOnly.spec().assert().isEqualTo(
            """wow_snapshot__shop__order.ix_id__wq_* {"tenant_id": 1, "aggregate_id": 1, "_id": 1} """ +
                """partialFilterExpression {"deleted": false}""",
        )
        idStatus.spec().assert().isEqualTo(
            """wow_snapshot__shop__order.ix_id_status__wq_* {"tenant_id": 1, "aggregate_id": 1, "state.status": 1, "_id": 1} """ +
                """partialFilterExpression {"deleted": false}""",
        )
        // Leading [tenantId, aggregateId] still treats aggregateId as first non-tenant key.
        plan(QueryIndexDeclaration("ix_tenant_id", listOf("tenantId", "aggregateId"))).single().keys
            .assert().containsExactly("tenant_id", "aggregate_id", "_id")
        // All five declarations have distinct definitions, so none collide in MongoDB.
        listOf(statusOnly, statusIdAsc, statusIdDesc, idOnly, idStatus).map { it.definition() }
            .distinct().size.assert().isEqualTo(5)
        // Log indexes keep `aggregate_id` because a stream's `_id` is not `{t, a}`.
        val logIndex = MongoQueryIndexes.planLog(
            "shop",
            "order",
            QueryIndexPlan.of(schema, listOf(QueryIndexDeclaration("ix_log_id", listOf("state.name", "aggregateId")))),
        ).single()
        logIndex.keys.assert().containsExactly("tenant_id", "state.name", "aggregate_id")
    }

    @Test
    fun `a name is its declared one and the fingerprint of its definition, the same for the same definition`() {
        val name = plan(QueryIndexDeclaration("ix_name", listOf("state.name"))).single().name
        plan(QueryIndexDeclaration("ix_name", listOf("state.name"))).single().name.assert().isEqualTo(name)
        name.assert().startsWith("ix_name" + QueryIndexNames.MARK)
        // Another key, another declared name, or another collection is another index.
        plan(QueryIndexDeclaration("ix_name", listOf("state.status"))).single().name.assert().isNotEqualTo(name)
        plan(QueryIndexDeclaration("ix_other", listOf("state.name"))).single().name.assert().isNotEqualTo(name)
        MongoQueryIndexes.plan(
            "shop",
            "invoice",
            QueryIndexPlan.of(schema, listOf(QueryIndexDeclaration("ix_name", listOf("state.name"))))
        )
            .single().name.assert().isNotEqualTo(name)
    }

    @Test
    fun `a type that declares access attributes indexes its snapshots' marker of declared nulls`() {
        plan(QueryIndexDeclaration("access_region", listOf("access.region"))).last().spec().assert().isEqualTo(
            """wow_snapshot__shop__order.access_null_marker__wq_* {"tenant_id": 1, "access_null": 1, "_id": 1} """ +
                """partialFilterExpression {"deleted": false, "access_null": {"${'$'}exists": true}}""",
        )
        plan(QueryIndexDeclaration("ix_region", listOf("access.region"))).map { it.name }
            .assert().noneMatch { it.startsWith(MongoQueryIndexes.ACCESS_NULL_INDEX) }
        assertThrownBy<IllegalArgumentException> {
            plan(QueryIndexDeclaration(MongoQueryIndexes.ACCESS_NULL_INDEX, listOf("state.name")))
        }
    }

    @Test
    fun `a log's access indexes are sparse over tenant-scoped keys, while non-access indexes stay partial over streams (#8919)`() {
        fun planLog(vararg declarations: QueryIndexDeclaration) =
            MongoQueryIndexes.planLog("shop", "order", QueryIndexPlan.of(schema, declarations.toList()))
        planLog(QueryIndexDeclaration("access_region", listOf("access.region"))).single().let { index ->
            index.collection.assert().isEqualTo("wow_log__shop__order")
            index.sparse.assert().isTrue()
            index.spec().assert().isEqualTo(
                """wow_log__shop__order.access_region__wq_* {"access_key.region": 1} sparse""",
            )
        }
        planLog(QueryIndexDeclaration("access_keywords", listOf("state.keywords"))).single().let { index ->
            index.collection.assert().isEqualTo("wow_log__shop__order")
            index.sparse.assert().isFalse()
            index.spec().assert().isEqualTo(
                """wow_log__shop__order.access_keywords__wq_* {"tenant_id": 1, "state.keywords": 1} """ +
                    """partialFilterExpression {"version": {"${'$'}exists": true}}""",
            )
        }
        planLog(QueryIndexDeclaration("compound", listOf("access.region", "state.name"))).single().let { index ->
            index.sparse.assert().isFalse()
            index.keys.assert().containsExactly("tenant_id", "access.region", "state.name")
        }
        planLog(
            QueryIndexDeclaration("compound_desc", listOf("access.region", "state.name"), setOf("state.name")),
        ).single().let { index ->
            index.sparse.assert().isFalse()
            index.spec().assert().isEqualTo(
                """wow_log__shop__order.compound_desc__wq_* {"tenant_id": 1, "access.region": 1, "state.name": -1} """ +
                    """partialFilterExpression {"version": {"${'$'}exists": true}}""",
            )
        }
        assertThrownBy<IllegalArgumentException> {
            planLog(QueryIndexDeclaration("ix", listOf("state.keywords", "state.scores")))
        }
    }

    @Test
    fun `a key or a name the collection cannot take is refused`() {
        fun refuses(vararg declarations: QueryIndexDeclaration) =
            assertThrownBy<IllegalArgumentException> { plan(*declarations) }
        refuses(QueryIndexDeclaration("ix", listOf("state.unknown")))
        refuses(QueryIndexDeclaration("ix", listOf("state.issuedAt")))
        refuses(QueryIndexDeclaration("ix", listOf("state.keywords", "state.scores")))
        refuses(QueryIndexDeclaration("ix", listOf("state.name")), QueryIndexDeclaration("ix", listOf("state.status")))
        assertThrownBy<IllegalArgumentException> { QueryIndexDeclaration("", listOf("state.name")) }
        assertThrownBy<IllegalArgumentException> { QueryIndexDeclaration("ix", emptyList()) }
        // A sparse index has no partial filter.
        assertThrownBy<IllegalArgumentException> {
            MongoQueryIndex("shop", "order", "ix", listOf("access_key.owner"), partial = Document(), sparse = true)
        }
        // Descending keys must belong to keys.
        assertThrownBy<IllegalArgumentException> {
            MongoQueryIndex("shop", "order", "ix", listOf("tenant_id", "state.name"), descending = setOf("state.other"))
        }
    }

    @Test
    fun `the options default to managing the indexes`() {
        MongoQueryOptions().indexDdl.assert().isEqualTo(Ddl.AUTO)
        MongoQueryOptions().fetchSize.assert().isEqualTo(MongoQueryOptions.DEFAULT_FETCH_SIZE)
        assertThrownBy<IllegalArgumentException> { MongoQueryOptions(fetchSize = 0) }
    }
}
