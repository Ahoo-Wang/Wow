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

import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumnSemantic
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetEnumValue
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReference
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.domain.source.SourceState

/** A source of a definition, under its [alias]: the catalog's source [id] as it is now ([state]). */
internal data class BoundSource(val alias: String, val id: String, val state: SourceState)

/** A join of a definition: [source] brought in by [kind], each key pairing a column before it with one of its own. */
internal data class BoundJoin(
    val source: BoundSource,
    val kind: DatasetJoinKind,
    val on: List<Pair<DatasetExpression.Ref, DatasetExpression.Ref>>,
    val accessMode: JoinAccessMode = if (kind == DatasetJoinKind.LEFT) JoinAccessMode.MASK_COLUMNS else JoinAccessMode.RESTRICT,
    val allowUnmatched: Boolean = kind == DatasetJoinKind.LEFT,
    val preUnnested: List<String> = emptyList(),
)

/**
 * A column of a definition: the [expression] it shows (a [DatasetExpression.Ref] unless [computed]), the
 * [sensitivity] its lineage, or the definition, gives it (null when it is not sensitive), and the aggregate its value
 * is the id of ([reference]).
 */
internal data class BoundColumn(
    val name: String,
    val expression: DatasetExpression,
    val computed: Boolean,
    val title: String?,
    val sensitivity: DatasetSensitivity?,
    val reference: DatasetReference? = null,
    val description: String? = null,
    val group: String? = null,
    val semantic: DatasetColumnSemantic? = null,
    val enumValues: List<DatasetEnumValue> = emptyList(),
    val exactNumber: Boolean? = null,
)

/**
 * A definition checked against the catalog: its [subject], [joins], [unnests], [rollups], [columns], [filters], and
 * [metrics], with every reference resolved; [approvals] says why publishing it takes an approver, empty when none.
 */
internal data class BoundDataset(
    val subject: BoundSource,
    val joins: List<BoundJoin>,
    val columns: List<BoundColumn>,
    val filters: List<DatasetExpression>,
    val identity: String?,
    val eventTime: String?,
    val approvals: List<String>,
    val unnests: List<BoundUnnest> = emptyList(),
    val rollups: List<BoundRollup> = emptyList(),
    val metrics: List<DatasetMetric> = emptyList(),
    val description: String? = null,
) {
    /** Whether the dataset has no tenant column: its subject is a shared dimension, and it is the default tenant's. */
    val tenantless: Boolean get() = subject.state.tenantless

    val sources: List<BoundSource> get() = listOf(subject) + joins.map { it.source }

    val unnestsByAlias: Map<String, BoundUnnest> get() = unnests.associateBy { it.alias }

    val rollupsByAlias: Map<String, BoundRollup> get() = rollups.associateBy { it.alias }

    val preUnnestedAliases: Set<String> get() = joins.flatMap { it.preUnnested }.toSet()

    /** The relational scope resolving every source, unnest, and rollup alias in this dataset. */
    val scope: RelationScope by lazy { RelationScope.of(this) }

    /** Transitive mask lineage for `LEFT` + `MASK_COLUMNS` governed joins. */
    val maskLineage: DatasetMaskLineage by lazy { DatasetMaskLineage.of(this) }

    /** Every typed JSON text sub-path and JSON array length path read by this dataset. */
    val typedReads: List<SourceColumn> get() = DatasetTypedReads.of(this)
}
