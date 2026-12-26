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

import kotlinx.coroutines.Dispatchers
import me.ahoo.wow.client.ForwardedHeaders
import org.springframework.web.server.CoWebFilter
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono
import java.util.TreeMap
import kotlin.coroutines.CoroutineContext

/**
 * Puts the [names] headers of each public request in the coroutine context of its handling ([ForwardedHeaders]), so a
 * user-mode client forwards the end user's credential to a peer.
 *
 * A plain [WebFilter], not a coroutine one: Spring's coroutine handlers (`coRouter`, as Wow's routes are) and coroutine
 * filters start from the context in [CoWebFilter.COROUTINE_CONTEXT_ATTRIBUTE], so the element is put there, beside
 * whatever an earlier filter put, unconfined when none did, as a coroutine filter would have started it. A request
 * without any of the headers passes untouched: no element, no coroutine, nothing allocated.
 */
internal class ForwardedHeadersFilter(private val names: List<String>) : WebFilter {
    override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        val requestHeaders = exchange.request.headers
        var headers: MutableMap<String, String>? = null
        for (name in names) {
            val value = requestHeaders.getFirst(name) ?: continue
            headers = (headers ?: TreeMap(String.CASE_INSENSITIVE_ORDER)).apply {
                remove(name)
                put(name, value)
            }
        }
        if (headers != null) {
            val attributes = exchange.attributes
            val context = attributes[CoWebFilter.COROUTINE_CONTEXT_ATTRIBUTE] as CoroutineContext?
                ?: Dispatchers.Unconfined
            val existing = context[ForwardedHeaders]?.headers
            val merged = if (existing.isNullOrEmpty()) {
                headers
            } else {
                TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER).apply {
                    existing.forEach { (k, v) ->
                        remove(k)
                        put(k, v)
                    }
                    headers.forEach { (k, v) ->
                        remove(k)
                        put(k, v)
                    }
                }
            }
            attributes[CoWebFilter.COROUTINE_CONTEXT_ATTRIBUTE] = context + ForwardedHeaders(merged)
        }
        return chain.filter(exchange)
    }
}
