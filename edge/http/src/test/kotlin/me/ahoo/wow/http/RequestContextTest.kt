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

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.reactor.ReactorContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import reactor.core.publisher.Flux
import reactor.util.context.Context
import kotlin.coroutines.ContinuationInterceptor

/** What work outside a request's coroutine takes of its context ([requestContext]). */
class RequestContextTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `it should hold every element but the coroutine's job and dispatcher, which the other scope gives`() {
        val name = CoroutineName("request")
        val reactor = ReactorContext(Context.of("user", "alice"))
        val context = runBlocking { withContext(Dispatchers.Unconfined + name + reactor) { requestContext() } }
        context[CoroutineName].assert().isSameAs(name)
        context[ReactorContext].assert().isSameAs(reactor)
        context[Job].assert().isNull()
        context[ContinuationInterceptor].assert().isNull()
    }

    @Test
    fun `a publisher should be subscribed to with the coroutine's Reactor context, and as it is without one`() {
        val user = Flux.deferContextual { Flux.just(it.getOrDefault("user", "none")!!) }
        val reactor = ReactorContext(Context.of("user", "alice"))
        runBlocking { withContext(reactor) { user.inRequestContext() } }.blockFirst().assert().isEqualTo("alice")
        runBlocking { user.inRequestContext() }.blockFirst().assert().isEqualTo("none")
    }
}
