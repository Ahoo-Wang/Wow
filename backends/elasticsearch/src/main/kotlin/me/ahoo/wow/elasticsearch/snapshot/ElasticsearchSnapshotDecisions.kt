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

import co.elastic.clients.elasticsearch._types.query_dsl.Query
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.AGGREGATE_ID
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.CLAIM_EPOCH
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.SCHEMA_FINGERPRINT
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.STALE_VERSION
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.TENANT_ID
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments.VERSION
import me.ahoo.wow.spi.snapshot.PendingSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import tools.jackson.databind.node.ObjectNode

/**
 * Pure write and scan decisions of [ElasticsearchSnapshotStore]: version, state revision, claim epoch, and stale-mark
 * guards for `save` / `saveAll` and `markStale`, plus the `pending` query and hit decoding.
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

    /**
     * What a save of [snapshot] decides over [stored]: the version, state revision, and claim epoch guards,
     * preserving stale marks and signaling [SnapshotSaveOutcome.WrittenPending] or
     * [SnapshotSaveOutcome.RefusedPending] whenever the stored row is left to a rebuild.
     */
    fun saveOver(snapshot: SnapshotRecord, stored: Stored?): Decision<SnapshotSaveOutcome> {
        if (stored == null) {
            return writeWithStale(snapshot, snapshot.version.takeIf { snapshot.incomplete })
        }
        val storedVersion = ElasticsearchSnapshotDocuments.versionOf(stored.source)
        val storedRevision = ElasticsearchSnapshotDocuments.stateRevisionOf(stored.source)
        val storedEpoch = ElasticsearchSnapshotDocuments.claimEpochOf(stored.source)
        val storedStale = ElasticsearchSnapshotDocuments.staleVersionOf(stored.source)
        return when {
            snapshot.version > storedVersion && snapshot.stateRevision >= storedRevision ->
                writeOver(snapshot, storedEpoch, storedStale)

            snapshot.version > storedVersion && snapshot.stateRevision < storedRevision ->
                refusePending(stored, maxOf(storedStale ?: 0, storedVersion, snapshot.version), storedStale)

            storedStale != null || (snapshot.epoch > 0 && storedEpoch < snapshot.epoch) ->
                refusePending(stored, maxOf(storedStale ?: 0, storedVersion, snapshot.version), storedStale)

            else -> Decision.Keep(SnapshotSaveOutcome.Refused)
        }
    }

    private fun writeOver(
        snapshot: SnapshotRecord,
        storedEpoch: Int,
        storedStale: Int?,
    ): Decision<SnapshotSaveOutcome> {
        val stale = if (snapshot.epoch < storedEpoch) {
            maxOf(storedStale ?: 0, snapshot.version)
        } else {
            storedStale?.takeIf { it > snapshot.version } ?: snapshot.version.takeIf { snapshot.incomplete }
        }
        return writeWithStale(snapshot, stale)
    }

    private fun writeWithStale(snapshot: SnapshotRecord, stale: Int?): Decision<SnapshotSaveOutcome> {
        val outcome = if (stale != null) SnapshotSaveOutcome.WrittenPending else SnapshotSaveOutcome.Written
        return Decision.Write(ElasticsearchSnapshotDocuments.document(snapshot, stale), outcome)
    }

    private fun refusePending(stored: Stored, stale: Int, storedStale: Int?): Decision<SnapshotSaveOutcome> =
        if (storedStale != null && storedStale >= stale) {
            Decision.Keep(SnapshotSaveOutcome.RefusedPending)
        } else {
            Decision.Write(stored.source.deepCopy().put(STALE_VERSION, stale), SnapshotSaveOutcome.RefusedPending)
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
}
