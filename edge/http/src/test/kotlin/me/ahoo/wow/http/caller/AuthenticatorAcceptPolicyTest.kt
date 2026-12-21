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

package me.ahoo.wow.http.caller

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.http.cartManifest
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.ProblemException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.mock.web.reactive.function.server.MockServerRequest

/** Verifies [AcceptPolicy] enforcement inside [Authenticator.authenticate]. */
class AuthenticatorAcceptPolicyTest {
    private val alice = Caller.of(subject = "alice", tenantId = "t-1")
    private val authenticator = Authenticator(
        resolver = CallerResolver { alice },
        statuses = ErrorStatuses(cartManifest()),
    )

    private fun requestWithAccept(accept: String): MockServerRequest =
        MockServerRequest.builder().header("Accept", accept).build()

    @Test
    fun `JSON_OR_SSE accepts JSON and event streams and rejects incompatible media types with 406`() {
        runBlocking {
            authenticator.authenticate(requestWithAccept("application/json"), AcceptPolicy.JSON_OR_SSE)
                .assert().isEqualTo(alice)
            authenticator.authenticate(requestWithAccept("text/event-stream"), AcceptPolicy.JSON_OR_SSE)
                .assert().isEqualTo(alice)
            val refused = assertThrows<ProblemException> {
                authenticator.authenticate(requestWithAccept("text/xml"), AcceptPolicy.JSON_OR_SSE)
            }
            refused.problem.status.assert().isEqualTo(406)
        }
    }

    @Test
    fun `default JSON policy rejects event streams while DEFERRED defers Accept negotiation`() {
        runBlocking {
            val refused = assertThrows<ProblemException> {
                authenticator.authenticate(requestWithAccept("text/event-stream"))
            }
            refused.problem.status.assert().isEqualTo(406)
            authenticator.authenticate(requestWithAccept("text/xml"), AcceptPolicy.DEFERRED)
                .assert().isEqualTo(alice)
        }
    }
}
