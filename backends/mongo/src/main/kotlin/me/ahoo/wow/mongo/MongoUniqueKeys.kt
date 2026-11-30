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

package me.ahoo.wow.mongo

import com.mongodb.client.MongoCollection
import me.ahoo.wow.spi.Ddl
import org.bson.Document
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The unique keys [collection]'s writes stand on, made sure of under `ddl: none` before its first write in this
 * process (#7545): the unique ones of [indexes], the definitions the store creates under `ddl: auto`
 * ([MongoFormat.index]), so that what is looked for is what is created.
 *
 * Under `none` the store creates and checks nothing as it starts ([Ddl.NONE]), and MongoDB creates a collection that
 * does not exist on its first insert with the `_id` index alone: a write would then stand on no key, and two appends at
 * one version, a timer put twice or two acquisitions of one lease would all succeed. So that a missing structure fails
 * at its first use there too, as a missing table does on PostgreSQL, [beforeWrite] lists the collection's indexes once
 * and refuses, naming the collection, one that does not exist, and, naming the key, one without a unique key or that
 * holds it under another name or with another definition ([MongoFormat.holds], as `ddl: validate` refuses them).
 *
 * The check is one `listIndexes` a collection a process: once it passed, [beforeWrite] reads a volatile flag and sends
 * nothing. Concurrent first writes wait on one check, on a [ReentrantLock] rather than a monitor, since the check is a
 * blocking driver call a virtual thread makes. A refusal is not remembered: the next write lists the indexes again, so
 * a schema made after it is taken without a restart. On a sharded cluster the mongos answers `listIndexes`, and every
 * unique index a sharded collection has contains its shard key, which the server refuses otherwise. Under `auto` and
 * `validate` the store has made sure of the same keys, created or checked, before its first write: [beforeWrite] does
 * nothing.
 */
internal class MongoUniqueKeys(
    private val collection: MongoCollection<Document>,
    indexes: List<MongoIndexDefinition>,
    ddl: Ddl,
) {
    private val keys: List<MongoIndexDefinition> = indexes.filter { it.unique }

    /** Whether the keys are made sure of: from the start under a mode that checks ([Ddl.checks]), which did so first. */
    @Volatile
    private var checked: Boolean = ddl.checks

    private val lock = ReentrantLock()

    /**
     * Makes sure of the keys before a write that may insert into [collection]: once, under `ddl: none` alone. A store
     * whose collection's first use is already made sure of once ([me.ahoo.wow.spi.schema.EnsuredOnce]) calls it there,
     * on an instance of that use.
     */
    fun beforeWrite() {
        if (checked) return
        lock.withLock {
            if (!checked) {
                verify()
                checked = true
            }
        }
    }

    /**
     * Refuses [collection] when it does not exist or does not hold each of [keys] as the store creates it: one
     * `listIndexes`, within the schema's bound ([MongoTimeouts.ddl]). A collection that exists lists its `_id` index at
     * least, so an empty listing is one that does not exist.
     */
    private fun verify() {
        val indexes = MongoTimeouts.ddl(collection).listIndexes().into(ArrayList())
        val name = collection.namespace.collectionName
        check(indexes.isNotEmpty()) {
            "The collection $name does not exist, and the store creates nothing under ddl none: its first write " +
                "would create it without the unique keys its writes stand on (${keys.joinToString { it.name }}). " +
                "Create it first, with ddl auto once or the migration tool, with " +
                "${keys.joinToString { it.specification }}."
        }
        keys.forEach { key ->
            check(MongoFormat.holds(collection, indexes, key)) {
                "${MongoFormat.described(collection, key)} is missing, and the store creates nothing under ddl none: " +
                    "its writes stand on that unique key. Create it first, with ddl auto once or the migration tool, " +
                    "as ${key.specification}."
            }
        }
    }
}
