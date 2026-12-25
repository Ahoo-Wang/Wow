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

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRevisionCleared
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetVersion
import me.ahoo.wow.analytics.catalog.api.dataset.uncovered

/** Decides what compiling a published dataset version again against current sources produces. */
internal class DatasetRecompiler(
    private val state: DatasetState,
    private val compilations: DatasetCompilations,
    private val warehouse: DatasetWarehouse,
) {
    /** What compiling [published] again decides: its next version, a revision needed or cleared; null for nothing. */
    suspend fun recompile(published: DatasetVersion): Any? {
        val current = published.artifact
        val compiled = compilations.of(published.definition, title = current.title)
        val publishable = compiled.publishable
        val today = compiled.today
        val artifact = (publishable as? DatasetCompilation.Compiled)?.artifact
        if (artifact != null && DatasetCompilations.same(current, artifact)) {
            return DatasetRevisionCleared(current.version).takeIf { state.status == DatasetStatus.NEEDS_REVISION }
        }
        // What ends the serving is said beside what the recompilation cannot publish.
        suspend fun needsRevision(problems: List<String>): DatasetNeedsRevision? {
            val exposed = DatasetExposure.exposed(current, today)
            val exposing = if (exposed) DatasetExposure.of(current, today) else emptyList()
            val unsaid = exposing.filterNot { reason -> problems.any { it.startsWith(reason) } }
            return needsRevision(problems + unsaid, !exposed && holds(current))
        }
        if (artifact == null) return needsRevision((publishable as DatasetCompilation.Invalid).problems)
        val retyped = DatasetExposure.retyped(current, publishable).map { "$it $PUBLISH_AGAIN" }
        val problems = retyped.ifEmpty { incompatibility(current, artifact) }
        if (problems.isNotEmpty()) return needsRevision(problems)
        val columns = try {
            DatasetKeys.createRecompiledView(artifact, warehouse)
        } catch (failed: DatasetWarehouseException) {
            val problem = "The view ${artifact.database}.${artifact.view}: ${failed.message}"
            return needsRevision(listOf(problem))
        }
        return DatasetPublished(artifact.copy(columns = columns), published.definition, recompiled = true)
    }

    /** Why [next] does not keep [current]'s contract: new approvals, or columns of other names or types. */
    private suspend fun incompatibility(
        current: DatasetArtifact,
        next: DatasetArtifact,
    ): List<String> {
        val unapproved = current.approvals.uncovered(next.approvals)
        if (unapproved.isNotEmpty()) {
            return unapproved.map { "${textOf(it)} It takes an approver, which the published version did not." }
        }
        val columns = warehouse.describe(next.select)
            ?: return listOf("The warehouse cannot describe the recompiled view of ${current.context}.${current.name}.")
        if (columns == current.columns) return emptyList()
        val was = current.columns.map { "${it.name} ${it.type}" }
        val now = columns.map { "${it.name} ${it.type}" }
        return listOf("Its columns would change: ${was - now.toSet()} would become ${now - was.toSet()}.")
    }

    /** Whether [current]'s view still gives the columns it was published with: it can go on serving. */
    private suspend fun holds(current: DatasetArtifact): Boolean {
        val view = "${DatasetCompiler.quote(current.database)}.${DatasetCompiler.quote(current.view)}"
        return warehouse.describe("SELECT * FROM $view") == current.columns
    }

    private fun needsRevision(problems: List<String>, serving: Boolean): DatasetNeedsRevision? {
        val unchanged = state.status == DatasetStatus.NEEDS_REVISION && state.problems == problems &&
            state.stillServing == serving
        return if (unchanged) null else DatasetNeedsRevision(problems, serving)
    }
}
