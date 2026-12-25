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

import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import java.util.regex.Pattern

/** What the database itself says it holds, whatever a registry of Wow's lists. */
internal object MongoCatalog {
    /** A collection's name in a listing of a database's collections. */
    private const val NAME = "name"

    /**
     * The collections of [database] whose names have the shape of [context]'s per-aggregate ones under [prefix], in
     * name order ([MongoNames.matchesContext]). Cut and hashed within the context, the names of two long contexts'
     * collections are of one shape: which of the two one belongs to, a registry alone says.
     */
    fun collectionsOf(database: MongoDatabase, prefix: String, context: String): List<String> =
        MongoTimeouts.ddl(database).listCollectionNames()
            .filter(Filters.regex(NAME, "^" + Pattern.quote(MongoNames.scanPrefix(prefix, context))))
            .mapNotNullClosing { it.takeIf { name -> MongoNames.matchesContext(prefix, context, name) } }
            .sorted()
}
