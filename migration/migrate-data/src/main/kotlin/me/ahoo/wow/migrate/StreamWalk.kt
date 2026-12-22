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

package me.ahoo.wow.migrate

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Every 9.x stream the import would read of an aggregate, for a check that reads them all before anything is imported
 * ([ConversionCheck], [DecodeCheck]): the instances walked as the import walks them, [ImportOptions.concurrency] at a
 * time, one the map excludes ([MigrationPlan.excludes]) passed over.
 */
internal class StreamWalk(
    private val source: NineXEventSource,
    private val plan: MigrationPlan,
    private val options: ImportOptions,
) {
    /**
     * Hands each stream of [aggregate] to [read], from several threads at once. The streams of an instance the store
     * holds without a field the import needs go to [unread] instead, from the one that does not read on: how a message
     * names them, and why. The walk goes on with the next instance.
     */
    suspend fun walk(
        aggregate: NineXAggregate,
        unread: (String, MigrationException) -> Unit,
        read: (NineXStream) -> Unit,
    ) {
        val permits = Semaphore(options.concurrency)
        var after: NineXAggregateId? = null
        while (true) {
            val page = blocking { source.instances(aggregate, after, options.pageSize, options.pageStreams) }
            if (page.isEmpty()) {
                return
            }
            coroutineScope {
                page.filterNot { plan.excludes(aggregate, it.id.id) }
                    .map { async { permits.withPermit { walkInstance(aggregate, it, unread, read) } } }
                    .awaitAll()
            }
            after = page.last().id
        }
    }

    /** [instance]'s streams as its page read them, then the rest from the store when the page read it in part. */
    private suspend fun walkInstance(
        aggregate: NineXAggregate,
        instance: NineXInstance,
        unread: (String, MigrationException) -> Unit,
        read: (NineXStream) -> Unit,
    ) {
        instance.streams.forEach(read)
        var next = (instance.streams.lastOrNull()?.version ?: 0) + 1
        var complete = instance.complete
        while (!complete) {
            val batch = try {
                blocking { source.streams(aggregate, instance.id, next, options.streamBatch) }
            } catch (unreadable: MigrationException) {
                unread("the 9.x streams of $aggregate/${instance.id} from v$next", unreadable)
                return
            }
            batch.forEach(read)
            complete = batch.isEmpty()
            next = (batch.lastOrNull()?.version ?: next) + 1
        }
    }
}
