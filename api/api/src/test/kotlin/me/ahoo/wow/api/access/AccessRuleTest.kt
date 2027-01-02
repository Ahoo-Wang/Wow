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

package me.ahoo.wow.api.access

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.access.AccessPredicate.AllOf
import me.ahoo.wow.api.access.AccessPredicate.Allowed
import me.ahoo.wow.api.access.AccessPredicate.AnyOf
import me.ahoo.wow.api.access.AccessPredicate.Comparison
import me.ahoo.wow.api.access.AccessPredicate.Denied
import me.ahoo.wow.api.access.AccessPredicate.Not
import me.ahoo.wow.api.access.AccessPredicate.Unknown
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import org.junit.jupiter.api.Test

/** Declarative [AccessRule] IR and [AccessPolicyBuilder] non-closure DSL. */
class AccessRuleTest {
    enum class Level { LOW, HIGH }

    class DocumentState

    @Suppress("PropertyName", "VariableNaming")
    private object DocumentStateAccess : AccessAttributes<DocumentState>() {
        val DEPARTMENT: AccessAttribute.Single<DocumentState, String> =
            AccessAttribute.single("department", String::class.java)
        val ORG: AccessAttribute.Single<DocumentState, String> =
            AccessAttribute.single("org", String::class.java)
        val TENANT_TAG: AccessAttribute.Single<DocumentState, String> =
            AccessAttribute.single("tenantTag", String::class.java)
        val APP: AccessAttribute.Single<DocumentState, String> =
            AccessAttribute.single("app", String::class.java)
        val TIER: AccessAttribute.Single<DocumentState, Int> =
            AccessAttribute.single("tier", Int::class.javaObjectType)
        val SCORE: AccessAttribute.Single<DocumentState, Long> =
            AccessAttribute.single("score", Long::class.javaObjectType)
        val PUBLIC: AccessAttribute.Single<DocumentState, Boolean> =
            AccessAttribute.single("isPublic", Boolean::class.javaObjectType)
        val LEVEL: AccessAttribute.Single<DocumentState, Level> =
            AccessAttribute.single("level", Level::class.java)
        val SHARED_WITH: AccessAttribute.Multiple<DocumentState, String> =
            AccessAttribute.multiple("sharedWith", String::class.java)
        val TIERS: AccessAttribute.Multiple<DocumentState, Int> =
            AccessAttribute.multiple("tiers", Int::class.javaObjectType)
    }

    private val bob = Caller.of(
        tenantId = "t-1",
        scope = Scope(ownerId = "bob", spaceId = "s-1"),
        subject = "bob",
        attributes = mapOf(
            "departments" to listOf("sales", "hr", "sales"),
            "org" to listOf("/acme/sales"),
            "groups" to listOf("g1", "g2"),
            Caller.APP to listOf("crm"),
        ),
        roles = listOf("auditor"),
    )

    @Test
    fun `declarative policy exports read rule IR and evaluates identically to closure`() {
        val declarative = accessPolicy<DocumentState> {
            read(
                anyOf(
                    DocumentStateAccess.DEPARTMENT isIn callerClaims("departments"),
                    DocumentStateAccess.SHARED_WITH contains callerSubject(),
                    DocumentStateAccess.ORG startsWith callerClaim("org"),
                    callerHasRole("auditor"),
                ),
            )
            write(DocumentStateAccess.DEPARTMENT isIn callerClaims("departments"))
        }
        val closure = accessPolicy<DocumentState> {
            read { caller ->
                anyOf(
                    DocumentStateAccess.DEPARTMENT isIn caller.claims("departments"),
                    DocumentStateAccess.SHARED_WITH contains caller.subject,
                    DocumentStateAccess.ORG startsWith caller.claim("org"),
                    allowIf(caller.hasRole("auditor")),
                )
            }
            write { caller -> DocumentStateAccess.DEPARTMENT isIn caller.claims("departments") }
        }

        declarative.readRule.assert().isNotNull()
        closure.readRule.assert().isNull()

        listOf(bob, Caller.ANONYMOUS, Caller.of(subject = "carol", attributes = mapOf("departments" to emptyList())))
            .forEach { caller ->
                Ownership.entries.forEach { ownership ->
                    declarative.read(caller, ownership).assert().isEqualTo(closure.read(caller, ownership))
                    declarative.write(caller, ownership).assert().isEqualTo(closure.write(caller, ownership))
                }
            }
    }

    /** An identity provider that sends `""` for a claim says it has no value: it compares as none, not as `""`. */
    @Test
    fun `a blank claim value is no value, by a rule and by a closure alike`() {
        val declarative = accessPolicy<DocumentState> {
            read(DocumentStateAccess.ORG startsWith callerClaim("org"))
            write(DocumentStateAccess.DEPARTMENT isIn callerClaims("departments"))
        }
        val closure = accessPolicy<DocumentState> {
            read { caller -> DocumentStateAccess.ORG startsWith caller.claim("org") }
            write { caller -> DocumentStateAccess.DEPARTMENT isIn caller.claims("departments") }
        }
        val equal = accessPolicy<DocumentState> {
            read(DocumentStateAccess.ORG eq callerClaim("org"))
            write { caller -> DocumentStateAccess.ORG eq caller.claim("org") }
        }
        val negated = accessPolicy<DocumentState> {
            read(not(DocumentStateAccess.DEPARTMENT isIn callerClaims("departments")))
            write { caller -> not(DocumentStateAccess.SHARED_WITH containsAny caller.claims("departments")) }
        }
        // Each row: the values a caller's claim holds, and the ones a policy compares.
        listOf(
            emptyList<String>() to emptyList(),
            listOf("") to emptyList(),
            listOf(" ", "\t") to emptyList(),
            listOf("", "/acme") to listOf("/acme"),
            listOf("/acme", "", "/zeta") to listOf("/acme", "/zeta"),
        ).forEach { (held, compared) ->
            val caller = Caller.of(subject = "u-1", attributes = mapOf("org" to held, "departments" to held))
            fun of(attribute: AccessAttribute<*, *>, operator: AccessOperator, values: List<String>) =
                if (values.isEmpty()) Unknown else Comparison(attribute, operator, values)
            val prefix = of(DocumentStateAccess.ORG, AccessOperator.STARTS_WITH, compared.take(1))
            val same = of(DocumentStateAccess.ORG, AccessOperator.EQUAL, compared.take(1))
            val among = of(DocumentStateAccess.DEPARTMENT, AccessOperator.IN, compared)
            listOf(declarative, closure).forEach { policy ->
                policy.read(caller, Ownership.OWNER).assert().describedAs("$held").isEqualTo(prefix)
                policy.write(caller, Ownership.OWNER).assert().describedAs("$held").isEqualTo(among)
            }
            val shared = of(DocumentStateAccess.SHARED_WITH, AccessOperator.CONTAINS_ANY, compared)
            negated.read(caller, Ownership.OWNER).assert().describedAs("$held").isEqualTo(Not(among))
            negated.write(caller, Ownership.OWNER).assert().describedAs("$held").isEqualTo(Not(shared))
            equal.read(caller, Ownership.OWNER).assert().describedAs("$held").isEqualTo(same)
            equal.write(caller, Ownership.OWNER).assert().describedAs("$held").isEqualTo(same)
        }
    }

    @Test
    fun `a rule decides neither way by a role of a caller whose roles are unknown, and the rest of it still decides`() {
        val vouched = Caller.of(
            subject = "alice",
            scope = Scope("alice"),
            attributes = mapOf("dept" to listOf("sales")),
            roles = null,
        )
        val known = vouched.copyWith(roles = emptyList())
        val hasRole = AccessRule.HasRole("auditor")
        evaluateAccessRule(hasRole, vouched).assert().isEqualTo(Unknown)
        evaluateAccessRule(AccessRule.Not(hasRole), vouched).assert().isEqualTo(Not(Unknown))
        evaluateAccessRule(hasRole, known).assert().isEqualTo(Denied)
        evaluateAccessRule(hasRole, Caller.of(roles = listOf("auditor"))).assert().isEqualTo(Allowed)

        val own: (AccessAttribute<*, *>) -> Any? = { if (it == AccessAttribute.OWNER) "alice" else null }
        val others: (AccessAttribute<*, *>) -> Any? = { if (it == AccessAttribute.OWNER) "bob" else null }
        val anyOf = accessPolicy<DocumentState> { readWrite(anyOf(ownerAndSpace(), callerHasRole("auditor"))) }
        val negated = accessPolicy<DocumentState> {
            readWrite(anyOf(ownerAndSpace(), not(callerHasRole("suspended"))))
        }
        val required = accessPolicy<DocumentState> {
            readWrite(allOf(ownerAndSpace(), not(callerHasRole("suspended"))))
        }

        /** Whether [policy] lets [caller] read, and change, an aggregate of the values [of]. */
        fun decided(policy: AccessPolicy<DocumentState>, caller: Caller, of: (AccessAttribute<*, *>) -> Any?) = listOf(
            policy.read(caller, Ownership.OWNER).allows(of),
            policy.write(caller, Ownership.OWNER).allows(of),
        )
        decided(anyOf, vouched, own).assert().containsExactly(true, true)
        decided(anyOf, vouched, others).assert().containsExactly(false, false)
        decided(negated, vouched, own).assert().containsExactly(true, true)
        decided(negated, vouched, others).assert().containsExactly(false, false)
        decided(required, vouched, own).assert().containsExactly(false, false)
        // The same caller with its roles known: it holds none of them.
        decided(negated, known, others).assert().containsExactly(true, true)
        decided(required, known, own).assert().containsExactly(true, true)
    }

    @Test
    fun `a policy holds the attributes its rules compare, typed, and a closure's holds none`() {
        val policy = accessPolicy<DocumentState> {
            read(anyOf(DocumentStateAccess.LEVEL eq Level.HIGH, DocumentStateAccess.OWNER eq callerSubject()))
            write(DocumentStateAccess.SHARED_WITH contains callerSubject())
        }
        policy.attributes.assert().isEqualTo(
            mapOf(
                "level" to DocumentStateAccess.LEVEL,
                "owner" to DocumentStateAccess.OWNER,
                "sharedWith" to DocumentStateAccess.SHARED_WITH,
            ),
        )
        accessPolicy<DocumentState> { readWrite { allowAll() } }.attributes.assert().isEmpty()
    }

    @Test
    fun `mixed declarative and closure policy exposes readRule only when read is declarative`() {
        val mixedRead = accessPolicy<DocumentState> {
            read(DocumentStateAccess.DEPARTMENT eq callerClaim("dept"))
            write { denyAll() }
        }
        mixedRead.readRule.assert().isNotNull()
        mixedRead.write(bob, Ownership.OWNER).assert().isEqualTo(Denied)

        val mixedWrite = accessPolicy<DocumentState> {
            read { allowAll() }
            write(denyAll())
        }
        mixedWrite.readRule.assert().isNull()
        mixedWrite.read(bob, Ownership.OWNER).assert().isEqualTo(Allowed)
        mixedWrite.write(bob, Ownership.OWNER).assert().isEqualTo(Denied)
    }

    @Test
    fun `declarative builder supports every caller value, literal type, operator and combinator`() {
        val policy = accessPolicy<DocumentState> {
            readWrite(
                allOf(
                    DocumentStateAccess.OWNER eq callerOwner(),
                    DocumentStateAccess.SPACE eq callerSpace(),
                    DocumentStateAccess.TENANT_TAG eq callerTenant(),
                    DocumentStateAccess.APP eq callerApp(),
                    DocumentStateAccess.DEPARTMENT eq "sales",
                    DocumentStateAccess.DEPARTMENT isIn listOf("sales", "hr", "sales"),
                    DocumentStateAccess.ORG startsWith "/acme",
                    DocumentStateAccess.DEPARTMENT.isNull(),
                    DocumentStateAccess.SHARED_WITH contains "bob",
                    DocumentStateAccess.SHARED_WITH containsAny callerClaims("groups"),
                    DocumentStateAccess.SHARED_WITH containsAny listOf("a", "b", "a"),
                    DocumentStateAccess.SHARED_WITH.isEmpty(),
                    DocumentStateAccess.TIER eq 3,
                    DocumentStateAccess.SCORE eq 100L,
                    DocumentStateAccess.PUBLIC eq true,
                    DocumentStateAccess.LEVEL eq Level.HIGH,
                    DocumentStateAccess.TIERS contains 2,
                    not(DocumentStateAccess.DEPARTMENT eq callerClaim("blocked")),
                    ownerAndSpace(),
                    allowAll(),
                    denyAll(),
                ),
            )
        }

        policy.readRule.assert().isNotNull()
        val predicate = policy.read(bob, Ownership.OWNER) as AllOf
        policy.write(bob, Ownership.OWNER).assert().isEqualTo(predicate)
        predicate.predicates.assert().containsExactly(
            Comparison(AccessAttribute.OWNER, AccessOperator.EQUAL, listOf("bob")),
            Comparison(AccessAttribute.SPACE, AccessOperator.EQUAL, listOf("s-1")),
            Comparison(DocumentStateAccess.TENANT_TAG, AccessOperator.EQUAL, listOf("t-1")),
            Comparison(DocumentStateAccess.APP, AccessOperator.EQUAL, listOf("crm")),
            Comparison(DocumentStateAccess.DEPARTMENT, AccessOperator.EQUAL, listOf("sales")),
            Comparison(DocumentStateAccess.DEPARTMENT, AccessOperator.IN, listOf("sales", "hr")),
            Comparison(DocumentStateAccess.ORG, AccessOperator.STARTS_WITH, listOf("/acme")),
            Comparison(DocumentStateAccess.DEPARTMENT, AccessOperator.IS_NULL),
            Comparison(DocumentStateAccess.SHARED_WITH, AccessOperator.CONTAINS, listOf("bob")),
            Comparison(DocumentStateAccess.SHARED_WITH, AccessOperator.CONTAINS_ANY, listOf("g1", "g2")),
            Comparison(DocumentStateAccess.SHARED_WITH, AccessOperator.CONTAINS_ANY, listOf("a", "b")),
            Comparison(DocumentStateAccess.SHARED_WITH, AccessOperator.IS_EMPTY),
            Comparison(DocumentStateAccess.TIER, AccessOperator.EQUAL, listOf(3)),
            Comparison(DocumentStateAccess.SCORE, AccessOperator.EQUAL, listOf(100L)),
            Comparison(DocumentStateAccess.PUBLIC, AccessOperator.EQUAL, listOf(true)),
            Comparison(DocumentStateAccess.LEVEL, AccessOperator.EQUAL, listOf(Level.HIGH)),
            Comparison(DocumentStateAccess.TIERS, AccessOperator.CONTAINS, listOf(2)),
            Not(Unknown),
            ScopeAccess.of(bob, Ownership.OWNER),
            Allowed,
            Denied,
        )
    }

    @Test
    fun `declarative enum rule preserves enum constant locally and ownerAndSpace honors Ownership`() {
        val levelOnly = accessPolicy<DocumentState> {
            readWrite(DocumentStateAccess.LEVEL eq Level.HIGH)
        }
        levelOnly.read(bob, Ownership.OWNER).allows { Level.HIGH }.assert().isTrue()
        levelOnly.read(bob, Ownership.OWNER).allows { Level.LOW }.assert().isFalse()

        val scoped = accessPolicy<DocumentState> { readWrite(ownerAndSpace()) }
        val owner = Comparison(AccessAttribute.OWNER, AccessOperator.EQUAL, listOf("bob"))
        val space = Comparison(AccessAttribute.SPACE, AccessOperator.EQUAL, listOf("s-1"))
        scoped.read(bob, Ownership.TENANT).assert().isEqualTo(space)
        scoped.read(bob, Ownership.OWNER).assert().isEqualTo(AllOf(listOf(owner, space)))
        // The declared rule asks the caller too: one with no owner reaches its whole tenant when it is stated.
        scoped.read(Caller.of(subject = "guest"), Ownership.OWNER).assert()
            .isEqualTo(Comparison(AccessAttribute.OWNER, AccessOperator.IS_NULL))
        scoped.read(Caller.of(subject = "clerk", tenantLevel = true), Ownership.OWNER).assert().isEqualTo(Allowed)
    }

    @Test
    fun `duplicate declarative and closure predicates are refused`() {
        assertThrownBy<IllegalArgumentException> {
            accessPolicy<DocumentState> {
                read(allowAll())
                read { allowAll() }
                write(denyAll())
            }
        }.hasMessageContaining("two read predicates")
        assertThrownBy<IllegalArgumentException> {
            accessPolicy<DocumentState> {
                read { allowAll() }
                read(allowAll())
                write(denyAll())
            }
        }.hasMessageContaining("two read predicates")
        assertThrownBy<IllegalArgumentException> {
            accessPolicy<DocumentState> {
                read(allowAll())
                write(denyAll())
                write { denyAll() }
            }
        }.hasMessageContaining("two write predicates")
    }

    @Test
    fun `canonical read rule digest is deterministic and changes when rule changes`() {
        val first = accessPolicy<DocumentState> {
            read(DocumentStateAccess.DEPARTMENT eq callerClaim("dept"))
            write(denyAll())
        }
        val second = accessPolicy<DocumentState> {
            read(DocumentStateAccess.DEPARTMENT eq callerClaim("dept"))
            write(allowAll())
        }
        val differentRead = accessPolicy<DocumentState> {
            read(DocumentStateAccess.DEPARTMENT eq callerClaim("other"))
            write(denyAll())
        }
        val firstDigest = sha256Hex(canonicalAccessRuleJson(first.readRule!!))
        firstDigest.length.assert().isEqualTo(64)
        firstDigest.assert().isEqualTo(sha256Hex(canonicalAccessRuleJson(second.readRule!!)))
        firstDigest.assert().isNotEqualTo(sha256Hex(canonicalAccessRuleJson(differentRead.readRule!!)))
    }

    @Test
    fun `canonical JSON and SHA-256 digests match golden byte-identical vectors`() {
        sha256Hex("").assert().isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
        val tricky = "a\"b\\c\b\u000C\n\r\t\u0000\u0001\u000B\u000E\u000F" +
            "\u001A\u001B\u001C\u001D\u001E\u001F\\u001F\\\u001F中文😀"
        val json = canonicalAccessRuleJson(goldenComplexRule(tricky))
        val expectedTricky = """a\"b\\c\b\f\n\r\t\u0000\u0001\u000b\u000e\u000f""" +
            """\u001a\u001b\u001c\u001d\u001e\u001f\\u001F\\\u001f中文😀"""
        val expectedJson =
            """{"rules":[{"type":"allow"},{"type":"deny"},{"type":"owner-and-space"},""" +
                """{"role":"$expectedTricky","type":"has-role"},""" +
                """{"rule":{"rules":[""" +
                """{"attribute":"owner","operator":"equal","type":"comparison","value":{"type":"caller-owner"},"valueType":"string"},""" +
                """{"attribute":"space","operator":"equal","type":"comparison","value":{"type":"caller-space"},"valueType":"string"},""" +
                """{"attribute":"sub","operator":"equal","type":"comparison","value":{"type":"caller-subject"},"valueType":"string"},""" +
                """{"attribute":"ten","operator":"equal","type":"comparison","value":{"type":"caller-tenant"},"valueType":"string"},""" +
                """{"attribute":"app","operator":"equal","type":"comparison","value":{"type":"caller-app"},"valueType":"string"},""" +
                """{"attribute":"org","operator":"starts-with","type":"comparison","value":{"name":"org","type":"caller-claim"},"valueType":"string"},""" +
                """{"attribute":"dept","operator":"in","type":"comparison","value":{"name":"depts","type":"caller-claims"},"valueType":"string"},""" +
                """{"attribute":"note","operator":"equal","type":"comparison","value":{"type":"literal","value":"$expectedTricky"},"valueType":"string"},""" +
                """{"attribute":"tier","operator":"equal","type":"comparison","value":{"type":"literal","value":3},"valueType":"int"},""" +
                """{"attribute":"score","operator":"in","type":"comparison","value":{"type":"literals","values":[1,9000000000]},"valueType":"long"},""" +
                """{"attribute":"pub","operator":"equal","type":"comparison","value":{"type":"literal","value":false},"valueType":"boolean"},""" +
                """{"attribute":"dept","operator":"is-null","type":"comparison","valueType":"string"},""" +
                """{"attribute":"tags","operator":"contains","type":"comparison","value":{"type":"literal","value":"v"},"valueType":"string"},""" +
                """{"attribute":"tags","operator":"contains-any","type":"comparison","value":{"type":"literals","values":["x","y"]},"valueType":"string"},""" +
                """{"attribute":"tags","operator":"is-empty","type":"comparison","valueType":"string"}""" +
                """],"type":"any-of"},"type":"not"}],"type":"all-of"}"""
        json.assert().isEqualTo(expectedJson)
        sha256Hex(json).assert().isEqualTo("d54eae8b3882d3b80067606749a6c652a316d2bd8f998ba89dff59ec3b982d37")
    }

    private fun goldenComplexRule(tricky: String): AccessRule {
        val str = AccessValueType.STRING
        fun cmp(attr: String, type: AccessValueType, op: AccessOperator, value: AccessValue? = null) =
            AccessRule.Comparison.of(attr, type, op, value)
        val comparisons = listOf(
            cmp("owner", str, AccessOperator.EQUAL, AccessValue.CallerOwner),
            cmp("space", str, AccessOperator.EQUAL, AccessValue.CallerSpace),
            cmp("sub", str, AccessOperator.EQUAL, AccessValue.CallerSubject),
            cmp("ten", str, AccessOperator.EQUAL, AccessValue.CallerTenant),
            cmp("app", str, AccessOperator.EQUAL, AccessValue.CallerApp),
            cmp("org", str, AccessOperator.STARTS_WITH, AccessValue.CallerClaim.of("org")),
            cmp("dept", str, AccessOperator.IN, AccessValue.CallerClaims.of("depts")),
            cmp("note", str, AccessOperator.EQUAL, AccessValue.Literal.of(tricky)),
            cmp("tier", AccessValueType.INT, AccessOperator.EQUAL, AccessValue.Literal.of(3)),
            cmp("score", AccessValueType.LONG, AccessOperator.IN, AccessValue.Literals.of(listOf(1L, 9_000_000_000L))),
            cmp("pub", AccessValueType.BOOLEAN, AccessOperator.EQUAL, AccessValue.Literal.of(false)),
            cmp("dept", str, AccessOperator.IS_NULL),
            cmp("tags", str, AccessOperator.CONTAINS, AccessValue.Literal.of("v")),
            cmp("tags", str, AccessOperator.CONTAINS_ANY, AccessValue.Literals.of(listOf("x", "y"))),
            cmp("tags", str, AccessOperator.IS_EMPTY),
        )
        return AccessRule.AllOf.of(
            listOf(
                AccessRule.Allow,
                AccessRule.Deny,
                AccessRule.OwnerAndSpace,
                AccessRule.HasRole.of(tricky),
                AccessRule.Not.of(AccessRule.AnyOf.of(comparisons)),
            ),
        )
    }

    @Test
    fun `AccessRule and AccessValue enforce structural invariants`() {
        assertThrownBy<IllegalArgumentException> { AccessRule.HasRole(" ") }
        assertThrownBy<IllegalArgumentException> { AccessValue.CallerClaim("") }
        assertThrownBy<IllegalArgumentException> { AccessValue.CallerClaims("  ") }
        assertThrownBy<IllegalArgumentException> { AccessValue.Literal(3.14) }
        assertThrownBy<IllegalArgumentException> { AccessValue.Literals(listOf("ok", 3.14)) }
        assertThrownBy<IllegalArgumentException> {
            AccessRule.Comparison("", AccessValueType.STRING, AccessOperator.IS_NULL)
        }
        assertThrownBy<IllegalArgumentException> {
            AccessRule.Comparison("owner", AccessValueType.INT, AccessOperator.EQUAL, AccessValue.Literal(1))
        }
        assertThrownBy<IllegalArgumentException> {
            AccessRule.Comparison("owner", AccessValueType.STRING, AccessOperator.IS_EMPTY)
        }
        assertThrownBy<IllegalArgumentException> {
            AccessRule.Comparison("tier", AccessValueType.INT, AccessOperator.STARTS_WITH, AccessValue.Literal("a"))
        }
        assertThrownBy<IllegalArgumentException> {
            AccessRule.Comparison("dept", AccessValueType.STRING, AccessOperator.IS_NULL, AccessValue.Literal("x"))
        }
        assertThrownBy<IllegalArgumentException> {
            AccessRule.Comparison("dept", AccessValueType.STRING, AccessOperator.EQUAL, null)
        }
        assertThrownBy<IllegalArgumentException> {
            AccessRule.Comparison("dept", AccessValueType.STRING, AccessOperator.EQUAL, AccessValue.CallerClaims("d"))
        }
        assertThrownBy<IllegalArgumentException> {
            AccessRule.Comparison("dept", AccessValueType.STRING, AccessOperator.IN, AccessValue.CallerClaim("d"))
        }
        assertThrownBy<IllegalArgumentException> {
            AccessRule.Comparison("tier", AccessValueType.INT, AccessOperator.EQUAL, AccessValue.Literal("not-int"))
        }
        assertThrownBy<IllegalArgumentException> {
            AccessRule.Comparison(
                "tier",
                AccessValueType.INT,
                AccessOperator.IN,
                AccessValue.Literals(listOf(1, "bad")),
            )
        }
    }

    @Test
    fun `AccessRule and AccessValue preserve value semantics and defensive copies`() {
        val claim = AccessValue.CallerClaim.of("dept")
        claim.assert().isEqualTo(AccessValue.CallerClaim.of("dept")).isNotEqualTo(AccessValue.CallerClaim.of("org"))
        claim.hashCode().assert().isEqualTo(AccessValue.CallerClaim.of("dept").hashCode())
        claim.toString().assert().isNotBlank()

        val claims = AccessValue.CallerClaims.of("depts")
        claims.assert().isEqualTo(AccessValue.CallerClaims.of("depts"))
            .isNotEqualTo(AccessValue.CallerClaims.of("other"))
        claims.hashCode().assert().isEqualTo(AccessValue.CallerClaims.of("depts").hashCode())
        claims.toString().assert().isNotBlank()

        val lit = AccessValue.Literal.of("sales")
        lit.assert().isEqualTo(AccessValue.Literal.of("sales")).isNotEqualTo(AccessValue.Literal.of("hr"))
        lit.hashCode().assert().isEqualTo(AccessValue.Literal.of("sales").hashCode())
        lit.toString().assert().isNotBlank()

        val mutableValues = mutableListOf<Any>("a", "b")
        val lits = AccessValue.Literals.of(mutableValues)
        mutableValues.add("c")
        lits.values.assert().containsExactly("a", "b")
        lits.assert().isEqualTo(AccessValue.Literals.of(listOf("a", "b")))
        lits.hashCode().assert().isEqualTo(AccessValue.Literals.of(listOf("a", "b")).hashCode())
        lits.toString().assert().isNotBlank()

        val role = AccessRule.HasRole.of("auditor")
        role.assert().isEqualTo(AccessRule.HasRole.of("auditor")).isNotEqualTo(AccessRule.HasRole.of("admin"))
        role.hashCode().assert().isEqualTo(AccessRule.HasRole.of("auditor").hashCode())
        role.toString().assert().isNotBlank()

        val cmp = AccessRule.Comparison.of("dept", AccessValueType.STRING, AccessOperator.EQUAL, claim)
        val sameCmp = AccessRule.Comparison.of("dept", AccessValueType.STRING, AccessOperator.EQUAL, claim)
        cmp.assert().isEqualTo(sameCmp)
        cmp.hashCode().assert().isEqualTo(sameCmp.hashCode())
        cmp.toString().assert().isNotBlank()
        AccessRule.Comparison.of("dept", AccessValueType.STRING, AccessOperator.IS_NULL)
            .toString().assert().isNotBlank()

        val notRule = AccessRule.Not.of(cmp)
        notRule.assert().isEqualTo(AccessRule.Not.of(cmp)).isNotEqualTo(AccessRule.Not.of(AccessRule.Allow))
        notRule.hashCode().assert().isEqualTo(AccessRule.Not.of(cmp).hashCode())
        notRule.toString().assert().isNotBlank()

        val mutableRules = mutableListOf<AccessRule>(cmp)
        val all = AccessRule.AllOf.of(mutableRules)
        val any = AccessRule.AnyOf.of(mutableRules)
        mutableRules.add(AccessRule.Allow)
        all.rules.assert().containsExactly(cmp)
        any.rules.assert().containsExactly(cmp)
        all.assert().isEqualTo(AccessRule.AllOf.of(listOf(cmp)))
        any.assert().isEqualTo(AccessRule.AnyOf.of(listOf(cmp)))
        all.hashCode().assert().isEqualTo(AccessRule.AllOf.of(listOf(cmp)).hashCode())
        any.hashCode().assert().isEqualTo(AccessRule.AnyOf.of(listOf(cmp)).hashCode())
        all.toString().assert().isNotBlank()
        any.toString().assert().isNotBlank()
    }

    @Test
    fun `AccessRule singletons and AccessPredicate factories preserve text and defensive copies`() {
        listOf(
            AccessRule.Allow,
            AccessRule.Deny,
            AccessRule.OwnerAndSpace,
            AccessValue.CallerSubject,
            AccessValue.CallerTenant,
            AccessValue.CallerOwner,
            AccessValue.CallerSpace,
            AccessValue.CallerApp,
        ).forEach { it.toString().assert().isNotBlank() }

        val mutableValues = mutableListOf<Any>("sales", "hr")
        val cmp = Comparison.of(DocumentStateAccess.DEPARTMENT, AccessOperator.IN, mutableValues)
        mutableValues.add("ops")
        cmp.values.assert().containsExactly("sales", "hr")
        Comparison.of(DocumentStateAccess.DEPARTMENT, AccessOperator.IS_NULL).values.assert().isEmpty()
        Not.of(cmp).predicate.assert().isEqualTo(cmp)

        val mutablePreds = mutableListOf<AccessPredicate>(cmp)
        val all = AllOf.of(mutablePreds)
        val any = AnyOf.of(mutablePreds)
        mutablePreds.add(Allowed)
        all.predicates.assert().containsExactly(cmp)
        any.predicates.assert().containsExactly(cmp)
    }

    @Test
    fun `reading roles as a declarative claim is refused at rule construction with a fix hint`() {
        assertThrownBy<IllegalArgumentException> { AccessValue.CallerClaim("roles") }
            .hasMessageContaining("callerHasRole")
        assertThrownBy<IllegalArgumentException> { AccessValue.CallerClaims("roles") }
            .hasMessageContaining("callerHasRole")
        assertThrownBy<IllegalArgumentException> {
            accessPolicy<DocumentState> { readWrite(DocumentStateAccess.DEPARTMENT eq callerClaim("roles")) }
        }.hasMessageContaining("callerHasRole")
        assertThrownBy<IllegalArgumentException> {
            accessPolicy<DocumentState> { readWrite(DocumentStateAccess.DEPARTMENT isIn callerClaims("roles")) }
        }.hasMessageContaining("callerHasRole")
    }
}
