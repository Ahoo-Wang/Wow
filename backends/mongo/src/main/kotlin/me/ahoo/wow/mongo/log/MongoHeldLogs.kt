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

import com.mongodb.MongoException
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import kotlinx.coroutines.CoroutineDispatcher
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoFailures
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
import me.ahoo.wow.spi.store.HeldLogsDeniedException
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
 *
 * MongoDB checks a privilege before it looks for a collection, so an account scoped to the snapshots is refused where no
 * log ever was too: by the grant's name.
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
        val why = "whether the store holds commits of $type"
        val record = granted(why, "read the registry $REGISTRY", "find on $REGISTRY") {
            database.getCollection(REGISTRY).find(registered).projection(ID_ONLY).first()
        }
        val stream = record?.let {
            granted(why, "read the log collection $name", "find on $name") {
                committed(database.getCollection(name)).find(FIRST_STREAM).projection(ID_ONLY).first()
            }
        }
        stream?.let {
            val here = "the database ${database.name}"
            granted(why, "list the collections of $here", "listCollections on $here") { uuidOf(name) }
        }
    }

    override suspend fun types(): Set<AggregateType> = dispatcher.mongo {
        granted(
            "which aggregate types the store's logs recorded",
            "read the registry $REGISTRY",
            "find on $REGISTRY",
        ) {
            buildSet {
                database.getCollection(REGISTRY).find(RECORDED_TYPE).projection(TYPE_FIELDS).forEach { doc ->
                    val context = doc.getString(CONTEXT)
                    val aggregate = doc.getString(AGGREGATE)
                    if (context != null && aggregate != null) {
                        add(AggregateType(context, aggregate))
                    }
                }
            }
        }
    }

    /** [read], its `Unauthorized` refusal to do [what] thrown as the one that names the [grant]. */
    private inline fun <T> granted(why: String, what: String, grant: String, read: () -> T): T = try {
        read()
    } catch (failure: MongoException) {
        if (failure.code != MongoFailures.UNAUTHORIZED) throw failure
        throw HeldLogsDeniedException(
            "This store's account may not $what (${MongoFailures.summaryOf(failure)}), which tells $why. " +
                "Grant the store's account $grant.",
            failure,
        )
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
        val RECORDED_TYPE = Filters.and(Filters.exists(CONTEXT), Filters.exists(AGGREGATE))
        val TYPE_FIELDS = Projections.fields(Projections.excludeId(), Projections.include(CONTEXT, AGGREGATE))
    }
}
