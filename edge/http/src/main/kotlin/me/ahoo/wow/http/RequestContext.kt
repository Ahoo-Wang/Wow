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

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.reactor.ReactorContext
import reactor.core.publisher.Flux
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext

/**
 * The context of the request the calling coroutine serves, for the part of its work that runs in another scope: every
 * element the host's filters put there (the credential headers, the Reactor context, the host's own), whole rather
 * than named one by one, so what decides on the request reads the same whichever way it is answered. Only what ties
 * the work to the request's coroutine is left out: its job and its dispatcher, which the other scope gives.
 *
 * Whatever is launched for a request outside its coroutine starts with this, which `:architecture` holds
 * (`RequestContextRules`).
 */
internal suspend fun requestContext(): CoroutineContext =
    currentCoroutineContext().minusKey(Job).minusKey(ContinuationInterceptor)

/**
 * This publisher, subscribed to with the Reactor context of the calling coroutine, which a subscriber of its own does
 * not have: what builds the publisher (a `WebClient`'s filters) reads the request there.
 */
internal suspend fun <T : Any> Flux<T>.inRequestContext(): Flux<T> =
    currentCoroutineContext()[ReactorContext]?.let { contextWrite(it.context) } ?: this
