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

package me.ahoo.wow.query.index

import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.spi.json.query.SnapshotFields

/**
 * One `x-wow-index` entry of an aggregate's state schema, or the index of one of its access attributes ([accessOf],
 * [BUILT_IN_ACCESS]): its [name], its [keys] (logical paths), and the subset of keys after the leading one ordered
 * [descending]. Each query backend plans its own index from it, on its snapshots or, for the access attributes, its
 * log.
 */
@WowSpi
class QueryIndexDeclaration @InternalWowApi constructor(
    val name: String,
    val keys: List<String>,
    val descending: Set<String> = emptySet(),
) {
    init {
        require(name.isNotEmpty()) { "An index needs a name." }
        require(NAME_PATTERN.matches(name)) {
            "Index name [$name] must contain only ASCII letters, digits, and underscores ([A-Za-z0-9_]+)."
        }
        require(keys.isNotEmpty()) { "Index [$name] needs at least one key." }
        val leading = keys.first()
        val tail = keys.drop(1).toSet()
        descending.forEach { key ->
            require(key != leading) {
                "Index [$name] cannot order its leading key [$key] descending: " +
                    "the store reads an index in both directions."
            }
            require(key in tail) {
                "Index [$name] lists descending key [$key], which is not among its keys after the leading one."
            }
        }
    }

    companion object {
        /** The keyword `manifest-tools` writes the indexes under, at the root of the state schema. */
        const val KEYWORD: String = "x-wow-index"

        /** The prefix of the name of an access attribute's index ([accessOf]). */
        const val ACCESS_PREFIX: String = "access_"

        /**
         * The indexes of the built-in access attributes, `owner` and `space`, keyed by their paths: the `events` model
         * holds them in `access` (a snapshot has them as columns, indexed with its scope), and a log indexes them
         * apart from the declared ones, on the streams that have them.
         */
        @JvmField
        val BUILT_IN_ACCESS: List<QueryIndexDeclaration> = AccessAttribute.BUILT_IN.map { name ->
            QueryIndexDeclaration(ACCESS_PREFIX + name, listOf("${SnapshotFields.ACCESS}.$name"))
        }

        /**
         * One index for each access attribute [aggregate] in [context] declares in [manifest], named [ACCESS_PREFIX] and
         * the attribute, keyed by its path alone (`access.<name>`): an access policy ORs its branches, so each
         * attribute is indexed on its own, and a backend indexes a multiple one as it indexes many values. None when it
         * declares none.
         */
        fun accessOf(manifest: Manifest, context: String, aggregate: String): List<QueryIndexDeclaration> =
            manifest.contexts.firstOrNull { it.name == context }?.aggregates?.firstOrNull { it.name == aggregate }
                ?.access.orEmpty()
                .map { QueryIndexDeclaration(ACCESS_PREFIX + it.name, listOf("${SnapshotFields.ACCESS}.${it.name}")) }

        /** The indexes the state of [aggregate] in [context] declares in [manifest]; none when it declares none. */
        fun of(manifest: Manifest, context: String, aggregate: String): List<QueryIndexDeclaration> {
            val state = manifest.contexts.firstOrNull { it.name == context }
                ?.aggregates?.firstOrNull { it.name == aggregate }?.state ?: return emptyList()
            val schema = manifest.defs[Manifest.schemaKey(state.schema)] as? Map<*, *> ?: return emptyList()
            val entries = schema[KEYWORD] ?: return emptyList()
            require(entries is List<*>) { "$KEYWORD of $context.$aggregate must be an array." }
            return entries.map { entry ->
                require(entry is Map<*, *>) { "An entry of $KEYWORD of $context.$aggregate must be an object." }
                val name = entry["name"]
                val keys = entry["keys"]
                require(name is String && keys is List<*> && keys.all { it is String }) {
                    "An entry of $KEYWORD of $context.$aggregate needs a name and string keys."
                }
                val descending = entry["descending"]
                val descendingKeys = if (descending == null) {
                    emptySet()
                } else {
                    require(descending is List<*> && descending.all { it is String }) {
                        "descending of $KEYWORD of $context.$aggregate must be an array of strings."
                    }
                    val unique = descending.mapTo(LinkedHashSet()) { it as String }
                    require(unique.size == descending.size) {
                        "descending of $KEYWORD of $context.$aggregate repeats a key."
                    }
                    unique
                }
                QueryIndexDeclaration(name, keys.map { it as String }, descendingKeys)
            }
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is QueryIndexDeclaration && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String = if (descending.isEmpty()) {
        "QueryIndexDeclaration(name=$name, keys=$keys)"
    } else {
        "QueryIndexDeclaration(name=$name, keys=$keys, descending=$descending)"
    }

    private fun valueFields(): List<Any?> = listOf(name, keys, descending)
}

/** Valid characters for an index declaration name: ASCII letters, digits, and underscores. */
private val NAME_PATTERN = Regex("[A-Za-z0-9_]+")
