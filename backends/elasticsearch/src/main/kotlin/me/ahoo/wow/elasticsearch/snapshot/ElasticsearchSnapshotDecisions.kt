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

import co.elastic.clients.elasticsearch._types.Script
import co.elastic.clients.elasticsearch._types.ScriptLanguage
import co.elastic.clients.elasticsearch._types.mapping.RuntimeField
import co.elastic.clients.elasticsearch._types.mapping.RuntimeFieldType
import co.elastic.clients.elasticsearch._types.query_dsl.Query
import co.elastic.clients.elasticsearch.core.SearchRequest
import co.elastic.clients.json.JsonData
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.AGGREGATE_ID
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.CLAIM_EPOCH
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.SCHEMA_FINGERPRINT
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.STALE_VERSION
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.STATE_REVISION
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.TENANT_ID
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.VERSION
import me.ahoo.wow.spi.snapshot.PendingSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveDecision
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.StoredHead
import tools.jackson.databind.node.ObjectNode

/**
 * Pure write and scan decisions of [ElasticsearchSnapshotStore]: delegates save precedence to [SnapshotSaveDecision],
 * plus `markStale`, the `pending` query, and hit decoding.
 */
internal object ElasticsearchSnapshotDecisions {
    /** The document fields `pending` reads to construct each [PendingSnapshot] and its [me.ahoo.wow.spi.snapshot.SnapshotTag]. */
    val PENDING_FIELDS: List<String> = listOf(
        TENANT_ID,
        AGGREGATE_ID,
        VERSION,
        CLAIM_EPOCH,
        SCHEMA_FINGERPRINT,
        STALE_VERSION,
    )

    /** The document fields `save` and `saveAll` read first to decide writes without transferring full `_source`. */
    val SAVE_HEAD_FIELDS: List<String> = listOf(
        AGGREGATE_ID,
        VERSION,
        STATE_REVISION,
        CLAIM_EPOCH,
        STALE_VERSION,
    )

    /** Decides what [snapshot] should do over [stored]'s head metadata alone (without requiring full `_source`). */
    fun saveDecisionOf(snapshot: SnapshotRecord, stored: Stored?): SnapshotSaveDecision {
        val head = stored?.source?.let { source ->
            StoredHead(
                version = ElasticsearchSnapshotDocuments.versionOf(source),
                stateRevision = ElasticsearchSnapshotDocuments.stateRevisionOf(source),
                epoch = ElasticsearchSnapshotDocuments.claimEpochOf(source),
                staleVersion = ElasticsearchSnapshotDocuments.staleVersionOf(source),
            )
        }
        return SnapshotSaveDecision.decide(head, snapshot)
    }

    /**
     * What a save of [snapshot] decides over [stored] (full `_source`), delegating to [saveDecisionOf].
     */
    fun saveOver(snapshot: SnapshotRecord, stored: Stored?): Decision<SnapshotSaveOutcome> =
        when (val decision = saveDecisionOf(snapshot, stored)) {
            is SnapshotSaveDecision.Write -> Decision.Write(
                ElasticsearchSnapshotDocuments.document(snapshot, decision.staleVersion),
                decision.outcome,
            )

            is SnapshotSaveDecision.MarkStale -> Decision.Write(
                checkNotNull(stored).source.deepCopy().put(STALE_VERSION, decision.staleVersion),
                decision.outcome,
            )

            is SnapshotSaveDecision.Keep -> Decision.Keep(decision.outcome)
        }

    /** Marks [stored] stale at `max(stored.staleVersion, stored.version)`, or keeps absent. */
    fun markStaleOver(stored: Stored?): Decision<Boolean> {
        if (stored == null) {
            return Decision.Keep(false)
        }
        val version = ElasticsearchSnapshotDocuments.versionOf(stored.source)
        val stale = maxOf(ElasticsearchSnapshotDocuments.staleVersionOf(stored.source) ?: 0, version)
        return Decision.Write(stored.source.deepCopy().put(STALE_VERSION, stale), true)
    }

    /** The snapshots a rebuild at claim [epoch] has to rewrite: of another claim epoch, or marked stale. */
    fun pendingAt(epoch: Int): Query = Query.of { query ->
        query.bool { bool ->
            bool.should(
                Query.of { other ->
                    other.bool {
                        it.mustNot(
                            Query.of { term -> term.term { it.field(CLAIM_EPOCH).value(epoch.toLong()) } },
                        )
                    }
                },
                Query.of { stale -> stale.exists { it.field(STALE_VERSION) } },
            ).minimumShouldMatch("1")
        }
    }

    /** Decodes one [PendingSnapshot] from a `pending` search hit's [source]. */
    fun pendingOf(type: AggregateType, source: ObjectNode): PendingSnapshot = PendingSnapshot(
        ref = type.ref(
            source.path(TENANT_ID).stringValue(),
            source.path(AGGREGATE_ID).stringValue(),
        ),
        tag = ElasticsearchSnapshotDocuments.tagOf(source),
    )

    private const val OUTDATED_RUNTIME_FIELD = "wow_outdated_shape"

    private const val OUTDATED_SCRIPT = """
        def fp = params._source.schema_fingerprint;
        if (fp == null) { emit(true); return; }
        String s = fp.toString();
        int cut = s.indexOf(params.without);
        String base = cut >= 0 ? s.substring(0, cut) : s;
        emit(!params.fingerprint.equals(base));
    """

    /**
     * Ephemeral runtime-field search asking [index] for one snapshot whose `schema_fingerprint` (stripped of
     * [SnapshotRecord.WITHOUT]) differs from [fingerprint], bounded server-side by [timeoutMillis] and without
     * touching index mappings (#10343).
     */
    fun outdatedSearch(index: String, fingerprint: String, timeoutMillis: Long): SearchRequest =
        SearchRequest.of { search ->
            search.index(index)
                .size(1)
                .timeout("${timeoutMillis}ms")
                .allowPartialSearchResults(false)
                .trackTotalHits { it.enabled(false) }
                .source { it.fetch(false) }
                .runtimeMappings(
                    OUTDATED_RUNTIME_FIELD,
                    RuntimeField.of { field ->
                        field.type(RuntimeFieldType.Boolean)
                            .script(
                                Script.of { script ->
                                    script.lang(ScriptLanguage.Painless)
                                        .source { it.scriptString(OUTDATED_SCRIPT) }
                                        .params(
                                            mapOf(
                                                "fingerprint" to JsonData.of(fingerprint),
                                                "without" to JsonData.of(SnapshotRecord.WITHOUT),
                                            ),
                                        )
                                },
                            )
                    },
                )
                .query { q -> q.term { t -> t.field(OUTDATED_RUNTIME_FIELD).value(true) } }
        }
}
