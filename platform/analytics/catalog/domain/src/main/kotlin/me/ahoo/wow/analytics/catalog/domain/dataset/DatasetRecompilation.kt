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

package me.ahoo.wow.analytics.catalog.domain.dataset

import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetVersion
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.annotation.OnEvent
import me.ahoo.wow.api.annotation.Saga
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.query.dsl.singleQuery
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.api.subscribe.SagaContext
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.api.subscribe.StateTypedEvent

/**
 * Recompiles the published datasets a source's change may break (-2): every commit of a source sends
 * `RecompileDataset` to each dataset whose working definition, or that of any of its versions, reads it, read from the
 * datasets' snapshots; each dataset then compiles what it serves against the source's snapshot ([DatasetSources]).
 *
 * Another subscription writes each snapshot, in no order with this one. So [onSourceChanged] handles a source commit
 * only once the source is readable at that version, and fails until then, to be tried again. A dataset published while
 * its own snapshot still lags behind may not be found by a concurrent [onSourceChanged]; [onDatasetPublished] closes
 * that race by waiting until the datasets' snapshot query store holds the publication (after which every later
 * [onSourceChanged] finds the dataset in `versions`) and then sending `RecompileDataset` once so the publication is
 * checked against the sources as they stand by then.
 *
 * [onSourceChanged] asks neither the dataset's status nor its pins: a publication, a rollback or a promotion under way
 * may have read the source as it was before, and shows in no snapshot yet. An aggregate takes one command at a time, so
 * this one waits for that to commit; it changes nothing of a dataset that is not published by then.
 */
@Saga
class DatasetRecompilation {
    @OnEvent
    suspend fun onSourceChanged(
        event: StateEvent<SourceState>,
        context: SagaContext
    ): List<CommandRequest<RecompileDataset>> {
        val source = event.ref.id
        // Read as the datasets read it, before they are listed.
        val held = context.queries.trusted().snapshots<SourceState>().state(event.ref)?.version ?: 0
        check(held >= event.version) {
            "The snapshot of ${event.ref} is at version $held, not yet at ${event.version}: what reads the source is " +
                "recompiled once it is."
        }
        // A job that reads every dataset, not a request: the datasets of the catalog, which is the platform's.
        val readers = context.queries.trusted().unbounded().snapshots<DatasetState>()
            .list(listQuery { })
            .map { it.state }
            .filter { dataset -> source in dataset.sources || dataset.versions.any { it.reads(source) } }
            .toList()
        return readers.map { dataset ->
            val id = AnalyticsCatalogContext.datasetIdOf(dataset.context, dataset.name)
            RecompileDataset.toCommandRequest(to = DATASET.ref(AnalyticsCatalogContext.TENANT_ID, id))
        }
    }

    /**
     * Recompiles a newly published dataset once its snapshot is visible to [onSourceChanged]'s snapshot list query:
     * any source commit handled before that point missed this dataset, and any after it will find it in `versions`.
     * A publication produced by recompilation itself is skipped: the dataset was already in the snapshots with the
     * same sources.
     */
    @OnEvent
    suspend fun onDatasetPublished(
        event: StateTypedEvent<DatasetState, DatasetPublished>,
        context: SagaContext,
    ): List<CommandRequest<RecompileDataset>> {
        if (event.event.recompiled) return emptyList()
        // Query the snapshot store itself (not state(), which replays the log) so onSourceChanged's list sees it.
        val held = context.queries.trusted().snapshots<DatasetState>().single(
            singleQuery {
                filter {
                    tenantId(event.ref.tenantId)
                    aggregateId(event.ref.id)
                }
            },
        )?.version ?: 0
        check(held >= event.version) {
            "The snapshot of ${event.ref} is at version $held, not yet at ${event.version}: its publication is " +
                "recompiled against the sources once it is."
        }
        return listOf(RecompileDataset.toCommandRequest(to = event.ref))
    }

    private fun DatasetVersion.reads(source: String): Boolean =
        definition.sources.any { it.sourceId == source } || definition.rollups.any { it.sourceId == source }

    private companion object {
        val DATASET = DatasetModel.TYPE
    }
}
