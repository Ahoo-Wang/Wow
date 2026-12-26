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
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessAttributes
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.AccessPredicate.Allowed
import me.ahoo.wow.api.access.AccessPredicate.Comparison
import me.ahoo.wow.api.access.AccessPredicate.Denied
import me.ahoo.wow.api.access.AccessPredicate.Not
import me.ahoo.wow.api.access.AccessPredicate.Unknown
import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.access.AccessValue
import me.ahoo.wow.api.access.AccessValueType
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import org.junit.jupiter.api.Test

/** Pure 0-RPC [AccessPolicies.readOf] IR evaluation: fail-closed semantics and 1:1 equivalence with [AccessPolicy]. */
class AccessPoliciesReadOfTest {
    private fun source(rule: AccessRule?, ownership: Ownership = Ownership.OWNER): QueryDatasetAccessSource =
        QueryDatasetAccessSource(
            alias = "doc",
            aggregate = AggregateType("doc", "document"),
            accessColumnPrefix = "doc_",
            rawAccessColumn = "doc_access",
            accessRule = rule,
            ownership = ownership,
        )

    private fun evaluate(rule: AccessRule, caller: Caller, ownership: Ownership = Ownership.OWNER) =
        checkNotNull(AccessPolicies.NONE.readOf(source(rule, ownership), caller))
    enum class Level { LOW, HIGH }

    class DocumentState

    @Suppress("PropertyName", "VariableNaming")
    private object DocAccess : AccessAttributes<DocumentState>() {
        val DEPARTMENT: AccessAttribute.Single<DocumentState, String> =
            AccessAttribute.single("department", String::class.java)
        val ORG: AccessAttribute.Single<DocumentState, String> =
            AccessAttribute.single("org", String::class.java)
        val APP: AccessAttribute.Single<DocumentState, String> =
            AccessAttribute.single("app", String::class.java)
        val TENANT_TAG: AccessAttribute.Single<DocumentState, String> =
            AccessAttribute.single("tenantTag", String::class.java)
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
    }

    private val richCaller = Caller.of(
        tenantId = "t-1",
        scope = Scope(ownerId = "bob", spaceId = "s-1"),
        subject = "bob",
        attributes = mapOf(
            "dept" to listOf("sales"),
            "departments" to listOf("sales", "hr", "sales"),
            "org" to listOf("/acme/sales"),
            "groups" to listOf("g1", "g2"),
            Caller.APP to listOf("crm"),
        ),
        roles = listOf("auditor"),
    )

    private val partialCaller = Caller.of(
        tenantId = "t-2",
        scope = Scope(ownerId = "carol"),
        subject = "carol",
        attributes = mapOf("departments" to emptyList()),
    )

    private val callers = listOf(richCaller, partialCaller, Caller.ANONYMOUS)

    private fun equivalencePolicies(): List<Pair<String, AccessPolicy<DocumentState>>> = listOf(
        "allow-all" to accessPolicy { readWrite(allowAll()) },
        "deny-all" to accessPolicy { readWrite(denyAll()) },
        "owner-and-space" to accessPolicy { readWrite(ownerAndSpace()) },
        "has-role" to accessPolicy { readWrite(callerHasRole("auditor")) },
        "equality-claim" to accessPolicy { readWrite(DocAccess.DEPARTMENT eq callerClaim("dept")) },
        "equality-subject" to accessPolicy { readWrite(DocAccess.OWNER eq callerSubject()) },
        "equality-tenant" to accessPolicy { readWrite(DocAccess.TENANT_TAG eq callerTenant()) },
        "equality-owner-space-app" to accessPolicy {
            readWrite(
                allOf(
                    DocAccess.OWNER eq callerOwner(),
                    DocAccess.SPACE eq callerSpace(),
                    DocAccess.APP eq callerApp(),
                ),
            )
        },
        "in-caller-claims" to accessPolicy { readWrite(DocAccess.DEPARTMENT isIn callerClaims("departments")) },
        "in-empty-literal" to accessPolicy { readWrite(DocAccess.DEPARTMENT isIn emptyList()) },
        "starts-with-claim" to accessPolicy { readWrite(DocAccess.ORG startsWith callerClaim("org")) },
        "starts-with-literal" to accessPolicy { readWrite(DocAccess.ORG startsWith "/acme/") },
        "contains-subject" to accessPolicy { readWrite(DocAccess.SHARED_WITH contains callerSubject()) },
        "contains-any-claims" to accessPolicy {
            readWrite(DocAccess.SHARED_WITH containsAny callerClaims("groups"))
        },
        "is-null-and-is-empty" to accessPolicy {
            readWrite(anyOf(DocAccess.DEPARTMENT.isNull(), DocAccess.SHARED_WITH.isEmpty()))
        },
        "scalar-literals" to accessPolicy {
            readWrite(
                allOf(
                    DocAccess.TIER eq 3,
                    DocAccess.SCORE eq 9_000_000_000L,
                    DocAccess.PUBLIC eq true,
                ),
            )
        },
        "negation-and-complex-boolean" to accessPolicy {
            readWrite(
                anyOf(
                    allOf(
                        DocAccess.DEPARTMENT isIn callerClaims("departments"),
                        not(DocAccess.ORG startsWith callerClaim("org")),
                        ownerAndSpace(),
                    ),
                    DocAccess.SHARED_WITH contains callerSubject(),
                    callerHasRole("auditor"),
                ),
            )
        },
        "empty-all-of" to accessPolicy { readWrite(allOf()) },
        "empty-any-of" to accessPolicy { readWrite(anyOf()) },
    )

    @Test
    fun `round-tripped IR evaluation matches local AccessPolicy Bean for every rule combinator`() {
        equivalencePolicies().forEach { (label, policy) ->
            val readParsed = AccessRuleJson.fromJson(AccessRuleJson.toCanonicalJson(policy.readRule!!))

            callers.forEach { caller ->
                Ownership.entries.forEach { ownership ->
                    val localRead = policy.read(caller, ownership)
                    val irRead = evaluate(readParsed, caller, ownership)
                    irRead.assert().describedAs("$label read caller=$caller ownership=$ownership").isEqualTo(localRead)

                    val localWrite = policy.write(caller, ownership)
                    localWrite.assert().describedAs("$label write caller=$caller ownership=$ownership")
                        .isEqualTo(localRead)
                }
            }
        }
        AccessPolicies.NONE.readOf(source(null), richCaller).assert().isNull()
    }

    @Test
    fun `enum rule round-trips as string and compiles to identical query FilterExpression`() {
        val policy = accessPolicy<DocumentState> {
            readWrite(DocAccess.LEVEL eq Level.HIGH)
        }
        val parsed = AccessRuleJson.fromJson(AccessRuleJson.toCanonicalJson(policy.readRule!!))
        val localPredicate = policy.read(richCaller, Ownership.OWNER)
        val irPredicate = evaluate(parsed, richCaller)

        val fieldOf: (AccessAttribute<*, *>) -> QueryField<*> = { QueryField("access.${it.name}") }
        AccessFilters.compile(irPredicate, fieldOf).assert()
            .isEqualTo(AccessFilters.compile(localPredicate, fieldOf))
    }

    @Test
    fun `missing required claims fail closed as Unknown even under negation`() {
        val missingClaim = AccessRule.Comparison(
            "department",
            AccessValueType.STRING,
            AccessOperator.EQUAL,
            AccessValue.CallerClaim("missing"),
        )
        evaluate(missingClaim, Caller.ANONYMOUS).assert().isEqualTo(Unknown)

        val negatedMissing = AccessRule.Not(missingClaim)
        val predicate = evaluate(negatedMissing, Caller.ANONYMOUS)
        predicate.assert().isEqualTo(Not(Unknown))
        predicate.allows { "sales" }.assert().isFalse()
        AccessFilters.compile(predicate) { QueryField("access.${it.name}") }.assert().isEqualTo(MatchNoneFilter)

        val missingRole = AccessRule.HasRole("admin")
        evaluate(missingRole, Caller.ANONYMOUS).assert().isEqualTo(Denied)
        evaluate(AccessRule.HasRole("auditor"), richCaller).assert().isEqualTo(Allowed)
    }

    @Test
    fun `string claim coerced to typed attribute fails closed when unparseable`() {
        val intRule = AccessRule.Comparison(
            "tier",
            AccessValueType.INT,
            AccessOperator.EQUAL,
            AccessValue.CallerClaim("tier"),
        )
        val longRule = AccessRule.Comparison(
            "score",
            AccessValueType.LONG,
            AccessOperator.EQUAL,
            AccessValue.CallerClaim("score"),
        )
        val boolRule = AccessRule.Comparison(
            "isPublic",
            AccessValueType.BOOLEAN,
            AccessOperator.EQUAL,
            AccessValue.CallerClaim("pub"),
        )

        val validCaller = Caller.of(
            attributes = mapOf("tier" to listOf("3"), "score" to listOf("42"), "pub" to listOf("true"))
        )
        evaluate(intRule, validCaller).assert().isEqualTo(
            Comparison(
                AccessAttribute.single<Any, Int>("tier", Int::class.javaObjectType),
                AccessOperator.EQUAL,
                listOf(3)
            ),
        )
        evaluate(longRule, validCaller).assert().isEqualTo(
            Comparison(
                AccessAttribute.single<Any, Long>("score", Long::class.javaObjectType),
                AccessOperator.EQUAL,
                listOf(42L)
            ),
        )
        evaluate(boolRule, validCaller).assert().isEqualTo(
            Comparison(
                AccessAttribute.single<Any, Boolean>("isPublic", Boolean::class.javaObjectType),
                AccessOperator.EQUAL,
                listOf(true)
            ),
        )

        val invalidCaller = Caller.of(
            attributes = mapOf(
                "tier" to listOf("abc"),
                "score" to listOf("999999999999999999999"),
                "pub" to listOf("yes")
            )
        )
        evaluate(intRule, invalidCaller).assert().isEqualTo(Unknown)
        evaluate(longRule, invalidCaller).assert().isEqualTo(Unknown)
        evaluate(boolRule, invalidCaller).assert().isEqualTo(Unknown)
    }
}
