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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets

/**
 * The datasets the files declare, kept: one the catalog's replaced comes back when the catalog's leaves (#9805). Of a
 * name both declare, the [precedence] says which is served.
 */
internal class FileDatasets(declared: Collection<QueryDataset>, private val precedence: DatasetPrecedence) {
    private val byName: Map<DatasetName, QueryDataset> = declared.associateBy { it.name }
    private val skipped = HashSet<DatasetName>()

    /** Serves under [name] in [datasets] what the files declare, which may be nothing; whether what is served changed. */
    fun restore(name: DatasetName, datasets: QueryDatasets): Boolean {
        val file = byName[name] ?: return datasets.remove(name)
        datasets.put(file)
        return true
    }

    /** Whether the catalog's publication of [name] is skipped, the file's dataset served (`file-first`). */
    fun skips(name: DatasetName): Boolean = precedence == DatasetPrecedence.FILE_FIRST && name in byName

    /** Why the catalog's publication of [name] is refused, the file's dataset served (`reject-conflict`), or null. */
    fun conflict(name: DatasetName): String? {
        if (precedence != DatasetPrecedence.REJECT_CONFLICT || name !in byName) return null
        return "Dataset [$name] is declared both in dataset files and in the analytics catalog " +
            "(wow.query.dataset.precedence=reject-conflict)."
    }

    /** Says that the catalog's publication of [name] is skipped: once while it stands, not at every poll. */
    fun saySkipped(name: DatasetName) {
        if (skipped.add(name)) {
            logger.warn {
                "Dataset [$name] is declared in dataset files (precedence=file-first); skipping catalog publication."
            }
        }
    }

    private companion object {
        private val logger = KotlinLogging.logger {}
    }
}
