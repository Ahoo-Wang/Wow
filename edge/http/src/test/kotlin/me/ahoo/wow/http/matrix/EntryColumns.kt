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

package me.ahoo.wow.http.matrix

import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.ReservedTargets
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.AddItem
import me.ahoo.wow.http.Answer
import me.ahoo.wow.http.CONTEXT
import me.ahoo.wow.http.HttpNode
import me.ahoo.wow.http.cartModel
import me.ahoo.wow.http.post
import me.ahoo.wow.kernel.CallerAdmission
import me.ahoo.wow.runtime.client.InProcessCommandClient
import me.ahoo.wow.test.answeringCommandClient
import me.ahoo.wow.test.matrix.MatrixKey
import me.ahoo.wow.test.routeCall

/**
 * The entries a command comes in by (#7610), each driven as its users drive it, each answer read from what the node
 * recorded or from the refusal it answered.
 */
enum class EntryColumn(override val key: String) : MatrixKey {
    /** `POST /shop/cart/{id}/add-item`, the caller and its `Wow-Scope` in the request's headers. */
    COMMAND_ROUTE("command-route"),

    /** A service route's handler sending through `call.commands`. */
    SERVICE_ROUTE("service-route"),

    /** A service route's handler sending through `call.commands.of(call.caller)`. */
    SERVICE_ROUTE_OF_CALLER("service-route-of-caller"),

    /** The node's own `CommandClient` (`InProcessCommandClient`), the target on the request. */
    NODE_CLIENT("node-client"),

    /**
     * The test DSL's `routeCall` in the case's tenant and scope: the request its handler sends is recorded by an
     * `answeringCommandClient` and admitted by the kernel's rule (`CallerAdmission.admit`), as the DSL's own
     * aggregate specification admits one. Given the case's platform roles, it refuses when the call is built what the
     * route refuses of the caller (#10042), and a target its caller may not name (#9864).
     */
    TEST_DSL_ROUTE_CALL("test-dsl-route-call"),

    /** The Kotlin client in user mode: the caller's credential forwarded, the target as `Wow-Scope`. */
    KOTLIN_CLIENT_USER("kotlin-client-user"),

    /** The Kotlin client in service mode: on the internal port, the caller asserted as the call's root (`Wow-Call`). */
    KOTLIN_CLIENT_SERVICE("kotlin-client-service"),

    /** The test DSL's aggregate specification, the caller and the target given to `whenCommand`. */
    TEST_DSL_AGGREGATE_SPEC("test-dsl-aggregate-spec"),

    /**
     * A command relayed through the command topic: sent through the gateway of a service that knows the cart from its
     * contract, the target on the request, and decided by the cart's service from its intake.
     */
    COMMAND_TOPIC_RELAY("command-topic-relay"),
    ;

    override fun toString(): String = key
}

/** What [column] answers for [case], on a node of the case's tenant policy. */
fun answer(case: EntryCase, column: EntryColumn): EntryAnswer =
    when (column) {
        EntryColumn.COMMAND_ROUTE -> overHttp(case, "/$CONTEXT/cart/$CART/add-item", """{"sku":"apple"}""")
        EntryColumn.SERVICE_ROUTE -> overHttp(case, "/$CONTEXT/relay/plain/$CART", null)
        EntryColumn.SERVICE_ROUTE_OF_CALLER -> overHttp(case, "/$CONTEXT/relay/as-caller/$CART", null)
        EntryColumn.NODE_CLIENT -> nodeClient(case)
        EntryColumn.TEST_DSL_ROUTE_CALL -> routeCallOf(case)
        EntryColumn.KOTLIN_CLIENT_USER -> kotlinClient(case, user = true)
        EntryColumn.KOTLIN_CLIENT_SERVICE -> kotlinClient(case, user = false)
        EntryColumn.TEST_DSL_AGGREGATE_SPEC -> aggregateSpecOf(case)
        EntryColumn.COMMAND_TOPIC_RELAY -> relayOf(case)
    }

private fun overHttp(case: EntryCase, path: String, body: String?): EntryAnswer {
    val node = matrixNode(case.tenants, case.seededOwner, case.platformRoles, case.ownership, case.access)
    val headers = mapOf(MatrixCallers.HEADER to case.caller) +
        case.scope?.let { mapOf(WowHeaders.SCOPE to it) }.orEmpty()
    return node.answerOf(node.post(path, body, user = null, headers = headers))
}

private fun HttpNode.answerOf(answer: Answer): EntryAnswer = if (answer.status in 200..299) {
    EntryAnswer.admitted(commands.single())
} else {
    EntryAnswer.Refused(answer.body!!["code"].asString(), answer.body["detail"].asString())
}

private fun nodeClient(case: EntryCase): EntryAnswer {
    val node = matrixNode(case.tenants, case.seededOwner, case.platformRoles, case.ownership, case.access)
    val request = CommandRequest.builder(AddItem("apple")).aggregateId(CART)
        .let { builder -> case.target?.let { builder.targetScope(it) } ?: builder }.build()
    return try {
        runBlocking { InProcessCommandClient(node.gateway).of(case.sender).wait(request) }
        EntryAnswer.admitted(node.commands.single())
    } catch (rejected: CommandRejectedException) {
        // The client's own contract: a command the node refuses is a rejected result, thrown.
        EntryAnswer.Refused(rejected.code, rejected.error.message)
    } catch (refused: WowProblemException) {
        EntryAnswer.Refused(refused.code, refused.message.orEmpty())
    }
}

@OptIn(ExperimentalWowApi::class)
private fun routeCallOf(case: EntryCase): EntryAnswer {
    val commands = answeringCommandClient { it.committed(ref = cartModel.type.ref(case.sender.tenantId, CART)) }
    // A target the caller may not name is refused when the call is built, as a service route refuses it (#9864).
    val call = try {
        routeCall(
            caller = case.sender,
            target = case.target,
            reserved = ReservedTargets.of(RESERVED),
            commands = commands,
            platformRoles = case.platformRoles,
        )
    } catch (refused: WowProblemException) {
        return EntryAnswer.Refused(refused.code, refused.message.orEmpty())
    }
    runBlocking { call.commands.wait(CommandRequest.of(AddItem("apple"), CART)) }
    val sent = commands.calls.single()
    val sender = checkNotNull(sent.caller) { "routeCall sends as its caller" }
    val admitted = CallerAdmission.admit(
        cartModel.type,
        case.ownership,
        case.access,
        sender,
        sent.request.targetScope,
        null,
        case.tenants,
    )
    return when (admitted) {
        is CallerAdmission -> EntryAnswer.admitted(admitted, case.ownership)
        is CallerAdmission.Refused -> EntryAnswer.Refused(admitted.code, admitted.message)
        else -> error("An admission answers admitted or refused: $admitted")
    }
}
