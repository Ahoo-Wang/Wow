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

package me.ahoo.wow.spring.boot.query

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetSources
import me.ahoo.wow.query.freshness.ReadFreshnessSource
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.runtime.freshness.ReadFreshnessSampler
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.sink.SinkCheckpoints
import me.ahoo.wow.spi.store.facet
import me.ahoo.wow.spring.boot.WowAutoConfiguration
import me.ahoo.wow.spring.boot.node.WowLifecycles
import me.ahoo.wow.spring.boot.store.HostBackends
import me.ahoo.wow.spring.boot.transport.ProvidedSinks
import me.ahoo.wow.spring.boot.transport.SinkAutoConfiguration
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Bean

/**
 * Wires the node's [ReadFreshnessSampler] and [ReadFreshnessSource] when the query plane is active (#10343).
 *
 * The sampler starts once the node has started (active or standby, after backend schemas exist) and stops before the
 * node stops, reading all log groups, checkpoints, parked ledgers, and store replica probes off the query path.
 */
@AutoConfiguration(
    after = [WowAutoConfiguration::class, SinkAutoConfiguration::class],
    before = [QueryAutoConfiguration::class],
)
@ConditionalOnClass(name = [QUERY_MODULE])
@ConditionalOnProperty(prefix = QueryProperties.PREFIX, name = ["enabled"], matchIfMissing = true)
@InternalWowApi
class ReadFreshnessAutoConfiguration {
    @Bean
    @ConditionalOnBean(ServiceNode::class)
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowReadFreshnessSampler(
        node: ServiceNode,
        backends: HostBackends,
        providedSinks: ObjectProvider<ProvidedSinks>,
        sinkCheckpoints: ObjectProvider<SinkCheckpoints>,
    ): ReadFreshnessSampler {
        val replicaProbes = linkedMapOf<String, suspend () -> Boolean>()
        backends.stores.forEach { (name, store) ->
            val queries = store.facet<StoreQueries>()
            if (queries != null) {
                replicaProbes[name] = queries::readsReplica
            }
        }
        return ReadFreshnessSampler(
            node = node,
            extraSubscriptions = { type ->
                val fromProvided = providedSinks.ifAvailable?.subscriptionsOf(type).orEmpty()
                val checkpoints = sinkCheckpoints.ifAvailable
                val fromCheckpoints = if (checkpoints == null) {
                    emptyList()
                } else {
                    WATCHED_SINK_TYPES.mapNotNull { sinkType ->
                        checkpoints.processorOf(type, sinkType)?.let { "$it.${type.name}" }
                    }
                }
                (fromProvided + fromCheckpoints).distinct()
            },
            replicaProbes = replicaProbes,
        )
    }

    @Bean
    @ConditionalOnBean(ReadFreshnessSampler::class)
    @InternalWowApi
    fun wowReadFreshnessLifecycle(sampler: ReadFreshnessSampler): SmartLifecycle =
        ReadFreshnessLifecycle(sampler)

    @Bean
    @ConditionalOnBean(ReadFreshnessSampler::class)
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowReadFreshnessSource(
        sampler: ReadFreshnessSampler,
        node: ServiceNode,
        backends: HostBackends,
        snapshots: ObjectProvider<SnapshotQueryBackend>,
        events: ObjectProvider<EventQueryBackend>,
        datasets: ObjectProvider<HostDatasetBindings>,
        sinkCheckpoints: ObjectProvider<SinkCheckpoints>,
    ): ReadFreshnessSource = HostReadFreshnessSource(
        sampler = sampler,
        node = node,
        backends = backends,
        snapshots = snapshots,
        events = events,
        datasets = datasets,
        sinkCheckpoints = sinkCheckpoints,
    )

    private companion object {
        const val ELASTICSEARCH_SINK: String = "elasticsearch"
        const val CLICKHOUSE_SINK: String = "clickhouse"
        val WATCHED_SINK_TYPES: List<String> = listOf(ELASTICSEARCH_SINK, CLICKHOUSE_SINK)
    }
}

private class ReadFreshnessLifecycle(private val sampler: ReadFreshnessSampler) : SmartLifecycle {
    @Volatile
    private var running = false

    override fun start() {
        if (running) return
        sampler.start()
        running = true
    }

    override fun stop() {
        running = false
        sampler.close()
    }

    override fun isRunning(): Boolean = running

    override fun getPhase(): Int = WowLifecycles.NODE_PHASE + 128
}

private class HostReadFreshnessSource(
    private val sampler: ReadFreshnessSampler,
    private val node: ServiceNode,
    private val backends: HostBackends,
    private val snapshots: ObjectProvider<SnapshotQueryBackend>,
    private val events: ObjectProvider<EventQueryBackend>,
    private val datasets: ObjectProvider<HostDatasetBindings>,
    private val sinkCheckpoints: ObjectProvider<SinkCheckpoints>,
) : ReadFreshnessSource {
    override fun snapshots(type: AggregateType): FreshnessSignal {
        val storeName = snapshots.ifAvailable?.storeOf(type) ?: backends.querySnapshotStoreOf(type)?.name
        return sampler.snapshots(type, storeName)
    }

    override fun events(type: AggregateType): FreshnessSignal {
        val eventStore = events.ifAvailable?.storeOf(type)
        val logStore = backends.layout?.logStoreOf(type)
            ?: node.contexts[type.context]?.logGroups?.firstOrNull { type in it.types }?.store
        if (eventStore != null && logStore != null && eventStore != logStore) {
            val storeType = backends.stores[eventStore]?.type ?: return FreshnessSignal.UNKNOWN
            val processor = sinkCheckpoints.ifAvailable?.processorOf(type, storeType) ?: return FreshnessSignal.UNKNOWN
            return sampler.subscription(type, "$processor.${type.name}", eventStore)
        }
        return sampler.logEvents(type, eventStore ?: logStore)
    }

    override fun dataset(dataset: QueryDataset): FreshnessSignal {
        val sources = datasets.ifAvailable?.bindings as? QueryDatasetSources ?: return FreshnessSignal.UNKNOWN
        val aggregate = sources.sourceOf(dataset)?.aggregate ?: return FreshnessSignal.UNKNOWN
        val sinkType = dataset.backend ?: CLICKHOUSE_SINK
        val processor = sinkCheckpoints.ifAvailable?.processorOf(aggregate, sinkType) ?: return FreshnessSignal.UNKNOWN
        return sampler.subscription(aggregate, "$processor.${aggregate.name}")
    }

    private companion object {
        const val CLICKHOUSE_SINK: String = "clickhouse"
    }
}
