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

package me.ahoo.wow.api.id

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import java.util.UUID

/**
 * The ids domain code takes, from a decide function ([me.ahoo.wow.api.decide.DecideScope.ids]) or a
 * saga's handler ([me.ahoo.wow.api.subscribe.SagaContext.ids]) instead of a static generator: on a node [next] draws
 * from its deployment's generators (UUIDv7 by default, CosId with wow-cosid), and in the test DSL sequential ids that
 * are the same on every run. [deterministic] computes a stable aggregate id from a business key, the same across
 * retries, replays, nodes and tests.
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface Ids {
    /** A new global id, such as the id of a line, a payment attempt or a correlation key. */
    fun next(): String

    /** A new id for an aggregate of [type], as admission gives a creating command that names none. */
    fun next(type: AggregateType): String

    /**
     * A deterministic id for an aggregate of [type] computed from the business key [key] and any further parts
     * [more]: the same [type] and key parts always return the same UUID, across retries, replays, nodes and tests, so
     * a saga can name a target aggregate safely without drawing a non-deterministic id.
     *
     * Each field is length-prefixed before hashing, so distinct key sequences never collide (`("ab", "c")` and
     * `("a", "bc")` yield different ids) and distinct aggregate types never share an id for the same key. The returned
     * id is a standard 36-character UUID without the `wow:` framework request-id prefix.
     *
     * @throws IllegalArgumentException when [key] or any element of [more] is blank.
     */
    fun deterministic(type: AggregateType, key: String, vararg more: String): String =
        computeDeterministic(type, key, more)

    companion object {
        /**
         * A deterministic id for an aggregate of [type] computed from the business key [key] and any further parts
         * [more]: a name-based UUID (RFC 4122 version 3) over the length-prefixed UTF-8 encoding of [type]'s context,
         * [type]'s name, [key], and each element of [more].
         *
         * @throws IllegalArgumentException when [key] or any element of [more] is blank.
         */
        fun deterministic(type: AggregateType, key: String, vararg more: String): String =
            computeDeterministic(type, key, more)

        private const val DOMAIN = "wow.id.key"

        private fun computeDeterministic(type: AggregateType, key: String, more: Array<out String>): String {
            require(key.isNotBlank()) { "A business key must not be blank." }
            for (part in more) {
                require(part.isNotBlank()) { "A business key part must not be blank." }
            }
            val encoded = buildString {
                appendField(DOMAIN)
                appendField(type.context)
                appendField(type.name)
                appendField(key)
                for (part in more) {
                    appendField(part)
                }
            }
            return UUID.nameUUIDFromBytes(encoded.toByteArray(Charsets.UTF_8)).toString()
        }

        private fun StringBuilder.appendField(value: String) {
            append(value.length).append(':').append(value)
        }
    }
}
