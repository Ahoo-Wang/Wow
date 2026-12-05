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

package me.ahoo.wow.runtime.admission

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.kernel.CommandType
import org.junit.jupiter.api.Test

/**
 * A caller's attributes in admission's texts (#8118): the values that hold a caller name its attributes by their names,
 * never their values (its roles, policies and claims).
 */
class CallerTextsTest {
    private val type = CommandType.of("shop.order.Pay", String::class.java)
    private val ref = AggregateType("shop", "order").ref("t", "o-1")
    private val secret = "a@b.c"
    private val caller = Caller.of(tenantId = "t", subject = "alice", attributes = mapOf("email" to listOf(secret)))

    @Test
    fun `a candidate, an input and a server request name the caller's attributes by their names`() {
        listOf(
            CommandCandidate.of(type, "body", ref, Scope.NONE, null, caller),
            CommandInput.of(type, "body", "o-1", emptyMap(), "r-1", caller),
            ServerCommandRequest.of("shop", "order", "Pay", CommandBody.Value("body"), caller),
        ).map { it.toString() }.forEach { it.assert().contains("attributes=[email]").doesNotContain(secret) }
    }
}
