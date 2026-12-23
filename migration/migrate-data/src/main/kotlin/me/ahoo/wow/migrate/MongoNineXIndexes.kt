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

import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import me.ahoo.wow.migrate.NineXMongoFields.AGGREGATE_ID
import me.ahoo.wow.migrate.NineXMongoFields.VERSION
import org.bson.Document

/**
 * The indexes of a 9.x event stream collection, as `listIndexes` gives them, by all that decides what they hold: one
 * with a `partialFilterExpression` leaves documents out, one with a collation of its own is not in the order the
 * collection's queries ask for, and MongoDB reads nothing through a hidden one.
 */
internal object MongoNineXIndexes {
    /** Whether [index] keeps the versions of an id apart, as 9.x's unique `{aggregateId: 1, version: 1}` does. */
    fun isUniqueVersions(index: Document): Boolean =
        index.getBoolean("unique", false) && !index.isPartial() &&
            index.get("key", Document::class.java)?.keys?.toList() == listOf(AGGREGATE_ID, VERSION)

    /**
     * The name of [collection]'s index on [fields], ascending, through which every document is read in that order; null
     * for none.
     */
    fun nameOf(collection: MongoCollection<Document>, vararg fields: String): String? =
        Alike(collection, fields).usable?.getString("name")

    /** The command that gives [collection] the index [nameOf] looks for, which [create] runs. */
    fun createCommand(collection: MongoCollection<Document>, vararg fields: String): String {
        val alike = Alike(collection, fields)
        val on = "db.getCollection(\"${collection.namespace.collectionName}\")"
        return alike.hidden?.let { "$on.unhideIndex(\"${it.getString("name")}\")" } ?: run {
            val name = alike.newName?.let { ", { name: \"$it\" }" }.orEmpty()
            "$on.createIndex({ ${fields.joinToString { "$it: 1" }} }$name)"
        }
    }

    /** Gives [collection] of [database] the index [nameOf] looks for, when it has none. */
    fun create(database: MongoDatabase, collection: MongoCollection<Document>, vararg fields: String) {
        val alike = Alike(collection, fields)
        val hidden = alike.hidden
        if (alike.usable != null) {
            return
        }
        if (hidden != null) {
            val shown = Document("name", hidden.getString("name")).append("hidden", false)
            database.runCommand(Document("collMod", collection.namespace.collectionName).append("index", shown))
        } else {
            collection.createIndex(Indexes.ascending(*fields), IndexOptions().name(alike.newName))
        }
    }

    /**
     * Whether an index [key] is ascending on [fields], in their order, however its numbers were written (the shell writes
     * doubles, the driver integers).
     */
    fun isAscending(key: Document?, vararg fields: String): Boolean =
        key != null && key.keys.toList() == fields.toList() && key.values.all { (it as? Number)?.toDouble() == 1.0 }

    private fun Document.isPartial(): Boolean = "partialFilterExpression" in this

    /** The indexes of [collection] ascending on [fields]: the [usable] one, or the [hidden] one that would be. */
    private class Alike(collection: MongoCollection<Document>, fields: Array<out String>) {
        private val all = collection.listIndexes().toList()
        private val alike = all.filter { isAscending(it.get("key", Document::class.java), fields = fields) }

        /** Those that hold every document in the order of the collection's own collation, which its `_id` index has. */
        private val whole = alike.filter { index ->
            !index.isPartial() && index["collation"] == all.firstOrNull { it["name"] == "_id_" }?.get("collation")
        }
        val usable: Document? = whole.firstOrNull { !it.getBoolean("hidden", false) }
        val hidden: Document? = whole.firstOrNull { it.getBoolean("hidden", false) }

        /** A free name for one created beside another of its key, whose name MongoDB would give it too; null for none. */
        val newName: String? = if (alike.isEmpty()) {
            null
        } else {
            generateSequence("${fields.joinToString("_")}_every") { "${it}_" }
                .first { name -> all.none { it["name"] == name } }
        }
    }
}
