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
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.domain.source.SourceSensitivity

/**
 * Whether a published version still protects what it serves, and still gives its numbers and times, as its sources are
 * today. `reads` is the columns that the version's own text gives over the tables as they are now, as the warehouse
 * plans it ([DatasetWarehouse.describe]); null when it refuses to, as it then does every query of the view.
 */
internal object DatasetExposure {
    /**
     * Why serving [published] gives a value or a row that a publication of its definition today, [compiled], would
     * not; empty when it gives none: a definition that does not compile today, an approver a publication takes now and
     * did not then, rows read, scoped or governed otherwise (the view reads another tenant column of its source, or
     * reads it through `FINAL` now), a field less protected than it is now, and a number or a time it gives otherwise
     * than its sources hold it ([misread]). What says nothing of these (a title, a description) is no reason.
     */
    fun of(published: DatasetArtifact, compiled: DatasetCompilation, reads: List<SourceColumn>?): List<String> =
        when (compiled) {
            is DatasetCompilation.Invalid -> compiled.problems
            is DatasetCompilation.Compiled -> of(published, compiled.artifact)
        } + misread(published, compiled, reads)

    /**
     * Whether [published] may no longer be served, for what [compiled] says of its definition today: it protects less
     * or misreads a number ([of]), or the definition does not compile for another reason than what is not there for
     * now, a source gone or under review ([DatasetCompilation.Invalid.absent]), which says nothing of its protection.
     */
    fun exposed(published: DatasetArtifact, compiled: DatasetCompilation, reads: List<SourceColumn>?): Boolean =
        when (compiled) {
            is DatasetCompilation.Invalid -> !compiled.absent || misread(published, compiled, reads).isNotEmpty()
            is DatasetCompilation.Compiled -> of(published, compiled, reads).isNotEmpty()
        }

    /**
     * Whether [compiled] is what [published] is, but for its version: the same text, whose view gives the numbers its
     * sources hold, so that publishing it would change nothing.
     */
    fun same(published: DatasetArtifact, compiled: DatasetCompilation.Compiled, reads: List<SourceColumn>?): Boolean {
        val next = compiled.artifact
        return reads != null && misread(published, compiled, reads).isEmpty() && published == next.copy(
            version = published.version,
            view = published.view,
            ddl = next.ddl.replace(next.view, published.view),
            columns = published.columns,
        )
    }

    /**
     * The numbers and times the view of [published] gives otherwise than its sources hold them, without an error, as a
     * table has other types now than when the view was made. ClickHouse casts a column of another type than the view's
     * to that: 2.75 to the 2 of an `Int64`, 0.1 of a `Decimal(76, 38)` to 0.09999999999999999, 2^63 of an `Int256` to
     * -2^63. And two decimals of more than 38 digits that the view computes with pass their bits, 10.5 * 2 as -2.16,
     * which the type of a comparison or a filter does not show: there today's text reads their doubles, and the view's
     * does not.
     */
    private fun misread(
        published: DatasetArtifact,
        compiled: DatasetCompilation,
        reads: List<SourceColumn>?,
    ): List<String> {
        val today = when (compiled) {
            is DatasetCompilation.Compiled -> compiled.artifact
            is DatasetCompilation.Invalid -> compiled.unreviewed
        }
        if (reads == null) return emptyList()
        val given = published.columns.associate { it.name to it.type }
        val cast = reads.filter { column -> given[column.name]?.let { exact(it) != exact(column.type) } == true }
        val computed = today?.let { DatasetCompilerSql.doublesOf(it.ddl) - DatasetCompilerSql.doublesOf(published.ddl) }
        return cast.map { "The field ${it.name} is ${it.type} now, and the view gives it as ${given[it.name]}." } +
            computed.orEmpty().map {
                "It computes with ${DatasetCompilerSql.withoutDoubles(it)}, a decimal of more than 38 digits now."
            }
    }

    /** The types of the numbers and times in [type], whatever may be null or holds them: an array, a tuple. */
    private fun exact(type: String): List<String> = EXACT.findAll(type).map { it.value }.toList()

    private val EXACT = Regex("U?Int\\d+|Float\\d+|Decimal\\([^)]*\\)|(?:Date|Time)+(?:32|64\\(\\d)?")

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
