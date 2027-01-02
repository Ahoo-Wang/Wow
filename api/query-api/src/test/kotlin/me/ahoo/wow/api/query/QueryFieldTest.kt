/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)]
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

package me.ahoo.wow.api.query

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class QueryFieldTest {
    @Test
    fun `should compose absolute and relative paths`() {
        val state = QueryField("state")
        val name = QueryField("name")
        val absolute = state.append(name)

        absolute.assert().isEqualTo(QueryField("state.name"))
        name.absoluteTo(state).assert().isEqualTo(absolute)
        absolute.absoluteTo(state).assert().isSameAs(absolute)
        absolute.relativeTo(state).assert().isEqualTo(name)
        state.relativeTo(state).assert().isNull()
    }

    @Test
    fun `relativeTo returns null instead of throwing when the suffix starts with an array index segment`() {
        val items = QueryField("items")
        QueryField("items.0.sku").relativeTo(items).assert().isNull()
        QueryField("items.0").relativeTo(items).assert().isNull()
        QueryField("state.items.0.sku").relativeTo(QueryField("state.items")).assert().isNull()
        QueryField("items.0.sku").relativeTo(QueryField("items.0")).assert().isEqualTo(QueryField("sku"))
        QueryField("state.items.0.sku").relativeTo(QueryField("state")).assert().isEqualTo(QueryField("items.0.sku"))
    }

    @Test
    fun `a field should be its path whatever it is typed as, and keep its type through its paths`() {
        val typed: QueryField<Int> = QueryField.of("state.count")
        val untyped: QueryField<Any?> = QueryField("state.count")
        typed.assert().isEqualTo(untyped)
        typed.hashCode().assert().isEqualTo(untyped.hashCode())
        setOf<QueryField<*>>(typed, untyped).assert().hasSize(1)
        QueryField.isPath("state.count").assert().isTrue()
        QueryField.isPath("state.*").assert().isFalse()
        assertThrows<IllegalArgumentException> { QueryField.of<String>("state..name") }
        // A relative field keeps its type, under its parent or out of it.
        val relative: QueryField<Int>? = typed.relativeTo(QueryField("state"))
        relative.assert().isEqualTo(QueryField("count"))
        val absolute: QueryField<Int> = QueryField.of<Int>("count").absoluteTo(QueryField("state"))
        absolute.assert().isEqualTo(typed)
        typed.absoluteTo(null).assert().isSameAs(typed)
    }

    @Test
    fun `should print as its path and reject backend patterns`() {
        QueryField("state.name").toString().assert().isEqualTo("state.name")
        assertThrows<IllegalArgumentException> { QueryField("field.*") }
    }

    @Test
    fun `a segment should be exactly what a path takes after its first, as one segment`() {
        // The one rule by which the build refuses a property's name and a read takes it (#7624).
        val alphabet = listOf("a", "Z", "_", "-", "0", "9", "@", ".", " ")
        var names = listOf("")
        repeat(4) {
            names = names.flatMap { prefix -> alphabet.map { prefix + it } }
            names.forEach { name ->
                QueryField.isSegment(name).assert().describedAs(name)
                    .isEqualTo('.' !in name && QueryField.isPath("x.$name"))
            }
        }
        QueryField.isSegment("").assert().isFalse()
        QueryField.isSegment("contact.email").assert().isFalse()
    }

    @Test
    fun `should accept exactly the paths the published pattern accepts`() {
        val pattern = Regex(QueryField.PATTERN)
        val alphabet = listOf("a", "Z", "_", "-", "0", "9", "@", ".", "*", " ", "é")
        var paths = listOf("")
        repeat(5) {
            paths = paths.flatMap { prefix -> alphabet.map { prefix + it } }
            paths.forEach { path ->
                val accepted = runCatching { QueryField(path) }.isSuccess
                accepted.assert().describedAs(path).isEqualTo(pattern.matches(path))
            }
        }
    }
}
