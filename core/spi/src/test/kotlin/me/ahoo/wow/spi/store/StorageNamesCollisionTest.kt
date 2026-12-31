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

package me.ahoo.wow.spi.store

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.naming.NameRules
import org.junit.jupiter.api.Test
import kotlin.random.Random

/**
 * No shortened name is the whole name of another aggregate, context, index or constraint: read backwards, a whole name
 * gives the one declaration it was made of, and a shortened one gives none.
 */
class StorageNamesCollisionTest {
    @Test
    fun `concrete shortened table, partition counter, and derived constraint names must not collide with full names`() {
        val context = "very-long-bounded-context-name"
        val shortenedLog = StorageNames.of("wow_log", context, "extremely_long_aggregate_root_identifier_name")
        shortenedLog.assert().isEqualTo("wow_log__very_long_bounded_context_name__extremely_l__0fefcb381")
        // An aggregate of this name once took the table above, when the hash was joined by a single `_`.
        listOf("extremely_lon_fefcb381", "extremely_l_0fefcb381").forEach { lookalike ->
            NameRules.isAggregateName(lookalike).assert().isTrue()
            StorageNames.of("wow_log", context, lookalike).assert()
                .isEqualTo("wow_log__very_long_bounded_context_name__$lookalike")
                .isNotEqualTo(shortenedLog)
        }

        val shortenedCounters = StorageNames.of("wow_log_partition", "c".repeat(45))
        val lookalike = "c".repeat(33) + "-0c08f749f"
        StorageNames.of("wow_log_partition", lookalike).assert()
            .isEqualTo("wow_log_partition__" + "c".repeat(33) + "_0c08f749f")
            .isNotEqualTo(shortenedCounters)
    }

    @Test
    fun `names at the edges of the cut never split into a valid full name`() {
        val aggregates = listOf(
            "a",
            "order_",
            "order-",
            "a_".repeat(30),
            "a_".repeat(29) + "a",
            "a_0123abcde",
            "a".repeat(60),
        )
        (1..60).forEach { length ->
            aggregates.forEach { assertDisjoint("c".repeat(length), it) }
        }
    }

    @Test
    fun `property - no shortened aggregate, context, or derived name ever splits into a valid full name`() {
        val random = Random(20261231L)
        repeat(400) {
            val context = randomName(random, "abcdefghijklmnopqrstuvwxyz0123456789", "-").trimEnd('-')
            val aggregate = randomName(random, "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789", "_-")
            assertDisjoint(context, aggregate)
        }
    }

    private fun assertDisjoint(context: String, aggregate: String) {
        CONTEXT.matches(context).assert().describedAs(context).isTrue()
        NameRules.isAggregateName(aggregate).assert().describedAs(aggregate).isTrue()
        val contextPart = StorageNames.part(context)
        val aggregatePart = StorageNames.part(aggregate)
        StorageNames.AGGREGATE_KINDS.forEach { kind ->
            val name = StorageNames.of(kind, context, aggregate)
            assertName(name, "${kind}__${contextPart}__$aggregatePart", contextPart to aggregatePart) {
                aggregatesNamed(kind, it)
            }
        }
        StorageNames.CONTEXT_KINDS.forEach { kind ->
            val name = StorageNames.of(kind, context)
            assertName(name, "${kind}__$contextPart", contextPart) { contextsNamed(kind, it) }
        }
    }

    /** [name] is [whole] and read back as [declared] when that fits, and is read back as nothing when it does not. */
    private fun <T> assertName(name: String, whole: String, declared: T, readBack: (String) -> List<T>) {
        if (whole.length <= StorageNames.MAX_LENGTH) {
            name.assert().isEqualTo(whole)
            readBack(name).assert().describedAs(name).isEqualTo(listOf(declared))
        } else {
            assertShortened(name, readBack)
        }
        SUFFIXES.forEach { suffix ->
            val derived = StorageNames.limited(name, suffix)
            derived.assert().endsWith("__$suffix")
            val base = derived.removeSuffix("__$suffix")
            if (name.length + suffix.length + 2 <= StorageNames.MAX_LENGTH) {
                base.assert().isEqualTo(name)
            } else {
                derived.length.assert().describedAs(derived).isLessThanOrEqualTo(StorageNames.MAX_LENGTH)
                assertShortened(base, readBack)
            }
        }
    }

    /** One marker, whether [name] was cut once or is cut again from a shortened base. */
    private fun assertShortened(name: String, readBack: (String) -> List<Any?>) {
        name.length.assert().describedAs(name).isLessThanOrEqualTo(StorageNames.MAX_LENGTH)
        MARKER.findAll(name).count().assert().describedAs(name).isEqualTo(1)
        name.assert().doesNotContain("___")
        readBack(name).assert().describedAs(name).isEmpty()
    }

    /** The valid contexts and aggregates, as parts, whose whole name under [kind] is [name]: every split at a `__`. */
    private fun aggregatesNamed(kind: String, name: String): List<Pair<String, String>> {
        val rest = rest(kind, name)
        return rest.indices.filter { rest.startsWith("__", it) }
            .map { rest.take(it) to rest.drop(it + 2) }
            .filter { (context, aggregate) -> isContextPart(context) && NameRules.isAggregateName(aggregate) }
    }

    /** The valid context, as a part, whose whole name under [kind] is [name], if there is one. */
    private fun contextsNamed(kind: String, name: String): List<String> =
        listOf(rest(kind, name)).filter(::isContextPart)

    private fun rest(kind: String, name: String): String {
        name.assert().startsWith("${kind}__")
        return name.removePrefix("${kind}__")
    }

    private fun isContextPart(part: String): Boolean = CONTEXT.matches(part.replace('_', '-'))

    /** A letter, then up to 59 of [letters] and [separators], no two separators in a row. */
    private fun randomName(random: Random, letters: String, separators: String): String = buildString {
        val length = random.nextInt(1, 61)
        append(('a'..'z').random(random))
        while (length > this.length) {
            val separated = last() in separators
            append(if (!separated && random.nextInt(5) == 0) separators.random(random) else letters.random(random))
        }
    }

    private companion object {
        /** `ContextName.PATTERN`, of a module this one cannot see. */
        val CONTEXT = Regex("[a-z][a-z0-9]*(?:-[a-z0-9]+)*")
        val MARKER = Regex("__0[0-9a-f]{8}")
        val SUFFIXES = listOf(
            "pkey",
            "version_key",
            "request_key",
            "shape",
            "owner_ix",
            "space_ix",
            "due",
            "parked",
            "tenant",
        )
    }
}
