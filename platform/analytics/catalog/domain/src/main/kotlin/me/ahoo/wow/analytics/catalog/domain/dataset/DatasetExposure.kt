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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.domain.source.SourceSensitivity
import me.ahoo.wow.api.query.annotation.SensitivityLevel

/** Whether a published version still protects what it serves as its sources ask today. */
internal object DatasetExposure {
    /**
     * Why serving [published] gives a value or a row that a publication of its definition today, [compiled], would
     * not; empty when it gives none: a definition that does not compile today, an approver a publication takes now and
     * did not then, rows read, scoped or governed otherwise (the view reads another tenant column of its source, or
     * reads it through `FINAL` now), and a field less protected than it is now. What says nothing of the protection (a
     * title, a description) is no reason.
     */
    fun of(published: DatasetArtifact, compiled: DatasetCompilation): List<String> = when (compiled) {
        is DatasetCompilation.Invalid -> compiled.problems
        is DatasetCompilation.Compiled -> of(published, compiled.artifact)
    }

    /**
     * Whether [published] may no longer be served, for what [compiled] says of its definition today: it protects less
     * ([of]), or the definition does not compile for another reason than what is not there for now, a source gone or
     * under review ([DatasetCompilation.Invalid.absent]), which says nothing of its protection.
     */
    fun exposed(published: DatasetArtifact, compiled: DatasetCompilation): Boolean = when (compiled) {
        is DatasetCompilation.Invalid -> !compiled.absent
        is DatasetCompilation.Compiled -> of(published, compiled.artifact).isNotEmpty()
    }

    /**
     * What [artifact]'s view reads its rows from and scopes them by: its DDL without its name, which holds the version,
     * and without its fields' own lines. A field of one definition reads another way only as its source's type or its
     * protection changes, and the fields' protections are compared as such.
     */
    private fun readOf(artifact: DatasetArtifact): List<String> {
        val fields = artifact.fields.map { " AS ${DatasetCompiler.quote(it.name)}" }
        val lines = artifact.ddl.substringAfter(" AS\n").lines()
        val from = lines.indexOfFirst { it.startsWith("FROM ") }
        return lines.filterIndexed { index, line ->
            index >= from || fields.none { line.removeSuffix(",").endsWith(it) }
        }
    }

    /**
     * The reasons [today] takes an approver for that [published] did not: another sentence, or one that names a value the
     * approved one did not, or at a higher level. One that names fewer, or at a lower level, was approved.
     */
    private fun unapproved(published: DatasetArtifact, today: DatasetArtifact): List<String> {
        val approved = published.approvals.map(::Reason)
        return today.approvals.filterNot { text ->
            val reason = Reason(text)
            approved.any { it.covers(reason) }
        }
    }

    /** An approval's sentence apart from the sensitive values it names, each with its level (`[o.phone (DISPLAY)]`). */
    private class Reason(text: String) {
        private val values: Map<String, Int> = NAMED.find(text)?.groupValues?.get(1)?.let { named ->
            VALUE.findAll(named).associate { it.groupValues[1] to rankOf(it.groupValues[2]) }
        }.orEmpty()
        private val sentence: String = if (values.isEmpty()) text else text.replaceFirst(NAMED, "[]")

        fun covers(other: Reason): Boolean = sentence == other.sentence &&
            other.values.all { (value, rank) -> values[value]?.let { it >= rank } == true }

        private fun rankOf(level: String): Int = SourceSensitivity.rank(SensitivityLevel.valueOf(level))
    }

    private fun of(published: DatasetArtifact, today: DatasetArtifact): List<String> {
        val was = published.fields.associateBy { it.name }
        return buildList {
            addAll(unapproved(published, today))
            if (readOf(today) != readOf(published)) add("Its view reads its sources otherwise now.")
            if (today.scope != published.scope) add("Its rows are scoped otherwise now.")
            if (today.accessSources != published.accessSources) {
                add("The access policies that decide its rows are others now.")
            }
            today.fields.filter { it.name in was && loosens(it.sensitivity, was.getValue(it.name).sensitivity) }
                .forEach { add("The field ${it.name} is more protected now.") }
        }
    }

    /** Whether [was] shows more of a value than [now] does. */
    private fun loosens(now: DatasetSensitivity?, was: DatasetSensitivity?): Boolean {
        val rank = SourceSensitivity.rank(now?.level)
        if (now == null || rank == 0) return false
        if (was == null || SourceSensitivity.rank(was.level) < rank) return true
        return was.keepPrefix > now.keepPrefix || was.keepSuffix > now.keepSuffix
    }

    private val LEVELS = SensitivityLevel.entries.joinToString("|")
    private val NAMED = Regex("\\[(.+ \\((?:$LEVELS)\\))]")
    private val VALUE = Regex("(.+?) \\(($LEVELS)\\)(?:, |$)")
}
