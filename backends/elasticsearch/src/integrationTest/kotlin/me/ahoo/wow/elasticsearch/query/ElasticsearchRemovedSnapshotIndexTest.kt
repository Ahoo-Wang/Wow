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

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.ElasticsearchIndices
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.ElasticsearchStore
import me.ahoo.wow.elasticsearch.ElasticsearchStoreProvider
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotTables
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.tck.RemovedSnapshotTableSpec
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.store.Store
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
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

    override suspend fun structures(unused: Store): List<String> {
        // Every index of the store's prefix, the registry's among them; none is no error.
        val names = "${prefixOf(unused)}*"
        return ElasticsearchFixture.client.indices().get { it.index(names).allowNoIndices(true) }.await()
            .indices().keys.toList()
    }

    override suspend fun recordLater(unused: Store) {
        val later = ElasticsearchSnapshotTables.TABLE_DEFINITION.replace(
            "\"wow_format\": ${ElasticsearchSnapshotTables.TABLE_FORMAT}",
            "\"wow_format\": ${ElasticsearchSnapshotTables.TABLE_FORMAT + 1}",
        )
        val indices = ElasticsearchIndices(ElasticsearchFixture.client)
        indices.ensure(
            (unused as ElasticsearchStore).names.snapshotTables,
            ElasticsearchSnapshotTables.TABLE_KIND,
            ElasticsearchSnapshotTables.TABLE_FORMAT + 1,
            later,
            Ddl.AUTO,
        ).assert().isEqualTo(ElasticsearchIndices.Ensured.PRESENT)
    }

    /** What the names of [store]'s indices start with, given to it alone ([openUnused]). */
    private fun prefixOf(store: Store): String =
        (store as ElasticsearchStore).names.snapshotTables.removeSuffix(ElasticsearchNames.SNAPSHOT_TABLE)

    override suspend fun store(snapshots: List<SnapshotRecord>) {
        // The claim makes the index; the state's fields are mapped as its schema is first loaded, before the writes.
        val rebuilds = open(Ddl.AUTO).snapshots(type.context).rebuilds
        rebuilds.prepare(type)
        rebuilds.replace(type, null, SnapshotTable(1, fill = SnapshotFill.SUBSCRIPTION))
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

    @Test
    fun `an index put back under a record that says removed should be read as removed until it is renewed`() {
        runBlocking {
            store(orders())
            val rebuilds = open(Ddl.AUTO).snapshots(type.context).rebuilds
            removedUnder().assert().isFalse()
            remove(type)
            // A node that manages its indices finds it, and records it; then an operator puts an empty one back.
            val removed = checkNotNull(rebuilds.table(type))
            removed.removed.assert().isTrue()
            ElasticsearchIndices(ElasticsearchFixture.client).ensure(
                index(type),
                ElasticsearchSnapshotIndex.KIND,
                ElasticsearchSnapshotIndex.FORMAT,
                ElasticsearchSnapshotIndex.DEFINITION,
                Ddl.AUTO,
            )
            removedUnder().assert().isTrue()
            rebuilds.prepare(type)
            rebuilds.replace(type, removed, removed.renewed(2)).assert().isTrue()
            checkNotNull(rebuilds.table(type)).removed.assert().isFalse()
            removedUnder().assert().isFalse()
        }
    }

    private suspend fun removedUnder(): Boolean = ElasticsearchSnapshotTables
        .removedUnder(ElasticsearchFixture.client, ElasticsearchFixture.names, type.context, type.name)

    @Test
    fun `under none the refusal should be logged once, naming the index to make before the generation`() {
        runBlocking {
            store(orders())
            val queries = queriesOf(open(Ddl.NONE))
            remove(type)
            val logged = refusalsOf(type) { refused(queries, "removed") }.single()
            val concrete = ElasticsearchIndices.concreteOf(index(type))
            logged.assert().contains("ddl is none", "create the index $concrete behind its alias ${index(type)}")
        }
    }

    /** What the refusals of [type]'s queries log while [block] runs: other tests' run beside them. */
    private suspend fun refusalsOf(type: AggregateType, block: suspend () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(QueryDatasetUnavailableException::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.map { it.formattedMessage }.filter { "[$type]" in it }
    }
}
