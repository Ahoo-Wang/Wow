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

    /** What [artifact]'s view reads: its DDL without its name, which holds the version. */
    private fun readOf(artifact: DatasetArtifact): String = artifact.ddl.substringAfter(" AS\n")

    private fun of(published: DatasetArtifact, today: DatasetArtifact): List<String> {
        val was = published.fields.associateBy { it.name }
        return buildList {
            addAll(today.approvals - published.approvals.toSet())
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
}
