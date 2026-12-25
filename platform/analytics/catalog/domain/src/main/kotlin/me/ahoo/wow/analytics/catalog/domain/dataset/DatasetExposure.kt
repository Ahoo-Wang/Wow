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
import me.ahoo.wow.api.query.annotation.SensitivityLevel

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
        is DatasetCompilation.Invalid ->
            compiled.problems + if (compiled.absent) of(published, compiled.protection) else emptyList()
        is DatasetCompilation.Compiled -> of(
            published = published,
            today = DatasetProtection.of(compiled.artifact),
            viewChanged = readOf(compiled.artifact) != readOf(published),
        )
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
     * protection while every other bound source is still compared ([DatasetCompilation.Invalid.protection]).
     */
    fun exposed(published: DatasetArtifact, compiled: DatasetCompilation): Boolean = when (compiled) {
        is DatasetCompilation.Invalid ->
            !compiled.absent ||
                of(published, compiled.protection).isNotEmpty() ||
                retyped(published, compiled).isNotEmpty()
        is DatasetCompilation.Compiled -> of(published, compiled).isNotEmpty()
    }

    /**
     * The source columns and typed JSON sub-paths [published] reads that have another type now than when it was
     * published, `Nullable` included (and bidirectionally when a previously text-read JSON path becomes typed or
     * reverts to `String`): ClickHouse casts what a view made for the former type gives, or computes with it, mostly
     * without an error, and which it does is not guessed. All of a version that does not say which types they had. A
     * physical column that is not there now has no type to compare, and fails the view itself.
     */
    fun retyped(published: DatasetArtifact, compiled: DatasetCompilation): List<String> {
        val read = published.sourceColumns ?: return listOf(UNRECORDED)
        val nowList = when (compiled) {
            is DatasetCompilation.Invalid -> compiled.sourceColumns
            is DatasetCompilation.Compiled -> compiled.artifact.sourceColumns.orEmpty()
        }
        val typedNow = when (compiled) {
            is DatasetCompilation.Invalid -> compiled.typedReads
            is DatasetCompilation.Compiled -> compiled.artifact.sourceColumns.orEmpty()
        }
        val readMap = read.associate { it.name to it.type }
        val nowMap = nowList.associate { it.name to it.type }
        val problems = LinkedHashSet<String>()
        read.forEach { column ->
            val current = matchType(nowMap, column.name)
            when {
                current != null && current != column.type ->
                    problems += retypedMessage(column.name, column.type, current, published.version)
                current == null && compiled is DatasetCompilation.Compiled &&
                    jsonParentOf(column.name, nowMap.keys) != null ->
                    problems += retypedMessage(column.name, column.type, DatasetPathTypes.CH_STRING, published.version)
            }
        }
        collectNewlyTyped(published.version, readMap, typedNow, problems)
        return problems.toList()
    }

    private fun collectNewlyTyped(
        version: Int,
        readMap: Map<String, String>,
        typedNow: List<me.ahoo.wow.analytics.catalog.api.source.SourceColumn>,
        problems: MutableSet<String>,
    ) {
        typedNow.forEach { column ->
            if (jsonParentOf(column.name, readMap.keys) != null && matchType(readMap, column.name) == null) {
                problems += retypedMessage(column.name, DatasetPathTypes.CH_STRING, column.type, version)
            }
        }
    }

    private fun retypedMessage(name: String, was: String, now: String, version: Int): String =
        "The source column $name was $was when version $version was published and is $now now."

    /** Matches exact `<source>/<path>` first, falling back to the most specific `{key}` wildcard on the same source. */
    private fun matchType(columns: Map<String, String>, name: String): String? {
        columns[name]?.let { return it }
        val slash = name.indexOf('/')
        if (slash < 0) return null
        val sourcePrefix = name.substring(0, slash + 1)
        val segments = name.substring(slash + 1).split('.')
        if (segments.size < 2) return null
        return columns.entries
            .filter { (key, _) ->
                if (!key.startsWith(sourcePrefix) || "{key}" !in key) return@filter false
                val pattern = key.substring(slash + 1).split('.')
                pattern.size == segments.size && pattern.indices.all { i -> pattern[i] == "{key}" || pattern[i] == segments[i] }
            }
            .minByOrNull { (key, _) -> key.substring(slash + 1).split('.').count { it == "{key}" } }
            ?.value
    }

    /**
     * Returns `<source>/<column>` if [name] is a JSON sub-path whose parent physical column is in [presentKeys],
     * distinguishing JSON sub-paths from physical `Nested` columns whose names contain dots.
     */
    private fun jsonParentOf(name: String, presentKeys: Set<String>): String? {
        val slash = name.indexOf('/')
        if (slash < 0) return null
        val dot = name.indexOf('.', slash + 1)
        if (dot < 0) return null
        val parent = name.substring(0, dot)
        return parent.takeIf { it in presentKeys }
    }

    /**
     * What [artifact]'s view reads its rows from and scopes them by: its DDL without its name, which holds the version,
     * and without its fields' own lines. A field's extraction changes when its source column type or `path_types`
     * entry changes (tracked in [retyped]) or its protection changes (compared on [DatasetArtifact.fields]). The
     * scope's columns are held to what they read, whether one is a field or not and shown by its text or not: both are
     * its protection's.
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

    private fun scopeReadsOf(artifact: DatasetArtifact): List<String> {
        val scope = DatasetBinder.SCOPE.map { ending(DatasetField(it)) }
        val lines = artifact.ddl.substringAfter(" AS\n").lines()
        val from = lines.indexOfFirst { it.startsWith("FROM ") }
        if (from < 0) return emptyList()
        return lines.take(from).mapNotNull { line ->
            val column = line.trim().removeSuffix(",")
            column.takeIf { scope.any(it::endsWith) }?.replace(SHOWN_BY_TEXT, "$1$2")
        }
    }

    private fun fromSectionOf(artifact: DatasetArtifact): String =
        artifact.ddl.substringAfter("\nFROM ", "")
            .substringBefore("\nWHERE ")
            .substringBefore("\nSETTINGS ")

    private fun ending(field: DatasetField): String = " AS ${DatasetCompiler.quote(field.name)}"

    private const val SWITCH_BACK = "Switch the dataset back to it (RollbackDataset), and pin the version that gives."

    private val SHOWN_BY_TEXT = Regex("^( *)toString\\((.*)\\)(?= AS `[^`]*`$)")

    /**
     * The reasons [today] takes an approver for that [published] did not ([DatasetReason.covers]): one that names fewer
     * values, or at a lower level, was approved.
     */
    private fun unapproved(published: DatasetArtifact, today: List<String>): List<String> {
        val approved = published.approvals.map(DatasetReason::of)
        return today.filterNot { text ->
            val reason = DatasetReason.of(text)
            approved.any { it.covers(reason) }
        }
    }

    private fun of(
        published: DatasetArtifact,
        today: DatasetProtection,
        viewChanged: Boolean = false,
    ): List<String> {
        val was = published.fields.associateBy { it.name }
        val bound = today.bound
        val publishedAccess = if (bound == null) {
            published.accessSources
        } else {
            published.accessSources.filter { it.alias in bound }
        }
        val readsDiffer = viewChanged || (
            bound != null && (
                (today.scope != null && today.scopeReads != scopeReadsOf(published)) ||
                    today.reads.any { it !in fromSectionOf(published) }
                )
            )
        return buildList {
            addAll(unapproved(published, today.approvals))
            if (readsDiffer) add("Its view reads its sources otherwise now.")
            if (today.scope != null && today.scope != published.scope) add("Its rows are scoped otherwise now.")
            if (today.accessSources != publishedAccess) {
                add("The access policies that decide its rows are others now.")
            }
            // A scope's column is a field only while it is protected; any other field published since was not served.
            today.sensitivities
                .filter { (name, _) -> name in was || name in DatasetBinder.SCOPE }
                .filter { (name, sensitivity) -> loosens(sensitivity, was[name]?.sensitivity) }
                .forEach { (name, _) -> add("The field $name is more protected now.") }
        }
    }

    /** Whether [was] shows more of a value than [now] does. */
    private fun loosens(now: DatasetSensitivity?, was: DatasetSensitivity?): Boolean {
        if (now?.level == null) return false
        if (was == null || SensitivityLevel.compare(was.level, now.level) < 0) return true
        return was.keepPrefix > now.keepPrefix || was.keepSuffix > now.keepSuffix
    }
}
