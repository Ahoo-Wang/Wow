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

package me.ahoo.wow.http

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.CallWire
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.client.HttpCommandCaller
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.internal.InternalServer
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CallRequest
import me.ahoo.wow.spi.call.OutgoingCall
import me.ahoo.wow.spi.call.SourceConflictCallException
import me.ahoo.wow.spi.wire.CallWires
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.test.web.reactive.server.WebTestClient
import java.net.URI
import kotlin.time.Duration.Companion.seconds

/**
 * A saga's synchronous call over the internal port names the commit it was made from: a target that holds its request from
 * another one answers a conflict its client tells from every other 409, and no caller's request is ever compared so.
 */
class ServiceCallSourceConflictTest {
    private val node = HttpNode(callers = headerCallers)
    private val calls = callRoutes(cartManifest(), node.gateway, DeclaredServices.resolver(TENANT))
    private val server = InternalServer(calls)
    private val internal: WebTestClient = WebTestClient.bindToRouterFunction(calls).build()
    private val caller = HttpCommandCaller(
        mapOf(CONTEXT to URI.create("http://${server.address}/")),
        SERVICE,
        timeout = 5.seconds,
        contracts = listOf(cartManifest()),
    )
    private val root = Causation("root-1", "basket/acme/alice@2")

    @AfterEach
    fun close() {
        server.close()
    }

    /** A saga's call of [id], the request its handler derived, made while it handled the commit [source]. */
    private fun call(id: String, source: String?): OutgoingCall {
        val type = AggregateType(CONTEXT, "cart")
        val command = Command(
            id = id,
            requestId = id,
            ref = type.ref(TENANT, "cart-1"),
            body = AddItem("mug"),
            scope = Scope("alice"),
            causation = root,
            operator = Operator("alice", TENANT),
            sourceAppendId = source,
        )
        return OutgoingCall("$type.AddItem", command)
    }

    /** The request [id] to the cart of [call], with `Wow-Call` as [header]. */
    private fun post(id: String, header: String): Answer = internal.post().uri("/shop/cart/cart-1/add-item")
        .header("Content-Type", "application/json")
        .header(WowHeaders.SERVICE, SERVICE)
        .header(WowHeaders.REQUEST_ID, id)
        .header(WowHeaders.CALL, header)
        .bodyValue("""{"sku":"mug"}""")
        .answer()

    private fun own(id: String, source: String?) = CallHeaders.format(
        CallContext(id, TENANT, Scope("alice"), root, Operator("alice", TENANT), sourceAppendId = source),
    )

    @Test
    fun `a call repeated from its own commit should be a duplicate, and from another one a conflict`(): Unit =
        runBlocking {
            val first = caller.call(call(HELD, STORED))
            first.status.assert().describedAs(first.toString()).isEqualTo(CommandResult.Status.SUCCEEDED)
            node.commands.single().sourceAppendId.assert().isEqualTo(STORED)

            val repeated = caller.call(call(HELD, STORED))
            repeated.duplicate.assert().isTrue()
            repeated.version.assert().isEqualTo(first.version)

            assertThrows<SourceConflictCallException> { caller.call(call(HELD, SENT)) }
                .stored.assert().isEqualTo(STORED)
            // A call that names none, as an older sender's or a manual run's, is answered as before.
            caller.call(call(HELD, null)).duplicate.assert().isTrue()
            node.commands.assert().hasSize(1)
        }

    @Test
    fun `a request held with no source commit should conflict with a call that names one`(): Unit = runBlocking {
        caller.call(call(HELD, null)).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        node.commands.single().sourceAppendId.assert().isNull()

        assertThrows<SourceConflictCallException> { caller.call(call(HELD, SENT)) }.stored.assert().isNull()
        node.commands.assert().hasSize(1)
    }

    @Test
    fun `the conflict should be a 409 with no code and no result, which says what the target holds and no more`() {
        post(HELD, own(HELD, STORED)).status.assert().isEqualTo(200)
        post(UNSOURCED, own(UNSOURCED, null)).status.assert().isEqualTo(200)

        mapOf(HELD to """{"storedSourceAppendId":"$STORED"}""", UNSOURCED to "{}").forEach { (id, member) ->
            val answer = post(id, own(id, SENT))
            answer.status.assert().describedAs(id).isEqualTo(409)
            answer.contentType.assert().describedAs(id).startsWith("application/problem+json")
            answer.body!!.assert().describedAs(id).isEqualTo(
                json.readTree(
                    """
                    {"type":"about:blank","title":"Conflict","status":409,
                     "detail":"The request is held from another source commit.","retry":"none","sourceConflict":$member}
                    """.trimIndent(),
                ),
            )
        }
    }

    @Test
    fun `a call that names a blank source commit should be malformed`() {
        val blank = CallWires.encode(
            CallWire(commandId = HELD, tenantId = TENANT, ownerId = "alice", causation = root, sourceAppendId = " "),
        )
        val answer = post(HELD, blank)
        answer.status.assert().isEqualTo(400)
        answer.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        node.commands.assert().isEmpty()
    }

    /** The target takes a source from a service's own call alone: a caller's request would say what it is compared with. */
    @Test
    fun `a caller's request through a call should keep none of the source it names, and never conflict for it`() {
        fun vouched(source: String) = CallHeaders.format(
            CallContext(
                HELD,
                TENANT,
                Scope("alice"),
                null,
                Operator("alice", TENANT),
                request = CallRequest(frameworkRequestId = true),
                sourceAppendId = source,
            ),
        )
        post(HELD, vouched(STORED)).status.assert().isEqualTo(200)
        node.commands.single().sourceAppendId.assert().isNull()

        val repeated = post(HELD, vouched(SENT))
        repeated.status.assert().describedAs(repeated.text).isEqualTo(200)
        repeated.body!!["duplicate"].asBoolean().assert().isTrue()
        node.commands.assert().hasSize(1)
    }

    private companion object {
        const val SERVICE = "basket-service"
        const val HELD = "wow:held"
        const val UNSOURCED = "wow:unsourced"
        const val SENT = "append-sent"
        const val STORED = "append-stored"
    }
}
