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

package me.ahoo.wow.elasticsearch.events

import co.elastic.clients.elasticsearch._types.mapping.TypeMapping
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import java.io.StringReader

/**
 * The definition of an aggregate type's events index, format [FORMAT]: one document per event
 * stream, the commit of one command at one version, written by the event search Sink ([ElasticsearchEventSink]).
 *
 * - The stream's system fields are mapped explicitly under their stored `snake_case` names: the ids, tenant, command
 *   type, owner and space as `keyword`, the version as `integer`, the commit time as `long`, the operator as an object
 *   of `keyword` and `boolean`.
 * - `access`, the aggregate's access attributes, is a dynamic object: each attribute's strings a `keyword`, none
 *   dropped as over-long (no `ignore_above`), so an attribute's presence is exact, its integers a `long`, its booleans
 *   a `boolean`. Elasticsearch indexes nothing for an empty object or a null value, so [ACCESS_VERSION], an `integer`
 *   the Sink writes on every stream with attributes (the version they are of), tells a stamped stream from one that is
 *   not: the `events` model's presence of `access` reads it. The query side maps the declared attributes and the
 *   built-in owner and space so up front, those no stream holds a value of yet among them
 *   ([me.ahoo.wow.elasticsearch.query.ElasticsearchPayload.Access]).
 * - `events` is `nested`, each event `{name: keyword, revision: integer, body}`, so a predicate matches one event and
 *   an aggregation expands them (`expand("events")`).
 * - The bodies are **not** mapped dynamically (`dynamic: false`): a body field is indexed only once the index maps it,
 *   and the query side maps the fields of the events' schemas (`ElasticsearchPayloadMappings`), as a snapshot index's
 *   state. An unmapped body field is kept in `_source` without failing the write, and a scalar of another type than
 *   its mapped field's is kept unindexed (`index.mapping.ignore_malformed`); Elasticsearch still refuses an object
 *   where a mapped field holds a value (or the reverse) or more than `index.mapping.nested_objects.limit` (10,000 by
 *   default) objects in `events` or another `nested` field. So a commit whose field became an object in a later
 *   revision of its event parks its aggregate in the sink, until a new generation of the sink fills a new index.
 */
internal object ElasticsearchEventIndex {
    /** [MAPPINGS] as the client's mapping. */
    fun typeMapping(): TypeMapping = TypeMapping.of { it.withJson(StringReader(MAPPINGS)) }

    /** The kind and the version of this layout, recorded in the mapping's `_meta`. */
    const val KIND = "events"
    const val FORMAT = 1

    /**
     * The properties added within [FORMAT] after 10.0, each with its mapping: an index an earlier version created lacks
     * them, and the store adds them as its DDL mode says ([me.ahoo.wow.elasticsearch.ElasticsearchIndices]). 10.0 adds
     * none: every property it maps is in [MAPPINGS].
     */
    val ADDED: Map<String, String> = emptyMap()

    /** The version of the stream whose access attributes a stream document holds; see the class. */
    const val ACCESS_VERSION = "access_version"

    /** The claim epoch of the access attributes a stream document holds (0 when unclaimed). */
    const val ACCESS_AS_OF_EPOCH = "access_as_of_epoch"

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
              "aggregate_id": { "type": "keyword" },
              "tenant_id": { "type": "keyword" },
              "version": { "type": "integer" },
              "commit_time": { "type": "long" },
              "command_id": { "type": "keyword" },
              "request_id": { "type": "keyword" },
              "command_type": { "type": "keyword", "ignore_above": ${ElasticsearchSnapshotIndex.KEYWORD_LIMIT} },
              "owner_id": { "type": "keyword" },
              "space_id": { "type": "keyword" },
              "operator": {
                "properties": {
                  "id": { "type": "keyword" },
                  "tenant_id": { "type": "keyword" },
                  "acted_elsewhere": { "type": "boolean" }
                }
              },
              "access": { "type": "object", "dynamic": true },
              "access_present": { "type": "object", "dynamic": true },
              "access_null": { "type": "keyword" },
              "$ACCESS_VERSION": { "type": "integer" },
              "$ACCESS_AS_OF_EPOCH": { "type": "integer" },
              "events": {
                "type": "nested",
                "properties": {
                  "name": { "type": "keyword", "ignore_above": ${ElasticsearchSnapshotIndex.KEYWORD_LIMIT} },
                  "revision": { "type": "integer" },
                  "body": { "type": "object", "dynamic": false }
                }
              }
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
