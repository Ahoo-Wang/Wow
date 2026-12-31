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

import me.ahoo.wow.spi.store.StorageNames

/** The names of the collections a context's storage takes, as [StorageNames] makes them for every backend. */
internal object MongoNames {
    /** The longest name, PostgreSQL's identifier limit. */
    const val MAX_LENGTH = StorageNames.MAX_LENGTH

    /** The per-context collection of [context] under [prefix]: [StorageNames.of]. */
    fun of(prefix: String, context: String): String = StorageNames.of(prefix, context)

    /** The collection of [aggregate] in [context] under [prefix]: [StorageNames.of]. */
    fun of(prefix: String, context: String, aggregate: String): String = StorageNames.of(prefix, context, aggregate)

    /**
     * What `listCollections` is filtered by for the collections of [context], server-side, before [matchesContext]:
     * [StorageNames.scanPrefix].
     */
    fun scanPrefix(prefix: String, context: String): String = StorageNames.scanPrefix(prefix, context)

    /** Whether [name] is a per-aggregate collection of [context] under [prefix]: [StorageNames.matchesContext]. */
    fun matchesContext(prefix: String, context: String, name: String): Boolean =
        StorageNames.matchesContext(prefix, context, name)

    /** [name] within [MAX_LENGTH]: [StorageNames.limited]. */
    fun limited(name: String): String = StorageNames.limited(name)
}
