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

package me.ahoo.wow.cosec

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CallRequest
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode

/**
 * #7692: CoSec's command authorizer on the internal port, which runs no CoSec pipeline. A call made for a caller's
 * request carries a caller its calling service vouches for, whose credential this node never saw: CoSec cannot
 * evaluate it and denies it, an operational command included, as it denies any caller that is not its request's
 * principal. The service's own call, a saga's or one the service makes as itself, is the server's own code, which no
 * request carries: CoSec has no objection to it.
 */
@OptIn(ExperimentalWowApi::class, InternalWowApi::class)
class CoSecVouchedCallersTest {
    private val cosec = CoSecPipeline()
    private val node = CoSecNode(
        callers = CoSecCallerResolver(CoSecCallerOptions()),
        cosec = cosec,
        authorizer = CoSecCommandAuthorizer(cosec.checker),
        rebuilds = true,
    )
    private val internal = node.calls(
        DeclaredServices.resolver("acme"),
        CallPermits(mapOf(SERVICE to listOf(SnapshotRebuilds.REBUILD_SNAPSHOT))),
    )

    /** `POST [path]` from [SERVICE] on the internal port, its root [root]. */
    private fun call(path: String, root: CallContext, body: String = "{}"): Pair<Int, JsonNode?> {
        val result = internal.post().uri(path)
            .header(WowHeaders.SERVICE, SERVICE)
            .header(WowHeaders.CALL, CallHeaders.format(root))
            .header("Content-Type", "application/json")
            .bodyValue(body)
            .exchange()
            .expectBody(String::class.java)
            .returnResult()
        return result.status.value() to result.responseBody?.takeIf { it.isNotBlank() }?.let(json::readTree)
    }

    /** A call [SERVICE] makes for [subject]'s request, naming no causation. */
    private fun requestOf(id: String, subject: String) =
        CallContext(id, "acme", Scope.NONE, null, Operator(subject, "acme"), request = CallRequest())

    /** The service's own call, as [subject]: a saga's for a user, the service itself for its own identity. */
    private fun ownCall(id: String, subject: String) =
        CallContext(id, "acme", Scope.NONE, Causation(id, id), Operator(subject, "acme"))

    private fun Pair<Int, JsonNode?>.assertVouchedRefused(name: String) {
        first.assert().describedAs(second.toString()).isEqualTo(403)
        second!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        second!!["detail"].asString().assert()
            .startsWith("CoSec cannot authorize $name")
            .contains("the caller is one a calling service vouches for")
    }

    @Test
    fun `a caller's request through a call is refused a domain command, CoSec not asked`() {
        call("/shop/cart/open-cart", requestOf("call-1", "alice")).assertVouchedRefused("shop:OpenCart")
        cosec.asked.assert().isEmpty()
    }

    @Test
    fun `a caller's request through a call is refused an operational command, CoSec not asked`() {
        call("/shop/cart/wow.snapshot.rebuild-snapshot", requestOf("call-1", "root"), """{"ids":["c-1"]}""")
            .assertVouchedRefused("shop:wow.snapshot.RebuildSnapshot")
        cosec.asked.assert().isEmpty()
    }

    @Test
    fun `the service's own call, a saga's or the service as itself, gets no objection`() {
        call("/shop/cart/open-cart", ownCall("call-1", "alice")).first.assert().isEqualTo(200)
        val itself = Caller.ofService(SERVICE).subject!!
        call("/shop/cart/open-cart", ownCall("call-2", itself)).first.assert().isEqualTo(200)
        call("/shop/cart/wow.snapshot.rebuild-snapshot", ownCall("call-3", itself), """{"ids":["c-1"]}""")
            .first.assert().isEqualTo(200)
        cosec.asked.assert().isEmpty()
    }

    private companion object {
        const val SERVICE = "basket-service"
    }
}
