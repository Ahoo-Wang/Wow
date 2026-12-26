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

package me.ahoo.wow.elasticsearch.query

import co.elastic.clients.elasticsearch._types.query_dsl.Query
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.bool
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.nested
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.term
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments

/**
 * The bound paths of a snapshot's schedules, `schedules.<key>` and `schedules.<key>.<part>`, as the index stores them: a
 * `nested` array whose entries hold the key in `schedules.key` and the rule's parts in `schedules.rule.<part>`. No field
 * of the index is named by a key, so a path is compiled to the part's field in the entry of its key.
 *
 * Only a snapshot has such paths: a payload's own `schedules` lies under `state`, an event's under `events`.
 */
internal object ElasticsearchSchedulePaths {
    /** The nested array, and the path of a snapshot's schedules as a whole. */
    const val SCHEDULES = ElasticsearchSnapshotDocuments.SCHEDULES

    private const val KEY = "$SCHEDULES.${ElasticsearchSnapshotDocuments.SCHEDULE_KEY}"
    private const val RULE = "$SCHEDULES.${ElasticsearchSnapshotDocuments.SCHEDULE_RULE}"

    /** The field that stores [part] of each entry's rule. */
    fun rulePath(part: String): String = "$RULE.$part"

    /**
     * The schedule [path] names, or null for a path of anything else, the schedules as a whole among them. A key is one
     * segment: no `QueryField` holds a dot within a segment, so a schedule whose key has one is stored and read back but
     * named by no query, on any store.
     */
    fun of(path: String): ElasticsearchSchedulePath? {
        if (!path.startsWith("$SCHEDULES.")) return null
        val named = path.removePrefix("$SCHEDULES.")
        return ElasticsearchSchedulePath(
            key = named.substringBefore('.'),
            part = named.substringAfter('.', missingDelimiterValue = "").ifEmpty { null },
        )
    }

    /** The entry of [key], inside the nested array. */
    fun entry(key: String): Query = term { it.field(KEY).value(key) }

    /**
     * [predicate] of the field that stores [path]. Where it is a schedule's, the records whose entry of that key matches
     * it, or that hold such an entry when the path names no part. Each call is a `nested` query of its own: two
     * conditions within one would ask for one entry that meets both, which no entry of two keys does. A negation is
     * so written outside, so that a record without the key matches it, as on every store.
     */
    fun query(path: String, predicate: (field: String) -> Query): Query {
        val schedule = of(path) ?: return predicate(path)
        val entry = entry(schedule.key)
        val matched = if (schedule.part == null) {
            entry
        } else {
            bool { it.filter(listOf(entry, predicate(rulePath(schedule.part)))) }
        }
        return nested { it.path(SCHEDULES).query(matched) }
    }
}

/** The schedule under [key], or [part] of its rule. */
internal data class ElasticsearchSchedulePath(val key: String, val part: String?)
