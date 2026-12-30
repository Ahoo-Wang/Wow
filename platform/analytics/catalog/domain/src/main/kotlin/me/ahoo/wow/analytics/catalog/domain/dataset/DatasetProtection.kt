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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReadUse
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetAccessSource
import me.ahoo.wow.analytics.catalog.api.dataset.showsMoreThan
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode

/** Compiled subject scope columns and any sensitive scope fields protected like regular dataset fields. */
internal class CompiledScope(
    val value: DatasetScope,
    val columns: List<Pair<String, DatasetExpression.Ref>>,
    /** The columns the subject's source marks sensitive, as fields protected as any column read from them is. */
    val protected: List<DatasetField>,
)

/**
 * Protection facts extracted from a full or partial compilation so [DatasetExposure] compares bound sources
 * uniformly even while another source is absent or under review: [bound] is null when every source bound, [scope]
 * is null when the subject did not bind, and [sensitivities] / [approvals] are lower bounds from bound sources.
 */
internal data class DatasetProtection(
    val bound: Set<String>?,
    val scope: DatasetScope?,
    val scopeReads: List<String>,
    val accessSources: List<PublishedDatasetAccessSource>,
    val sensitivities: Map<String, DatasetSensitivity>,
    val approvals: List<DatasetApproval>,
    val reads: List<String>,
) {
    companion object {
        val NONE = DatasetProtection(
            bound = emptySet(),
            scope = null,
            scopeReads = emptyList(),
            accessSources = emptyList(),
            sensitivities = emptyMap(),
            approvals = emptyList(),
            reads = emptyList(),
        )

        /** Protection snapshot of a fully compiled [artifact]. */
        fun of(artifact: DatasetArtifact): DatasetProtection = DatasetProtection(
            bound = null,
            scope = artifact.scope,
            scopeReads = emptyList(),
            accessSources = artifact.accessSources,
            sensitivities = artifact.fields
                .mapNotNull { field -> field.sensitivity?.let { field.name to it } }
                .toMap(),
            approvals = artifact.approvals,
            reads = emptyList(),
        )

        /** Partial protection facts gathered from every source that bound in [aliases]. */
        @Suppress("LongParameterList")
        fun partial(
            definition: DatasetDefinition,
            subject: BoundSource?,
            aliases: Map<String, BoundSource>,
            maskLineage: DatasetMaskLineage,
            columnExpressions: List<Pair<String, DatasetExpression>>,
            columnSensitivities: Map<String, DatasetSensitivity>,
            approvals: List<DatasetApproval>,
        ): DatasetProtection {
            val compiledScope = subject?.let(::scopeOf)
            val scopeReads = compiledScope?.columns.orEmpty().map { (name, ref) ->
                "${DatasetCompiler.quote(ref.alias)}.${DatasetCompiler.quote(ref.column)} AS " +
                    DatasetCompiler.quote(name)
            }
            val sensitivities = buildMap {
                compiledScope?.protected.orEmpty().forEach { field ->
                    field.sensitivity?.let { put(field.name, it) }
                }
                putAll(columnSensitivities)
            }
            return DatasetProtection(
                bound = aliases.keys.toSet(),
                scope = compiledScope?.value,
                scopeReads = scopeReads,
                accessSources = accessSourcesOf(definition, aliases, maskLineage, columnExpressions),
                sensitivities = sensitivities,
                approvals = approvals.toList(),
                reads = aliases.values.map(::readToken),
            )
        }

        /**
         * The subject's scope: its tenant, owner and space columns, as `tenant_id`, `owner_id`, `space_id`. A caller's
         * scope compares them as they are stored; what a query returns of one, or compares it with, follows its
         * source's mark.
         */
        fun scopeOf(subject: BoundSource): CompiledScope {
            val state = subject.state
            val columns = listOfNotNull(
                state.tenantColumn.takeUnless { state.tenantless }?.let { DatasetBinder.TENANT to it },
                state.ownerColumn?.let { DatasetBinder.OWNER to it },
                state.spaceColumn?.let { DatasetBinder.SPACE to it },
            ).map { (name, column) -> name to DatasetExpression.Ref(subject.alias, column) }
            val names = columns.map { it.first }.toSet()
            val scope = RelationScope.of(subject, emptyList())
            return CompiledScope(
                DatasetScope(
                    tenant = DatasetBinder.TENANT.takeIf { it in names },
                    owner = DatasetBinder.OWNER.takeIf { it in names },
                    space = DatasetBinder.SPACE.takeIf { it in names },
                    tenantless = state.tenantless,
                ),
                columns,
                columns.mapNotNull { (name, ref) ->
                    scope.sensitivityOf(listOf(ref), keepMask = true)?.let {
                        DatasetField(
                            name = name,
                            sensitivity = redactedUnlessText(it, ref, scope),
                            inputs = scope.inputsOf(ref),
                        )
                    }
                },
            )
        }

        fun scopeOf(dataset: BoundDataset): CompiledScope = scopeOf(dataset.subject)

        private data class AccessJoinEntry(
            val source: BoundSource,
            val kind: DatasetJoinKind,
            val mode: JoinAccessMode,
            val allowUnmatched: Boolean,
        )

        /**
         * The sources of [dataset] whose rows are held to an access of their own ([DatasetRowAccess]): its subject when a
         * policy decides its rows, and each Wow source joined to it, by a policy or the default rule; each with its join
         * mode, hidden `__access_<a>_` column prefix, attributes, dependent exposed columns, and policy metadata.
         */
        fun accessSourcesOf(dataset: BoundDataset): List<PublishedDatasetAccessSource> = buildAccessSources(
            subject = dataset.subject,
            joins = dataset.joins.map { AccessJoinEntry(it.source, it.kind, it.accessMode, it.allowUnmatched) },
            columns = dataset.columns.map { it.name to it.expression },
            maskLineage = dataset.maskLineage,
        )

        private fun accessSourcesOf(
            definition: DatasetDefinition,
            aliases: Map<String, BoundSource>,
            maskLineage: DatasetMaskLineage,
            columns: List<Pair<String, DatasetExpression>>,
        ): List<PublishedDatasetAccessSource> {
            val seen = hashSetOf(definition.subject)
            val joins = definition.joins.mapNotNull { join ->
                if (!seen.add(join.alias)) return@mapNotNull null
                val bound = aliases[join.alias] ?: return@mapNotNull null
                AccessJoinEntry(
                    source = bound,
                    kind = join.kind,
                    mode = DatasetMaskLineage.effectiveMode(join),
                    allowUnmatched = join.kind == DatasetJoinKind.LEFT && join.allowUnmatched,
                )
            }
            return buildAccessSources(aliases[definition.subject], joins, columns, maskLineage)
        }

        private fun buildAccessSources(
            subject: BoundSource?,
            joins: List<AccessJoinEntry>,
            columns: List<Pair<String, DatasetExpression>>,
            maskLineage: DatasetMaskLineage,
        ): List<PublishedDatasetAccessSource> = buildList {
            subject?.let {
                entryOf(
                    bound = it,
                    role = DatasetAccessRole.PRIMARY,
                    joinKind = DatasetJoinKind.INNER,
                    mode = JoinAccessMode.RESTRICT,
                    allowUnmatched = false,
                    columns = columns,
                    maskLineage = maskLineage,
                )?.let(::add)
            }
            joins.forEach { join ->
                val role = if (join.kind == DatasetJoinKind.LEFT) {
                    DatasetAccessRole.LEFT
                } else {
                    DatasetAccessRole.INNER
                }
                entryOf(
                    bound = join.source,
                    role = role,
                    joinKind = join.kind,
                    mode = join.mode,
                    allowUnmatched = join.allowUnmatched,
                    columns = columns,
                    maskLineage = maskLineage,
                )?.let(::add)
            }
        }

        @Suppress("LongParameterList")
        private fun entryOf(
            bound: BoundSource,
            role: DatasetAccessRole,
            joinKind: DatasetJoinKind,
            mode: JoinAccessMode,
            allowUnmatched: Boolean,
            columns: List<Pair<String, DatasetExpression>>,
            maskLineage: DatasetMaskLineage,
        ): PublishedDatasetAccessSource? {
            val subject = role == DatasetAccessRole.PRIMARY
            val held = if (subject) DatasetRowAccess.ofSubject(bound.state) else DatasetRowAccess.ofJoined(bound.state)
            val access = held ?: return null
            val enrichment = bound.state.enrichment ?: return null
            val exempt = mode == JoinAccessMode.REFERENCE_ONLY
            val masking = joinKind == DatasetJoinKind.LEFT && mode == JoinAccessMode.MASK_COLUMNS
            val prefix = if (exempt) null else "${DatasetBinder.HIDDEN_ACCESS_PREFIX}${bound.alias}_"
            val raw = if (exempt) null else "${DatasetBinder.HIDDEN_ACCESS_PREFIX}${bound.alias}__raw"
            val dependent = columns
                .filter { (_, expr) ->
                    expr.refs().any { ref ->
                        if (masking) {
                            bound.alias in maskLineage.maskedBy(ref.alias)
                        } else {
                            maskLineage.rootOf(ref.alias) == bound.alias
                        }
                    }
                }
                .map { it.first }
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
                attributes = if (exempt) emptyList() else access.attributes,
                dependentColumns = dependent,
                ownership = enrichment.ownership,
                policyMode = access.mode,
                policyDigest = access.digest,
                policyRule = access.rule,
                service = enrichment.service,
            )
        }

        /**
         * Resolves the effective [DatasetSensitivity] for a dataset column from the known lineage of what [expression]
         * reads and any explicit [given] sensitivity, recording publication approvals when computing from sensitive
         * inputs or lowering protection. A [given] that keeps no character redacts what its lineage redacts, at any
         * level: at its lineage's or above it asks for no less, so it takes no approval; below it, it still takes one.
         */
        @Suppress("LongParameterList")
        fun columnSensitivity(
            column: String,
            expression: DatasetExpression,
            computed: Boolean,
            given: DatasetSensitivity?,
            scope: RelationScope,
            approvals: MutableList<DatasetApproval>,
        ): DatasetSensitivity? {
            val refs = expression.refs()
            val lineage = DatasetLineage.sensitivityOf(scope.known(refs).flatMap { it.origins }, keepMask = !computed)
            val sensitive = scope.sensitive(refs)
            if (computed && sensitive.isNotEmpty()) {
                approvals += DatasetApproval.SensitiveRead(
                    use = DatasetReadUse.COLUMN,
                    name = column,
                    values = sensitive,
                )
            }
            val declared = given?.let { if (it.level == null) DatasetSensitivity() else redactedAs(it, lineage) }
            if (declared != null && lineage != null && declared.showsMoreThan(lineage)) {
                approvals += DatasetApproval.ProtectionLowered(
                    column = column,
                    given = declared,
                    lineage = lineage,
                )
            }
            val effective = if (declared == null) lineage else declared.takeUnless { it.level == null }
            return effective?.let { redactedUnlessText(it, expression, scope) }
        }

        /**
         * [given], a protection of some level, redacted as its [lineage] is when it keeps no character, whichever of the
         * two levels is the higher: an approver who is told of a lower level alone lowers that alone, and no redact
         * turns unsaid into a mask that shows how long the value is.
         */
        private fun redactedAs(given: DatasetSensitivity, lineage: DatasetSensitivity?): DatasetSensitivity {
            val inherits = lineage != null && lineage.redact && given.keepsNothing()
            return if (inherits) given.copy(redact = true) else given
        }

        /**
         * [sensitivity] redacted when it keeps no character of an [expression] that is not a text column: the view shows
         * such a value as text, and a mask as long as that text tells `true` from `false`, or a small number from a large
         * one. What is computed counts as such whatever it gives, as it may be the text of one (`toString(o.vip)`). An
         * [expression] that reads what is not there now is left as it is: its type is not known.
         */
        private fun redactedUnlessText(
            sensitivity: DatasetSensitivity,
            expression: DatasetExpression,
            scope: RelationScope,
        ): DatasetSensitivity {
            val refs = expression.refs()
            if (sensitivity.redact || !sensitivity.keepsNothing() || scope.known(refs).size < refs.size) {
                return sensitivity
            }
            return if (DatasetValueTypes.isText(expression, scope)) sensitivity else sensitivity.copy(redact = true)
        }

        private fun DatasetSensitivity.keepsNothing(): Boolean = keepPrefix == 0 && keepSuffix == 0

        private fun readToken(source: BoundSource): String {
            val table = "${DatasetCompiler.quote(source.state.database)}.${DatasetCompiler.quote(source.state.table)}"
            val alias = DatasetCompiler.quote(source.alias)
            return if (source.state.tableReadMode == TableReadMode.FINAL) {
                "$table FINAL) AS $alias"
            } else {
                "$table AS $alias"
            }
        }
    }
}
