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

package me.ahoo.wow.spi.access

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/** Round-trip and fail-closed validation tests for [AccessPredicateJson]. */
class AccessPredicateJsonTest {
    private enum class Level { LOW, HIGH }

    private fun samplePredicates(): List<AccessPredicate> = listOf(
        AccessPredicate.Allowed,
        AccessPredicate.Denied,
        AccessPredicate.Unknown,
        AccessPredicate.Comparison(AccessAttribute.OWNER, AccessOperator.EQUAL, listOf("alice")),
        AccessPredicate.Comparison(AccessAttribute.SPACE, AccessOperator.IN, listOf("s1", "s2")),
        AccessPredicate.Comparison(
            AccessAttribute.single<Any, String>("org", String::class.java),
            AccessOperator.STARTS_WITH,
            listOf("/acme/"),
        ),
        AccessPredicate.Comparison(
            AccessAttribute.single<Any, String>("department", String::class.java),
            AccessOperator.IS_NULL,
        ),
        AccessPredicate.Comparison(
            AccessAttribute.single<Any, Int>("tier", Int::class.javaObjectType),
            AccessOperator.EQUAL,
            listOf(3),
        ),
        AccessPredicate.Comparison(
            AccessAttribute.single<Any, Long>("score", Long::class.javaObjectType),
            AccessOperator.IN,
            listOf(10L, 9_000_000_000L),
        ),
        AccessPredicate.Comparison(
            AccessAttribute.single<Any, Boolean>("active", Boolean::class.javaObjectType),
            AccessOperator.EQUAL,
            listOf(true),
        ),
        AccessPredicate.Comparison(
            AccessAttribute.multiple<Any, String>("sharedWith", String::class.java),
            AccessOperator.CONTAINS,
            listOf("bob"),
        ),
        AccessPredicate.Comparison(
            AccessAttribute.multiple<Any, String>("sharedWith", String::class.java),
            AccessOperator.CONTAINS_ANY,
            listOf("bob", "carol"),
        ),
        AccessPredicate.Comparison(
            AccessAttribute.multiple<Any, String>("sharedWith", String::class.java),
            AccessOperator.IS_EMPTY,
        ),
        AccessPredicate.Not(
            AccessPredicate.Comparison(AccessAttribute.OWNER, AccessOperator.EQUAL, listOf("blocked")),
        ),
        AccessPredicate.AllOf(
            listOf(
                AccessPredicate.Comparison(AccessAttribute.OWNER, AccessOperator.EQUAL, listOf("alice")),
                AccessPredicate.Comparison(AccessAttribute.SPACE, AccessOperator.EQUAL, listOf("s1")),
            ),
        ),
        AccessPredicate.AnyOf(listOf(AccessPredicate.Allowed, AccessPredicate.Unknown)),
    )

    @Test
    fun `AccessPredicateJson round-trips every predicate shape identically`() {
        samplePredicates().forEach { predicate ->
            val node = AccessPredicateJson.toJsonNode(predicate)
            val parsed = AccessPredicateJson.fromJsonNode(node)
            parsed.assert().isEqualTo(predicate)
        }
    }

    @Test
    fun `enum comparisons serialize as string names`() {
        val levelAttr = AccessAttribute.single<Any, Level>("level", Level::class.java)
        val node = AccessPredicateJson.toJsonNode(
            AccessPredicate.Comparison(levelAttr, AccessOperator.EQUAL, listOf(Level.HIGH)),
        )
        val parsed = AccessPredicateJson.fromJsonNode(node)
        parsed.assert().isEqualTo(
            AccessPredicate.Comparison(
                AccessAttribute.single<Any, String>("level", String::class.java),
                AccessOperator.EQUAL,
                listOf("HIGH"),
            ),
        )
    }

    @Test
    fun `malformed or over-nested AccessPredicate JSON fails closed`() {
        val invalid = listOf(
            "null",
            "42",
            "{}",
            """{"type":"bogus"}""",
            """{"type":"not"}""",
            """{"type":"all-of","predicates":"bad"}""",
            """{"type":"any-of"}""",
            """{"type":"comparison","attribute":"","valueType":"string","operator":"is-null"}""",
            """{"type":"comparison","attribute":"dept","valueType":"bad","operator":"is-null"}""",
            """{"type":"comparison","attribute":"dept","valueType":"string","operator":"bad"}""",
            """{"type":"comparison","attribute":"owner","valueType":"int","operator":"equal","values":[1]}""",
            """{"type":"comparison","attribute":"space","valueType":"int","operator":"equal","values":[1]}""",
            """{"type":"comparison","attribute":"owner","valueType":"string","operator":"is-empty"}""",
            """{"type":"comparison","attribute":"dept","valueType":"string","operator":"equal","values":"not-array"}""",
            """{"type":"comparison","attribute":"dept","valueType":"string","operator":"equal","values":[123]}""",
            """{"type":"comparison","attribute":"tier","valueType":"int","operator":"equal","values":["abc"]}""",
            """{"type":"comparison","attribute":"tier","valueType":"int","operator":"equal","values":[999999999999]}""",
            """{"type":"comparison","attribute":"score","valueType":"long","operator":"equal","values":[1.5]}""",
            """{"type":"comparison","attribute":"active","valueType":"boolean","operator":"equal","values":["true"]}""",
            """{"type":"comparison","attribute":"dept","valueType":"string","operator":"equal","values":[]}""",
            """{"type":"comparison","attribute":"dept","valueType":"string","operator":"is-null","values":["x"]}""",
            """{"type":"comparison","attribute":123,"valueType":"string","operator":"is-null"}""",
            """{"type":"all-of","predicates":[123]}""",
        )
        invalid.forEach { json ->
            assertThrownBy<IllegalArgumentException> {
                AccessPredicateJson.fromJsonNode(WowJson.mapper.readTree(json))
            }
        }
        var deep = """{"type":"allowed"}"""
        repeat(70) { deep = """{"type":"not","predicate":$deep}""" }
        assertThrownBy<IllegalArgumentException> {
            AccessPredicateJson.fromJsonNode(WowJson.mapper.readTree(deep))
        }.hasMessageContaining("depth")
    }
}
