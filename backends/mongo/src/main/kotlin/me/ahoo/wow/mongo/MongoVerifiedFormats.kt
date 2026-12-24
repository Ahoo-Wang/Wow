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
import me.ahoo.wow.spi.Ddl
import java.util.concurrent.ConcurrentHashMap

/**
 * The collections of one store whose format it has checked, each of the [version] the store reads. One is remembered,
 * and never asked of again, once its record was there and matched, or once it exists without one, which Wow did not
 * make ([MongoFormat.validateRegistered]). One that did not exist yet is not: under `ddl: none` a store uses a type
 * whose collection nobody made, and a later version of Wow may make it in another format, so it is checked again at
 * each use, one small read, until it exists. Under a [ddl] that checks, [claim] refuses what is missing, so only a
 * registry's collections ([checkAll]) are met without having been claimed.
 */
internal class MongoVerifiedFormats(
    private val database: MongoDatabase,
    private val version: Int,
    private val ddl: Ddl,
) {
    private val verified = ConcurrentHashMap.newKeySet<String>()

    /** Makes sure of [collection]'s format as [ddl] says ([MongoFormat.claim]), as the store makes sure of it. */
    fun claim(collection: String) {
        if (MongoFormat.claim(database, collection, version, ddl)) verified += collection
    }

    /** Checks [collection], which the store has claimed, before a use of it. */
    fun check(collection: String) {
        if (!ddl.checks && collection !in verified) verify(listOf(collection))
    }

    /** Checks each of [collections], those a registry lists among them, before the store reads them. */
    fun checkAll(collections: List<String>) {
        if (collections.any { it !in verified }) verify(collections.filter { it !in verified })
    }

    private fun verify(collections: List<String>) {
        verified += MongoFormat.validateRegistered(database, ddl, collections.map { it to version })
    }
}
