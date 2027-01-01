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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn

/**
 * The views of [state]'s versions in the [warehouse]: dropped at the end of a retirement ([drop]), and made again where
 * a publication or a rollback ended the retirement before that drop was stored ([restore]).
 */
internal class DatasetViews(private val state: DatasetState, private val warehouse: DatasetWarehouse) {
    /** The views now [gone] that the state does not know as dropped, and the [failure] that left the rest undone. */
    class Outcome(val gone: List<String>, val failure: Exception?)

    /**
     * Drops the view of every version, those the state knows as dropped too: a publication or a rollback that failed
     * after it made one again left it there. Throws what failed while no view is [Outcome.gone] yet: there is nothing
     * to record then, and the command is tried again as any failed one. That there is no warehouse
     * ([NoDatasetWarehouseException]) is no such failure but a wait for one, which the [Outcome.failure] says.
     */
    suspend fun drop(): Outcome {
        val dropped = ArrayList<String>(state.versions.size)
        val failure = untilFailure(state.versions.map { it.artifact }) { artifact ->
            warehouse.drop(artifact.database, listOf(artifact.view))
            if (artifact.version !in state.droppedVersions) dropped += nameOf(artifact)
        }
        if (failure != null && dropped.isEmpty() && failure !is NoDatasetWarehouseException) throw failure
        return Outcome(dropped, failure)
    }

    /**
     * Makes the view of every version again that the state does not know as dropped, the version served and the pinned
     * ones first: a drop decided before the retirement ended may have taken any of them. A view the warehouse refuses
     * is [Outcome.gone], unless it is there all the same, and keeps none of the others from being made.
     */
    suspend fun restore(): Outcome {
        val pinned = pinnedVersions(state.distribution)
        val servedFirst = compareByDescending<DatasetArtifact> { it.version == state.current }
            .thenByDescending { it.version in pinned }
        val artifacts = state.versions.map { it.artifact }
            .filterNot { it.version in state.droppedVersions }
            .sortedWith(servedFirst)
        val refused = ArrayList<String>()
        val failure = untilFailure(artifacts) { if (!restored(it)) refused += nameOf(it) }
        return Outcome(refused, failure)
    }

    private suspend fun restored(artifact: DatasetArtifact): Boolean = try {
        warehouse.create(artifact)
        true
    } catch (refused: DatasetWarehouseException) {
        val there = warehouse.columnsOf(artifact) != null
        logger.warn {
            "The view ${nameOf(artifact)} cannot be created again${if (there) ", and stays as it is" else ""}: " +
                refused.message
        }
        there
    }

    /** Runs [act] on each of [artifacts], up to the first that fails: that failure, or null when none did. */
    private suspend fun untilFailure(
        artifacts: List<DatasetArtifact>,
        act: suspend (DatasetArtifact) -> Unit,
    ): Exception? {
        for (artifact in artifacts) {
            try {
                act(artifact)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") // Whatever it was, what is done is recorded before the rest.
                failed: Exception,
            ) {
                return failed
            }
        }
        return null
    }

    private fun nameOf(artifact: DatasetArtifact) = "${artifact.database}.${artifact.view}"

    private companion object {
        val logger = KotlinLogging.logger {}
    }
}

/** The columns [artifact]'s view gives now; null when it is gone, or can be read no more. */
internal suspend fun DatasetWarehouse.columnsOf(artifact: DatasetArtifact): List<SourceColumn>? {
    val view = "${DatasetCompiler.quote(artifact.database)}.${DatasetCompiler.quote(artifact.view)}"
    return (describe("SELECT * FROM $view") as? Described.Columns)?.columns
}
