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

import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceKind
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import java.security.MessageDigest
import java.util.HexFormat

/**
 * What decides which rows of a source a caller reads, beside the dataset's own scope: the [attributes] each row of its
 * table has a column of (`access_<name>`), and the policy that compares them ([mode], [digest] and [rule], as
 * `wow_catalog` says them).
 *
 * The dataset's scope is its subject's tenant, owner and space, which says nothing of the owners and spaces of what the
 * subject is joined with. So a joined Wow source is held to its own access whether a policy decides it or the default rule
 * does; a subject read by the default rule is held to the dataset's scope, which is that rule.
 */
internal data class DatasetRowAccess(
    val attributes: List<SourceAccessAttribute>,
    val mode: String,
    val digest: String,
    val rule: String,
) {
    companion object {
        private const val ACCESS_COLUMN = "access"

        /** The default rule in the canonical form a policy's rule is written in, whose digest is of this text. */
        private const val OWNER_AND_SPACE_RULE = """{"type":"owner-and-space"}"""

        /**
         * The default rule, by the owner and the space the Sink writes of every row of a current state: a node reads it as
         * it reads the aggregate itself, by the aggregate's ownership.
         */
        val OWNER_AND_SPACE = DatasetRowAccess(
            attributes = listOf(SourceAccessAttribute("owner", "string"), SourceAccessAttribute("space", "string")),
            mode = "declarative",
            digest = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(OWNER_AND_SPACE_RULE.toByteArray(Charsets.UTF_8)),
            ),
            rule = OWNER_AND_SPACE_RULE,
        )

        /** What the rows of a dataset's subject, a source of [state], are held to beside its scope; null when nothing is. */
        fun ofSubject(state: SourceState): DatasetRowAccess? =
            if (DatasetSourceChecks.governs(state)) policyOf(state) else null

        /**
         * What the rows of a source of [state] are held to where it is joined, or rolled up and joined; null of an
         * analyst's, which has no aggregate a node could read an access of ([joinProblem]).
         */
        fun ofJoined(state: SourceState): DatasetRowAccess? = when {
            !state.exists || state.kind != SourceKind.WOW -> null
            DatasetSourceChecks.governs(state) -> policyOf(state)
            else -> OWNER_AND_SPACE
        }

        private fun policyOf(state: SourceState): DatasetRowAccess? = state.enrichment?.let {
            DatasetRowAccess(it.accessAttributes, it.accessPolicyMode, it.accessPolicyDigest, it.accessPolicyRule)
        }

        /**
         * Why [source] may not be joined by [mode], as what the join does: its rows belong to owners or spaces that nothing
         * of the join would hold a caller to. Null when they do not, when its own access holds them ([ofJoined]), or when
         * an approver is asked to let them be read without (`REFERENCE_ONLY`).
         */
        fun joinProblem(source: BoundSource, mode: JoinAccessMode): String? {
            val state = source.state
            if (mode == JoinAccessMode.REFERENCE_ONLY || DatasetSourceChecks.governs(state)) return null
            if (state.kind == SourceKind.ANALYST) {
                val owned = listOfNotNull(state.ownerColumn, state.spaceColumn)
                if (owned.isEmpty()) return null
                return "reads the source ${source.id}, whose rows belong to the owners or spaces its columns $owned " +
                    "name: an analyst's table has no access rule to hold them to, and the dataset's scope is its " +
                    "subject's alone. Make it the subject, or $EXEMPT"
            }
            val columns = OWNER_AND_SPACE.attributes.map { "${ACCESS_COLUMN}_${it.name}" }
            if (DatasetLineage.hasDescribedAccessColumns(state, columns)) return null
            val aggregate = state.enrichment?.let { "${it.context}.${it.aggregate}" } ?: source.id
            return "reads the source ${source.id}, whose table ${state.table} has not the columns " +
                "${listOf(ACCESS_COLUMN) + columns}, or its wow_catalog row does not list them: by them the default rule " +
                "of $aggregate keeps the rows of each owner and space apart. Join the aggregate's current state " +
                "(its _state or _state_flat table), or $EXEMPT"
        }

        private const val EXEMPT =
            "join it with accessMode REFERENCE_ONLY, which takes an approver and reads no sensitive value."
    }
}
