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
import me.ahoo.wow.migrate.NineXMongoFields.AGGREGATE_ID
import me.ahoo.wow.migrate.NineXMongoFields.VERSION
import org.bson.Document

/**
 * The indexes of a 9.x event stream collection, as `listIndexes` gives them, by all that decides what they hold: one
 * with a `partialFilterExpression` leaves documents out, and MongoDB reads nothing through a hidden one.
 */
internal object MongoNineXIndexes {
    /** Whether [index] keeps the versions of an id apart, as 9.x's unique `{aggregateId: 1, version: 1}` does. */
    fun isUniqueVersions(index: Document): Boolean =
        index.getBoolean("unique", false) && !index.isPartial() &&
            index.get("key", Document::class.java)?.keys?.toList() == listOf(AGGREGATE_ID, VERSION)

    /** The name of [collection]'s index on [fields], ascending, through which every document is read; null for none. */
    fun nameOf(collection: MongoCollection<Document>, vararg fields: String): String? =
        collection.listIndexes().firstOrNull { it.isOn(fields) && !it.isPartial() && !it.isHidden() }?.getString("name")

    /**
     * The command that gives [collection] the index [nameOf] looks for: it shows a hidden one, and names one it creates
     * beside a partial one, whose name MongoDB would give it too.
     */
    fun createCommand(collection: MongoCollection<Document>, vararg fields: String): String {
        val alike = collection.listIndexes().filter { it.isOn(fields) }.toList()
        val on = "db.getCollection(\"${collection.namespace.collectionName}\")"
        val hidden = alike.firstOrNull { !it.isPartial() && it.isHidden() }
        if (hidden != null) {
            return "$on.unhideIndex(\"${hidden.getString("name")}\")"
        }
        val name = if (alike.isEmpty()) "" else ", { name: \"${fields.joinToString("_")}_every\" }"
        return "$on.createIndex({ ${fields.joinToString { "$it: 1" }} }$name)"
    }

    /**
     * Whether an index [key] is ascending on [fields], in their order, however its numbers were written (the shell writes
     * doubles, the driver integers).
     */
    fun isAscending(key: Document?, vararg fields: String): Boolean =
        key != null && key.keys.toList() == fields.toList() && key.values.all { (it as? Number)?.toDouble() == 1.0 }

    private fun Document.isOn(fields: Array<out String>): Boolean =
        isAscending(get("key", Document::class.java), fields = fields)

    private fun Document.isPartial(): Boolean = "partialFilterExpression" in this

    private fun Document.isHidden(): Boolean = getBoolean("hidden", false)
}
