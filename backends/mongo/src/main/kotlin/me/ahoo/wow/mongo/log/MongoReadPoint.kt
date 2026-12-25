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

import com.mongodb.ClientSessionOptions
import com.mongodb.client.ClientSession
import com.mongodb.client.MongoClient
import org.bson.BsonDocument
import org.bson.BsonTimestamp
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Immutable causal read point captured from a linearizable claim read ([MongoEventLog.afterClaim]) and carried in the
 * coroutine context across suspensions. Each read inside [readingAfter] opens a short-lived causally consistent session
 * advanced to [clusterTime] and [operationTime], avoiding any shared mutable [ClientSession] across threads.
 */
internal class MongoReadPoint(
    val client: MongoClient,
    clusterTime: BsonDocument?,
    val operationTime: BsonTimestamp?,
) : AbstractCoroutineContextElement(MongoReadPoint) {
    val clusterTime: BsonDocument? = clusterTime?.clone()

    companion object Key : CoroutineContext.Key<MongoReadPoint> {
        val CAUSAL_SESSION: ClientSessionOptions = ClientSessionOptions.builder().causallyConsistent(true).build()
    }
}

/**
 * Runs [read] with a short-lived causally consistent session advanced to the [MongoReadPoint] in this context when one
 * was captured for [client] on a replicated deployment; otherwise passes null.
 */
internal inline fun <T> CoroutineContext.readingAfter(
    client: MongoClient,
    standalone: Boolean = false,
    read: (ClientSession?) -> T,
): T {
    if (standalone) return read(null)
    val point = this[MongoReadPoint]?.takeIf { it.client === client } ?: return read(null)
    if (point.clusterTime == null && point.operationTime == null) return read(null)
    return client.startSession(MongoReadPoint.CAUSAL_SESSION).use { session ->
        point.clusterTime?.let(session::advanceClusterTime)
        point.operationTime?.let(session::advanceOperationTime)
        read(session)
    }
}
