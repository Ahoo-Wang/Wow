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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.caller.CallerResolver
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient

/**
 * The subjects the framework reserves for its own, `service:` and `system:`, in any letter case (#7364): a resolver's
 * caller that is not a service identity and takes one is refused at the edge, on the public routes and on the internal
 * port alike, naming the rule; a service identity keeps `service:`.
 */
class ReservedSubjectsTest {
    private fun ordinary(subject: String) = Caller.of(tenantId = TENANT, scope = Scope(subject), subject = subject)

    private fun Answer.refused(subject: String) {
        status.assert().withFailMessage { body.toString() }.isEqualTo(403)
        body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        body!!["detail"].asString().assert().startsWith("The caller's subject $subject starts with ")
            .contains("which the framework reserves for its own")
    }

    @Test
    fun `the public routes refuse a caller whose subject the framework reserves, in any letter case`() {
        SUBJECTS.forEach { subject ->
            val node = HttpNode(callers = CallerResolver { ordinary(subject) })
            node.post("/shop/cart/c-1/add-item", """{"sku":"s-1","quantity":1}""").refused(subject)
            node.get("/shop/cart/c-1/state").refused(subject)
            node.commands.assert().describedAs(subject).isEmpty()
        }
        // A subject that only shares letters with a prefix is anyone's.
        val node = HttpNode(callers = CallerResolver { ordinary("services:alice") })
        node.post("/shop/cart/c-1/add-item", """{"sku":"s-1","quantity":1}""").status.assert().isNotEqualTo(403)
    }

    @Test
    fun `the internal port refuses an ordinary caller whose subject the framework reserves, and takes a service`() {
        val node = HttpNode()
        fun internal(caller: Caller) = WebTestClient
            .bindToRouterFunction(
                callRoutes(
                    cartManifest(),
                    node.gateway,
                    CallerResolver { caller },
                    permits = CallPermits(mapOf("basket-service" to listOf("AddItem"))),
                ),
            )
            .build()
            .post().uri("/shop/cart/c-1/add-item")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"sku":"s-1","quantity":1}""")
            .answer()
        SUBJECTS.forEach { subject -> internal(ordinary(subject)).refused(subject) }
        // A service identity keeps service: (its call is then decided as any service's).
        internal(Caller.ofService("basket-service", TENANT)).body?.get("detail")?.asString().orEmpty().assert()
            .doesNotContain("which the framework reserves")
    }

    private companion object {
        val SUBJECTS = listOf("service:basket-service", "system:importer", "SERVICE:basket-service", "System:importer")
    }
}
