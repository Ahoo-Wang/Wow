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

package me.ahoo.wow.http.ops

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.index.QueryIndexes
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.Answer
import me.ahoo.wow.http.NOT_JSON
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.answer
import me.ahoo.wow.http.assertScopeRefused
import me.ahoo.wow.http.assertUnknownMember
import me.ahoo.wow.http.cartManifest
import me.ahoo.wow.http.headerCallers
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test
import org.springframework.test.web.reactive.server.WebTestClient
import java.util.concurrent.CopyOnWriteArrayList

class QueryIndexRoutesTest {
    private val cart = AggregateType("shop", "cart")
    private val asked = CopyOnWriteArrayList<AggregateType>()
    private var answer: QueryIndexDrop? = QueryIndexDrop.Dropped(listOf("ix_old__wq_0123456789abcdef"))
    private val drops = QueryIndexDrops { type ->
        asked += type
        answer.takeIf { type == cart }
    }
    private val actions = CopyOnWriteArrayList<CommandAction>()
    private val authorizer = CommandAuthorizer.operational { caller, action ->
        actions += action
        if (caller.subject == "mallory") Authorization.Denied("Mallory may not.") else Authorization.Allowed
    }

    private fun client(
        authorizer: CommandAuthorizer? = this.authorizer,
        options: WowHttpOptions = WowHttpOptions(),
    ): WebTestClient = WebTestClient
        .bindToRouterFunction(queryIndexRoutes(drops, cartManifest(), authorizer, headerCallers, options))
        .build()

    private fun WebTestClient.drop(
        body: String? = """{"aggregate":"shop.cart"}""",
        user: String? = "alice",
        extra: Map<String, String> = emptyMap(),
        /** Whether the caller acts across tenants: the indexes are every tenant's. */
        admin: Boolean = true,
    ): Answer =
        post().uri("${OpsPaths.QUERY_INDEXES}/${OpsPaths.DROP_UNPLANNED}").headers { headers ->
            user?.let { headers.set("X-User", it) }
            if (admin) headers.set("X-Admin", "true")
            headers.set("Content-Type", "application/json")
            extra.forEach(headers::set)
        }.let { spec -> if (body == null) spec else spec.bodyValue(body.toByteArray()) }.answer()

    @Test
    fun `the drop is an operational system action on the aggregate type, in the caller's tenant, of no instance`() {
        SystemCommandGroups.OPERATIONAL.actions.assert().contains(QueryIndexes.DROP_UNPLANNED)
        SystemCommandGroups.ALL.actions.assert().contains(QueryIndexes.DROP_UNPLANNED)
        val dropped = client().drop()
        dropped.status.assert().isEqualTo(200)
        val names = dropped.body!!["dropped"]
        (0 until names.size()).map { names[it].asString() }.assert().containsExactly("ix_old__wq_0123456789abcdef")
        asked.assert().containsExactly(cart)
        val action = actions.single()
        action.type.name.assert().isEqualTo(QueryIndexes.DROP_UNPLANNED)
        action.isOperational.assert().isTrue()
        action.ref.type.assert().isEqualTo(cart)
        action.ref.tenantId.assert().isEqualTo(TENANT)
        action.ref.isAssigned.assert().isFalse()
    }

    /** As the subscriptions' route: the indexes of a type are every tenant's. */
    @Test
    fun `a caller confined to one tenant drops nothing, whatever the authorizer would say`() {
        val confined = client().drop(admin = false)
        confined.status.assert().isEqualTo(403)
        confined.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        confined.body!!["detail"].asString().assert().contains(
            "confined to tenant '$TENANT'"
        ).contains("a caller that may act across scopes")
        actions.assert().isEmpty()
        asked.assert().isEmpty()
    }

    /** Where the JSON is wrong, as the query routes say it: no class of the server's, and none of the body's text. */
    @Test
    fun `a body that is not JSON is told where, without a class name or its own text`() {
        NOT_JSON.mapValues { (body, _) -> client().drop(body).body!!["detail"].asString().removePrefix("The body ") }
            .assert().isEqualTo(NOT_JSON)
    }

    @Test
    fun `a plan that does not stand drops nothing and is refused, naming what is not standing, retry later`() {
        answer = QueryIndexDrop.Unsettled(listOf("ix_a__wq_0123456789abcdef"), emptyList(), listOf("ix_b"))
        val refused = client().drop()
        refused.status.assert().isEqualTo(409)
        refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.QUERY_INDEXES_UNSETTLED)
        refused.body!!["detail"].asString().assert().contains("ix_a__wq_0123456789abcdef").contains("ix_b")
        refused.headers.getFirst("Retry-After").assert().isNotNull()
    }

    @Test
    fun `a type the node manages no index of is a 404, and a body that names no type is malformed`() {
        val absent = client().drop("""{"aggregate":"shop.order"}""")
        absent.status.assert().isEqualTo(404)
        listOf(null, "{}", """{"aggregate":1}""", """{"aggregate":"cart"}""", """{"aggregate":"shop."}""", "[]", "{")
            .forEach { body ->
                client().drop(body).status.assert().describedAs(body).isEqualTo(400)
            }
        asked.assert().containsExactly(AggregateType("shop", "order"))
    }

    @Test
    fun `a caller is held to the space the host's own space header names, as on the other ops routes`() {
        val host = client(options = WowHttpOptions(spaceHeader = "CoSec-Space-Id"))
        val elsewhere = host.drop(extra = mapOf("CoSec-Space-Id" to "elsewhere"))
        elsewhere.status.assert().isEqualTo(403)
        elsewhere.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        elsewhere.body!!["detail"].asString().assert().contains("'elsewhere'")
        asked.assert().isEmpty()
        host.drop().status.assert().isEqualTo(200)
        asked.assert().containsExactly(cart)
    }

    @Test
    fun `an unauthenticated caller, a denied one, and a node without an operational authorizer drop nothing`() {
        client().drop(user = null).status.assert().isEqualTo(401)
        val denied = client().drop(user = "mallory")
        denied.status.assert().isEqualTo(403)
        val unauthorized = client(authorizer = null).drop()
        unauthorized.status.assert().isEqualTo(403)
        unauthorized.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        // An authorizer that does not decide operational commands is as none.
        client(authorizer = CommandAuthorizer { _, _ -> Authorization.Allowed }).drop().status.assert().isEqualTo(403)
        asked.assert().isEmpty()
    }

    @Test
    fun `a body whose aggregate names a blank context or a blank name is malformed`() {
        listOf(
            """{"aggregate":" .b"}""",
            """{"aggregate":"a. "}""",
            """{"aggregate":" . "}""",
            """{"aggregate":".b"}""",
        ).forEach { body ->
            val refused = client().drop(body)
            refused.status.assert().describedAs(body).isEqualTo(400)
            checkNotNull(refused.body)["code"].asString().assert().describedAs(body)
                .isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        }
        asked.assert().isEmpty()
    }

    @Test
    fun `an ops request body with a number past 1000 digits should be refused as malformed JSON`() {
        val digits1001 = "1" + "0".repeat(1000)
        val refused = client().drop(body = """{"aggregate":"shop.cart","extra":$digits1001}""")
        refused.status.assert().isEqualTo(400)
        checkNotNull(refused.body)["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        refused.body["detail"].asString().assert().contains("holds a number or a name that is too long")
        asked.assert().isEmpty()
    }

    @Test
    fun `a body member or a Wow-Scope the route does not read is refused, and nothing is dropped`() {
        client().drop("""{"aggregate":"shop.cart","tenantId":"other"}""").assertUnknownMember("tenantId")
        client().drop(extra = mapOf(WowHeaders.SCOPE to "tenant=\"other\"")).assertScopeRefused(takesTenant = false)
        actions.assert().isEmpty()
        asked.assert().isEmpty()
    }

    @Test
    fun `an unacceptable Accept header is refused 406 once authenticated, and 401 before authentication`() {
        client().drop(user = null, extra = mapOf("Accept" to "text/xml")).status.assert().isEqualTo(401)
        client().drop(extra = mapOf("Accept" to "text/xml")).status.assert().isEqualTo(406)
        asked.assert().isEmpty()
    }
}
