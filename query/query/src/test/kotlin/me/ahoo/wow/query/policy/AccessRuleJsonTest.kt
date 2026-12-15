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

package me.ahoo.wow.query.policy

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessAttributes
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.access.AccessValue
import me.ahoo.wow.api.access.AccessValueType
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/** Canonical JSON codec and SHA-256 digest of [AccessRule]. */
class AccessRuleJsonTest {
    class DocumentState

    @Suppress("PropertyName", "VariableNaming")
    private object DocAccess : AccessAttributes<DocumentState>() {
        val DEPARTMENT: AccessAttribute.Single<DocumentState, String> =
            AccessAttribute.single("department", String::class.java)
    }

    private fun sampleRules(): List<AccessRule> = listOf(
        AccessRule.Allow,
        AccessRule.Deny,
        AccessRule.OwnerAndSpace,
        AccessRule.HasRole("auditor"),
        AccessRule.HasRole("role\"with\\special\n\t\r\b\u000C\u0001chars"),
        AccessRule.Comparison("owner", AccessValueType.STRING, AccessOperator.EQUAL, AccessValue.CallerOwner),
        AccessRule.Comparison("space", AccessValueType.STRING, AccessOperator.EQUAL, AccessValue.CallerSpace),
        AccessRule.Comparison("owner", AccessValueType.STRING, AccessOperator.EQUAL, AccessValue.CallerSubject),
        AccessRule.Comparison("tenant", AccessValueType.STRING, AccessOperator.EQUAL, AccessValue.CallerTenant),
        AccessRule.Comparison("app", AccessValueType.STRING, AccessOperator.EQUAL, AccessValue.CallerApp),
        AccessRule.Comparison(
            "org",
            AccessValueType.STRING,
            AccessOperator.STARTS_WITH,
            AccessValue.CallerClaim("org")
        ),
        AccessRule.Comparison(
            "department",
            AccessValueType.STRING,
            AccessOperator.IN,
            AccessValue.CallerClaims("departments")
        ),
        AccessRule.Comparison(
            "department",
            AccessValueType.STRING,
            AccessOperator.EQUAL,
            AccessValue.Literal("sales")
        ),
        AccessRule.Comparison("tier", AccessValueType.INT, AccessOperator.EQUAL, AccessValue.Literal(3)),
        AccessRule.Comparison(
            "score",
            AccessValueType.LONG,
            AccessOperator.IN,
            AccessValue.Literals(listOf(1L, 9_000_000_000L))
        ),
        AccessRule.Comparison("active", AccessValueType.BOOLEAN, AccessOperator.EQUAL, AccessValue.Literal(true)),
        AccessRule.Comparison("department", AccessValueType.STRING, AccessOperator.IS_NULL),
        AccessRule.Comparison(
            "sharedWith",
            AccessValueType.STRING,
            AccessOperator.CONTAINS,
            AccessValue.CallerSubject
        ),
        AccessRule.Comparison(
            "sharedWith",
            AccessValueType.STRING,
            AccessOperator.CONTAINS_ANY,
            AccessValue.Literals(listOf("a", "b"))
        ),
        AccessRule.Comparison("sharedWith", AccessValueType.STRING, AccessOperator.IS_EMPTY),
        AccessRule.Not(AccessRule.HasRole("blocked")),
        AccessRule.AllOf(listOf(AccessRule.OwnerAndSpace, AccessRule.HasRole("reader"))),
        AccessRule.AnyOf(listOf(AccessRule.Allow, AccessRule.Deny)),
    )

    @Test
    fun `canonical JSON round-trips every AccessRule and AccessValue variant deterministically`() {
        sampleRules().forEach { rule ->
            val canonical = AccessRuleJson.toCanonicalJson(rule)
            val parsed = AccessRuleJson.fromJson(canonical)
            parsed.assert().isEqualTo(rule)
            AccessRuleJson.toCanonicalJson(parsed).assert().isEqualTo(canonical)
            AccessRuleJson.digest(parsed).assert().isEqualTo(AccessRuleJson.digest(rule))

            val node = AccessRuleJson.toJsonNode(rule)
            AccessRuleJson.fromJsonNode(node).assert().isEqualTo(rule)
        }
    }

    @Test
    fun `non-canonical JSON with reordered keys and whitespace yields identical rule and digest`() {
        val pretty = """
            {
              "type": "comparison",
              "valueType": "string",
              "operator": "in",
              "attribute": "department",
              "value": {
                "type": "caller-claims",
                "name": "departments"
              }
            }
        """.trimIndent()
        val parsed = AccessRuleJson.fromJson(pretty)
        val expected = AccessRule.Comparison(
            "department",
            AccessValueType.STRING,
            AccessOperator.IN,
            AccessValue.CallerClaims("departments"),
        )
        parsed.assert().isEqualTo(expected)
        AccessRuleJson.digest(parsed).assert().isEqualTo(AccessRuleJson.digest(expected))
        AccessRuleJson.toCanonicalJson(parsed).assert().isEqualTo(
            """{"attribute":"department","operator":"in","type":"comparison","value":{"name":"departments","type":"caller-claims"},"valueType":"string"}""",
        )
    }

    @Test
    fun `policy digest and canonical policy JSON align between AccessPolicy and AccessRuleJson`() {
        val declarative = accessPolicy<DocumentState> {
            read(DocAccess.DEPARTMENT eq callerClaim("dept"))
            write(denyAll())
        }
        val delegated = accessPolicy<DocumentState> {
            read { allowAll() }
            write { denyAll() }
        }

        val canonicalPolicy = AccessRuleJson.toCanonicalPolicyJson(declarative)
        canonicalPolicy.assert().isNotNull()
        canonicalPolicy.assert().isEqualTo(
            AccessRuleJson.toCanonicalPolicyJson(declarative.readRule!!, declarative.writeRule!!),
        )
        AccessRuleJson.digest(declarative).assert().isEqualTo(declarative.policyDigest)
        AccessRuleJson.digest(declarative.readRule!!, declarative.writeRule!!).assert()
            .isEqualTo(declarative.policyDigest)

        AccessRuleJson.toCanonicalPolicyJson(delegated).assert().isNull()
        AccessRuleJson.digest(delegated).assert().isNull()
    }

    @Test
    fun `invalid or malformed JSON fails closed with IllegalArgumentException`() {
        val badInputs = listOf(
            "",
            "{invalid",
            "null",
            "[]",
            "{}",
            """{"type":"unknown-rule"}""",
            """{"type":"has-role"}""",
            """{"type":"has-role","role":123}""",
            """{"type":"not"}""",
            """{"type":"all-of","rules":"not-array"}""",
            """{"type":"any-of"}""",
            """{"type":"comparison","attribute":"dept","valueType":"unknown","operator":"is-null"}""",
            """{"type":"comparison","attribute":"dept","valueType":"string","operator":"unknown"}""",
            """{"type":"comparison","attribute":"dept","valueType":"string","operator":"equal","value":{"type":"unknown"}}""",
            """{"type":"comparison","attribute":"dept","valueType":"string","operator":"equal","value":{"type":"caller-claim"}}""",
            """{"type":"comparison","attribute":"dept","valueType":"string","operator":"in","value":{"type":"caller-claims"}}""",
            """{"type":"comparison","attribute":"tier","valueType":"int","operator":"equal","value":{"type":"literal","value":"abc"}}""",
            """{"type":"comparison","attribute":"tier","valueType":"int","operator":"equal","value":{"type":"literal","value":999999999999}}""",
            """{"type":"comparison","attribute":"score","valueType":"long","operator":"equal","value":{"type":"literal","value":1.5}}""",
            """{"type":"comparison","attribute":"active","valueType":"boolean","operator":"equal","value":{"type":"literal","value":"true"}}""",
            """{"type":"comparison","attribute":"dept","valueType":"string","operator":"in","value":{"type":"literals","values":"not-array"}}""",
            """{"type":"comparison","attribute":"dept","valueType":"string","operator":"is-null","value":{"type":"literal","value":"x"}}""",
            """{"type":"comparison","attribute":"dept","valueType":"string","operator":"equal"}""",
        )
        badInputs.forEach { bad ->
            assertThrownBy<IllegalArgumentException> { AccessRuleJson.fromJson(bad) }
        }

        // Deeply nested JSON is rejected instead of overflowing the stack.
        var nested = """{"type":"allow"}"""
        repeat(70) { nested = """{"type":"not","rule":$nested}""" }
        assertThrownBy<IllegalArgumentException> { AccessRuleJson.fromJson(nested) }
            .hasMessageContaining("depth")

        // Non-object JsonNode rejected cleanly.
        assertThrownBy<IllegalArgumentException> {
            AccessRuleJson.fromJsonNode(WowJson.mapper.readTree("42"))
        }
    }
}
