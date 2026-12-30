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

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReadUse
import me.ahoo.wow.api.query.annotation.SensitivityLevel

/** One read of the sources: what may be published, and what they give today, approved or not. */
internal class DatasetCompilations(
    private val state: DatasetState,
    private val sources: DatasetSources,
    private val policy: DatasetPolicy,
) {
    /** Compiles [definition] once against a single read of its sources for both [Compiled.publishable] and [Compiled.today]. */
    suspend fun of(definition: DatasetDefinition, title: String? = state.title): Compiled {
        val states = sourcesOf(definition).associateWith { sources.source(it) }
        val version = state.nextVersion()
        val publishable = DatasetCompiler.compile(
            definition = definition,
            sources = states,
            context = state.context,
            name = state.name,
            version = version,
            database = policy.database,
            title = title,
            approvedOnly = policy.approveSources,
        )
        val today = if (policy.approveSources) {
            DatasetCompiler.compile(
                definition = definition,
                sources = states,
                context = state.context,
                name = state.name,
                version = version,
                database = policy.database,
                title = title,
                approvedOnly = false,
            )
        } else {
            publishable
        }
        return Compiled(publishable, today)
    }

    class Compiled(val publishable: DatasetCompilation, val today: DatasetCompilation)

    companion object {
        fun sourcesOf(definition: DatasetDefinition): List<String> =
            (definition.sources.map { it.sourceId } + definition.rollups.map { it.sourceId }).distinct()

        /** Whether [next] compiles to what [serving] is, but for its version. */
        fun same(serving: DatasetArtifact, next: DatasetArtifact): Boolean =
            next.copy(
                version = serving.version,
                view = serving.view,
                ddl = next.ddl.replace(next.view, serving.view),
                columns = serving.columns,
            ) == serving
    }
}

/** Renders [approval] into a human-readable diagnostic sentence for rejections and revision problems. */
internal fun textOf(approval: DatasetApproval): String = when (approval) {
    is DatasetApproval.SensitiveRead -> sensitiveReadText(approval)
    is DatasetApproval.ProtectionLowered -> protectionLoweredText(approval)
    is DatasetApproval.PolicyExempted ->
        "The join of ${approval.alias} exempts row-level access policy (REFERENCE_ONLY) on ${approval.aggregate}."

    is DatasetApproval.RollupKeysOmitted ->
        "The join of ${approval.alias} leaves out the rollup's groupBy keys ${approval.keys}, which repeats the subject's rows."

    DatasetApproval.EveryPublication ->
        "Every publication takes an approver (wow.analytics.catalog.require-publication-approval)."
}

private fun sensitiveReadText(approval: DatasetApproval.SensitiveRead): String {
    val prefix = approval.rollup?.let { "The rollup $it " } ?: "The "
    return when (approval.use) {
        DatasetReadUse.JOIN_KEY -> "The join of ${approval.name} keys on the sensitive values ${approval.values}."
        DatasetReadUse.GROUP_KEY -> "${prefix}groupBy ${approval.name} reads the sensitive values ${approval.values}."
        DatasetReadUse.COLUMN -> "The column ${approval.name} computes from the sensitive values ${approval.values}."
        DatasetReadUse.METRIC -> "${prefix}metric ${approval.name} aggregates sensitive values ${approval.values}."
        DatasetReadUse.FILTER -> "${prefix}filter ${approval.name} reads the sensitive values ${approval.values}."
        DatasetReadUse.UNNEST -> "${prefix}unnest ${approval.name} expands the sensitive values ${approval.values}."
    }
}

private fun protectionLoweredText(approval: DatasetApproval.ProtectionLowered): String = when {
    SensitivityLevel.compare(approval.given.level, approval.lineage.level) < 0 ->
        "The column ${approval.column} is given ${approval.given.level ?: "no protection"}, " +
            "lower than its lineage's ${approval.lineage.level}."

    approval.lineage.redact ->
        "The column ${approval.column} keeps characters (${approval.given.keepPrefix}/${approval.given.keepSuffix}) " +
            "of a value its lineage redacts."

    else ->
        "The column ${approval.column} keeps more characters " +
            "(${approval.given.keepPrefix}/${approval.given.keepSuffix}) than its lineage's " +
            "(${approval.lineage.keepPrefix}/${approval.lineage.keepSuffix})."
}
