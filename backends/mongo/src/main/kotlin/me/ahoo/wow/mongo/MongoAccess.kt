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

import me.ahoo.wow.spi.access.AccessValues
import org.bson.BsonArray
import org.bson.BsonBoolean
import org.bson.BsonDocument
import org.bson.BsonInt64
import org.bson.BsonNull
import org.bson.BsonString
import org.bson.BsonValue
import org.bson.Document

/**
 * How a log stream and a snapshot keep their access attributes ([AccessValues]): a sub-document of each attribute's
 * value by its name, a string, an `int64`, a boolean or null, a multiple one's an array of them.
 *
 * A log stream leaves out a built-in attribute ([AccessValues.OWNER], [AccessValues.SPACE]) that has no value, while
 * keeping declared attributes' explicit `null` and `[]` so `IS_NULL` (`EXISTS AND IS_NULL`, #7370) and `IS_EMPTY`
 * remain readable. Every attribute — built-in and declared alike — that holds a non-empty value is also stored scoped
 * by its tenant in `access_key` ([keys], #8919): the store's sparse single-field index of each access attribute reads
 * that key, so a stream whose attribute is null or empty (`[]`) adds no index entry, and equality, `$in`, prefix and
 * membership predicates read the tenant's entries alone. Every stamped stream holds both built-ins
 * ([AccessValues.ofStream]), so the readers put a missing one back as null ([restored]) and never read `access_key`:
 * above this store, a null and an absent attribute stay two facts.
 */
internal object MongoAccess {
    private val BUILT_IN = listOf(AccessValues.OWNER, AccessValues.SPACE)

    /** [access] as a log stream's sub-document: a built-in attribute without a value left out. */
    fun log(access: Map<String, Any?>): Document = Document().also { document ->
        access.forEach { (name, value) -> if (value != null || name !in BUILT_IN) document[name] = value }
    }

    /**
     * The tenant-scoped keys of [access], a stream's attributes in [tenantId]: every built-in and declared attribute
     * with a non-empty value by its name, as [keyOrNull] writes it (for a multiple attribute, its non-empty distinct
     * list of keys); empty when none has a value (#8919).
     */
    fun keys(tenantId: String, access: Map<String, Any?>): Document = Document().also { keys ->
        access.forEach { (name, value) ->
            when (value) {
                null -> Unit
                is Collection<*> -> {
                    val encoded = value.mapNotNull { keyOrNull(tenantId, it) }.distinct()
                    if (encoded.isNotEmpty()) keys[name] = encoded
                }
                else -> keyOrNull(tenantId, value)?.let { keys[name] = it }
            }
        }
    }

    /**
     * The tenant prefix of a string key in [tenantId]: the tenant's length, a colon, then the tenant. A tenant id and
     * a value are any non-blank text, so no separator character could tell where the tenant ends; its length does, so
     * two pairs never make one key.
     */
    fun prefix(tenantId: String): String = "${tenantId.length}:$tenantId"

    /** The key of string [value] of an access attribute in [tenantId]. */
    fun key(tenantId: String, value: String): String = "${prefix(tenantId)}$value"

    /**
     * The tenant-scoped key of an access scalar [value] in [tenantId]: a string starts with the tenant's digit length
     * ([key]), an integral number with `L`, and a boolean with `B`, so values of different types never collide and
     * string prefix matches stay strictly within strings; null for `null` or any other runtime type.
     */
    fun keyOrNull(tenantId: String, value: Any?): String? = when (value) {
        is String -> key(tenantId, value)
        is Long -> "L${prefix(tenantId)}$value"
        is Int, is Short, is Byte -> "L${prefix(tenantId)}${(value as Number).toLong()}"
        is Boolean -> "B${prefix(tenantId)}$value"
        else -> null
    }

    /**
     * [document], a log stream's access sub-document, with each built-in attribute [log] left out (when null) put back
     * as null, first, as a stream holds them; returns [document] as-is when both built-ins are already present
     * (non-null in a stamped stream).
     */
    fun restored(document: Document): Document {
        if (BUILT_IN.all { it in document }) return document
        return Document().also { restored ->
            BUILT_IN.forEach { restored[it] = document[it] }
            document.forEach { (name, value) -> if (name !in BUILT_IN) restored[name] = value }
        }
    }

    /**
     * The attributes of a log stream's [document], the built-in ones put back ([restored]); null for a stream not
     * stamped.
     */
    fun ofLog(document: Document?): Map<String, Any?>? = document?.let { AccessValues.normalized(restored(it)) }

    /** [access] as its BSON sub-document. */
    fun bson(access: Map<String, Any?>): BsonDocument = BsonDocument().apply {
        access.forEach { (name, value) ->
            put(name, if (value is List<*>) BsonArray(value.map(::scalarOf)) else scalarOf(value))
        }
    }

    private fun scalarOf(value: Any?): BsonValue = when (value) {
        null -> BsonNull.VALUE
        is String -> BsonString(value)
        is Long -> BsonInt64(value)
        is Boolean -> BsonBoolean.valueOf(value)
        else -> throw IllegalArgumentException(
            "An access value is a String, a Long or a Boolean, not ${value.javaClass.name}.",
        )
    }
}
