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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.dataset.AggregateLogPresence
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetChange
import me.ahoo.wow.query.dataset.QueryDatasetConfig
import me.ahoo.wow.query.dataset.QueryDatasetFiles
import me.ahoo.wow.query.dataset.QueryDatasetListener
import me.ahoo.wow.query.dataset.QueryDatasetProvider
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.dataset.RoutingDatasetBindings
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.spi.Closing
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.store.StoreResources
import me.ahoo.wow.spring.boot.transport.ProviderSettingsSource
import org.springframework.beans.factory.ObjectProvider
import org.springframework.core.io.support.PathMatchingResourcePatternResolver
import java.nio.file.Path
import java.util.ServiceLoader

/**
 * The datasets a node serves from files: every `{context}.{dataset}.json` of the working
 * directory's `<config>/wow/dataset/` and of the classpath's `META-INF/wow/dataset/`, read by [QueryDatasetFiles], so
 * a working-directory file takes precedence over the classpath's of the same dataset.
 */
internal object HostDatasets {
    /** The default working directory of the dataset files, `wow.query.dataset.config-directory`. */
    const val DEFAULT_CONFIG_DIRECTORY: String = "config"

    /**
     * The datasets of the files under [configDirectory] and on [classLoader]'s classpath, as one runtime catalog that
     * datasets may join or leave while the node runs ([QueryDatasets.add], [QueryDatasets.remove]).
     */
    fun load(configDirectory: Path, classLoader: ClassLoader): QueryDatasets {
        val files = QueryDatasetFiles(configDirectory, classLoader)
        val fromDirectory = files.loadDirectory().all.associateBy(QueryDataset::datasetName)
        val fromClasspath = classpathNames(classLoader)
            .distinct()
            .filterNot { it in fromDirectory }
            .map(files::load)
        return QueryDatasets((fromDirectory.values + fromClasspath).sortedBy { it.name.toString() })
    }

    /** The dataset names of the classpath's files, `META-INF/wow/dataset/{context}.{dataset}.json`. */
    private fun classpathNames(classLoader: ClassLoader): List<DatasetName> =
        PathMatchingResourcePatternResolver(classLoader)
            .getResources("classpath*:${QueryDatasetFiles.CLASSPATH_DIRECTORY}/*${QueryDatasetFiles.EXTENSION}")
            .mapNotNull { resource ->
                resource.filename?.removeSuffix(QueryDatasetFiles.EXTENSION)?.let { stem ->
                    QueryDatasetFiles.parseFileName(resource.description, stem)
                }
            }

    /** The dataset backends [classLoader] finds (`ServiceLoader`), by type. */
    fun providers(classLoader: ClassLoader?): List<QueryDatasetProvider> =
        ServiceLoader.load(QueryDatasetProvider::class.java, classLoader ?: javaClass.classLoader)
            .sortedBy { it.type }

    /**
     * The bindings of all [providers] that are available over [resources] and the settings each declares of
     * [settings] (`wow.<type>.*`), mapped by `provider.type` via [RoutingDatasetBindings]; null when none is
     * available. A dataset's `storage.backend` selects its provider, or the sole available provider when omitted.
     */
    fun provided(
        providers: List<QueryDatasetProvider>,
        resources: StoreResources,
        settings: ProviderSettingsSource,
    ): QueryBindings<QueryDataset>? {
        val available = providers
            .map { it to QueryDatasetConfig(it.type, settings.options("wow.${it.type}", it.options), resources) }
            .filter { (provider, config) -> provider.available(config) }
        if (available.isEmpty()) return null
        val duplicates = available.groupBy { it.first.type }.filterValues { it.size > 1 }.keys
        configCheck(
            duplicates.isEmpty(),
            "wow.query.dataset",
            duplicates.sorted(),
            "Keep at most one QueryDatasetProvider per backend type on the class path.",
        ) { "Duplicate dataset backends for types: ${duplicates.sorted()}." }
        val opened = ArrayList<AutoCloseable>()
        return Closing.onFailure(opened) {
            val byType = linkedMapOf<String, QueryBindings<QueryDataset>>()
            available.forEach { (provider, config) ->
                val bindings = provider.open(config)
                if (bindings is AutoCloseable) opened += bindings
                byType[provider.type] = bindings
            }
            RoutingDatasetBindings.of(byType)
        }
    }

    /**
     * Tells dataset backends whose cold-start Sink table does not exist yet whether the backing aggregate type's
     * event log already holds commits, probing that aggregate type alone via [AccessWalks.aggregates] (never
     * creating its store or scanning sibling aggregate types in the same log group).
     */
    fun logPresence(node: ObjectProvider<ServiceNode>): AggregateLogPresence = AggregateLogPresence.deferred {
        val service = node.ifAvailable
        AggregateLogPresence { type ->
            val context = service?.contexts?.get(type.context) ?: return@AggregateLogPresence false
            if (context.models.none { it.type == type }) return@AggregateLogPresence false
            val log = context.backends.groups.firstOrNull { type in it.types }?.log ?: context.backends.log
            val walks = log.accessWalks
            if (walks != null) {
                walks.aggregates(type, after = null, limit = 1).refs.isNotEmpty()
            } else {
                log.heads((0 until log.partitions).toList()).values.any { it != null }
            }
        }
    }

    /**
     * Makes [bindings] forget each dataset that leaves [datasets] (a replaced one is bound again on its own), so its
     * table metadata and statements are not kept for a dataset no longer served. Returns an [AutoCloseable] handle.
     */
    fun forgetOnRemoval(datasets: QueryDatasets, bindings: QueryBindings<QueryDataset>): AutoCloseable {
        if (datasets === QueryDatasets.NONE) return AutoCloseable {}
        return datasets.listen(
            object : QueryDatasetListener {
                override fun apply(change: QueryDatasetChange) {
                    if (change is QueryDatasetChange.Removed) bindings.forget(change.dataset)
                }
            },
        )
    }
}

/**
 * The node's dataset bindings: the application's, or a dataset backend's ([provided]); null when no backend serves
 * datasets. Closed with the context, they close a dataset backend's bindings that hold resources of their own (a
 * client it opened), never the application's.
 */
@InternalWowApi
class HostDatasetBindings internal constructor(
    val bindings: QueryBindings<QueryDataset>?,
    private val provided: Boolean = false,
) : AutoCloseable {
    override fun close() {
        if (provided) (bindings as? AutoCloseable)?.close()
    }
}
