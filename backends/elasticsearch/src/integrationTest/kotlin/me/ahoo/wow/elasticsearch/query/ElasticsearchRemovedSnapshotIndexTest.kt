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

import kotlinx.coroutines.future.await
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.ElasticsearchStoreProvider
import me.ahoo.wow.query.tck.RemovedSnapshotTableSpec
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.store.Store
import tools.jackson.databind.node.ObjectNode

/** What the snapshot queries of an Elasticsearch store answer once a snapshot index is deleted. */
class ElasticsearchRemovedSnapshotIndexTest : RemovedSnapshotTableSpec() {
    override fun open(ddl: Ddl): Store = ElasticsearchFixture.store(ddl)

    override fun openUnused(): Store = ElasticsearchStoreProvider().open(
        ElasticsearchFixture.config(
            Ddl.NONE,
            mapOf(
                ElasticsearchStoreProvider.REFRESH.key to "immediate",
                ElasticsearchStoreProvider.INDEX_PREFIX.key to ElasticsearchFixture.newContext(),
            ),
        ),
    )

    override suspend fun store(snapshots: List<SnapshotRecord>) {
        // The claim makes the index; the state's fields are mapped as its schema is first loaded, before the writes.
        checkNotNull(open(Ddl.AUTO).snapshots(type.context).rebuilds).claim(type, 1, SnapshotFill.SUBSCRIPTION)
        queriesOf(open(Ddl.AUTO))
        super.store(snapshots)
    }

    override suspend fun remove(type: AggregateType) {
        ElasticsearchFixture.client.indices().delete { it.index(ElasticsearchIndices.concreteOf(index(type))) }.await()
    }

    override suspend fun record(type: AggregateType): String? = ElasticsearchFixture.client.get(
        { it.index(ElasticsearchFixture.names.snapshotTables).id(index(type)).realtime(true) },
        ObjectNode::class.java,
    ).await().let { record -> record.source()?.let { "$it at ${record.version()}" } }

    private fun index(type: AggregateType) = ElasticsearchFixture.names.snapshots(type.context, type.name)
}
