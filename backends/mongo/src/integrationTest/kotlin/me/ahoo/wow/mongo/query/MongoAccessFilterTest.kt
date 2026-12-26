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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.snapshot.MongoSnapshotWrites
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.policy.AccessFilters
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.tck.AccessFilterSpec
import org.bson.Document
import org.junit.jupiter.api.Test

/** The access filter contract on MongoDB's snapshot queries: a policy's filter pushed down to the `access` document. */
class MongoAccessFilterTest : AccessFilterSpec() {
    private fun snapshots() = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context)

    override suspend fun store(type: AggregateType, records: List<AccessRecord>) {
        val store = MongoSnapshotStore(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context)
        records.forEach { store.save(snapshotOf(type, it)) }
    }

    /**
     * #8518: a type gains the declared attribute `org`. A snapshot written before holds no key of it, and its
     * declared-nulls marker (`access_null`) does not name it: every comparison of `org` holds neither way for it, the
     * policy's `IS_NULL` (the marker's equality) and its negation included, and a caller's `EXISTS` reads it absent
     * (#7370). A snapshot written since holds it, null or not, and is read by it. The access walk rewrites the old
     * snapshot with the state's attributes (`SnapshotRebuildStore.rewrite`), which writes the marker: from then on it is
     * read as one written since.
     */
    @Test
    fun `a snapshot written before a declared attribute grants none of its comparisons, until it is written again`():
        Unit = runBlocking {
        val old = AccessRecord("old", owner = "alice", values = mapOf("department" to "sales"))
        store(type, listOf(old))
        store(
            type,
            listOf(
                AccessRecord("since", owner = "alice", values = mapOf("department" to "sales", "org" to null)),
                AccessRecord("valued", owner = "alice", values = mapOf("department" to "sales", "org" to "acme")),
            ),
        )
        val collection = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(MongoSnapshotStore.collectionName(type.context, type.name))
        fun marker(id: String): List<String>? = collection.find(Document("aggregate_id", id)).first()
            ?.getList(MongoSnapshotWrites.ACCESS_NULL, String::class.java)
        marker("old").assert().isNull()
        marker("since").assert().containsExactly("org")

        gainedReads().assert().isEqualTo(
            mapOf(
                "is null" to setOf("since"),
                "not is null" to setOf("valued"),
                "eq" to setOf("valued"),
                "exists" to setOf("since", "valued"),
                "not exists" to setOf("old"),
            ),
        )

        // The rebuild's rewrite: the state holds no value of `org`, so it is null.
        val rewritten = AccessRecord("old", owner = "alice", values = mapOf("department" to "sales", "org" to null))
        val snapshots = snapshots()
        val beforeTag = checkNotNull(snapshots.load(type.ref("tenant", "old"))).tag
        snapshots.rewrite(snapshotOf(type, rewritten), beforeTag).assert().isTrue()
        marker("old").assert().containsExactly("org")
        gainedReads().assert().isEqualTo(
            mapOf(
                "is null" to setOf("old", "since"),
                "not is null" to setOf("valued"),
                "eq" to setOf("valued"),
                "exists" to setOf("old", "since", "valued"),
                "not exists" to emptySet(),
            ),
        )
    }

    /** A snapshot is never unstamped: MongoDB's snapshot writes `access` as an object, `{}` for none. */
    override val keepsUnstamped: Boolean = false

    override fun binding(type: AggregateType): QueryBackendBinding<QueryBackend> =
        checkNotNull(
            MongoSnapshotQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context).binding(type)
        )

    /**
     * The reads of the gained attribute `org` a row compares: a policy's `IS_NULL`, its negation and an equality, as
     * [AccessFilters] compiles them, and a caller's `EXISTS` and `NOT_EXISTS`; each the ids it grants.
     */
    private suspend fun gainedReads(): Map<String, Set<String>> {
        val org = AccessAttribute.single<Any, String>("org", String::class.java)
        fun policy(predicate: AccessPredicate): FilterExpression = AccessFilters.compile(predicate) { fieldOf(it.name) }
        val reads = mapOf(
            "is null" to policy(AccessPredicate.Comparison(org, AccessOperator.IS_NULL)),
            "not is null" to policy(AccessPredicate.Not(AccessPredicate.Comparison(org, AccessOperator.IS_NULL))),
            "eq" to policy(AccessPredicate.Comparison(org, AccessOperator.EQUAL, listOf("acme"))),
            "exists" to ExistsFilter(fieldOf("org")),
            "not exists" to NotExistsFilter(fieldOf("org")),
        )
        val binding = binding(type)
        val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
        val schema = DefaultQueryModelSchemaProvider(
            context,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, declaration())))),
            binding.storage,
        ).schema()
        return reads.mapValues { (_, filter) ->
            binding.backend.list(QueryAdmission.Trusted.list(ListQuery(filter, limit = LIMIT), schema)).toList()
                .map { it.path("aggregateId").stringValue() }.toSet()
        }
    }

    private companion object {
        const val LIMIT = 10
    }
}
