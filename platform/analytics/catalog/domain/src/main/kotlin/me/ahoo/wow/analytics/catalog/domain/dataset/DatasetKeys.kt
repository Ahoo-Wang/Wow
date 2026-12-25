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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.api.decide.reject

/**
 * Guards a dataset's key columns (scope columns and `identity`) so every published view is readable by query nodes
 * and keeps stable pagination: keys are single non-null values and `identity` never reads a `LEFT`-joined governed
 * source whose columns are masked for unauthorized callers.
 */
internal object DatasetKeys {
    private const val ARRAY_PREFIX = "Array("

    /** Rejects [artifact] with [DatasetRejections.DEFINITION_INVALID] if [warehouse] describes an invalid key. */
    suspend fun requireDescribedKeys(artifact: DatasetArtifact, warehouse: DatasetWarehouse) {
        val keyProblems = warehouse.describe(artifact.select)?.let { problems(artifact, it) }.orEmpty()
        if (keyProblems.isNotEmpty()) reject(DatasetRejections.DEFINITION_INVALID, keyProblems.joinToString(" "))
    }

    /**
     * Validates keys via `describe` before creating [artifact]'s view on a command path; if `describe` returned null
     * and the created view still has an invalid key, drops it and rejects with [DatasetRejections.DEFINITION_INVALID].
     */
    suspend fun createCommandView(artifact: DatasetArtifact, warehouse: DatasetWarehouse): List<SourceColumn> {
        requireDescribedKeys(artifact, warehouse)
        return createChecked(artifact, warehouse) { reject(DatasetRejections.DEFINITION_INVALID, it) }
    }

    /** Creates [artifact]'s view on recompile, dropping it and throwing [DatasetWarehouseException] if a key is bad. */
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

    /** Records [join]'s alias in [maskedAliases] and returns `true` when [join] masks [source]'s columns. */
    fun recordMaskedJoin(
        join: DatasetJoin,
        mode: JoinAccessMode,
        source: BoundSource?,
        maskedAliases: MutableSet<String>,
    ): Boolean {
        val masked = join.kind == DatasetJoinKind.LEFT && mode == JoinAccessMode.MASK_COLUMNS &&
            source != null && DatasetSourceChecks.governs(source.state)
        if (masked) maskedAliases += join.alias
        return masked
    }

    /** Records a problem when [identity] reads any source whose resolved root alias is in [maskedAliases]. */
    fun checkMaskedIdentity(
        identity: String?,
        rootAliases: List<String>,
        maskedAliases: Set<String>,
        problems: DatasetProblems,
    ) {
        if (identity == null || maskedAliases.isEmpty()) return
        val masked = rootAliases.filter { it in maskedAliases }.distinct()
        if (masked.isEmpty()) return
        problems += "The identity column $identity reads $masked, whose columns a LEFT join masks from callers its " +
            "access policy denies: masked, the key is null, and pages repeat or miss rows. Join it as INNER, or " +
            "with accessMode RESTRICT and a key that is never null (ifNull), or drop identity."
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
