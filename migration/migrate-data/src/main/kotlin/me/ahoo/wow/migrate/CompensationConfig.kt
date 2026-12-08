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

package me.ahoo.wow.migrate

import me.ahoo.wow.runtime.node.ServiceName

/**
 * The 9.x compensation service's MongoDB [database] (`compensation_db` in its distribution), on the server of [uri],
 * the source's when null; the tool only reads it. Its unresolved executions go to the failure ledger of the V10
 * [service], on the target backend: the ledger the service's host opens, keyed by its name (`wow.service`, else
 * `spring.application.name`).
 */
internal data class CompensationConfig(val database: String, val service: String, val uri: String? = null) {
    init {
        require(database.isNotBlank()) { "The 9.x compensation database needs a name." }
        require(service.isNotBlank()) { "The 9.x compensation import needs the V10 service whose ledger it writes." }
        // A name no node can have: its entries would be in a ledger no node reads.
        require(ServiceName.isName(service)) {
            "The V10 service [$service] is no name a node can have: letters, digits, '.', '_' and '-' alone, " +
                "starting with a letter or a digit, at most ${ServiceName.MAX_LENGTH} characters."
        }
    }
}
