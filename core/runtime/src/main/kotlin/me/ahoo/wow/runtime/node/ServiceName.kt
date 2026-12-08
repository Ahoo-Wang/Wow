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

package me.ahoo.wow.runtime.node

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * What a service's name may be, on every host: letters, digits, `.`, `_` and `-`, starting with a letter or a digit, at
 * most [MAX_LENGTH] characters, a DNS name's. A node checks it as it is built ([NodeAssembly]); a request to the
 * internal port names its service with it (`Wow-Service`). The stores, the metrics, the failure ledger and the ops
 * routes take the name as it is, a column or a field of its own; the rule keeps `/` and `#` out of it, so the keys a
 * node builds from it ([me.ahoo.wow.runtime.cluster.memberKey]) never meet a service's, and keeps the empty name, which
 * marks a group a tool owns ([me.ahoo.wow.spi.subscription.LeaseGroup.service]), out of a node's reach.
 */
@InternalWowApi
object ServiceName {
    /** The most characters of a service name, a DNS name's. */
    const val MAX_LENGTH: Int = 253

    private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

    /** Whether [name] is a service's name. */
    fun isName(name: String): Boolean = name.length <= MAX_LENGTH && NAME.matches(name)

    /** Requires [name] to be a service's name, the message saying what one is. */
    fun require(name: String) {
        require(isName(name)) {
            "A node's service is named with letters, digits, '.', '_' and '-' alone, starting with a letter or a " +
                "digit, at most $MAX_LENGTH characters, such as ordering-service: [$name] is not."
        }
    }
}
