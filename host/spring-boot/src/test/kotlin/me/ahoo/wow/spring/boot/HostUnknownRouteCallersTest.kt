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
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.problem.ProblemMapper
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.http.caller.CallerResolver
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * The caller of a path no route serves under a context is resolved first, by the host's own resolver and mappers: such
 * a path answers one who is not known, or whom nothing can tell, as a route that exists does.
 */
class HostUnknownRouteCallersTest {
    @Test
    fun `an unknown path under a context is told to an authenticated caller alone`() {
        startHost(sources = listOf(HostTestApp::class.java, SignedCallers::class.java)).use { host ->
            mapOf("ann" to 404, null to 401, "down" to 502).forEach { (user, status) ->
                listOf("/bank/nowhere/x", "/bank/account/none/state").forEach { path ->
                    val request = host.client.get().uri(path)
                    user?.let { request.header(SIGNED_USER, it) }
                    request.exchange().expectBody().returnResult().status.value().assert()
                        .describedAs("$path by $user").isEqualTo(status)
                }
            }
        }
    }
}

private const val SIGNED_USER = "X-Signed-User"

/** A resolver that knows a caller by a header, and fails with the application's own failure, which a mapper knows. */
@Configuration(proxyBeanMethods = false)
class SignedCallers {
    @Bean
    fun signedCallerResolver(): CallerResolver = CallerResolver { request ->
        val user = request.headers().firstHeader(SIGNED_USER)
        check(user != "down") { "The identity provider did not answer." }
        user?.let { Caller.of(subject = it) }
    }

    @Bean
    fun identityProblems(): ProblemMapper = ProblemMapper { failure ->
        (failure as? IllegalStateException)
            ?.let { WowProblemException("bank.identity.down", 502, RetryAdvice.SAME_REQUEST, null, "Try again.") }
    }
}
