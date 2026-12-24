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

package me.ahoo.wow.analytics.catalog.server

import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetSources
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.snapshots

/**
 * The catalog's sources as a dataset's definition reads them: each source's snapshot, read as trusted code, the
 * catalog's own, in the catalog's tenant. It may be behind the source's last commit, which `DatasetRecompilation`
 * waits for.
 */
class QueriedDatasetSources(private val queries: () -> NodeQueryApi) : DatasetSources {
    override suspend fun source(id: String): SourceState? =
        queries().trusted().snapshots<SourceState>().let {
            it.state(it.type.ref(AnalyticsCatalogContext.TENANT_ID, id))?.state
        }
}
