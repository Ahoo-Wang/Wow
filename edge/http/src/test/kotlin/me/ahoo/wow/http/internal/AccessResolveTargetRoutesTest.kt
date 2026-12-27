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

package me.ahoo.wow.http.internal

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.spi.access.AccessPredicateJson
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import tools.jackson.databind.JsonNode
import java.util.concurrent.CopyOnWriteArrayList

/** Target-scope, served-caller matching, and strict JSON validation tests for `POST /wow/internal/access/resolve`. */
class AccessResolveTargetRoutesTest {
    private class DocumentState

    private val document = AggregateType("docs", "document")

    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "docs",
                aggregates = listOf(
                    AggregateManifest(
                        name = "document",
                        state = StateManifest("docs.DocumentState"),
                        ownership = Ownership.OWNER,
                    ),
                ),
            ),
        ),
    )

    private val fullCaller = Caller.of(
        tenantId = "t-1",
        scope = Scope(ownerId = "alice", spaceId = "s-1"),
        subject = "alice",
        roles = listOf("analyst"),
    )

    /** A caller that may act across scopes, in a space of its own and with no owner. */
    private val operator = Caller.of(
        tenantId = "t-1",
        scope = Scope(spaceId = "s-1"),
        subject = "root",
        crossScope = true,
    )

    private val documentList = """"requests":[{"aggregate":"docs.document","queryType":"list"}]"""

    /** The documents' owner and space, by a rule and by a closure. */
    private val ownerPolicies: List<AccessPolicy<DocumentState>> = listOf(
        accessPolicy<DocumentState> {
            read(ownerAndSpace())
            write(denyAll())
        },
        accessPolicy<DocumentState> {
            read { caller -> ownerAndSpace(caller) }
            write { denyAll() }
        },
    )

    private fun testClient(caller: Caller = fullCaller): WebTestClient =
        governedBy(ownerPolicies.first(), caller)

    private fun WebTestClient.ask(body: String): WebTestClient.ResponseSpec =
        post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .header(WowHeaders.SERVICE, "insights-service")
            .header("X-Test-Identity", "given")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(body)
            .exchange()

    private fun WebTestClient.ResponseSpec.json(): JsonNode =
        WowJson.mapper.readTree(expectBody(String::class.java).returnResult().responseBody!!)

    /** The one result of [body]'s question. */
    private fun WebTestClient.resultOf(body: String): JsonNode =
        ask(body).expectStatus().isOk.json()["results"].single()

    /** The route of a node whose documents [policy] governs, asked with [caller]'s credentials, under [tenants]. */
    private fun governedBy(
        policy: AccessPolicy<DocumentState>,
        caller: Caller,
        tenants: TenantPolicy = TenantPolicy.CALLERS,
        authorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
    ): WebTestClient {
        val access = AccessPolicies.of(manifest, setOf("docs"), listOf(policy), { listOf(document) })
        return WebTestClient.bindToRouterFunction(
            accessResolveRoutes(
                manifest = manifest,
                access = access,
                callerResolver = CallerResolver { caller },
                readAuthorizer = authorizer,
                targets = QueryTargets(tenants, QueryOwnership.of(manifest), access.ownerRestrictions { null }),
            ),
        ).build()
    }

    @Test
    fun `a field the route does not know, or a value it does not take, should be malformed`() {
        val client = testClient()
        listOf(
            """{$documentList,"tenant":"t-1"}""",
            """{"requests":[{"aggregate":"docs.document","queryType":"list","service":"crm"}]}""",
            """{$documentList,"caller":{"subject":"alice","roles":["super-auditor"]}}""",
            """{$documentList,"caller":null}""",
            """{$documentList,"caller":"alice"}""",
            """{$documentList,"caller":{"subject":null}}""",
            """{$documentList,"caller":{"subject":" "}}""",
            """{$documentList,"caller":{"tenantId":1}}""",
            """{$documentList,"caller":{"spaceId":1}}""",
            """{$documentList,"caller":{"spaceId":""}}""",
            """{$documentList,"target":null}""",
            """{$documentList,"target":{}}""",
            """{$documentList,"target":["t-1"]}""",
            """{$documentList,"target":{"tenantId":"t-1","scope":"alice"}}""",
            """{$documentList,"target":{"tenantId":null}}""",
            """{$documentList,"target":{"ownerId":""}}""",
            """{$documentList,"target":{"spaceId":1}}""",
        ).forEach { body ->
            val problem = client.ask(body).expectStatus().isBadRequest.json()
            problem["code"].asString().assert().describedAs(body).isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
        }
    }

    @Test
    fun `credentials that resolve to another caller, tenant or space than the question states should be forbidden`() {
        val client = testClient()
        // As alice of the space s-1 in t-1, whom the credentials say; a part left out is not compared.
        listOf(
            """{"subject":"alice","tenantId":"t-1","spaceId":"s-1"}""",
            """{"subject":"alice"}""",
            "{}",
        ).forEach { stated -> client.ask("""{$documentList,"caller":$stated}""").expectStatus().isOk }
        listOf(
            """{"subject":"bob","tenantId":"t-1","spaceId":"s-1"}""",
            """{"subject":"alice","tenantId":"t-2","spaceId":"s-1"}""",
            """{"subject":"alice","tenantId":"t-1","spaceId":"s-2"}""",
            // The caller reads in no space, or its space did not come along: either way another scope.
            """{"subject":"alice","tenantId":"t-1","spaceId":null}""",
        ).forEach { stated ->
            val problem = client.ask("""{$documentList,"caller":$stated}""").expectStatus().isForbidden.json()
            problem["code"].asString().assert().describedAs(stated).isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            problem["detail"].asString().assert().describedAs(stated)
                .isEqualTo("The forwarded request credentials do not match the query caller.")
        }
        val unspaced = testClient(Caller.of(tenantId = "t-1", scope = Scope("carol"), subject = "carol"))
        unspaced.ask("""{$documentList,"caller":{"subject":"carol","spaceId":null}}""").expectStatus().isOk
        unspaced.ask("""{$documentList,"caller":{"subject":"carol","spaceId":"s-1"}}""").expectStatus().isForbidden
    }

    @Test
    fun `the space should be compared under a target that keeps the caller's scope, not under one that replaces it`() {
        val client = governedBy(ownerPolicies.first(), operator)
        fun asked(space: String, target: String) =
            client.ask("""{$documentList,"caller":{"subject":"root","spaceId":$space},"target":$target}""")
        asked(""""s-1"""", """{"tenantId":"t-2"}""").expectStatus().isOk
        asked(""""s-2"""", """{"tenantId":"t-2"}""").expectStatus().isForbidden
        asked("null", """{"tenantId":"t-2"}""").expectStatus().isForbidden
        asked("null", """{"tenantId":"t-2","ownerId":"bob"}""").expectStatus().isOk
    }

    @Test
    fun `a target should be read in by the authorizer and the policy, a rule and a closure alike`() {
        ownerPolicies.forEach { policy ->
            val asked = CopyOnWriteArrayList<Caller>()
            val client = governedBy(
                policy,
                operator,
                authorizer = ReadAuthorizer { caller, _ ->
                    asked += caller
                    Authorization.Allowed
                },
            )
            fun predicateOf(target: String?): AccessPredicate {
                val body = if (target == null) "{$documentList}" else """{$documentList,"target":$target}"""
                val result = client.resultOf(body)
                result["authorized"].booleanValue().assert().isTrue()
                return AccessPredicateJson.fromJsonNode(result["predicate"])
            }
            fun equal(attribute: AccessAttribute.Single<Any, String>, value: String) =
                AccessPredicate.Comparison(attribute, AccessOperator.EQUAL, listOf(value))

            predicateOf("""{"tenantId":"t-2","ownerId":"bob","spaceId":"s-2"}""").assert().isEqualTo(
                AccessPredicate.AllOf(
                    listOf(equal(AccessAttribute.OWNER, "bob"), equal(AccessAttribute.SPACE, "s-2")),
                ),
            )
            asked.last().tenantId.assert().isEqualTo("t-2")
            asked.last().scope.assert().isEqualTo(Scope("bob", "s-2"))
            asked.last().subject.assert().isEqualTo("root")
            // A target of an owner alone names no space; one of a tenant alone keeps the caller's own scope.
            predicateOf("""{"ownerId":"bob"}""").assert().isEqualTo(equal(AccessAttribute.OWNER, "bob"))
            asked.last().tenantId.assert().isEqualTo("t-1")
            predicateOf("""{"tenantId":"t-2"}""").assert().isEqualTo(equal(AccessAttribute.SPACE, "s-1"))
            asked.last().tenantId.assert().isEqualTo("t-2")
            predicateOf(null).assert().isEqualTo(equal(AccessAttribute.SPACE, "s-1"))
            asked.last().tenantId.assert().isEqualTo("t-1")
            // Explicit null ownerId and spaceId clears the caller's own scope to Scope.NONE.
            predicateOf("""{"tenantId":"t-2","ownerId":null,"spaceId":null}""").assert()
                .isEqualTo(AccessPredicate.Allowed)
            asked.last().tenantId.assert().isEqualTo("t-2")
            asked.last().scope.assert().isEqualTo(Scope.NONE)
        }
    }

    @Test
    fun `a target the caller may not name, or that a type's fixed tenant leaves out, should be denied`() {
        val bobs = """{$documentList,"target":{"tenantId":"t-2","ownerId":"bob"}}"""
        ownerPolicies.forEach { policy ->
            governedBy(policy, fullCaller).resultOf(bobs).let { denied ->
                denied["authorized"].booleanValue().assert().isFalse()
                denied["denyCode"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                denied["ttlSeconds"].intValue().assert().isEqualTo(20)
            }
            val fixed = TenantPolicy { type -> if (type == document) "ledgers" else null }
            governedBy(policy, operator, fixed).resultOf(bobs).let { denied ->
                denied["authorized"].booleanValue().assert().isFalse()
                denied["denyCode"].asString().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
                denied["ttlSeconds"].intValue().assert().isEqualTo(0)
            }
        }
    }

    @Test
    fun `a reserved target of another tenant should open what its owner restricts, a rule and a closure alike`() {
        val reserved = TenantPolicy.CALLERS.withReserved(listOf(TargetScope.of("t-2", Scope("(team)"))))
        val teams = """{$documentList,"target":{"tenantId":"t-2","ownerId":"(team)"}}"""
        ownerPolicies.forEach { policy ->
            val opened = governedBy(policy, fullCaller, reserved).resultOf(teams)
            opened["authorized"].booleanValue().assert().isTrue()
            AccessPredicateJson.fromJsonNode(opened["predicate"]).assert().isEqualTo(
                AccessPredicate.Comparison(AccessAttribute.OWNER, AccessOperator.EQUAL, listOf("(team)")),
            )
        }
        listOf(
            accessPolicy<DocumentState> { readWrite(allowAll()) },
            accessPolicy<DocumentState> { readWrite { allowAll() } },
        ).forEach { policy ->
            val denied = governedBy(policy, fullCaller, reserved).resultOf(teams)
            denied["authorized"].booleanValue().assert().isFalse()
            denied["denyCode"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        }
    }
}
