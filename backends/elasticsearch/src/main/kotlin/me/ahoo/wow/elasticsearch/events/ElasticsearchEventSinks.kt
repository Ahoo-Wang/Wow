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

package me.ahoo.wow.elasticsearch.events

import co.elastic.clients.elasticsearch._types.Refresh
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.elasticsearch.ElasticsearchNames
import me.ahoo.wow.elasticsearch.ElasticsearchStore
import me.ahoo.wow.elasticsearch.ElasticsearchStoreProvider.Companion.TYPE
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import java.util.concurrent.ConcurrentHashMap

/**
 * The event search Sinks of one Elasticsearch store: [sinkOf] gives the [ElasticsearchEventSink] of
 * an aggregate type, its index in the store's names (`index-prefix`), created as the store's DDL mode says. The host
 * assembles them as the published streams' sinks, each a sink subscription named `wow.elasticsearch-sink.<aggregate>`
 * ([PROCESSOR]).
 */
@InternalWowApi
class ElasticsearchEventSinks internal constructor(private val store: ElasticsearchStore) {
    private val sinks = ConcurrentHashMap<AggregateType, ElasticsearchEventSink>()

    /** The Sink of [aggregate] of [context]. */
    fun sinkOf(context: String, aggregate: String): ElasticsearchEventSink =
        sinks.computeIfAbsent(AggregateType(context, aggregate)) { type ->
            ElasticsearchEventSink(
                store.client,
                store.names,
                type,
                store.config.ddl,
                sinkRefresh(store.refresh),
                checkServerVersion = store::checkServerVersionOnce,
                processor = store.sinkProcessor,
                sinkCheckpoints = store.sinkCheckpoints,
            )
        }

    override fun toString(): String = "ElasticsearchEventSinks(${store.name})"

    @InternalWowApi
    companion object {
        /** The processor name of the event search Sink's subscriptions: `wow.elasticsearch-sink.<aggregate>`. */
        const val PROCESSOR: String = "wow.elasticsearch-sink"

        /**
         * The processor name of the Sink's subscriptions in [generation] (a store's `sink.generation`): [PROCESSOR] in
         * the first, so that nothing is renamed, and `wow.elasticsearch-sink@<generation>` from the second on, a
         * new subscription that writes the store's events indices again from the beginning of the log (#7097).
         */
        @JvmStatic
        fun processorOf(generation: Int): String {
            require(generation >= 1) { "A sink generation is 1 or more, not $generation." }
            return if (generation == 1) PROCESSOR else "$PROCESSOR@$generation"
        }

        /**
         * The Sinks of the cluster [restClient] reaches, their indices named with [indexPrefix] as a store's
         * `index-prefix` names them, made sure of as [ddl] says: a tool's, outside a host's stores.
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            restClient: Rest5Client,
            indexPrefix: String = "",
            ddl: Ddl = Ddl.AUTO
        ): ElasticsearchEventSinks =
            ElasticsearchEventSinks(
                ElasticsearchStore(
                    StoreConfig(TYPE, TYPE, ddl),
                    restClient,
                    ElasticsearchNames(indexPrefix),
                ),
            )

        /** The Sinks of [store], a store of type `elasticsearch`. */
        @JvmStatic
        fun of(store: Store): ElasticsearchEventSinks {
            require(store is ElasticsearchStore) { "${store.name} is not an Elasticsearch store." }
            return ElasticsearchEventSinks(store)
        }

        /** The refresh a Sink's write asks for: only the store's immediate one (see [ElasticsearchEventSink]). */
        internal fun sinkRefresh(refresh: Refresh): Refresh? = refresh.takeIf { it == Refresh.True }
    }
}
