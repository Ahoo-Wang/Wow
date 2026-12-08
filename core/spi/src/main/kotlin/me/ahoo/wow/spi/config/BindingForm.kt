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

package me.ahoo.wow.spi.config

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * [name], the name of a map's entry written without brackets, as Spring Boot's binding compares it: its letters in
 * lower case and its digits, every other character left out. `ordering-service`, `Ordering_Service` and
 * `orderingservice` are one entry to it, and an environment variable, which can write neither a dash nor a dot, writes
 * this form: `WOW_CALLERS_ORDERINGSERVICE_…` gives the entry `orderingservice`. Spring compares a name written in
 * brackets as written, and a map's key is the brackets' content, so whoever holds the key cannot tell how it was
 * written: for a bracketed or a dotted name this form is the coarser of the two. The host's tests hold it to Spring's
 * own comparison.
 */
@InternalWowApi
fun bindingForm(name: String): String = buildString(name.length) {
    name.forEach { char ->
        val lower = char.lowercaseChar()
        if (lower in 'a'..'z' || lower in '0'..'9') {
            append(lower)
        }
    }
}

/**
 * Spring Boot's map-binding key for peer [context]: `wow.peers.[<context>]` when [context] holds a dot,
 * `wow.peers.<context>` otherwise (#8080).
 */
@InternalWowApi
fun peerContextKey(context: String): String =
    if ('.' in context) "wow.peers.[$context]" else "wow.peers.$context"
