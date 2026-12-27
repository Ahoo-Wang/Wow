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

package me.ahoo.wow.spring.boot.store

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.sink.PublishedSinks
import me.ahoo.wow.spring.boot.WowProperties
import org.springframework.beans.factory.ObjectProvider

/**
 * The partition count the node's topics take from its logs: `wow.log.partitions` when it is set, asking nothing, else
 * the counts the contexts' logs are opened with ([HostBackends.partitionsOf]). Without [HostBackends], or without a
 * context to ask of, it is [WowProperties.DEFAULT_PARTITIONS].
 */
internal object LogPartitions {
    /**
     * The count the transport sink places the streams [manifest] publishes by, which must be that of each publishing
     * context's log: a record placed by another count is in another partition than its aggregate's. Contexts whose logs
     * have different counts are refused, since one sink writes them all by one.
     */
    fun ofPublished(configured: Int?, manifest: Manifest, backends: ObjectProvider<HostBackends>): Int {
        if (configured != null) return configured
        val counts = countsOf(PublishedSinks.publishedOf(manifest).keys, backends)
        check(counts.values.distinct().size <= 1) {
            "The logs of the contexts whose streams this node publishes have different partition counts, $counts, while " +
                "it writes every stream to its topic by one. If a log is still to be created, set wow.log.partitions to " +
                "the count of the others; otherwise serve the contexts of each count from a service of their own."
        }
        return counts.values.firstOrNull() ?: WowProperties.DEFAULT_PARTITIONS
    }

    /**
     * The count of a topic in the JVM that is written or read before the node creates it: that of the logs of the
     * contexts of [manifest] when they agree. The node creates each command topic with its own log's count.
     */
    fun ofTopics(
        configured: Int?,
        manifest: ObjectProvider<Manifest>,
        backends: ObjectProvider<HostBackends>,
    ): Int {
        if (configured != null) return configured
        val contexts = manifest.ifAvailable?.contexts.orEmpty().map { it.name }
        return countsOf(contexts, backends).values.distinct().singleOrNull() ?: WowProperties.DEFAULT_PARTITIONS
    }

    private fun countsOf(contexts: Collection<String>, backends: ObjectProvider<HostBackends>): Map<String, Int> =
        backends.ifAvailable?.let { contexts.associateWith(it::partitionsOf) }.orEmpty()
}
