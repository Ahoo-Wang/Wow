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

package me.ahoo.wow.spring.boot

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/**
 * External HTTP request bodies keep Jackson's default 1,000-digit number limit (#6501, #9234, #9236) even though
 * internal mappers read wider stored numbers.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HostRequestNumberLimitTest {
    private val host = startHost()
    private val caller = mapOf("Wow-User" to "alice-user-t1", "Wow-Owner" to "alice", "Wow-Tenant" to "t1")
    private lateinit var accountId: String

    @BeforeAll
    fun prepare() {
        val opened = host.post("/bank/account/open-account", """{"owner":"alice"}""", caller)
        opened.status.assert().isEqualTo(200)
        accountId = opened.body!!["ref"]["id"].asString()
        host.post("/bank/account/$accountId/deposit", """{"amount":5}""", caller).status.assert().isEqualTo(200)
    }

    @AfterAll
    fun close() {
        host.close()
    }

    @Test
    fun `HTTP query bodies should accept 1000-digit numbers and reject 1001-digit numbers as invalid JSON`() {
        val digits1000 = "1" + "0".repeat(999)
        val digits1001 = "1" + "0".repeat(1000)

        val accepted = host.post(
            "/bank/account/snapshot/query",
            """{"kind":"count","filter":{"field":"state.balance","op":"eq","value":$digits1000}}""",
            caller,
        )
        accepted.status.assert().isEqualTo(200)
        accepted.body!!["count"].asLong().assert().isEqualTo(0L)

        val rejected = host.post(
            "/bank/account/snapshot/query",
            """{"kind":"count","filter":{"field":"state.balance","op":"eq","value":$digits1001}}""",
            caller,
        )
        rejected.status.assert().isEqualTo(400)
        val rejectedBody = checkNotNull(rejected.body)
        rejectedBody["code"].asString().assert().isEqualTo("wow.query.malformed")
        rejectedBody["violations"][0]["code"].asString().assert().isEqualTo("invalid-json")
    }

    @Test
    fun `HTTP command bodies should reject 1001-digit numbers as malformed without parsing them on the error path`() {
        val digits1001 = "1" + "0".repeat(1000)

        val rejected = host.post("/bank/account/$accountId/deposit", """{"amount":$digits1001}""", caller)
        rejected.status.assert().isEqualTo(400)
        val rejectedBody = checkNotNull(rejected.body)
        rejectedBody["code"].asString().assert().isEqualTo("wow.command.malformed")
        rejectedBody.path("violations").isEmpty.assert().isTrue()

        // Even when an earlier field fails first, the error path keeps the 1,000-digit cap instead of parsing
        // the wide number with the unconstrained mapper and reporting unknown-property.
        val mixed = host.post("/bank/account/$accountId/deposit", """{"unknown":1,"amount":$digits1001}""", caller)
        mixed.status.assert().isEqualTo(400)
        val mixedBody = checkNotNull(mixed.body)
        mixedBody["code"].asString().assert().isEqualTo("wow.command.malformed")
        mixedBody.path("violations").isEmpty.assert().isTrue()

        // Contrast: with a normal number, the error path locates and reports the unknown property.
        val unknownOnly = host.post("/bank/account/$accountId/deposit", """{"unknown":1,"amount":5}""", caller)
        unknownOnly.status.assert().isEqualTo(400)
        val unknownBody = checkNotNull(unknownOnly.body)
        unknownBody["code"].asString().assert().isEqualTo("wow.command.malformed")
        unknownBody["violations"][0]["code"].asString().assert().isEqualTo("unknown-property")
    }
}
