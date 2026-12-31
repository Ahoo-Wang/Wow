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

package me.ahoo.wow.elasticsearch.snapshot

import co.elastic.clients.elasticsearch._types.mapping.TypeMapping
import java.io.StringReader

/**
 * The definition of an aggregate type's snapshot index, format [FORMAT].
 *
 * - The system fields are mapped explicitly: the ids, tenant, owner and space as `keyword`, the version and the state
 *   revision as `integer`, the event times as `long`, the operators as objects of `keyword` and `boolean`.
 * - The access attributes are dynamic objects: each attribute's strings a `keyword` (none dropped as over-long, so an
 *   attribute's presence is exact), its integers a `long`, its booleans a `boolean`. The query side maps the declared
 *   attributes so up front, those no document holds a value of yet among them
 *   ([me.ahoo.wow.elasticsearch.query.ElasticsearchPayload.Access]).
 * - The schedules are a `nested` array of `{key, rule}`, mapped here once and never dynamically: they take the same 9
 *   fields of the index whatever keys an aggregate schedules under, and any key is queryable from the first start.
 *   Elasticsearch keeps each schedule as a hidden document of its snapshot, so a snapshot holds at most
 *   `index.mapping.nested_objects.limit` (10,000 by default) of them, counted with its state's `nested` objects.
 * - The state is **not** mapped dynamically (`dynamic: false`): a state field is indexed only once the index maps it,
 *   and the query side maps the fields of the aggregate's state schema (`ElasticsearchStateMappings`). An unmapped
 *   field (an array mixing numbers and objects, say) is kept in `_source` without failing the save, and a scalar of
 *   another type than its mapped field's is kept unindexed (`index.mapping.ignore_malformed`); Elasticsearch still
 *   refuses an object where a mapped field holds a value (or the reverse) or more than
 *   `index.mapping.nested_objects.limit` (10,000 by default) objects in a `nested` field.
 * - The append of the last stream and the schema fingerprint are kept, not indexed: no query reads them.
 */
internal object ElasticsearchSnapshotIndex {
    /**
     * The properties added within [FORMAT] after 10.0, each with its mapping: an index an earlier version created lacks
     * them, and the store adds them as its DDL mode says ([me.ahoo.wow.elasticsearch.ElasticsearchIndices]). 10.0 adds
     * none: every property it maps is in [MAPPINGS].
     */
    val ADDED: Map<String, String> = emptyMap()

    /** [MAPPINGS] as the client's mapping. */
    fun typeMapping(): TypeMapping = TypeMapping.of { it.withJson(StringReader(MAPPINGS)) }

    /** The kind and the version of this layout, recorded in the mapping's `_meta`. */
    const val KIND = "snapshot"
    const val FORMAT = 1

    /** The longest keyword Elasticsearch indexes: Lucene's 32766-byte term limit at four UTF-8 bytes a character. */
    const val KEYWORD_LIMIT = 8191

    /** The dynamic templates of the index. */
    private const val DYNAMIC_TEMPLATES = """
        [
          { "access_strings": { "path_match": "access.*", "match_mapping_type": "string", "mapping": { "type": "keyword" } } }
        ]
    """

    /** The mappings of the index (without its settings): what a missing index's queries are admitted against. */
    val MAPPINGS: String = """
          {
            "_meta": { "wow_index": "$KIND", "wow_format": $FORMAT },
            "dynamic": false,
            "date_detection": false,
            "numeric_detection": false,
            "dynamic_templates": $DYNAMIC_TEMPLATES,
            "properties": {
              "tenant_id": { "type": "keyword" },
              "aggregate_id": { "type": "keyword" },
              "version": { "type": "integer" },
              "owner_id": { "type": "keyword" },
              "space_id": { "type": "keyword" },
              "deleted": { "type": "boolean" },
              "access": { "type": "object", "dynamic": true },
              "access_present": { "type": "object", "dynamic": true },
              "access_null": { "type": "keyword" },
              "first_event_time": { "type": "long" },
              "last_event_time": { "type": "long" },
              "operator": {
                "properties": {
                  "id": { "type": "keyword" },
                  "tenant_id": { "type": "keyword" },
                  "acted_elsewhere": { "type": "boolean" }
                }
              },
              "first_operator": {
                "properties": {
                  "id": { "type": "keyword" },
                  "tenant_id": { "type": "keyword" },
                  "acted_elsewhere": { "type": "boolean" }
                }
              },
              "schedules": {
                "type": "nested",
                "dynamic": false,
                "properties": {
                  "key": { "type": "keyword", "ignore_above": $KEYWORD_LIMIT },
                  "rule": {
                    "properties": {
                      "type": { "type": "keyword" },
                      "epochMillis": { "type": "long" },
                      "millis": { "type": "long" },
                      "expression": { "type": "keyword", "ignore_above": $KEYWORD_LIMIT },
                      "timeZone": { "type": "keyword" },
                      "misfire": { "type": "keyword" }
                    }
                  }
                }
              },
              "state": { "type": "object", "dynamic": false },
              "append_id": { "type": "keyword", "index": false, "doc_values": false },
              "schema_fingerprint": { "type": "keyword", "index": false, "doc_values": false },
              "state_revision": { "type": "integer" },
              "claim_epoch": { "type": "integer" },
              "stale_version": { "type": "integer" }
            }
          }
    """.trimIndent()

    val DEFINITION: String = """
        {
          "settings": {
            "index.mapping.ignore_malformed": true
          },
          "mappings": $MAPPINGS
        }
    """.trimIndent()
}
