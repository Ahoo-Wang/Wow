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

package me.ahoo.wow.mongo.log

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ACCESS_WALK
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.REGISTRY
import org.bson.Document
import org.bson.types.Decimal128

/**
 * The fields of [walk], the `access_walk` of [type]'s registry document, each read as what Wow writes there. One that
 * is missing or holds anything else, as a hand edit or a partial restore leaves it, is refused by its path
 * ([malformed]) instead of failing as a cast that names neither the registry nor the type (#11540). A number is taken
 * by its value, whichever BSON type a shell wrote it as.
 */
internal class MongoAccessWalkFields(private val walk: Document, private val type: AggregateType) {
    fun string(name: String): String = optionalString(name) ?: refuse(name, null, STRING)

    /** The string [name], null when the field is null or absent. */
    fun optionalString(name: String): String? = walk[name]?.let { it as? String ?: refuse(name, it, STRING) }

    fun boolean(name: String): Boolean = walk[name].let { it as? Boolean ?: refuse(name, it, "a boolean") }

    /** The integer [name] within [range]. */
    fun integer(name: String, range: LongRange): Long {
        val value = walk[name]
        return integerOf(value)?.takeIf { it in range }
            ?: refuse(name, value, "an integer from ${range.first} to ${range.last}")
    }

    /**
     * The head of each partition in the document [name], keyed by the partition as Wow writes it (`0`, not `00`) and in
     * ascending partition order so [MongoLogAccess.replace]'s order-sensitive document equality can still match it.
     */
    fun heads(name: String): Map<Int, Long> {
        val heads = walk[name].let { it as? Document ?: refuse(name, it, "a document") }
        var previous = -1
        return heads.entries.associate { (key, head) ->
            val partition = key.toIntOrNull()?.takeIf { it >= 0 && it.toString() == key } ?: throw malformed(
                type,
                "$ACCESS_WALK.$name",
                "has the key '${key.take(SHOWN)}', which is no partition",
            )
            if (partition <= previous) {
                throw malformed(
                    type,
                    "$ACCESS_WALK.$name",
                    "has its partitions out of order (write $name whole with partitions in ascending order)",
                )
            }
            previous = partition
            val sequence = integerOf(head)?.takeIf { it >= 0L }
                ?: refuse("$name.$partition", head, "an integer from 0 to ${Long.MAX_VALUE}")
            partition to sequence
        }
    }

    private fun refuse(name: String, value: Any?, expected: String): Nothing =
        throw malformed(type, "$ACCESS_WALK.$name", problemOf(value, expected))

    internal companion object {
        private const val STRING = "a string"

        /** The most characters of a malformed key a refusal quotes. */
        private const val SHOWN = 32

        /** The refusal of [type]'s access walk for the field at [path], [problem] saying what is wrong with it. */
        fun malformed(type: AggregateType, path: String, problem: String): IllegalStateException =
            IllegalStateException(
                "The registry $REGISTRY holds a malformed access walk for $type: $path $problem. Inspect the document " +
                    "that holds it in $REGISTRY and repair the field, or remove $ACCESS_WALK from the document so " +
                    "that a node claims a fresh walk. Prefer the repair, which keeps the walk's epoch: a fresh walk " +
                    "starts again at epoch 1, and does not stamp again a stream that a higher epoch stamped at the " +
                    "same version.",
            )

        /** What is wrong with [value], which is not [expected]: a number by its value, any other by its type alone. */
        fun problemOf(value: Any?, expected: String): String = when (value) {
            null -> "is missing"
            is Number -> "is $value, not $expected"
            else -> "is of type ${value.javaClass.simpleName}, not $expected"
        }

        /** [value] when it is a number without a fraction that a long holds, else null. */
        private fun integerOf(value: Any?): Long? = try {
            when (value) {
                is Int -> value.toLong()
                is Long -> value
                is Double -> value.toBigDecimal().longValueExact()
                is Decimal128 -> value.bigDecimalValue().longValueExact()
                else -> null
            }
        } catch (_: ArithmeticException) {
            // A fraction, a number beyond a long, or a decimal that is not finite.
            null
        } catch (_: NumberFormatException) {
            // A double that is not finite.
            null
        }
    }
}
