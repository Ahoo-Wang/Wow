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

package me.ahoo.wow.migrate

import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Projections
import me.ahoo.wow.mongo.MongoDatabases
import org.bson.Document
import tools.jackson.databind.JsonNode
import java.util.Date

/**
 * One key of a 9.x `PrepareKey` named [name], as 9.x's `MongoPrepareKey` stores it in the collection
 * `prepare_<name>`: `{_id: <key>, value: <the prepared value>, ttlAt: <Date>}`. The value is the `PrepareKey<V>`'s
 * `V` as 9.x serialized it: a string, or a document of the value's fields. [ttlAt] is the expiry in epoch
 * milliseconds; a key prepared forever has 9.x's far-future `TTL_FOREVER` (or no `ttlAt`, which 9.x reads as forever).
 */
internal data class NineXPreparedKey(val name: String, val key: String, val value: JsonNode, val ttlAt: Long?) {
    /** Whether 9.x holds the key for good: prepared forever, not with a time to live. */
    val confirmed: Boolean get() = ttlAt == null || ttlAt >= TTL_FOREVER

    /** Whether a key prepared with a time to live has expired at [now]; a confirmed key never does. */
    fun expired(now: Long): Boolean = ttlAt != null && ttlAt < TTL_FOREVER && ttlAt <= now

    /**
     * The id the value names its owner by: the value itself when [path] is null, else the string at the dotted
     * [path] in it; null when there is no string there, or a blank one.
     */
    fun ownerId(path: String?): String? = rawOwnerId(path)?.takeIf { it.isNotBlank() }

    /**
     * The string [ownerId] reads, as the value holds it, an empty or blank one too: V10 takes no such id, but the map
     * may exclude the 9.x instance that has it. Null when there is no string there.
     */
    internal fun rawOwnerId(path: String?): String? {
        var node: JsonNode? = value
        path?.split('.')?.forEach { name -> node = node?.takeIf { it.isObject }?.get(name) }
        return node?.takeIf { it.isString }?.stringValue()
    }

    /**
     * Why it is not imported into a target that keeps no U+0000 ([MigrationPlan.keepsNul]); null when the key holds
     * none. V10 would hold it, by its digest, but the import records its text ([ImportedKey]), which such a target
     * cannot hold when the checkpoints are kept in it: left out wherever they are, so that one map imports one way.
     */
    fun holdingNul(): String? =
        "it holds \\u0000, which PostgreSQL keeps in no text".takeIf { NineXBson.NUL in key }

    override fun toString(): String = shown(name, key)

    companion object {
        /** 9.x's `PreparedValue.TTL_FOREVER`: 6666-06-06, the expiry of a key prepared forever. */
        const val TTL_FOREVER: Long = 148_204_944_000_000L

        /** What to do about a `ttlAt` that is no date, a number never read as one: MongoDB expires no key by it. */
        const val MEND_TTL: String = "in the 9.x store set it to the date the key expires at, new Date($TTL_FOREVER) " +
            "for one held forever"

        /** The key [key] of the `PrepareKey` [name], as a message names it. */
        fun shown(name: String, key: String): String = "$name/${RefusedIds.shown(key)}"
    }
}

/** The 9.x `PrepareKey`s of a 9.x store. The calls block. */
internal interface NineXReservationSource {
    /** Every `PrepareKey` the store holds, by its name, with the number of its keys. */
    fun prepareKeys(): Map<String, Long>

    /** How many keys the `PrepareKey` [name] currently holds, for progress percentages and ETA (#7955). */
    fun count(name: String): Long? = prepareKeys()[name]

    /** At most [limit] keys of the `PrepareKey` [name] after the key [after] (from the first when null), in key order. */
    fun keys(name: String, after: String?, limit: Int): List<NineXPreparedKey>

    /**
     * The keys of the `PrepareKey` [name] whose `ttlAt` is no date, each with the type it has: [keys] and [key] refuse
     * them. One read of the store.
     */
    fun undated(name: String): Map<String, String>

    /** The key [key] of the `PrepareKey` [name]; null when 9.x does not hold it (never prepared, or rolled back). */
    fun key(name: String, key: String): NineXPreparedKey?
}

/** The 9.x `PrepareKey`s of the MongoDB [database], one collection `prepare_<name>` each. */
internal class MongoNineXReservationSource(database: MongoDatabase) : NineXReservationSource {
    private val database: MongoDatabase = MongoDatabases.plainDocuments(database)
    override fun prepareKeys(): Map<String, Long> =
        database.listCollectionNames().filter { it.startsWith(PREFIX) }.sorted().associate { collection ->
            collection.removePrefix(PREFIX) to database.getCollection(collection).countDocuments()
        }

    override fun count(name: String): Long = database.getCollection(PREFIX + name).countDocuments()

    override fun keys(name: String, after: String?, limit: Int): List<NineXPreparedKey> =
        database.getCollection(PREFIX + name).page(Filters.empty(), after, limit) { keyOf(name, it) }

    override fun undated(name: String): Map<String, String> =
        database.getCollection(PREFIX + name).find(Filters.expr(UNDATED)).projection(Projections.include(TTL_AT))
            .associate { it.get(ID).toString() to typeOf(it.getValue(TTL_AT)) }

    override fun key(name: String, key: String): NineXPreparedKey? =
        database.getCollection(PREFIX + name).find(Filters.eq(ID, key)).first()?.let { keyOf(name, it) }

    private fun keyOf(name: String, document: Document): NineXPreparedKey {
        val raw = document[ID]
        val key = raw as? String ?: throw MigrationException(
            "The 9.x PrepareKey $name holds a key whose $ID is ${bsonShown(raw)} " +
                "(${raw?.javaClass?.simpleName ?: "null"}), no text; correct it in the 9.x store.",
        )
        val shown = NineXPreparedKey.shown(name, key)
        return NineXPreparedKey(
            name = name,
            key = key,
            value = nodeOf(document[VALUE], "The 9.x PrepareKey $shown, $VALUE"),
            ttlAt = when (val ttlAt = document[TTL_AT]) {
                null -> null
                is Date -> ttlAt.time
                else -> throw MigrationException(
                    "The 9.x PrepareKey $shown has a $TTL_AT of the type ${typeOf(ttlAt)}, no date: " +
                        "${NineXPreparedKey.MEND_TTL}.",
                )
            },
        )
    }

    private fun typeOf(ttlAt: Any): String = ttlAt.javaClass.simpleName

    companion object {
        /** The prefix of a 9.x `PrepareKey`'s collection. */
        const val PREFIX: String = "prepare_"
        private const val ID = "_id"
        private const val VALUE = "value"
        private const val TTL_AT = "ttlAt"

        /** A `ttlAt` that is there and no date: its type itself, as a query by type matches an array's members too. */
        private val UNDATED: Document = Document(
            "\$not",
            listOf(Document("\$in", listOf(Document("\$type", "\$$TTL_AT"), listOf("date", "null", "missing")))),
        )
    }
}
