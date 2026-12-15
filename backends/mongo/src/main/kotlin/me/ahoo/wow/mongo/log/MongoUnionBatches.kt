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

package me.ahoo.wow.mongo.log

import com.mongodb.client.AggregateIterable
import com.mongodb.client.ClientSession
import com.mongodb.client.model.Aggregates
import org.bson.Document
import org.bson.conversions.Bson

/**
 * Splits [known] into non-empty chunks of at most [maxUnions] collections, or a single empty chunk when [known] is
 * empty so the caller still runs its counter/registry batch once (#8872).
 */
internal fun collectionBatches(
    known: List<AggregateCollection>,
    maxUnions: Int,
): List<List<AggregateCollection>> = known.chunked(maxUnions).ifEmpty { listOf(emptyList()) }

/**
 * Runs one `$unionWith` aggregation over a non-empty [batch] of aggregate collections starting from
 * `batch.first().committed`, keeping the total stage count strictly bounded by [batch]'s size (#8872).
 */
internal fun aggregateCollectionBatch(
    batch: List<AggregateCollection>,
    baseIndex: Int,
    session: ClientSession? = null,
    branchStages: (globalIndex: Int, collection: AggregateCollection) -> List<Bson>,
): AggregateIterable<Document> {
    val first = batch.first()
    val pipeline = branchStages(baseIndex, first) + batch.drop(1).mapIndexed { offset, collection ->
        Aggregates.unionWith(collection.name, branchStages(baseIndex + 1 + offset, collection))
    }
    return if (session != null) first.committed.aggregate(session, pipeline) else first.committed.aggregate(pipeline)
}
