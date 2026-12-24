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

import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.AGGREGATE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.CONTEXT
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PREFIX
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.REGISTRY
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.mongo
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.store.HeldLogs
import org.bson.Document
import org.bson.types.Binary
import java.nio.ByteBuffer
import java.util.UUID

/**
 * The logs a MongoDB store holds ([HeldLogs]), read from the registry of log collections, then from the type's
 * collection, whatever partitions its log has: a placeholder and a void are no stream.
 *
 * A type's place is the UUID of its collection, which MongoDB gives it when it creates it: two clients of one database
 * answer the same under any address. A copy has another, unless it is made of the data files or restored with
 * `--preserveUUID`.
 */
internal class MongoHeldLogs(
    private val database: MongoDatabase,
    private val dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
) : HeldLogs {
    override suspend fun placeOf(type: AggregateType): UUID? = dispatcher.mongo {
        val name = MongoNames.of(PREFIX, type.context, type.name)
        val registered = Filters.and(
            Filters.eq(ID, name),
            Filters.eq(CONTEXT, type.context),
            Filters.eq(AGGREGATE, type.name),
        )
        when {
            database.getCollection(REGISTRY).find(registered).projection(ID_ONLY).first() == null -> null
            committed(database.getCollection(name)).find(FIRST_STREAM).projection(ID_ONLY).first() == null -> null
            else -> uuidOf(name)
        }
    }

    /** The UUID of the collection [name], however its client decodes one (`uuidRepresentation`). */
    private fun uuidOf(name: String): UUID {
        val found = database.listCollections().filter(Filters.eq("name", name)).first()
        return when (val uuid = found?.get("info", Document::class.java)?.get("uuid")) {
            is UUID -> uuid
            is Binary -> ByteBuffer.wrap(uuid.data).let { UUID(it.getLong(), it.getLong()) }
            else -> error("MongoDB gives no UUID of the log collection $name.")
        }
    }

    private companion object {
        val FIRST_STREAM = Filters.eq(VERSION, 1)
        val ID_ONLY = Projections.include(ID)
    }
}
