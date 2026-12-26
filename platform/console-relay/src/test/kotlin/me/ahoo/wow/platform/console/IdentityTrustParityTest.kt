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

@file:OptIn(InternalWowApi::class)

package me.ahoo.wow.platform.console

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.platform.console.relay.IdentityTrust
import me.ahoo.wow.spring.boot.security.IdentityRelaying
import org.junit.jupiter.api.Test
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment

/** Holds [IdentityTrust] in parity with the host's [IdentityRelaying] across CoSec and forwarding settings. */
class IdentityTrustParityTest {
    private fun envOf(vararg entries: Pair<String, Any>): StandardEnvironment = StandardEnvironment().apply {
        propertySources.addFirst(MapPropertySource("test", mapOf(*entries)))
    }

    @Test
    fun `IdentityTrust believes matches IdentityRelaying believesIdentity across all combinations`() {
        val enabledValues = listOf(null, "true", "TRUE", "false", "FALSE")
        val modeValues = listOf(null, "enforce", "gateway", " Gateway ", "GATEWAY", "other")
        val callerValues = listOf(null, "credential", "forwarded-identity", "FORWARDED_IDENTITY", "forwardedIdentity")

        for (enabled in enabledValues) {
            for (mode in modeValues) {
                for (caller in callerValues) {
                    val map = LinkedHashMap<String, Any>()
                    enabled?.let { map["cosec.enabled"] = it }
                    mode?.let { map["cosec.pipeline.mode"] = it }
                    caller?.let { map["cosec.pipeline.caller"] = it }
                    val env = StandardEnvironment().apply {
                        propertySources.addFirst(MapPropertySource("test", map))
                    }
                    val label = "enabled=$enabled mode=$mode caller=$caller"
                    IdentityTrust.believes(env).assert()
                        .describedAs(label)
                        .isEqualTo(IdentityRelaying.believesIdentity(env))
                }
            }
        }
    }

    @Test
    fun `IdentityTrust believesOrForwards honors wow peer forwarded-headers in comma and list forms`() {
        IdentityTrust.believesOrForwards(envOf()).assert().isFalse()

        val unrelated = envOf("wow.peer.forwarded-headers" to "Authorization, X-Trace")
        IdentityTrust.believesOrForwards(unrelated).assert().isFalse()

        val comma = envOf("wow.peer.forwarded-headers" to "Authorization, cosec-identity")
        IdentityTrust.believesOrForwards(comma).assert().isTrue()

        val indexed = envOf(
            "wow.peer.forwarded-headers[0]" to "Authorization",
            "wow.peer.forwarded-headers[1]" to " CoSec-Identity ",
        )
        IdentityTrust.believesOrForwards(indexed).assert().isTrue()

        val gateway = envOf("cosec.pipeline.mode" to "gateway")
        IdentityTrust.believesOrForwards(gateway).assert().isTrue()

        val disabledWithForward = envOf(
            "cosec.enabled" to "false",
            "wow.peer.forwarded-headers" to "CoSec-Identity",
        )
        IdentityTrust.believes(disabledWithForward).assert().isFalse()
        IdentityTrust.believesOrForwards(disabledWithForward).assert().isTrue()
    }
}
