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
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.api.decide.reject

/**
 * Guards a dataset's key columns (scope columns and `identity`) so every published view is readable by query nodes
 * and keeps stable pagination: keys are single non-null values and `identity` never reads a `LEFT`-joined governed
 * source whose columns are masked for unauthorized callers. It guards the publication as a whole too: one that no query
 * node could read ([DatasetWarehouse.unreadable]) is refused before it is stored, not at its first query.
 */
internal object DatasetKeys {
    private const val ARRAY_PREFIX = "Array("

    /**
     * Rejects [artifact] with [DatasetRejections.VIEW_FAILED] and the reason if [warehouse] refuses its query or there
     * is no warehouse, and with [DatasetRejections.DEFINITION_INVALID] if it describes an invalid key or columns whose
     * publication no query node could read.
     */
    suspend fun requireDescribedKeys(artifact: DatasetArtifact, warehouse: DatasetWarehouse) {
        val described = try {
            warehouse.describe(artifact.select)
        } catch (none: NoDatasetWarehouseException) {
            rejectView(artifact, none.message)
        }
        val columns = when (described) {
            is Described.Columns -> described.columns
            is Described.Refused -> rejectView(artifact, described.reason)
        }
        val keyProblems = problems(artifact, columns)
        if (keyProblems.isNotEmpty()) reject(DatasetRejections.DEFINITION_INVALID, keyProblems.joinToString(" "))
        requireReadable(artifact.copy(columns = columns), warehouse)
    }

    /**
     * Rejects [artifact], whose columns are known, with [DatasetRejections.DEFINITION_INVALID] if no query node could
     * read its publication. Its view, if there is one, stays as it is.
     */
    fun requireReadable(artifact: DatasetArtifact, warehouse: DatasetWarehouse) {
        val unreadable = unreadable(artifact, warehouse)
        if (unreadable.isNotEmpty()) reject(DatasetRejections.DEFINITION_INVALID, unreadable.joinToString(" "))
    }

    /** Why no query node could read a publication of [artifact], whose columns are known; empty when one can. */
    fun unreadable(artifact: DatasetArtifact, warehouse: DatasetWarehouse): List<String> =
        warehouse.unreadable(artifact).map { "No query node could read ${artifact.context}.${artifact.name}: $it" }

    /**
     * Validates [artifact]'s query, keys and publication via `describe` before creating its view on a command path; if
     * the created view has an invalid key all the same, drops it and rejects with
     * [DatasetRejections.DEFINITION_INVALID], as it does, without dropping it, when no query node could read it. A view
     * the warehouse refuses, or there is no warehouse for, is rejected with [DatasetRejections.VIEW_FAILED].
     */
    suspend fun createCommandView(artifact: DatasetArtifact, warehouse: DatasetWarehouse): List<SourceColumn> {
        requireDescribedKeys(artifact, warehouse)
        return try {
            createChecked(artifact, warehouse) { reject(DatasetRejections.DEFINITION_INVALID, it) }
        } catch (failed: DatasetWarehouseException) {
            rejectView(artifact, failed.message)
        } catch (none: NoDatasetWarehouseException) {
            rejectView(artifact, none.message)
        }
    }

    /** Rejects a command that takes [artifact]'s view, which could not be created for [reason]. */
    fun rejectView(artifact: DatasetArtifact, reason: String?): Nothing =
        reject(DatasetRejections.VIEW_FAILED, "The view ${artifact.database}.${artifact.view}: $reason")

    /**
     * Creates [artifact]'s view where no command asked for that version by name (a recompilation, a pin kept), dropping
     * it and throwing [DatasetWarehouseException] if a key is bad, and throwing one if no query node could read it.
     */
    suspend fun createRecompiledView(artifact: DatasetArtifact, warehouse: DatasetWarehouse): List<SourceColumn> =
        createChecked(artifact, warehouse) { throw DatasetWarehouseException(it) }

    private suspend fun createChecked(
        artifact: DatasetArtifact,
        warehouse: DatasetWarehouse,
        onInvalid: (String) -> Nothing,
    ): List<SourceColumn> {
        val columns = warehouse.create(artifact)
        val keyProblems = problems(artifact, columns)
        if (keyProblems.isNotEmpty()) {
            warehouse.drop(artifact.database, listOf(artifact.view))
            onInvalid(keyProblems.joinToString(" "))
        }
        // The view stays: it may have been there before this call, as that of a version already stored.
        val unreadable = unreadable(artifact.copy(columns = columns), warehouse)
        if (unreadable.isNotEmpty()) onInvalid(unreadable.joinToString(" "))
        return columns
    }

    /** Why a node cannot key [artifact] on its view's [columns]; a key they do not name says nothing. */
    fun problems(artifact: DatasetArtifact, columns: List<SourceColumn>): List<String> {
        val types = columns.associate { it.name to it.type }
        val keys = listOfNotNull(
            artifact.scope.tenant?.let { it to false },
            artifact.scope.owner?.let { it to false },
            artifact.scope.space?.let { it to false },
            artifact.identity?.let { it to true },
        )
        return keys.mapNotNull { (name, identity) ->
            val type = types[name] ?: return@mapNotNull null
            when {
                type.startsWith(ARRAY_PREFIX) -> arrayProblem(name, type, identity)
                DatasetValueTypes.isNullableType(type) -> nullableProblem(name, type, identity)
                else -> null
            }
        }
    }

    private fun nullableProblem(name: String, type: String, identity: Boolean): String = if (identity) {
        "The identity column $name is $type: a query node keys on no column that may be null. " +
            "Compute it as a value that is never null, such as ifNull(<value>, <a value it never has>), " +
            "or drop identity."
    } else {
        "The scope column $name is $type: a query node keys on no column that may be null. " +
            "Name a column of the subject's source that is never null, or read the source through a view " +
            "that makes it non-null."
    }

    private fun arrayProblem(name: String, type: String, identity: Boolean): String = if (identity) {
        "The identity column $name is $type: a query node keys on no array. " +
            "Choose a column of one value, or drop identity."
    } else {
        "The scope column $name is $type: a query node keys on no array. Name a column of one value."
    }
}
