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
import org.bson.Document
import org.bson.types.Binary
import java.nio.ByteBuffer
import java.util.HexFormat
import java.util.UUID

/**
 * The identity of a 9.x MongoDB store by some of its collections (#9850): the UUID of each of [of]'s collections, as
 * lowercase hex, by name, null for one that does not exist. MongoDB gives a collection its UUID when it creates it, and
 * a copy keeps it only when restored with `--preserveUUID`, so the same database under any address is the same, and a
 * copy that did not keep them another. A UUID is read as its 16 bytes, however the client decodes it (a `UUID` with
 * `uuidRepresentation=standard`, a `Binary` without). A collection without one (MongoDB before 3.6) refuses the run:
 * an identity the tool cannot read cannot tell one store from another, and running unchecked is what it guards against.
 */
internal object MongoIdentities {
    fun of(database: MongoDatabase, names: Set<String>, store: String): Map<String, String?> {
        val found = database.listCollections()
            .filter(Filters.and(Filters.`in`("name", names), Filters.eq("type", "collection")))
            .into(ArrayList())
            .associate { it.getString("name") to bytesOf(it.get("info", Document::class.java)?.get("uuid")) }
        val unidentified = found.filterValues { it == null }.keys.sorted()
        if (unidentified.isNotEmpty()) {
            throw MigrationException(
                "The 9.x collections ${unidentified.joinToString()} of $store carry no UUID (MongoDB gives every " +
                    "collection one since 3.6), so the checkpoints cannot tell this store from another: the tool " +
                    "does not run against it.",
            )
        }
        return names.sorted().associateWith { name -> found[name]?.let(HexFormat.of()::formatHex) }
    }

    private fun bytesOf(value: Any?): ByteArray? = when (value) {
        is UUID -> ByteBuffer.allocate(UUID_BYTES).putLong(value.mostSignificantBits)
            .putLong(value.leastSignificantBits).array()
        is Binary -> value.data
        else -> null
    }

    private const val UUID_BYTES = 16
}
