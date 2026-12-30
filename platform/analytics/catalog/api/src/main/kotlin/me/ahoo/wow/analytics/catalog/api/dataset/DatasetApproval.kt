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

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.wow.api.query.annotation.SensitivityLevel

/**
 * Why publishing a dataset takes an approver, stored in structured form on [DatasetArtifact.approvals] and
 * [DatasetPublicationRequested.reasons] so an approval already granted is compared by rule ([covers]) rather than
 * prose, and consoles render it in the caller's language.
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonSubTypes(
    JsonSubTypes.Type(value = DatasetApproval.SensitiveRead::class, name = "sensitive-read"),
    JsonSubTypes.Type(value = DatasetApproval.ProtectionLowered::class, name = "protection-lowered"),
    JsonSubTypes.Type(value = DatasetApproval.PolicyExempted::class, name = "policy-exempted"),
    JsonSubTypes.Type(value = DatasetApproval.RollupKeysOmitted::class, name = "rollup-keys-omitted"),
    JsonSubTypes.Type(value = DatasetApproval.EveryPublication::class, name = "every-publication"),
)
sealed interface DatasetApproval {
    /** Whether an approver of this approved all that [required] asks. */
    fun covers(required: DatasetApproval): Boolean = this == required

    /** A join key, rollup group key, computed column, rollup metric, filter or unnest reading sensitive [values]. */
    data class SensitiveRead(
        val use: DatasetReadUse,
        val name: String,
        val rollup: String? = null,
        val values: List<DatasetSensitiveValue>,
    ) : DatasetApproval {
        override fun covers(required: DatasetApproval): Boolean = required is SensitiveRead &&
            use == required.use &&
            name == required.name &&
            rollup == required.rollup &&
            required.values.all { need ->
                values.any { it.ref == need.ref && !it.level.isLooserThan(need.level) }
            }
    }

    /** The dataset [column] is [given] less protection than its [lineage] asks. */
    data class ProtectionLowered(
        val column: String,
        val given: DatasetSensitivity,
        val lineage: DatasetSensitivity,
    ) : DatasetApproval {
        override fun covers(required: DatasetApproval): Boolean = required is ProtectionLowered &&
            column == required.column &&
            given == required.given &&
            !lineage.showsMoreThan(required.lineage)
    }

    /** The join of [alias] reads [aggregate] without its row-level access policy (`REFERENCE_ONLY`). */
    data class PolicyExempted(val alias: String, val aggregate: String) : DatasetApproval

    /** The join of rollup [alias] leaves out its `groupBy` [keys], repeating subject rows. */
    data class RollupKeysOmitted(val alias: String, val keys: List<String>) : DatasetApproval

    /** Every publication takes an approver (`wow.analytics.catalog.require-publication-approval`). */
    data object EveryPublication : DatasetApproval
}

/** Where a dataset definition reads a sensitive value in [DatasetApproval.SensitiveRead]. */
enum class DatasetReadUse {
    JOIN_KEY,
    GROUP_KEY,
    COLUMN,
    METRIC,
    FILTER,
    UNNEST,
}

/** One sensitive reference [ref] read at [level]. */
data class DatasetSensitiveValue(val ref: String, val level: SensitivityLevel) {
    override fun toString(): String = "$ref ($level)"
}

/**
 * Whether this protection shows more of a value than [other] does: a lower sensitivity level (none < `DISPLAY` <
 * `CONFIDENTIAL`), a mask where [other] redacts, or more leading or trailing characters kept in its mask. A redacted
 * value shows nothing, so it never shows more than a masked one.
 */
fun DatasetSensitivity.showsMoreThan(other: DatasetSensitivity): Boolean {
    if (other.level == null) return false
    if (level == null || SensitivityLevel.compare(level, other.level) < 0) return true
    if (redact || other.redact) return !redact
    return keepPrefix > other.keepPrefix || keepSuffix > other.keepSuffix
}

/** The approvals in [required] that no approval in this collection [DatasetApproval.covers], in [required]'s order. */
fun Collection<DatasetApproval>.uncovered(required: Collection<DatasetApproval>): List<DatasetApproval> =
    required.filter { need -> none { it.covers(need) } }
