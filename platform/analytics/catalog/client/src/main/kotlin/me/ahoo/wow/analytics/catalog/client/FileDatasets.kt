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

package me.ahoo.wow.analytics.catalog.client

import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets

/**
 * The datasets the files declare, kept: one the catalog's replaced comes back when the catalog's leaves (#9805). Of a
 * name both declare, the [precedence] says which is served.
 */
internal class FileDatasets(declared: Collection<QueryDataset>, private val precedence: DatasetPrecedence) {
    constructor(datasets: QueryDatasets, precedence: DatasetPrecedence) : this(
        datasets.all.map { datasets.declaredOf(it.name) ?: it },
        precedence,
    )

    private val byName: Map<DatasetName, QueryDataset> =
        declared.associate { it.name to it.withStorage(it.storage.deepCopy()) }
    private val skipped = HashSet<DatasetName>()

    /** What the files declare under [name], or null. */
    operator fun get(name: DatasetName): QueryDataset? = byName[name]

    /** Whether the catalog's publication of [name] is skipped, the file's dataset served (`file-first`). */
    fun skips(name: DatasetName): Boolean = precedence == DatasetPrecedence.FILE_FIRST && name in byName

    /** Why the catalog's publication of [name] is refused, the file's dataset served (`reject-conflict`), or null. */
    fun conflict(name: DatasetName): String? {
        if (precedence != DatasetPrecedence.REJECT_CONFLICT || name !in byName) return null
        return "Dataset [$name] is declared both in dataset files and in the analytics catalog " +
            "(wow.query.dataset.precedence=reject-conflict)."
    }

    /** Takes the catalog's publication of [name] for skipped; whether it was not already, to be said once it stands. */
    fun skip(name: DatasetName): Boolean = skipped.add(name)

    /** No publication of [name] stands to be skipped: the next one is said again. */
    fun unskip(name: DatasetName) {
        skipped.remove(name)
    }

    /** No publication but those of [names] stands to be skipped. */
    fun retainSkipped(names: Set<DatasetName>) {
        skipped.retainAll(names)
    }
}
