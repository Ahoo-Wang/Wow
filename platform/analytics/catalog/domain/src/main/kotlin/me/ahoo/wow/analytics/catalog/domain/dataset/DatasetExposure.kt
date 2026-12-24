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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetField
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.domain.source.SourceSensitivity

/** Whether a published version still protects what it serves as its sources ask today, and still reads what they hold. */
internal object DatasetExposure {
    /**
     * Why serving [published] gives a value or a row that a publication of its definition today, [compiled], would
     * not; empty when it gives none: a definition that does not compile today, an approver a publication takes now and
     * did not then, rows read, scoped or governed otherwise (the view reads another tenant column of its source, or
     * reads it through `FINAL` now), a field less protected than it is now, and a source column of another type
     * ([retyped]). What says nothing of these (a title, a description) is no reason.
     */
    fun of(published: DatasetArtifact, compiled: DatasetCompilation): List<String> = when (compiled) {
        is DatasetCompilation.Invalid -> compiled.problems
        is DatasetCompilation.Compiled -> of(published, compiled.artifact)
    } + retyped(published, compiled)

    /**
     * Why no channel and no application may be pinned to [published] ([of]), and what to do: a rollback publishes its
     * definition as another version, where that compiles. Publishing the working definition changes no earlier version.
     */
    fun unpinnable(published: DatasetArtifact, compiled: DatasetCompilation): List<String> {
        val problems = of(published, compiled)
        return if (problems.isEmpty() || compiled is DatasetCompilation.Invalid) problems else problems + SWITCH_BACK
    }

    /**
     * Whether [published] may no longer be served, for what [compiled] says of its definition today: it protects less
     * or reads a source column of another type ([of]), or the definition does not compile for another reason than what is
     * not there for now, a source gone or under review ([DatasetCompilation.Invalid.absent]), which says nothing of its
     * protection.
     */
    fun exposed(published: DatasetArtifact, compiled: DatasetCompilation): Boolean = when (compiled) {
        is DatasetCompilation.Invalid -> !compiled.absent || retyped(published, compiled).isNotEmpty()
        is DatasetCompilation.Compiled -> of(published, compiled).isNotEmpty()
    }

    /**
     * The source columns [published] reads that have another type now than when it was published, `Nullable` included:
     * ClickHouse casts what a view made for the former type gives, or computes with it, mostly without an error, and
     * which it does is not guessed. All of a version that does not say which types they had. A column that is not there
     * now has no type to compare, and fails the view itself.
     */
    fun retyped(published: DatasetArtifact, compiled: DatasetCompilation): List<String> {
        val read = published.sourceColumns ?: return listOf(UNRECORDED)
        val now = when (compiled) {
            is DatasetCompilation.Invalid -> compiled.sourceColumns
            is DatasetCompilation.Compiled -> compiled.artifact.sourceColumns.orEmpty()
        }.associate { it.name to it.type }
        return read.filter { column -> now[column.name].let { it != null && it != column.type } }.map {
            "The source column ${it.name} was ${it.type} when version ${published.version} was published and is " +
                "${now[it.name]} now."
        }
    }

    /**
     * What [artifact]'s view reads its rows from and scopes them by: its DDL without its name, which holds the version,
     * and without its fields' own lines. A field of one definition reads another way only as its source's type or its
     * protection changes, and the fields' protections are compared as such. The scope's columns are held to what they
     * read, whether one is a field or not and shown by its text or not: both are its protection's.
     */
    private fun readOf(artifact: DatasetArtifact): List<String> {
        val fields = artifact.fields.filter { it.name !in DatasetBinder.SCOPE }.map(::ending)
        val scope = DatasetBinder.SCOPE.map { ending(DatasetField(it)) }
        val lines = artifact.ddl.substringAfter(" AS\n").lines()
        val from = lines.indexOfFirst { it.startsWith("FROM ") }
        return lines.mapIndexedNotNull { index, line ->
            val column = line.removeSuffix(",")
            when {
                index >= from -> line
                fields.any(column::endsWith) -> null
                scope.any(column::endsWith) -> column.replace(SHOWN_BY_TEXT, "$1$2")
                else -> line
            }
        }
    }

    private fun ending(field: DatasetField): String = " AS ${DatasetCompiler.quote(field.name)}"

    private const val SWITCH_BACK = "Switch the dataset back to it (RollbackDataset), and pin the version that gives."

    private val SHOWN_BY_TEXT = Regex("^( *)toString\\((.*)\\)(?= AS `[^`]*`$)")

    /**
     * The reasons [today] takes an approver for that [published] did not ([DatasetReason.covers]): one that names fewer
     * values, or at a lower level, was approved.
     */
    private fun unapproved(published: DatasetArtifact, today: DatasetArtifact): List<String> {
        val approved = published.approvals.map(DatasetReason::of)
        return today.approvals.filterNot { text ->
            val reason = DatasetReason.of(text)
            approved.any { it.covers(reason) }
        }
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
            // A scope's column is a field only while it is protected; any other field published since was not served.
            today.fields.filter { it.name in was || it.name in DatasetBinder.SCOPE }
                .filter { loosens(it.sensitivity, was[it.name]?.sensitivity) }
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
}
