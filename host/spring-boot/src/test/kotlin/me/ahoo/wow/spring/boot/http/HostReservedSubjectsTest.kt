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

package me.ahoo.wow.spring.boot.http

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test

/** The host's development callers before the edge's refusal of a subject the framework reserves (#7364). */
class HostReservedSubjectsTest {
    @Test
    fun `a development caller whose user the framework reserves should be refused, in any letter case`() {
        startHost().use { host ->
            listOf("system:importer", "Service:billing").forEach { user ->
                val refused = host.get("/wow/openapi", mapOf(DevelopmentHeaders.USER to user))
                refused.status.assert().describedAs(user).isEqualTo(403)
                refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                refused.body!!["detail"].asString().assert().startsWith("The caller's subject $user starts with ")
            }
            host.get("/wow/openapi", mapOf(DevelopmentHeaders.USER to "alice")).status.assert().isEqualTo(200)
        }
    }
}
