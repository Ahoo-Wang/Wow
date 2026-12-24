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

package me.ahoo.wow.elasticsearch

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StorePool
import me.ahoo.wow.tck.LaterFormat
import me.ahoo.wow.tck.StorePort
import me.ahoo.wow.tck.StoreTck
import java.io.StringReader

/**
 * The whole Elasticsearch store, opened through its provider as the host opens it: it holds snapshots only, so it runs
 * the snapshot store's contract, and refuses the log and the control plane.
 */
class ElasticsearchStoreTck : StoreTck() {
    override fun config(): StoreConfig = ElasticsearchFixture.config()

    /** It serves queries and says its pool. */
    override val facets: List<Class<*>> = listOf(StoreQueries::class.java, StorePool::class.java)

    /** It holds no log, so no stream to refuse. */
    override fun refused(stream: EventStreamRecord): EventStreamRecord? = null

    /** The format the index of [type]'s snapshots records in its mapping's `_meta`; it holds no other port. */
    override fun laterFormat(port: StorePort, type: AggregateType): LaterFormat? {
        if (port != StorePort.SNAPSHOTS) return null
        val index = ElasticsearchFixture.names.snapshots(type.context, type.name)
        recordFormat(index, ElasticsearchSnapshotIndex.FORMAT + 1)
        return LaterFormat.of(index) { recordFormat(index, ElasticsearchSnapshotIndex.FORMAT) }
    }

    /** Records [format] in the `_meta` of [index]'s mapping, which a mapping update replaces whole. */
    private fun recordFormat(index: String, format: Int) {
        val meta = """{"_meta":{"wow_index":"${ElasticsearchSnapshotIndex.KIND}","wow_format":$format}}"""
        ElasticsearchFixture.client.indices().putMapping { it.index(index).withJson(StringReader(meta)) }.join()
    }
}
