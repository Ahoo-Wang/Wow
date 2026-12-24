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

package me.ahoo.wow.mongo.timer

import com.mongodb.MongoException
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import com.mongodb.client.model.Sorts
import me.ahoo.wow.mongo.MongoFailures
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoVerifiedFormats
import me.ahoo.wow.mongo.isDuplicateKey
import me.ahoo.wow.mongo.mapClosing
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.AGGREGATE
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.CONTEXT
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.FORMAT
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.REGISTRY
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.REGISTRY_ID
import me.ahoo.wow.mongo.timer.MongoTimerStore.TimerCollection
import me.ahoo.wow.spi.Ddl
import org.bson.Document
import java.util.concurrent.atomic.AtomicReference

/**
 * The registry of timer collections, [REGISTRY], as the [MongoTimerStore] of one [context] writes and reads it: each
 * collection the store makes sure of has its record there ([record]), and a read across the context's aggregate types
 * (due, parked) reads the collections it lists ([current]), each once its format was checked
 * ([MongoVerifiedFormats]).
 */
internal class MongoTimerRegistry(
    private val database: MongoDatabase,
    private val context: String,
    private val ddl: Ddl,
) {
    private val registry: MongoCollection<Document> = database.getCollection(REGISTRY)

    /** The timer collections of the context, as of the last read of the registry (keeping collections in hand). */
    private val registered = AtomicReference<List<TimerCollection>?>(null)

    /** The timer collections whose format this store has checked, those the registry lists among them. */
    private val formats = MongoVerifiedFormats(database, FORMAT, ddl)

    /** Claims the registry's own format, and forgets what was read of it. */
    fun claim() {
        MongoFormat.claim(database, REGISTRY, FORMAT, ddl)
        registered.set(null)
    }

    /** Claims the format of [collection], which this store makes sure of. */
    fun claim(collection: TimerCollection) = formats.claim(collection.name)

    /** Checks the format of [collection], made sure of before, unless it was found readable ([MongoVerifiedFormats]). */
    fun check(collection: TimerCollection) = formats.check(collection.name)

    /** Refuses a timer collection of the context that has no record here ([MongoTimerDiscovery]). */
    fun checkUnregistered() = MongoTimerDiscovery.checkUnregistered(database, registry, context)

    /**
     * Records [collection] in the registry, under every `ddl` (#6768): the record is data, not schema, and the due
     * read reads the collections it lists beside those this store already has in hand, so a collection that exists
     * without one (a database restored without the registry's documents, collections made by hand) would otherwise be
     * invisible to another node. Under `ddl: none` a collection that does not exist yet is recorded too, at a first
     * use that writes nothing (a find, a cancel): MongoDB reads it as empty, and its first put is refused until it
     * exists with its key.
     *
     * The record is read first and written only when missing, as on PostgreSQL: MongoDB checks an account's privilege
     * before the key, so an insert of a record already there by an account that may only read the registry is refused
     * as unauthorized, not answered as a duplicate (#7069). A record this store cannot write is refused, naming the
     * grant it lacks; a failure of the store's connection is thrown as it is.
     */
    fun record(collection: TimerCollection) {
        val holder = holderOf(collection) ?: run {
            insert(collection)
            // Read on the primary (MongoDatabases), which holds the record the duplicate key met: another node's
            // insert. The driver's duplicate key says no more than that the record is there now, not that a majority
            // holds it, which a failover of the primary may still undo.
            holderOf(collection)!!
        }
        check(holder.getString(CONTEXT) == context && holder.getString(AGGREGATE) == collection.aggregate) {
            "The aggregate ${collection.aggregate} of $context takes the timer collection ${collection.name}, " +
                "which the aggregate ${holder.getString(AGGREGATE)} of ${holder.getString(CONTEXT)} has."
        }
    }

    private fun holderOf(collection: TimerCollection): Document? =
        registry.find(Filters.eq(REGISTRY_ID, collection.name)).first()

    /** Inserts the record of [collection]; another node's insert of it first is no failure. */
    private fun insert(collection: TimerCollection) {
        try {
            registry.insertOne(
                Document(REGISTRY_ID, collection.name).append(CONTEXT, context).append(AGGREGATE, collection.aggregate),
            )
        } catch (failure: MongoException) {
            if (failure.isDuplicateKey()) return
            if (MongoFailures.isTransient(failure)) throw failure
            throw IllegalStateException(
                "The registry $REGISTRY has no record of the timer collection ${collection.name}, and this store " +
                    "could not write it (${MongoFailures.summaryOf(failure)}): its timers would never be due. Grant " +
                    "the store's account insert on $REGISTRY: the store then writes the record itself.",
                failure,
            )
        }
    }

    /** Reads the registry again, keeping any timer collection this store already had in hand (#8748). */
    fun register(): List<TimerCollection> {
        val read = verified(
            registry.find(Filters.eq(CONTEXT, context)).sort(Sorts.ascending(AGGREGATE)).mapClosing(::collectionOf),
        )
        return registered.updateAndGet { previous -> (read + previous.orEmpty()).distinctBy { it.name } }!!
    }

    /** The timer collection [record], a document of the registry, names. */
    private fun collectionOf(record: Document): TimerCollection =
        TimerCollection(record.getString(AGGREGATE), database.getCollection(record.getString(REGISTRY_ID)))

    /**
     * [collections], their formats checked, under every `ddl`, before the store reads them, since a due read reads those
     * of types this node does not serve too: one stored in a format this version does not read is refused
     * ([MongoVerifiedFormats.checkAll]).
     */
    private fun verified(collections: List<TimerCollection>): List<TimerCollection> =
        collections.also { listed -> formats.checkAll(listed.map { it.name }) }

    /**
     * The collections the store knows, [ensured] (those it has made sure of) among them, discovering any unseen
     * registry entries for this context in one query. A known one that did not exist as its format was checked is
     * checked again, so none is read once it is made in another format.
     */
    fun current(ensured: Collection<TimerCollection>): List<TimerCollection> {
        val cached = registered.get() ?: return verified((register() + ensured).distinctBy { it.name })
        val current = verified((cached + ensured).distinctBy { it.name })
        val knownNames = current.map { it.name }
        val filter = if (knownNames.isEmpty()) {
            Filters.eq(CONTEXT, context)
        } else {
            Filters.and(Filters.eq(CONTEXT, context), Filters.nin(REGISTRY_ID, knownNames))
        }
        val added = verified(
            registry.find(filter).projection(Projections.include(REGISTRY_ID, AGGREGATE)).mapClosing(::collectionOf),
        )
        if (added.isEmpty()) {
            return current
        }
        val updated = registered.updateAndGet { previous ->
            (previous.orEmpty() + added).distinctBy { it.name }.sortedBy { it.aggregate }
        }!!
        return (updated + ensured).distinctBy { it.name }
    }
}
