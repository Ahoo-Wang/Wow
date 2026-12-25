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

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetAccessRole
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetAccessSource
import me.ahoo.wow.analytics.catalog.domain.source.SourceSensitivity

/** Compiled subject scope columns and any sensitive scope fields protected like regular dataset fields. */
internal class CompiledScope(
    val value: DatasetScope,
    val columns: List<Pair<String, DatasetExpression.Ref>>,
    /** The columns the subject's source marks sensitive, as fields protected as any column read from them is. */
    val protected: List<DatasetField>,
)

/** Computes compiled dataset scope, governed access-source bindings, and column sensitivity/approval lineage. */
internal object DatasetProtection {
    /**
     * The subject's scope: its tenant, owner and space columns, as `tenant_id`, `owner_id`, `space_id`. A caller's scope
     * compares them as they are stored; what a query returns of one, or compares it with, follows its source's mark.
     */
    fun scopeOf(dataset: BoundDataset): CompiledScope {
        val subject = dataset.subject
        val state = subject.state
        val columns = listOfNotNull(
            state.tenantColumn.takeUnless { state.tenantless }?.let { DatasetBinder.TENANT to it },
            state.ownerColumn?.let { DatasetBinder.OWNER to it },
            state.spaceColumn?.let { DatasetBinder.SPACE to it },
        ).map { (name, column) -> name to DatasetExpression.Ref(subject.alias, column) }
        val names = columns.map { it.first }.toSet()
        return CompiledScope(
            DatasetScope(
                tenant = DatasetBinder.TENANT.takeIf { it in names },
                owner = DatasetBinder.OWNER.takeIf { it in names },
                space = DatasetBinder.SPACE.takeIf { it in names },
                tenantless = dataset.tenantless,
            ),
            columns,
            columns.mapNotNull { (name, ref) ->
                dataset.scope.sensitivityOf(listOf(ref), keepMask = true)?.let {
                    DatasetField(name = name, sensitivity = it, inputs = dataset.scope.inputsOf(ref))
                }
            },
        )
    }

    /**
     * Governed source bindings compiled from [dataset]'s subject and joins, capturing each governed alias's join mode,
     * hidden `__access_<a>_` column prefix, attributes, dependent exposed columns, and Layer 1 policy metadata.
     */
    fun accessSourcesOf(dataset: BoundDataset): List<PublishedDatasetAccessSource> {
        val maskLineage = dataset.maskLineage

        fun dependentColumns(alias: String, masking: Boolean): List<String> = dataset.columns
            .filter { col ->
                col.expression.refs().any { ref ->
                    if (masking) alias in maskLineage.maskedBy(ref.alias) else maskLineage.rootOf(ref.alias) == alias
                }
            }
            .map { it.name }

        fun entryOf(
            bound: BoundSource,
            role: DatasetAccessRole,
            joinKind: DatasetJoinKind,
            mode: JoinAccessMode,
            allowUnmatched: Boolean,
        ): PublishedDatasetAccessSource? {
            if (!DatasetSourceChecks.governs(bound.state)) return null
            val enrichment = bound.state.enrichment ?: return null
            val exempt = mode == JoinAccessMode.REFERENCE_ONLY
            val masking = joinKind == DatasetJoinKind.LEFT && mode == JoinAccessMode.MASK_COLUMNS
            val prefix = if (exempt) null else "${DatasetBinder.HIDDEN_ACCESS_PREFIX}${bound.alias}_"
            val raw = if (exempt) null else "${DatasetBinder.HIDDEN_ACCESS_PREFIX}${bound.alias}__raw"
            return PublishedDatasetAccessSource(
                alias = bound.alias,
                context = enrichment.context,
                aggregate = enrichment.aggregate,
                joinKind = joinKind,
                role = role,
                accessMode = mode,
                allowUnmatched = allowUnmatched,
                accessColumnPrefix = prefix,
                rawAccessColumn = raw,
                attributes = if (exempt) emptyList() else enrichment.accessAttributes,
                dependentColumns = dependentColumns(bound.alias, masking),
                ownership = enrichment.ownership,
                policyMode = enrichment.accessPolicyMode,
                policyDigest = enrichment.accessPolicyDigest,
                policyRule = enrichment.accessPolicyRule,
                service = enrichment.service,
            )
        }

        return buildList {
            entryOf(
                dataset.subject,
                role = DatasetAccessRole.PRIMARY,
                joinKind = DatasetJoinKind.INNER,
                mode = JoinAccessMode.RESTRICT,
                allowUnmatched = false,
            )?.let(::add)
            dataset.joins.forEach { join ->
                val role = if (join.kind == DatasetJoinKind.LEFT) DatasetAccessRole.LEFT else DatasetAccessRole.INNER
                entryOf(
                    join.source,
                    role = role,
                    joinKind = join.kind,
                    mode = join.accessMode,
                    allowUnmatched = join.allowUnmatched,
                )?.let(::add)
            }
        }
    }

    /**
     * Resolves the effective [DatasetSensitivity] for a dataset column from its [expression] lineage and any explicit
     * [given] sensitivity, recording publication approvals when computing from sensitive inputs or lowering protection.
     */
    @Suppress("LongParameterList")
    fun columnSensitivity(
        what: String,
        expression: DatasetExpression,
        computed: Boolean,
        given: DatasetSensitivity?,
        scope: RelationScope,
        approvals: MutableList<String>,
    ): DatasetSensitivity? {
        val lineage = scope.sensitivityOf(expression.refs(), keepMask = !computed)
        val sensitive = scope.sensitive(expression.refs())
        if (computed && sensitive.isNotEmpty()) {
            approvals += "$what computes from the sensitive values $sensitive."
        }
        if (given != null && lineage != null) {
            val givenRank = SourceSensitivity.rank(given.level)
            val lineageRank = SourceSensitivity.rank(lineage.level)
            if (givenRank < lineageRank) {
                approvals += "$what is given ${given.level ?: "no protection"}, lower than its lineage's ${lineage.level}."
            } else if (given.keepPrefix > lineage.keepPrefix || given.keepSuffix > lineage.keepSuffix) {
                approvals += "$what keeps more characters (${given.keepPrefix}/${given.keepSuffix}) " +
                    "than its lineage's (${lineage.keepPrefix}/${lineage.keepSuffix})."
            }
        }
        return given?.takeUnless { it.level == null } ?: lineage.takeIf { given == null }
    }
}
