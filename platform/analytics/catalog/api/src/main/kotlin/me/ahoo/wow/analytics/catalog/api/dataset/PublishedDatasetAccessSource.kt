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

package me.ahoo.wow.analytics.catalog.api.dataset

import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute

/** Role a governed aggregate source plays in a compiled wide-table dataset. */
enum class DatasetAccessRole {
    /** Principal subject table of the dataset. */
    PRIMARY,

    /** Joined via `INNER JOIN`. */
    INNER,

    /** Joined via `LEFT JOIN`. */
    LEFT,
}

/**
 * Governed aggregate source participating in a dataset, carrying its join semantics, hidden access column prefix,
 * dependent exposed columns, and optional Layer 1 declarative policy metadata for query-node access enforcement.
 */
data class PublishedDatasetAccessSource(
    val alias: String,
    val context: String,
    val aggregate: String,
    val joinKind: DatasetJoinKind = DatasetJoinKind.INNER,
    val role: DatasetAccessRole = DatasetAccessRole.INNER,
    val accessMode: JoinAccessMode = JoinAccessMode.RESTRICT,
    val allowUnmatched: Boolean = true,
    val accessColumnPrefix: String? = null,
    val rawAccessColumn: String? = null,
    val attributes: List<SourceAccessAttribute> = emptyList(),
    val dependentColumns: List<String> = emptyList(),
    val ownership: String = "",
    val policyMode: String = "",
    val policyDigest: String = "",
    val policyRule: String = "",
    val service: String = "",
)
