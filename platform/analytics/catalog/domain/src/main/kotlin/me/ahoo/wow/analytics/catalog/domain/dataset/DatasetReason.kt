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

import me.ahoo.wow.analytics.catalog.domain.source.SourceSensitivity
import me.ahoo.wow.api.query.annotation.SensitivityLevel

/**
 * A reason a publication takes an approver for ([DatasetBinder]), read back from its sentence, so that a reason approved
 * before is told from one that asks for more ([covers]). A sentence of no form this knows covers itself alone.
 *
 * These sentences are stored with every published version ([me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact]):
 * one reworded in the binder no longer covers the one a version was approved with, and ends its serving, unless this
 * reads the former wording too.
 */
internal sealed interface DatasetReason {
    /** Whether an approver of this reason approved [other] too: the same, or the same of less. */
    fun covers(other: DatasetReason): Boolean

    /** Any other [text]. */
    private data class Text(val text: String) : DatasetReason {
        override fun covers(other: DatasetReason): Boolean = this == other
    }

    /** A [sentence] that names sensitive [values], each with the rank of its level: `[o.phone (DISPLAY), …]`. */
    private data class Values(val sentence: String, val values: Map<String, Int>) : DatasetReason {
        override fun covers(other: DatasetReason): Boolean = other is Values && sentence == other.sentence &&
            other.values.all { (value, rank) -> values[value]?.let { it >= rank } == true }
    }

    /**
     * The [column] protected as the definition [given] says, which its lineage is more than: at the level of [rank], or,
     * at no higher one (rank 0 here), by a mask that keeps [prefix] and [suffix] characters.
     */
    private data class Loosened(
        val column: String,
        val given: String?,
        val rank: Int,
        val prefix: Int = 0,
        val suffix: Int = 0,
    ) : DatasetReason {
        override fun covers(other: DatasetReason): Boolean = other is Loosened && column == other.column && when {
            rank > 0 -> rank >= other.rank
            else -> other.rank == 0 && given == other.given && prefix <= other.prefix && suffix <= other.suffix
        }
    }

    companion object {
        private val LEVELS = SensitivityLevel.entries.joinToString("|")

        /** A value as [DatasetExpression.Ref] prints it, between backticks what is no plain name, and its level. */
        private val VALUE = Regex("""((?:[A-Za-z0-9_{}.-]|`[^`]*`)+) \(($LEVELS)\)""")
        private val VALUES = Regex("""\[($VALUE(?:, $VALUE)*)]""")
        private val LOWER =
            Regex("""(The column \w+) is given (?:no protection|$LEVELS), lower than its lineage's ($LEVELS)\.""")
        private val LONGER =
            Regex("""(The column \w+) keeps more characters \((\d+/\d+)\) than its lineage's \((\d+/\d+)\)\.""")

        fun of(text: String): DatasetReason {
            LOWER.matchEntire(text)?.let { match ->
                val (column, level) = match.destructured
                return Loosened(column, null, rankOf(level))
            }
            LONGER.matchEntire(text)?.let { match ->
                val (column, given, lineage) = match.destructured
                val (prefix, suffix) = lineage.split('/').map(String::toInt)
                return Loosened(column, given, 0, prefix, suffix)
            }
            val named = VALUES.findAll(text).singleOrNull() ?: return Text(text)
            val values = VALUE.findAll(named.value).map { it.groupValues[1] to rankOf(it.groupValues[2]) }.toList()
            if (values.distinctBy { it.first }.size != values.size) return Text(text)
            return Values(text.replaceRange(named.range, "[]"), values.toMap())
        }

        private fun rankOf(level: String): Int = SourceSensitivity.rank(SensitivityLevel.valueOf(level))
    }
}
